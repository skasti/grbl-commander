package no.grblcommander.filesystem.grbl.ymodem

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.reject
import no.grblcommander.machine.protocol.GrblMessage
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.transport.TransportLease
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Owns grblHAL YModem transfers on one machine session. */
internal class GrblYModem(private val session: MachineSession) {
    fun supportsReceivePath(path: String): Boolean =
        '\\' !in path && GrblProtocol.commandValidationError(receiveCommand(path)) == null

    suspend fun receive(path: String, expectedEpoch: Long): ByteArray = withLease(expectedEpoch) {
        try {
            receive(receiveCommand(path), path)
        } catch (error: IOException) {
            if (error is GrblStorageException) throw error
            throw GrblStorageException(
                Kind.TRANSFER_FAILED,
                "Could not read controller file $path. ${error.message}",
                cause = error,
            )
        }
    }

    suspend fun send(path: String, content: ByteArray, expectedEpoch: Long): Unit = withLease(expectedEpoch) {
        try {
            send(path, content)
        } catch (error: IOException) {
            if (error is GrblStorageException) throw error
            throw GrblStorageException(
                Kind.WRITE_UNCONFIRMED,
                "Could not confirm controller write to $path. ${error.message}",
                cause = error,
            )
        }
    }

    private fun receiveCommand(path: String) = "\$YUP=$path"

    private suspend fun <T> withLease(
        expectedEpoch: Long,
        transfer: suspend YModemExchange.() -> T,
    ): T {
        // A previous lease invalidates the cached report. Query through the
        // ordinary session before borrowing the stream. Admission remains there.
        session.queryStatus()
        var exchange: YModemExchange? = null
        val lease = session.acquireTransportLease(cleanup = { exchange?.recover() })
        val result = try {
            // Grant advances the epoch once. A reset before grant invalidates
            // any metadata checked while preparing this exchange.
            if (session.normalCommandEpoch != expectedEpoch + 1) {
                throw CommandCorrelationException("The controller file transfer belongs to an expired command epoch")
            }
            val activeExchange = YModemExchange(lease)
            exchange = activeExchange
            activeExchange.transfer()
        } finally {
            lease.close()
            withContext(NonCancellable) { lease.awaitReleased() }
        }
        currentCoroutineContext().ensureActive()
        return result
    }
}

/** Packet state for one file on an acquired lease. */
private class YModemExchange(private val lease: TransportLease) {
    private val input = ByteArray(LONG_PAYLOAD + 5)
    private var inputOffset = 0
    private var inputSize = 0

    private var needsRecovery = false

    suspend fun receive(command: String, path: String): ByteArray {
        needsRecovery = true
        write(GrblProtocol.encodeCommand(command))
        awaitCommandReply(command)
        write(CRC_REQUEST)

        val header = receivePacket(0) ?: invalid("Received EOT before the file header")
        val nameEnd = header.indexOf(0)
        val lengthEnd = header.indexOf(0, startIndex = nameEnd + 1)
        if (nameEnd <= 0 || lengthEnd <= nameEnd + 1 ||
            header.decodeToString(endIndex = nameEnd) != path
        ) invalid("Unexpected YModem file header")
        val length = header.decodeToString(nameEnd + 1, lengthEnd)
            .takeIf { it.all { digit -> digit in '0'..'9' } }?.toIntOrNull()
            ?: invalid("Invalid or unsupported YModem byte count")

        val content = ByteArrayOutputStream(minOf(length, LONG_PAYLOAD))
        var sequence = 1
        var receivedEofPacket = false
        write(ACK)
        while (true) {
            val payload = receivePacket(sequence) ?: break
            val remaining = length - content.size()
            if (remaining == 0) {
                // A sender whose VFS detects EOF on read can emit one final empty packet.
                if (receivedEofPacket || length % LONG_PAYLOAD != 0 ||
                    payload.size != SHORT_PAYLOAD || payload.any { it != 0.toByte() }
                ) invalid("Unexpected YModem packet after the advertised byte count")
                receivedEofPacket = true
            } else {
                content.write(payload, 0, minOf(remaining, payload.size))
            }
            sequence = (sequence + 1) and 0xff
            write(ACK)
        }
        if (content.size() != length) invalid("YModem ended after ${content.size()} of $length bytes")
        return content.toByteArray()
    }

    suspend fun send(path: String, content: ByteArray) {
        val header = "$path\u0000${content.size}\u0000".encodeToByteArray()
        needsRecovery = true
        sendPacket(0, header, 0, header.size, if (header.size <= SHORT_PAYLOAD) SHORT_PAYLOAD else LONG_PAYLOAD)
        expectControl(CRC_REQUEST)
        var offset = 0
        var sequence = 1
        while (offset < content.size) {
            val remaining = content.size - offset
            val size = if (remaining > SHORT_PAYLOAD) LONG_PAYLOAD else SHORT_PAYLOAD
            val count = minOf(size, remaining)
            sendPacket(sequence, content, offset, count, size)
            offset += count
            sequence = (sequence + 1) and 0xff
        }
        write(EOT)
        expectControl(ACK)
        expectControl(CRC_REQUEST)
        needsRecovery = false
    }

    private suspend fun awaitCommandReply(command: String) {
        val deadline = TimeSource.Monotonic.markNow() + RESPONSE_TIMEOUT
        while (true) {
            when (val reply = readLine(deadline)) {
                GrblMessage.Ok -> return
                is GrblMessage.Error -> {
                    needsRecovery = false
                    reject(command, reply.code)
                }
                is GrblMessage.Alarm, is GrblMessage.Startup -> invalid("Controller interrupted $command")
                else -> Unit
            }
        }
    }

