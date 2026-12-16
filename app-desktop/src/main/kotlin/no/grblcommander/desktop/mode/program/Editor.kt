package no.grblcommander.desktop.mode.program

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.mode.shared.ProgramEditor
import no.grblcommander.desktop.ui.components.dialogs.FileExplorer
import no.grblcommander.desktop.ui.components.dialogs.ModalDialog
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.Folder

class Editor(
    private val loadNativeRoots: suspend () -> List<NativeRootConfiguration>,
    private val controllerRoot: StateFlow<Folder?>,
    controller: Controller,
    reportFailure: (String, ControllerActionException) -> Unit = { _, _ -> },
) : ProgramEditor(controller, reportFailure, "program") {
    private var editing by mutableStateOf(false)
    private val available get() = pending == null && !running
    private val title get() = file?.name ?: "Untitled"
    override val commandSource get() = if (pending == null) CommandSource.Program(title) else null
    private var file by mutableStateOf<File?>(null)
    private var saved by mutableStateOf<List<String>>(emptyList())
    private var format = SourceFormat()
    private val modified by derivedStateOf { editor.source != saved }
    private val writable get() = file?.let { it.permissions.write && it.folder.permissions.write } ?: true
    private var pending by mutableStateOf<FileAction?>(null)
    private var error by mutableStateOf<String?>(null)

    override val bottomKeys = super.bottomKeys + mapOf(
        BottomSoftKeySlot.F8 to SoftKeyDefinition(
            "Back", enabled = { available }, action = { leave { finish(Unit) } }, repeatable = false,
        ),
    )

    override val programKeys = mapOf(
        RightSoftKeySlot.R1 to SoftKeyDefinition(
            "Open file", enabled = { available }, action = ::openFile, repeatable = false,
        ),
        RightSoftKeySlot.R2 to SoftKeyDefinition(
            "Save", enabled = { available && writable && (modified || file == null) },
            action = { save() }, repeatable = false,
        ),
        RightSoftKeySlot.R3 to SoftKeyDefinition(
            "New", enabled = { available }, action = { leave { newProgram() } }, repeatable = false,
        ),
        RightSoftKeySlot.R7 to SoftKeyDefinition(
            "Edit", enabled = { available && writable }, active = { editing && available },
            action = { editing = !editing }, repeatable = false,
        ),
    )

    private fun newProgram() {
        replaceSource(emptyList())
        file = null
        format = SourceFormat()
        saved = editor.source
        editing = true
        error = null
    }

    private fun openFile() {
        explorer().open(this) { selected ->
            if (selected is File) leave { pending = FileAction.Open(selected) }
        }
    }

    internal fun explorer(chooseFolder: Boolean = false): FileExplorer {
        val nativeRoots = MutableStateFlow(List<Folder?>(3) { null })
        val roots = combine(nativeRoots, controllerRoot) { native, controller -> native + controller }
        var controllerDefault = false
        return FileExplorer(
            chooseFolder = chooseFolder,
            roots = roots,
            autoSelect = { index -> index < 3 || controllerDefault },
            loadRoots = {
                val configured = loadNativeRoots()
                controllerDefault = configured.isEmpty()
                coroutineScope {
                    for (root in configured) launch {
                        val folder = root.folder()
                        nativeRoots.update { it.toMutableList().apply { this[root.slot - 1] = folder } }
                    }
                }
            },
        )
    }

    private enum class Choice { SAVE, DISCARD, CANCEL }

    private sealed interface FileAction {
        val name: String
        data class Open(val target: File) : FileAction {
            override val name get() = target.name
        }
        class Save(
            override val name: String,
            val then: () -> Unit,
            val write: suspend (ByteArray) -> File,
        ) : FileAction
    }

    private fun save(then: () -> Unit = {}) {
        val target = file
        if (target != null) {
            pending = FileAction.Save(target.name, then) { bytes ->
                target.save(bytes)
                target
            }
            return
        }
        explorer(chooseFolder = true).open(this) { folder ->
            if (folder is Folder) {
                ProgramFilename(folder.name).open(this) { name ->
                    if (name != null) pending = FileAction.Save(name, then) { bytes -> folder.createFile(name, bytes) }
                }
            }
        }
    }

    private fun leave(next: () -> Unit) {
        if (!modified) {
            next()
            return
        }
        ModalDialog(
            title = "Unsaved changes",
            message = "Save changes to $title?",
            cancellationResult = Choice.CANCEL,
            choices = mapOf(
                BottomSoftKeySlot.F1 to ModalDialog.Choice("Save", Choice.SAVE),
                BottomSoftKeySlot.F2 to ModalDialog.Choice("Discard", Choice.DISCARD),
                BottomSoftKeySlot.F8 to ModalDialog.Choice("Cancel", Choice.CANCEL),
            ),
        ).open(this) { choice ->
            when (choice) {
                Choice.SAVE -> save(next)
                Choice.DISCARD -> next()
                Choice.CANCEL -> Unit
            }
        }
    }

    internal suspend fun load(target: File) {
        val (source, encoding) = withContext(Dispatchers.IO) { SourceFormat.decode(target.load()) }
        replaceSource(source)
        editing = false
        saved = editor.source
        format = encoding
        file = target
    }

    @Composable
    override fun Content() {
        val action = pending
        LaunchedEffect(action) {
            if (action == null) return@LaunchedEffect
            error = null
            try {
                when (action) {
                    is FileAction.Open -> load(action.target)
                    is FileAction.Save -> {
                        val source = editor.source
                        file = withContext(Dispatchers.IO) { action.write(format.encode(source)) }
                        if (!writable) editing = false
                        saved = source
                    }
                }
            } catch (failure: Exception) {
                ensureActive()
                val operation = if (action is FileAction.Save) "save" else "read"
                val detail = failure.localizedMessage?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                error = "Could not $operation ${action.name}. $detail"
                return@LaunchedEffect
            } finally {
                pending = null
            }
            if (action is FileAction.Save) action.then()
        }
        Render(readOnly = !editing || action != null, showKeypads = editing && available) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            when (action) {
                is FileAction.Open -> Text("Reading ${action.name}…")
                is FileAction.Save -> Text("Saving ${action.name}…")
                null -> Unit
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
