package no.grblcommander.desktop.ui.layout

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.desktop.ui.navigation.SoftKeySlot
import no.grblcommander.desktop.ui.navigation.SoftKeyTone
import no.grblcommander.desktop.ui.navigation.activateSoftKey

@Composable
internal fun SoftkeyTile(
    slot: SoftKeySlot,
    stack: ScreenStack,
    currentStack: () -> ScreenStack,
    modifier: Modifier = Modifier.Companion,
) {
    val definition = when (slot) {
        is BottomSoftKeySlot -> stack.effectiveBottomKeys[slot]
        is RightSoftKeySlot -> stack.effectiveRightKeys[slot]
    } ?: SoftKeyDefinition.Blank
    // Recompose/dispose clickable when the visible screen's attachment lifetime
    // or effective definition changes. Ordinary enabled/active state does not
    // change these keys and is observed directly by Compose.
    key(stack, stack.entries.last(), definition) {
        // Snapshot reads occur in composition, including predicates retained by modifiers.
        val enabled = stack.top.exclusivePointer == null && definition.enabled() && definition.action != null
        val active = definition.active()
        val positive = enabled && definition.tone == SoftKeyTone.POSITIVE
        val foreground = if (positive) Color.White else if (enabled) ShellColors.text else ShellColors.muted
        Column(
            modifier = modifier
                .testTag("softkey-${slot.shortcut}")
                .semantics { selected = active }
                .softkeyFace(active, positive)
                .clickable(enabled = enabled, role = Role.Button) {
                    activateSoftKey(currentStack, slot)
                }
                .padding(2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val hasContent = definition.label.isNotEmpty() || definition.icon != null
            if (hasContent || stack.top.showUnassignedSoftkeyLabels) {
                Text(slot.shortcut, color = ShellColors.muted, fontSize = 10.sp, lineHeight = 12.sp)
            }
            if (hasContent) {
                Spacer(Modifier.height(2.dp))
                definition.icon?.let {
                    Icon(
                        it,
                        contentDescription = null,
                        tint = foreground,
                        modifier = Modifier.height(20.dp)
                    )
                }
                Text(
                    definition.label,
                    color = foreground,
                    fontSize = if (definition.largeLabel) 24.sp else 11.sp,
                    letterSpacing = 0.sp,
                    lineHeight = if (definition.largeLabel) 28.sp else 12.sp,
                    textAlign = TextAlign.Center,
                    maxLines = if (definition.icon == null) 3 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The tile face is shared by shell softkeys and workspace indicators. */
internal fun Modifier.softkeyFace(active: Boolean, positive: Boolean = false): Modifier {
    val shape = RoundedCornerShape(6.dp)
    val background = when {
        positive -> Color(0xFF1B5E20)
        active -> ShellColors.header
        else -> ShellColors.key
    }
    return border(1.dp, if (active) ShellColors.accent else ShellColors.outline, shape)
        .background(background, shape)
}
