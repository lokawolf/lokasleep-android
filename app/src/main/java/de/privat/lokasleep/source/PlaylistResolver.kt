// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.source

import android.content.Context
import de.privat.lokasleep.links.YoutubeLinks
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class PlaylistEntry(val videoId: String?, val title: String?)

class PlaylistResolver(context: Context) {
    private val tools = NativeTools(context)
    fun resolve(id: String, canceled: () -> Boolean): List<PlaylistEntry> {
        require(YoutubeLinks.validPlaylistId(id))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        tools.initialize()
        val json = JSONObject(tools.metadata("https://www.youtube.com/playlist?list=$id", canceled, deadline, playlist = true))
        check(json.optString("id") == id && json.optString("_type") == "playlist")
        val entries = json.getJSONArray("entries")
        check(entries.length() in 1..10000)
        return (0 until entries.length()).map { i ->
            val entry = entries.optJSONObject(i)
            val title = entry?.optString("title")?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            val videoId = entry?.optString("id")?.takeIf { YoutubeLinks.validVideoId(it) }
            PlaylistEntry(videoId.takeUnless {
                entry?.optString("availability") in RESTRICTED_AVAILABILITY ||
                    title in setOf("[Private video]", "[Deleted video]")
            }, title)
        }
    }
}

internal val RESTRICTED_AVAILABILITY = setOf("private", "premium_only", "subscriber_only", "needs_auth")
