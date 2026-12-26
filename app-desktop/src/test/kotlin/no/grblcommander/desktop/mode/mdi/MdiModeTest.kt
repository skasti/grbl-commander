package no.grblcommander.desktop.mode.mdi

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.ScreenshotCheckpoint
import no.grblcommander.desktop.ui.components.controls.editor.highlightedLine
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import java.util.*
import kotlin.concurrent.schedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalTestApi::class)
class MdiModeTest {
    @Test fun `fourth coordinate follows firmware order and rotary mask`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.receive("[AXS:5:XYZBA]")
            fixture.report("<Idle|MPos:1,2,3,90,51|WCO:0,0,0,0,0.2|WCS:G54>")
            waitUntilExactlyOneExists(readoutText("B") and isEnabled(), timeoutMillis = 5_000)
            onNode(readoutText("B")).performScrollTo()
            screenshot("dro-extra-axis")
            onNode(readoutText("B")).performClick()
            expectCommand(fixture, "G10 L20 P1 B0")
            fixture.receive("ok")
            for ((reading, target) in listOf("90.000" to "B45", "50.800" to "A1")) {
                checkMidpoint(fixture, reading, mask = 1, target = target)
            }
        }
    }

    @Test fun `unknown words are display only and preserve subsequent rotary bits`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            fixture.receive("[AXS:5:XYZFB]")
            fixture.report("<Idle|MPos:1,2,3,40,90|WCO:0,0,0,0,0|WCS:G54>")
            val work = readoutText("90.000") and hasClickAction()
            waitUntilExactlyOneExists(work, timeoutMillis = 5_000)
            onNode(readoutText("F")).assertHasNoClickAction()
            onNode(readoutText("40.000")).assertHasNoClickAction()
            checkMidpoint(fixture, "90.000", mask = 2, target = "B45")
        }
    }

    private fun ComposeUiTest.checkMidpoint(fixture: ControllerFixture, reading: String, mask: Int, target: String) {
        val work = readoutText(reading) and hasClickAction()
        waitUntilExactlyOneExists(work, timeoutMillis = 5_000)
        onNode(work).performScrollTo().performClick()
        onNodeWithTag("softkey-R1").performClick()
        onNodeWithTag("softkey-F1").performClick()
        expectCommand(fixture, "\$13")
        fixture.receive("\$13=0")
        fixture.receive("ok")
        expectCommand(fixture, "\$G")
        fixture.receive("[GC:G54 G20 G90]")
        fixture.receive("ok")
        expectCommand(fixture, "\$376")
        fixture.receive("\$376=$mask")
        fixture.receive("ok")
        expectCommand(fixture, "G10 L20 P1 $target")
        fixture.receive("ok")
    }

    @Test fun `missing rotary flags block ambiguous conversion`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            fixture.receive("[AXS:4:XYZA]")
            fixture.report("<Idle|MPos:1,2,3,90|WCO:0,0,0,0|WCS:G54>")
            val work = readoutText("90.000") and hasClickAction()
            waitUntilExactlyOneExists(work, timeoutMillis = 5_000)
            onNode(work).performScrollTo().performClick()
            onNodeWithTag("softkey-F1").performClick()
            expectCommand(fixture, "\$13")
            fixture.receive("\$13=1")
            fixture.receive("ok")
            expectCommand(fixture, "\$G")
            fixture.receive("[GC:G54 G21 G90]")
            fixture.receive("ok")
            expectCommand(fixture, "\$376")
            fixture.receive("error:3")
            waitUntilExactlyOneExists(hasText("The command was not sent.", substring = true), timeoutMillis = 5_000)
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun `changing axis order during an edit blocks the write`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            fixture.receive("[AXS:5:XYZAB]")
            fixture.report("<Idle|MPos:1,2,3,10,10|WCO:0,0,0,0,0|WCS:G54>")
            val work = readoutText("10.000") and hasClickAction()
            waitUntil(timeoutMillis = 5_000) { onAllNodes(work).fetchSemanticsNodes().size == 2 }
            onAllNodes(work)[0].performScrollTo().performClick()
            onNodeWithTag("softkey-F1").performClick()
            expectCommand(fixture, "\$13")
            fixture.receive("[AXS:5:XYZBA]")
            fixture.receive("\$13=0")
            fixture.receive("ok")
            waitUntilExactlyOneExists(hasText("The command was not sent.", substring = true), timeoutMillis = 5_000)
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun `DRO entry uses report units and refuses obsolete edits`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.report("<Idle|MPos:3,5,0|WCO:1,1,0|WCS:G54>")
            val work = readoutText("2.000") and hasClickAction()
            waitUntilExactlyOneExists(work, timeoutMillis = 5_000)
            onNode(work).performClick()
            onNodeWithTag("coordinate-input").performTextReplacement("25.4")
            onNodeWithTag("softkey-F1").performClick()
            expectCommand(fixture, "\$13")
            fixture.receive("\$13=0")
            fixture.receive("ok")
            expectCommand(fixture, "\$G")
            fixture.receive("[GC:G54 G20 G90]")
            fixture.receive("ok")
            expectCommand(fixture, "G10 L20 P1 X1")
            fixture.receive("ok")

            waitUntilExactlyOneExists(work, timeoutMillis = 5_000)
            onNode(work).performClick()
            onNodeWithTag("softkey-R1").performClick()
            onNodeWithTag("softkey-F1").performClick()
            expectCommand(fixture, "\$13")
            fixture.report("<Idle|MPos:4,5,0|WCO:1,1,0|WCS:G54>")
            fixture.receive("\$13=0")
            fixture.receive("ok")
            waitUntilExactlyOneExists(hasText("The command was not sent.", substring = true), timeoutMillis = 5_000)
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun `halve a work coordinate and apply only on OK`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.report("<Idle|MPos:15.7,5,3|WCO:2,1,0|WCS:G55>")
            val work = readoutText("13.700")
            waitUntilExactlyOneExists(work and hasClickAction(), timeoutMillis = 5_000)
            onNode(readoutText("(15.700)")).assertHasNoClickAction()
            onNode(work).performClick()
            val input = onNodeWithTag("coordinate-input")
            input.assertTextContains("13.7")
            onNodeWithTag("softkey-R1").assertTextContains("1/2").performClick()
            input.assertTextContains("6.85")
            val field = input.fetchSemanticsNode().boundsInRoot
            val firstKey = onNodeWithTag("keypad-NUM-0")
            val enter = onNodeWithTag("keypad-NUM-15").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val first = firstKey.fetchSemanticsNode().boundsInRoot
            assertTrue(field.bottom < first.top)
            assertEquals(field.left, first.left)
            assertEquals(field.right, enter.right)
            screenshot("dro-coordinate-half")
            firstKey.performClick()
            input.assertTextContains("7")
            onNodeWithTag("softkey-F8").performClick()
            onNode(work).performClick()
            input.performTextReplacement("1X2")
            onNodeWithTag("softkey-F1").assertIsNotEnabled()
            onNodeWithTag("softkey-R1").assertIsNotEnabled()
            screenshot("dro-coordinate-invalid")
            input.performTextReplacement("-13,7")
            onNodeWithTag("softkey-R1").performClick()
            input.assertTextContains("-6.85")
            onNodeWithTag("softkey-F1").performClick()
            expectCommand(fixture, "\$13")
            fixture.receive("\$13=0")
            fixture.receive("ok")
            expectCommand(fixture, "\$G")
            fixture.receive("[GC:G55 G21 G90]")
            fixture.receive("ok")
            expectCommand(fixture, "G10 L20 P2 X-6.85")
            fixture.receive("ok")
            onNode(work).assertIsDisplayed()
        }
    }

    @Test fun `zero only the chosen work axis and wait for controller coordinates`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            fixture.report("<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G59.1>")
            val x = readoutText("X")
            waitUntilExactlyOneExists(x and isEnabled(), timeoutMillis = 5_000)
            val z = onNode(readoutText("Z")).fetchSemanticsNode().boundsInRoot
            assertTrue(z.bottom < onNodeWithTag("mdi-dro").fetchSemanticsNode().boundsInRoot.bottom)
            assertEquals(onNode(readoutText("G54")).fetchSemanticsNode().boundsInRoot.size, z.size)
            screenshot("dro-zero-axis")
            onNode(x).performClick()
            expectCommand(fixture, "G10 L20 P7 X0")
            onNode(readoutText("Y")).assertIsNotEnabled()
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            onNode(readoutText("10.000")).assertIsDisplayed()
            fixture.report("<Idle|MPos:12,5,3|WCO:12,1,0|WCS:G59.1>")
            waitUntilExactlyOneExists(readoutText("0.000"), timeoutMillis = 5_000)
            onNode(readoutText("(12.000)")).assertIsDisplayed()
            onNode(readoutText("4.000")).assertIsDisplayed()
            fixture.report("<Jog|MPos:12,5,3>")
            waitUntilExactlyOneExists(x and isNotEnabled(), timeoutMillis = 5_000)
            fixture.report("<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G54>")
            waitUntilExactlyOneExists(readoutText("Y") and isEnabled(), timeoutMillis = 5_000)
            onNode(readoutText("Y")).performClick()
            expectCommand(fixture, "G10 L20 P1 Y0")
            fixture.receive("error:20")
            waitUntilExactlyOneExists(hasText("Zero Y rejected (error:20)"), timeoutMillis = 5_000)
        }
    }

    @Test fun `DRO selects standard and reported extended systems only after confirmation`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            // Keep Compose processing events while the window dispatches the selection.
            openMdi(fixture)
            fixture.report("<Idle|MPos:12,5,3|WCO:2,1,0|WCS:G54>")
            val menu = onNodeWithContentDescription("Extended work coordinate systems")
            waitUntilExactlyOneExists(readoutText("10.000"), timeoutMillis = 5_000)
            val initialBounds = menu.assertIsDisplayed().assertIsNotEnabled().fetchSemanticsNode().boundsInRoot
            fixture.receive("[G59.1:1,2,3]")
            fixture.receive("[G59.3:4,5,6]")
            waitUntilExactlyOneExists(hasContentDescription("Extended work coordinate systems") and isEnabled(), timeoutMillis = 5_000)
            assertEquals(initialBounds, menu.fetchSemanticsNode().boundsInRoot)
            val panel = onNodeWithTag("mdi-dro").fetchSemanticsNode().boundsInRoot
            val key = onNodeWithTag("keypad-CODE-0").fetchSemanticsNode().boundsInRoot
            val gap = onNodeWithTag("keypad-CODE-1").fetchSemanticsNode().boundsInRoot.left - key.right
            val tiles = (54..59).map { onNode(readoutText("G$it")) } + menu
            val bounds = tiles.map { it.fetchSemanticsNode().boundsInRoot }
            assertTrue(bounds.first().left > panel.left && bounds.last().right < panel.right)
            bounds.forEach {
                assertEquals(key.width, it.width)
                assertEquals(key.height, it.height)
            }
            val gaps = bounds.zipWithNext { left, right -> right.left - left.right }
            assertTrue(gaps.min() >= gap && gaps.max() - gaps.min() <= 1f)
            assertEquals(bounds.first().left - panel.left, panel.right - bounds.last().right, absoluteTolerance = 1f)
            val x = onNode(readoutText("X"))
            val before = x.fetchSemanticsNode().boundsInRoot
            menu.assertIsDisplayed().performClick()
            onNodeWithText("G59.2").assertDoesNotExist()
            val first = onNodeWithText("G59.1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val last = onNodeWithText("G59.3").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(first.bottom <= last.top)
            assertTrue(first.width > key.width && first.height >= key.height)
            assertEquals(before, x.fetchSemanticsNode().boundsInRoot)
            screenshot("dro-wcs-menu")
            x.performTouchInput { click() }
            waitUntilDoesNotExist(hasText("G59.3"), timeoutMillis = 5_000)
            menu.performClick()
            fixture.report("<Idle|MPos:13,5,3|WCO:2,1,0|WCS:G54>")
            waitUntilExactlyOneExists(readoutText("11.000"), timeoutMillis = 5_000)
            onNodeWithText("G59.3").assertIsEnabled().performClick()
            expectCommand(fixture, "G59.3")
            onNode(readoutText("G54")).assertIsSelected()
            onNode(readoutText("G55")).assertIsNotEnabled()
            fixture.receive("ok")
            waitUntilExactlyOneExists(readoutText("G55") and isEnabled(), timeoutMillis = 5_000)
            onNode(readoutText("G54")).assertIsSelected()
            fixture.report("<Idle|MPos:12,5,3|WCO:4,5,6|WCS:G59.3>")
            waitUntilExactlyOneExists(readoutText("G59.3"), timeoutMillis = 5_000)
            menu.assertIsSelected()
            screenshot("dro-wcs-extended")
            onNode(readoutText("G55")).performClick()
            expectCommand(fixture, "G55")
            fixture.receive("ok")
            fixture.report("<Run|WCS:G55>")
            waitUntilExactlyOneExists(readoutText("G55") and isSelected(), timeoutMillis = 5_000)
            menu.assertIsNotEnabled()
            onNode(readoutText("G54")).assertIsNotEnabled()
            fixture.report("<Idle|WCS:G55>")
            waitUntilExactlyOneExists(readoutText("G54") and isEnabled(), timeoutMillis = 5_000)
            onNode(readoutText("G54")).performClick()
            expectCommand(fixture, "G54")
            fixture.receive("error:20")
            waitUntilExactlyOneExists(hasText("Select G54 rejected (error:20)"), timeoutMillis = 5_000)
            screenshot("dro-wcs-rejected")
            onNodeWithText("OK").performClick()
            onNode(readoutText("G55")).assertIsSelected()
        }
    }

    @Test fun `MDI validates and edits lines with both keypad pages`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            fixture.connect()
            setContent { CommanderApp(fixture.owner, fixture.settings, fixture.toolChanges) { emptyList() } }
            onNode(hasText("MDI") and hasClickAction()).performClick()
            onNode(readoutText("No axes available")).assertIsDisplayed()
            screenshot("mdi-unavailable")
            fixture.receive("[AXS:3:XYZ]")
            fixture.report("<Idle|MPos:12,5,-3|WCO:2,1,0|WCS:G55>")
            waitUntilExactlyOneExists(readoutText("10.000"), timeoutMillis = 5_000)
            onNode(readoutText("G55")).assertIsSelected()
            onNode(readoutText("(12.000)")).assertIsDisplayed()
            val input = onNodeWithTag("gcode-input")
            input.performClick().performTextInput("!")
            input.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Use one ASCII line without embedded real-time commands").assertExists()
            onNodeWithTag("gcode-line-1").assertDoesNotExist()
            val block = "G1X100.125Y45.250Z-1.500A90.000F500"
            input.performTextReplacement(block)
            onNodeWithTag("keypad-NUM+-15").assertIsDisplayed().performClick()
            onNodeWithTag("gcode-line-1").assertTextContains("G1 X100.125 Y45.250 Z-1.500 A90.000 F500")
            onNodeWithTag("gcode-input").performTextInput("M2")
            onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("M2")))
            onNodeWithTag("gcode-scrollbar").assertDoesNotExist()
            highlightedLine(1)
            screenshot("mdi")

            // Keep the last line in view on both screen sizes while editing a scrollable buffer.
            val moves = 24
            input.performTextReplacement("")
            repeat(moves) { saveLine("G1 X${it + 1}") }
            input.performTextInput("M2")
            val lastLine = moves + 2
            onNodeWithTag("keypad-CODE-next").performClick()
            onNodeWithTag("keypad-NUM+-next").assertIsDisplayed().performClick()
            onNodeWithText("CODE 2/2 ▸").assertExists()
            onNodeWithText("NUM+ 2/2 ▸").assertExists()
            onNodeWithTag("gcode-input").performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("gcode-line-$lastLine").assertIsDisplayed().assertIsSelected()
            onNodeWithTag("gcode-input").performTextReplacement("M30")
            onNodeWithTag("gcode-scrollbar").assertIsDisplayed()
            highlightedLine(lastLine)
            screenshot("mdi-page-2")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-$lastLine").assertTextContains("M30").assertIsNotSelected()
            onNodeWithTag("gcode-line-${lastLine + 1}").assertDoesNotExist()
            onNodeWithText("New line").assertExists()
            onNodeWithTag("gcode-input").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")),
            )
        }
    }

    @Test fun `MDI distinguishes stale readings from a disconnected session`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            fixture.report("<Idle|MPos:25,5,1|WCO:1,0,0|WCS:G54>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F5") and isEnabled(), timeoutMillis = 5_000)
            waitUntilExactlyOneExists(hasTestTag("softkey-F5") and isNotEnabled(), timeoutMillis = 6_000)
            onNodeWithTag("softkey-F6").assertIsNotEnabled()
            onNodeWithTag("softkey-F2").assertIsEnabled()
            waitUntilExactlyOneExists(readoutText("STALE"), timeoutMillis = 6_000)
            onNode(readoutText("24.000")).assertIsDisplayed()
            waitUntilExactlyOneExists(hasText("CONNECTED · stale · Idle"), timeoutMillis = 6_000)
            screenshot("mdi-stale")
            runBlocking { fixture.owner.disconnect() }
            waitUntilExactlyOneExists(readoutText("DISCONNECTED"), timeoutMillis = 5_000)
            waitUntilExactlyOneExists(hasText("Controller is disconnected."), timeoutMillis = 5_000)
            onNode(readoutText("24.000")).assertDoesNotExist()
            onNode(readoutText("G54")).assertIsNotSelected()
            screenshot("mdi-disconnected")
        }
    }

    @Test fun `Cycle Start tracks execution separately from editing and resumes without replay`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            val start = onNodeWithTag("softkey-F1")
            start.assertIsNotEnabled()
            val program = listOf(
                "N10 G90",
                "N20 G0 X0 Y0",
                "N30G1X20F120",
                "N40 G1 Y15",
                "N50 G1 X0",
                "N60G1Y0",
                "N70 G0 Z5",
                "N80 M2",
            )
            program.forEach { saveLine(it) }
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
            onNodeWithTag("gcode-line-6").performClick().assertIsSelected()
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("N60 G1 Y5")
            input.performKeyInput { pressKey(Key.Home); pressKey(Key.DirectionRight) }
            val buffer = onNodeWithTag("gcode-buffer")
            val editableBottom = buffer.fetchSemanticsNode().boundsInRoot.bottom

            start.assertIsEnabled().performClick()
            fixture.report("<Run>")
            for (line in program.take(4)) {
                assertEquals("$line\n", fixture.nextCommand())
                fixture.receive("ok")
            }
            assertEquals("${program[4]}\n", fixture.nextCommand())
            val operation = fixture.owner.activeOperation.value as GCodeOperation
            waitUntil(timeoutMillis = 5_000) {
                operation.progress.value.sent == 5 && operation.progress.value.acknowledged == 4
            }
            fixture.report("<Run|Ln:30|MPos:18,0,0|WCO:2,0,0|WCS:G54>")
            waitUntilExactlyOneExists(readoutText("16.000"), timeoutMillis = 5_000)
            val sent = hasTestTag("gcode-sent-line") and hasAnyAncestor(hasTestTag("gcode-line-5"))
            val executing = hasTestTag("gcode-executing-line") and hasAnyAncestor(hasTestTag("gcode-line-3"))
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(sent and hasText("↳"), useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                    onAllNodes(executing and hasText("•"), useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            onNodeWithTag("gcode-line-6").assertIsSelected()
            input.assertDoesNotExist()
            assertTrue(buffer.fetchSemanticsNode().boundsInRoot.bottom > editableBottom)
            onNodeWithTag("keypad-NUM+-8").performClick()
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-6").assertTextContains("N60 G1 Y0")
            highlightedLine(3)
            highlightedLine(6)
            screenshot("mdi-running")
            val tools = onNodeWithTag("softkey-F8")
            tools.assert(hasText("Edit tools")).assertIsNotEnabled().assertIsNotSelected()
            buffer.performKeyInput { pressKey(Key.F8) }
            tools.assertIsNotSelected()
            onNodeWithTag("softkey-F2").assertTextContains("Feed Hold", substring = true).assertIsEnabled()
            onNodeWithTag("gcode-line-6").assertIsSelected()

            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            val followKey = onNodeWithTag("softkey-R1").assertIsSelected()
            screenshot("mdi-running-display-on")
            followKey.performClick().assertIsNotSelected()
            val formatKey = onNodeWithTag("softkey-R5")
            val executingKey = onNodeWithTag("softkey-R6")
            val sentKey = onNodeWithTag("softkey-R7")
            formatKey.performClick()
            executingKey.performClick()
            sentKey.performClick()
            onNodeWithTag("gcode-line-6").assertTextContains("N60G1Y0").assertIsSelected()
            onNode(executing, useUnmergedTree = true).assertDoesNotExist()
            onNode(sent, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Executing line 3", substring = true).assertExists()
            highlightedLine(6)
            screenshot("mdi-running-display-off")
            followKey.performClick().assertIsSelected()
            formatKey.performClick()
            executingKey.performClick()
            sentKey.performClick()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()

            fixture.report("<Run|Ln:50>")
            // Line five is in flight. Only acknowledged source lines can advance the marker.
            onNode(executing, useUnmergedTree = true).assertExists()

            onNodeWithTag("softkey-F2").performClick()
            assertEquals("!", fixture.nextCommand())
            fixture.report("<Hold:1|Ln:50>")
            waitUntilExactlyOneExists(hasText("Held", substring = true), timeoutMillis = 5_000)
            start.assertTextContains("Cycle Start", substring = true).assertIsEnabled().performClick()
            waitUntilExactlyOneExists(hasText("Cycle Start"), timeoutMillis = 5_000)
            onNodeWithText("The command was not sent. Cycle Start requires eligible fresh Idle, Hold:0 or Tool").assertIsDisplayed()
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
            screenshot("mdi-cycle-start-unavailable")
            onNodeWithText("OK").performClick()
            fixture.report("<Hold:0>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            start.assertTextContains("Cycle Start", substring = true).assertIsEnabled()
            onNodeWithText("Held · Executing line 3", substring = true).assertExists()
            input.assertDoesNotExist()
            tools.assertIsNotEnabled()
            screenshot("mdi-held")
            start.performClick()
            assertEquals("~", fixture.nextCommand())
            fixture.report("<Run>")
            fixture.receive("ok")
            for (line in program.drop(5)) {
                assertEquals("$line\n", fixture.nextCommand())
                fixture.receive("ok")
            }
            waitUntil(timeoutMillis = 5_000) {
                operation.progress.value.phase == GCodeOperation.Phase.RUNNING &&
                    operation.progress.value.sent == program.size &&
                    operation.progress.value.acknowledged == program.size
            }
            onNodeWithText("Executing line 3", substring = true).assertExists()
            onNode(executing, useUnmergedTree = true).assertExists()
            start.assertIsNotEnabled()
            fixture.report("<Idle>")
            waitUntilExactlyOneExists(hasText("Completed"), timeoutMillis = 5_000)
            tools.assertIsEnabled().assertIsNotSelected()
            val finalSent = hasTestTag("gcode-sent-line") and hasAnyAncestor(hasTestTag("gcode-line-8"))
            onNode(finalSent, useUnmergedTree = true).assertTextEquals("↳")
            onNodeWithTag("gcode-line-6").assertIsSelected()
            input.assertIsFocused()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("N60 G1 Y5")))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
            onNodeWithTag("gcode-line-8").performClick()
            input.performTextReplacement("N80 M30")
            input.performKeyInput { pressKey(Key.Enter) }
            onNode(finalSent, useUnmergedTree = true).assertDoesNotExist()
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun `Cycle Start stays disabled during Run and continues paused dispatch from Idle without replay`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            saveLine("N10 G1 X1")
            saveLine("N20 G1 X2")
            highlightedLine(2)
            val start = onNodeWithTag("softkey-F1")
            start.assertTextContains("Cycle Start", substring = true).performClick()
            assertEquals("N10 G1 X1\n", fixture.nextCommand())
            val operation = fixture.owner.activeOperation.value as GCodeOperation

            fixture.report("<Run>")
            onNodeWithTag("softkey-F2").performClick()
            assertEquals("!", fixture.nextCommand())
            fixture.report("<Hold:0>")
            // The firmware resumes externally and drains its own queue while host dispatch stays paused.
            fixture.report("<Run>")
            fixture.receive("ok")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and hasText("Cycle Start", substring = true) and isNotEnabled(), timeoutMillis = 5_000)
            screenshot("mdi-cycle-start-paused-running")
            fixture.report("<Idle>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and hasText("Cycle Start", substring = true) and isEnabled(), timeoutMillis = 5_000)
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
            onNodeWithTag("softkey-F8").assertIsNotEnabled()
            screenshot("mdi-cycle-start-paused-idle")

            start.performClick()
            assertEquals("~", fixture.nextCommand())
            fixture.transport.autoStatus = true
            fixture.report("<Run>")
            assertEquals("N20 G1 X2\n", fixture.nextCommand())
            kotlin.test.assertSame(operation, fixture.owner.activeOperation.value)
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { operation.progress.value.acknowledged == 2 }
            fixture.report("<Idle>")
            waitUntilExactlyOneExists(hasText("Completed"), timeoutMillis = 5_000)
        }
    }

    @Test fun `manual changes follow the running operation across modes`() =
        runToolChangeTest { fixture, screenshot, trace ->
            openMdi(fixture)
            fixture.transport.autoStatus = false
            saveLine("T1 M6 ;flat end mill")
            saveLine("M6")
            saveLine("G21")
            onNodeWithTag("softkey-F1").performClick()
            assertEquals("N1 T1 M6 ;flat end mill\n", fixture.nextCommand())
            val operation = fixture.owner.activeOperation.value as GCodeOperation
            fixture.receive("ok")
            assertEquals("N2 M6\n", fixture.nextCommand())
            onNodeWithText("Manual Tool Change").assertDoesNotExist()
            onNode(hasText("Manual") and hasClickAction()).performClick()
            fixture.report("<Tool|T:0|FW:grblHAL>")
            val ready = hasText("F1  Cycle Start") and isEnabled()
            waitUntilExactlyOneExists(ready, timeoutMillis = 5_000)
            assertEquals(0xA3, fixture.nextCommand().single().code)
            fixture.report("<Tool>")
            onNodeWithText("Install tool T1 — flat end mill", substring = true).assertIsDisplayed()
            onNodeWithTag("softkey-F1").assertTextContains("Cycle Start", substring = true).assertIsEnabled()
            onNodeWithTag("softkey-F7").assertTextContains("Abort", substring = true).assertIsEnabled()
            onNodeWithTag("softkey-R1").assertIsNotEnabled()
            onNode(hasText("MDI") and hasClickAction()).assertIsNotEnabled()
            onNodeWithTag("softkey-F8").assertIsNotEnabled()
            screenshot("manual-tool-change")
            onNode(ready).performKeyInput { pressKey(Key.F1) }
            assertEquals("~", fixture.nextCommand())
            onNodeWithText("Manual Tool Change").assertExists()
            fixture.report("<Run>")
            waitUntilDoesNotExist(hasText("Manual Tool Change"), timeoutMillis = 5_000)
            fixture.receive("ok")
            assertEquals("N3 G21\n", fixture.nextCommand())
            fixture.report("<Tool|T:1>")
            waitUntilExactlyOneExists(ready, timeoutMillis = 5_000)
            assertEquals(0xA3, fixture.nextCommand().single().code)
            assertTrue(fixture.owner.activeOperation.value === operation)
            onNodeWithText("Install the requested tool.", substring = true).assertIsDisplayed()
            screenshot("manual-tool-change-generic")
            trace("Clicking Abort")
            onNodeWithTag("softkey-F7").performClick()
            trace("Waiting for Stop command")
            assertEquals("\u0019", fixture.nextCommand())
            trace("Stop command received, sending [MSG:Stop]")
            fixture.receive("[MSG:Stop]")
            trace("Sending Idle")
            fixture.report("<Idle>")
            trace("Waiting for dialog dismissal")
            waitUntilDoesNotExist(hasText("Manual Tool Change"), timeoutMillis = 5_000)
            trace("Waiting for operation to finish")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            onNode(hasText("• Manual") and hasClickAction()).assertIsSelected()
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }

    private fun runToolChangeTest(
        test: suspend SkikoComposeUiTest.(ControllerFixture, ScreenshotCheckpoint, (String) -> Unit) -> Unit,
    ) {
        val start = TimeSource.Monotonic.markNow()
        fun trace(message: String) = System.err.println("[MDI tool change +${start.elapsedNow()}] $message")

        // Capture blocked threads before JUnit interrupts the test at 60 seconds.
        val watchdog = Timer("MDI tool change watchdog", true)
        watchdog.schedule(55.seconds.inWholeMilliseconds) {
            trace("Timeout approaching, dumping JVM threads")
            Thread.getAllStackTraces().forEach { (thread, frames) ->
                System.err.println(frames.joinToString("\n    at ", "${thread.name} [${thread.state}]\n    at "))
            }
        }
        try {
            runAtScreenshotSizes { screenshot ->
                trace("Starting fixture")
                ControllerFixture().use { fixture ->
                    try {
                        test(fixture, screenshot, ::trace)
                    } finally {
                        trace("Closing fixture")
                    }
                }
                trace("Fixture closed, returning to Compose")
            }
            trace("Compose tests completed")
        } finally {
            watchdog.cancel()
        }
    }

    @Test fun `a rejected tool acknowledgment is visible and never automatically retried`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            saveLine("M6")
            val start = hasTestTag("softkey-F1") and isEnabled()
            waitUntilExactlyOneExists(start, timeoutMillis = 5_000)
            fixture.transport.autoStatus = false
            onNode(start).performKeyInput { pressKey(Key.F1) }
            assertEquals("N1 M6\n", fixture.nextCommand())
            fixture.receive("ok")
            fixture.transport.onWrite = { if (it != "?") throw IllegalArgumentException("ack rejected") }
            fixture.report("<Tool>")
            waitUntilExactlyOneExists(hasText("ack rejected", substring = true), timeoutMillis = 5_000)
            fixture.transport.onWrite = null
            assertEquals(0xA3, fixture.nextCommand().single().code)
            onNodeWithTag("softkey-F1").assertIsNotEnabled()
            onNodeWithTag("softkey-F7").assertIsNotEnabled()
            onNodeWithTag("softkey-F8").assertIsEnabled().performClick()
            onNodeWithTag("softkey-F1").assertIsNotEnabled()
            onNodeWithTag("softkey-F7").assertIsEnabled()
            fixture.report("<Tool>")
            onNodeWithText("F1  Cycle Start").assertIsNotEnabled()
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
            fixture.transport.disconnect()
            waitUntilDoesNotExist(hasText("Manual Tool Change"), timeoutMillis = 5_000)
        }
    }

    @Test fun `firmware Hold leaves dispatch open and Cycle Start sends realtime to the same operation`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            saveLine("N10 G1 X1")
            saveLine("N20 G1 X2")
            val cycleStart = onNodeWithTag("softkey-F1")
            cycleStart.assertTextContains("Cycle Start", substring = true).performClick()
            assertEquals("N10 G1 X1\n", fixture.nextCommand())
            val operation = fixture.owner.activeOperation.value as GCodeOperation

            fixture.report("<Hold:0>")
            fixture.receive("ok")
            assertEquals("N20 G1 X2\n", fixture.nextCommand())
            assertTrue(!operation.progress.value.dispatchPaused)
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            cycleStart.assertTextContains("Cycle Start", substring = true).performClick()
            assertEquals("~", fixture.nextCommand())
            kotlin.test.assertSame(operation, fixture.owner.activeOperation.value)

            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { operation.progress.value.acknowledged == 2 }
            fixture.report("<Idle>")
            waitUntilExactlyOneExists(hasText("Completed"), timeoutMillis = 5_000)
        }
    }

    @Test fun `navigation preserves the accepted MDI run and another operation cannot supply its live marker`() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            // This scenario supplies its own Run and Idle reports in order.
            fixture.transport.autoStatus = false
            saveLine("N10 G1 X1")
            onNodeWithTag("softkey-F1").performClick()
            assertEquals("N10 G1 X1\n", fixture.nextCommand())
            val accepted = fixture.owner.activeOperation.value as GCodeOperation
            onNodeWithContentDescription("Util").performClick()
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { accepted.progress.value.acknowledged == 1 }
            fixture.report("<Run|Ln:10>")
            waitUntil(timeoutMillis = 5_000) { accepted.progress.value.executing == 1 }
            onNode(hasText("MDI") and hasClickAction()).performClick()
            onNodeWithText("Executing line 1", substring = true).assertExists()
            fixture.report("<Idle>")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }

            val other = GCodeOperation(listOf("N10 G1 X2"), no.grblcommander.core.commands.CommandSource.Program("other.nc"))
            fixture.owner.run(other)
            assertEquals("N10 G1 X2\n", fixture.nextCommand())
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { other.progress.value.acknowledged == 1 }
            fixture.report("<Run|Ln:10>")
            waitUntil(timeoutMillis = 5_000) { other.progress.value.executing == 1 }
            onNodeWithText("Completed").assertExists()
            onNodeWithTag("gcode-executing-line", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("gcode-input").assertIsDisplayed()
        }
    }

    @Test fun `MDI shows rejection and a single Reset press interrupts an active operation`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            saveLine("N70 G0 X1")
            saveLine("N90 G0 X2")
            highlightedLine(2)
            val start = onNodeWithTag("softkey-F1")
            // Keep the rejection capture free of transient pointer indication on F1.
            start.assertIsEnabled().performKeyInput { pressKey(Key.F1) }
            assertEquals("N70 G0 X1\n", fixture.nextCommand())
            fixture.receive("error:20")
            waitUntilExactlyOneExists(hasText("Line 1 rejected (error:20)"), timeoutMillis = 5_000)
            onNodeWithTag("gcode-input").assertIsDisplayed()
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            // Capture the settled Idle state, including the normal machine readings and recovery actions.
            fixture.report("<Idle|MPos:0,0,0|FS:0,0>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            waitUntilExactlyOneExists(hasTestTag("softkey-F5") and isEnabled(), timeoutMillis = 5_000)
            waitUntilExactlyOneExists(hasTestTag("softkey-F6") and isEnabled(), timeoutMillis = 5_000)
            waitUntilNodeCount(readoutText("(0.000)"), 3, timeoutMillis = 5_000)
            screenshot("mdi-rejected")
            assertTrue(fixture.transport.drainWrites().all { it == "?" })

            start.performClick()
            assertEquals("\n", fixture.nextCommand())
            fixture.receive("ok")
            assertEquals("N70 G0 X1\n", fixture.nextCommand())
            val reset = onNodeWithTag("softkey-F7")
            onNodeWithTag("gcode-input").assertDoesNotExist()
            reset.assertIsEnabled().performClick()
            assertEquals("\u0018", fixture.nextCommand())
            waitUntilExactlyOneExists(hasText("Interrupted · completion unknown", substring = true), timeoutMillis = 5_000)
            waitUntil(timeoutMillis = 5_000) {
                val state = fixture.owner.state.value
                !state.resetInProgress && state.normalCommandsSynchronized
            }
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    @Test fun `Idle with an unowned error shows why Cycle Start is blocked`() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            saveLine("G0 X1")
            highlightedLine(1)
            val start = onNodeWithTag("softkey-F1")
            start.assertIsEnabled()
            fixture.receive("error:20")
            waitUntilExactlyOneExists(hasText("Controller reset is required before sending commands."), timeoutMillis = 5_000)
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isNotEnabled(), timeoutMillis = 5_000)
            assertEquals("Idle", fixture.owner.state.value.status?.executionState)
            screenshot("mdi-start-blocked")
            assertTrue(fixture.transport.drainWrites().all { it == "?" })

            onNodeWithTag("softkey-F7").performKeyInput { pressKey(Key.F7) }
            assertEquals("\u0018", fixture.nextCommand())
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            onNodeWithText("Controller reset is required before sending commands.").assertDoesNotExist()
        }
    }

    @Test fun feedHoldCanBeRequestedWhileCycleStartIsStillWriting() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.report("<Hold:0>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            val releaseStart = CompletableDeferred<Unit>()
            fixture.transport.onWrite = { if (it == "~") releaseStart.await() }
            try {
                onNodeWithTag("softkey-F1").performClick()
                assertEquals("~", fixture.nextCommand())
                onNodeWithTag("softkey-F2").assertIsEnabled().performClick()
            } finally {
                releaseStart.complete(Unit)
            }
            assertEquals("!", fixture.nextCommand())
        }
    }

    @Test fun checkModeAllowsUnlockButNotHome() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            waitUntilExactlyOneExists(hasTestTag("softkey-F5") and isEnabled(), timeoutMillis = 5_000)
            fixture.report("<Check|MPos:0,0,0>")
            waitUntilExactlyOneExists(hasTestTag("softkey-F5") and isNotEnabled(), timeoutMillis = 5_000)
            onNodeWithTag("softkey-F6").assertIsEnabled().performClick()
            assertEquals("\$X\n", fixture.nextCommand())
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
        }
    }

    @Test fun recoveryUsesNormalAdmissionAndLeavesAlarmStateToFirmware() = runComposeUiTest {
        ControllerFixture().use { fixture ->
            openMdi(fixture)
            fixture.report("<Alarm:11|MPos:0,0,0>")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.alarmCode != null }
            onNodeWithTag("softkey-F3").assertIsNotEnabled()
            onNodeWithTag("softkey-F4").assertIsNotEnabled()
            onNodeWithTag("softkey-F5").assertIsEnabled().performClick()
            assertEquals("\$H\n", fixture.nextCommand())
            onNodeWithTag("softkey-F6").assertIsNotEnabled()
            onNodeWithTag("softkey-F7").assertIsEnabled()
            fixture.receive("ok")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.activeOperation.value == null }
            val sequence = fixture.owner.state.value.reportSequence
            fixture.report("<Alarm:11|MPos:0,0,0>")
            waitUntil(timeoutMillis = 5_000) { fixture.owner.state.value.reportSequence > sequence }
            waitUntilExactlyOneExists(hasTestTag("softkey-F6") and isEnabled(), timeoutMillis = 5_000)
            onNodeWithTag("softkey-F6").assertIsEnabled().performClick()
            assertEquals("\$X\n", fixture.nextCommand())
            fixture.receive("error:9")
            waitUntilExactlyOneExists(hasText("Unlock rejected (error:9)"), timeoutMillis = 5_000)
            onNodeWithText("OK").performClick()
            onNodeWithText("Unlock rejected (error:9)").assertDoesNotExist()
            onNodeWithTag("mdi-workspace").assertIsDisplayed()
            assertTrue(fixture.transport.drainWrites().all { it == "?" })
        }
    }

    private fun ComposeUiTest.expectCommand(fixture: ControllerFixture, code: String) {
        val writes = mutableListOf<String>()
        waitUntil(timeoutMillis = 5_000) {
            writes.addAll(fixture.transport.drainWrites().filterNot { it == "?" })
            writes.isNotEmpty()
        }
        assertEquals(listOf("$code\n"), writes)
    }

    private fun readoutText(value: String) = hasText(value) and hasAnyAncestor(hasTestTag("mdi-dro"))

    private fun ComposeUiTest.openMdi(fixture: ControllerFixture) {
        fixture.connect()
        fixture.receive("[AXS:3:XYZ]")
        setContent { CommanderApp(fixture.owner, fixture.settings, fixture.toolChanges) { emptyList() } }
        onNode(hasText("MDI") and hasClickAction()).performClick()
    }

    private fun ComposeUiTest.saveLine(line: String) {
        val input = onNodeWithTag("gcode-input")
        input.performClick().performTextInput(line)
        input.performKeyInput { pressKey(Key.Enter) }
    }

    private fun ControllerFixture.nextCommand() = runBlocking {
        withTimeout(5_000) { transport.nextNonStatusWrite() }
    }

    private fun ControllerFixture.report(report: String) {
        transport.statusReport = report
        receive(report)
    }

    private fun ControllerFixture.receive(line: String) = runBlocking { transport.emit("$line\n") }

}
