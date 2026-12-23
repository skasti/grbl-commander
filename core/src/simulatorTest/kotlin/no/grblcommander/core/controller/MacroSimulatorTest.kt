package no.grblcommander.core.controller

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.machine.Simulator
import no.grblcommander.machine.session.RealtimeCommand
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MacroSimulatorTest {
    @TempDir lateinit var directory: Path

    @Test fun nestedMacroResumesAtProgramPause() = runBlocking<Unit> {
        val storage = Files.createDirectory(directory.resolve("storage"))
        Files.writeString(storage.resolve("P200.macro"), "G65 P201\nM0\n")
        Files.writeString(storage.resolve("P201.macro"), "G90\n")
        Simulator(directory, storage).use { simulator ->
            val controller = DefaultController(this)
            try {
                withTimeout(15.seconds) {
                    simulator.connectWhenReady {
                        controller.connect(ControllerEndpoint.Tcp("127.0.0.1", simulator.port))
                    }
                    controller.activeOperation.first { it == null }
                    if (controller.queryStatus().isAlarm) assertTrue(controller.executeLine("\$X").accepted)
                    assertEquals("Idle", controller.queryStatus().executionState)
                    val operation = GCodeOperation(listOf("G65 P200", "G20"), CommandSource.Program("macro.nc"))
                    controller.run(operation)
                    controller.state.first { it.status?.executionState == "Hold:0" }
                    assertSame(operation, controller.activeOperation.value)
                    controller.sendRealtime(RealtimeCommand.CYCLE_START)
                    controller.activeOperation.first { it == null }
                    assertEquals(GCodeOperation.Phase.COMPLETED, operation.progress.value.phase)
                    assertTrue(controller.executeLine("\$G").responseLines.any { "G20" in it })
                }
            } catch (error: Throwable) {
                controller.diagnosticSnapshot().forEach { println(it.event.text) }
                throw error
            } finally {
                controller.close()
            }
        }
    }
}
