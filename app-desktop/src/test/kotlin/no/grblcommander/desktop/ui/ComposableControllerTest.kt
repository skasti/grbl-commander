package no.grblcommander.desktop.ui

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.machine.session.RealtimeOutcome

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
                assertFailsWith<IllegalStateException> { controller.home() }
                assertIs<RealtimeOutcome.Unavailable>(controller.feedHold())
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }
}
