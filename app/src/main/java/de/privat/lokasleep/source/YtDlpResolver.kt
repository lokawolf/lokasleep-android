// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.source

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import de.privat.lokasleep.links.VideoLink
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

class YtDlpResolver(private val context: Context) : AudioSourceResolver {
    private val tools = NativeTools(context)
    override fun resolve(link: VideoLink, canceled: () -> Boolean): AudioSource {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        // Nach kurzem WLAN-Verlust nicht schon vor der Netzwiederkehr eine neue Quelle verbrauchen.
        val network = context.getSystemService(ConnectivityManager::class.java)
        val networkDeadline = minOf(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(15))
        // Die Erreichbarkeit prüft der angeforderte HTTPS-Abruf selbst. Keine Abhängigkeit
        // von der gesonderten Android-Validierungsprobe bei wiederverbundenem WLAN.
        while (network.getNetworkCapabilities(network.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
            if (canceled() || Thread.currentThread().isInterrupted) throw CancellationException()
            if (System.nanoTime() >= networkDeadline) throw SourceFailure(SourceProblem.NETWORK)
            try { Thread.sleep(100) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw CancellationException() }
        }
        tools.initialize()
        if (canceled()) throw CancellationException()
        if (System.nanoTime() >= deadline) throw SourceFailure(SourceProblem.TIMEOUT)
        val json = JSONObject(tools.metadata(link.canonicalUrl, canceled, deadline))
        if (json.optString("id") != link.videoId || json.optString("_type", "video") != "video") throw SourceFailure(SourceProblem.PROVIDER)
        if (json.optBoolean("is_live") || json.optString("live_status") in listOf("is_live", "is_upcoming", "post_live")) throw SourceFailure(SourceProblem.LIVE)
        if (json.optInt("age_limit") >= 18 || json.optString("availability") in RESTRICTED_AVAILABILITY) throw SourceFailure(SourceProblem.UNAVAILABLE)
        val candidate = AudioCandidate(json.optString("url"), json.optString("protocol"),
            json.optString("vcodec"), json.optString("acodec"), json.optString("ext"),
            json.optJSONArray("fragments")?.length()?.let { it > 0 } ?: false, json.optBoolean("has_drm"))
        if (!AudioPolicy.accepts(candidate)) throw SourceFailure(SourceProblem.NO_AUDIO)
        val duration = json.optDouble("duration", 0.0)
        if (!duration.isFinite() || duration <= 0) throw SourceFailure(SourceProblem.LIVE)
        val headers = buildMap {
            val obj = json.optJSONObject("http_headers") ?: JSONObject()
            for (key in obj.keys()) {
                val value = obj.optString(key)
                if (key.lowercase() in setOf("user-agent", "referer", "origin", "accept", "accept-language") &&
                    '\r' !in value && '\n' !in value && value.length < 8192) put(key, value)
            }
        }
        return AudioSource(link.videoId, json.optString("title").take(512),
            json.optString("channel", json.optString("uploader")).take(256), (duration * 1000).toLong(),
            candidate.url, headers, json.optString("format_id"), if (candidate.extension == "m4a") "audio/mp4" else "audio/webm",
            candidate.acodec, json.optString("language"), candidate.protocol)
    }
}
