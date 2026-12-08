package mobile.racemaster.entrylog

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import mobile.racemaster.util.withClickSound

/** A small "pick one of these action types" dialog — Bibs Mode's own, offering
 *  `EVENT_PICKER_OPTIONS`, for changing an existing entry's type while editing (see
 *  [mobile.racemaster.entrylog.EditEntryScreen]). [options] is what used to make this
 *  reusable between Bibs and CP Mode's own smaller option list before CP Mode was removed (see
 *  TODO.md: "A rationalisation"). */
@Composable
fun ActionPickerDialog(
    options: List<HistoryAction>,
    current: HistoryAction,
    onSelect: (HistoryAction) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose event") },
        text = {
            Column {
                options.forEach { type ->
                    TextButton(onClick = withClickSound { onSelect(type) }, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            if (type == current) "${type.displayName()}  ✓" else type.displayName(),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Start,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = withClickSound(onDismiss)) { Text("Cancel") } },
    )
}
