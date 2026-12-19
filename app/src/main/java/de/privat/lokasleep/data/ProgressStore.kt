// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Ein Datensatz, eine serielle Schreibspur, atomarer Austausch; niemals Stream-URLs. */
class ProgressStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "last-listen.json"))
    @Volatile var current: Progress? = null
        private set
    @Volatile var readFailed = false
        private set
    @Volatile var writeFailed = false
        private set

    fun load(done: () -> Unit) { io.execute {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) try {
            current = file.openRead().bufferedReader().use { ProgressJson.read(JSONObject(it.readText())) }
        } catch (_: Exception) { readFailed = true }
        done()
    } }

    fun save(progress: Progress) {
        if (readFailed) return // Fehlerhafte Bestandsdatei für Diagnose erhalten.
        current = progress
        io.execute {
            val stream = runCatching { file.startWrite() }.getOrNull()
            if (stream == null) { writeFailed = true; return@execute }
            try {
                val json = ProgressJson.write(progress, System.currentTimeMillis())
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(stream); writeFailed = false
            } catch (_: Exception) { file.failWrite(stream); writeFailed = true }
        }
    }

    private companion object {
        // Ein neu gebundener Dienst lädt erst nach den Schreibaufträgen des vorherigen Dienstes.
        val io = Executors.newSingleThreadExecutor()
    }
}
