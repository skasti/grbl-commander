package no.grblcommander.core.connection

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.grblcommander.machine.transport.serial.SerialConfiguration

/** Keep the complete form. Only the selected transport has to be a valid endpoint. */
@Serializable
internal data class ControllerEndpointRecord(
    val version: Int,
    val transport: ControllerEndpointDraft.Transport,
    val tcp: Tcp,
    val serial: Serial,
    val postConnect: PostConnectActions,
) {
    @Serializable
    data class Tcp(val host: String, val port: String)

    @Serializable
    data class Serial(
        val port: String,
        val baudRate: String,
        val dataBits: String,
        val stopBits: SerialConfiguration.StopBits,
        val parity: SerialConfiguration.Parity,
        val flowControl: SerialConfiguration.FlowControl,
        val dtr: Boolean,
        val rts: Boolean,
    )

    private fun draft() = ControllerEndpointDraft(
        transport, tcp.host, tcp.port, serial.port, serial.baudRate, serial.dataBits,
        serial.stopBits, serial.parity, serial.flowControl, serial.dtr, serial.rts, postConnect,
    )

    companion object {
        private const val VERSION = 1
        private val json = Json { prettyPrint = true }

        fun encode(draft: ControllerEndpointDraft): String = with(draft) {
            json.encodeToString(ControllerEndpointRecord(
                VERSION, transport, Tcp(host, tcpPort),
                Serial(serialPort, baudRate, dataBits, stopBits, parity, flowControl, dtr, rts),
                postConnect,
            ))
        }

        fun decodeDraft(record: String?): ControllerEndpointDraft? {
            if (record == null) return null
            return try {
                val saved = json.decodeFromString<ControllerEndpointRecord>(record)
                require(saved.version == VERSION)
                saved.draft().also { it.endpoint() }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
