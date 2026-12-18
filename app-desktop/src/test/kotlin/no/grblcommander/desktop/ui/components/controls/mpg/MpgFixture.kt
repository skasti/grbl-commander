package no.grblcommander.desktop.ui.components.controls.mpg

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

/** Launch from the desktop test sources to try real touch or mouse input without a controller. */
fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "Virtual MPG · Test fixture") {
        MpgFixture()
    }
}

@Composable
internal fun MpgFixture() {
    var count by remember { mutableIntStateOf(0) }
    var last by remember { mutableIntStateOf(0) }
    val direction = when {
        last > 0 -> "clockwise"
        last < 0 -> "counter-clockwise"
        else -> "stationary"
    }
    val signedCount = if (count > 0) "+$count" else count.toString()

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                Text("No controller connected")
                VirtualMpg(
                    onTicks = { ticks ->
                        count += ticks
                        last = ticks
                    },
                    modifier = Modifier.testTag("fixture-mpg"),
                )
                Text("Ticks: $signedCount · $direction")
            }
        }
    }
}
