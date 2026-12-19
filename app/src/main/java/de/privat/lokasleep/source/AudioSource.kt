// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.source

import de.privat.lokasleep.links.VideoLink
import java.net.URI

data class AudioCandidate(val url: String, val protocol: String, val vcodec: String,
    val acodec: String, val extension: String, val hasFragments: Boolean, val drm: Boolean)

object AudioPolicy {
    fun accepts(value: AudioCandidate): Boolean = runCatching {
        val uri = URI(value.url)
        value.protocol == "https" && uri.scheme == "https" && uri.userInfo == null &&
            !uri.host.isNullOrBlank() && uri.port in listOf(-1, 443) && value.vcodec == "none" &&
            !value.hasFragments && !value.drm && when (value.extension) {
                "m4a" -> value.acodec.startsWith("mp4a") || value.acodec == "aac"
                "webm" -> value.acodec == "opus" || value.acodec == "vorbis"
                else -> false
            }
    }.getOrDefault(false)
}

data class AudioSource(val videoId: String, val title: String, val channel: String,
    val durationMs: Long, val url: String, val headers: Map<String, String>, val formatId: String,
    val mime: String, val codec: String, val language: String, val protocol: String)

interface AudioSourceResolver {
    fun resolve(link: VideoLink, canceled: () -> Boolean): AudioSource
}

enum class SourceProblem { TOOLS, TIMEOUT, UNAVAILABLE, LIVE, NO_AUDIO, NETWORK, PROVIDER }
class SourceFailure(val problem: SourceProblem, cause: Throwable? = null) : java.io.IOException(problem.name, cause)
