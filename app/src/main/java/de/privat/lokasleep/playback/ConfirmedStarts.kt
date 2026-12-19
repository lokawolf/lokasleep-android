// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.playback

import de.privat.lokasleep.links.YoutubeLinks

/** Nur bewusste Bestätigungen, auf dem UI-Hauptthread. Kein persistierter Autostart. */
class ConfirmedStarts {
    data class Request(val token: Long, val text: String?, val identity: String)
    private var sequence = 0L
    private var dispatched: Request? = null
    var pending: Request? = null
        private set

    fun confirm(text: String): Boolean {
        val link = YoutubeLinks.parseInput(text) ?: run { discardPending(); return false }
        queue(text, link.identity)
        return true
    }

    fun resume() = queue(null, "resume")

    private fun queue(text: String?, identity: String) {
        if (pending?.identity == identity || (pending == null && dispatched?.identity == identity)) return
        pending = Request(++sequence, text, identity)
    }

    /** Vor dem Senden verbrauchen: Recomposition oder neuer Controller dürfen nicht erneut senden. */
    fun takeWhenReady(ready: Boolean): Request? {
        if (!ready) return null
        return pending?.also { pending = null; dispatched = it }
    }

    fun finish(request: Request): Boolean {
        if (dispatched?.token != request.token) return false
        dispatched = null
        return true
    }

    fun discardPending() { pending = null }
    fun cancel() { pending = null; dispatched = null }
}
