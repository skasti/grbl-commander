package no.grblcommander.desktop.ui.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SoftKeyLayoutTest {
    @Test fun resizingDistributesSurplusBetweenFixedSlots() = verifyResize(
        1f,
        Viewport(1024, 720, 80),
        Viewport(1024, 1101, 92),
        Viewport(1680, 1050, 124),
        Viewport(2019, 1050, 124),
        Viewport(1024, 720, 80),
    )

    @Test fun fractionalDensityKeepsWholePixelInsetsAndGaps() = verifyResize(
        1.25f,
        Viewport(1281, 901, 100),
        Viewport(1787, 901, 100),
    )

    private data class Viewport(val width: Int, val height: Int, val tileWidth: Int)

    private fun verifyResize(scale: Float, vararg sizes: Viewport) =
        runSkikoComposeUiTest(size = Size(2019f, 1101f), density = Density(scale)) {
            val stack = ScreenStack(object : Screen<Unit>(Unit) {
                @Composable override fun Content() {}
            })
            var viewport by mutableStateOf(Size(1024f, 720f))
            setContent {
                MaterialTheme {
                    Box(Modifier.size(viewport.width.dp, viewport.height.dp)) {
                        AppShell(ShellState.startup(), { stack }) {
                            Box(Modifier.fillMaxSize().testTag("workspace"))
                        }
                    }
                }
            }
            fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            fun px(dp: Int) = (dp * scale).roundToInt().toFloat()
            for ((width, height, tileWidth) in sizes) {
                runOnIdle { viewport = Size(width / scale, height / scale) }
                val right = (1..8).map { bounds("softkey-R$it") }
                val bottom = (1..8).map { bounds("softkey-F$it") } + right.last()
                val tileHeight = tileWidth * 3f / 4
                val minimum = (tileHeight * .30f).roundToInt()
                val edge = px(8)
                for (tile in bottom + right) {
                    assertEquals(Size(tileWidth.toFloat(), tileHeight), tile.size)
                }
                assertEquals(edge, bottom.first().left)
                assertEquals(px(78) + px(9), right.first().top)
                right.forEach { assertEquals(width - edge, it.right) }
                bottom.forEach { assertEquals(height - edge, it.bottom) }
                fun checkGaps(gaps: List<Float>) {
                    assertTrue(gaps.min() >= minimum && gaps.max() - gaps.min() <= 1f, "Gaps at ${width}x$height: $gaps")
                }
                checkGaps(bottom.zipWithNext { a, b -> b.left - a.right })
                checkGaps(right.zipWithNext { a, b -> b.top - a.bottom })
                val workspace = Rect(0f, px(78), width - edge - tileWidth - minimum / 2, height - 2 * edge - tileHeight)
                assertEquals(workspace, bounds("workspace"))
            }
        }
}
