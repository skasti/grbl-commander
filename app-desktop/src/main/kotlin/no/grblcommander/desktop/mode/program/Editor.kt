package no.grblcommander.desktop.mode.program

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.ui.components.dialogs.FileExplorer
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.nativefs.nativeRootHandle

class Editor(
    private val loadNativeRoots: suspend () -> List<NativeRootConfiguration>,
    private val controllerRoot: StateFlow<Folder?>,
) : Screen<Unit>(Unit) {
    internal var draft by mutableStateOf(TextFieldValue())
    private var file by mutableStateOf<File?>(null)
    private var pendingFile by mutableStateOf<File?>(null)
    private var readError by mutableStateOf<String?>(null)

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition("Open file", enabled = { pendingFile == null }, action = ::openFile, repeatable = false),
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Back", action = { finish(Unit) }, repeatable = false),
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
            if (selected != null) pendingFile = selected
        }
    }

    @Composable
    override fun Content() {
        val selected = pendingFile
        LaunchedEffect(selected) {
            if (selected == null) return@LaunchedEffect
            readError = null
            try {
                val text = withContext(Dispatchers.IO) { selected.load().decodeToString(throwOnInvalidSequence = true) }
                draft = TextFieldValue(text.removePrefix("\uFEFF"))
                file = selected
            } catch (failure: Exception) {
                ensureActive()
                val detail = failure.localizedMessage?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                readError = "Could not read ${selected.name}. $detail"
            } finally {
                pendingFile = null
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file?.name ?: "Untitled program", style = MaterialTheme.typography.titleLarge)
                if (selected != null) Text("Reading ${selected.name}…")
                readError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("Program draft") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    readOnly = selected != null,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}
