# uikit

Shared look and feel: the theme and the small composables that more than one feature uses. Nothing
here knows about a specific feature's data; feature-specific composables live with their feature.

## Structure

| File | Role |
|---|---|
| `Theme.kt`, `Color.kt`, `Type.kt` | Material 3 theme. |
| `ExtraIcons.kt` | Hand-drawn icons not in the standard set. |
| `ScreenTopBar.kt`, `ModeScreenTopBar.kt` | Top bars (Back/Home/Help logic). |
| `ResetButton.kt`, `UndoLastButton.kt`, `StartButtonLabel.kt` | Shared mode-screen actions. |
| `DiscardChangesDialog.kt`, `HideKeyboardButton.kt`, `HistoryTextField.kt`, `ListClickGuard.kt` | Reusable form and list controls. |
| `SyncStatusLine.kt` | The "N unsynced · last synced" caption. |
| `ViewModelFlows.kt` | Device-wide flows shared by several ViewModels. |

## Connections

Used by every screen. Depends on `util`, `help`, `platformstatus`, `settings`.
