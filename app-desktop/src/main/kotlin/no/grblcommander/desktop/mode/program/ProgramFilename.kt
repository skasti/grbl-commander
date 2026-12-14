package no.grblcommander.desktop.mode.program

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.components.controls.GCodeKeyboard
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.editWithKeypad
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition

internal class ProgramFilename(private val folderName: String) : Screen<String?>(null) {
    private var name by mutableStateOf(TextFieldValue())

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            "Create", enabled = { name.text.isNotBlank() }, action = ::submit, repeatable = false,
        ),
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Cancel", action = { finish(null) }, repeatable = false),
    )

    private fun submit() {
        if (name.text.isNotBlank()) finish(name.text)
    }

    @Composable
    override fun Content() {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        Surface(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxSize().padding(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Save in $folderName", style = MaterialTheme.typography.titleLarge)
                    OutlinedTextField(
                        name, { name = it }, singleLine = true, label = { Text("Filename") },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("program-filename"),
                    )
                    Text("Choose a new name. Existing files cannot be replaced.")
                }
                GCodeKeyboard(
                    letters = remember { KeyClusterState(Keymaps.qwerty) },
                    onAction = { editWithKeypad(name, it, { value -> name = value }, ::submit) },
                    modifier = Modifier.fillMaxHeight(),
                )
            }
        }
    }
}
