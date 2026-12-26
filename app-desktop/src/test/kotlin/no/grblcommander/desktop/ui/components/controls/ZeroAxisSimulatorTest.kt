package no.grblcommander.desktop.ui.components.controls

import androidx.compose.ui.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.machine.Simulator
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.WorkCoordinateSystem
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Tag("simulator")
@OptIn(ExperimentalTestApi::class)
class ZeroAxisSimulatorTest {
    @TempDir lateinit var directory: Path

    @Test fun `zero Z with G92 and tool compensation preserves machine position and other axes`() {
        Simulator(directory).use { simulator ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = DefaultController(scope)
            try {
                val before = runBlocking {
                    withTimeout(20.seconds) {
                        simulator.connectWhenReady {
                            controller.connect(ControllerEndpoint.Tcp("127.0.0.1", simulator.port))
                        }
                        controller.activeOperation.first { it == null }
                        if (controller.queryStatus().isAlarm) assertTrue(controller.executeLine("\$X").accepted)
                        controller.state.first { it.status?.executionState == "Idle" }
                        for (line in listOf("G21 G55", "G43.1 Z2", "G92 X3 Y4 Z5", "G91")) {
                            assertTrue(controller.executeLine(line).accepted, line)
                        }
                        controller.queryStatus()
                    }
                }
                val window = controller.forTestWindow(scope)
                runComposeUiTest {
                    setContent { DigitalReadout(window) }
                    waitUntilExactlyOneExists(hasText("G55") and isSelected(), timeoutMillis = 5_000)
                    waitUntilExactlyOneExists(hasText("5.000"), timeoutMillis = 5_000)
                    onNodeWithText("Z").assertIsEnabled().performClick()
                    waitUntil(timeoutMillis = 5_000) {
                        val status = controller.state.value.status ?: return@waitUntil false
                        status.workPosition[Axis.Z] == 0.0
                    }
                    onNodeWithText("3.000").assertIsDisplayed()
                    onNodeWithText("4.000").assertIsDisplayed()
                    waitUntil(timeoutMillis = 5_000) { controller.activeOperation.value == null }
                    editWorkCoordinate(
                        window, controller.firmwareInfo.reportedAxes.first(), WorkCoordinateSystem.G55,
                        requireNotNull(controller.sessionIdentity.value),
                        controller.state.value.commandEpoch, 3.0, BigDecimal("1.5"),
                    )
                    waitUntil(timeoutMillis = 5_000) {
                        val work = controller.state.value.status?.workPosition ?: return@waitUntil false
                        work[Axis.X] == 1.5 && work[Axis.Y] == 4.0 && work[Axis.Z] == 0.0
                    }
                    assertEquals(before.machinePosition, controller.state.value.status?.machinePosition)
                }
            } finally {
                runBlocking { controller.close() }
                scope.cancel()
            }
        }
    }
}
