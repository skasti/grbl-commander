package no.grblcommander.desktop.mode.program

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.filesystem.TestFile
import no.grblcommander.desktop.filesystem.TestFolder
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.*
import no.grblcommander.desktop.ui.components.controls.editor.highlightedLine
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class EditorTest {
    @TempDir lateinit var directories: Path

    @Test
    fun programWaitsForNativeSourcesBeforeChoosingController() = runComposeUiTest {
        val mount = TestFolder("Controller")
        val settings = CompletableDeferred<List<NativeRootConfiguration>>()
        Files.writeString(directories.resolve("local.nc"), "M30")
        ControllerFixture().use { fixture ->
            val editor = Editor({ settings.await() }, MutableStateFlow(mount), fixture.controller)
            val stack = ScreenStack(LabelScreen("Caller"))
            editor.explorer().open(stack)
            setContent { ProgramTestShell(stack) }
            waitUntilExactlyOneExists(hasTestTag("softkey-R4") and isEnabled(), timeoutMillis = 5_000)
            onNodeWithTag("softkey-R4").assert(hasText("Controller")).assertIsNotSelected()
            settings.complete(listOf(
                NativeRootConfiguration(1, "Removable", directories.resolve("missing").toString()),
                NativeRootConfiguration(3, "Jobs", directories.toString()),
            ))
            awaitTag("entry-local.nc")
            waitUntilExactlyOneExists(hasTestTag("softkey-R1") and isEnabled(), timeoutMillis = 5_000)
            onNodeWithTag("softkey-R1").assert(hasText("Removable"))
            onNodeWithTag("softkey-R2").assertIsNotEnabled()
            onNodeWithTag("softkey-R3").assert(hasText("Jobs")).assertIsSelected()
            assertEquals(0, mount.listings)
            onNodeWithTag("softkey-R4").performClick()
            awaitTag("tree-Controller")
        }
    }

    @Test
    fun retainsEditorAndExplorerAcrossModeSwitchesAndPreservesDraftOnReadFailure() = runAtScreenshotSizes { screenshot ->
        val mount = TestFolder("Controller")
        val denied = TestFolder("Protected", mount, readable = false)
        val unreadable = TestFile("locked.nc", mount, readable = false)
        val broken = TestFile("broken.nc", mount, readError = IOException("Media removed."))
        val valid = TestFile(
            "valid.nc", mount,
            "; Program - Check the work offset and tool clearance before starting the finishing pass.\nG0 X0",
        )
        mount.entries = listOf(denied, unreadable, broken, valid)
        ControllerFixture().use { fixture ->
            val program = ScreenStack(Welcome({ emptyList() }, MutableStateFlow(mount), fixture.controller))
            val other = ScreenStack(LabelScreen("Other mode"))
            var active by mutableStateOf(program)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) {
                    ProgramTestShell(active, listOf(program, other))
                }
            }
            onNodeWithTag("softkey-R7").assertIsNotEnabled()
            openProgram("valid.nc")
            awaitText("valid.nc")
            onNodeWithTag("gcode-line-2").assertTextContains("G0 X0")
            onNodeWithTag("softkey-R7").assertIsNotEnabled()
            highlightedLine(2)
            screenshot("program-editor")
            onNodeWithTag("softkey-R4").performClick()

            onNodeWithTag("softkey-R1").performClick()
            awaitTag("entry-Protected")
            onNodeWithTag("entry-Protected").performClick()
            awaitText("Could not open Protected. Permission denied.")
            screenshot("program-explorer-unavailable")
            onNodeWithTag("tree-Controller").performClick()
            awaitTag("entry-locked.nc")
            onNodeWithTag("entry-locked.nc").performClick()
            onNodeWithTag("softkey-F1").assertIsNotEnabled()
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            onNodeWithText("File Explorer").assertDoesNotExist()
            runOnIdle { active = program }
            onNodeWithTag("entry-locked.nc").assertIsSelected()
            onNodeWithTag("softkey-F8").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()

            onNodeWithTag("softkey-R1").performClick()
            awaitTag("entry-broken.nc")
            onNodeWithTag("entry-broken.nc").performClick()
            onNodeWithTag("softkey-F1").performClick()
            awaitText("Could not read broken.nc. Media removed.")
            onNodeWithTag("gcode-line-2").assertIsSelected()
            screenshot("program-editor-read-error")
        }
    }

    @Test
    fun editRequiresBothWritePermissions() = runComposeUiTest {
        val root = TestFolder("Root")
        val folder = TestFolder("Read only")
        val writable = TestFolder("Writable", writable = true)
        root.entries = listOf(
            TestFile("folder.nc", folder, writable = true),
            TestFile("file.nc", writable),
            TestFile("both.nc", writable, writable = true),
        )
        ControllerFixture().use { fixture ->
            val stack = ScreenStack(Editor({ emptyList() }, MutableStateFlow(root), fixture.controller))
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(stack) }
            }
            for (name in listOf("folder.nc", "file.nc", "both.nc")) {
                openProgram(name)
                awaitText(name)
                val edit = onNodeWithTag("softkey-R7")
                if (name == "both.nc") edit.assertIsEnabled() else edit.assertIsNotEnabled()
                onNodeWithTag("softkey-R2").assertIsNotEnabled()
            }
        }
    }

    @Test
    fun savesOnlyCommittedSourceAfterFailedReplacement() = runComposeUiTest {
        val root = TestFolder("Jobs", writable = true)
        val file = TestFile("plate.nc", root, "\uFEFFG0X0\r\nM30\r\n", writable = true)
        root.entries = listOf(file, TestFile("broken.nc", root, readError = IOException("Missing.")))
        ControllerFixture().use { fixture ->
            val program = ScreenStack(Editor({ emptyList() }, MutableStateFlow(root), fixture.controller))
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(program) }
            }
            openProgram(file.name)
            awaitText(file.name)
            val edit = onNodeWithTag("softkey-R7")
            val save = onNodeWithTag("softkey-R2").assert(hasText("Save"))
            save.assertIsNotEnabled()
            edit.performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("gcode-input").performTextReplacement("M2")
            save.assertIsNotEnabled()
            onNodeWithTag("keypad-NUM+-15").performClick()
            save.assertIsEnabled()
            replaceLastLine("M30")
            save.assertIsNotEnabled()
            replaceLastLine("M2")
            openProgram("broken.nc")
            awaitText("Unsaved changes")
            onNodeWithTag("softkey-F2").performClick()
            awaitText("Could not read broken.nc. Missing.")
            edit.assertIsSelected().performClick()
            save.assertIsEnabled().performClick()
            waitUntilExactlyOneExists(hasTestTag("softkey-R7") and isEnabled(), timeoutMillis = 5_000)
            save.assertIsNotEnabled()
            assertEquals("\uFEFFG0X0\r\nM2\r\n", file.contents)
        }
    }

    @Test
    fun runsCommittedEditsWithoutSavingAndRestoresTheDraft() = runAtScreenshotSizes { screenshot ->
        val root = TestFolder("Jobs", writable = true)
        val file = TestFile("plate.nc", root, "N10 G90", writable = true)
        val other = TestFile("other.nc", root, "N10 G91")
        root.entries = listOf(file, other)
        ControllerFixture().use { fixture ->
            fixture.connect()
            runBlocking { fixture.transport.emit("[AXS:3:XYZ]\n") }
            val stack = ScreenStack(Editor({ emptyList() }, MutableStateFlow(root), fixture.controller))
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) {
                    ProgramTestShell(stack, shell = ShellState("Program", "Simulated controller", "CONNECTED"))
                }
            }
            val start = onNodeWithTag("softkey-F1")
            start.assertIsNotEnabled()
            openProgram(file.name)
            awaitText(file.name)
            val edit = onNodeWithTag("softkey-R7")
            edit.performClick()
            onNodeWithText("G55").assertIsEnabled()
            replaceLastLine("N10 G91")
            highlightedLine(1)
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("G90")
            start.assertIsEnabled().performClick()
            onNodeWithText("G55").assertIsNotEnabled()
            onNode(hasText("X") and hasAnyAncestor(hasTestTag("program-dro"))).assertIsNotEnabled()
            val run = fixture.owner.activeOperation.value as GCodeOperation
            assertEquals(CommandSource.Program(file.name), run.source)
            assertEquals(listOf("N10 G91"), run.lines)
            assertEquals("N10 G91\n", runBlocking { withTimeout(5_000) { fixture.transport.nextNonStatusWrite() } })
            assertEquals("N10 G90", file.contents)
            assertEquals(1, file.reads)
            input.assertDoesNotExist()
            edit.assertIsNotEnabled()
            onNodeWithTag("softkey-R1").assertIsNotEnabled()
            onNodeWithTag("softkey-F8").assert(hasText("Edit tools")).assertIsNotEnabled()
            onNodeWithTag("softkey-F2").assertIsEnabled()
            onNodeWithTag("softkey-F7").assertIsEnabled()
            val idle = fixture.transport.statusReport
            fixture.transport.statusReport = "<Run|Ln:10|MPos:12,5,-3|WCO:2,1,0|WCS:G54>"
            runBlocking { fixture.transport.emit("${fixture.transport.statusReport}\nok\n") }
            awaitText("Executing line 1", substring = true)
            onNodeWithTag("gcode-executing-line", useUnmergedTree = true).assertExists()
            screenshot("program-editor-running")
            fixture.transport.statusReport = idle
            runBlocking { fixture.transport.emit("$idle\n") }
            awaitText("Completed")
            edit.assertIsSelected()
            input.assertTextContains("G90")
            onNodeWithTag("softkey-R2").assertIsEnabled()
            openProgram(other.name)
            onNodeWithTag("softkey-F2").assert(hasText("Discard")).performClick()
            awaitText(other.name)
            onNodeWithTag("program-operation-status").assertDoesNotExist()
            edit.assertIsNotEnabled()
            waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
            start.performClick()
            assertEquals(CommandSource.Program(other.name), (fixture.owner.activeOperation.value as GCodeOperation).source)
            assertEquals("N10 G91\n", runBlocking { withTimeout(5_000) { fixture.transport.nextNonStatusWrite() } })
            runBlocking { fixture.transport.emit("ok\n") }
            awaitText("Completed")
            input.assertDoesNotExist()
        }
    }

    private fun ComposeUiTest.replaceLastLine(text: String) {
        onNodeWithTag("softkey-R4").performClick()
        onNodeWithTag("gcode-input").performTextReplacement(text)
        onNodeWithTag("keypad-NUM+-15").performClick()
    }

    @Test
    fun confirmsReplacementAndNewAndStopsOnSaveFailure() = runAtScreenshotSizes { screenshot ->
        val root = TestFolder("Jobs", writable = true)
        val first = TestFile("plate.nc", root, "G0X0", writable = true)
        val second = TestFile("part.nc", root, "M30", writable = true)
        root.entries = listOf(first, second)
        val stack = ScreenStack(LabelScreen("Welcome"))
        ControllerFixture().use { fixture ->
            Editor({ emptyList() }, MutableStateFlow(root), fixture.controller).open(stack)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(stack) }
            }
            openProgram(first.name)
            awaitText(first.name)
            val edit = onNodeWithTag("softkey-R7")
            val newProgram = onNodeWithTag("softkey-R3")
            edit.performClick()
            replaceLastLine("G1X5")
            highlightedLine(1)
            newProgram.performClick()
            awaitText("Unsaved changes")
            screenshot("program-editor-confirm")
            onNodeWithTag("softkey-F8").assert(hasText("Cancel")).performClick()
            edit.assertIsSelected()
            first.saveError = IOException("Disk full.")
            openProgram(second.name)
            onNodeWithTag("softkey-F1").assert(hasText("Save")).performClick()
            awaitText("Could not save plate.nc. Disk full.")
            onNodeWithTag("gcode-line-1").assertTextContains("G1 X5")
            onNodeWithTag("softkey-R2").assertIsEnabled()
            assertEquals(0, second.reads)
            screenshot("program-editor-save-error")
            first.saveError = null
            openProgram(second.name)
            onNodeWithTag("softkey-F1").performClick()
            awaitText(second.name)
            assertEquals("G1X5", first.contents)
            edit.assertIsNotSelected().performClick()
            replaceLastLine("M2")
            newProgram.performClick()
            onNodeWithTag("softkey-F2").assert(hasText("Discard")).performClick()
            awaitText("Untitled")
            assertEquals("M30", second.contents)
        }
    }

    @Test
    fun firstSaveCancelsRetriesWithoutOverwriteAndBindsTheCreatedFile() = runAtScreenshotSizes { screenshot ->
        val directory = Files.createTempDirectory(directories, "jobs")
        val existing = Files.writeString(directory.resolve("existing.nc"), "M30")
        Files.setLastModifiedTime(existing, FileTime.from(java.time.Instant.parse("2026-12-01T12:34:00Z")))
        val destination = directory.resolve("part.nc")
        ControllerFixture().use { fixture ->
            val stack = ScreenStack(Welcome(
                { listOf(NativeRootConfiguration(1, "Jobs", directory.toString())) },
                MutableStateFlow(null), fixture.controller,
            ))
            setContent { CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(stack) } }
            openProgram("existing.nc")
            awaitText("existing.nc")
            onNodeWithTag("softkey-R3").performClick()
            awaitText("Untitled")
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("G90")
            onNodeWithTag("keypad-NUM+-15").performClick()
            input.performTextReplacement("M2")
            onNodeWithTag("keypad-NUM+-15").performClick()
            input.performTextReplacement("draft")
            highlightedLine(2)
            val confirm = onNodeWithTag("softkey-F1")
            val back = onNodeWithTag("softkey-F8")
            val save = onNodeWithTag("softkey-R2")
            onNodeWithTag("softkey-R3").performClick()
            confirm.assert(hasText("Save")).performClick()
            awaitTag("entry-existing.nc")
            screenshot("program-destination")
            back.performClick()
            input.assertTextContains("draft")
            onNodeWithTag("softkey-R3").performClick()
            confirm.performClick()
            awaitTag("entry-existing.nc")
            confirm.assert(hasText("Use folder")).performClick()
            val name = onNodeWithTag("program-filename")
            name.performTextReplacement("cancelled.nc")
            back.performClick()
            input.assertTextContains("draft")
            assertEquals(false, Files.exists(directory.resolve("cancelled.nc")))
            save.performClick()
            awaitTag("entry-existing.nc")
            confirm.performClick()
            name.performTextReplacement("existing.nc")
            confirm.performClick()
            awaitText("Could not save existing.nc.", substring = true)
            assertEquals("M30", Files.readString(directory.resolve("existing.nc")))
            input.assertTextContains("draft")
            save.assertIsEnabled().performClick()
            awaitTag("entry-existing.nc")
            confirm.performClick()
            name.performTextReplacement("part.nc")
            screenshot("program-filename")
            confirm.assert(hasText("Create")).performClick()
            awaitText("part.nc")
            assertEquals("G90\nM2", Files.readString(destination))
            save.assertIsNotEnabled()
            replaceLastLine("M30")
            save.performClick()
            waitUntilExactlyOneExists(hasTestTag("softkey-R7") and isEnabled(), timeoutMillis = 5_000)
            assertEquals("G90\nM30", Files.readString(destination))
            save.assertIsNotEnabled()
        }
    }
}