    private suspend fun sendPacket(sequence: Int, data: ByteArray, offset: Int, count: Int, size: Int) {
        val packet = ByteArray(size + 5)
        packet[0] = (if (size == SHORT_PAYLOAD) SOH else STX).toByte()
        packet[1] = sequence.toByte()
        packet[2] = (sequence xor 0xff).toByte()
        data.copyInto(packet, destinationOffset = 3, startIndex = offset, endIndex = offset + count)
        val crc = crc16(packet, 3, 3 + size)
        packet[3 + size] = (crc shr 8).toByte()
        packet[4 + size] = crc.toByte()

        repeat(MAX_PACKET_ATTEMPTS) {
            write(packet)
            when (val response = readControl()) {
                ACK -> return
                NAK -> Unit
                else -> invalid("Unexpected YModem reply to block $sequence: $response")
            }
        }
        invalid("Controller rejected YModem block $sequence")
    }

    private suspend fun receivePacket(sequence: Int): ByteArray? {
        repeat(MAX_PACKET_ATTEMPTS) {
            val size = when (val start = readControl()) {
                SOH -> SHORT_PAYLOAD
                STX -> LONG_PAYLOAD
                EOT -> {
                    // This ACK ends the sender's exchange even if its advertised length was wrong.
                    write(ACK)
                    needsRecovery = false
                    return null
                }
                else -> invalid("Unexpected YModem packet marker: $start")
            }
            val deadline = TimeSource.Monotonic.markNow() + RESPONSE_TIMEOUT
            val number = readByte(deadline)
            val inverse = readByte(deadline)
            val payload = ByteArray(size) { readByte(deadline).toByte() }
            val crc = (readByte(deadline) shl 8) or readByte(deadline)
            if (number == sequence && inverse == (number xor 0xff) && crc16(payload, 0, size) == crc) return payload
            write(NAK)
        }
        invalid("Invalid YModem CRC or sequence for block $sequence")
    }

    private suspend fun expectControl(expected: Int) {
        val received = readControl()
        if (received != expected) invalid("Expected YModem reply $expected, received $received")
    }

    private suspend fun readControl(): Int {
        val deadline = TimeSource.Monotonic.markNow() + RESPONSE_TIMEOUT
        while (true) {
            when (val value = readByte(deadline)) {
                '<'.code -> if (readLine(deadline, "<") !is GrblMessage.Status) invalid("Malformed pending status report")
                CAN -> {
                    if (readByte(deadline) == CAN) needsRecovery = false
                    invalid("Controller cancelled the YModem exchange")
                }
                else -> return value
            }
        }
    }

    private suspend fun readLine(deadline: TimeSource.Monotonic.ValueTimeMark, prefix: String = ""): GrblMessage {
        val line = StringBuilder(prefix)
        while (line.length < MAX_REPLY_LENGTH) {
            when (val value = readByte(deadline)) {
                '\n'.code -> return GrblProtocol.parse(line.toString().removeSuffix("\r"))
                in 32..126, '\r'.code -> line.append(value.toChar())
                else -> invalid("Unexpected byte in GRBL reply: $value")
            }
        }
        invalid("GRBL reply is too long during YModem initiation")
    }

    private suspend fun readByte(deadline: TimeSource.Monotonic.ValueTimeMark): Int {
        while (inputOffset == inputSize) {
            currentCoroutineContext().ensureActive()
            if (deadline.hasPassedNow()) invalid("Timed out waiting for a YModem response")
            // Reads already have a bounded transport poll. Cancelling a poll can close
            // the transport, so let it settle and cancel between polls instead.
            inputSize = withContext(NonCancellable) { lease.read(input) }
            if (inputSize < 0) invalid("Controller disconnected during YModem")
            inputOffset = 0
        }
        return input[inputOffset++].toInt() and 0xff
    }

    private suspend fun write(value: Int) = write(byteArrayOf(value.toByte()))

    private suspend fun write(bytes: ByteArray) {
        withTimeoutOrNull(RESPONSE_TIMEOUT) { lease.write(bytes) }
            ?: invalid("Timed out writing YModem data")
    }

    suspend fun recover() {
        if (!needsRecovery) return
        // CAN is only recognized in some firmware phases. Extra input in an
        // unknown phase can complete a partial packet or extend its deadline.
        // Both supported revisions exit after eleven one-second timeout ticks.
        val deadline = TimeSource.Monotonic.markNow() + FIRMWARE_RECOVERY
        val buffer = ByteArray(LONG_PAYLOAD + 5)
        while (!deadline.hasPassedNow() && lease.read(buffer) >= 0) {
            // Discard remaining transfer bytes, including the receiver's timeout NAKs.
        }
    }


    private companion object {
        private const val SOH = 1
        private const val STX = 2
        private const val EOT = 4
        private const val ACK = 6
        private const val NAK = 21
        private const val CAN = 24
        private const val CRC_REQUEST = 67
        private const val SHORT_PAYLOAD = 128
        private const val LONG_PAYLOAD = 1024
        private const val MAX_REPLY_LENGTH = 4096
        private const val MAX_PACKET_ATTEMPTS = 3
        private val RESPONSE_TIMEOUT = 3.seconds
        private val FIRMWARE_RECOVERY = 12.seconds

        private fun invalid(message: String): Nothing = throw IOException(message)

        private fun crc16(bytes: ByteArray, start: Int, end: Int): Int {
            var crc = 0
            for (index in start until end) {
                crc = crc xor ((bytes[index].toInt() and 0xff) shl 8)
                repeat(8) {
                    crc = ((crc shl 1) xor (if (crc and 0x8000 != 0) 0x1021 else 0)) and 0xffff
                }
            }
            return crc
        }

        private fun ByteArray.indexOf(value: Byte, startIndex: Int): Int {
            for (index in startIndex until size) if (this[index] == value) return index
            return -1
        }
    }
}
