// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.playback

/** Ausschließlich monotone, schlafübergreifende Millisekunden; keine Wandzeit. */
class SleepTimer(private val now: () -> Long) {
    var deadline: Long? = null
        private set
    var stopped = false
        private set
    val remaining: Long get() = deadline?.let { (it - now()).coerceAtLeast(0) } ?: 0
    val expired: Boolean get() = stopped || deadline?.let { now() >= it } == true
    val gain: Float get() = if (deadline == null) 1f else (remaining / 30000f).coerceIn(0f, 1f)
    fun set(minutes: Int) { require(minutes in 1..150); deadline = now() + minutes * 60000L; stopped = false }
    fun off() { deadline = null; stopped = false }
    fun finish() { deadline = null; stopped = true }
}

/** Ein Quellenabruf darf eine inzwischen geänderte Absicht niemals wieder aktivieren. */
class PlaybackIntent(val timer: SleepTimer) {
    var wanted = false
        private set
    private var generation = 0L
    fun start(explicit: Boolean): Long {
        if (explicit && timer.expired) timer.off()
        generation++; wanted = true
        return generation
    }
    fun pause() { generation++; wanted = false }
    fun permits(token: Long = generation): Boolean = wanted && token == generation && !timer.expired
}

/** Null-Einträge behalten ihren Platz: keine stillschweigende Überspringung. */
class PlaylistOrder(val ids: List<String?>, videoId: String?, indexHint: Int?) {
    var position: Int? = videoId?.let { id ->
        indexHint?.minus(1)?.takeIf { ids.getOrNull(it) == id }
            ?: ids.indices.asSequence().filter { ids[it] == id }.singleOrNull()
    }
        private set
    val next: String? get() = position?.let { ids.getOrNull(it + 1) }
    val atEnd: Boolean get() = position == ids.lastIndex
    fun advance(expectedPosition: Int? = position): String? {
        if (expectedPosition == null || expectedPosition != position) return null
        return select(expectedPosition + 1)
    }
    fun select(index: Int): String? = ids.getOrNull(index)?.also { position = index }
    companion object {
        fun fromStart(ids: List<String?>): PlaylistOrder? = ids.firstOrNull()?.let { PlaylistOrder(ids, it, 1) }
    }
}
