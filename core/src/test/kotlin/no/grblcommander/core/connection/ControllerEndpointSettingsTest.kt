package no.grblcommander.core.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import no.grblcommander.machine.transport.serial.SerialConfiguration

class ControllerEndpointSettingsTest {
    private fun roundTrip(endpoint: ControllerEndpoint): ControllerEndpoint? {
        val record = ControllerEndpointRecord.encode(ControllerEndpointDraft.from(endpoint))
        return ControllerEndpointRecord.decodeDraft(record)?.endpoint()
    }

    @Test fun `TCP port round trips without a fixed port`() {
        for (port in listOf(1, 65535, 4321)) {
            val endpoint = ControllerEndpoint.Tcp("controller.local", port)
            assertEquals(endpoint, roundTrip(endpoint))
        }
    }

    @Test fun `serial defaults and every advanced option round trip including unavailable device`() {
        for (stop in SerialConfiguration.StopBits.entries) {
            for (parity in SerialConfiguration.Parity.entries) {
                for (flow in SerialConfiguration.FlowControl.entries) {
                    for (line in listOf(false, true)) {
                        val endpoint = ControllerEndpoint.Serial(SerialConfiguration(
                            "COM987", 230400, 7, stop, parity, flow, dtr = line, rts = !line,
                        ))
                        assertEquals(endpoint, roundTrip(endpoint))
                    }
                }
            }
        }
        val defaults = ControllerEndpointDraft(serialPort = "/dev/absent-device").endpoint()
        assertEquals(ControllerEndpoint.Serial(SerialConfiguration("/dev/absent-device")), defaults)
        assertTrue((defaults as ControllerEndpoint.Serial).configuration.dtr)
        assertFalse(defaults.configuration.rts)
        assertEquals(defaults, roundTrip(defaults))
    }

    @Test fun `invalid stored records leave endpoint unselected`() {
        val valid = ControllerEndpointRecord.encode(ControllerEndpointDraft(serialPort = "COM3"))
        for (record in listOf(
            "", "garbage", valid.replace("115200", "-1"), valid.replace("COM3", ""),
            valid.replace("SERIAL", "OTHER"), valid.replace("BASIC", "UNKNOWN"),
            valid.replace("NONE", "OTHER"), valid.replace("true", "invalid"),
            valid.replace("version", "unsupported"), valid.replace("parserState", "missing"),
            valid.replace(""""version": 1""", """"version": 99"""),
        )) assertNull(ControllerEndpointRecord.decodeDraft(record), record)
    }

    @Test fun `post-connect choices round trip for both transports`() {
        val decoded = ControllerEndpoint.Serial(SerialConfiguration("COM3", dtr = false))
        for (firmware in PostConnectActions.FirmwareInfo.entries) for (flag in listOf(false, true)) {
            val actions = PostConnectActions(flag, firmware, flag, !flag)
            for (endpoint in listOf(ControllerEndpoint.Tcp("localhost", 1234, actions), decoded.copy(postConnect = actions))) {
                assertEquals(endpoint, roundTrip(endpoint))
                assertEquals(endpoint, ControllerEndpointDraft.from(endpoint).endpoint())
            }
        }
    }

    @Test fun `complete saved draft retains both transports and invalid JSON falls back`() {
        val draft = ControllerEndpointDraft(
            transport = ControllerEndpointDraft.Transport.TCP, host = "localhost", tcpPort = "1234",
            serialPort = "COM42", baudRate = "230400", dtr = false,
            postConnect = PostConnectActions(parameters = false),
        )
        val record = ControllerEndpointRecord.encode(draft)
        assertEquals(draft, ControllerEndpointRecord.decodeDraft(record))
        assertNull(ControllerEndpointRecord.decodeDraft(record.replace("false", "invalid")))
        assertNull(ControllerEndpointRecord.decodeDraft(record.replace("host", "unknown")))
    }

    @Test fun `draft validates only selected transport and accepts manual Windows and Linux devices`() {
        for (device in listOf("COM3", "/dev/ttyACM0", "/dev/ttyUSB0", "/dev/serial/by-id/usb-test")) {
            val endpoint = ControllerEndpointDraft(serialPort = device).endpoint()
            assertEquals(endpoint, ControllerEndpointDraft.from(endpoint).endpoint())
        }
        for (host in listOf("localhost", "controller.local", "192.168.1.20", "::1", "[2001:db8::1]")) {
            val endpoint = ControllerEndpointDraft(ControllerEndpointDraft.Transport.TCP, host, "1234").endpoint()
            assertEquals(endpoint, ControllerEndpointDraft.from(endpoint).endpoint())
        }
        for (host in listOf("", "   ", "host name", "host\n", "tcp://host", "host/path", "host?query", "host:1234")) {
            assertFailsWith<IllegalArgumentException>(host) { ControllerEndpoint.Tcp(host, 1234) }
        }
        for (port in listOf("", "-1", "0", "65536", "abc", "1.5", "9999999999999")) {
            assertFailsWith<IllegalArgumentException>(port) {
                ControllerEndpointDraft(ControllerEndpointDraft.Transport.TCP, "localhost", port).endpoint()
            }
        }
        for (draft in listOf(
            ControllerEndpointDraft(), ControllerEndpointDraft(serialPort = "COM\n3"),
            ControllerEndpointDraft(serialPort = "COM3", baudRate = "0"),
            ControllerEndpointDraft(serialPort = "COM3", baudRate = "fast"),
            ControllerEndpointDraft(serialPort = "COM3", dataBits = "4"),
            ControllerEndpointDraft(serialPort = "COM3", dataBits = "9"),
        )) assertFailsWith<IllegalArgumentException> { draft.endpoint() }
    }
}
