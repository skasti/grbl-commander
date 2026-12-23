# Desktop dialogs

The desktop `ui.components.dialogs` package provides these Compose primitives. Workspace dialogs use the owning
[screen stack](screen-stack.md) for opening and result delivery.

## BaseDialog and ModalDialog

![Connection interruption confirmation over the dimmed form, with Disconnect on F1 and Cancel on F8](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/connection-interruption-confirmation/1024x720.png)

`ui.components.dialogs.BaseDialog` is a Compose layout for a centered surface
inside the workspace. It supplies consistent sizing, padding, and styling,
and scrolls the title and body together when space is limited. Callers supply
the title and a composable body slot.

`ui.components.dialogs.ModalDialog<R>` uses `BaseDialog` to display a message
and provides labelled bottom-softkey choices carrying typed result values.
Open this `Screen<R>` with an explicit parent and handle the result after the
parent has been restored:

```kotlin
ModalDialog(
    title = "Discard changes?",
    message = "Discard the unsaved edits?",
    cancellationResult = false,
    choices = mapOf(
        BottomSoftKeySlot.F1 to ModalDialog.Choice("Discard", true),
        BottomSoftKeySlot.F8 to ModalDialog.Choice("Cancel", false),
    ),
).open(this@ParentScreen) { confirmed ->
    if (confirmed) discardChanges()
}
```

The persistent bottom softkeys supply choices through the existing pointer and
keyboard activation path. The caller supplies labels, slots and result values.

Both key banks replace inherited bindings. Unassigned slots, including all right
keys, are blank, so covered form actions and Util navigation cannot leak through.
The host provides [overlay input isolation and typed result delivery](screen-stack.md#screen-navigation).
Pending dialogs use the same [retained mode stacks](screen-stack.md#independent-mode-stacks)
as any other screen.

## OptionSelectDialog

![Serial port selector with six choices, Next page on F7 and Cancel on F8](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/connection-port-page-one/1024x720.png)

`OptionSelectDialog<R>` renders typed options through `BaseDialog`. Each
option supplies a label, a result value and an optional icon. The caller
supplies a suspending loader and empty or failure content. Loading is tied to
the dialog composition. Covering the dialog or switching modes retains that
composition. Removing it cancels its loading work.

Up to six numbered touch rows correspond to F1–F6. Unavailable rows have
disabled actions. F7 is present only for multiple pages and wraps after the
last page. F8 returns the cancellation value. The selector replaces both
softkey banks. Keep data acquisition and feature-specific choices in the
calling mode, as in the [connection form](controller-connection.md#connection-form).


## File Explorer

`ui.components.dialogs.FileExplorer` is a file picker that fills the workspace
on the calling screen's mode stack. The caller supplies an observable ordered
list of `Folder` handles. Each handle's name labels its right softkey. Null
entries leave their slots disabled. **Open** returns
the selected `File` handle. In folder selection mode **Use folder**
returns the current writable `Folder` after its listing succeeds. **Cancel** returns `null`. Each caller decides how
to use the result after its screen is restored.

Select a folder in either pane to browse its immediate entries. Use the
tree's disclosure buttons to collapse or expand branches. The detail list
sorts folders first, then files, by name. Size is shown in bytes and
modification time in local time when available. The dialog retains visited
roots' tree and folder state while open, including across mode switches.

| Softkey | Action |
| --- | --- |
| R1–R4 | Root folders in the order supplied by the caller |
| F1 | Open the selected readable file or choose the current destination folder |
| F5 | Refresh the current listing or retry loading file sources |
| F8 | Cancel and return to the caller |

The dialog uses the [filesystem contract](filesystem.md) for all folders.
If a root fails to open, the dialog displays the error and disables its slot.
**Refresh** allows another attempt. If the active root disappears, the dialog
reports the loss and selects the first readable root eligible for automatic
selection. Callers can restrict automatic selection without disabling manual
selection. New roots can be selected as they arrive while others are loading.

![File Explorer at 1024 × 720](https://raw.githubusercontent.com/skasti/grbl-commander/pr-assets/main/program-explorer/1024x720.png)

## Global dialogs

The window presents a global dialog as a `ScreenStack` over the workspace.
The selected mode stays visible behind the scrim with its navigation intact.
Mode selection is disabled while the dialog is open. The dialog supplies both
softkey banks through `AppShell`, so keyboard shortcuts and touch tiles share
the same actions. Unassigned keys are blank and disabled.

### Manual tool change dialog

The [manual tool change prompt](programs-macros-tools.md#manual-tool-changes)
stays visible until the machine leaves Tool or disconnects. Completion of
a Terminal command does not dismiss it. The dialog buttons share the actions and enabled state of
**F1 Cycle Start** and **F7 Abort**. Escape and outside
clicks cannot complete a tool change. Realtime failures appear above it.
The host collects controller state and runs Cycle Start and Abort on
`Dispatchers.Main`. This keeps the wait for Stop confirmation outside
Skiko's composition dispatcher while the session publishes status under lock.

## Controller action failure dialogs

Terminal, Program and MDI launch [operator actions](controller.md#operator-actions)
through `ComposableController` in the window's coroutine scope. Switching screens
does not cancel a pending request or change where its failure appears.
The window presents failures above the workspace. The title names the action.
The message distinguishes an unsent command, a firmware rejection with its
error code and an unconfirmed outcome. **F8 Dismiss** and the **OK** button
both restore the previous screen or a still-pending tool change.
The outcome is visible even after the operator navigates away from the originating
screen. Background status polling does not open this dialog.
