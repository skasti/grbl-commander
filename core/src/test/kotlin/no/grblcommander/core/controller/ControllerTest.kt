package no.grblcommander.core.controller

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import no.grblcommander.core.CONTROLLER_SCENARIO_TIMEOUT
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.commands.CommandOutcomeUnknownException
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.core.controller.ControllerActionException.Reason
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome
import java.io.IOException
import java.time.Instant
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class ControllerTest {
    private fun scenario(block: suspend CoroutineScope.(DefaultController, ConnectionTestTransport) -> Unit) = runBlocking {
        withTimeout(CONTROLLER_SCENARIO_TIMEOUT) {
            val controller = DefaultController(this)
            val transport = ConnectionTestTransport()
            try {
                controller.connect(GrblMachineSession(transport, this))
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun executeLineUsesManualAdmissionUnlessOverridden() = scenario { actual, transport ->
        val controller: Controller = actual
        transport.autoStatus = false
        assertFailsWith<IllegalStateException> { controller.executeLine("G55") { false } }
        report(controller, transport, "Tool")
        assertFailsWith<IllegalStateException> { controller.executeLine("G55") }
        val reply = async { controller.executeLine("G55") { it.usable() && it.status?.executionState == "Tool" } }
        assertEquals("G55\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertTrue(reply.await().accepted)
    }

    @Test fun changeWCSUsesFirmwareObservationsAndExclusiveAdmission() = scenario { controller, transport ->
        transport.autoStatus = false
        val change = controller.changeWCS
        report(controller, transport, "Idle|WCS:G54|WCO:1,2,3")
        assertTrue(change.enabled)
        val request = async { change(WorkCoordinateSystem.G59_2) }
        assertEquals("G59.2\n", transport.nextNonStatusWrite())
        assertFalse(change.enabled)
        assertEquals(Reason.NOT_SENT, assertFailsWith<ControllerActionException> { change(WorkCoordinateSystem.G55) }.reason)
        transport.emit("ok\n")
        request.await()
        assertTrue(change.enabled)
        assertEquals(WorkCoordinateSystem.G54, controller.state.value.parserState.activeWorkCoordinateSystem)
        report(controller, transport, "Tool|WCS:G59.2")
        assertEquals(WorkCoordinateSystem.G59_2, controller.state.value.parserState.activeWorkCoordinateSystem)
        assertTrue(assertNotNull(controller.state.value.status).workCoordinateOffset.isEmpty())
        assertTrue(change.enabled)
        val rejected = async { assertFailsWith<ControllerActionException> { change(WorkCoordinateSystem.G55) } }
        assertEquals("G55\n", transport.nextNonStatusWrite())
        transport.emit("error:20\n")
        assertEquals(Reason.REJECTED, rejected.await().reason)
        assertEquals(WorkCoordinateSystem.G59_2, controller.state.value.parserState.activeWorkCoordinateSystem)
    }

    @Test fun changeWCSRechecksStateAcrossSessions() = scenario { controller, transport ->
        val change = controller.changeWCS
        transport.autoStatus = false
        for (mode in listOf("Run", "Jog", "Hold:0", "Check", "Alarm")) {
            report(controller, transport, mode)
            assertFalse(change.enabled)
            val failure = assertFailsWith<ControllerActionException> { change(WorkCoordinateSystem.G55) }
            assertEquals(Reason.NOT_SENT, failure.reason)
        }
        controller.disconnect()
        assertFalse(change.enabled)
        val replacement = ConnectionTestTransport()
        controller.connect(GrblMachineSession(replacement, this))
        assertTrue(change.enabled)
        replacement.onWrite = { if (it == "G56\n") throw IOException("Handoff failed") }
        val failure = assertFailsWith<ControllerActionException> { change(WorkCoordinateSystem.G56) }
        assertEquals(Reason.UNCONFIRMED, failure.reason)
        assertNull(controller.state.value.parserState.activeWorkCoordinateSystem)
    }

    @Test fun manualActionsDistinguishAdmissionFromFirmwareRejection() = scenario { controller, transport ->
        transport.autoStatus = false
        val home = controller.home
        assertTrue(home.enabled)
        report(controller, transport, "Check")
        assertFalse(home.enabled)
        val disabled = assertFailsWith<ControllerActionException> { home() }
        assertEquals(Reason.NOT_SENT, disabled.reason)
        assertIs<IllegalStateException>(disabled.cause)
        assertTrue(controller.unlock.enabled)
        val unlock = async { assertFailsWith<ControllerActionException> { controller.unlock() } }
        assertEquals("\$X\n", transport.nextNonStatusWrite())
        assertFalse(controller.unlock.enabled)
        transport.emit("error:9\n")
        val rejection = unlock.await()
        assertEquals(Reason.REJECTED, rejection.reason)
        assertEquals("error:9", rejection.message)
        assertTrue(controller.unlock.enabled)
        report(controller, transport, "Idle")
        assertTrue(home.enabled)
        val reply = async { home() }
        assertEquals("\$H\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        reply.await()
    }

    @Test fun manualActionRetainsUncertainWriteAndItsCause() = scenario { controller, transport ->
        val cause = IOException("Handoff failed")
        transport.onWrite = { if (it == "\$H\n") throw cause }
        val failure = assertFailsWith<ControllerActionException> { controller.home() }
        assertEquals(Reason.UNCONFIRMED, failure.reason)
        assertSame(cause, assertIs<CommandOutcomeUnknownException>(failure.cause).cause)
    }

    @Test fun cancellingManualActionPreservesCoroutineCancellation() = scenario { controller, transport ->
        val request = async { controller.home() }
        assertEquals("\$H\n", transport.nextNonStatusWrite())
        request.cancel()
        assertFailsWith<CancellationException> { request.await() }
        assertNull(controller.activeOperation.value)
    }

    @Test fun realtimeActionsRecheckStateAndPreserveOutcomes() = scenario { controller, transport ->
        transport.autoStatus = false
        val start = controller.cycleStart
        assertTrue(start.enabled)
        report(controller, transport, "Run")
        assertFalse(start.enabled)
        assertEquals(Reason.NOT_SENT, assertFailsWith<ControllerActionException> { start() }.reason)
        assertTrue(controller.feedHold.enabled)
        controller.feedHold()
        assertEquals("!", transport.nextNonStatusWrite())
        report(controller, transport, "Hold:0")
        assertTrue(start.enabled)
        start()
        assertEquals("~", transport.nextNonStatusWrite())
        assertTrue(controller.reset.enabled)
        controller.disconnect()
        assertFalse(controller.reset.enabled)
        assertEquals(Reason.NOT_SENT, assertFailsWith<ControllerActionException> { controller.reset() }.reason)
        assertEquals(Reason.NOT_SENT, assertFailsWith<ControllerActionException> { controller.feedHold() }.reason)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun firmwareTracksOnlyTheCurrentSession() = scenario { controller, transport ->
        assertSame(FirmwareInfo.NotQueried, controller.firmwareInfo)
        transport.emit("[AXS:3:XYZ]\n")
        report(controller, transport, "Run")
        assertEquals(listOf("X", "Y", "Z"), controller.firmwareInfo.axes)

        controller.disconnect()
        assertSame(FirmwareInfo.NotQueried, controller.firmwareInfo)
        val replacement = ConnectionTestTransport()
        controller.connect(GrblMachineSession(replacement, this))
        assertSame(FirmwareInfo.NotQueried, controller.firmwareInfo)
        replacement.emit("[AXS:2:ZA]\n")
        report(controller, replacement, "Run")
        assertEquals(listOf("Z", "A"), controller.firmwareInfo.axes)
    }

    @Test fun concurrentAdmissionRetainsWinnerUntilLaterIdle() = scenario { controller, transport ->
        val start = CompletableDeferred<Unit>()
        val contenders = List(2) { GCodeOperation(listOf("G1 X1"), CommandSource.MDI) }
        val accepted = contenders.map { operation ->
            async(Dispatchers.Default) {
                start.await()
                runCatching { controller.run(operation) }.isSuccess
            }
        }
        start.complete(Unit)
        val winner = contenders.zip(accepted.awaitAll()).single { it.second }.first
        assertSame(winner, controller.activeOperation.value)
        assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        winner.progress.first { it.acknowledged == 1 }
        report(controller, transport, "Run")
        assertSame(winner, controller.activeOperation.value)
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, winner.progress.value.phase)
        assertFails { controller.run(winner) }
    }

    @Test fun requestedFeedHoldKeepsQueuedLinesBlockedUntilCycleStartAndFreshStatus() = scenario { controller, transport ->
        transport.autoStatus = false
        val operation = GCodeOperation(listOf("G0 X1", "G0 X2"), CommandSource.Program("program.nc"), bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G0 X1\n", transport.nextNonStatusWrite())

        controller.sendRealtime(RealtimeCommand.FEED_HOLD)
        assertEquals("!", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 1 }
        report(controller, transport, "Run")
        assertTrue(transport.drainWrites().all { it == "?" })

        report(controller, transport, "Hold:0")
        controller.sendRealtime(RealtimeCommand.CYCLE_START)
        assertEquals("~", transport.nextNonStatusWrite())
        assertTrue(transport.drainWrites().all { it == "?" })
        report(controller, transport, "Run")
        assertEquals("N2 G0 X2\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 2 }
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
    }

    @Test fun requestedFeedHoldLetsAnAttemptWaitingForTheWriterFinish() = scenario { controller, transport ->
        transport.autoStatus = false
        val operation = GCodeOperation(listOf("G0 X1", "G0 X2", "G0 X3"), CommandSource.MDI, bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G0 X1\n", transport.nextNonStatusWrite())

        val insideWrite = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        transport.onWrite = { command ->
            if (command == "?") {
                insideWrite.complete(Unit)
                releaseWrite.await()
            }
        }
        val status = launch { controller.sendRealtime(RealtimeCommand.STATUS_QUERY) }
        val hold = try {
            insideWrite.await()
            transport.emit("ok\n")
            // The third line fills the single queue slot after the worker takes the second.
            operation.progress.first { it.enqueued == 3 }
            launch(start = CoroutineStart.UNDISPATCHED) { controller.sendRealtime(RealtimeCommand.FEED_HOLD) }
        } finally {
            releaseWrite.complete(Unit)
        }
        status.join()
        hold.join()
        val writes = List(2) { transport.nextNonStatusWrite() }
        assertEquals(setOf("N2 G0 X2\n", "!"), writes.toSet())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 2 }
        report(controller, transport, "Hold:0")
        assertTrue(transport.drainWrites().all { it == "?" })

        controller.sendRealtime(RealtimeCommand.CYCLE_START)
        assertEquals("~", transport.nextNonStatusWrite())
        report(controller, transport, "Run")
        assertEquals("N3 G0 X3\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 3 }
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
    }

    @Test fun legacyMacroRepliesAllowTheSameProgramToContinueAfterCycleStart() = scenario { controller, transport ->
        transport.autoStatus = false
        val lines = listOf("G65 P200", "G90", "G17", "G21")
        val operation = GCodeOperation(lines, CommandSource.Program("macro.nc"))
        controller.run(operation)
        assertEquals("N1 G65 P200\n", transport.nextNonStatusWrite())
        // Nested files reach EOF while the outer macro is still running.
        transport.emit("ok\n")
        assertEquals("N2 G90\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("N3 G17\n", transport.nextNonStatusWrite())
        report(controller, transport, "Hold:0")
        controller.sendRealtime(RealtimeCommand.CYCLE_START)
        assertEquals("~", transport.nextNonStatusWrite())
        transport.emit("ok\nok\nok\n")
        assertEquals("N4 G21\n", transport.nextNonStatusWrite())
        // No further line can own the last reply, regardless of dispatch timing.
        transport.emit("ok\nok\n")
        report(controller, transport, "Run")
        operation.progress.first { it.acknowledged == lines.size }
        assertSame(operation, controller.activeOperation.value)
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun machineReportedHoldAllowsQueuedProgramDispatch() = scenario { controller, transport ->
        transport.autoStatus = false
        val operation = GCodeOperation(listOf("G0 X0", "G0 X1"), CommandSource.Program("program.nc"), bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G0 X0\n", transport.nextNonStatusWrite())

        report(controller, transport, "Hold:0")
        transport.emit("ok\n")
        assertEquals("N2 G0 X1\n", transport.nextNonStatusWrite())
        assertEquals("Hold:0", controller.state.value.status?.executionState)
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 2 }
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
    }

    @Test fun feedHoldDoesNotSuspendALaterOperation() = scenario { controller, transport ->
        transport.autoStatus = false
        val insideWrite = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        transport.onWrite = { command ->
            if (command == "?") {
                insideWrite.complete(Unit)
                releaseWrite.await()
            }
        }
        val status = launch { controller.sendRealtime(RealtimeCommand.STATUS_QUERY) }
        val operation = GCodeOperation(listOf("G0 X1", "G0 X2"), CommandSource.MDI)
        val hold = try {
            insideWrite.await()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                controller.sendRealtime(RealtimeCommand.FEED_HOLD)
            }
            controller.run(operation)
            waiting
        } finally {
            releaseWrite.complete(Unit)
        }
        status.join()
        hold.join()

        assertEquals("!", transport.nextNonStatusWrite())
        assertEquals("N1 G0 X1\n", transport.nextNonStatusWrite())
        report(controller, transport, "Hold:0")
        transport.emit("ok\n")
        assertEquals("N2 G0 X2\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 2 }
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
    }

    @Test fun feedHoldPreservesTheCauseOfAnUnconfirmedWrite() = scenario { controller, transport ->
        val cause = IOException("Feed Hold handoff failed")
        transport.onWrite = { if (it == "!") throw cause }

        val failure = assertFailsWith<ControllerActionException> { controller.feedHold() }

        assertEquals(Reason.UNCONFIRMED, failure.reason)
        assertSame(cause, failure.cause)
        assertEquals("!", transport.nextNonStatusWrite())
    }

    @Test fun cycleStartRejectsIncompleteHold() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G1 X1", "G1 X2"), CommandSource.MDI, bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())

        report(controller, transport, "Hold:1")
        assertIs<RealtimeOutcome.Unavailable>(controller.sendRealtime(RealtimeCommand.CYCLE_START))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun idleInSameReadAsFinalAckEventuallyCompletesOperation() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        transport.nextNonStatusWrite()
        transport.emit("ok\n<Idle>\n")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
    }

    @Test fun idleBeforeFinalAckCannotCompleteOperation() = scenario { controller, transport ->
        transport.autoStatus = false
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        transport.nextNonStatusWrite()
        transport.emit("<Idle>\nok\n")
        operation.progress.first { it.acknowledged == operation.lines.size }
        assertSame(operation, controller.activeOperation.value)
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
    }

    @Test fun pollingCompletesAnOperationWithoutUnsolicitedStatus() = scenario { controller, transport ->
        val initial = controller.state.value.reportSequence
        controller.state.first { it.reportSequence > initial }
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("N1 G4 P0\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
    }

    @Test fun lossAfterFinalAckInterruptsAndReplacementCanRun() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        transport.nextNonStatusWrite()
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 1 }
        transport.disconnect()
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.INTERRUPTED, operation.progress.value.phase)
        assertFails { controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI)) }
        val replacement = ConnectionTestTransport()
        controller.connect(GrblMachineSession(replacement, this))
        controller.run(GCodeOperation(listOf("G4 P1"), CommandSource.MDI))
        assertEquals("N1 G4 P1\n", replacement.nextNonStatusWrite())
    }

    @Test fun resetCancelsAnOutstandingAckAndQueuedLinesBeforeResetting() = scenario { controller, transport ->
        val operation = GCodeOperation(List(8) { "G1 X$it" }, CommandSource.MDI, bufferCapacity = 1)
        controller.run(operation)
        assertEquals("N1 G1 X0\n", transport.nextNonStatusWrite())
        operation.progress.first { it.enqueued == 2 }

        withTimeout(1500.milliseconds) { controller.reset() }

        assertEquals("\u0018", transport.nextNonStatusWrite())
        operation.awaitFinished()
        assertEquals(GCodeOperation.Phase.INTERRUPTED, operation.progress.value.phase)
        assertNull(controller.activeOperation.value)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test fun replacementWaitsForEnteredWriteAndRetainsUncertainty() = scenario { controller, transport ->
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.onWrite = {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanup.complete(Unit)
                    release.await()
                }
            }
        }
        val first = GCodeOperation(List(8) { "G1 X$it" }, CommandSource.Program("program.nc"), bufferCapacity = 1)
        controller.run(first)
        entered.await()
        val replacement = ConnectionTestTransport()
        val nextSession = GrblMachineSession(replacement, this)
        val replacing = launch { controller.connect(nextSession) }
        try {
            cleanup.await()
            assertSame(first, controller.activeOperation.value)
            assertEquals(0, replacement.connectCount)
            assertFails { controller.run(GCodeOperation(listOf("G4 P0"), CommandSource.MDI)) }
        } finally {
            release.complete(Unit)
        }
        replacing.join()
        assertNull(controller.activeOperation.value)
        assertEquals(1, first.progress.value.uncertainWrite)
        assertNull(first.progress.value.sent)
        assertNull(first.progress.value.acknowledged)
        assertEquals(GCodeOperation.Phase.INTERRUPTED, first.progress.value.phase)
        val second = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(second)
        assertEquals("N1 G4 P0\n", replacement.nextNonStatusWrite())
        assertSame(second, controller.activeOperation.value)
    }

    @Test fun rejectsStaleBusyAndUnsynchronizedSessionWithoutConsumingOperation() = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            var clockOffset = 10.seconds
            val controller = DefaultController(this, now = { Instant.now().plus(clockOffset.toJavaDuration()) })
            val transport = ConnectionTestTransport()
            val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
            try {
                assertFails { controller.run(operation) }
                controller.connect(GrblMachineSession(transport, this))
                assertFails { controller.run(operation) }
                assertFalse(controller.home.enabled)
                assertFalse(controller.changeWCS.enabled)
                assertEquals(Reason.NOT_SENT, assertFailsWith<ControllerActionException> { controller.home() }.reason)
                clockOffset = Duration.ZERO
                report(controller, transport, "Run")
                assertFails { controller.run(operation) }
                report(controller, transport, "Idle")
                transport.emit("error:20\n")
                controller.state.first { !it.normalCommandsSynchronized }
                assertFails { controller.run(operation) }
                assertEquals(GCodeOperation.Phase.READY, operation.progress.value.phase)
            } finally {
                controller.close()
            }
        }
    }

    private suspend fun report(controller: Controller, transport: ConnectionTestTransport, mode: String) {
        val previous = controller.state.value.reportSequence
        transport.emit("<$mode>\n")
        controller.state.first { it.reportSequence > previous && it.status?.executionState == mode.substringBefore('|') }
    }
}
