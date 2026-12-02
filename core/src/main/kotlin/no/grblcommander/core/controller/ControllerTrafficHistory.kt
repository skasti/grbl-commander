package no.grblcommander.core.controller

import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.grblcommander.core.connection.ControllerTraffic
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.MachineSession

internal class ControllerTrafficHistory {
    private val gate = Any()
    private val mutableTraffic = MutableSharedFlow<ControllerTraffic>(
        extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val traffic = mutableTraffic.asSharedFlow()
    private val mutableDropped = MutableStateFlow(0L)
    val dropped = mutableDropped.asStateFlow()
    private val recent = ArrayDeque<ControllerTraffic>()
    private var cursor = 0L
    val position: Long get() = synchronized(gate) { cursor }

    fun snapshot(): List<ControllerTraffic> = synchronized(gate) {
        Collections.unmodifiableList(recent.toList())
    }

    inner class Source(
        private val session: MachineSession,
        private val identity: Controller.SessionIdentity,
        scope: CoroutineScope,
    ) {
        private var lastSequence = 0L
        private var lastDropped = 0L
        private val events = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.communication.collect { event -> synchronized(gate) { record(event) } }
        }
        private val drops = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.droppedCommunicationEvents.collect { count -> synchronized(gate) { recordDrops(count) } }
        }

        suspend fun retire() {
            events.cancelAndJoin()
            drops.cancelAndJoin()
            synchronized(gate) {
                recordDrops(session.droppedCommunicationEvents.value)
                session.recentCommunication.forEach(::record)
            }
        }

        private fun recordDrops(count: Long) {
            mutableDropped.value += count - lastDropped
            lastDropped = count
        }

        private fun record(event: CommunicationEvent) {
            if (event.sequence <= lastSequence) return
            // Sequence distance includes any upstream gap. The consumer sees one
            // global gap even when both the session and this stream overflow.
            cursor += event.sequence - lastSequence
            lastSequence = event.sequence
            val traffic = ControllerTraffic(identity.id, identity.endpoint, event, cursor)
            if (recent.size == 5000) recent.removeFirst()
            recent.addLast(traffic)
            mutableTraffic.tryEmit(traffic)
        }
    }
}
