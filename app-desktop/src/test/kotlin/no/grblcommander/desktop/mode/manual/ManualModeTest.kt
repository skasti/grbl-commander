package no.grblcommander.desktop.mode.manual

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.noPostConnectActions
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.utils.connection.ConnectionSettingsFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.runAtScreenshotSizes

@OptIn(ExperimentalTestApi::class)
class ManualModeTest {
    @Test
    fun audioRunsOnlyWhileManualIsActiveAndUncovered() = runAtScreenshotSizes(capture = false) { _ ->
        ControllerFixture().use { fixture ->
            val starts = mutableListOf<MpgTickAudio>()
            var stops = 0
            val manual = ScreenStack(ManualMode(fixture.controller, playAudio = { mixer ->
                starts.add(mixer)
                try {
                    awaitCancellation()
                } finally {
                    stops++
                }
            }))
            fun emptyStack() = ScreenStack(object : Screen<Unit>(Unit) {
                @Composable override fun Content() {}
            })
            val other = emptyStack()
            val dialog = emptyStack()
            var active by mutableStateOf(other)
            var overlay by mutableStateOf<ScreenStack?>(null)
            setContent { ScreenStackHost(listOf(other, manual), active, overlay = overlay) }
            runOnIdle {
                assertTrue(starts.isEmpty())
                active = manual
            }
            runOnIdle {
                starts.single().pulse()
                overlay = dialog
            }
            runOnIdle {
                assertEquals(1, stops)
                assertTrue(starts.single().nextBlock().all { it == 0.toByte() })
                overlay = null
            }
            runOnIdle {
                assertEquals(2, starts.size)
                assertTrue(starts.first() === starts.last())
                active = other
            }
            runOnIdle { assertEquals(2, stops) }
        }
    }

    @Test
    fun simultaneousPulsesMixWithoutExtendingPlayback() {
        val audio = MpgTickAudio()
        val log = MpgPulseLog(audio::pulse)
        fun audible() = audio.nextBlock().any { it != 0.toByte() }
        assertTrue(!audible())
        log.record(1)
        val single = audio.nextBlock().copyOf()
        repeat(2) { audio.nextBlock() }
        assertTrue(!audible())
        log.record(-12)
        val burst = audio.nextBlock().copyOf()
        assertTrue(!burst.contentEquals(single))
        assertTrue(burst.any { it != 0.toByte() })
        repeat(2) { audio.nextBlock() }
        assertTrue(!audible())
        assertEquals(13, log.lines.size)
    }

    @Test
    fun pulseDuringDecayOverlapsThePreviousTick() {
        val audio = MpgTickAudio()
        audio.pulse()
        val attack = audio.nextBlock().copyOf()
        val decay = audio.nextBlock().copyOf()
        audio.nextBlock()
        audio.pulse()
        audio.nextBlock()
        audio.pulse()
        val overlap = audio.nextBlock()
        assertTrue(!overlap.contentEquals(attack))
        assertTrue(!overlap.contentEquals(decay))
        repeat(2) { audio.nextBlock() }
        assertTrue(audio.nextBlock().all { it == 0.toByte() })
    }

    @Test
    fun pulseLogNumbersIndividualTicksAcrossDirectionChanges() {
        val log = MpgPulseLog()
        listOf(3, 0, -1, 1).forEach(log::record)
        assertEquals(listOf("0001 >", "0002 >", "0003 >", "0004 <", "0005 >"), log.lines)
        log.record(-500)
        assertEquals(500, log.lines.size)
        assertEquals("0006 <", log.lines.first())
        assertEquals("0505 <", log.lines.last())
    }

