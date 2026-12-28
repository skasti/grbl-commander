package no.grblcommander.core.controller

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.machine.firmware.FirmwareInfo
import no.grblcommander.machine.protocol.ControllerStatus
import no.grblcommander.machine.session.CommandAcknowledgment
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.MachineSession
import no.grblcommander.machine.session.MachineSnapshot
import no.grblcommander.machine.session.RealtimeCommand
import no.grblcommander.machine.session.RealtimeOutcome
import no.grblcommander.machine.settings.MachineSettings

@OptIn(ExperimentalCoroutinesApi::class)
class ObservationsTest {
    private val endpoint = ControllerEndpoint.Tcp("localhost", 1234)
    private val otherEndpoint = ControllerEndpoint.Tcp("localhost", 4321)

    @Test fun startupWithAnAlreadyReadEndpointIsSkippedWhenSuppressedBeforeAdmission() = runTest {
        val session = Session()
        val controller = DefaultController(this)
        val proceedToAdmission = CompletableDeferred<Unit>()
        try {
            val startup = launch {
                val savedEndpoint = endpoint
                proceedToAdmission.await()
                controller.connect(session, intent = Controller.ConnectionIntent.STARTUP, endpoint = savedEndpoint)
            }
            runCurrent()
            controller.suppressStartupConnection()
            proceedToAdmission.complete(Unit)
            startup.join()

            assertEquals(0, session.connections)
            assertNull(controller.sessionIdentity.value)
            assertEquals(MachineSnapshot.Connection.DISCONNECTED, controller.state.value.connection)
        } finally {
            controller.close()
        }
    }

    @Test fun pollingIsPacedAfterHandshakeAndPausedDuringReset() = runTest {
        val session = Session()
        val controller = DefaultController(this)
        val allowConnect = CompletableDeferred<Unit>()
        val allowReset = CompletableDeferred<Unit>()
        session.onConnect = { allowConnect.await() }
        session.onPoll = { delay(1200.milliseconds) }
        session.onReset = { allowReset.await() }

        try {
            val connecting = async { controller.connect(session) }
            runCurrent()
            advanceTimeBy(1000.milliseconds)
            assertEquals(0, session.polls)
            allowConnect.complete(Unit)
            connecting.await()
            runCurrent()
            advanceTimeBy(200.milliseconds)
            runCurrent()
            assertEquals(1, session.polls)
            advanceTimeBy(1399.milliseconds)
            runCurrent()
            assertEquals(1, session.polls)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(2, session.polls)

            val reset = async { controller.reset() }
            advanceTimeBy(2500.milliseconds)
            runCurrent()
            assertEquals(2, session.polls)
            allowReset.complete(Unit)
            reset.await()
            runCurrent()
            advanceTimeBy(200.milliseconds)
            runCurrent()
            assertEquals(3, session.polls)
            assertFalse(controller.statusIsFresh())
        } finally {
            allowReset.complete(Unit)
            controller.close()
        }
    }

    @Test fun replacementWaitsForCancelledHandshakeAndOldDisposal() = runTest {
        val first = Session()
        val second = Session()
        val waitingToConnect = CompletableDeferred<Unit>()
        val allowClosed = CompletableDeferred<Unit>()
        first.onConnect = { waitingToConnect.await() }
        first.onAwaitClosed = { allowClosed.await() }
        val controller = DefaultController(this)
        try {
            val connecting = async { runCatching { controller.connect(first, endpoint = endpoint) } }
            runCurrent()
            assertEquals(MachineSnapshot.Connection.CONNECTING, controller.state.value.connection)
            val disconnect = async { controller.disconnect() }
            runCurrent()
            val replacement = async { controller.connect(second, endpoint = otherEndpoint) }
            runCurrent()
            assertEquals(0, second.connections)
            allowClosed.complete(Unit)
            disconnect.await()
            assertTrue(connecting.await().isFailure)
            replacement.await()
            assertEquals(1, second.connections)
            assertEquals(otherEndpoint, controller.sessionIdentity.value?.endpoint)
            assertEquals(MachineSnapshot.Connection.CONNECTED, controller.state.value.connection)
        } finally {
            allowClosed.complete(Unit)
            controller.close()
        }
    }

