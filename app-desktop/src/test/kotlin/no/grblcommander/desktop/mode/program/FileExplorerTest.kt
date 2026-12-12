package no.grblcommander.desktop.mode.program

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.CommanderApp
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
import no.grblcommander.filesystem.nativefs.nativeRootHandle
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class FileExplorerTest {
    @TempDir lateinit var directories: Path

    @Test
    fun browsesLiveControllerVolumesFromProgram() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            setContent { CommanderApp(fixture.owner, fixture.settings) }
            onNodeWithTag("softkey-F1").performClick()
            onNodeWithTag("softkey-F1").performClick()
            awaitText("File Explorer")
            onNodeWithTag("softkey-R1").assertIsNotEnabled()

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
                onAllNodes(hasTestTag("softkey-R1") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("softkey-R1").assert(hasText("Controller")).performClick()
            awaitTag("entry-/")
            awaitTag("entry-/littlefs")
            onNodeWithTag("entry-/littlefs").performClick()
            awaitTag("entry-part.nc")
            onNodeWithTag("entry-jobs").assertExists()
            onNodeWithTag("entry-part.nc").performClick().assertIsSelected()
            onNodeWithTag("softkey-F1").assertIsNotEnabled()
            screenshot("program-explorer-controller-storage")

            runBlocking { fixture.owner.disconnect() }
            awaitText("Controller is unavailable.", substring = true)
            onNodeWithTag("softkey-R1").assertIsNotEnabled()
            onNodeWithTag("entry-part.nc").assertDoesNotExist()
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
        val roots = MutableStateFlow(listOf(
            mount,
            nativeRootHandle(native.toString(), "Workshop"),
            nativeRootHandle(missing.toString(), "Removable"),
            nativeRootHandle(empty.toString(), "Archive"),
        ))
        val caller = LabelScreen("Caller")
        val stack = ScreenStack(caller)
        val results = mutableListOf<File?>()
        FileExplorer(roots).open(caller) { selected ->
            assertSame(caller, stack.top)
            results.add(selected)
        }
        setContent { ExplorerShell(stack) }

        awaitTag("entry-Jobs")
        onNodeWithTag("softkey-R1").assertIsSelected()
        onNodeWithTag("softkey-R2").assert(hasText("Workshop"))
        onNodeWithTag("softkey-R3").assert(hasText("Removable"))
        onNodeWithTag("softkey-R4").assert(hasText("Archive"))
        onNodeWithTag("softkey-F1").assertIsNotEnabled()
        assertEquals(0, jobs.listings)
        onNodeWithTag("tree-Jobs").performTouchInput { click() }
        awaitTag("entry-housing.nc")
        assertEquals(0, nested.listings)
        onNodeWithTag("entry-housing.nc").performClick().assertIsSelected()
        onNodeWithTag("softkey-F1").assertIsEnabled()
        screenshot("program-explorer")

        onNodeWithTag("workspace").performKeyInput {
            keyDown(Key.ShiftLeft)
            pressKey(Key.F2)
            keyUp(Key.ShiftLeft)
        }
        awaitTag("entry-local.nc")
        onNodeWithTag("softkey-R2").assertIsSelected()
        onNodeWithTag("entry-housing.nc").assertDoesNotExist()
        screenshot("program-explorer-native")
        onNodeWithTag("softkey-R3").performTouchInput { click() }
        awaitText("Could not open Removable.", substring = true)
        onNodeWithTag("softkey-R3").assertIsNotEnabled()
        Files.createDirectories(missing)
        Files.writeString(missing.resolve("removable.nc"), "G0 X0")
        onNodeWithTag("softkey-F5").performClick()
        awaitTag("entry-removable.nc")
        onNodeWithTag("softkey-R3").assertIsEnabled()
        onNodeWithTag("softkey-R4").performClick()
        awaitText("Folder is empty.")

        onNodeWithTag("softkey-R1").performClick()
        awaitText("3 items · Selected housing.nc")
        onNodeWithTag("entry-housing.nc").assertIsSelected()
        onNodeWithTag("tree-Archived").assertExists()
        onNodeWithContentDescription("Collapse Jobs").performClick()
        onNodeWithTag("tree-Archived").assertDoesNotExist()
        onNodeWithContentDescription("Expand Jobs").performClick()
        onNodeWithTag("tree-Archived").assertExists()
        onNodeWithTag("workspace").performKeyInput { pressKey(Key.F1) }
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
        val results = mutableListOf<File?>()
        val local = nativeRootHandle(native.toString(), "Local")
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
            runOnIdle { assertEquals(listOf<File?>(null), results) }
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
        val valid = TestFile("valid.nc", mount, "; Program\nG0 X0")
        mount.entries = listOf(denied, unreadable, broken, valid)
        val editor = Editor({ emptyList() }, MutableStateFlow<Folder?>(mount))
        val program = ScreenStack(editor)
        val other = ScreenStack(LabelScreen("Other mode"))
        var active by mutableStateOf(program)
        val draft = TextFieldValue("Unfinished draft", TextRange(4))
        editor.draft = draft
        setContent { ExplorerShell(active, listOf(program, other)) }

        onNodeWithTag("softkey-F1").performClick()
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
        runOnIdle { assertEquals(draft, editor.draft) }

        onNodeWithTag("softkey-F1").performClick()
        awaitTag("entry-broken.nc")
        onNodeWithTag("entry-broken.nc").performClick()
        onNodeWithTag("softkey-F1").performClick()
        awaitText("Could not read broken.nc. Media removed.")
        runOnIdle { assertEquals(draft, editor.draft) }
        screenshot("program-editor-read-error")

        onNodeWithTag("softkey-F1").performClick()
        awaitTag("entry-valid.nc")
        onNodeWithTag("entry-valid.nc").performClick()
        onNodeWithTag("softkey-F1").performClick()
        awaitText("valid.nc")
        runOnIdle { assertEquals("; Program\nG0 X0", editor.draft.text) }
        screenshot("program-editor")
    }

    @Test
    fun keepsFolderScrollAndSelectionWhenSwitchingRoots() = runComposeUiTest {
        val local = Files.createDirectories(directories.resolve("native"))
        val mount = TestFolder("Controller")
        mount.entries = (0..99).map { TestFile("part-${it.toString().padStart(2, '0')}.nc", mount) }
        val stack = ScreenStack(LabelScreen("Caller"))
        FileExplorer(MutableStateFlow(listOf(nativeRootHandle(local.toString(), "Local"), mount))).open(stack)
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

    private fun ComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    @Composable
    private fun ExplorerShell(active: ScreenStack, stacks: List<ScreenStack> = listOf(active)) {
        MaterialTheme(colorScheme = darkColorScheme()) {
            AppShell(ShellState.startup().copy(title = "Program"), currentStack = { active }) {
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
) : Folder {
    override val permissions = Permissions(readable, false, false)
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
    private val contents: String = "",
    readable: Boolean = true,
    private val readError: IOException? = null,
) : File {
    override val permissions = Permissions(readable, false, false)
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

    override suspend fun save(content: ByteArray): Unit = error("Read only")
    override suspend fun delete(): Unit = error("Read only")
}
