package no.grblcommander.machine.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FirmwareInformationTest {
    private fun scenario(
        commandTimeout: Duration = 1.seconds,
        test: suspend CoroutineScope.(GrblMachineSession, InMemoryTransport) -> Unit,
    ) = runBlocking {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this, commandTimeout = commandTimeout)
            try {
                session.connect()
                assertEquals("?", transport.writes.receive())
                assertEquals(FirmwareInformation.NotQueried, session.state.value.firmwareInformation)
                test(session, transport)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun `basic information stays partial until an extended reply is acknowledged`() = scenario { session, transport ->
        val basic = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f.20241114:local build:comment]\n[OPT:V,35,1024]\nok\n")
        assertTrue(basic.await().accepted)
        val partial = assertIs<FirmwareInformation.Report>(session.state.value.firmwareInformation)
        assertEquals("1.1f.20241114", partial.version)
        assertNull(partial.name)
        assertNull(partial.options)
        assertNull(partial.plugins)
        assertFalse(partial.extended)

        val extended = async { session.queryExtendedFirmwareInformation() }
        assertEquals("\$I+\n", transport.writes.receive())
        val concurrent = async(start = CoroutineStart.UNDISPATCHED) { session.queryExtendedFirmwareInformation() }
        transport.emit(
            "[VER:1.1f.20241114:]\r\n[FIRMWARE:grblHAL]\n[NEWOPT:ENUMS,RT+,SD,FutureFlag]\n" +
                "[PLUGIN:SDCARD v1.14]\n[PLUGIN:FS stream v1.17]\n",
        )
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        assertEquals(partial, session.state.value.firmwareInformation)
        transport.emit("ok\n")
        val report = assertIs<FirmwareInformation.Report>(extended.await())
        assertEquals("grblHAL", report.name)
        assertEquals("1.1f.20241114", report.version)
        assertEquals(setOf("ENUMS", "RT+", "SD", "FutureFlag"), report.options)
        assertEquals(listOf(FirmwarePlugin("SDCARD", "1.14"), FirmwarePlugin("FS stream", "1.17")), report.plugins)
        assertTrue(report.extended)
        assertEquals(report, concurrent.await())

        val laterBasic = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f.20241114:]\nok\n")
        assertTrue(laterBasic.await().accepted)
        assertEquals(report, session.state.value.firmwareInformation)
        assertEquals(report, session.queryExtendedFirmwareInformation())
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `on demand discovery waits for the current line and can report zero plugins`() = scenario { session, transport ->
        val other = async { session.executeLine("\$G") }
        assertEquals("\$G\n", transport.writes.receive())
        val discovery = async(start = CoroutineStart.UNDISPATCHED) { session.queryExtendedFirmwareInformation() }
        assertTrue(transport.writes.tryReceive().isFailure)
        transport.emit("[PLUGIN:Unrelated v8]\nok\n")
        assertTrue(other.await().accepted)
        assertEquals("\$I+\n", transport.writes.receive())
        assertEquals(FirmwareInformation.NotQueried, session.state.value.firmwareInformation)
        transport.emit("[FIRMWARE:grblHAL]\n[NEWOPT:]\n[MSG:Notification]\nok\n")
        val report = assertIs<FirmwareInformation.Report>(discovery.await())
        assertEquals(emptyList(), report.plugins)
        assertEquals(emptySet(), report.options)
        assertNull(report.version)
    }

    @Test fun `rejected and malformed replies are distinct from a report with no plugins`() = scenario { session, transport ->
        val partial = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\nok\n")
        partial.await()
        val basic = assertIs<FirmwareInformation.Report>(session.state.value.firmwareInformation)
        for (reply in listOf("[FIRMWARE:wrong]\nerror:20\n", "[VER::]\n[PLUGIN:broken]\nok\n")) {
            val discovery = async { session.queryExtendedFirmwareInformation() }
            assertEquals("\$I+\n", transport.writes.receive())
            transport.emit(reply)
            val failure = assertIs<FirmwareInformation.Unavailable>(discovery.await())
            assertEquals(basic, failure.partialReport)
            assertEquals(failure, session.state.value.firmwareInformation)
        }

        val discovery = async { session.queryExtendedFirmwareInformation() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[PLUGIN:Missing build number]\nok\n")
        val report = assertIs<FirmwareInformation.Report>(discovery.await())
        assertNull(report.plugins)
        assertNull(report.options)
    }

    @Test fun `timeout reports failure and its late reply cannot publish data`() = scenario(200.milliseconds) { session, transport ->
        val discovery = async { session.queryExtendedFirmwareInformation() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n")
        assertIs<FirmwareInformation.Unavailable>(discovery.await())
        assertIs<FirmwareInformation.Unavailable>(session.state.value.firmwareInformation)
        transport.emit("ok\n")
        val drained = session.state.first { it.normalCommandsSynchronized }
        assertIs<FirmwareInformation.Unavailable>(drained.firmwareInformation)
    }

    @Test fun `reset clears the cached report and the next query uses the same connection`() = scenario { session, transport ->
        val first = async { session.queryExtendedFirmwareInformation() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:old:]\nok\n")
        assertEquals("old", assertIs<FirmwareInformation.Report>(first.await()).version)

        assertIs<RealtimeOutcome.Success>(session.reset())
        assertEquals("\u0018", transport.writes.receive())
        assertEquals("?", transport.writes.receive())
        assertEquals(FirmwareInformation.NotQueried, session.state.value.firmwareInformation)

        val refreshed = async { session.queryExtendedFirmwareInformation() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:current:]\nok\n")
        assertEquals("current", assertIs<FirmwareInformation.Report>(refreshed.await()).version)
        assertEquals(1, transport.connectCount)
    }
}