    @Test
    fun `Manual shows the live DRO and shared operator actions`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            fixture.transport.statusReport = "<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G55>"
            setContent { CommanderApp(fixture.owner, fixture.settings) { emptyList() } }

            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-workspace").assertIsDisplayed()
            onNode(hasText("DISCONNECTED") and hasAnyAncestor(hasTestTag("manual-dro"))).assertIsDisplayed()
            onNodeWithTag("softkey-F5").assertTextContains("Home")
            onNodeWithTag("softkey-F6").assertTextContains("Unlock")
            onNodeWithTag("softkey-F7").assertTextContains("Soft Reset", substring = true)
            onNodeWithText("No confirmed linear axes").assertIsDisplayed()
            onNodeWithText("Increment (mm)").assertIsDisplayed()
            onNodeWithTag("manual-increment-0.001").assertIsSelected()
            onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsNotEnabled()
            screenshot("manual-disconnected")

            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasText("10.000"), timeoutMillis = 5_000)
            val dro = onNodeWithTag("manual-dro").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val console = onNodeWithTag("manual-mpg-console").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val lastStep = onNodeWithTag("manual-increment-10.0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(lastStep.right <= console.left && console.right <= dro.left)
            assertTrue(console.bottom <= dro.bottom)
            onNodeWithTag("manual-axis-X").assertIsSelected()
            onNodeWithTag("manual-axis-A").assertDoesNotExist()
            fixture.transport.drainWrites()
            onNodeWithTag("manual-axis-Y").performClick().assertIsSelected()
            onNodeWithTag("manual-axis-X").assertIsNotSelected()
            onNodeWithTag("manual-increment-0.01").performClick().assertIsSelected()
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
            val wheel = onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsEnabled()
            screenshot("manual-connected")
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 48f))
            }
            onNodeWithTag("manual-axis-Y").assertIsNotEnabled()
            onNodeWithTag("manual-increment-0.01").assertIsNotEnabled()
            val program = onNodeWithText("Program").assertIsNotEnabled()
            val reset = onNodeWithTag("softkey-F7").assertIsNotEnabled()
            onNodeWithTag("softkey-F5").assertIsNotEnabled()
            onNodeWithTag("softkey-F6").assertIsNotEnabled()
            waitUntilExactlyOneExists(hasText("0001 >"), timeoutMillis = 5_000)
            onNodeWithText("0001 >").assertIsDisplayed()
            screenshot("manual-mpg-active")
            val wheelOrigin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
            val programPosition = program.fetchSemanticsNode().boundsInRoot.center - wheelOrigin
            val resetPosition = reset.fetchSemanticsNode().boundsInRoot.center - wheelOrigin
            wheel.performTouchInput {
                down(1, resetPosition)
                up(1)
                down(2, programPosition)
                moveTo(0, programPosition)
            }
            onRoot().performKeyInput {
                pressKey(Key.F5)
                pressKey(Key.F6)
                keyDown(Key.F7)
            }
            // The second touch remains down when the wheel's owning touch releases.
            wheel.performTouchInput { up(0) }
            program.assertIsEnabled()
            reset.assertIsEnabled()
            wheel.performTouchInput { up(2) }
            onRoot().performKeyInput { keyUp(Key.F7) }
            onNodeWithTag("manual-workspace").assertIsDisplayed()
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })

            onNodeWithText("Program").performClick()
            onNodeWithTag("manual-workspace").assertDoesNotExist()
            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-axis-Y").assertIsSelected()
            onNodeWithTag("manual-increment-0.01").assertIsSelected()
        }
    }

    @Test
    fun `Manual forwards signed wheel ticks with the axis and increment captured on press`() = runAtScreenshotSizes(capture = false) { _ ->
        ControllerFixture().use { fixture ->
            val samples = mutableListOf<Triple<String, Double, Int>>()
            val stack = ScreenStack(ManualMode(fixture.controller) { axis, incrementMm, ticks ->
                samples += Triple(axis, incrementMm, ticks)
            })
            setContent {
                fixture.controller.observeState()
                AppShell(ShellState.startup(), { stack }) { ScreenStackHost(stack) }
            }
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            fixture.transport.drainWrites()
            val wheel = onNodeWithTag("manual-mpg")
            val y = onNodeWithTag("manual-axis-Y")
            val step = onNodeWithTag("manual-increment-0.01")
            val origin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
            val yPosition = y.fetchSemanticsNode().boundsInRoot.center - origin
            val stepPosition = step.fetchSemanticsNode().boundsInRoot.center - origin

            wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
            y.assertIsNotEnabled()
            step.assertIsNotEnabled()
            runOnIdle { assertTrue(samples.isEmpty()) }
            wheel.performTouchInput {
                down(1, yPosition)
                up(1)
                down(2, stepPosition)
                up(2)
                moveTo(0, center + Offset(60f, 80f))
                up(0)
            }
            runOnIdle {
                assertEquals(1, samples.size)
                val (axis, incrementMm, ticks) = samples.single()
                assertEquals("X", axis)
                assertEquals(0.001, incrementMm)
                assertTrue(ticks > 1)
            }
            y.assertIsEnabled().assertIsNotSelected()
            step.assertIsEnabled().assertIsNotSelected()
            y.performClick().assertIsSelected()
            step.performClick().assertIsSelected()
            runOnIdle { samples.clear() }
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, -80f))
                up()
            }
            runOnIdle {
                assertEquals(1, samples.size)
                val (axis, incrementMm, ticks) = samples.single()
                assertEquals("Y", axis)
                assertEquals(0.01, incrementMm)
                assertTrue(ticks < -1)
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
        }
    }

    @Test
    fun `Forced deactivation focus loss and command epoch changes invalidate the held wheel`() =
        runAtScreenshotSizes(capture = false) { _ ->
            ControllerFixture().use { fixture ->
                var ticks = 0
                val manual = ManualMode(fixture.controller) { _, _, count -> ticks += count }
                val manualStack = ScreenStack(manual)
                val otherStack = ScreenStack(object : Screen<Unit>(Unit) {
                    @Composable override fun Content() {}
                })
                var active by mutableStateOf(manualStack)
                var windowFocused by mutableStateOf(true)
                val windowInfo = object : WindowInfo {
                    override val isWindowFocused get() = windowFocused
                }
                setContent {
                    CompositionLocalProvider(LocalWindowInfo provides windowInfo) {
                        AppShell(ShellState.startup(), { active }) {
                            ScreenStackHost(listOf(manualStack, otherStack), active)
                        }
                    }
                }
                fixture.connect()
                runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
                waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
                val wheel = onNodeWithTag("manual-mpg")
                fun start(): Int {
                    wheel.performTouchInput {
                        down(center + Offset(60f, 0f))
                        moveTo(center + Offset(60f, 48f))
                    }
                    return runOnIdle {
                        assertNotNull(manual.exclusivePointer)
                        ticks
                    }
                }
                fun finishInvalidated(before: Int) {
                    runOnIdle { assertNull(manual.exclusivePointer) }
                    wheel.performTouchInput {
                        moveTo(center + Offset(60f, 100f))
                        up()
                    }
                    runOnIdle { assertEquals(before, ticks) }
                    wheel.performTouchInput {
                        down(center + Offset(60f, 0f))
                        moveTo(center + Offset(60f, 48f))
                        up()
                    }
                    runOnIdle { assertTrue(ticks > before) }
                }

                val beforeReports = start()
                val sequence = fixture.owner.state.value.reportSequence
                runBlocking {
                    repeat(30) { fixture.transport.emit("<Idle|MPos:$it,5,3|WCO:2,1,0>\n") }
                }
                waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.reportSequence >= sequence + 30 }
                runOnIdle { assertNotNull(manual.exclusivePointer) }
                wheel.performTouchInput {
                    moveTo(center + Offset(60f, 100f))
                    up()
                }
                runOnIdle { assertTrue(ticks > beforeReports) }

                val beforeSwitch = start()
                runOnIdle { active = otherStack }
                runOnIdle { assertNull(manual.exclusivePointer) }
                runOnIdle { active = manualStack }
                finishInvalidated(beforeSwitch)

                val beforeFocus = start()
                runOnIdle { windowFocused = false }
                runOnIdle { assertNull(manual.exclusivePointer) }
                runOnIdle { windowFocused = true }
                finishInvalidated(beforeFocus)

                val beforeReset = start()
                val epoch = fixture.owner.state.value.commandEpoch
                // A reset initiated outside the UI changes the session epoch.
                runBlocking { fixture.transport.emit("GrblHAL 1.1f ['\$' for help]\n") }
                waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.commandEpoch != epoch }
                waitUntil(timeoutMillis = 5_000) { manual.exclusivePointer == null }
                // Firmware metadata can be cleared on reset. Only assert that the held
                // gesture cannot survive; recovery has its own session tests.
                wheel.performTouchInput { up() }
                runOnIdle { assertEquals(beforeReset, ticks) }
            }
        }

    @Test
    fun `A replacement session exposes only its own confirmed linear axes`() = runAtScreenshotSizes(capture = false) { _ ->
        ConnectionSettingsFixture().use { fixture ->
            val endpoint = ControllerEndpoint.Tcp("localhost", 4321, noPostConnectActions())
            setContent { CommanderApp(fixture.owner, fixture.settings) { emptyList() } }
            onNodeWithText("Manual").performClick()

            runBlocking {
                fixture.owner.connect(endpoint)
                fixture.transports.single().emit("[AXS:3:XYZ]\n")
            }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-Z"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").performClick().assertIsSelected()

            runBlocking { fixture.owner.disconnect() }
            waitUntilExactlyOneExists(hasText("No confirmed linear axes"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()

            runBlocking {
                fixture.owner.connect(endpoint)
                fixture.transports.last().emit("[AXS:3:XYA]\n")
            }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()
            onNodeWithTag("manual-axis-A").assertDoesNotExist()
            onNodeWithTag("manual-axis-X").assertIsSelected()
        }
    }
}