    @Test fun diagnosticsKeepBoundedHistoryAndPreserveCursorGapsAcrossReplacement() = runTest {
        val release = CompletableDeferred<Unit>()
        val received = mutableListOf<Long>()
        val first = Session()
        val second = Session()
        val controller = DefaultController(this)
        val subscriber = backgroundScope.launch {
            controller.traffic.collect { event ->
                received += event.cursor
                release.await()
            }
        }
        try {
            first.onClose = { first.emit(5012) }
            controller.connect(first, endpoint = endpoint)
            first.emit(1)
            runCurrent()
            for (sequence in 2L..5005L) {
                first.emit(sequence)
                runCurrent()
            }
            val snapshot = controller.diagnosticSnapshot()
            assertEquals(5000, snapshot.size)
            assertEquals(6L, snapshot.first().cursor)
            assertEquals(listOf(1L), received)
            first.droppedCommunicationEvents.value = 10

            controller.connect(second, endpoint = otherEndpoint)
            second.emit(3)
            runCurrent()
            val tail = controller.diagnosticSnapshot().takeLast(2)
            assertEquals(listOf(5012L, 5015L), tail.map { it.cursor })
            assertEquals(listOf(endpoint, otherEndpoint), tail.map { it.endpoint })
            assertEquals(listOf(1L, 2L), tail.map { it.sessionId })
            assertEquals(10L, controller.droppedCommunicationEvents.value)
            assertEquals(5015L, controller.trafficCursor)
            assertEquals(5005L, snapshot.last().cursor)
            release.complete(Unit)
            runCurrent()
            assertTrue(received[1] > 2L)
            assertEquals(5015L, received.last())
        } finally {
            subscriber.cancel()
            controller.close()
        }
    }

    private class Session : MachineSession {
        override val state = MutableStateFlow(MachineSnapshot())
        override val firmwareInfo = FirmwareInfo.NotQueried
        override val machineSettings = MachineSettings.Empty
        override val droppedCommunicationEvents = MutableStateFlow(0L)
        private val events = MutableSharedFlow<CommunicationEvent>(replay = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        override val communication = events
        override val recentCommunication get() = events.replayCache

        var onConnect: suspend () -> Unit = {}
        var onPoll: suspend () -> Unit = {}
        var onReset: suspend () -> Unit = {}
        var onAwaitClosed: suspend () -> Unit = {}
        var onClose: () -> Unit = {}
        var polls = 0
        var connections = 0

        override suspend fun connect() {
            connections++
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CONNECTING)
            onConnect()
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CONNECTED)
        }

        override suspend fun sendRealtime(command: RealtimeCommand): RealtimeOutcome {
            assertEquals(RealtimeCommand.STATUS_QUERY, command)
            polls++
            onPoll()
            val snapshot = state.value
            return RealtimeOutcome.Success(snapshot.status, snapshot.reportSequence, snapshot.commandEpoch)
        }

        override suspend fun reset(): RealtimeOutcome {
            state.value = state.value.copy(resetInProgress = true)
            try {
                onReset()
            } finally {
                state.value = state.value.copy(resetInProgress = false)
            }
            val snapshot = state.value
            return RealtimeOutcome.Success(snapshot.status, snapshot.reportSequence, snapshot.commandEpoch)
        }

        override fun close() {
            state.value = state.value.copy(connection = MachineSnapshot.Connection.CLOSED)
            onClose()
        }

        fun emit(sequence: Long) {
            check(events.tryEmit(CommunicationEvent(
                sequence, Instant.now(), CommunicationEvent.Direction.RX,
                CommunicationEvent.Category.INFORMATION, "line $sequence", CommunicationEvent.Outcome.RECEIVED,
            )))
        }

        override suspend fun awaitClosed() = onAwaitClosed()
        override suspend fun executeLine(command: String): CommandAcknowledgment = error("Unexpected line")
        override suspend fun executeLine(
            command: String, expectedEpoch: Long, onUncertainWrite: () -> Unit, onSent: () -> Unit,
        ): CommandAcknowledgment = error("Unexpected line")
        override suspend fun queryStatus(): ControllerStatus = error("Unexpected status wait")
    }
}
