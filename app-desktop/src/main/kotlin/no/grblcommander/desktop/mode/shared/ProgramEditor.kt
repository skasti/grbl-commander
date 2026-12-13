package no.grblcommander.desktop.mode.shared

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import no.grblcommander.core.controller.Controller
import no.grblcommander.desktop.ui.components.controls.DigitalReadout
import no.grblcommander.desktop.ui.components.controls.KeyCluster
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.editor.GCodeEditor
import no.grblcommander.desktop.ui.components.controls.editor.GCodeLineDecorations
import no.grblcommander.desktop.ui.components.controls.editor.Render
import no.grblcommander.desktop.ui.layout.LocalGridUnit

@Composable
internal fun ProgramEditor(
    editor: GCodeEditor,
    controller: Controller,
    tag: String,
    showKeypads: Boolean,
    decorations: GCodeLineDecorations = GCodeLineDecorations(),
    header: @Composable () -> Unit,
) {
    val letters = remember(editor) { KeyClusterState(Keymaps.code) }
    val numbers = remember(editor) { KeyClusterState(Keymaps.numPlus) }
    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag("$tag-workspace")) {
            val droHeight = maxHeight * .40f
            val droWidth = droHeight * (4f / 3f)
            val gridUnit = LocalGridUnit.current
            Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    header()
                    editor.Render(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        decorations = decorations,
                    )
                }
                Column(
                    Modifier.fillMaxHeight(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    DigitalReadout(controller, Modifier.size(droWidth, droHeight).testTag("$tag-dro"))
                    if (showKeypads) {
                        Row(horizontalArrangement = Arrangement.spacedBy(gridUnit)) {
                            KeyCluster(letters, editor::onKeypadAction)
                            KeyCluster(numbers, editor::onKeypadAction)
                        }
                    }
                }
            }
        }
    }
}
