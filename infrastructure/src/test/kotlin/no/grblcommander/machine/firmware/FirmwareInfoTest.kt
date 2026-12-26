package no.grblcommander.machine.firmware

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.machine.firmware.OptionKey.NewOpt
import no.grblcommander.machine.firmware.OptionKey.OptField
import no.grblcommander.machine.firmware.OptionKey.OptFlag
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.protocol.WorkCoordinateSystem.G54
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirmwareInfoTest {
    @Test fun coordinatesFollowSessionMappingWithoutRelabellingOldReports() = scenario { session, transport ->
        transport.emit("[G54:0,2,3,4,5]\n<Idle|MPos:10,20,30,40,50|WCO:1,2,3,4,5>\n")
        val early = session.state.first { it.status?.fields?.containsKey("WCO") == true }
        assertNull(early.wco[G54][Axis.X])
        assertNull(assertNotNull(early.status).machinePosition[Axis.X])

        transport.emit("[AXS:5:XYZBA]\n")
        val snapshot = session.state.first { it.lastMessage == "[AXS:5:XYZBA]" }
        val status = assertNotNull(snapshot.status)
        assertEquals(0.0, snapshot.wco[G54][Axis.X])
        assertEquals(9.0, status.workPosition[Axis.X])
        assertEquals(10.0, status.machinePosition[Axis.X])
        assertEquals(1.0, status.workCoordinateOffset[Axis.X])
        assertEquals(36.0, status.workPosition[Axis.B])
        assertEquals(50.0, status.machinePosition[Axis.A])
        assertEquals(4.0, snapshot.wco[G54][Axis.B])
        assertNull(snapshot.wco[G54][Axis.U])
        assertTrue(snapshot.wco[WorkCoordinateSystem.G55].isEmpty())
        assertNull(snapshot.wco[WorkCoordinateSystem.G55][Axis.X])
        assertNull(early.wco[G54][Axis.X])
        assertEquals(early.reportedAt, snapshot.reportedAt)

        transport.emit("[AXS:5:XYZFB]\n<Idle|WPos:1,2,3,4,5>\n")
        val changed = session.state.first { it.reportSequence > snapshot.reportSequence }
        val direct = assertNotNull(changed.status)
        val unknown = session.firmwareInfo.reportedAxes[3]
        assertNull(unknown.axis)
        assertEquals(4.0, direct.workPosition[unknown])
        assertEquals(5.0, direct.workPosition[Axis.B])
        assertNull(direct.workPosition[Axis.A])
        assertNull(direct.machinePosition[Axis.B])
        assertNull(direct.workCoordinateOffset[Axis.B])
        assertEquals(4.0, changed.wco[G54][Axis.B])

        transport.emit("[G54:1,2,3,4]\n<Idle|WPos:1,2,3,4|WCO:1,1,1,1>\n")
        val short = session.state.first { it.reportSequence > changed.reportSequence }
        assertNull(short.wco[G54][Axis.B])
        val reading = assertNotNull(short.status)
        assertNull(reading.workPosition[Axis.B])
        assertEquals(2.0, reading.machinePosition[Axis.X])
    }

    private fun scenario(
        test: suspend CoroutineScope.(GrblMachineSession, InMemoryTransport) -> Unit,
    ) = runBlocking {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            val session = GrblMachineSession(transport, this)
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

    @Test fun `unsolicited offsets update only their own systems and preserve effective WCO`() = scenario { session, transport ->
        transport.emit("[AXS:3:XYZ]\n<Idle|MPos:10,20,30|WCS:G54|WCO:1,2,8>\n")
        val before = session.state.first { it.parserState.activeWorkCoordinateSystem == WorkCoordinateSystem.G54 }
        assertNull(session.firmwareInfo.supportedWCOs)
        transport.emit("[G54:1,2,3]\n")
        session.state.first { it.wco[G54][Axis.X] == 1.0 }
        val initialInfo = session.firmwareInfo
        transport.emit("[G59.1:4,-5.5,6,90:30.0]\n")
        val first = session.state.first { it.wco[WorkCoordinateSystem.G59_1][Axis.X] == 4.0 }
        assertEquals(listOf("G54"), initialInfo.supportedWCOs)
        assertEquals(listOf("G54", "G59.1"), session.firmwareInfo.supportedWCOs)
        transport.emit("[G54:7,8,9]\n")
        val updated = session.state.first { it.lastMessage == "[G54:7,8,9]" }
        assertEquals(1.0, first.wco[G54][Axis.X])
        assertEquals(7.0, updated.wco[G54][Axis.X])
        assertEquals(-5.5, updated.wco[WorkCoordinateSystem.G59_1][Axis.Y])
        assertEquals(8.0, assertNotNull(updated.status).workCoordinateOffset[Axis.Z])
        assertEquals(listOf("G54", "G59.1"), session.firmwareInfo.supportedWCOs)
        assertEquals(before.status, updated.status)
        assertEquals(before.parserState, updated.parserState)
        session.close()
        assertTrue(session.state.value.wco[G54].isEmpty())
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
    }

    @Test fun `parameter replies ignore malformed offsets and unrelated records`() = scenario { session, transport ->
        val reply = async { session.executeLine("$#") }
        assertEquals("$#\n", transport.writes.receive())
        transport.emit("[AXS:3:XYZ]\n[G59.3:-1,2]\n[G59.3:3,]\n[G59.2:NaN,2]\n[G55:]\n[G56:1,2\n[G92:0,0]\nok\n")
        assertTrue(reply.await().accepted)
        assertEquals(listOf("G59.3"), session.firmwareInfo.supportedWCOs)
        assertEquals(-1.0, session.state.value.wco[WorkCoordinateSystem.G59_3][Axis.X])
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
                OptionKey.AutomaticToolChanger to false, NewOpt("FutureFlag") to true,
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
        assertEquals(false, report.option<Boolean>(OptionKey.AutomaticToolChanger))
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

        val reordered = "[NEWOPT:${codes.replace("ATC", "ATC=1").split(',').reversed().joinToString(",")}]"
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

    @Test fun `firmware observations continue after caller cancellation`() = scenario { session, transport ->
        val command = async { session.executeLine("\$I+") }
        assertEquals("\$I+\n", transport.writes.receive())
        transport.emit("[VER:1.1f:]\n")
        session.state.first { it.lastMessage == "[VER:1.1f:]" }
        command.cancelAndJoin()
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
