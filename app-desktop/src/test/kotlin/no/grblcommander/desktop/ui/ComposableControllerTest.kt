package no.grblcommander.desktop.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.mode.ControllerFixture

class ComposableControllerTest {
    @Test fun softKeyReportsTheActionNameEvenWithACustomLabel() = runBlocking {
        ControllerFixture().use { fixture ->
            fixture.connect()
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

    @Test fun stalePresentationCannotAuthorizeAnAction() {
        ControllerFixture().use { fixture ->
            fixture.connect()
            val controller = fixture.controller
            assertSame(fixture.owner.state, controller.state)
            assertSame(fixture.owner.activeOperation, controller.activeOperation)
            runBlocking {
                controller.disconnect()
                // No composition has refreshed the displayed values since disconnect.
                assertTrue(controller.home.enabled)
                assertTrue(controller.feedHold.enabled)
                for (action in listOf(controller.home, controller.feedHold)) {
                    val failure = assertFailsWith<ControllerActionException> { action() }
                    assertEquals(ControllerActionException.Reason.NOT_SENT, failure.reason)
                }
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }
}
