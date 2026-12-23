package no.grblcommander.desktop.mode.program

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.GCodeOperation
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.CommanderApp
import no.grblcommander.desktop.ui.LocalController
import no.grblcommander.desktop.ui.components.dialogs.FileExplorer
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.Permissions
import no.grblcommander.filesystem.nativefs.nativeRoot
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class FileExplorerTest {
    @TempDir lateinit var directories: Path

    @Test
    fun browsesLiveControllerVolumesFromProgram() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            setContent { CommanderApp(fixture.owner, fixture.settings, fixture.toolChanges) { emptyList() } }
            onNodeWithTag("softkey-R1").performClick()
            awaitText("File Explorer")
            onNodeWithTag("softkey-R4").assertIsNotEnabled()

            var directory = "/"
            fixture.transport.onWrite = { command ->
                val reply = when (command) {
                    "?" -> "[NEWOPT:FS]\n[PLUGIN:FS stream v1.17]\n"
                    "\$FI\n" -> "[FS:fatfs@/]\n[FS:LittleFS@/littlefs]\nok\n"
                    "\$PWD\n" -> "[CWD:$directory]\nok\n"
                    "\$CWD=/littlefs\n", "\$CWD=/\n" -> {
                        directory = command.substringAfter('=').trimEnd()
                        "ok\n"
                    }
                    "\$F+\n" -> {
                        check(directory == "/littlefs")
                        "[FILE:..|SIZE:-1]\n[FILE:jobs|SIZE:-1]\n[FILE:part.nc|SIZE:42]\nok\n"
                    }
                    else -> error("Unexpected controller command: $command")
                }
                fixture.transport.emit(reply)
            }
            fixture.connect()

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasTestTag("softkey-R4") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("softkey-R4").assert(hasText("Controller")).performClick()
            awaitTag("entry-/")
            awaitTag("entry-/littlefs")
            onNodeWithTag("entry-/littlefs").performClick()
            awaitTag("entry-part.nc")
            onNodeWithTag("entry-jobs").assertExists()
            onNodeWithTag("entry-part.nc").performClick().assertIsSelected()
            onNodeWithTag("softkey-F1").assertIsEnabled()
            screenshot("program-explorer-controller-storage")

            runBlocking { fixture.owner.disconnect() }
            awaitText("Controller is unavailable.", substring = true)
            onNodeWithTag("softkey-R4").assertIsNotEnabled()
            onNodeWithTag("entry-part.nc").assertDoesNotExist()
        }
    }

    @Test
    fun programWaitsForNativeSourcesBeforeChoosingController() = runComposeUiTest {
        val mount = TestFolder("Controller")
        val settings = CompletableDeferred<List<NativeRootConfiguration>>()
        Files.writeString(directories.resolve("local.nc"), "M30")
        ControllerFixture().use { fixture ->
            val editor = Editor({ settings.await() }, MutableStateFlow(mount), fixture.controller)
            val stack = ScreenStack(LabelScreen("Caller"))
            editor.explorer().open(stack)
            setContent { ExplorerShell(stack) }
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
    fun navigatesControllerAndNativeRootsWithStableKeysAndReturnsActualFile() = runAtScreenshotSizes { screenshot ->
        val mount = TestFolder("Controller")
        val parts = TestFolder("Fixtures", mount)
        val jobs = TestFolder("Jobs", mount)
        val nested = TestFolder("Archived", jobs)
        val controllerFile = TestFile("housing.nc", jobs, "G0 X10")
        jobs.entries = listOf(controllerFile, nested, TestFile("bracket.nc", jobs))
        mount.entries = listOf(jobs, TestFile("readme.txt", mount), parts)
        val native = Files.createDirectories(directories.resolve("workshop"))
        val localFile = Files.writeString(native.resolve("local.nc"), "G0 X0")
        Files.setLastModifiedTime(localFile, FileTime.from(java.time.Instant.parse("2026-12-01T12:34:00Z")))
        val empty = Files.createDirectories(directories.resolve("archive"))
        val missing = Files.createTempDirectory(directories, "case").resolve("missing")
        val roots = MutableStateFlow(runBlocking {
            listOf(
                nativeRoot(native.toString(), "Workshop"),
                nativeRoot(missing.toString(), "Removable"),
                nativeRoot(empty.toString(), "Archive"),
                mount,
            )
        })
        val caller = LabelScreen("Caller")
        val stack = ScreenStack(caller)
        val results = mutableListOf<FileSystemEntry?>()
        FileExplorer(roots, loadRoots = {
            if (Files.exists(missing)) {
                val removable = nativeRoot(missing.toString(), "Removable")
                roots.value = roots.value.toMutableList().apply { this[1] = removable }
            }
        }).open(caller) { selected ->
            assertSame(caller, stack.top)
            results.add(selected)
        }
        setContent { ExplorerShell(stack) }

        awaitTag("entry-local.nc")
        onNodeWithTag("softkey-R1").assertIsSelected()
        onNodeWithTag("softkey-R4").assert(hasText("Controller"))
        onNodeWithTag("workspace").performKeyInput {
            keyDown(Key.ShiftLeft)
            pressKey(Key.F4)
            keyUp(Key.ShiftLeft)
        }
        awaitTag("tree-Jobs")
        onNodeWithTag("softkey-R1").assert(hasText("Workshop"))
        onNodeWithTag("softkey-R2").assert(hasText("Removable"))
        onNodeWithTag("softkey-R3").assert(hasText("Archive"))
        onNodeWithTag("softkey-F1").assertIsNotEnabled()
        assertEquals(0, jobs.listings)
        onNodeWithTag("tree-Jobs").performTouchInput { click() }
        awaitTag("entry-housing.nc")
        assertEquals(0, nested.listings)
        onNodeWithTag("entry-housing.nc").performClick().assertIsSelected()
        onNodeWithTag("softkey-F1").assertIsEnabled()
        screenshot("program-explorer")

        onNodeWithTag("softkey-R1").performClick()
        awaitTag("entry-local.nc")
        onNodeWithTag("softkey-R1").assertIsSelected()
        onNodeWithTag("entry-housing.nc").assertDoesNotExist()
        screenshot("program-explorer-native")
        onNodeWithTag("softkey-R2").performTouchInput { click() }
        awaitText("Could not open Removable.", substring = true)
        onNodeWithTag("softkey-R2").assertIsNotEnabled()
        Files.createDirectories(missing)
        Files.writeString(missing.resolve("removable.nc"), "G0 X0")
        onNodeWithTag("softkey-F5").performClick()
        awaitTag("entry-removable.nc")
        onNodeWithTag("softkey-R2").assertIsEnabled()
        onNodeWithTag("softkey-R3").performClick()
        awaitText("Folder is empty.")

        onNodeWithTag("softkey-R4").performClick()
        awaitText("3 items · Selected housing.nc")
        onNodeWithTag("entry-housing.nc").assertIsSelected()
        onNodeWithTag("tree-Archived").assertExists()
        onNodeWithContentDescription("Collapse Jobs").performClick()
        onNodeWithTag("tree-Archived").assertDoesNotExist()
        onNodeWithContentDescription("Expand Jobs").performClick()
        onNodeWithTag("tree-Archived").assertExists()
        waitUntilExactlyOneExists(hasTestTag("softkey-F1") and isEnabled(), timeoutMillis = 5_000)
        onNodeWithTag("workspace").performKeyInput { pressKey(Key.F1) }
        awaitText("Caller")
        runOnIdle {
            assertSame(controllerFile, results.single())
            assertEquals(0, controllerFile.reads)
        }
    }

    @Test
    fun cancelsPendingListingsAndDisablesControllerWhenItDisappears() = runAtScreenshotSizes { screenshot ->
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val mount = TestFolder("Controller")
        mount.beforeList = {
            withContext(NonCancellable) {
                started.complete(Unit)
                release.await()
                finished.complete(Unit)
            }
        }
        mount.entries = listOf(TestFile("obsolete.nc", mount))
        val native = Files.createDirectories(directories.resolve("replacement"))
        Files.writeString(native.resolve("current.nc"), "G0")
        val stack = ScreenStack(LabelScreen("Caller"))
        val results = mutableListOf<FileSystemEntry?>()
        val local = runBlocking { nativeRoot(native.toString(), "Local") }
        val roots = MutableStateFlow(listOf<Folder?>(mount, null, local))
        FileExplorer(roots).open(stack, results::add)
        try {
            setContent { ExplorerShell(stack) }
            waitUntil(timeoutMillis = 5_000) { started.isCompleted }
            awaitText("Loading folder…")
            onNodeWithTag("softkey-R2").assertIsNotEnabled()
            onNodeWithTag("softkey-R4").assertIsNotEnabled()
            screenshot("program-explorer-loading")

            roots.value = listOf(null, null, local)
            awaitTag("entry-current.nc")
            onNodeWithTag("softkey-R1").assertIsNotEnabled()
            onNodeWithTag("softkey-R3").assertIsSelected()
            onNodeWithText("Controller is unavailable.").assertExists()
            release.complete(Unit)
            waitUntil(timeoutMillis = 5_000) { finished.isCompleted }
            onNodeWithTag("entry-obsolete.nc").assertDoesNotExist()
            onNodeWithTag("entry-current.nc").assertExists()
            onNodeWithTag("softkey-F8").performClick()
            runOnIdle { assertEquals(listOf<FileSystemEntry?>(null), results) }
        } finally {
            release.complete(Unit)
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
                    ExplorerShell(active, listOf(program, other))
                }
            }
            onNodeWithTag("softkey-R7").assertIsNotEnabled()
            openProgram("valid.nc")
            awaitText("valid.nc")
            onNodeWithTag("gcode-line-2").assertTextContains("G0 X0")
            onNodeWithTag("softkey-R7").assertIsNotEnabled()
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

    private fun ComposeUiTest.openProgram(name: String) {
        onNodeWithTag("softkey-R1").assert(hasText("Open file")).performClick()
        awaitTag("entry-$name")
        onNodeWithTag("entry-$name").performClick()
        onNodeWithTag("softkey-F1").performClick()
    }

    @Test
    fun keepsFolderScrollAndSelectionWhenSwitchingRoots() = runComposeUiTest {
        val local = Files.createDirectories(directories.resolve("native"))
        val mount = TestFolder("Controller")
        mount.entries = (0..99).map { TestFile("part-${it.toString().padStart(2, '0')}.nc", mount) }
        val stack = ScreenStack(LabelScreen("Caller"))
        FileExplorer(MutableStateFlow(listOf(runBlocking { nativeRoot(local.toString(), "Local") }, mount))).open(stack)
        setContent { ExplorerShell(stack) }
        awaitText("Folder is empty.")
        onNodeWithTag("softkey-R2").performClick()
        awaitTag("entry-part-00.nc")
        onNodeWithTag("folder-entries").performScrollToIndex(80)
        onNodeWithTag("entry-part-80.nc").performClick().assertIsSelected()
        onNodeWithTag("softkey-R1").performClick()
        awaitText("Folder is empty.")
        onNodeWithTag("softkey-R2").performClick()
        awaitText("100 items · Selected part-80.nc")
        onNodeWithTag("entry-part-80.nc").assertIsDisplayed().assertIsSelected()
        onNodeWithTag("entry-part-00.nc").assertDoesNotExist()
    }

    @Test
    fun settingsFailureCanBeRetriedAndUnconfiguredSourcesStayDisabled() = runComposeUiTest {
        var attempts = 0
        val stack = ScreenStack(LabelScreen("Caller"))
        FileExplorer(loadRoots = {
            if (attempts++ == 0) throw IOException("Settings unavailable.")
        }).open(stack)
        setContent { ExplorerShell(stack) }
        awaitText("Could not load file sources. Settings unavailable.")
        for (slot in 1..4) onNodeWithTag("softkey-R$slot").assertIsNotEnabled()
        onNodeWithTag("softkey-F5").performClick()
        awaitText("No file sources available.")
        onNodeWithTag("softkey-F1").assertIsNotEnabled()
        onNodeWithTag("softkey-F8").performClick()
        onNodeWithText("Caller").assertExists()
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
                CompositionLocalProvider(LocalController provides fixture.controller) { ExplorerShell(stack) }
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
    fun editsAndSavesOnlyCommittedSourceAcrossModeAndReadOnlyChanges() = runAtScreenshotSizes { screenshot ->
        val root = TestFolder("Jobs", writable = true)
        val file = TestFile("plate.nc", root, "\uFEFFG0X0\r\nM30\r\n", writable = true)
        root.entries = listOf(file, TestFile("broken.nc", root, readError = IOException("Missing.")))
        ControllerFixture().use { fixture ->
            val program = ScreenStack(Editor({ emptyList() }, MutableStateFlow(root), fixture.controller))
            val other = ScreenStack(LabelScreen("Other mode"))
            var active by mutableStateOf(program)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) {
                    ExplorerShell(active, listOf(program, other))
                }
            }
            openProgram(file.name)
            awaitText(file.name)
            val edit = onNodeWithTag("softkey-R7")
            val save = onNodeWithTag("softkey-R2").assert(hasText("Save"))
            val input = onNodeWithTag("gcode-input")
            val dro = onNodeWithTag("program-dro")
            val bounds = dro.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            input.assertDoesNotExist()
            onNodeWithTag("keypad-CODE-0").assertDoesNotExist()
            onNodeWithTag("gcode-line-1").assertTextContains("G0 X0")
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("gcode-line-1").assertTextContains("G0X0")
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            save.assertIsNotEnabled()
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R6").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsNotSelected()
            onNodeWithTag("softkey-R1").assertIsSelected().performClick().assertIsNotSelected()
            screenshot("program-presentation")
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            runOnIdle { active = program }
            onNodeWithTag("softkey-R8").assertIsSelected()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            val workspace = onNodeWithTag("program-workspace").fetchSemanticsNode().boundsInRoot
            val buffer = onNodeWithTag("gcode-buffer")
            val view = buffer.fetchSemanticsNode().boundsInRoot
            assertTrue(view.width <= workspace.width * 0.4f + 1f)
            assertTrue(view.right < bounds.left)
            screenshot("program-editor-view")
            edit.performClick().assertIsSelected()
            assertEquals(bounds, dro.fetchSemanticsNode().boundsInRoot)
            val editing = buffer.fetchSemanticsNode().boundsInRoot
            assertTrue(editing.width <= view.width)
            assertTrue(editing.right < onNodeWithTag("keypad-CODE-0").fetchSemanticsNode().boundsInRoot.left)
            input.performTextReplacement("M2")
            input.performTextInputSelection(TextRange(1))
            onNodeWithTag("keypad-CODE-next").performClick()
            onNodeWithTag("keypad-NUM+-next").performClick()
            save.assertIsNotEnabled()
            edit.performClick()
            input.assertDoesNotExist()
            edit.performClick()
            runOnIdle { active = other }
            onNodeWithText("Other mode").assertExists()
            runOnIdle { active = program }
            onNodeWithText("CODE 2/2 ▸").assertExists()
            onNodeWithText("NUM+ 2/2 ▸").assertExists()
            input.assertTextContains("M2")
            input.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1)))
            onNodeWithTag("keypad-NUM+-15").performClick()
            save.assertIsEnabled()
            replaceLastLine("M30")
            save.assertIsNotEnabled()
            replaceLastLine("M2")
            onNodeWithTag("softkey-R8").performClick().assertIsSelected()
            onNodeWithTag("softkey-R1").assertIsNotSelected().performClick().assertIsSelected()
            onNodeWithTag("softkey-R5").performClick()
            onNodeWithTag("softkey-R6").performClick().assertIsSelected()
            onNodeWithTag("softkey-R7").performClick().assertIsSelected()
            onNodeWithTag("softkey-R8").performClick().assertIsNotSelected()
            screenshot("program-editor-edit")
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
                    ExplorerShell(stack, shell = ShellState("Program", "Simulated controller", "CONNECTED"))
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
            onNodeWithTag("softkey-F8").assertIsNotEnabled()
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
    fun confirmsReplacementAndBackAndStopsOnSaveFailure() = runAtScreenshotSizes { screenshot ->
        val root = TestFolder("Jobs", writable = true)
        val first = TestFile("plate.nc", root, "G0X0", writable = true)
        val second = TestFile("part.nc", root, "M30", writable = true)
        root.entries = listOf(first, second)
        val stack = ScreenStack(LabelScreen("Welcome"))
        ControllerFixture().use { fixture ->
            Editor({ emptyList() }, MutableStateFlow(root), fixture.controller).open(stack)
            setContent {
                CompositionLocalProvider(LocalController provides fixture.controller) { ExplorerShell(stack) }
            }
            openProgram(first.name)
            awaitText(first.name)
            val edit = onNodeWithTag("softkey-R7")
            val back = onNodeWithTag("softkey-F8")
            edit.performClick()
            replaceLastLine("G1X5")
            back.performClick()
            awaitText("Unsaved changes")
            screenshot("program-editor-confirm")
            back.performClick()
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
            back.performClick()
            onNodeWithTag("softkey-F2").assert(hasText("Discard")).performClick()
            awaitText("Welcome")
            assertEquals("M30", second.contents)
        }
    }

    @Test
    fun welcomeOnlyEnablesOpenAndWaitsForSuccessfulRead() = runComposeUiTest {
        val root = TestFolder("Jobs")
        root.entries = listOf(TestFile("broken.nc", root, readError = IOException("Missing.")), TestFile("ok.nc", root))
        ControllerFixture().use { fixture ->
            fixture.connect()
            val stack = ScreenStack(Welcome({ emptyList() }, MutableStateFlow(root), fixture.controller))
            setContent { CompositionLocalProvider(LocalController provides fixture.controller) { ExplorerShell(stack) } }
            val splash = onNodeWithContentDescription("GRBL Commander splash screen")
            for (slot in (1..8).map { "F$it" } + (2..8).map { "R$it" }) {
                onNodeWithTag("softkey-$slot").assertIsNotEnabled()
            }
            onNodeWithTag("softkey-R1").performTouchInput { click() }
            awaitText("File Explorer")
            onNodeWithTag("softkey-F8").performClick()
            splash.assertIsDisplayed()
            openProgram("broken.nc")
            awaitText("Could not read broken.nc. Missing.")
            splash.assertIsDisplayed()
            openProgram("ok.nc")
            awaitText("ok.nc")
            onNodeWithTag("gcode-input").assertDoesNotExist()
            onNodeWithTag("softkey-F8").performClick()
            splash.assertIsDisplayed()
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
            setContent { CompositionLocalProvider(LocalController provides fixture.controller) { ExplorerShell(stack) } }
            openProgram("existing.nc")
            awaitText("existing.nc")
            onNodeWithTag("softkey-R3").performClick()
            awaitText("Untitled")
            val input = onNodeWithTag("gcode-input")
            input.performTextReplacement("M2")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("softkey-R6").performClick()
            input.performTextReplacement("G90")
            screenshot("program-insert")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-1").performClick()
            input.performTextReplacement("")
            onNodeWithTag("keypad-NUM+-15").performClick()
            onNodeWithTag("gcode-line-2").assertIsSelected()
            input.assertTextContains("M2")
            screenshot("program-line-cleared")
            onNodeWithTag("softkey-R4").performClick()
            onNodeWithTag("keypad-NUM+-3").performClick()
            onNodeWithTag("gcode-line-1").assertIsSelected()
            input.assertTextContains("M2")
            screenshot("program-line-deleted")
            onNodeWithTag("softkey-R6").performClick()
            input.performTextReplacement("G90")
            onNodeWithTag("keypad-NUM+-15").performClick()
            input.performTextReplacement("draft")
            val confirm = onNodeWithTag("softkey-F1")
            val back = onNodeWithTag("softkey-F8")
            val save = onNodeWithTag("softkey-R2")
            back.performClick()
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

    private fun ComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    @Composable
    private fun ExplorerShell(
        active: ScreenStack,
        stacks: List<ScreenStack> = listOf(active),
        shell: ShellState = ShellState.startup().copy(title = "Program"),
    ) {
        MaterialTheme(colorScheme = darkColorScheme()) {
            AppShell(shell, currentStack = { active }) {
                ScreenStackHost(stacks, active, Modifier.testTag("workspace"))
            }
        }
    }

    private class LabelScreen(private val label: String) : Screen<Unit>(Unit) {
        @Composable override fun Content() { Text(label) }
    }
}

private class TestFolder(
    override val name: String,
    override val folder: Folder? = null,
    readable: Boolean = true,
    writable: Boolean = false,
) : Folder {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    var entries: List<FileSystemEntry> = emptyList()
    var beforeList: suspend () -> Unit = {}
    var listings = 0
        private set

    override suspend fun list(): List<FileSystemEntry> {
        listings++
        beforeList()
        return entries
    }

    override suspend fun createFile(name: String, content: ByteArray): File = error("Read only")
    override suspend fun createFolder(name: String): Folder = error("Read only")
}

private class TestFile(
    override val name: String,
    override val folder: Folder,
    var contents: String = "",
    readable: Boolean = true,
    writable: Boolean = false,
    private val readError: IOException? = null,
) : File {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    override val extension = FileExtension(name.substringAfterLast('.'))
    override val size = contents.encodeToByteArray().size.toLong()
    var reads = 0
        private set

    override suspend fun load(): ByteArray {
        reads++
        readError?.let { throw it }
        return contents.encodeToByteArray()
    }

    var saveError: IOException? = null

    override suspend fun save(content: ByteArray) {
        check(permissions.write && folder.permissions.write)
        saveError?.let { throw it }
        contents = content.decodeToString()
    }

    override suspend fun delete(): Unit = error("Read only")
}
