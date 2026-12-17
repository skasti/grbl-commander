package no.grblcommander.desktop.mode.utils.terminal

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.*
import no.grblcommander.core.connection.*
import no.grblcommander.core.controller.DefaultController
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.mode.TestConfigurationStorage
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.*
import no.grblcommander.machine.session.GrblMachineSession

private val TRAFFIC_BATCH_INTERVAL = 4.milliseconds

/** Real protocol -> core stream -> retained Compose UI, using software rendering and no hardware. */
@OptIn(ExperimentalTestApi::class)
class TerminalPerformanceTest {
    @Test fun `production buffers remain responsive with 10000 rows and sustained traffic`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = ConnectionTestTransport()
        val owner = DefaultController(scope, { _, child ->
            GrblMachineSession(transport, child)
        })
        val terminal = Terminal(owner.forTestWindow(scope), DesktopConnectionSettings(owner, ControllerSettings(TestConfigurationStorage()), scope))
        val stack = ScreenStack(terminal)
        try {
            setContent { MaterialTheme { AppShell(ShellState.startup(), { stack }) { ScreenStackHost(stack) } } }
            runBlocking { owner.connect(ControllerEndpoint.Tcp("localhost", 1234, no.grblcommander.core.connection.noPostConnectActions())) }
            val started = System.nanoTime()
            runBlocking {
                repeat(625) { batch ->
                    repeat(16) { transport.emit("[LOAD:${batch * 16 + it}]\n") }
                    delay(TRAFFIC_BATCH_INTERVAL)
                }
            }
            waitUntil(timeoutMillis = 20_000) { terminal.history.size == 10_000 }
            waitForIdle()
            val loadMillis = (System.nanoTime() - started) / 1_000_000.0
            val initialTail = terminal.history.last().cursor
            val finalMarker = "[LIVE:END]"
            onNodeWithTag("terminal-log").performTouchInput { swipeDown() }
            onNodeWithTag("softkey-R7").assertIsNotSelected()
            val log = onNodeWithTag("terminal-log").fetchSemanticsNode()
            val prompt = onNodeWithTag("terminal-prompt").fetchSemanticsNode()
            val scroll = log.config[SemanticsActions.ScrollBy].action!!
            val edit = prompt.config[SemanticsActions.SetText].action!!
            val produced = AtomicInteger()
            val producer = scope.launch {
                // About 800 ms of traffic keeps the UI actions overlapping the producer
                // without repeating the same long stress workload in a second test.
                repeat(200) { batch ->
                    repeat(16) { transport.emit("[LIVE:${batch * 16 + it}]\n"); produced.incrementAndGet() }
                    delay(TRAFFIC_BATCH_INTERVAL)
                }
                transport.emit("$finalMarker\n")
            }
            val latency = mutableListOf<Double>()
            var concurrentTasks = 0
            repeat(40) { index ->
                val before = System.nanoTime()
                runOnUiThread {
                    if (producer.isActive) concurrentTasks++
                    activateSoftKey({ stack }, BottomSoftKeySlot.F7)
                    activateSoftKey({ stack }, BottomSoftKeySlot.F4) // Toggle Info on receipt, retaining older entries.
                    activateSoftKey({ stack }, BottomSoftKeySlot.F7)
                    scroll(0f, if (index % 2 == 0) -96f else 96f)
                    edit(AnnotatedString("draft $index"))
                }
                latency += (System.nanoTime() - before) / 1_000_000.0
                Thread.sleep(10) // Spread input across active producer batches, not a post-traffic test.
            }
            runBlocking { producer.join() }
            waitUntil(timeoutMillis = 20_000) {
                terminal.history.lastOrNull()?.let { it.cursor > initialTail && it.event.text == finalMarker } == true
            }
            waitForIdle()
            assertEquals(10_000, terminal.history.size)
            assertEquals("draft 39", terminal.prompt.text)
            assertEquals(0L, terminal.history.missed, "Terminal should retain every event at the tested production rate")
            assertTrue(concurrentTasks >= 10, "Interactions must actually overlap the running producer")
            assertTrue(latency.max() < 1_500, "UI task starvation: $latency")
            val sorted = latency.sorted()
            println("TERMINAL_PERF mode=production preload=10000 loadMs=%.2f sustainedEvents=%d uiTasks=%d concurrent=%d p95Ms=%.2f maxMs=%.2f retained=%d missed=%d".format(
                loadMillis, produced.get(), latency.size, concurrentTasks, sorted[(sorted.size * .95).toInt()], sorted.last(), terminal.history.size, terminal.history.missed,
            ))
        } finally { runBlocking { owner.close() }; scope.cancel() }
    }
}
