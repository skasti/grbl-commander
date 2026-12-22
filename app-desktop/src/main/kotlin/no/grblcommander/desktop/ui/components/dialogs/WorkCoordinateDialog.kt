package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.KeypadLayout
import no.grblcommander.desktop.ui.components.controls.KeypadPanel
import no.grblcommander.desktop.ui.components.controls.editWithKeypad
import no.grblcommander.desktop.ui.layout.LocalGridUnit
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.machine.protocol.WorkCoordinateSystem

private val decimal = Regex("""[+-]?(?:[0-9]+(?:[.,][0-9]*)?|[.,][0-9]+)""")
private val coordinateKeys = KeypadLayout(
    "NUM", gapsBeforeColumns = mapOf(3 to .60f),
    pages = listOf(Keymaps.page("789⌫", "456_", "123_", "−0.↵")),
)

internal class WorkCoordinateDialog(
    private val axis: String,
    private val system: WorkCoordinateSystem,
    initial: String,
) : Screen<BigDecimal?>(null) {
    private val original = initial.toBigDecimal().stripTrailingZeros().toPlainString()
    private var input by mutableStateOf(selected(original))
    private val number: BigDecimal?
        get() = input.text.takeIf { decimal.matches(it) && it.count(Char::isDigit) <= 9 }
            ?.replace(',', '.')?.toBigDecimalOrNull()

    private fun selected(text: String) = TextFieldValue(text, TextRange(0, text.length))

    private fun applyValue() {
        number?.let { finish(it) }
    }

    private fun halve() {
        val value = number ?: return
        input = selected(value.divide(BigDecimal.valueOf(2)).stripTrailingZeros().toPlainString())
    }

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition("OK", action = ::applyValue, enabled = { number != null }, repeatable = false),
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Cancel", action = { finish(null) }, repeatable = false),
    )
    override val rightKeys = mapOf(
        RightSoftKeySlot.R1 to SoftKeyDefinition("½", action = ::halve, enabled = { number != null }, repeatable = false),
    )

    @Composable override fun Content() {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        BaseDialog("Set ${system.code} $axis") {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Current $axis   $original")
                    OutlinedTextField(
                        input, { input = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("coordinate-input"),
                        label = { Text("New work position") },
                        isError = number == null,
                        supportingText = { if (number == null) Text("Enter a number with up to 9 digits.") },
                    )
                    Text("R1 halves the value. Press OK to set the position without moving the machine.")
                }
                val unit = LocalGridUnit.current
                KeypadPanel(
                    remember { listOf(KeyClusterState(coordinateKeys)) },
                    onAction = { editWithKeypad(input, it, { value -> input = value }, ::applyValue) },
                    modifier = Modifier.size(unit * 5.5f, unit * 5f),
                )
            }
        }
    }
}
