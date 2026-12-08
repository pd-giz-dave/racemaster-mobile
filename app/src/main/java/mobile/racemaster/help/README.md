# help

In-app help: a short collapsible index of topics, per-screen tip popups, and a What's New list.

## Structure

| File | Role |
|---|---|
| `HelpTopics.kt` | The topic texts — short, scannable guidance, one per screen or group of screens. |
| `HelpScreen.kt` | The full help index. |
| `HelpTopicDialog.kt` | The on-demand popup each screen can show for its own topic. |
| `WhatsNew.kt` | Per-version highlights, newest first. Add an entry here for each release. |

## Connections

Depends only on `uikit` and `util`. Used by most screens (their help button).
