# help

In-app help: a short collapsible index of topics, per-screen tip popups, and a What's New list.

## Structure

| File | Role |
|---|---|
| `HelpTopics.kt` | The topic texts — short, scannable guidance, one per screen or group of screens. |
| `HelpScreen.kt` | The full help index. |
| `HelpTopicDialog.kt` | The on-demand popup each screen can show for its own topic. |
| `WhatsNew.kt` | Loads the per-version highlights from `res/raw/whats_new.json` (newest first; add an entry there for each release). The same file is published to the server for the updater. |

## Connections

Depends only on `uikit` and `util`. Used by most screens (their help button).
