package no.grblcommander.core.connection

import java.util.UUID
import java.util.prefs.Preferences
import kotlinx.coroutines.runBlocking
import no.grblcommander.configuration.ControllerEndpointPreferences
import no.grblcommander.machine.transport.serial.SerialConfiguration
import kotlin.test.*

class ControllerSettingsTest {
    private class Fixture {
        val node = Preferences.userRoot().node("no/grblcommander/tests/${UUID.randomUUID()}")
        val settings = ControllerSettings(ControllerEndpointPreferences(node))
        val draft = ControllerEndpointDraft(ControllerEndpointDraft.Transport.TCP, "localhost", "4321")
    }

    private fun fixture(test: suspend Fixture.() -> Unit) = runBlocking<Unit> {
        val fixture = Fixture()
        try { fixture.test() } finally { fixture.node.removeNode(); Preferences.userRoot().flush() }
    }

    @Test fun `legacy preference record loads into core configuration and survives an application restart`() = fixture {
        node.put("endpoint", "version=1\ntransport=SERIAL\ndevice=COM8\nbaud=230400\nbits=7\nstop=TWO\nparity=EVEN\nflow=RTS_CTS\ndtr=true\nrts=false")
        val legacy = ControllerEndpoint.Serial(SerialConfiguration(
            "COM8", 230400, 7, SerialConfiguration.StopBits.TWO, SerialConfiguration.Parity.EVEN,
            SerialConfiguration.FlowControl.RTS_CTS, dtr = true, rts = false,
        ))
        assertEquals(legacy, settings.load().endpoint())
        assertEquals(legacy, settings.configuration.value)
        settings.save(draft)
        assertEquals(draft.endpoint(), settings.configuration.value)
        val restarted = ControllerSettings(ControllerEndpointPreferences(
                Preferences.userRoot().node(node.absolutePath()),
            ))
            assertNull(restarted.configuration.value)
            assertEquals(draft, restarted.load())
            assertEquals(draft.endpoint(), restarted.configuration.value)
    }

    @Test fun `invalid loaded data clears configured endpoint and invalid edits leave saved configuration intact`() = fixture {
        settings.save(draft)
        val record = node.get("endpoint", null)
        assertFailsWith<IllegalArgumentException> { settings.save(draft.copy(tcpPort = "0")) }
        assertEquals(draft.endpoint(), settings.configuration.value)
        assertEquals(record, node.get("endpoint", null))
        node.put("endpoint", "version=1\ntransport=TCP\nhost=localhost\nport=0")
        assertEquals(ControllerEndpointDraft(), settings.load())
        assertNull(settings.configuration.value)
    }
}
