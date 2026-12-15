package no.grblcommander.desktop.mode.program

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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.ControllerSettings
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.core.filesystem.NativeRootSettings
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.ManualToolChangeHost
import no.grblcommander.machine.Simulator
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir

@Tag("simulator")
@OptIn(ExperimentalTestApi::class)
class ProgramSimulatorTest {
    @TempDir lateinit var directory: Path

    @Test fun `Cycle Start resumes the open program after a manual tool change`() {
        val jobs = Files.createDirectory(directory.resolve("jobs"))
        Files.writeString(jobs.resolve("tools.nc"), "G21\nT1 M6\nG20\n")
        Simulator(directory).use { simulator ->
            val job = SupervisorJob()
            val scope = CoroutineScope(job + Dispatchers.Default)
            val changes = ManualToolChangeHost()
            val controller = Controller(scope, onToolChange = changes::show)
            val settings = DesktopConnectionSettings(controller, ControllerSettings(), scope)
            try {
                runBlocking {
                    withTimeout(20.seconds) {
                        NativeRootSettings().save(listOf(NativeRootConfiguration(1, "Jobs", jobs.toString())))
                        simulator.connectWhenReady {
                            controller.connect(ControllerEndpoint.Tcp("127.0.0.1", simulator.port))
                        }
                    }
                }
                runComposeUiTest {
                    setContent { CommanderApp(controller, settings, changes) }
                    onNodeWithTag("softkey-R1").performClick()
                    waitUntilExactlyOneExists(hasTestTag("entry-tools.nc"), timeoutMillis = 10_000)
                    onNodeWithTag("entry-tools.nc").performClick()
                    onNodeWithTag("softkey-F1").performClick()
                    waitUntilExactlyOneExists(hasText("tools.nc"), timeoutMillis = 10_000)
                    if (controller.state.value.status?.isAlarm == true) {
                        waitUntilExactlyOneExists(hasTestTag("softkey-F6") and isEnabled(), timeoutMillis = 10_000)
                        onNodeWithTag("softkey-F6").performClick()
                    }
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
                }
                runBlocking {
                    withTimeout(10.seconds) {
                        assertEquals("Idle", controller.queryStatus().executionState)
                        val parser = controller.executeLine("\$G")
                        assertTrue(parser.accepted && parser.responseLines.any { " G20 " in it }, parser.toString())
                    }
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
