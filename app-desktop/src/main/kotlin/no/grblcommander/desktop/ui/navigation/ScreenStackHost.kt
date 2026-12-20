package no.grblcommander.desktop.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex

internal val LocalScreenActive = compositionLocalOf { false }

/** Distinguish retained screen layers from drawn top entries in the unmerged semantics tree. */
internal val ScreenStackDrawn = SemanticsPropertyKey<Boolean>("ScreenStackDrawn") { parent, _ -> parent }
internal val ScreenEntryOnTop = SemanticsPropertyKey<Boolean>("ScreenEntryOnTop") { parent, _ -> parent }

/**
 * A single workspace host for multiple long-lived screen stacks. Stacks are
 * retained by the window; switching the active stack never removes an inactive
 * stack from composition (so ordinary remember state and overlays survive).
 *
 * Each stack still owns its navigation and typed result callbacks. This host
 * only decides which stack is visible and receives operator input.
 */
@Composable
fun ScreenStackHost(
    stacks: List<ScreenStack>,
    activeStack: ScreenStack,
    modifier: Modifier = Modifier,
    overlay: ScreenStack? = null,
) {
    require(stacks.any { it === activeStack }) { "The active stack must be hosted" }
    Box(modifier.fillMaxSize().clipToBounds()) {
        stacks.forEach { stack ->
            key(stack) {
                val active = stack === activeStack
                ScreenStackHost(
                    stack = stack,
                    modifier = Modifier.fillMaxSize()
                        .zIndex(if (active) 1f else 0f)
                        .drawWithContent { if (active) drawContent() }
                        .semantics { this[ScreenStackDrawn] = active },
                    isActive = active && overlay == null,
                )
            }
        }
        if (overlay != null) {
            ScreenStackHost(
                stack = overlay,
                modifier = Modifier.fillMaxSize().zIndex(2f).background(Color.Black.copy(alpha = 0.55f)),
            )
        }
    }
}

/**
 * All entries stay composed in root-to-top drawing order. Each overlay occupies
 * the workspace, with a scrim over the previous entry. Only the top accepts input.
 * An inactive host keeps its compositions but refuses interaction and focus.
 * Shell controls are outside this host; softkey resolution is a separate concern.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ScreenStackHost(stack: ScreenStack, modifier: Modifier = Modifier, isActive: Boolean = true) {
    val focusManager = LocalFocusManager.current
    val topEntry = stack.entries.last()
    val activeFocus = remember(topEntry) { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused

    DisposableEffect(topEntry, isActive, windowFocused) {
        if (!isActive || !windowFocused) topEntry.screen.cancelExclusiveInput()
        onDispose { topEntry.screen.cancelExclusiveInput() }
    }

    LaunchedEffect(topEntry, isActive) {
        if (!isActive) return@LaunchedEffect
        // Includes captured text-field focus: a covered editor must stop receiving keys.
        focusManager.clearFocus(force = true)
        activeFocus.requestFocus()
    }

    Box(modifier.fillMaxSize().clipToBounds()
        .then(if (isActive) Modifier else Modifier.clearAndSetSemantics {})
        .onPreviewKeyEvent { !isActive }
        .pointerInput(isActive) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (!isActive) event.changes.forEach { it.consume() }
                }
            }
        }
        .focusProperties {
            canFocus = isActive
            onEnter = {
                if (!isActive) cancelFocusChange()
            }
        }
        .focusGroup()
    ) {
        stack.entries.forEachIndexed { index, entry ->
            key(entry) {
                val active = isActive && entry === topEntry
                val inputGate = Modifier
                    .onPreviewKeyEvent { !isActive || stack.top !== entry.screen }
                    .pointerInput(entry, isActive) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (!isActive || stack.top !== entry.screen) {
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                    .focusProperties {
                        // Cancel traversal into the entire covered group, not just its root.
                        onEnter = {
                            if (!isActive || stack.top !== entry.screen) {
                                cancelFocusChange()
                            }
                        }
                    }
                    .focusGroup()
                Box(
                    Modifier.fillMaxSize()
                        .then(inputGate)
                        .semantics { this[ScreenEntryOnTop] = entry === topEntry }
                        .then(if (active) Modifier else Modifier.clearAndSetSemantics {}),
                ) {
                    if (index > 0) {
                        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
                    }
                    // Catch blank-area input behind the content, never as an ancestor of
                    // child gestures. Consuming child moves in Final cancels valid clicks.
                    Box(Modifier.matchParentSize().pointerInput(entry) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                event.changes.forEach { it.consume() }
                            }
                        }
                    })
                    Box(
                        Modifier.fillMaxSize()
                            .then(if (active) Modifier.focusRequester(activeFocus) else Modifier)
                            .focusable(enabled = active),
                    ) {
                        CompositionLocalProvider(LocalScreenActive provides active) {
                            entry.screen.Content()
                        }
                    }
                }
            }
        }
    }
}
