package no.grblcommander.desktop.mode.utils.terminal

import kotlin.test.*
import kotlinx.coroutines.*
import no.grblcommander.core.connection.*
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.mode.TestConfigurationStorage
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.GrblMachineSession

class TerminalHandoffTest {
    @Test fun `real handoff reaches command history before acknowledgment and remains on controller error or cancellation`() = runBlocking<Unit> {
        withTimeout(10_000) {
            for (response in listOf("ok\n", "error:2\n", null)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val transport = ConnectionTestTransport()
                val owner = DefaultController(scope, { _, child -> GrblMachineSession(transport, child) })
                val terminal = Terminal(owner.forTestWindow(scope), DesktopConnectionSettings(owner, ControllerSettings(TestConfigurationStorage()), scope))
                val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { terminal.observeTraffic() }
                try {
                    owner.connect(ControllerEndpoint.Tcp("localhost", 1234, no.grblcommander.core.connection.noPostConnectActions()))
                    val command = async { owner.executeLine("G4 P1") }
                    assertEquals("G4 P1\n", transport.nextNonStatusWrite())
                    while (terminal.commandHistory.isEmpty()) yield()
                    assertFalse(command.isCompleted)
                    assertEquals("G4 P1", terminal.commandHistory.single())
                    if (response == null) command.cancelAndJoin()
                    else {
                        transport.emit(response)
                        assertEquals(response == "ok\n", command.await().accepted)
                    }
                    assertEquals(listOf("G4 P1"), terminal.commandHistory.toList())
                    assertEquals(1, owner.diagnosticSnapshot().count { it.event.category == CommunicationEvent.Category.COMMAND })
                } finally { observer.cancelAndJoin(); owner.close(); scope.cancel() }
            }
        }
    }

    @Test fun `validation rejection creates no history and transport rejection rolls back only its own handoff`() = runBlocking<Unit> {
        withTimeout(5_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val transport = ConnectionTestTransport()
            val owner = DefaultController(scope, { _, child -> GrblMachineSession(transport, child) })
            val terminal = Terminal(owner.forTestWindow(scope), DesktopConnectionSettings(owner, ControllerSettings(TestConfigurationStorage()), scope))
            val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { terminal.observeTraffic() }
            try {
                owner.connect(ControllerEndpoint.Tcp("localhost", 1234, no.grblcommander.core.connection.noPostConnectActions()))
                assertFailsWith<IllegalArgumentException> { owner.executeLine("G0 X1\nG0 X2") }
                assertTrue(terminal.commandHistory.isEmpty())
                transport.localWriteFailure = IllegalArgumentException("local admission rejected")
                assertFailsWith<IllegalArgumentException> { owner.executeLine("G0 X1") }
                while (terminal.history.lastOrNull()?.event?.outcome != CommunicationEvent.Outcome.LOCAL_REJECTION) yield()
                assertTrue(terminal.commandHistory.isEmpty())
                assertTrue(transport.drainWrites().all { it == "?" })
            } finally { observer.cancelAndJoin(); owner.close(); scope.cancel() }
        }
    }
}
