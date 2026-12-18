package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import no.grblcommander.desktop.ui.runAtDiagnosticScreenshotSize
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class MpgFixtureTest {
    @field:TempDir
    lateinit var tempDirectory: Path

    @Test fun `recorded mouse samples can be exported and replayed as touch`() = runComposeUiTest {
        val file = tempDirectory.resolve("trace.csv")
        setContent {
            MpgFixture { trace ->
                trace.writeTo(file)
                file.fileName.toString()
            }
        }
        onNodeWithText("Save trace…").assertIsNotEnabled()
        val expected = referenceTrace(-1)
        val wheel = onNodeWithTag("fixture-mpg")
        wheel.replayMpgTrace(expected, MpgReplayInput.Mouse, stepMillis = 8)
        onNodeWithText("Ticks: -7 · counter-clockwise").assertIsDisplayed()
        onNodeWithText("Save trace…").performClick()
        onNodeWithText("Saved trace.csv").assertIsDisplayed()

        val saved = parseMpgTrace(Files.readString(file))
        assertEquals(expected.points.first(), saved.points.first())
        assertEquals(expected.points.last().position, saved.points.last().position)
        assertEquals(96.0, saved.lengthDp, 0.001)
        assertEquals(440L, saved.points.last().elapsedMillis)
        wheel.replayMpgTrace(saved, MpgReplayInput.Touch)
        onNodeWithText("Ticks: -7 · counter-clockwise").assertIsDisplayed()
    }

    @Test fun `capture a drag with the path and tick markers visible`() = runAtDiagnosticScreenshotSize { screenshot ->
        setContent { MpgFixture() }
        onNodeWithText("No controller connected").assertIsDisplayed()
        onNodeWithText("Ticks: 0 · stationary").assertIsDisplayed()
        onNodeWithTag("fixture-mpg").replayMpgTrace(referenceTrace(), MpgReplayInput.Mouse, stepMillis = 8)
        onNodeWithText("Ticks: +7 · clockwise").assertIsDisplayed()
        onNodeWithText("Path: 96.0 dp · 440 ms").assertIsDisplayed()
        screenshot("virtual-mpg-trace")
    }

    @Test fun `waypoint CSV preserves timestamps and rejects invalid traces`() {
        val original = referenceTrace()
        assertEquals(original, parseMpgTrace(original.toCsv().replace("\n", "\r\n")))
        assertFailsWith<IllegalArgumentException> { parseMpgTrace("x,y,t\n0,0,0") }
        assertFailsWith<IllegalArgumentException> { parseMpgTrace("elapsed_ms,x_dp,y_dp\n0,NaN,0") }
        assertFailsWith<IllegalArgumentException> { parseMpgTrace("elapsed_ms,x_dp,y_dp\n0,0,0\n4,0,0\n3,2,0") }
    }
}
