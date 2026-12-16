package no.grblcommander.desktop.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.configuration.ConfigurationFile
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.core.filesystem.NativeRootSettings
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.machine.Simulator
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir

@Tag("simulator")
@OptIn(ExperimentalTestApi::class)
class ToolChangeSimulatorTest {
    @TempDir lateinit var directory: Path

    @Test fun `Cycle Start resumes the open program after a manual tool change`() = scenario { controller ->
        onNodeWithTag("softkey-R1").performClick()
        waitUntilExactlyOneExists(hasTestTag("entry-tools.nc"), timeoutMillis = 10_000)
        onNodeWithTag("entry-tools.nc").performClick()
        onNodeWithTag("softkey-F1").performClick()
        waitUntilExactlyOneExists(hasText("tools.nc"), timeoutMillis = 10_000)
        val start = hasTestTag("softkey-F1") and isEnabled()
        waitUntilExactlyOneExists(start, timeoutMillis = 10_000)
        onNode(start).performClick()
        waitUntilExactlyOneExists(hasText("Manual Tool Change"), timeoutMillis = 10_000)
        onNodeWithText("Install tool T1", substring = true).assertIsDisplayed()
        val operation = assertIs<GCodeOperation>(controller.activeOperation.value)
        assertEquals(CommandSource.Program("tools.nc"), operation.source)
        assertEquals("Tool", controller.state.value.status?.executionState)
        waitUntilExactlyOneExists(start, timeoutMillis = 10_000)
        onNode(start).assert(hasText("Cycle Start")).performClick()
        waitUntilDoesNotExist(hasText("Manual Tool Change"), timeoutMillis = 10_000)
        waitUntilExactlyOneExists(hasText("Completed"), timeoutMillis = 10_000)
        assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
        assertIdle(controller)
        runBlocking {
            withTimeout(10.seconds) {
                val parser = controller.executeLine("\$G")
                assertTrue(parser.accepted && parser.responseLines.any { " G20 " in it }, parser.toString())
            }
        }
    }

    @Test fun `Terminal tool change can resume after the command retires`() = terminalChange("F1", "Cycle Start")

    @Test fun `Terminal tool change can be aborted without an active operation`() = terminalChange("F7", "Abort")

    private fun terminalChange(slot: String, action: String) = scenario { controller ->
        onNodeWithContentDescription("Util").performClick()
        val prompt = onNodeWithTag("terminal-prompt")
        prompt.performClick().performTextInput("T1 M6")
        prompt.performKeyInput { pressKey(Key.Enter) }
        waitUntilExactlyOneExists(hasText("Manual Tool Change"), timeoutMillis = 10_000)
        waitUntil(timeoutMillis = 10_000) { controller.activeOperation.value == null }
        assertEquals("Tool", controller.state.value.status?.executionState)
        onNodeWithText("Install the requested tool.", substring = true).assertIsDisplayed()
        val key = hasTestTag("softkey-$slot") and isEnabled()
        waitUntilExactlyOneExists(key, timeoutMillis = 10_000)
        onNode(key).assert(hasText(action)).performClick()
        waitUntilDoesNotExist(hasText("Manual Tool Change"), timeoutMillis = 10_000)
        prompt.assertIsDisplayed()
        assertIdle(controller)
    }

    private fun assertIdle(controller: Controller) = runBlocking {
        withTimeout(10.seconds) {
            controller.state.first { it.normalCommandsSynchronized && it.status?.executionState == "Idle" }
            assertEquals("Idle", controller.queryStatus().executionState)
        }
    }

    private fun scenario(test: ComposeUiTest.(Controller) -> Unit) {
        val jobs = Files.createDirectory(directory.resolve("jobs"))
        Files.writeString(jobs.resolve("tools.nc"), "G21\nT1 M6\nG20\n")
        Simulator(directory).use { simulator ->
            val job = SupervisorJob()
            val scope = CoroutineScope(job + Dispatchers.Default)
            val changes = ManualToolChangeHost()
            val controller = DefaultController(scope, onToolChange = changes::show)
            val roots = NativeRootSettings(ConfigurationFile("native-roots.json", directory))
            val connection = ControllerSettings(ConfigurationFile("connection.json", directory))
            val settings = DesktopConnectionSettings(controller, connection, scope)
            try {
                runBlocking {
                    withTimeout(20.seconds) {
                        roots.save(listOf(NativeRootConfiguration(1, "Jobs", jobs.toString())))
                        simulator.connectWhenReady {
                            controller.connect(ControllerEndpoint.Tcp("127.0.0.1", simulator.port))
                        }
                        controller.activeOperation.first { it == null }
                        if (controller.queryStatus().isAlarm) assertTrue(controller.executeLine("\$X").accepted)
                        controller.state.first { it.status?.executionState == "Idle" }
                    }
                }
                runComposeUiTest {
                    setContent { CommanderApp(controller, settings, changes, roots::load) }
                    test(controller)
                }
            } finally {
                runBlocking {
                    settings.stopStartup()
                    controller.close()
                    job.cancelAndJoin()
                }
            }
        }
    }
}
