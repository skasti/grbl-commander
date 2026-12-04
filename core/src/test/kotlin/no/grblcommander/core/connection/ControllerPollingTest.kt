package no.grblcommander.core.connection

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.session.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val EXPECTED_POLL_INTERVAL = 200.milliseconds
private val SLOW_POLL_WRITE_DURATION = 1_200.milliseconds
private val POLL_WRITE_TIMEOUT = 100.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerPollingTest {
    private val endpoint = ControllerEndpoint.Tcp("localhost", 4321, no.grblcommander.core.connection.noPostConnectActions())

    private class Session : MachineSession {
        override val state = MutableStateFlow(MachineSnapshot())
        override val communication = emptyFlow<CommunicationEvent>()
        override val recentCommunication = emptyList<CommunicationEvent>()
        override val droppedCommunicationEvents = MutableStateFlow(0L)
        var handshake: CompletableDeferred<Unit>? = null
        var failHandshake = false
        var closed = false
        var polls = 0
        var inFlight = 0
        var maximumInFlight = 0
        var onPoll: suspend () -> Unit = {}

        override suspend fun connect() {
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CONNECTING)
            handshake?.await()
            if (failHandshake) {
                state.value = state.value.copy(connection = MachineSnapshot.Connection.FAILED)
                throw IOException("Handshake failed")
            }
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CONNECTED)
        }
        override suspend fun sendRealtime(command: RealtimeCommand) {
            assertEquals(RealtimeCommand.STATUS_QUERY, command)
            check(!closed)
            polls++
            inFlight++
            maximumInFlight = maxOf(maximumInFlight, inFlight)
            try { onPoll() } finally { inFlight-- }
        }
        override suspend fun executeLine(command: String): CommandAcknowledgment = error("Polling cannot send normal commands")
        override suspend fun executeLine(
            command: String,
            expectedEpoch: Long,
            onUncertainWrite: () -> Unit,
            onSent: () -> Unit,
        ): CommandAcknowledgment = error("This fixture does not send fenced commands")
        override suspend fun queryStatus(): ControllerStatus = error("Polling cannot wait for a status response")
        override suspend fun reset(): RealtimeOutcome = error("Polling cannot reset")
        override fun close() {
            closed = true
            if (state.value.connection != MachineSnapshot.Connection.FAILED)
                state.value = state.value.copy(connection = MachineSnapshot.Connection.CLOSED)
        }
        override fun prepareSessionTask(block: suspend () -> Unit): Job = error("Post-connect is disabled")
        override suspend fun awaitClosed() = Unit
    }

    @Test fun `polling waits for handshake and sends status only every 500ms without inventing reports`() = runTest {
        val session = Session().apply { handshake = CompletableDeferred() }
        val owner = ControllerConnection(this, { _, _ -> session })
        try {
            val attempt = async { owner.connect(endpoint) }
            runCurrent()
            advanceTimeBy(2.seconds); runCurrent()
            assertEquals(0, session.polls)
            session.handshake!!.complete(Unit)
            attempt.await(); runCurrent()
            advanceTimeBy(EXPECTED_POLL_INTERVAL - 1.milliseconds); runCurrent()
            assertEquals(0, session.polls)
            advanceTimeBy(1.milliseconds); runCurrent()
            assertEquals(1, session.polls)
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(2, session.polls)
            assertNull(owner.state.value.snapshot.reportedAt)
            assertTrue(owner.state.value.reportIsStale(Instant.now()))
        } finally { owner.close(); owner.awaitClosed() }
    }

    @Test fun `slow polling writes never overlap or build a catch-up queue`() = runTest {
        val session = Session().apply { onPoll = { delay(SLOW_POLL_WRITE_DURATION) } }
        val owner = ControllerConnection(this, { _, _ -> session })
        try {
            owner.connect(endpoint); runCurrent()
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(1, session.inFlight)
            advanceTimeBy(1.seconds); runCurrent()
            assertEquals(1, session.polls)
            advanceTimeBy(SLOW_POLL_WRITE_DURATION - 1.seconds); runCurrent()
            assertEquals(0, session.inFlight)
            advanceTimeBy(EXPECTED_POLL_INTERVAL - 1.milliseconds); runCurrent()
            assertEquals(1, session.polls)
            advanceTimeBy(1.milliseconds); runCurrent()
            assertEquals(2, session.polls)
            assertEquals(1, session.maximumInFlight)
        } finally { owner.close(); owner.awaitClosed() }
        assertEquals(0, session.inFlight)
    }

    @Test fun `disconnect cancels in-flight polling and reconnect owns only one loop`() = runTest {
        val sessions = mutableListOf<Session>()
        val owner = ControllerConnection(this, { _, _ -> Session().also { sessions += it } })
        try {
            owner.connect(endpoint); runCurrent()
            sessions.single().onPoll = { awaitCancellation() }
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(1, sessions.single().inFlight)
            owner.disconnect()
            assertEquals(0, sessions.single().inFlight)
            advanceTimeBy(2.seconds); runCurrent()
            assertEquals(1, sessions.single().polls)
            owner.connect(endpoint); runCurrent()
            advanceTimeBy(1.seconds); runCurrent()
            assertEquals(1, sessions.first().polls)
            assertEquals(2, sessions.last().polls)
            owner.reconfigure(endpoint)
            advanceTimeBy(1.seconds); runCurrent()
            assertEquals(2, sessions.last().polls)
            assertEquals(2, sessions.size)
        } finally { owner.close(); owner.awaitClosed() }
    }

    @Test fun `recoverable write failure and timeout preserve polling but transport failure stops it`() = runTest {
        val session = Session()
        val owner = ControllerConnection(this, { _, _ -> session })
        try {
            owner.connect(endpoint); runCurrent()
            session.onPoll = { throw IOException("Local write failure") }
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(1, session.polls)
            session.onPoll = { withTimeout(POLL_WRITE_TIMEOUT) { awaitCancellation() } }
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(2, session.polls)
            advanceTimeBy(POLL_WRITE_TIMEOUT); runCurrent()
            session.onPoll = {}
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(3, session.polls)
            session.state.value = session.state.value.copy(connection = MachineSnapshot.Connection.FAILED)
            advanceTimeBy(2.seconds); runCurrent()
            assertEquals(3, session.polls)
            assertEquals(1, session.maximumInFlight)
        } finally { owner.close(); owner.awaitClosed() }
    }

    @Test fun `reset handshake pauses polling while alarm and unsynchronized commands do not`() = runTest {
        val session = Session()
        val owner = ControllerConnection(this, { _, _ -> session })
        try {
            owner.connect(endpoint); runCurrent()
            session.state.value = session.state.value.copy(resetInProgress = true)
            advanceTimeBy(EXPECTED_POLL_INTERVAL * 3); runCurrent()
            assertEquals(0, session.polls)
            session.state.value = session.state.value.copy(resetInProgress = false, resetRequired = true,
                alarmCode = 1, normalCommandsSynchronized = false)
            advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
            assertEquals(1, session.polls)
        } finally { owner.close(); owner.awaitClosed() }
    }

    @Test fun `failed handshake never starts polling and owner or parent shutdown cancels in-flight writes`() = runTest {
        val failed = Session().apply { failHandshake = true }
        val failedOwner = ControllerConnection(this, { _, _ -> failed })
        try {
            assertFailsWith<IOException> { failedOwner.connect(endpoint) }
            advanceTimeBy(1.seconds); runCurrent()
            assertEquals(0, failed.polls)
        } finally { failedOwner.close(); failedOwner.awaitClosed() }
        for (cancelParent in listOf(false, true)) {
            val parent = SupervisorJob(coroutineContext[Job])
            val session = Session().apply { onPoll = { awaitCancellation() } }
            val owner = ControllerConnection(CoroutineScope(coroutineContext + parent), { _, _ -> session })
            try {
                owner.connect(endpoint); runCurrent()
                advanceTimeBy(EXPECTED_POLL_INTERVAL); runCurrent()
                assertEquals(1, session.inFlight)
                if (cancelParent) parent.cancel() else owner.close()
                owner.awaitClosed()
                assertEquals(0, session.inFlight)
                advanceTimeBy(1.seconds); runCurrent()
                assertEquals(1, session.polls)
                assertTrue(session.closed)
            } finally { owner.close(); owner.awaitClosed(); parent.cancel() }
        }
    }
}
