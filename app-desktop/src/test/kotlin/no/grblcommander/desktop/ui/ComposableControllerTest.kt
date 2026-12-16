package no.grblcommander.desktop.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.desktop.mode.ControllerFixture

class ComposableControllerTest {
    @Test fun stalePresentationCannotAuthorizeAnAction() {
        ControllerFixture().use { fixture ->
            fixture.connect()
            val controller = ComposableController(fixture.owner)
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
