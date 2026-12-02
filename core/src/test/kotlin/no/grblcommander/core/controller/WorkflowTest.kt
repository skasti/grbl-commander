package no.grblcommander.core.controller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.core.connection.PostConnectActions
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.RealtimeCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class WorkflowTest {
    private fun scenario(
        block: suspend CoroutineScope.(Controller, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val controller = Controller(this)
            try {
                val transport = ConnectionTestTransport()
                controller.connect(GrblMachineSession(transport, this))
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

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
            val controller = Controller(this)
            try {
                val transport = ConnectionTestTransport()
                val session = GrblMachineSession(transport, this)
                val actions = PostConnectActions(resetController = true)
                assertFailsWith<IllegalStateException> { controller.connect(session, actions) }
                assertEquals(0, transport.connectCount)
                controller.connect(session, actions, Controller.ConnectionIntent.STARTUP)
                val setup = assertNotNull(controller.latestPostConnect.value)
                assertSame(setup, controller.activeOperation.value)
                assertEquals("\$I\n", transport.nextNonStatusWrite())
                transport.emit("error:20\n")
                assertEquals("\$#\n", transport.nextNonStatusWrite())
                transport.emit("ok\n")
                assertEquals("\$G\n", transport.nextNonStatusWrite())
                transport.emit("ok\n")
                setup.awaitFinished()
                assertEquals(
                    listOf("Controller reset skipped: startup has no operator consent.",
                        "\$I rejected: error:20.", "\$# acknowledged.", "\$G acknowledged."),
                    setup.awaitResult(),
                )
            } finally {
                controller.close()
            }
        }
    }

    @Test fun configuredResetKeepsSetupReservedAndStartsQueriesOnItsNewEpoch() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val session = GrblMachineSession(transport, this)
        controller.connect(session, PostConnectActions(resetController = true), resetConfirmed = true)
        val setup = assertNotNull(controller.latestPostConnect.value)
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        assertSame(setup, controller.activeOperation.value)
        assertFailsWith<IllegalStateException> { controller.executeLine("G4 P0") }
        assertFailsWith<IllegalStateException> { controller.sendRealtime(RealtimeCommand.CYCLE_START) }
        transport.emit("ok\n")
        assertEquals("\$#\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\$G\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("Controller reset synchronized.", setup.awaitResult().first())
    }

    @Test fun alarmAfterConfiguredResetInvalidatesTheReturnedQueryEpoch() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val real = GrblMachineSession(transport, this)
        val session = object : MachineSession by real {
            override suspend fun resetAndGetEpoch(): Long {
                val synchronizedEpoch = real.resetAndGetEpoch()
                transport.emit("ALARM:11\n")
                real.state.first { it.alarmCode == 11 }
                return synchronizedEpoch
            }
        }
        controller.connect(session, PostConnectActions(resetController = true), resetConfirmed = true)
        val setup = assertNotNull(controller.latestPostConnect.value)
        setup.awaitFinished()
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        assertTrue(setup.awaitResult().last().contains("Remaining queries skipped"))
    }

    @Test fun operatorResetInvalidatesSetupAndSkipsRemainingQueries() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        controller.connect(GrblMachineSession(transport, this), PostConnectActions())
        val setup = assertNotNull(controller.latestPostConnect.value)
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        controller.reset()
        assertEquals("\u0018", transport.nextNonStatusWrite())
        assertTrue(setup.awaitResult().single().contains("Remaining queries skipped"))
        assertNull(controller.activeOperation.value)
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

    @Test fun missingQueryReplyEndsSetupEvenAfterItsReplyArrivesLate() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val session = GrblMachineSession(transport, this, commandTimeout = 150.milliseconds)
        controller.connect(session, PostConnectActions())
        val setup = assertNotNull(controller.latestPostConnect.value)
        assertEquals("\$I\n", transport.nextNonStatusWrite())
        setup.awaitFinished()
        controller.state.first { !it.normalCommandsSynchronized }
        transport.emit("ok\n")
        controller.state.first { it.normalCommandsSynchronized }
        assertTrue(transport.drainWrites().all { it == "?" })
        assertTrue(setup.awaitResult().single().contains("Remaining queries skipped"))
    }
}
