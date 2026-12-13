package no.grblcommander.core.controller

import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import no.grblcommander.core.CONTROLLER_SCENARIO_TIMEOUT
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.machine.protocol.GrblProtocol
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSession
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class GCodeOperationTest {
    private fun scenario(block: suspend CoroutineScope.(Controller, ConnectionTestTransport) -> Unit) = runBlocking {
        withTimeout(CONTROLLER_SCENARIO_TIMEOUT) {
            val controller = Controller(this)
            val transport = ConnectionTestTransport()
            try {
                controller.connect(GrblMachineSession(transport, this))
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun validatesAndKeepsTheOriginalSource() {
        assertFailsWith<IllegalArgumentException> { GCodeOperation(listOf("G1 X1", "?"), CommandSource.MDI) }
        assertFailsWith<IllegalArgumentException> { GCodeOperation(emptyList(), CommandSource.MDI) }
        assertEquals(listOf(""), GCodeOperation(listOf(""), CommandSource.MDI).lines)
        val lines = mutableListOf("N7 G1 X1", "N7 G1 X2", "N9 G1 X3")
        val op = GCodeOperation(lines, CommandSource.MDI)
        lines.clear()
        assertEquals(3, op.lines.size)
    }

    @Test fun blankRowsKeepTheirPositionsAndRequireFinalAcknowledgmentThenIdle() = scenario { controller, transport ->
        transport.autoStatus = false
        val lines = listOf("", "N7 G1 X1", "", "  ", "M2", "")
        val operation = GCodeOperation(lines, CommandSource.Program("spacing.nc"))
        controller.run(operation)
        for ((index, line) in lines.withIndex()) {
            assertEquals("$line\n", transport.nextNonStatusWrite())
            if (index == lines.lastIndex) {
                report(controller, transport, "Idle")
                assertEquals(GCodeOperation.Phase.RUNNING, operation.progress.value.phase)
            }
            transport.emit("ok\n")
            operation.progress.first { it.acknowledged == index + 1 }
            if (index == 1) {
                report(controller, transport, "Run|Ln:7")
                operation.progress.first { it.executing == 2 }
            }
        }
        assertEquals(GCodeOperation.Phase.RUNNING, operation.progress.value.phase)
        report(controller, transport, "Idle")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
    }

    @Test fun rejectionAfterABlankUsesTheOriginalRow() = scenario { controller, transport ->
        val operation = GCodeOperation(listOf("", "G999"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("G999\n", transport.nextNonStatusWrite())
        transport.emit("error:20\n")
        assertEquals(2, operation.progress.first { it.phase == GCodeOperation.Phase.FAILED }.failedLine)
    }

    @Test fun indexesOnlyUnambiguousSourceNumbers() {
        val program = LineProgram(listOf("N7 G1 X1", "N7 G1 X2", "N9 G1 X3"))
        assertEquals(mapOf(9 to 3), program.lineNumbers)
    }

    @Test fun generatedLineNumbersRespectTheCommandLengthLimit() {
        val fitsWithPrefix = "G1 X1".padEnd(GrblProtocol.MAX_COMMAND_LENGTH - "N1 ".length)
        val exceedsLimitWithPrefix = "$fitsWithPrefix "
        val program = LineProgram(listOf(fitsWithPrefix, exceedsLimitWithPrefix))

        assertEquals("N1 $fitsWithPrefix", program.wire(0))
        assertEquals(exceedsLimitWithPrefix, program.wire(1))
        assertEquals(mapOf(1 to 1), program.lineNumbers)
    }

    @Test fun idleAfterResetCannotCompleteAnOperationWithADelayedFinalAck() = scenario { controller, _ ->
        val transport = ConnectionTestTransport()
        val real = GrblMachineSession(transport, this)
        val session = object : MachineSession by real {
            override val state = MutableStateFlow(real.state.value)

            override suspend fun connect() {
                real.connect()
                state.value = real.state.value
            }

            override suspend fun executeLine(
                command: String, expectedEpoch: Long, onUncertainWrite: () -> Unit, onSent: () -> Unit,
            ): CommandAcknowledgment {
                val reply = real.executeLine(command, expectedEpoch, onUncertainWrite, onSent)
                real.reset().getOrThrow()
                // Expose the new Idle just before returning the ACK, ahead of the state collectors.
                state.value = real.state.value
                return reply
            }
        }
        controller.connect(session)
        val operation = GCodeOperation(listOf("G4 P0"), CommandSource.MDI)
        controller.run(operation)
        assertEquals("G4 P0\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        assertEquals("\u0018", transport.nextNonStatusWrite())

        operation.awaitFinished()
        assertEquals(1, operation.progress.value.acknowledged)
        assertEquals(GCodeOperation.Phase.INTERRUPTED, operation.progress.value.phase)
    }

    @Test fun executingLineRequiresAFreshRunOrHoldReportAfterItsWrite() = scenario { controller, transport ->
        val release = CompletableDeferred<Unit>()
        transport.autoStatus = false
        transport.onWrite = { if (it == "N1 G1 X1\n") release.await() }
        val operation = GCodeOperation(listOf("G1 X1"), CommandSource.MDI)
        controller.run(operation)
        try {
            assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())
            report(controller, transport, "Run|Ln:1")
            assertNull(operation.progress.value.executing)
        } finally {
            release.complete(Unit)
        }
        operation.progress.first { it.sent == 1 }
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 1 }
        assertNull(operation.progress.value.executing)
        report(controller, transport, "Run|Ln:1")
        operation.progress.first { it.executing == 1 }
        report(controller, transport, "Idle|Ln:1")
        controller.activeOperation.first { it == null }
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
        assertNull(operation.progress.value.executing)
    }

    @Test fun executingLineDoesNotMoveBackwardsWithinAnOperation() = scenario { controller, transport ->
        transport.autoStatus = false
        val operation = GCodeOperation(listOf("G1 X1", "G1 X2", "G1 X3", "G1 X4"), CommandSource.MDI)
        controller.run(operation)
        for (line in 1..4) {
            assertEquals("N$line G1 X$line\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
            operation.progress.first { it.acknowledged == line }
        }

        report(controller, transport, "Run|Ln:2")
        operation.progress.first { it.executing == 2 }
        report(controller, transport, "Run|Ln:3")
        val timestamp = operation.progress.first { it.executing == 3 }.executingLineChangedAt
        assertEquals(controller.state.value.executingLineChangedAt, timestamp)

        report(controller, transport, "Run|Ln:2")
        operation.progress.first { it.executing == 3 }
        report(controller, transport, "Run|Ln:2")
        yield()
        assertEquals(3, operation.progress.value.executing)
        assertEquals(timestamp, operation.progress.value.executingLineChangedAt)

        report(controller, transport, "Run|Ln:4")
        operation.progress.first { it.executing == 4 }
        report(controller, transport, "Run|Ln:3")
        yield()
        assertEquals(4, operation.progress.value.executing)
    }

    @Test fun staleSnapshotLeavesOperationProgressUnchanged() = scenario { controller, transport ->
        transport.autoStatus = false
        var clockOffset = Duration.ZERO
        val now = { Instant.now().plus(clockOffset.toJavaDuration()) }
        val operation = GCodeOperation(listOf("G1 X1"), CommandSource.MDI, now = now)
        controller.run(operation)
        assertEquals("N1 G1 X1\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        operation.progress.first { it.acknowledged == 1 }
        report(controller, transport, "Run|Ln:1")
        operation.progress.first { it.executing == 1 }

        clockOffset = 10.seconds
        report(controller, transport, "Run|Ln:1")

        assertSame(operation, controller.activeOperation.value)
        assertEquals(GCodeOperation.Phase.RUNNING, operation.progress.value.phase)
        assertEquals(1, operation.progress.value.executing)
    }

    private suspend fun report(controller: Controller, transport: ConnectionTestTransport, mode: String) {
        val previous = controller.state.value.reportSequence
        transport.emit("<$mode>\n")
        controller.state.first { it.reportSequence > previous && it.status?.executionState == mode.substringBefore('|') }
    }
}
