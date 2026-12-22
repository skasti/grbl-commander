package no.grblcommander.core.controller

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.machine.Simulator
import no.grblcommander.machine.session.CommunicationEvent
import no.grblcommander.machine.session.MachineSnapshot
import org.junit.jupiter.api.io.TempDir

class JogHandlerSimulatorTest {
    @TempDir lateinit var directory: Path
    private val pulseInterval = 25.milliseconds
    // Match the TCP cancellation test so simulated deceleration fits the confirmation window.
    private val cancelTestFeed = 30f

    private fun scenario(test: suspend Controller.() -> Unit) = runBlocking<Unit> {
        Simulator(directory).use { simulator ->
            val controller = DefaultController(this)
            try {
                withTimeout(15.seconds) {
                    simulator.connectWhenReady {
                        controller.connect(ControllerEndpoint.Tcp("127.0.0.1", simulator.port))
                    }
                    // connect() returns before the post-connect queries release the command channel.
                    controller.state.first { it.connection == MachineSnapshot.Connection.CONNECTED }
                    if (controller.queryStatus().isAlarm) assertTrue(controller.executeLine("\$X").accepted)
                    assertEquals("Idle", controller.queryStatus().executionState)
                    controller.test()
                    assertNull(controller.jogging.failure.value)
                }
            } catch (error: Throwable) {
                controller.diagnosticSnapshot().forEach { println("${it.event.timestamp} ${it.event.text}") }
                throw error
            } finally {
                controller.close()
            }
        }
    }

    @Test fun `single step moves only X and returns to Idle`() = scenario {
        val start = assertNotNull(queryStatus().machinePosition)
        jogging.step(length = 1f, feedRate = 120f)
        assertTrue(jogging.jogging.value)
        state.first { it.status?.executionState == "Jog" }
        state.first { it.status?.executionState == "Idle" }
        jogging.jogging.first { !it }
        val end = assertNotNull(queryStatus().machinePosition)
        assertEquals(1.0, end.first() - start.first(), 0.001)
        assertEquals(start.drop(1), end.drop(1))
    }

    @Test fun `five rapid one millimetre steps move X five millimetres`() = scenario {
        val start = assertNotNull(queryStatus().machinePosition)
        repeat(5) { jogging.step(length = 1f) }
        jogging.jogging.first { !it }
        val end = assertNotNull(queryStatus().machinePosition)
        assertEquals(5, sent().count { it.startsWith("\$J=") })
        assertEquals(5.0, end.first() - start.first(), 0.001)
        assertEquals(start.drop(1), end.drop(1))
    }

    @Test fun `incremental wheel pulses move one step per tick`() = scenario {
        val start = assertNotNull(queryStatus().machinePosition)
        jogging.stepLength = 0.1f
        repeat(3) {
            jogging.pulse(1)
            delay(pulseInterval)
        }
        while (sent().count { it.startsWith("\$J=") } < 3) delay(pulseInterval)
        val sequence = state.value.reportSequence
        val end = state.first {
            it.reportSequence > sequence && it.status?.executionState == "Idle" && it.normalCommandsSynchronized
        }
        assertEquals(0.3, assertNotNull(end.status?.machinePosition).first() - start.first(), 0.001)
        assertEquals(3, sent().count { it.startsWith("\$J=") })
    }

    @Test fun `continuous steps renew until explicit cancel`() = scenario {
        jogging.step(feedRate = cancelTestFeed, continuous = true)
        state.first { it.status?.executionState == "Jog" }
        while (sent().count { it.startsWith("\$J=") } < 2) delay(pulseInterval)
        jogging.jogCancel()
        awaitCancellation()
    }

    @Test fun `pulse inactivity cancels a renewed jog`() = scenario {
        jogging.feedRate = cancelTestFeed
        jogging.stepLength = 1f
        do {
            jogging.pulse(1)
            delay(pulseInterval)
        } while (sent().count { it.startsWith("\$J=") } < 3)
        awaitCancellation()
    }

    private fun Controller.sent() = diagnosticSnapshot().map { it.event }
        .filter { it.direction == CommunicationEvent.Direction.TX }.map { it.text }

    private suspend fun Controller.awaitCancellation() {
        while ("0x85" !in sent()) delay(pulseInterval)
        jogging.jogging.first { !it }
        val sequence = state.value.reportSequence
        state.first {
            it.reportSequence > sequence && it.status?.executionState == "Idle" && it.normalCommandsSynchronized
        }
        assertTrue(executeLine("\$G").accepted)
        val commands = sent()
        assertEquals(1, commands.count { it == "0x85" })
        assertTrue(commands.dropWhile { it != "0x85" }.none { it.startsWith("\$J=") })
    }
}
