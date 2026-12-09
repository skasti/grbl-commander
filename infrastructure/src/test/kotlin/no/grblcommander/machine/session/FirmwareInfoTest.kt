package no.grblcommander.machine.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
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

    @Test fun `extended information is visible as the reply arrives`() = scenario { session, transport ->
        val basic = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f.20241114:local build:comment]\n[OPT:V,35,1024]\nok\n")
        assertTrue(basic.await().accepted)
        val partial = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("1.1f.20241114", partial.version)
        assertNull(partial.name)
        assertNull(partial.options)
        assertNull(partial.plugins)

        val extended = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit(
            "[VER:1.1f.20241114:]\r\n[FIRMWARE:grblHAL]\n[NEWOPT:ENUMS,RT+,SD,FutureFlag]\n" +
                "[PLUGIN:SDCARD v1.14]\n[PLUGIN:FS stream v1.17]\n",
        )
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("grblHAL", report.name)
        assertEquals("1.1f.20241114", report.version)
        assertEquals(setOf("ENUMS", "RT+", "SD", "FutureFlag"), report.options)
        assertEquals(listOf(FirmwarePlugin("SDCARD", "1.14"), FirmwarePlugin("FS stream", "1.17")), report.plugins)
        assertFalse(extended.isCompleted)
        transport.emit("ok\n")
        assertTrue(extended.await().accepted)
        assertEquals(report, session.firmwareInfo)
    }

    @Test fun `ordinary build info replies can contain extended fields`() = scenario { session, transport ->
        val buildInfo = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1f.20241114:]\n[NEWOPT:ENUMS,RT+]\n[FIRMWARE:grblHAL]\nok\n")
        assertTrue(buildInfo.await().accepted)

        val info: FirmwareInfo = session.firmwareInfo
        assertEquals("grblHAL", info.name)
        assertEquals("1.1f.20241114", info.version)
        assertEquals(setOf("ENUMS", "RT+"), info.options)
        assertNull(info.plugins)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `successive build replies update reported fields and retain the rest`() = scenario { session, transport ->
        val first = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[FIRMWARE:grblHAL]\n[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\nok\n")
        assertTrue(first.await().accepted)
        val initial = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        val plugins = listOf(FirmwarePlugin("SDCARD", "1.14"))
        assertEquals(plugins, initial.plugins)

        val basic = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\nok\n")
        assertTrue(basic.await().accepted)
        assertEquals(initial.copy(version = "1.1g"), session.firmwareInfo)

        val malformedPlugin = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\n[NEWOPT:RT+]\n[PLUGIN:Missing build number]\nok\n")
        assertTrue(malformedPlugin.await().accepted)
        assertEquals(initial.copy(version = "1.1g", options = setOf("RT+")), session.firmwareInfo)

        val update = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\n[NEWOPT:]\n[PLUGIN:SDCARD v1.15]\n[PLUGIN:SDCARD v1.15]\nok\n")
        assertTrue(update.await().accepted)
        assertEquals(
            initial.copy(version = "1.1g", options = emptySet(), plugins = listOf(FirmwarePlugin("SDCARD", "1.15"))),
            session.firmwareInfo,
        )
        assertEquals(plugins, initial.plugins)
    }

    @Test fun `firmware tags are observed without an outstanding command`() = scenario { session, transport ->
        transport.emit("[FIRMWARE:grblHAL]\n")
        session.state.first { it.lastMessage == "[FIRMWARE:grblHAL]" }
        val partial = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("grblHAL", partial.name)
        assertNull(partial.version)
        transport.emit("[VER:1.1f:]\n[MSG:Notification]\n[PLUGIN:FS stream v1.17]\n")
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("1.1f", report.version)
        assertEquals(listOf(FirmwarePlugin("FS stream", "1.17")), report.plugins)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `firmware reads are passive and rejected queries retain observed fields`() = scenario { session, transport ->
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

        val extended = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\nerror:20\n")
        assertEquals(20, extended.await().errorCode)
        assertEquals("1.1f", session.firmwareInfo.version)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `malformed firmware tags leave their fields unknown`() = scenario { session, transport ->
        val extended = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER::]\n[NEWOPT:SD]\n[PLUGIN:Missing build number]\nok\n")
        assertTrue(extended.await().accepted)
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertNull(report.version)
        assertNull(report.plugins)
        assertEquals(setOf("SD"), report.options)
    }

    @Test fun `timeout reports command failure while firmware observations continue`() = scenario(200.milliseconds) { session, transport ->
        val command = async { assertFailsWith<TimeoutCancellationException> { session.executeLine("\$I+") } }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n")
        command.await()
        assertEquals("1.1f", session.firmwareInfo.version)
        transport.emit("[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\nok\n")
        session.state.first { it.normalCommandsSynchronized }
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals(setOf("SD"), report.options)
        assertEquals(listOf(FirmwarePlugin("SDCARD", "1.14")), report.plugins)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `soft reset retains the firmware report on the same connection`() = scenario { session, transport ->
        val query = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[NEWOPT:ENUMS]\n[PLUGIN:SDCARD v1.14]\nok\n")
        assertTrue(query.await().accepted)
        val before = assertIs<FirmwareInfo.Report>(session.firmwareInfo)

        assertIs<RealtimeOutcome.Success>(session.reset())
        assertEquals("\u0018", transport.writes.receive())
        assertEquals("?", transport.writes.receive())
        assertEquals(before, session.firmwareInfo)
        assertEquals(1, transport.connectCount)
    }
}
