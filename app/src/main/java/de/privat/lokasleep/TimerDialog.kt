// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Reiner Entwurf: keine Dienst-/Timeränderung vor der ausdrücklichen Bestätigung. */
data class TimerDraft(val text: String = "30", val sliderMinutes: Int = 30) {
    val minutes: Int? get() = text.toIntOrNull()?.takeIf { it in 1..150 }
    fun type(value: String): TimerDraft {
        val next = value.filter { it in '0'..'9' }.take(3)
        return copy(text = next, sliderMinutes = next.toIntOrNull()?.takeIf { it in 1..150 } ?: sliderMinutes)
    }
    fun slide(value: Float): TimerDraft {
        val next = value.roundToInt().coerceIn(1, 150)
        return TimerDraft(next.toString(), next)
    }
}

@Composable
fun TimerDialog(initialMinutes: Int, dismiss: () -> Unit, set: (Int) -> Unit, disable: () -> Unit) {
    var draft by remember { mutableStateOf(TimerDraft(initialMinutes.toString(), initialMinutes)) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val sliderLabel = stringResource(R.string.timer_slider)
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.timer_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft.text, { draft = draft.type(it) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.timer_minutes)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focus.clearFocus() }),
                isError = draft.minutes == null)
            Slider(value = draft.sliderMinutes.toFloat(), valueRange = 1f..150f, steps = 148,
                onValueChange = { keyboard?.hide(); focus.clearFocus(); draft = draft.slide(it) },
                colors = SliderDefaults.colors(activeTickColor = androidx.compose.ui.graphics.Color.Transparent,
                    inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = sliderLabel })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.timer_min), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.timer_max), style = MaterialTheme.typography.bodySmall)
            }
            Text(draft.minutes?.let { pluralStringResource(R.plurals.timer_selection, it, it) }
                ?: stringResource(R.string.timer_invalid), style = MaterialTheme.typography.titleLarge,
                color = if (draft.minutes != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.timer_help), style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = { TextButton(enabled = draft.minutes != null, onClick = { draft.minutes?.let(set) }) {
            Text(stringResource(R.string.timer_set))
        } },
        dismissButton = { TextButton(onClick = disable) { Text(stringResource(R.string.timer_disable)) } })
}
