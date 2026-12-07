package no.grblcommander.machine.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FirmwareInfoTest {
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
                assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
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
        val partial = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("1.1f.20241114", partial.version)
        assertNull(partial.name)
        assertNull(partial.options)
        assertNull(partial.plugins)
        assertFalse(partial.extended)

        val extended = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        val concurrent = async(start = CoroutineStart.UNDISPATCHED) { session.acquireExtendedFirmwareInfo() }
        transport.emit(
            "[VER:1.1f.20241114:]\r\n[FIRMWARE:grblHAL]\n[NEWOPT:ENUMS,RT+,SD,FutureFlag]\n" +
                "[PLUGIN:SDCARD v1.14]\n[PLUGIN:FS stream v1.17]\n",
        )
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        assertEquals(partial, session.firmwareInfo)
        transport.emit("ok\n")
        val report = assertIs<FirmwareInfo.Report>(extended.await())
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
        assertEquals(report, session.firmwareInfo)
        assertEquals(report, session.acquireExtendedFirmwareInfo())
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `extended content in an ordinary build info reply is reused`() = scenario { session, transport ->
        val buildInfo = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f.20241114:]\n[NEWOPT:ENUMS,RT+]\n[FIRMWARE:grblHAL]\nok\n")
        assertTrue(buildInfo.await().accepted)

        val info: FirmwareInfo = session.firmwareInfo
        assertEquals("grblHAL", info.name)
        assertEquals("1.1f.20241114", info.version)
        assertEquals(setOf("ENUMS", "RT+"), info.options)
        assertEquals(emptyList(), info.plugins)
        assertEquals(info, session.acquireExtendedFirmwareInfo())
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `firmware tags identify an acknowledged report independently of the outgoing line`() = scenario { session, transport ->
        val command = async { session.executeLine("\$BUILD") }
        assertEquals("\$BUILD\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[MSG:Notification]\n[PLUGIN:FS stream v1.17]\n")
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
        transport.emit("ok\n")
        assertTrue(command.await().accepted)
        assertEquals("1.1f", session.firmwareInfo.version)
        assertEquals(listOf(FirmwarePlugin("FS stream", "1.17")), session.firmwareInfo.plugins)
    }

    @Test fun `on demand discovery waits for the current line and can report zero plugins`() = scenario { session, transport ->
        val other = async { session.executeLine("\$G") }
        assertEquals("\$G\n", transport.writes.receive())
        val discovery = async(start = CoroutineStart.UNDISPATCHED) { session.acquireExtendedFirmwareInfo() }
        assertTrue(transport.writes.tryReceive().isFailure)
        transport.emit("[PLUGIN:Unrelated v8]\nok\n")
        assertTrue(other.await().accepted)
        assertEquals("\$I+\n", transport.writes.receive())
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
        transport.emit("[VER:1.1f:]\n[FIRMWARE:grblHAL]\n[NEWOPT:]\n[MSG:Notification]\nok\n")
        val report = assertIs<FirmwareInfo.Report>(discovery.await())
        assertEquals(emptyList(), report.plugins)
        assertEquals(emptySet(), report.options)
        assertEquals("1.1f", report.version)
    }

    @Test fun `firmware discovery getters are passive and expose rejection reasons`() = scenario { session, transport ->
        val before = session.firmwareInfo
        assertNull(before.name)
        assertNull(before.version)
        assertNull(before.options)
        assertNull(before.plugins)
        assertTrue(transport.writes.tryReceive().isFailure)

        val buildInfo = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("error:20\n")
        assertEquals(20, buildInfo.await().errorCode)
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)

        val discovery = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("error:20\n")
        val failed: FirmwareInfo = discovery.await()
        val reason = assertIs<FirmwareInfo.Unavailable>(failed).reason
        assertEquals("Controller rejected build information query: error:20", reason)
        assertEquals(reason, assertFailsWith<IllegalStateException> { failed.name }.message)
        assertEquals(reason, assertFailsWith<IllegalStateException> { failed.version }.message)
        assertEquals(reason, assertFailsWith<IllegalStateException> { failed.options }.message)
        assertEquals(reason, assertFailsWith<IllegalStateException> { failed.plugins }.message)
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `rejected and malformed replies are distinct from a report with no plugins`() = scenario { session, transport ->
        val partial = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\nok\n")
        partial.await()
        val basic = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        for (reply in listOf(
            "[VER:wrong:]\n[NEWOPT:SD]\nerror:20\n",
            "[VER::]\n[PLUGIN:broken]\nok\n",
            "[VER:1.1f:]\nok\n",
        )) {
            val discovery = async { session.acquireExtendedFirmwareInfo() }
            assertEquals("\$I+\n", transport.writes.receive())
            transport.emit(reply)
            val failure = assertIs<FirmwareInfo.Unavailable>(discovery.await())
            assertEquals(basic, failure.partialReport)
            assertEquals(basic, session.firmwareInfo)
        }

        val discovery = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[NEWOPT:SD]\n[PLUGIN:Missing build number]\nok\n")
        val report = assertIs<FirmwareInfo.Report>(discovery.await())
        assertNull(report.plugins)
        assertEquals(setOf("SD"), report.options)
    }

    @Test fun `timeout reports failure and its late reply cannot publish data`() = scenario(200.milliseconds) { session, transport ->
        val discovery = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n")
        assertIs<FirmwareInfo.Unavailable>(discovery.await())
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
        transport.emit("[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\nok\n")
        session.state.first { it.normalCommandsSynchronized }
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
    }

    @Test fun `reset clears the cached report and the next query uses the same connection`() = scenario { session, transport ->
        val first = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:old:]\n[NEWOPT:ENUMS]\nok\n")
        assertEquals("old", assertIs<FirmwareInfo.Report>(first.await()).version)

        assertIs<RealtimeOutcome.Success>(session.reset())
        assertEquals("\u0018", transport.writes.receive())
        assertEquals("?", transport.writes.receive())
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)

        val refreshed = async { session.acquireExtendedFirmwareInfo() }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:current:]\n[NEWOPT:ENUMS]\nok\n")
        assertEquals("current", assertIs<FirmwareInfo.Report>(refreshed.await()).version)
        assertEquals(1, transport.connectCount)
    }
}
