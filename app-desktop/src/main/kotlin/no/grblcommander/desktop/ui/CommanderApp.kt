package no.grblcommander.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import no.grblcommander.core.connection.description
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.DesktopConnectionSettings
import no.grblcommander.desktop.mode.manual.ManualMode
import no.grblcommander.desktop.mode.mdi.MdiMode
import no.grblcommander.desktop.mode.program.Welcome
import no.grblcommander.desktop.mode.utils.terminal.Terminal
import no.grblcommander.desktop.ui.components.dialogs.ControllerActionFailure
import no.grblcommander.desktop.ui.components.dialogs.ControllerActionFailureDialog
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.filesystem.Folder
import no.grblcommander.machine.session.MachineSnapshot.Connection

/** Stable UI context identities, separate from GRBL controller execution states. */
private enum class OperatorMode(val label: String) {
    Program("Program"), Manual("Manual"), Mdi("MDI"), Util("Util"),
}

@Composable
internal fun CommanderApp(
    connection: Controller,
    settings: DesktopConnectionSettings,
    toolChanges: ManualToolChangeHost = remember(connection) { ManualToolChangeHost() },
    loadRoots: suspend () -> List<NativeRootConfiguration>,
) {
    LaunchedEffect(settings) { settings.presentationReady() }
    val failures = remember(connection) { mutableStateListOf<ControllerActionFailure>() }
    val reportFailure: (String, ControllerActionException) -> Unit = { action, failure ->
        failures.add(ControllerActionFailure(action, failure))
    }
    val windowScope = rememberCoroutineScope()
    val controller = remember(connection, windowScope) {
        ComposableController(connection, windowScope, reportFailure)
    }
    val connectionState = controller.observeState()
    val endpoint by connection.selectedEndpoint.collectAsState()
    val controllerRoot = remember(connection) { MutableStateFlow<Folder?>(null) }
    LaunchedEffect(connection) {
        // The Controller can publish state while holding the same lock that storageRoot acquires.
        combine(connection.sessionIdentity, connection.state) { session, snapshot ->
            session?.takeIf { snapshot.connection == Connection.CONNECTED }?.let(connection::storageRoot)
        }.distinctUntilChanged().flowOn(Dispatchers.Default).collect { folder ->
            controllerRoot.value = folder
        }
    }
    // Each application window owns one persistent ScreenStack for each UI mode.
    val stacks = remember(connection) {
        mapOf(
            OperatorMode.Program to ScreenStack(Welcome(loadRoots, controllerRoot, controller)),
            OperatorMode.Manual to ScreenStack(ManualMode(controller)),
            OperatorMode.Mdi to ScreenStack(MdiMode(controller)),
            OperatorMode.Util to ScreenStack(Terminal(controller, settings)),
        )
    }
    var activeMode by remember { mutableStateOf(OperatorMode.Program) }

    val toolDialog = toolChanges.rememberDialog(controller) { name, outcome ->
        ControllerActionException.from(outcome)?.let { reportFailure(name, it) }
    }
    val failure = failures.firstOrNull()
    val overlay = remember(failure) {
        failure?.let {
            ScreenStack(ControllerActionFailureDialog(failure) {
                if (failures.firstOrNull() === failure) failures.removeAt(0)
            })
        }
    } ?: toolDialog

    CompositionLocalProvider(LocalController provides controller) {
        MaterialTheme(colorScheme = darkColorScheme()) {
            AppShell(
                state = ShellState.startup().copy(
                    title = if (activeMode == OperatorMode.Util) "Terminal / Connection" else activeMode.label,
                    context = endpoint?.description() ?: "No controller endpoint selected",
                    connectionStatus = connectionState.connection.name +
                        (if (connectionState.connection == Connection.CONNECTED &&
                            !connection.statusIsFresh()) " · stale" else "") +
                        (connectionState.alarmCode?.let { " · ALARM:$it" }
                            ?: connectionState.status?.executionState?.let { " · $it" }.orEmpty()),
                ),
                currentStack = { overlay ?: stacks.getValue(activeMode) },
                headerControls = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OperatorMode.entries.forEach { mode ->
                            TextButton(
                                onClick = {
                                    if (overlay == null && stacks.getValue(activeMode).top.exclusivePointer == null) {
                                        activeMode = mode
                                    }
                                },
                                enabled = overlay == null && stacks.getValue(activeMode).top.exclusivePointer == null,
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                                    selected = activeMode == mode
                                    if (mode == OperatorMode.Util) contentDescription = "Util"
                                },
                            ) {
                                Text(if (mode == OperatorMode.Util) "⚙" else if (activeMode == mode) "• ${mode.label}" else mode.label,
                                    color = if (activeMode == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                },
            ) {
                ScreenStackHost(
                    stacks = stacks.values.toList(),
                    activeStack = stacks.getValue(activeMode),
                    overlay = overlay,
                )
            }
        }
    }
}
