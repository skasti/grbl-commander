package no.grblcommander.core.commands

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import no.grblcommander.core.CORE_TEST_TIMEOUT
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.RealtimeCommand
import kotlin.test.*

class CommandBufferTest {
    private fun exercise(test: suspend CoroutineScope.(ConnectionTestTransport, GrblMachineSession) -> Unit) = runBlocking {
        withTimeout(CORE_TEST_TIMEOUT) {
            val transport = ConnectionTestTransport()
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                transport.drainWrites()
                test(transport, session)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }

    @Test fun sendsCommandsInEnqueueOrder() = exercise { transport, session ->
        val replies = mutableListOf<Int>()
        val buffer = CommandBuffer(session, 3)
        buffer.bindReport { command, outcome, _ ->
            if (outcome is CommandResult.Reply) replies += checkNotNull(command.line)
        }
        buffer.enqueue(line(1))
        buffer.enqueue(line(2))
        buffer.enqueue(line(3))
        buffer.start(this)
        for (n in 1..3) {
            assertEquals("G1 X$n\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
        }
        buffer.finishProduction()
        buffer.awaitClosed()
        assertEquals(listOf(1, 2, 3), replies)
    }

    @Test fun queuedAndAwaitedCommandsUseTheSameFifoAndPreserveReplies() = exercise { transport, session ->
        val buffer = CommandBuffer(session, capacity = 2, continueAfterRejection = true)
        buffer.start(this)
        try {
            buffer.enqueue(line(1))
            buffer.enqueue(line(2))
            val awaited = async { buffer.execute(line(3)) }
            assertEquals("G1 X1\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
            assertEquals("G1 X2\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
            assertEquals("G1 X3\n", transport.nextNonStatusWrite())
            transport.emit("error:20\n")
            assertEquals(20, awaited.await().errorCode)
        } finally {
            buffer.close()
            buffer.awaitClosed()
        }
    }

    @Test fun invalidationSettlesAnImmediateWaiterBehindAQueuedLine() = exercise { transport, session ->
        val buffer = CommandBuffer(session, capacity = 2)
        buffer.start(this)
        try {
            buffer.enqueue(line(1))
            assertEquals("G1 X1\n", transport.nextNonStatusWrite())
            val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { buffer.execute(line(2)) } }
            buffer.invalidate()
            assertTrue(result.await().isFailure)
            transport.emit("ok\n")
            buffer.awaitClosed()
            assertTrue(transport.drainWrites().isEmpty())
        } finally {
            buffer.close()
            buffer.awaitClosed()
        }
    }

    @Test fun waitsForPermissionBeforeSendingNextCommand() = exercise { transport, session ->
        val firstReply = CompletableDeferred<Unit>()
        val buffer = CommandBuffer(session, 1)
        buffer.bindReport { command, outcome, _ ->
            if (command.line == 1 && outcome is CommandResult.Reply) firstReply.complete(Unit)
        }
        buffer.enqueue(line(1))
        buffer.start(this)
        assertEquals("G1 X1\n", transport.nextNonStatusWrite())
        buffer.enqueue(line(2))
        repeat(2) { buffer.hold() }
        transport.emit("ok\n")
        firstReply.await()
        assertTrue(transport.drainWrites().isEmpty())
        repeat(2) { buffer.resume() }
        assertEquals("G1 X2\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        buffer.finishProduction()
        buffer.awaitClosed()
    }

    @Test fun executionModeDoesNotSuspendQueuedDispatch() = exercise { transport, session ->
        for (mode in listOf("Hold:0", "Check")) {
            val buffer = CommandBuffer(session, capacity = 1)
            buffer.start(this)
            buffer.enqueue(line(1))
            assertEquals("G1 X1\n", transport.nextNonStatusWrite())
            buffer.enqueue(line(2))

            transport.emit("<$mode>\n")
            session.state.first { it.status?.executionState == mode }
            transport.emit("ok\n")
            assertEquals("G1 X2\n", transport.nextNonStatusWrite())
            transport.emit("ok\n")
            buffer.finishProduction()
            buffer.awaitClosed()
        }
    }

    @Test fun reportedRunDoesNotReleaseExplicitSuspension() = exercise { transport, session ->
        val firstReply = CompletableDeferred<Unit>()
        val buffer = CommandBuffer(session, capacity = 1)
        buffer.bindReport { command, outcome, _ ->
            if (command.line == 1 && outcome is CommandResult.Reply) firstReply.complete(Unit)
        }
        buffer.start(this)
        buffer.enqueue(line(1))
        assertEquals("G1 X1\n", transport.nextNonStatusWrite())
        buffer.enqueue(line(2))
        buffer.hold()

        transport.emit("<Hold:0>\nok\n<Run>\n")
        firstReply.await()
        session.state.first { it.status?.executionState == "Run" }
        yield()
        assertTrue(transport.drainWrites().isEmpty())

        buffer.resume()
        assertEquals("G1 X2\n", transport.nextNonStatusWrite())
        transport.emit("ok\n")
        buffer.finishProduction()
        buffer.awaitClosed()
    }

    @Test fun epochInvalidationRetiresSuspendedBuffer() = exercise { transport, session ->
        val buffer = CommandBuffer(session, capacity = 1)
        buffer.hold()
        buffer.enqueue(line(1))
        buffer.start(this)
        buffer.enqueue(line(2)) // The worker is waiting at the gate with line 1.

        transport.emit("ALARM:1\n")
        buffer.awaitClosed()
        buffer.resume()

        assertTrue(transport.drainWrites().isEmpty())
        assertFails { buffer.enqueue(line(3)) }
    }

    @Test fun finishingProductionDrainsQueuedCommandsThenCloses() = exercise { transport, session ->
        val buffer = CommandBuffer(session, 2)
        buffer.bindReport { _, _, _ -> }
        buffer.enqueue(line(1))
        buffer.enqueue(line(2))
        buffer.start(this)
        assertEquals("G1 X1\n", transport.nextNonStatusWrite())
        buffer.finishProduction()
        assertFails { buffer.enqueue(line(3)) }

        val closed = async { buffer.awaitClosed() }
        assertFalse(closed.isCompleted)
        transport.emit("ok\n")
        assertEquals("G1 X2\n", transport.nextNonStatusWrite())
        assertFalse(closed.isCompleted)
        transport.emit("ok\n")
        closed.await()
    }

    @Test fun rejectionStopsQueuedWork() = exercise { transport, session ->
        val outcomes = mutableListOf<Pair<Command, CommandResult>>()
        val buffer = CommandBuffer(session)
        buffer.bindReport { command, outcome, _ -> outcomes += command to outcome }
        buffer.enqueue(line(1))
        buffer.enqueue(line(2))
        buffer.start(this)
        assertEquals("G1 X1\n", transport.nextNonStatusWrite())
        transport.emit("error:20\n")
        buffer.awaitClosed()
        assertEquals(listOf(line(1), line(1)), outcomes.map { it.first })
        assertEquals(CommandResult.Sent, outcomes.first().second)
        val reply = assertIs<CommandResult.Reply>(outcomes.last().second)
        assertEquals(20, reply.acknowledgment.errorCode)
        assertTrue(transport.drainWrites().isEmpty())
    }

    @Test fun closeDuringAckWakesBlockedProducer() = exercise { transport, session ->
        val outcomes = mutableListOf<CommandResult>()
        val buffer = CommandBuffer(session, 1)
        buffer.bindReport { _, outcome, _ -> outcomes += outcome }
        buffer.start(this)
        buffer.enqueue(line(1))
        transport.nextNonStatusWrite()
        buffer.enqueue(line(2))
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { runCatching { buffer.enqueue(line(3)) } }
        assertFalse(blocked.isCompleted)
        buffer.close()
        buffer.awaitClosed()
        assertTrue(blocked.await().isFailure)
        assertEquals(CommandResult.Sent, outcomes.first())
        assertIs<CommandResult.Interrupted>(outcomes.last())
        assertTrue(transport.drainWrites().isEmpty())
        assertFalse(transport.closed)
    }

    @Test fun closeWhileWaitingForWriterPreventsTransmission() = exercise { transport, session ->
        val release = CompletableDeferred<Unit>()
        transport.onWrite = { if (it == "!") release.await() }
        val realtime = launch { session.sendRealtime(RealtimeCommand.FEED_HOLD) }
        assertEquals("!", transport.nextNonStatusWrite())
        val outcomes = mutableListOf<CommandResult>()
        val buffer = CommandBuffer(session)
        buffer.bindReport { _, outcome, _ -> outcomes += outcome }
        buffer.enqueue(line(1))
        buffer.start(this)
        yield() // Let the worker run to the occupied session writer.
        buffer.close()
        buffer.awaitClosed()
        release.complete(Unit)
        realtime.join()
        assertIs<CommandResult.Interrupted>(outcomes.single())
        assertTrue(transport.drainWrites().isEmpty())
    }

    @Test fun uncertainTransmissionDuringHoldSettlesWithoutReplay() = exercise { transport, session ->
        val releaseWrite = CompletableDeferred<Unit>()
        transport.onWrite = {
            releaseWrite.await()
            throw IOException("write outcome unknown")
        }
        val outcomes = mutableListOf<Pair<Command, CommandResult>>()
        val buffer = CommandBuffer(session)
        buffer.bindReport { command, outcome, _ -> outcomes += command to outcome }
        buffer.start(this)
        val result = async { runCatching { buffer.execute(line(7)) } }
        assertEquals("G1 X7\n", transport.nextNonStatusWrite())
        buffer.enqueue(line(8))
        buffer.hold()
        releaseWrite.complete(Unit)

        assertIs<CommandOutcomeUnknownException>(result.await().exceptionOrNull())
        buffer.awaitClosed()
        buffer.resume()
        assertEquals(listOf(line(7), line(7)), outcomes.map { it.first })
        assertEquals(CommandResult.UncertainWrite, outcomes.first().second)
        assertIs<CommandResult.Interrupted>(outcomes.last().second)
        assertTrue(transport.drainWrites().isEmpty())
    }

    @Test fun closeDuringEnteredWriteAwaitsUncertaintyAndCleanup() = exercise { transport, session ->
        val entered = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.onWrite = {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaning.complete(Unit)
                    release.await()
                }
            }
        }
        val outcomes = mutableListOf<CommandResult>()
        val buffer = CommandBuffer(session)
        buffer.bindReport { _, event, _ -> outcomes += event }
        buffer.enqueue(line(1))
        buffer.start(this)
        entered.await()
        buffer.close()
        val termination = async(start = CoroutineStart.UNDISPATCHED) { buffer.awaitClosed() }
        try {
            cleaning.await()
            assertFalse(termination.isCompleted)
        } finally {
            release.complete(Unit)
        }
        termination.await()
        assertEquals(CommandResult.UncertainWrite, outcomes.first())
        assertIs<CommandResult.Interrupted>(outcomes.last())
    }

    @Test fun executionCancellationRetiresBufferWhileSessionStaysConnected() = exercise { transport, session ->
        val execution = Job(coroutineContext[Job])
        val executionScope = CoroutineScope(coroutineContext + execution)
        val buffer = CommandBuffer(session, capacity = 1)
        buffer.bindReport { _, _, _ -> }
        buffer.enqueue(line(1))
        buffer.start(executionScope)
        transport.nextNonStatusWrite()
        buffer.enqueue(line(2))
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { runCatching { buffer.enqueue(line(3)) } }
        execution.cancelAndJoin()
        buffer.awaitClosed()
        assertTrue(blocked.await().isFailure)
        assertFails { buffer.start(executionScope) }
        assertTrue(transport.drainWrites().isEmpty())
        assertTrue(transport.isConnected)
    }

    @Test fun resuspendingBeforeWorkerDispatchKeepsCommandBlocked() = exercise { transport, session ->
        val buffer = CommandBuffer(session, 1)
        buffer.bindReport { _, _, _ -> }
        buffer.hold()
        buffer.enqueue(line(1))
        buffer.start(this)
        buffer.enqueue(line(2)) // First command has left the single queue slot.
        buffer.resume()
        buffer.hold() // Revoke permission before the worker can claim on this dispatcher.
        yield()
        assertTrue(transport.drainWrites().isEmpty())
        buffer.close()
        buffer.awaitClosed()
    }

    @Test fun closingSuspendedBufferPreventsTransmissionEvenAfterResume() = exercise { transport, session ->
        val buffer = CommandBuffer(session, 1)
        buffer.bindReport { _, _, _ -> }
        buffer.hold()
        buffer.enqueue(line(1))
        buffer.start(this)
        buffer.enqueue(line(2)) // The worker has taken line 1 and is waiting at the suspension gate.
        buffer.close()
        buffer.resume()
        buffer.awaitClosed()
        assertTrue(transport.drainWrites().isEmpty())
        assertFails { buffer.enqueue(line(3)) }
    }

    private fun line(n: Int) = Command(CommandSource.MDI, n, "G1 X$n")
}
