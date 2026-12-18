package no.grblcommander.desktop.mode.manual

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import no.grblcommander.desktop.ui.ComposableController
import no.grblcommander.desktop.ui.components.controls.DigitalReadout
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen

internal class ManualMode(private val controller: ComposableController) : Screen<Unit>(Unit) {
    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F5 to controller.home.softKey(),
        BottomSoftKeySlot.F6 to controller.unlock.softKey(),
        BottomSoftKeySlot.F7 to controller.reset.softKey("🔄\nSoft Reset"),
    )

    @Composable
    override fun Content() {
        Surface(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize().testTag("manual-workspace")) {
                val droHeight = maxHeight * .40f
                val droWidth = droHeight * (4f / 3f)
                DigitalReadout(
                    controller,
                    Modifier.align(Alignment.TopEnd)
                        .padding(top = 8.dp, end = 12.dp)
                        .size(droWidth, droHeight)
                        .testTag("manual-dro"),
                )
            }
        }
    }
}
