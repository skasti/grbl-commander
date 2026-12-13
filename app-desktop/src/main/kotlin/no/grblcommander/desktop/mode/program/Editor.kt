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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import no.grblcommander.core.commands.CommandSource
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.mode.shared.ProgramEditor
import no.grblcommander.desktop.ui.components.dialogs.FileExplorer
import no.grblcommander.desktop.ui.components.dialogs.ModalDialog
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.nativefs.nativeRootHandle
import no.grblcommander.machine.session.RealtimeOutcome

class Editor(
    private val loadNativeRoots: suspend () -> List<NativeRootConfiguration>,
    private val controllerRoot: StateFlow<Folder?>,
    controller: Controller,
    reportRealtimeOutcome: (String, RealtimeOutcome) -> Unit = { _, _ -> },
) : ProgramEditor(controller, reportRealtimeOutcome, "program") {
    private var editing by mutableStateOf(false)
    private val available get() = pending == null && !running
    override val commandSource get() = file?.takeIf { pending == null }?.let { CommandSource.Program(it.name) }
    private var file by mutableStateOf<File?>(null)
    private var saved by mutableStateOf<List<String>>(emptyList())
    private var format = SourceFormat()
    private val modified by derivedStateOf { editor.source != saved }
    private val writable get() = file?.let { it.permissions.write && it.folder.permissions.write } == true
    private var pending by mutableStateOf<FileAction?>(null)
    private var error by mutableStateOf<String?>(null)

    override val bottomKeys = super.bottomKeys + mapOf(
        BottomSoftKeySlot.F8 to SoftKeyDefinition(
            "Back", enabled = { available }, action = { leave { finish(Unit) } }, repeatable = false,
        ),
    )

    override val rightKeys = super.rightKeys + mapOf(
        RightSoftKeySlot.R1 to SoftKeyDefinition(
            "Open file", enabled = { available }, action = ::openFile, repeatable = false,
        ),
        RightSoftKeySlot.R2 to SoftKeyDefinition(
            "Save", enabled = { available && writable && modified },
            action = { save() }, repeatable = false,
        ),
        RightSoftKeySlot.R4 to SoftKeyDefinition(
            "Edit", enabled = { available && writable }, active = { editing && available },
            action = { editing = !editing }, repeatable = false,
        ),
    )

    private fun openFile() {
        val nativeRoots = MutableStateFlow(List<Folder?>(3) { null })
        val roots = combine(controllerRoot, nativeRoots) { controller, native -> listOf(controller) + native }
        FileExplorer(
            roots = roots,
            loadRoots = {
                val configured = MutableList<Folder?>(3) { null }
                for (root in loadNativeRoots()) {
                    configured[root.slot - 1] = nativeRootHandle(root.directory, root.label)
                }
                nativeRoots.value = configured
            },
        ).open(this) { selected ->
            if (selected != null) leave { pending = FileAction.Open(selected) }
        }
    }

    private enum class Choice { SAVE, DISCARD, CANCEL }

    private sealed interface FileAction {
        val target: File
        data class Open(override val target: File) : FileAction
        data class Save(override val target: File, val then: () -> Unit = {}) : FileAction
    }

    private fun save(then: () -> Unit = {}) {
        pending = FileAction.Save(checkNotNull(file), then)
    }

    private fun leave(next: () -> Unit) {
        if (!modified) {
            next()
            return
        }
        ModalDialog(
            title = "Unsaved changes",
            message = "Save changes to ${file?.name}?",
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

    private suspend fun load(target: File) {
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
                        withContext(Dispatchers.IO) { action.target.save(format.encode(source)) }
                        saved = source
                    }
                }
            } catch (failure: Exception) {
                ensureActive()
                val operation = if (action is FileAction.Save) "save" else "read"
                val detail = failure.localizedMessage?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                error = "Could not $operation ${action.target.name}. $detail"
                return@LaunchedEffect
            } finally {
                pending = null
            }
            if (action is FileAction.Save) action.then()
        }
        Render(readOnly = !editing || action != null, showKeypads = editing && available) {
            Text(file?.name ?: "Open a program", style = MaterialTheme.typography.titleMedium)
            when (action) {
                is FileAction.Open -> Text("Reading ${action.target.name}…")
                is FileAction.Save -> Text("Saving ${action.target.name}…")
                null -> Unit
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
