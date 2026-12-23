package no.grblcommander.desktop.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.machine.protocol.ControllerStateType
import no.grblcommander.machine.session.MachineSnapshot

class ComposableControllerTest {
    private suspend fun ControllerFixture.connectAndAwaitIdle() {
        connect()
        // Let the controller observer publish a post-handshake report before the
        // wrapper captures action availability without a composition to refresh it.
        val sequence = owner.state.value.reportSequence
        withTimeout(5.seconds) {
            owner.state.first {
                it.reportSequence > sequence && it.connection == MachineSnapshot.Connection.CONNECTED &&
                    it.inState(ControllerStateType.IDLE) && it.isFresh()
            }
        }
    }

    @Test fun softKeyReportsTheActionNameEvenWithACustomLabel() = runBlocking {
        ControllerFixture().use { fixture ->
            fixture.connectAndAwaitIdle()
            val reported = CompletableDeferred<Pair<String, ControllerActionException>>()
            val controller = ComposableController(fixture.owner, this) { name, error ->
                reported.complete(name to error)
            }
            assertEquals("Home", controller.home.softKey().label)
            val key = controller.feedHold.softKey("⏸️\nFeed Hold (!)")
            assertFalse(key.repeatable)
            assertTrue(key.enabled())
            controller.disconnect()
            key.action!!.invoke()
            val (name, error) = withTimeout(5_000) { reported.await() }
            assertEquals("Feed Hold", name)
            assertEquals(ControllerActionException.Reason.NOT_SENT, error.reason)
        }
    }

    @Test fun stalePresentationCannotAuthorizeAnAction() = runBlocking {
        ControllerFixture().use { fixture ->
            fixture.connectAndAwaitIdle()
            val controller = fixture.controller
            assertSame(fixture.owner.state, controller.state)
            assertSame(fixture.owner.activeOperation, controller.activeOperation)
            controller.disconnect()
            // No composition has refreshed the displayed values since disconnect.
            assertTrue(controller.home.enabled)
            assertTrue(controller.feedHold.enabled)
            for (action in listOf(controller.home, controller.feedHold)) {
                val failure = assertFailsWith<ControllerActionException> { action() }
                assertEquals(ControllerActionException.Reason.NOT_SENT, failure.reason)
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }
}
