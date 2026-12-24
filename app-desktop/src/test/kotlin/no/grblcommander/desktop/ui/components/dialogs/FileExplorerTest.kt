package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import no.grblcommander.desktop.filesystem.TestFile
import no.grblcommander.desktop.filesystem.TestFolder
import no.grblcommander.desktop.ui.LabelScreen
import no.grblcommander.desktop.ui.TestShell
import no.grblcommander.desktop.ui.awaitTag
import no.grblcommander.desktop.ui.awaitText
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.runAtScreenshotSizes
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.nativefs.nativeRoot
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@OptIn(ExperimentalTestApi::class)
class FileExplorerTest {
    @TempDir lateinit var directories: Path
    private val shellState = ShellState.startup().copy(title = "Program")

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
        setContent { TestShell(stack, shell = shellState) }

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
            setContent { TestShell(stack, shell = shellState) }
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
    fun keepsFolderScrollAndSelectionWhenSwitchingRoots() = runComposeUiTest {
        val local = Files.createDirectories(directories.resolve("native"))
        val mount = TestFolder("Controller")
        mount.entries = (0..99).map { TestFile("part-${it.toString().padStart(2, '0')}.nc", mount) }
        val stack = ScreenStack(LabelScreen("Caller"))
        FileExplorer(MutableStateFlow(listOf(runBlocking { nativeRoot(local.toString(), "Local") }, mount))).open(stack)
        setContent { TestShell(stack, shell = shellState) }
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
        setContent { TestShell(stack, shell = shellState) }
        awaitText("Could not load file sources. Settings unavailable.")
        for (slot in 1..4) onNodeWithTag("softkey-R$slot").assertIsNotEnabled()
        onNodeWithTag("softkey-F5").performClick()
        awaitText("No file sources available.")
        onNodeWithTag("softkey-F1").assertIsNotEnabled()
        onNodeWithTag("softkey-F8").performClick()
        onNodeWithText("Caller").assertExists()
    }
}
