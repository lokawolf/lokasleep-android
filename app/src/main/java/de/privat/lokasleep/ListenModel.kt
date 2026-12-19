// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import de.privat.lokasleep.playback.ConfirmedStarts

/** Überlebt Konfigurationswechsel; Startabsichten werden nie in SavedState/Dateien gespeichert. */
class ListenModel : ViewModel() {
    val starts = ConfirmedStarts()
    var initialized = false
    var input by mutableStateOf("")
    var editing by mutableStateOf(false)
    var queued by mutableStateOf(false)
    var invalid by mutableStateOf(false)
    var commandError by mutableStateOf(false)
    var canceled by mutableStateOf(false)
    var restingExtras by mutableStateOf(Bundle.EMPTY)

    fun edit(value: String) {
        discardPending()
        input = value.take(4097)
        invalid = false; commandError = false; canceled = false
    }

    fun confirm(value: String): Boolean {
        invalid = !starts.confirm(value)
        queued = starts.pending != null
        commandError = false; canceled = false
        if (!invalid) editing = false
        return !invalid
    }

    fun resume() {
        starts.resume()
        queued = starts.pending != null
        editing = false; invalid = false; commandError = false; canceled = false
    }

    fun discardPending() { starts.discardPending(); queued = false }
    fun cancel() {
        starts.cancel(); queued = false; canceled = true; editing = false
    }
}
