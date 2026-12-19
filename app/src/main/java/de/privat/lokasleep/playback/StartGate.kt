// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.playback

/** Alle Aufrufe auf dem Dienst-Hauptthread. Späte Ergebnisse gelten nur für dieselbe Generation. */
class StartGate {
    var generation = 0L
        private set
    var preparingId: String? = null
        private set
    fun begin(id: String): Long? {
        if (preparingId == id) return null
        generation++
        preparingId = id
        return generation
    }
    fun valid(token: Long): Boolean = token == generation
    fun finish(token: Long) { if (valid(token)) preparingId = null }
    fun cancel() { generation++; preparingId = null }
}
