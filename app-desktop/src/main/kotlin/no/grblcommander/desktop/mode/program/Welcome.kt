package no.grblcommander.desktop.mode.program

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import no.grblcommander.core.controller.Controller
import no.grblcommander.core.controller.ControllerActionException
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.generated.resources.Res
import no.grblcommander.desktop.generated.resources.grbl_commander_splash
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.definitions
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.Folder
import org.jetbrains.compose.resources.painterResource

class Welcome(
    private val loadNativeRoots: suspend () -> List<NativeRootConfiguration>,
    private val controllerRoot: StateFlow<Folder?>,
    private val controller: Controller,
    private val reportFailure: (String, ControllerActionException) -> Unit,
) : Screen<Unit>(Unit) {
    private fun newEditor() = Editor(loadNativeRoots, controllerRoot, controller, reportFailure)

    private var editor = newEditor()
    private var pending by mutableStateOf<File?>(null)
    private var error by mutableStateOf<String?>(null)

    override val bottomKeys = editor.bottomKeys.mapValues { (_, key) -> key.copy(action = null, enabled = { false }) }
    override val rightKeys = editor.rightKeys.definitions().mapValues { (slot, key) ->
        if (slot == RightSoftKeySlot.R1) key.copy(enabled = { pending == null }, action = ::openFile)
        else key.copy(action = null, enabled = { false }, active = { false })
    }

    private fun openFile() {
        error = null
        editor.explorer().open(this) { pending = it as? File }
    }

    @Composable
    override fun Content() {
        val target = pending
        LaunchedEffect(target) {
            if (target == null) return@LaunchedEffect
            try {
                editor.load(target)
                editor.open(this@Welcome)
                editor = newEditor()
            } catch (failure: Exception) {
                ensureActive()
                val detail = failure.localizedMessage?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName
                error = "Could not read ${target.name}. $detail"
            } finally {
                pending = null
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Image(
                painter = painterResource(Res.drawable.grbl_commander_splash),
                contentDescription = "GRBL Commander splash screen",
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentScale = ContentScale.Fit,
            )
            target?.let { Text("Reading ${it.name}…") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
