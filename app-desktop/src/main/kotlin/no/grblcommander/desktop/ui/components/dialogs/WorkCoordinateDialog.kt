package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import no.grblcommander.desktop.ui.components.controls.KeyCluster
import no.grblcommander.desktop.ui.components.controls.KeyClusterState
import no.grblcommander.desktop.ui.components.controls.Keymaps
import no.grblcommander.desktop.ui.components.controls.KeypadLayout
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
    private var input by mutableStateOf(selected(initial.toBigDecimal().stripTrailingZeros().toPlainString()))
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
        RightSoftKeySlot.R1 to SoftKeyDefinition(
            "1/2", action = ::halve, enabled = { number != null }, repeatable = false, largeLabel = true,
        ),
    )

    @Composable override fun Content() {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        val width = with(LocalDensity.current) { coordinateKeys.widthInPixels(LocalGridUnit.current.roundToPx()).toDp() }
        BaseDialog("Set ${system.code} $axis", maxPanelWidth = width + 48.dp) {
            OutlinedTextField(
                input, { input = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("coordinate-input"),
                textStyle = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.End),
                label = { Text(if (number == null) "Enter up to 9 digits" else "Work position") },
                isError = number == null,
            )
            KeyCluster(
                remember { KeyClusterState(coordinateKeys) },
                onAction = { editWithKeypad(input, it, { value -> input = value }, ::applyValue) },
            )
        }
    }
}
