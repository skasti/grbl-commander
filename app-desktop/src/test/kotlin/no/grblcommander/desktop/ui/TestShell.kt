package no.grblcommander.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost

@Composable
internal fun TestShell(
    active: ScreenStack,
    stacks: List<ScreenStack> = listOf(active),
    shell: ShellState,
) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        AppShell(shell, currentStack = { active }) {
            ScreenStackHost(stacks, active, Modifier.testTag("workspace"))
        }
    }
}
