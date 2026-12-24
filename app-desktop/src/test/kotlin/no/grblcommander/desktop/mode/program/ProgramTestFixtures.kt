package no.grblcommander.desktop.mode.program

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.*
import no.grblcommander.desktop.ui.TestShell
import no.grblcommander.desktop.ui.awaitTag
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack

@Composable
internal fun ProgramTestShell(
    active: ScreenStack,
    stacks: List<ScreenStack> = listOf(active),
    shell: ShellState = ShellState.startup().copy(title = "Program"),
) = TestShell(active, stacks, shell)

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openProgram(name: String) {
    onNodeWithTag("softkey-R1").assert(hasText("Open file")).performClick()
    awaitTag("entry-$name")
    onNodeWithTag("entry-$name").performClick()
    onNodeWithTag("softkey-F1").performClick()
}
