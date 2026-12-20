package no.grblcommander.desktop.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertEquals
import no.grblcommander.desktop.ui.components.dialogs.DialogPanel
import no.grblcommander.desktop.ui.navigation.ScreenEntryOnTop
import no.grblcommander.desktop.ui.navigation.ScreenStackDrawn

internal class ScreenshotCheckpoint(private val capture: (String, Boolean) -> Unit) {
    operator fun invoke(scenario: String, maskVolatileContent: Boolean = true) = capture(scenario, maskVolatileContent)
}

private val screenshotDirectory = System.getProperty("grblcommander.uiScreenshotDirectory")?.let(::File)
private val diagnosticScreenshotSize = Size(1680f, 1050f)
private val screenshotSizes = listOf(
    Size(1024f, 720f),
    Size(1680f, 1050f),
)

@OptIn(ExperimentalTestApi::class)
internal fun runAtScreenshotSizes(
    capture: Boolean = true,
    test: suspend SkikoComposeUiTest.(screenshot: ScreenshotCheckpoint) -> Unit,
) = runScreenshotChecks(screenshotDirectory.takeIf { capture }, screenshotSizes, Size(1024f, 768f), test)

/** Standalone diagnostic images are not responsive layout checkpoints. */
@OptIn(ExperimentalTestApi::class)
internal fun runAtDiagnosticScreenshotSize(
    test: suspend SkikoComposeUiTest.(screenshot: ScreenshotCheckpoint) -> Unit,
) = runScreenshotChecks(screenshotDirectory, listOf(diagnosticScreenshotSize), diagnosticScreenshotSize, test)

@OptIn(ExperimentalTestApi::class)
private fun runScreenshotChecks(
    directory: File?,
    captureSizes: List<Size>,
    defaultSize: Size,
    test: suspend SkikoComposeUiTest.(screenshot: ScreenshotCheckpoint) -> Unit,
) {
    // Resolve the synchronous caller before entering the suspending Compose runner.
    val source = if (directory == null) null else Throwable().stackTrace.first {
        it.fileName?.endsWith(".kt") == true && it.fileName != "UiScreenshots.kt"
    }.let { frame ->
        "app-desktop/src/test/kotlin/${frame.className.substringBeforeLast('.').replace('.', '/')}/${frame.fileName}"
    }
    val sizes = if (directory == null) listOf(defaultSize) else captureSizes
    for (size in sizes) {
        runSkikoComposeUiTest(size = size) {
            test(ScreenshotCheckpoint { scenario, maskVolatileContent ->
                if (directory != null) saveScreenshot(directory, scenario, size, requireNotNull(source), maskVolatileContent)
            })
        }
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.saveScreenshot(
    directory: File,
    scenario: String,
    size: Size,
    source: String,
    maskVolatileContent: Boolean = true,
) {
    require(scenario.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))) { "Invalid screenshot scenario: $scenario" }
    val image = captureToImage()
    val bounds = if (maskVolatileContent) volatileBounds(size) else emptyList()
    val width = image.width
    val height = image.height
    assertEquals(size.width.toInt(), width, "$scenario screenshot width")
    assertEquals(size.height.toInt(), height, "$scenario screenshot height")
    val pixels = IntArray(width * height)
    image.readPixels(pixels)
    val output = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    output.setRGB(0, 0, width, height, pixels, 0, width)

    val file = directory.resolve(scenario).resolve("${width}x${height}.png")
    file.parentFile.mkdirs()
    val ownership = file.parentFile.resolve("capture-source.txt")
    check(!ownership.exists() || ownership.readText() == "$source\n") {
        "Screenshot scenario $scenario is shared by different capture sources"
    }
    ownership.writeText("$source\n")
    check(ImageIO.write(output, "png", file)) { "Unable to write screenshot to $file" }
    file.resolveSibling("${width}x${height}.comparison.json").writeText(
        bounds.joinToString(prefix = "{\"volatileBounds\":[", postfix = "]}\n") {
            it.joinToString(prefix = "[", postfix = "]")
        },
    )
}

/** Use the unmerged tree so a parent that merges accessibility semantics cannot expand the mask. */
@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.volatileBounds(size: Size): List<List<Int>> {
    val nodes = onAllNodes(
        SemanticsMatcher.keyIsDefined(VolatileContent) or SemanticsMatcher.keyIsDefined(DialogPanel),
        useUnmergedTree = true,
    ).fetchSemanticsNodes()
    val viewport = Rect(0f, 0f, size.width, size.height)
    return runOnIdle {
        // A global dialog dims the drawn top screen but clears its input semantics.
        // Its opaque panel must never be masked by a volatile value behind it.
        val panels = nodes.filter { DialogPanel in it.config && it.hasForegroundSemantics() }
            .map { it.boundsInWindow }
        nodes.filter { VolatileContent in it.config && it.isDrawnTopEntry() }.flatMap { node ->
            when {
                node.hasForegroundSemantics() -> node.volatileRects()
                panels.isEmpty() || !node.isDimmedTopEntry() -> emptyList()
                else -> node.volatileRects().filter { rect -> panels.none { it.overlaps(rect) } }
            }
        }.mapNotNull { rect ->
            val clipped = rect.intersect(viewport)
            if (clipped.isEmpty) null else listOf(
                floor(clipped.left).toInt(), floor(clipped.top).toInt(),
                ceil(clipped.right).toInt(), ceil(clipped.bottom).toInt(),
            )
        }.distinct().sortedWith(compareBy({ it[1] }, { it[0] }, { it[3] }, { it[2] }))
    }
}

private fun SemanticsNode.ancestry() = generateSequence(this) { it.parent }

private fun SemanticsNode.hasForegroundSemantics() = ancestry().drop(1).none { it.config.isClearingSemantics }

private fun SemanticsNode.isDrawnTopEntry() = ancestry().none {
    it.config.getOrNull(ScreenStackDrawn) == false || it.config.getOrNull(ScreenEntryOnTop) == false
}

private fun SemanticsNode.isDimmedTopEntry(): Boolean {
    val cleared = ancestry().drop(1).filter { it.config.isClearingSemantics }.toList()
    return cleared.any { it.config.getOrNull(ScreenEntryOnTop) == true } &&
        cleared.all {
            it.config.getOrNull(ScreenStackDrawn) == true || it.config.getOrNull(ScreenEntryOnTop) == true
        }
}

private fun SemanticsNode.volatileRects(): List<Rect> {
    val bounds = boundsInWindow
    val ranges = config[VolatileContent]
    if (ranges.isEmpty()) return listOf(bounds)

    val layouts = mutableListOf<TextLayoutResult>()
    val action = config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
    if (action?.invoke(layouts) != true) return emptyList()
    val layout = layouts.singleOrNull() ?: return emptyList()
    return ranges.flatMap { range ->
        // A wrapped span needs one mask per line, not a bounding box
        // spanning unrelated text on the other lines.
        if (range.max > layout.layoutInput.text.length || range.min >= range.max) {
            emptyList()
        } else {
            (layout.getLineForOffset(range.min)..layout.getLineForOffset(range.max - 1)).mapNotNull { line ->
                val start = maxOf(range.min, layout.getLineStart(line))
                val end = minOf(range.max, layout.getLineEnd(line, visibleEnd = true))
                if (start >= end) null else layout.getPathForRange(start, end).getBounds()
                    .translate(positionInWindow).intersect(bounds)
            }
        }
    }
}
