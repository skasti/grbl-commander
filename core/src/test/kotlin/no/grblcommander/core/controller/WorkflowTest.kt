package no.grblcommander.core.controller

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.core.connection.PostConnectActions
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.firmware.FirmwareOption
import no.grblcommander.machine.firmware.FirmwarePlugin
import no.grblcommander.machine.firmware.OptionKey
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome

class WorkflowTest {
    private fun scenario(
        block: suspend CoroutineScope.(DefaultController, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val controller = DefaultController(this)
            try {
                val transport = ConnectionTestTransport()
                controller.connect(GrblMachineSession(transport, this))
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    private suspend fun Controller.awaitTraffic(predicate: (CommunicationEvent) -> Boolean): CommunicationEvent =
        traffic.onSubscription { diagnosticSnapshot().forEach { emit(it) } }
            .first { predicate(it.event) }.event

    @Test fun manualReturnsTheCorrelatedReplyAndRequiresANewerReport() = scenario { controller, transport ->
        transport.autoStatus = false
        val command = async { controller.executeLine("G4 P0") }
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        assertNotNull(controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI)) }
        transport.emit("error:20\n")
        assertEquals(20, command.await().errorCode)
        assertNull(controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }

        val sequence = controller.state.value.reportSequence
        transport.emit("<Check>\n")
        controller.state.first { it.reportSequence > sequence }
        val checkCommand = async { controller.executeLine("G4 P0") }
        assertEquals("\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertTrue(checkCommand.await().accepted)
    }

    @Test fun listingWorkflowRetainsOwnershipThroughRestoringDirectory() = scenario { controller, transport ->
        val mayRestore = CompletableDeferred<Unit>()
        val workflow = WorkflowOperation { session, epoch, _ ->
            withCommands(session, epoch) {
                val directory = execute("\$CWD").responseLines.single()
                check(execute("\$CD=/jobs").accepted)
                try {
                    execute("\$LS")
                } finally {
                    mayRestore.await()
                    if (canSend) check(execute("\$CD=$directory").accepted)
                }
            }
        }

        controller.run(workflow)
        assertEquals("\$CWD\n", transport.nextNonStatusWrite())
        transport.emit("/saved\nok\n")
        assertEquals("\$CD=/jobs\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\$LS\n", transport.nextNonStatusWrite())
        transport.emit("error:20\n")
        assertSame(workflow, controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
        assertFailsWith<IllegalStateException> { controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI)) }
        mayRestore.complete(Unit)
        assertEquals("\$CD=/saved\n", transport.nextNonStatusWrite())
        assertSame(workflow, controller.activeOperation.value)
        transport.emit("ok\n")
        assertEquals(20, workflow.awaitResult().errorCode)
        assertNull(controller.activeOperation.value)
    }

    @Test fun startupSuppressesResetAndContinuesAfterAQueryRejection() = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val controller = DefaultController(this)
            try {
                val transport = ConnectionTestTransport()
                val session = GrblMachineSession(transport, this)
                val actions = PostConnectActions(resetController = true)
                assertFailsWith<IllegalStateException> { controller.connect(session, actions) }
                assertEquals(0, transport.connectCount)
                controller.connect(session, actions, Controller.ConnectionIntent.STARTUP)
                assertEquals("\$I\n", transport.nextNonStatusWrite())
                assertNotNull(controller.activeOperation.value)
                transport.emit("error:20\n")
                assertEquals("\$#\n", transport.nextNonStatusWrite())
                transport.emit("ok\n")
                assertEquals("\$G\n", transport.nextNonStatusWrite())
                transport.emit("ok\n")
                controller.activeOperation.first { it == null }
                assertEquals(MachineSnapshot.Connection.CONNECTED, controller.state.value.connection)
                assertNull(controller.storageRoot(assertNotNull(controller.sessionIdentity.value)))
                controller.awaitTraffic { it.direction == CommunicationEvent.Direction.RX && it.text == "error:20" }

                val manual = async { controller.executeLine("G4 P0") }
                assertEquals("G4 P0\n", transport.nextNonStatusWrite())
                transport.emit("ok\n")
                assertTrue(manual.await().accepted)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun ordinaryPostConnectQueryPublishesFullFirmwareInfoForItsSession() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val session = GrblMachineSession(transport, this)
        controller.connect(session, PostConnectActions())
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        transport.emit("[FIRMWARE:grblHAL]\n[VER:1.1f.20241114:]\n[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\nok\n")
        assertEquals("\$#\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\$G\n", transport.nextNonStatusWrite())
        val identity = assertNotNull(controller.sessionIdentity.value)
        assertEquals(MachineSnapshot.Connection.CONNECTING, controller.state.value.connection)
        assertFalse(controller.cycleStart.enabled)
        assertTrue(controller.feedHold.enabled)
        assertTrue(controller.reset.enabled)
        assertNull(controller.storageRoot(identity))
        val modal = "[GC:G0 G58 G17 G21 G90 G94 M5 M9 T0 F0 S0]"
        transport.emit("$modal\nok\n")
        controller.activeOperation.first { it == null }
        assertEquals(MachineSnapshot.Connection.CONNECTED, controller.state.value.connection)
        assertNotNull(controller.storageRoot(identity))
        controller.state.first { it.parserState.activeWorkCoordinateSystem == WorkCoordinateSystem.G58 }
        controller.awaitTraffic { it.direction == CommunicationEvent.Direction.RX && it.text == modal }

        val report = session.firmwareInfo
        assertEquals("grblHAL", report.name)
        assertEquals("1.1f.20241114", report.version)
        assertEquals(setOf(FirmwareOption(OptionKey.NewOpt("SD"), true)), report.options)
        assertEquals(
            listOf(FirmwarePlugin("SDCARD", "1.14")),
            report.plugins?.filter { it.name == "SDCARD" },
        )
        assertTrue(transport.drainWrites().all { it == "?" })

        val replacementTransport = ConnectionTestTransport()
        val replacement = GrblMachineSession(replacementTransport, this)
        controller.connect(replacement)
        assertNull(controller.storageRoot(identity))
        assertNull(controller.storageRoot(assertNotNull(controller.sessionIdentity.value)))
        assertEquals(FirmwareInfo.NotQueried, replacement.firmwareInfo)
        assertEquals(FirmwareInfo.NotQueried, session.firmwareInfo)
        assertTrue(replacementTransport.drainWrites().all { it == "?" })
    }

    @Test fun configuredResetKeepsSetupReservedAndStartsQueriesOnItsNewEpoch() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val session = GrblMachineSession(transport, this)
        controller.connect(session, PostConnectActions(resetController = true), resetConfirmed = true)
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        val setup = assertNotNull(controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
        val rejection = assertIs<RealtimeOutcome.Unavailable>(controller.sendRealtime(RealtimeCommand.CYCLE_START))
        assertEquals("Cycle Start is unavailable during this operation", rejection.reason)
        assertTrue(transport.drainWrites().all { it == "?" })
        transport.emit("ok\n")
        assertEquals("\$#\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\$G\n", transport.nextNonStatusWrite())
        assertSame(setup, controller.activeOperation.value)
        transport.emit("ok\n")
        controller.activeOperation.first { it == null }
        controller.state.first { it.normalCommandsSynchronized }
    }

    @Test fun failedConfiguredResetReleasesSetupAndSkipsQueries() = scenario { controller, _ ->
        val transport = ConnectionTestTransport().apply { autoReset = false }
        val session = GrblMachineSession(transport, this, handshakeTimeout = 500.milliseconds)
        controller.connect(session, PostConnectActions(resetController = true), resetConfirmed = true)
        assertEquals("\u0018", transport.nextNonStatusWrite())

        controller.activeOperation.first { it == null }
        controller.state.first { it.resetRequired }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun alarmAfterConfiguredResetInvalidatesTheReturnedQueryEpoch() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val real = GrblMachineSession(transport, this)
        val session = object : MachineSession by real {
            override suspend fun reset(): RealtimeOutcome {
                val outcome = real.reset()
                transport.emit("ALARM:11\n")
                real.state.first { it.alarmCode == 11 }
                return outcome
            }
        }
        controller.connect(session, PostConnectActions(resetController = true), resetConfirmed = true)
        controller.activeOperation.first { it == null }
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        controller.awaitTraffic { it.direction == CommunicationEvent.Direction.RX && it.text == "ALARM:11" }
    }

    @Test fun operatorResetInvalidatesSetupAndSkipsRemainingQueries() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        controller.connect(GrblMachineSession(transport, this), PostConnectActions())
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        assertNotNull(controller.activeOperation.value)
        controller.reset()
        assertEquals("\u0018", transport.nextNonStatusWrite())
        controller.activeOperation.first { it == null }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun resetSkipsDirectoryRestorationEvenDuringNonCancellableCleanup() = scenario { controller, transport ->
        val cleanupAllowed = CompletableDeferred<Boolean>()
        val workflow = WorkflowOperation { session, epoch, _ ->
            withCommands(session, epoch) {
                check(execute("\$CD=/jobs").accepted)
                try {
                    execute("\$LS")
                } finally {
                    withContext(NonCancellable) {
                        cleanupAllowed.complete(canSend)
                        if (canSend) execute("\$CD=/saved")
                    }
                }
            }
        }
        controller.run(workflow)
        assertEquals("\$CD=/jobs\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\$LS\n", transport.nextNonStatusWrite())
        controller.reset()
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertEquals(false, cleanupAllowed.await())
        assertFailsWith<CommandOutcomeUnknownException> { workflow.awaitResult() }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun externalResetCanProceedWhileWorkflowRetainsItsReservationForCleanup() = scenario { controller, transport ->
        val finishCleanup = CompletableDeferred<Unit>()
        val workflow = WorkflowOperation { session, epoch, _ ->
            withCommands(session, epoch) {
                try {
                    execute("\$I")
                } finally {
                    finishCleanup.await()
                }
            }
        }
        controller.run(workflow)
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        try {
            controller.reset()
            assertEquals("\u0018", transport.nextNonStatusWrite())
            assertSame(workflow, controller.activeOperation.value)
            assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
        } finally {
            finishCleanup.complete(Unit)
        }
        assertFailsWith<CommandOutcomeUnknownException> { workflow.awaitResult() }
        assertNull(controller.activeOperation.value)
    }

    @Test fun interruptedSetupDoesNotResumeOnALateReply() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val session = GrblMachineSession(transport, this)
        controller.connect(session, PostConnectActions())
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        assertNotNull(controller.activeOperation.value).interrupt("Cancel setup")
        controller.activeOperation.first { it == null }
        controller.state.first { !it.normalCommandsSynchronized }
        transport.emit("ok\n")
        controller.state.first { it.normalCommandsSynchronized }
        assertTrue(transport.drainWrites().all { it == "?" })
    }
}
