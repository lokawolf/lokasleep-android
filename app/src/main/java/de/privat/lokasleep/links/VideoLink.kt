// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.links

import java.net.URI
import java.net.URLDecoder

sealed interface ListeningLink { val identity: String }
data class PlaylistLink(val playlistId: String) : ListeningLink {
    override val identity: String get() = "playlist:$playlistId"
}
data class VideoLink(val videoId: String, val startMs: Long = 0,
    val playlistId: String? = null, val playlistIndex: Int? = null) : ListeningLink {
    val canonicalUrl: String get() = "https://www.youtube.com/watch?v=$videoId"
    override val identity: String get() = "video:$videoId:$startMs:${playlistId.orEmpty()}:${playlistIndex ?: 0}"
}

/** Adaptiert aus LokaYouDownload. Nur die kanonische ID verlässt diese Grenze. */
object YoutubeLinks {
    private val id = Regex("[A-Za-z0-9_-]{11}")
    private val playlistId = Regex("[A-Za-z0-9_-]{2,100}")
    private val urls = Regex("https?://[^\\s<>\"]+", RegexOption.IGNORE_CASE)
    fun parseInput(text: String): ListeningLink? = runCatching {
        val uri = checkedUri(text) ?: return null
        if (uri.host?.lowercase() in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com") && uri.path == "/playlist") {
            val query = parameters(uri.rawQuery.orEmpty())
            if (query.containsKey("v")) return null
            val list = query["list"]?.singleOrNull()?.takeIf { validPlaylistId(it) } ?: return null
            PlaylistLink(list)
        } else parse(text)
    }.getOrNull()

    private fun checkedUri(text: String): URI? {
        if (text.length > 4096) return null
        val matches = urls.findAll(text.trim()).toList()
        if (matches.size != 1) return null
        return URI(matches.single().value.trimEnd('.', ',', ')', ';')).takeIf {
            it.userInfo == null && it.port in listOf(-1, 80, 443)
        }
    }
    internal fun validVideoId(value: String) = id.matches(value)
    internal fun validPlaylistId(value: String) = playlistId.matches(value)
    fun parse(text: String): VideoLink? = runCatching {
        val uri = checkedUri(text) ?: return null
        val query = parameters(uri.rawQuery.orEmpty())
        val parts = uri.path.orEmpty().trim('/').split('/')
        val videoId = when (uri.host?.lowercase()) {
            "youtu.be", "www.youtu.be" -> parts.singleOrNull()
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> when {
                uri.path == "/watch" -> query["v"]?.singleOrNull()
                parts.size == 2 && parts[0] in listOf("shorts", "live", "embed") -> parts[1]
                else -> null
            }
            else -> null
        } ?: return null
        if (!validVideoId(videoId)) return null
        val times = listOfNotNull(query["t"], query["start"],
            parameters(uri.rawFragment.orEmpty())["t"]).flatten()
        if (times.size > 1) return null
        val seconds = times.singleOrNull()?.let { timestamp(it) ?: return null } ?: 0
        val lists = query["list"]
        if (lists != null && (lists.size != 1 || !validPlaylistId(lists.single()))) return null
        val indices = query["index"]
        val index = if (lists != null && indices != null) {
            if (indices.size != 1) return null
            indices.single().toIntOrNull()?.takeIf { it in 1..100000 } ?: return null
        } else null
        VideoLink(videoId, seconds * 1000, lists?.single(), index)
    }.getOrNull()

    private fun parameters(raw: String): Map<String, List<String>> = raw.split('&').filter { it.isNotEmpty() }
        .map { part -> part.split('=', limit = 2).let {
            URLDecoder.decode(it[0], "UTF-8") to URLDecoder.decode(it.getOrElse(1) { "" }, "UTF-8")
        } }.groupBy({ it.first }, { it.second })

    private fun timestamp(value: String): Long? {
        val seconds = value.toLongOrNull() ?: Regex("(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?")
            .matchEntire(value)?.takeIf { value.isNotBlank() }?.groupValues?.let { groups ->
                val units = groups.drop(1).map { if (it.isEmpty()) 0L else it.toLongOrNull() ?: return null }
                if (units[0] > 168 || units[1] > 10080 || units[2] > 604800) return null
                units[0] * 3600 + units[1] * 60 + units[2]
            }
        return seconds?.takeIf { it in 0..604800 }
    }
}
