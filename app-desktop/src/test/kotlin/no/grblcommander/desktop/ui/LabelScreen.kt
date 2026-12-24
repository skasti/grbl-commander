package no.grblcommander.desktop.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import no.grblcommander.desktop.ui.navigation.Screen

internal class LabelScreen(private val label: String) : Screen<Unit>(Unit) {
    @Composable override fun Content() { Text(label) }
}
