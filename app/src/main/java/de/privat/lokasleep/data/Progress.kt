// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.data

import de.privat.lokasleep.links.YoutubeLinks
import org.json.JSONObject

/** Index und Anzahl sind erst nach erfolgreicher Zuordnung bekannt. */
data class PlaylistProgress(val id: String, val index: Int? = null, val size: Int? = null)

data class Progress(
    val videoId: String,
    val title: String,
    val channel: String,
    val positionMs: Long,
    val durationMs: Long,
    val playlist: PlaylistProgress? = null
) {
    val resumePositionMs: Long
        get() = if (durationMs > 0 && positionMs >= durationMs) 0 else positionMs
}

internal object ProgressJson {
    fun read(json: JSONObject): Progress {
        val version = json.getInt("version")
        check(version in 1..2)
        val id = json.getString("videoId")
        check(YoutubeLinks.validVideoId(id))
        val playlist = if (version == 2 && json.has("playlistId")) {
            val listId = json.getString("playlistId")
            check(YoutubeLinks.validPlaylistId(listId))
            val size = json.optInt("playlistSize").takeIf { it in 1..10000 }
            val index = json.optInt("playlistIndex").takeIf { size != null && it in 1..size }
            PlaylistProgress(listId, index, size.takeIf { index != null })
        } else null
        return Progress(id, json.getString("title"), json.optString("channel"),
            json.getLong("positionMs").coerceAtLeast(0), json.optLong("durationMs").coerceAtLeast(0), playlist)
    }

    fun write(progress: Progress, updatedAtMs: Long): JSONObject =
        JSONObject().put("version", 2).put("videoId", progress.videoId)
            .put("canonicalUrl", "https://www.youtube.com/watch?v=${progress.videoId}")
            .put("title", progress.title).put("channel", progress.channel)
            .put("positionMs", progress.positionMs).put("durationMs", progress.durationMs)
            .put("updatedAtMs", updatedAtMs).apply {
                progress.playlist?.let {
                    put("playlistId", it.id)
                    it.index?.let { index -> put("playlistIndex", index) }
                    it.size?.let { size -> put("playlistSize", size) }
                }
            }
}
