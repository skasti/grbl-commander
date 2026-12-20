package no.grblcommander.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import no.grblcommander.desktop.ui.components.dialogs.BaseDialog
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class UiScreenshotsTest {
    @TempDir lateinit var directory: File

    @Test fun `metadata masks only volatile content and opt out retains all pixels at both sizes`() {
        for (size in listOf(Size(1024f, 720f), Size(1680f, 1050f))) {
            runSkikoComposeUiTest(size = size) {
                var value by mutableStateOf("000")
                var handoff by mutableStateOf("12")
                var line by mutableStateOf(3)
                val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                setContent {
                    Column(Modifier.background(Color.White).padding(16.dp)) {
                        Box(Modifier.size(20.dp).testTag("volatile-box").volatileContent()
                            .background(if (value == "000") Color.Red else Color.Blue))
                        // Retained inactive/covered screens clear descendant semantics.
                        Box(Modifier.clearAndSetSemantics {}.drawWithContent {}) {
                            Box(Modifier.size(20.dp).volatileContent().background(Color.Green))
                        }
                        val status = buildAnnotatedString {
                            append("Running · Executing line $line · ")
                            appendVolatileContent("~0.$value s")
                            append(" · Line 5 sent")
                        }
                        Text(status, Modifier.testTag("status").volatileContent(status), style = style)
                        val log = buildAnnotatedString {
                            append("TX COMMAND  G0 [handoff #")
                            appendVolatileContent(handoff)
                            append("]")
                        }
                        BasicTextField(
                            value = log.text,
                            onValueChange = {},
                            readOnly = true,
                            modifier = Modifier.padding(vertical = 3.dp).testTag("log").volatileContent(log),
                            textStyle = style,
                        )
                    }
                }
                val width = size.width.toInt()
                val height = size.height.toInt()
                val name = "${width}x${height}"
                fun metadata(scenario: String) = directory.resolve("$scenario/$name.comparison.json").readText()
                fun png(scenario: String) = ImageIO.read(directory.resolve("$scenario/$name.png"))
                val checkpoint = ScreenshotCheckpoint { scenario, maskVolatileContent ->
                    saveScreenshot(directory, scenario, size, "UiScreenshotsTest.kt", maskVolatileContent)
                }

                onNodeWithTag("status").assertTextEquals("Running · Executing line 3 · ~0.000 s · Line 5 sent")
                val masks = volatileBounds(size)
                assertEquals(3, masks.size)
                assertEquals(listOf(16, 16, 36, 36), masks.first())
                val statusBounds = onNodeWithTag("status").fetchSemanticsNode().boundsInWindow
                val logBounds = onNodeWithTag("log").fetchSemanticsNode().boundsInWindow
                assertTrue(masks[1][0] > statusBounds.left && masks[1][2] < statusBounds.right)
                assertTrue(masks[2][0] > logBounds.left && masks[2][2] < logBounds.right)
                checkpoint("before")
                runOnIdle { value = "055"; handoff = "35" }
                onNodeWithTag("status").assertTextEquals("Running · Executing line 3 · ~0.055 s · Line 5 sent")
                checkpoint("after")
                assertEquals(masks, volatileBounds(size))
                assertEquals(metadata("before"), metadata("after"))
                val before = png("before")
                val after = png("after")
                var changed = 0
                for (y in 0 until height) for (x in 0 until width) {
                    if (before.getRGB(x, y) != after.getRGB(x, y)) {
                        changed++
                        assertTrue(masks.any { x in it[0] until it[2] && y in it[1] until it[3] },
                            "Unexpected pixel difference outside volatile content at ($x, $y)")
                    }
                }
                assertTrue(changed > 0, "Original PNGs must contain the changed values")

                checkpoint("after-unmasked", maskVolatileContent = false)
                assertEquals("{\"volatileBounds\":[]}\n", metadata("after-unmasked"))
                val unmasked = png("after-unmasked")
                assertTrue(after.getRGB(0, 0, width, height, null, 0, width)
                    .contentEquals(unmasked.getRGB(0, 0, width, height, null, 0, width)))

                runOnIdle { line = 4 }
                checkpoint("line-changed")
                val lineChanged = png("line-changed")
                assertTrue((0 until height).any { y ->
                    (0 until width).any { x ->
                        masks.none { x in it[0] until it[2] && y in it[1] until it[3] } &&
                            after.getRGB(x, y) != lineChanged.getRGB(x, y)
                    }
                }, "A neighboring line number must remain visible to pixel comparison")
            }
        }
    }

    @Test fun `global dialog masks dimmed values outside the panel but never obscured or inactive content`() {
        val size = Size(1024f, 720f)
        runSkikoComposeUiTest(size = size) {
            val background = ScreenStack(markedScreen(Alignment.BottomStart))
            background.push(markedScreen(Alignment.TopStart, Alignment.Center))
            val inactive = ScreenStack(markedScreen(Alignment.TopEnd))
            val overlay = ScreenStack(object : Screen<Unit>(Unit) {
                @Composable override fun Content() {
                    BaseDialog("Dialog") { Text("Foreground content") }
                }
            })
            setContent {
                ScreenStackHost(listOf(background, inactive), background, overlay = overlay)
            }
            assertEquals(listOf(listOf(0, 0, 20, 20)), volatileBounds(size))
        }
    }

    private fun markedScreen(vararg positions: Alignment) = object : Screen<Unit>(Unit) {
        @Composable override fun Content() {
            Box(Modifier.fillMaxSize()) {
                positions.forEach { position ->
                    Box(Modifier.align(position).size(20.dp).volatileContent().background(Color.Red))
                }
                Box(Modifier.align(Alignment.BottomEnd).clearAndSetSemantics {}.drawWithContent {}) {
                    Box(Modifier.size(20.dp).volatileContent().background(Color.Green))
                }
            }
        }
    }

}
