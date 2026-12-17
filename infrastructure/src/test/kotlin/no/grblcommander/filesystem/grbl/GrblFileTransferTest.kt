package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.filesystem.grbl.ymodem.GrblYModem
import no.grblcommander.machine.session.CommandCorrelationException
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.transport.MachineTransport
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GrblFileTransferTest {
    @Test
    fun receivesLargeProgramWithCrcRetryAndExclusiveHandover() = scenario(timeout = 10.seconds) {
        val line = "G1 X1\r\nok\n".encodeToByteArray() + byteArrayOf(0, 0x87.toByte(), 0xff.toByte())
        val content = ByteArray(100_000 * line.size) { line[it % line.size] }
        val file = file()
        assertTrue(file.permissions.read)
        val read = async { file.load() }
        peer.expectText("\$YUP=/part.nc\n")
        assertNull(session.state.value.status)
        assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
        assertFailsWith<IOException> { session.executeLine("\$G") }
        peer.emit("<Idle|MPos:0,0,0>\r\nok\r\n")
        peer.expectControl(CRC_REQUEST)
        val header = header("/part.nc", content.size)
        peer.emit(packet(0, header, 128).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        peer.expectControl(NAK)
        peer.emit(packet(0, header, 128))
        peer.expectControl(ACK)
        var sequence = 1
        for (offset in content.indices step 1024) {
            val chunk = content.copyOfRange(offset, minOf(offset + 1024, content.size))
            peer.emit(packet(sequence and 0xff, chunk, if (chunk.size < 128) 128 else 1024))
            peer.expectControl(ACK)
            sequence++
        }
        peer.emit(EOT)
        peer.expectControl(ACK)
        assertContentEquals(content, read.await())
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun readsEmptyFileWithFirmwareEofPacket() = scenario {
        peer.mount = "LittleFS"
        val file = file()
        assertTrue(file.permissions.read)
        assertFalse(file.permissions.write)
        val read = async { file.load() }
        peer.startRead("/part.nc", 0)
        peer.emit(packet(1, byteArrayOf(), 128))
        peer.expectControl(ACK)
        peer.emit(EOT)
        peer.expectControl(ACK)
        assertContentEquals(byteArrayOf(), read.await())
    }

    @Test
    fun rejectsUnsupportedReadFromActualCommandReply() = scenario {
        val file = file()
        val read = async { assertFailsWith<GrblStorageException> { file.load() } }
        peer.expectText("\$YUP=/part.nc\n")
        peer.emit("error:3\r\n")
        assertEquals(Kind.UNSUPPORTED, read.await().kind)
        assertTrue(session.executeLine("\$G").accepted)
        peer.assertNoTransferWrites()
    }

    @Test
    fun sdDumpAcceptsAttachedAcknowledgmentsWithoutRelisting() =
        scenario(plugin = "SDCARD v1.13", ymodem = false) {
            val file = file()
            val listings = peer.listings
            for (program in listOf("", "M30", "G0\r", "G0\n", "G0\r\n", "ok\r\nerror:1\n<Idle>\rG1\r\n")) {
                val read = async { file.load() }
                peer.expectText("\$F<=/part.nc\n")
                peer.emit("${program}ok\r\n")
                assertContentEquals(program.encodeToByteArray(), read.await())
            }
            assertEquals(listings, peer.listings)
        }

    @Test
    fun unencodableFilePathsRejectBothOperationsBeforeTransfer() {
        for (plugin in listOf("SDCARD v1.13", "FS stream v1.17")) {
            scenario(plugin = plugin) {
                peer.listing = "[FILE:/part?.nc|SIZE:3|UNUSABLE]\r\n"
                val file = file()
                assertFalse(file.permissions.read)
                assertFalse(file.permissions.write)
                assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.load() }.kind)
                assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.save(byteArrayOf()) }.kind)
                peer.assertNoTransferWrites()
            }
        }
    }

    @Test
    fun unencodableFolderRejectsListingAndCreationBeforeChangingDirectory() = scenario {
        peer.listing = "[FILE:/bad?/part.nc|SIZE:1]\r\n"
        val folder = assertIs<Folder>(root().list().single())
        assertFalse(folder.permissions.read)
        assertFalse(folder.permissions.write)
        assertEquals(Kind.INVALID_PATH, assertFailsWith<GrblStorageException> { folder.list() }.kind)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { folder.createFile("new.nc") }.kind)
        assertEquals("/", peer.cwd)
        peer.assertNoTransferWrites()
    }

    @Test
    fun textReaderFindsTheSuffixAcrossEveryTrailerSplit() = scenario(plugin = "SDCARD v1.13") {
        val file = file()
        val trailer = "ok\r\n"
        for (split in 1..3) {
            val read = async { file.load() }
            peer.expectText("\$F<=/part.nc\n")
            peer.emit("M30o" + trailer.take(split))
            peer.emit(trailer.drop(split))
            assertEquals("M30o", read.await().decodeToString())
            assertTrue(session.executeLine("\$G").accepted)
        }
    }

    @Test
    fun sdDumpTimeoutRestartsOnEachFragment() = scenario(plugin = "SDCARD v1.13") {
        val file = file()
        val read = async { file.load() }
        peer.expectText("\$F<=/part.nc\n")
        for (fragment in listOf("A", "o", "k\r", "\n")) {
            delay(150.milliseconds)
            peer.emit(fragment)
        }
        assertContentEquals("A".encodeToByteArray(), read.await())
    }

    @Test
    fun textDumpNeverReturnsPartialDataOnTimeoutOrRejection() {
        for (response in listOf("error:61\r\n", "ABCok\r\nX", "G0 X1\r\n", "")) {
            scenario(plugin = "SDCARD v1.13") {
                val file = file()
                val read = async { assertFailsWith<GrblStorageException> { file.load() } }
                peer.expectText("\$F<=/part.nc\n")
                if (response.isNotEmpty()) peer.emit(response)
                assertEquals(Kind.TRANSFER_FAILED, read.await().kind)
                assertFalse(peer.isConnected)
                assertFailsWith<IOException> { session.executeLine("\$I") }
                peer.assertNoTransferWrites()
            }
        }
    }

    @Test
    fun cancelledSdDumpDrainsPayloadOrPartialTrailerBeforeNextCommand() = scenario(plugin = "SDCARD v1.13") {
        val file = file()
        for (split in listOf(1, 5)) {
            val response = "ABCok\r\n"
            val read = async { file.load() }
            peer.expectText("\$F<=/part.nc\n")
            peer.emitAndAwaitRead(response.take(split))
            read.cancel()
            assertNull(withTimeoutOrNull(40.milliseconds) { read.join() })
            assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
            assertFailsWith<IOException> { session.executeLine("\$G") }
            peer.emit(response.drop(split))
            read.join()
            assertTrue(read.isCancelled)

            val next = async { session.executeLine("\$I") }
            peer.expectText("\$I\n")
            peer.emit("[VER:test]\r\n")
            assertNull(withTimeoutOrNull(40.milliseconds) { next.join() })
            peer.emit("ok\r\n")
            assertTrue(next.await().accepted)
        }
    }

    @Test
    fun stalledSdCleanupClosesSessionBeforeHandback() = scenario(plugin = "SDCARD v1.13") {
        val file = file()
        val read = async { file.load() }
        peer.expectText("\$F<=/part.nc\n")
        peer.emitAndAwaitRead("Aok")
        read.cancelAndJoin()
        assertTrue(read.isCancelled)
        assertFalse(peer.isConnected)
        assertFailsWith<IOException> { session.executeLine("\$I") }
        peer.assertNoTransferWrites()
    }

    @Test
    fun sdCard113CreatesAndReplacesFiles() = legacyWriteScenario("SDCARD v1.13")

    @Test
    fun sdCard114CreatesAndReplacesFiles() = legacyWriteScenario("SDCARD v1.14")

    @Test
    fun unknownFsStreamVersionAllowsBrowsingOnly() = scenario(plugin = "FS stream v1.99") {
        val file = file()
        assertFalse(file.permissions.read)
        assertFalse(file.permissions.write)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.load() }.kind)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.save(byteArrayOf()) }.kind)
        peer.assertNoTransferWrites()
    }

    private fun legacyWriteScenario(plugin: String) = scenario(plugin = plugin) {
        val root = root()
        val oldFile = assertIs<File>(root.list().single())
        assertEquals(plugin == "SDCARD v1.13", oldFile.permissions.read)
        assertTrue(oldFile.permissions.write)
        if (plugin == "SDCARD v1.14") {
            assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { oldFile.load() }.kind)
        }
        assertEquals(Kind.FILE_EXISTS, assertFailsWith<GrblStorageException> { root.createFile("PART.NC") }.kind)
        assertEquals(
            Kind.INVALID_PATH,
            assertFailsWith<GrblStorageException> { root.createFile("a".repeat(32)) }.kind,
        )
        peer.assertNoTransferWrites()

        val created = async { root.createFile("empty.nc") }
        peer.expectPacket(0, header("/empty.nc", 0), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectControl(EOT)
        peer.emit(ACK, CRC_REQUEST)
        assertEquals(0L, created.await().size)

        val bytes = ByteArray(1100) { it.toByte() }
        val saved = async { oldFile.save(bytes) }
        peer.expectPacket(0, header("/part.nc", bytes.size), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectPacket(1, bytes.copyOfRange(0, 1024), 1024)
        peer.emit(NAK)
        peer.expectPacket(1, bytes.copyOfRange(0, 1024), 1024)
        peer.emit(ACK)
        peer.expectPacket(2, bytes.copyOfRange(1024, bytes.size), 128)
        peer.emit(ACK)
        peer.expectControl(EOT)
        peer.emit(ACK, CRC_REQUEST)
        saved.await()

        peer.listing = ""
        assertEquals(Kind.FILE_NOT_FOUND, assertFailsWith<GrblStorageException> { oldFile.save(bytes) }.kind)
        peer.assertNoTransferWrites()
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun rootCreateBudgetsForLargestFileAndUnusableMarker() = scenario {
        val root = root()
        val name = "a".repeat(41) + ".nc" // 79-byte record including CRLF with a ten-digit size and |UNUSABLE.
        peer.listing = "[FILE:/$name|SIZE:4294967295|UNUSABLE]\r\n"
        val exists = assertFailsWith<GrblStorageException> { root.createFile(name.uppercase()) }
        assertEquals(Kind.FILE_EXISTS, exists.kind)

        // An existing one-byte-longer name would be omitted at this size.
        peer.listing = ""
        val omitted = assertFailsWith<GrblStorageException> { root.createFile("${name}x") }
        assertEquals(Kind.INVALID_PATH, omitted.kind)
        peer.assertNoTransferWrites()

        val created = async { root.createFile(name) }
        peer.expectPacket(0, header("/$name", 0), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectControl(EOT)
        peer.emit(ACK, CRC_REQUEST)
        assertEquals(name, created.await().name)
    }

    @Test
    fun nestedCreateBudgetsForFullPathAndLegacyRealtimeCharacters() = scenario {
        val directory = "/long-directory"
        peer.listing = "[FILE:$directory/part.nc|SIZE:1]\r\n"
        val folder = assertIs<Folder>(root().list().single())
        peer.listing = ""
        val name = "a".repeat(35) + ".nc" // Absolute path is 54 bytes, the largest unmarked record path.
        for (unreportable in listOf("${name}x", "!" + name.drop(1))) {
            val failure = assertFailsWith<GrblStorageException> { folder.createFile(unreportable) }
            assertEquals(Kind.INVALID_PATH, failure.kind)
        }
        peer.assertNoTransferWrites()

        val created = async { folder.createFile(name) }
        peer.expectPacket(0, header("$directory/$name", 0), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectControl(EOT)
        peer.emit(ACK, CRC_REQUEST)
        assertEquals(name, created.await().name)
    }

    @Test
    fun replacesListedFileWhoseNameIsTooLongToCreate() = scenario {
        val name = "a".repeat(42) + ".nc"
        peer.listing = "[FILE:/$name|SIZE:1|UNUSABLE]\r\n"
        val existing = file()

        val saved = async { existing.save(byteArrayOf()) }
        peer.expectPacket(0, header("/$name", 0), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectControl(EOT)
        peer.emit(ACK, CRC_REQUEST)
        saved.await()
    }

    @Test
    fun fatFsWriteRestoresDirectoryBeforeLeaseAndReportsPeerFailure() = scenario {
        peer.listing = "[FILE:/jobs/part.nc|SIZE:1]\r\n"
        val jobs = assertIs<Folder>(root().list().single())
        val save = async { assertFailsWith<GrblStorageException> { jobs.createFile("new.nc", byteArrayOf(42)) } }
        peer.expectPacket(0, header("/jobs/new.nc", 1), 128)
        assertEquals("/", peer.cwd)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectPacket(1, byteArrayOf(42), 128)
        peer.emit(CAN, CAN)
        assertEquals(Kind.WRITE_UNCONFIRMED, save.await().kind)
        peer.assertNoTransferWrites()
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun uncertainReplacementKeepsOrdinaryIoExcludedDuringRecovery() = scenario(timeout = 20.seconds) {
        val file = file()
        val save = async { assertFailsWith<GrblStorageException> { file.save(byteArrayOf(42)) } }
        peer.expectPacket(0, header("/part.nc", 1), 128)
        peer.emit(ACK, CRC_REQUEST)
        peer.expectPacket(1, byteArrayOf(42), 128)
        peer.emit(ACK)
        peer.expectControl(EOT)
        peer.emit(ACK) // Firmware completion is uncertain without the trailing C.
        assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
        assertEquals(Kind.WRITE_UNCONFIRMED, save.await().kind)
        peer.assertNoTransferWrites()
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun cancellationKeepsLeaseThroughCleanupUntilSessionDisposal() = scenario {
        val file = file()
        val read = async { file.load() }
        peer.expectText("\$YUP=/part.nc\n")
        peer.emit("ok\r\n")
        peer.expectControl(CRC_REQUEST)
        read.cancel()
        assertNull(withTimeoutOrNull(100.milliseconds) { read.join() })
        assertTrue(peer.isConnected)
        assertIs<RealtimeOutcome.Unavailable>(session.sendRealtime(RealtimeCommand.STATUS_QUERY))
        peer.assertNoTransferWrites()
        session.close()
        read.cancelAndJoin()
        assertTrue(read.isCancelled)
    }

    @Test
    fun rejectsEarlyEotAndWrongBlockNumber() = scenario {
        val file = file()
        val read = async { assertFailsWith<GrblStorageException> { file.load() } }
        peer.startRead("/part.nc", 10)
        peer.emit(packet(2, byteArrayOf(42), 128))
        peer.expectControl(NAK)
        peer.emit(EOT)
        peer.expectControl(ACK)
        assertEquals(Kind.TRANSFER_FAILED, read.await().kind)
        peer.assertNoTransferWrites()
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun fsStreamWithoutYModemReadsTextAndKeepsVirtualRootReadOnly() = scenario(ymodem = false) {
        assertFailsWith<NotImplementedError> { filesystem.root.createFile("new.nc") }
        val file = file()
        assertTrue(file.permissions.read)
        assertFalse(file.permissions.write)
        val read = async { file.load() }
        peer.expectText("\$F<=/part.nc\n")
        peer.emit("M30\r\nok\r\n")
        assertEquals("M30\r\n", read.await().decodeToString())
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.save(byteArrayOf()) }.kind)
        peer.assertNoTransferWrites()
    }

    @Test
    fun posixFsUsesTextEvenWithAdvertisedYModem() = scenario {
        peer.mount = "PosixFs"
        val file = file()
        assertTrue(file.permissions.read)
        assertFalse(file.permissions.write)
        val read = async { file.load() }
        peer.expectText("\$F<=/part.nc\n")
        peer.emit("G0\r\nM30\r\nok\r\n")
        assertEquals("G0\r\nM30\r\n", read.await().decodeToString())
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.save(byteArrayOf(1)) }.kind)
        peer.assertNoTransferWrites()
    }

    @Test
    fun nonIdleSessionRejectsTransferBeforeInitiation() = scenario {
        val file = file()
        peer.status = "<Run>"
        assertFailsWith<IOException> { file.load() }
        peer.assertNoTransferWrites()
    }

    @Test
    fun expiredPreparationEpochRejectsWriteBeforeInitiation() = scenario {
        val preparedEpoch = session.normalCommandEpoch
        session.acquireTransportLease().also {
            it.close()
            it.awaitReleased()
        }

        assertFailsWith<CommandCorrelationException> {
            GrblYModem(session).send("/part.nc", byteArrayOf(1), preparedEpoch)
        }
        peer.assertNoTransferWrites()
        assertTrue(session.executeLine("\$G").accepted)
    }

    @Test
    fun yModemUsesReportedPathComponentsForNestedVolumes() = scenario {
        peer.additionalMounts = "[FS:LittleFS@/jobs]\r\n[FS:PosixFs@/jobs/tmp]\r\n"
        val root = filesystem.discoverRoots().first { it.name == "/" }
        peer.listing = "[FILE:/jobs/tmp/part.nc|SIZE:1]\r\n[FILE:/jobs-old/part.nc|SIZE:1]\r\n"
        val folders = root.list().filterIsInstance<Folder>().associateBy { it.name }
        val jobs = folders.getValue("jobs")
        assertFalse(jobs.permissions.write)
        assertTrue(folders.getValue("jobs-old").permissions.write)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { jobs.createFile("new.nc") }.kind)

        peer.listing = "[FILE:/jobs/tmp/part.nc|SIZE:1]\r\n[FILE:/jobs/part.nc|SIZE:1]\r\n"
        val entries = jobs.list()
        val program = entries.filterIsInstance<File>().single()
        assertTrue(program.permissions.read)
        assertFalse(program.permissions.write)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { program.save(byteArrayOf()) }.kind)

        peer.listing = "[FILE:/jobs/tmp/part.nc|SIZE:1]\r\n"
        val temp = entries.filterIsInstance<Folder>().single()
        val text = assertIs<File>(temp.list().single())
        assertTrue(text.permissions.read)
        assertFalse(text.permissions.write)
        val dump = async { text.load() }
        peer.expectText("\$F<=/jobs/tmp/part.nc\n")
        peer.emit("M30\r\nok\r\n")
        assertEquals("M30\r\n", dump.await().decodeToString())
        peer.assertNoTransferWrites()

        val read = async { program.load() }
        peer.startRead("/jobs/part.nc", 0)
        peer.emit(packet(1, byteArrayOf(), 128))
        peer.expectControl(ACK)
        peer.emit(EOT)
        peer.expectControl(ACK)
        assertContentEquals(byteArrayOf(), read.await())
    }

    @Test
    fun rediscoveryUpdatesNewHandlesWithoutGrantingOldOnesMoreAccess() = scenario {
        peer.additionalMounts = "[FS:LittleFS@/jobs]\r\n"
        peer.listing = "[FILE:/jobs/part.nc|SIZE:1]\r\n"
        val jobs = filesystem.discoverRoots().single { it.name == "/jobs" }
        val program = assertIs<File>(jobs.list().single())
        assertFalse(program.permissions.write)
        peer.additionalMounts = "[FS:FatFs@/jobs]\r\n"
        val refreshed = filesystem.discoverRoots().single { it.name == "/jobs" }
        assertTrue(refreshed.permissions.write)
        assertTrue(refreshed.list().single().permissions.write)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { program.save(byteArrayOf()) }.kind)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { jobs.createFile("new.nc") }.kind)
        assertEquals(2, peer.mountQueries)
        peer.assertNoTransferWrites()
    }

    @Test
    fun yModemUsesDiscoveryPermissionsAndReportsMissingTargets() = scenario {
        val file = file()
        val read = async { assertFailsWith<GrblStorageException> { file.load() } }
        peer.expectText("\$YUP=/part.nc\n")
        peer.emit("error:61\r\n")
        assertEquals(Kind.MEDIA_ERROR, read.await().kind)

        peer.listing = ""
        assertEquals(Kind.FILE_NOT_FOUND, assertFailsWith<GrblStorageException> { file.save(byteArrayOf()) }.kind)
        assertEquals(1, peer.mountQueries)
        peer.assertNoTransferWrites()
    }

    private fun scenario(
        plugin: String = "FS stream v1.17",
        ymodem: Boolean = true,
        timeout: Duration = 5.seconds,
        test: suspend Fixture.() -> Unit,
    ) = runBlocking {
        withTimeout(timeout) {
            val peer = Peer(plugin, ymodem)
            val session = GrblMachineSession(peer, this)
            try {
                session.connect()
                // The fixture's initial build report precedes its connected status.
                Fixture(this, peer, session).test()
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        val peer: Peer,
        val session: GrblMachineSession,
    ) : CoroutineScope by scope {
        val filesystem = GrblFileSystem(session)
        suspend fun root() = assertIs<Folder>(filesystem.root.list().single())
        suspend fun file() = assertIs<File>(root().list().single())
    }

    private class Peer(private val plugin: String, private val ymodem: Boolean) : MachineTransport {
        private val input = Channel<ByteArray>(Channel.UNLIMITED)
        private val transferWrites = Channel<ByteArray>(Channel.UNLIMITED)
        private val consumed = Channel<ByteArray>(Channel.CONFLATED)
        private var pending = byteArrayOf()
        private var offset = 0
        private var connected = false
        override val isConnected get() = connected
        var cwd = "/"
            private set
        var listings = 0
            private set
        var mountQueries = 0
            private set
        var mount = "FatFs"
        var additionalMounts = ""
        var status = "<Idle|MPos:0,0,0>"
        var listing = "[FILE:/part.nc|SIZE:1]\r\n"

        override suspend fun connect() {
            connected = true
            val option = if (plugin.startsWith("SDCARD")) "SD" else "FS"
            val options = if (ymodem) "$option,YM" else option
            emit("[NEWOPT:$options]\r\n[PLUGIN:$plugin]\r\n")
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        override suspend fun read(buffer: ByteArray): Int {
            if (offset == pending.size) {
                val next = select<ChannelResult<ByteArray>?> {
                    input.onReceiveCatching { it }
                    onTimeout(5.milliseconds) { null }
                } ?: return 0
                pending = next.getOrNull() ?: return -1
                offset = 0
            }
            val count = minOf(37, pending.size - offset, buffer.size)
            pending.copyInto(buffer, startIndex = offset, endIndex = offset + count)
            offset += count
            if (offset == pending.size) consumed.trySend(pending)
            return count
        }

        override suspend fun write(bytes: ByteArray) {
            val text = bytes.decodeToString()
            when {
                text == "?" -> emit("$status\r\n")
                text == "\$FI\n" -> {
                    mountQueries++
                    emit("[FS:$mount@/]\r\n${additionalMounts}ok\r\n")
                }
                text == "\$PWD\n" -> emit("[CWD:$cwd]\r\nok\r\n")
                text.startsWith("\$CWD=") -> {
                    cwd = text.substringAfter('=').trimEnd()
                    emit("ok\r\n")
                }
                text == "\$F+\n" -> {
                    listings++
                    emit("${listing}ok\r\n")
                }
                text == "\$G\n" -> emit("ok\r\n")
                else -> transferWrites.send(bytes.copyOf())
            }
        }

        override fun close() {
            connected = false
            input.close()
        }

        suspend fun emit(text: String) = emit(text.encodeToByteArray())
        suspend fun emit(vararg controls: Int) = emit(ByteArray(controls.size) { controls[it].toByte() })
        suspend fun emit(bytes: ByteArray) = input.send(bytes)

        suspend fun emitAndAwaitRead(text: String) {
            val bytes = text.encodeToByteArray()
            emit(bytes)
            while (consumed.receive() !== bytes) continue
        }

        suspend fun expectText(text: String) = assertEquals(text, transferWrites.receive().decodeToString())
        suspend fun expectControl(byte: Int) = assertContentEquals(byteArrayOf(byte.toByte()), transferWrites.receive())
        suspend fun expectPacket(sequence: Int, data: ByteArray, size: Int) =
            assertContentEquals(packet(sequence, data, size), transferWrites.receive())

        fun assertNoTransferWrites() = assertTrue(transferWrites.tryReceive().isFailure)

        suspend fun startRead(path: String, length: Int) {
            expectText("\$YUP=$path\n")
            emit("ok\r\n")
            expectControl(CRC_REQUEST)
            emit(packet(0, header(path, length), 128))
            expectControl(ACK)
        }
    }

    private companion object {
        const val ACK = 6
        const val EOT = 4
        const val NAK = 21
        const val CAN = 24
        const val CRC_REQUEST = 67

        fun header(path: String, size: Int) = "$path\u0000$size\u0000".encodeToByteArray()

        fun packet(sequence: Int, payload: ByteArray, size: Int): ByteArray {
            val packet = ByteArray(size + 5)
            packet[0] = if (size == 128) 1 else 2
            packet[1] = sequence.toByte()
            packet[2] = sequence.inv().toByte()
            payload.copyInto(packet, destinationOffset = 3)
            // Independent bit-at-a-time CRC-16/XMODEM reference.
            var crc = 0
            for (index in 3 until size + 3) {
                val byte = packet[index].toInt() and 0xff
                for (bit in 7 downTo 0) {
                    val feedback = ((crc ushr 15) xor (byte ushr bit)) and 1
                    crc = ((crc shl 1) and 0xffff) xor (feedback * 0x1021)
                }
            }
            packet[size + 3] = (crc ushr 8).toByte()
            packet[size + 4] = crc.toByte()
            return packet
        }
    }
}
