// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.playback

import de.privat.lokasleep.source.PlaylistEntry

internal data class PlaylistRow(val position: Int, val title: String?, val available: Boolean)
internal data class PlaylistPage(val rows: List<PlaylistRow>, val nextOffset: Int = -1)

internal fun findPlaylistPage(entries: List<PlaylistEntry>, query: String, offset: Int): PlaylistPage {
    val filter = query.trim()
    fun row(index: Int): PlaylistRow {
        val entry = entries[index]
        return PlaylistRow(index, entry.title, entry.videoId != null)
    }
    if (filter.isNotEmpty() && filter.all { it.isDigit() }) {
        val position = filter.toIntOrNull()?.minus(1)
        return PlaylistPage(if (position != null && position in offset until entries.size) listOf(row(position))
            else emptyList())
    }
    val rows = ArrayList<PlaylistRow>(48)
    for (index in offset until entries.size) {
        if (filter.isNotEmpty() && entries[index].title?.contains(filter, ignoreCase = true) != true) continue
        if (rows.size == 48) return PlaylistPage(rows, index)
        rows.add(row(index))
    }
    return PlaylistPage(rows)
}
