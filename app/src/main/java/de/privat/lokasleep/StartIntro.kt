// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Lokale Vektoren, keine Quelle, kein Ton. Uhr beginnt erst mit einem UI-Frame. */
@Composable
fun StartIntro(done: () -> Unit) {
    var motif by remember { mutableFloatStateOf(0f) }
    var overlay by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        val start = SystemClock.elapsedRealtime()
        Log.i("SleepProbe", "intro frame-start elapsedMs=$start")
        // Eigene Frame-Uhr: auch bei abgeschalteten Systemanimationen insgesamt 1,5 s.
        do {
            val elapsed = SystemClock.elapsedRealtime() - start
            motif = (elapsed / 260f).coerceIn(0f, 1f)
            overlay = (1f - (elapsed - 1200) / 300f).coerceIn(0f, 1f)
            withFrameNanos { }
        } while (SystemClock.elapsedRealtime() - start < 1500)
        Log.i("SleepProbe", "intro complete visibleMs=${SystemClock.elapsedRealtime() - start}")
        done()
    }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = overlay }.background(Color(0xFF10151F))
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
        contentAlignment = Alignment.Center) {
        Column(Modifier.graphicsLayer { alpha = motif }, horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.ic_intro_moon), null, Modifier.size(160.dp))
            Spacer(Modifier.height(16.dp))
            // Wortzug als lokale Vektorpfade: auf jedem Gerät die gleiche Schriftgestaltung.
            Image(painterResource(R.drawable.intro_wordmark), stringResource(R.string.app_name),
                Modifier.width(194.dp).height(58.dp))
        }
    }
}
