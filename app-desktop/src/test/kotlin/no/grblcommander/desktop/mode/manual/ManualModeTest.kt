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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.test.waitUntilExactlyOneExists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.connection.ControllerEndpoint
import no.grblcommander.core.connection.noPostConnectActions
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.controller.JogHandler
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.mode.forTestWindow
import no.grblcommander.desktop.mode.utils.connection.ConnectionSettingsFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.protocol.ControllerStateType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
        ManualJogFixture().use { fixture ->
            fixture.transport.statusReport = "<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G59.1>"
            setContent { CommanderApp(fixture.connection, fixture.settings) { emptyList() } }

            onNodeWithText("Manual").performClick()
            onNodeWithTag("manual-workspace").assertIsDisplayed()
            onNode(hasText("DISCONNECTED") and hasAnyAncestor(hasTestTag("manual-dro"))).assertIsDisplayed()
            onNodeWithTag("softkey-F5").assertTextContains("Home")
            onNodeWithTag("softkey-F6").assertTextContains("Unlock")
            onNodeWithTag("softkey-F7").assertTextContains("Soft Reset", substring = true)
            onNodeWithText("No confirmed axes").assertIsDisplayed()
            onNodeWithText("Increment (controller units)").assertIsDisplayed()
            onNodeWithTag("manual-increment-0.001").assertIsSelected()
            onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsNotEnabled()
            screenshot("manual-disconnected")

            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasText("10.000"), timeoutMillis = 5_000)
            val dro = onNodeWithTag("manual-dro").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            onNode(hasText("X") and hasAnyAncestor(hasTestTag("manual-dro"))).assertIsEnabled()
            val extended = onNodeWithText("G59.1").assertIsSelected().fetchSemanticsNode().boundsInRoot
            assertTrue(extended.right < dro.right)
            assertEquals(extended.height, extended.width)
            val console = onNodeWithTag("manual-mpg-console").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val lastStep = onNodeWithTag("manual-increment-10.0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(lastStep.right <= console.left && console.right <= dro.left)
            assertTrue(console.top >= dro.bottom)
            onNodeWithTag("manual-axis-X").assertIsSelected()
            onNodeWithTag("manual-axis-A").assertDoesNotExist()
            fixture.transport.drainWrites()
            onNodeWithTag("manual-axis-Y").performClick().assertIsSelected()
            onNodeWithTag("manual-axis-X").assertIsNotSelected()
            onNodeWithTag("manual-increment-0.01").performClick().assertIsSelected()
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
            val wheel = onNodeWithTag("manual-mpg").assertIsDisplayed().assertIsEnabled()
            val workspace = onNodeWithTag("manual-workspace").fetchSemanticsNode().boundsInRoot
            val dial = wheel.fetchSemanticsNode().boundsInRoot
            assertEquals(dial.width, dial.height)
            assertTrue(dial.width >= 307f)
            val margin = minOf(60f, (workspace.bottom - dro.bottom - 307f) / 2)
            assertEquals(margin, dial.top - dro.bottom, 1f)
            assertEquals(margin, workspace.bottom - dial.bottom, 1f)
            assertEquals(maxOf(12f, margin), workspace.right - dial.right, 1f)
            screenshot("manual-connected")
            val plus = onNodeWithTag("manual-increment-plus")
            val minus = onNodeWithTag("manual-increment-minus")
            val value = onNodeWithTag("manual-increment-value")
            val fieldHeight = value.fetchSemanticsNode().boundsInRoot.height
            assertEquals(fieldHeight, minus.fetchSemanticsNode().boundsInRoot.height)
            assertEquals(fieldHeight, plus.fetchSemanticsNode().boundsInRoot.height)
            val unit = extended.height
            val stop = onNodeWithText("Stop").fetchSemanticsNode().boundsInRoot
            val right = onNodeWithText("→ X+").fetchSemanticsNode().boundsInRoot
            val up = onNodeWithText("↑ Y+").fetchSemanticsNode().boundsInRoot
            val z = onNodeWithText("↑ Z+").fetchSemanticsNode().boundsInRoot
            for (bounds in listOf(stop, right, up, z, plus.fetchSemanticsNode().boundsInRoot, minus.fetchSemanticsNode().boundsInRoot)) {
                assertTrue(bounds.width >= unit && bounds.height >= unit)
            }
            assertEquals(unit * 0.3f, right.left - stop.right, 0.5f)
            assertEquals(unit * 0.3f, stop.top - up.bottom, 0.5f)
            assertEquals(unit * 0.6f, z.left - right.right, 0.5f)
            val firstStep = onNodeWithTag("manual-increment-0.001").fetchSemanticsNode().boundsInRoot
            assertEquals(firstStep.left, minus.fetchSemanticsNode().boundsInRoot.left)
            assertEquals(lastStep.right, plus.fetchSemanticsNode().boundsInRoot.right)
            assertEquals(firstStep.left, onNodeWithText("← X−").fetchSemanticsNode().boundsInRoot.left)
            assertEquals(lastStep.right, z.right)
            for (step in listOf("0.02", "0.05", "0.1", "0.2", "0.5")) {
                plus.performClick()
                value.assertTextContains(step)
            }
            minus.performClick()
            value.assertTextContains("0.2")
            screenshot("manual-increment")
            onNodeWithTag("manual-increment-10.0").performClick()
            plus.assertIsNotEnabled()
            onNodeWithTag("manual-increment-0.001").performClick()
            minus.assertIsNotEnabled()
            onNodeWithTag("manual-increment-0.01").performClick()
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 48f))
            }
            onNodeWithTag("manual-axis-Y").assertIsNotEnabled()
            onNodeWithTag("manual-increment-0.01").assertIsNotEnabled()
            plus.assertIsNotEnabled()
            minus.assertIsNotEnabled()
            onNodeWithText("G54").assertIsNotEnabled()
            onNode(hasText("X") and hasAnyAncestor(hasTestTag("manual-dro"))).assertIsNotEnabled()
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

    @Test fun `fourth axis fits beside Z`() = runAtScreenshotSizes { screenshot ->
        ManualJogFixture().use { fixture ->
            fixture.transport.statusReport = "<Idle|MPos:12,5,3,45|WCO:2,1,0,0|WCS:G54>"
            setContent { CommanderApp(fixture.connection, fixture.settings) { emptyList() } }
            onNodeWithText("Manual").performClick()
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:4:XYZA]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-A"), timeoutMillis = 5_000)
            val z = onNodeWithText("↑ Z+").fetchSemanticsNode().boundsInRoot
            val a = onNodeWithText("↑ A+").fetchSemanticsNode().boundsInRoot
            assertTrue(a.left > z.right)
            assertEquals(z.size, a.size)
            onNodeWithTag("manual-axis-A").performClick().assertIsSelected()
            screenshot("manual-extra-axis")
        }
    }

    @Test
    fun `Direction buttons select the wheel axis and request single signed steps`() = runAtScreenshotSizes(capture = false) { _ ->
        ManualJogFixture().use { fixture ->
            val jogging = fixture.jogging
            val stack = ScreenStack(ManualMode(fixture.windowController))
            setContent {
                fixture.windowController.observeState()
                AppShell(ShellState.startup(), { stack }) { ScreenStackHost(stack) }
            }
            onNodeWithText("↑ Y+").assertIsNotEnabled()
            onNodeWithText("Stop").assertIsNotEnabled()
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            onNodeWithTag("manual-increment-0.1").performClick()
            runBlocking { fixture.transport.emit("[AXS:4:XYZA]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-A"), timeoutMillis = 5_000)
            runBlocking { fixture.transport.emit("[AXS:6:XYZFBA]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-B"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-F").assertDoesNotExist()
            for ((label, step) in listOf(
                "↑ Y+" to (Axis.Y to 0.1f), "↓ Y−" to (Axis.Y to -0.1f),
                "← X−" to (Axis.X to -0.1f), "→ X+" to (Axis.X to 0.1f),
                "↑ Z+" to (Axis.Z to 0.1f), "↓ Z−" to (Axis.Z to -0.1f),
                "↑ A+" to (Axis.A to 0.1f), "↓ B−" to (Axis.B to -0.1f),
            )) {
                val button = onNodeWithText(label)
                if (step.first == Axis.A || step.first == Axis.B) button.performScrollTo()
                button.assertIsDisplayed().performClick()
                onNodeWithTag("manual-axis-${step.first}").assertIsSelected()
                runOnIdle {
                    assertEquals(step, jogging.steps.single())
                    jogging.steps.clear()
                    assertEquals(step.first, jogging.axis)
                    assertEquals(0.1f, jogging.stepLength)
                }
            }
            runOnIdle { jogging.enabled = false }
            onNodeWithText("↑ Y+").assertIsNotEnabled()
            val stop = onNodeWithText("Stop").assertIsNotEnabled()
            // A submitted step can be active before the first Jog report.
            runOnIdle {
                assertTrue(fixture.owner.state.value.inState(ControllerStateType.IDLE))
                jogging.jogging.value = true
            }
            waitUntilExactlyOneExists(hasText("Stop") and isEnabled(), timeoutMillis = 5_000)
            stop.performClick()
            runOnIdle {
                assertEquals(1, jogging.cancels)
                jogging.jogging.value = false
            }
            fixture.transport.autoStatus = false
            runBlocking { fixture.transport.emit("<Run>\n") }
            waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.inState(ControllerStateType.RUN) }
            stop.assertIsNotEnabled().performTouchInput { click(center) }
            runOnIdle { assertEquals(1, jogging.cancels) }
        }
    }

    @Test
    fun `Manual applies jog settings before forwarding signed wheel ticks`() = runAtScreenshotSizes(capture = false) { _ ->
        ManualJogFixture().use { fixture ->
            val jogging = fixture.jogging.apply { axis = Axis.Z }
            val stack = ScreenStack(ManualMode(fixture.windowController))
            setContent {
                fixture.windowController.observeState()
                AppShell(ShellState.startup(), { stack }) { ScreenStackHost(stack) }
            }
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            runOnIdle {
                assertEquals(Axis.X, jogging.axis)
                assertEquals(0.001f, jogging.stepLength)
            }
            fixture.transport.drainWrites()
            val wheel = onNodeWithTag("manual-mpg")
            val y = onNodeWithTag("manual-axis-Y")
            val step = onNodeWithTag("manual-increment-0.01")
            val origin = wheel.fetchSemanticsNode().boundsInRoot.topLeft
            val yPosition = y.fetchSemanticsNode().boundsInRoot.center - origin
            val stepPosition = step.fetchSemanticsNode().boundsInRoot.center - origin

            runOnIdle { jogging.enabled = false }
            wheel.assertIsNotEnabled()
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 80f))
                up()
            }
            runOnIdle { jogging.enabled = true }
            wheel.assertIsEnabled().performTouchInput {
                down(center + Offset(60f, 0f))
                up()
            }
            runOnIdle {
                assertTrue(jogging.pulses.isEmpty())
                assertEquals(0, jogging.cancels)
            }

            runOnIdle { jogging.jogging.value = true }
            waitUntilExactlyOneExists(hasText("Stop") and isEnabled(), timeoutMillis = 5_000)
            wheel.performTouchInput { down(0, center + Offset(60f, 0f)) }
            onNodeWithText("Stop").assertIsNotEnabled()
            y.assertIsNotEnabled()
            step.assertIsNotEnabled()
            onNodeWithText("↑ Y+").assertIsNotEnabled()
            runOnIdle { assertTrue(jogging.pulses.isEmpty()) }
            wheel.performTouchInput {
                down(1, yPosition)
                up(1)
                down(2, stepPosition)
                up(2)
                moveTo(0, center + Offset(60f, 80f))
                up(0)
            }
            runOnIdle {
                assertTrue(jogging.pulses.size > 1)
                assertEquals(setOf(Triple(Axis.X, 0.001f, 1)), jogging.pulses.toSet())
                assertEquals(1, jogging.cancels)
                jogging.pulses.clear()
            }
            y.assertIsEnabled().assertIsNotSelected()
            step.assertIsEnabled().assertIsNotSelected()
            y.performClick().assertIsSelected()
            step.performClick().assertIsSelected()
            runOnIdle {
                assertEquals(Axis.Y, jogging.axis)
                assertEquals(0.01f, jogging.stepLength)
                assertTrue(jogging.pulses.isEmpty())
                assertEquals(1, jogging.cancels)
            }
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, -80f))
                up()
            }
            runOnIdle {
                assertTrue(jogging.pulses.size > 1)
                assertEquals(setOf(Triple(Axis.Y, 0.01f, -1)), jogging.pulses.toSet())
                assertEquals(2, jogging.cancels)
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" || it == "\u0087" })
        }
    }

    @Test
    fun `Jog notifications leave Stop accessible and dismiss without jogging`() = runAtScreenshotSizes { screenshot ->
        ManualJogFixture().use { fixture ->
            val jogging = fixture.jogging
            setContent { CommanderApp(fixture.connection, fixture.settings) { emptyList() } }
            onNodeWithText("Manual").performClick()
            fixture.connect()
            fixture.transport.emit("[AXS:3:XYZ]\n")
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)

            val wheel = onNodeWithTag("manual-mpg").assertIsEnabled()
            val dro = onNodeWithTag("manual-dro")
            val console = onNodeWithTag("manual-mpg-console")
            val initialDro = dro.fetchSemanticsNode().boundsInRoot
            val initialWheel = wheel.fetchSemanticsNode().boundsInRoot
            val initialConsole = console.fetchSemanticsNode().boundsInRoot
            val stop = onNodeWithText("Stop")
            val initialStop = stop.fetchSemanticsNode().boundsInRoot
            val setup = onNodeWithText("Jog setup").fetchSemanticsNode().boundsInRoot
            wheel.performTouchInput {
                down(center + Offset(60f, 0f))
                moveTo(center + Offset(60f, 48f))
            }
            val pulsesBeforeFailure = runOnIdle {
                assertTrue(jogging.pulses.isNotEmpty())
                jogging.failure.value = ControllerActionException(ControllerActionException.Reason.REJECTED, "error:15")
                jogging.pulses.size
            }
            val rejectedMessage = "Jogging rejected (error:15)"
            waitUntilExactlyOneExists(hasText(rejectedMessage), timeoutMillis = 5_000)
            val rejected = onNodeWithText(rejectedMessage).assertIsDisplayed()
            screenshot("manual-jog-rejected")
            wheel.performTouchInput {
                moveTo(center + Offset(60f, 100f))
                up()
            }
            runOnIdle {
                assertTrue(jogging.pulses.size > pulsesBeforeFailure)
                jogging.failure.value = null
            }
            rejected.assertIsDisplayed()
            onNodeWithText("Program").assertIsEnabled()

            mainClock.advanceTimeBy(4_000)
            runOnIdle {
                jogging.failure.value = ControllerActionException(ControllerActionException.Reason.REJECTED, "error:15")
            }
            rejected.assertIsDisplayed()

            wheel.performTouchInput { down(center + Offset(60f, 0f)) }
            rejected.assertIsDisplayed()
            wheel.performTouchInput {
                moveTo(center + Offset(60f, -48f))
                up()
            }
            runOnIdle {
                assertEquals(2, jogging.cancels)
                jogging.failure.value = ControllerActionException(
                    ControllerActionException.Reason.UNCONFIRMED, "Timed out waiting for controller to exit JOG state",
                )
            }
            val unconfirmedMessage =
                "The command outcome could not be confirmed. Timed out waiting for controller to exit JOG state"
            waitUntilExactlyOneExists(hasText(unconfirmedMessage), timeoutMillis = 5_000)
            val error = onNodeWithText(unconfirmedMessage).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(error.right <= initialDro.left)
            assertEquals(initialDro, dro.fetchSemanticsNode().boundsInRoot)
            assertEquals(initialWheel, wheel.fetchSemanticsNode().boundsInRoot)
            assertEquals(initialConsole, console.fetchSemanticsNode().boundsInRoot)
            wheel.assertIsEnabled()
            onNodeWithText("Program").assertIsEnabled()
            screenshot("manual-jog-cancel-unconfirmed")
            assertEquals(initialStop, stop.fetchSemanticsNode().boundsInRoot)
            assertTrue(error.bottom <= initialStop.top)
            val increment = onNodeWithTag("manual-increment-value").fetchSemanticsNode().boundsInRoot
            assertEquals(setup.left, error.left)
            assertEquals(setup.top, error.top)
            assertTrue(rejected.fetchSemanticsNode().boundsInRoot.bottom <= increment.top)
            assertTrue(error.bottom <= rejected.fetchSemanticsNode().boundsInRoot.top)
            onNodeWithText(unconfirmedMessage).performTouchInput {
                click(center)
            }
            waitUntilDoesNotExist(hasText(unconfirmedMessage), timeoutMillis = 5_000)
            runOnIdle { assertTrue(jogging.steps.isEmpty()) }
            rejected.assertIsDisplayed()
            // The original would have expired, but the repeated error refreshed its timer.
            mainClock.advanceTimeBy(8_000)
            rejected.assertIsDisplayed()
            mainClock.advanceTimeBy(3_000)
            rejected.assertDoesNotExist()
        }
    }

    @Test
    fun `Forced deactivation focus loss and command epoch changes invalidate the held wheel`() =
        runAtScreenshotSizes(capture = false) { _ ->
            ManualJogFixture().use { fixture ->
                val jogging = fixture.jogging
                val manual = ManualMode(fixture.windowController)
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
                        jogging.pulses.size
                    }
                }
                fun finishInvalidated(before: Int) {
                    runOnIdle { assertNull(manual.exclusivePointer) }
                    wheel.performTouchInput {
                        moveTo(center + Offset(60f, 100f))
                        up()
                    }
                    runOnIdle { assertEquals(before, jogging.pulses.size) }
                    wheel.performTouchInput {
                        down(center + Offset(60f, 0f))
                        moveTo(center + Offset(60f, 48f))
                        up()
                    }
                    runOnIdle { assertTrue(jogging.pulses.size > before) }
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
                runOnIdle {
                    assertTrue(jogging.pulses.size > beforeReports)
                    assertEquals(1, jogging.cancels)
                }

                val beforeSwitch = start()
                val cancelsBeforeSwitch = runOnIdle { jogging.cancels }
                runOnIdle { active = otherStack }
                runOnIdle {
                    assertNull(manual.exclusivePointer)
                    assertEquals(cancelsBeforeSwitch + 1, jogging.cancels)
                }
                runOnIdle { active = manualStack }
                finishInvalidated(beforeSwitch)

                val beforeFocus = start()
                val cancelsBeforeFocus = runOnIdle { jogging.cancels }
                runOnIdle { windowFocused = false }
                runOnIdle {
                    assertNull(manual.exclusivePointer)
                    assertEquals(cancelsBeforeFocus + 1, jogging.cancels)
                }
                runOnIdle { windowFocused = true }
                finishInvalidated(beforeFocus)

                val beforeRemap = start()
                runBlocking { fixture.transport.emit("[AXS:3:YXZ]\n") }
                waitUntil(timeoutMillis = 5_000) { manual.exclusivePointer == null }
                finishInvalidated(beforeRemap)

                val beforeReset = start()
                val epoch = fixture.owner.state.value.commandEpoch
                // A reset initiated outside the UI changes the session epoch.
                runBlocking { fixture.transport.emit("GrblHAL 1.1f ['\$' for help]\n") }
                waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.commandEpoch != epoch }
                waitUntil(timeoutMillis = 5_000) { manual.exclusivePointer == null }
                // Firmware metadata can be cleared on reset. Only assert that the held
                // gesture cannot survive; recovery has its own session tests.
                wheel.performTouchInput { up() }
                runOnIdle { assertEquals(beforeReset, jogging.pulses.size) }
            }
        }

    @Test
    fun `Manual shows confirmed axes without another status report`() = runAtScreenshotSizes(capture = false) { _ ->
        ControllerFixture().use { fixture ->
            fixture.connect()
            fixture.transport.autoStatus = false
            val stack = ScreenStack(ManualMode(fixture.controller))
            setContent { ScreenStackHost(stack) }
            onNodeWithText("No confirmed axes").assertIsDisplayed()

            val sequence = fixture.owner.state.value.reportSequence
            val axes = "[AXS:3:XYZ]"
            runBlocking {
                fixture.transport.emit("$axes\n")
                withTimeout(5.seconds) { fixture.owner.state.first { it.lastMessage == axes } }
            }

            onNodeWithTag("manual-axis-X").assertIsSelected()
            onNodeWithTag("manual-axis-Y").assertIsDisplayed()
            onNodeWithTag("manual-axis-Z").assertIsDisplayed()
            onNodeWithText("No confirmed axes").assertDoesNotExist()
            assertEquals(sequence, fixture.owner.state.value.reportSequence)
        }
    }

    @Test
    fun `A replacement session exposes only its own confirmed axes`() = runAtScreenshotSizes(capture = false) { _ ->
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
            runOnIdle { assertEquals(Axis.Z, fixture.owner.jogging.axis) }

            runBlocking { fixture.owner.disconnect() }
            waitUntilExactlyOneExists(hasText("No confirmed axes"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()

            runBlocking {
                fixture.owner.connect(endpoint)
                fixture.transports.last().emit("[AXS:3:XYA]\n")
            }
            waitUntilExactlyOneExists(hasTestTag("manual-axis-X"), timeoutMillis = 5_000)
            onNodeWithTag("manual-axis-Z").assertDoesNotExist()
            onNodeWithTag("manual-axis-A").assertIsDisplayed()
            onNodeWithText("↑ A+").assertIsEnabled()
            onNodeWithTag("manual-axis-X").assertIsSelected()
            runOnIdle { assertEquals(Axis.X, fixture.owner.jogging.axis) }
        }
    }
}

private class ManualJogFixture : ControllerFixture() {
    private val windowScope = CoroutineScope(Dispatchers.Main)
    val jogging = RecordingJogHandler()
    val connection: Controller = object : Controller by owner {
        override val jogging: JogHandler = this@ManualJogFixture.jogging
    }
    val windowController by lazy { connection.forTestWindow(windowScope) }

    override fun close() {
        windowScope.cancel()
        super.close()
    }
}

private class RecordingJogHandler : JogHandler {
    override var enabled by mutableStateOf(true)
    override val jogging = MutableStateFlow(false)
    override val failure = MutableStateFlow<ControllerActionException?>(null)
    override var axis = Axis.X
    override var stepLength = 0.01f
    override var feedRate = 600f

    val pulses = mutableListOf<Triple<Axis, Float, Int>>()
    var cancels = 0
        private set

    override fun pulse(direction: Int) {
        pulses += Triple(axis, stepLength, direction)
    }

    val steps = mutableListOf<Pair<Axis, Float>>()

    override fun step(length: Float, axis: Axis, feedRate: Float, continuous: Boolean) {
        check(!continuous)
        steps += axis to length
    }

    override fun jogCancel() {
        cancels++
    }
}
