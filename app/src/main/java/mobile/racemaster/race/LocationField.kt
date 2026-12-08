package mobile.racemaster.race

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import mobile.racemaster.settings.AppMode
import mobile.racemaster.uikit.HistoryTextField

/** Shared location field for Setup Race and Move (TODO.md: "do not duplicate code, these 2
 *  variants should be the same code") — Bibs Mode is the only mode that ever asks for a
 *  location (Time records irrespective of where the device is, defaulting to "Finish" — see
 *  RaceRepository.recordModeStart's own `effectiveLocation`), so this renders nothing at all for
 *  any other mode rather than showing a field with nothing meaningful to type into it. */
@Composable
fun LocationField(
    mode: AppMode?,
    location: String,
    onLocationChange: (String) -> Unit,
    history: List<String>,
    enabled: Boolean,
    locationValid: Boolean,
) {
    if (mode != AppMode.BIBS) return
    val focusManager = LocalFocusManager.current
    HistoryTextField(
        value = location,
        onValueChange = onLocationChange,
        label = "Location (e.g. Start, Finish, Pen, Close, CP1, CP2-Bridge)",
        history = history,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        modifier = Modifier.fillMaxWidth(),
    )
    if (location.isNotBlank() && !locationValid) {
        Text(
            "Bibs Mode's location must be \"Start\", \"Finish\", \"Pen\", \"Close\", or look like \"CP1\", \"CP2-Bridge\", etc.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
