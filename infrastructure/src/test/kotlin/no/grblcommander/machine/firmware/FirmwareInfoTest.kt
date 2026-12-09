package no.grblcommander.machine.firmware

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.machine.firmware.OptionKey.NewOpt
import no.grblcommander.machine.firmware.OptionKey.OptField
import no.grblcommander.machine.firmware.OptionKey.OptFlag
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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
        assertEquals(
            mapOf<OptionKey, Any?>(OptFlag("V") to true, OptField(1) to 35, OptField(2) to 1024),
            partial.optionValues(),
        )
        assertEquals(
            "Spindle supports variable RPM",
            partial.options.single { it.key == OptFlag("V") }.key.description,
        )
        assertNull(partial.plugins)
        assertTrue(partial.axes.isEmpty())
        assertNull(partial.auxIO)

        val extended = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit(
            "[VER:1.1f.20241114:]\r\n[OPT:VN+02,35,1024,4,0]\n[AXS:4:XYZA]\n" +
                "[NEWOPT:ENUMS,RT+,SD,ATC=0,FutureFlag,TMC=2209,V=plugin]\n[FIRMWARE:grblHAL]\n[AUX IO:4,2,0,1]\n" +
                "[PLUGIN:SDCARD v1.14]\n[PLUGIN:FS stream v1.17]\n",
        )
        session.state.first { it.lastMessage == "[PLUGIN:FS stream v1.17]" }
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertEquals("grblHAL", report.name)
        assertEquals("1.1f.20241114", report.version)
        assertEquals(
            mapOf<OptionKey, Any?>(
                OptFlag("V") to true, OptFlag("N") to true, OptFlag("+") to true, OptFlag("0") to true, OptFlag("2") to true,
                NewOpt("ENUMS") to true, NewOpt("RT+") to true, NewOpt("SD") to true,
                OptionKey.AutomaticToolChanger to "0", NewOpt("FutureFlag") to true,
                NewOpt("TMC") to "2209", NewOpt("V") to "plugin",
                OptionKey.PlannerBufferSize to 35, OptionKey.RxBufferSize to 1024,
                OptionKey.AxisCount to 4, OptionKey.ToolCount to 0,
            ),
            report.optionValues(),
        )
        assertEquals(1, report.options.count { it.key == OptionKey.VariableSpindleRPM })
        assertTrue(report.enabled(OptFlag("V")))
        assertEquals("plugin", report.option<String>(NewOpt("V")))
        assertEquals(0, report.option<Int>(OptionKey.ToolCount))
        assertNull(report.option<String>(OptionKey.ToolCount))
        assertFalse(report.enabled(OptionKey.ToolCount))
        assertEquals("0", report.option<String>(OptionKey.AutomaticToolChanger))
        assertFalse(report.enabled(OptionKey.AutomaticToolChanger))
        assertEquals(
            OptionKey.AutomaticToolChanger.description,
            report.options.single { it.key == NewOpt("ATC") }.key.description,
        )
        assertEquals(listOf(FirmwarePlugin("SDCARD", "1.14"), FirmwarePlugin("FS stream", "1.17")), report.plugins)
        assertEquals(listOf("X", "Y", "Z", "A"), report.axes)
        assertEquals(AuxIO(digitalInputs = 4, digitalOutputs = 2, analogInputs = 0, analogOutputs = 1), report.auxIO)
        assertFalse(extended.isCompleted)
        transport.emit("ok\n")
        assertTrue(extended.await().accepted)
        assertEquals(report, session.firmwareInfo)
    }

    @Test fun `known extended options carry descriptions regardless of report order`() = scenario { session, transport ->
        val buildInfo = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        val codes = "ENUMS,RT+,HOME,ES,EXPR,ATC,SED,ETH,SD,YM"
        transport.emit("[VER:1.1f.20241114:]\n[NEWOPT:$codes]\n[FIRMWARE:grblHAL]\nok\n")
        assertTrue(buildInfo.await().accepted)

        val info: FirmwareInfo = session.firmwareInfo
        assertEquals("grblHAL", info.name)
        assertEquals("1.1f.20241114", info.version)
        val knownKeys = setOf(
            OptionKey.EnumerationCommands, OptionKey.LegacyRealtimeCommandsEnabled, OptionKey.HomingEnabled,
            OptionKey.EmergencyStopInput, OptionKey.GCodeExpressions, OptionKey.AutomaticToolChanger,
            OptionKey.SettingDescriptions, OptionKey.Ethernet, OptionKey.SDCard, OptionKey.YModem,
        )
        assertEquals(knownKeys, info.options.map { assertIs<NewOpt>(it.key) }.toSet())
        assertTrue(info.options.all { it.key.description != null && it.key.index == null && it.value == true })
        assertTrue(info.enabled(OptionKey.AutomaticToolChanger))
        assertNull(info.plugins)

        val reordered = "[NEWOPT:${codes.split(',').reversed().joinToString(",")}]"
        transport.emit("$reordered\n")
        session.state.first { it.lastMessage == reordered }
        assertEquals(info.options, session.firmwareInfo.options)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `successive build replies update reported fields and retain the rest`() = scenario { session, transport ->
        val first = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[OPT:VN,35,1024,3,12]\n[FIRMWARE:grblHAL]\n[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\nok\n")
        assertTrue(first.await().accepted)
        val initial = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        val plugins = listOf(FirmwarePlugin("SDCARD", "1.14"))
        assertEquals(plugins, initial.plugins)
        assertEquals(
            mapOf<OptionKey, Any?>(
                OptFlag("V") to true, OptFlag("N") to true, NewOpt("SD") to true,
                OptField(1) to 35, OptField(2) to 1024, OptField(3) to 3, OptField(4) to 12,
            ),
            initial.optionValues(),
        )

        val basic = async { session.executeLine("\$I") }
        assertEquals("\$I\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\n[OPT:N,40,2048]\nok\n")
        assertTrue(basic.await().accepted)
        val retainedOptions = setOf<FirmwareOption<*>>(
            FirmwareOption(OptionKey.LineNumbers, true),
            FirmwareOption(OptionKey.PlannerBufferSize, 40),
            FirmwareOption(OptionKey.RxBufferSize, 2048),
            FirmwareOption(OptionKey.AxisCount, 3),
            FirmwareOption(OptionKey.ToolCount, 12),
        )
        val updatedBuffers = initial.copy(
            version = "1.1g",
            options = retainedOptions + FirmwareOption(NewOpt("SD"), true),
        )
        assertEquals(updatedBuffers, session.firmwareInfo)

        val malformedPlugin = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\n[NEWOPT:RT+]\n[PLUGIN:Missing build number]\nok\n")
        assertTrue(malformedPlugin.await().accepted)
        assertEquals(
            updatedBuffers.copy(options = retainedOptions + FirmwareOption(NewOpt("RT+"), true)),
            session.firmwareInfo,
        )

        val update = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1g:]\n[NEWOPT:]\n[PLUGIN:SDCARD v1.15]\n[PLUGIN:SDCARD v1.15]\nok\n")
        assertTrue(update.await().accepted)
        assertEquals(
            updatedBuffers.copy(options = retainedOptions, plugins = listOf(FirmwarePlugin("SDCARD", "1.15"))),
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
        assertTrue(before.options.isEmpty())
        assertFalse(before.enabled(OptionKey.SDCard))
        assertNull(before.option<Int>(OptionKey.ToolCount))
        assertNull(before.plugins)
        assertTrue(before.axes.isEmpty())
        assertNull(before.auxIO)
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

    @Test fun `firmware snapshots distinguish changes in reported axis order`() = scenario { session, transport ->
        transport.emit("[AXS:3:XYZ]\n")
        session.state.first { it.lastMessage == "[AXS:3:XYZ]" }
        val original = assertIs<FirmwareInfo.Report>(session.firmwareInfo)

        transport.emit("[AXS:3:XZY]\n")
        session.state.first { it.lastMessage == "[AXS:3:XZY]" }
        val reordered = assertIs<FirmwareInfo.Report>(session.firmwareInfo)

        assertEquals(listOf("X", "Y", "Z"), original.axes)
        assertEquals(listOf("X", "Z", "Y"), reordered.axes)
        assertNotEquals(original, reordered)
    }

    @Test fun `malformed firmware tags leave their fields unknown`() = scenario { session, transport ->
        val extended = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit(
            "[VER::]\n[OPT:,bad,256,-1,2147483648]\n[AXS:4:XYZ]\n[NEWOPT:SD]\n" +
                "[AUX IO:2,,0,1]\n[PLUGIN:Missing build number]\nok\n",
        )
        assertTrue(extended.await().accepted)
        val report = assertIs<FirmwareInfo.Report>(session.firmwareInfo)
        assertNull(report.version)
        assertNull(report.plugins)
        assertEquals(mapOf<OptionKey, Any?>(NewOpt("SD") to true, OptField(2) to 256), report.optionValues())
        assertTrue(report.axes.isEmpty())
        assertNull(report.auxIO)
    }

    @Test fun `invalid auxiliary IO records preserve the last valid counts`() = scenario { session, transport ->
        val valid = "[AUX IO:4,2,0,1]"
        transport.emit("$valid\n")
        session.state.first { it.lastMessage == valid }
        val counts = AuxIO(digitalInputs = 4, digitalOutputs = 2, analogInputs = 0, analogOutputs = 1)
        assertEquals(counts, session.firmwareInfo.auxIO)

        for (line in listOf("[AUX IO:abc]", "[AUX IO:4,2,abc,1]", "[AUX IO:4,2,-1,1]", "[AUX IO:4,2,0,1,2]")) {
            transport.emit("$line\n")
            session.state.first { it.lastMessage == line }
            assertEquals(counts, session.firmwareInfo.auxIO, line)
        }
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
        assertEquals(mapOf<OptionKey, Any?>(NewOpt("SD") to true), report.optionValues())
        assertEquals(listOf(FirmwarePlugin("SDCARD", "1.14")), report.plugins)
        assertTrue(transport.writes.tryReceive().isFailure)
    }

    @Test fun `soft reset retains the firmware report on the same connection`() = scenario { session, transport ->
        val query = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n[AXS:3:XYZ]\n[NEWOPT:ENUMS]\n[AUX IO:2,1,0,0]\n[PLUGIN:SDCARD v1.14]\nok\n")
        assertTrue(query.await().accepted)
        val before = assertIs<FirmwareInfo.Report>(session.firmwareInfo)

        assertIs<RealtimeOutcome.Success>(session.reset())
        assertEquals("\u0018", transport.writes.receive())
        assertEquals("?", transport.writes.receive())
        assertEquals(before, session.firmwareInfo)
        assertEquals(1, transport.connectCount)
    }
}

private fun FirmwareInfo.optionValues(): Map<OptionKey, Any?> = options.associate { it.key to it.value }
