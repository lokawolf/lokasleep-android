// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.source

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import de.privat.lokasleep.R
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Gezielt aus der eigenen Download-App adaptiert; keine Shell, Updates oder Konvertierung. */
class NativeTools(private val context: Context) {
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    private val toolsDir = File(context.noBackupFilesDir, "sleep-tools")
    private val runtime = PythonRuntime(File(nativeDir, "libpython.tar.xz.so"),
        File(context.noBackupFilesDir, "python-runtime-v1.5.0"))
    private val python = File(nativeDir, "libpython.so")
    private val quickJs = File(nativeDir, "libqjs-cli.so")
    private val script = File(toolsDir, "yt-dlp")
    private val launcher = File(toolsDir, "native_runner.py")

    fun initialize() = synchronized(lock) {
        val started = System.nanoTime()
        try {
            runtime.prepare()
            check(python.canExecute() && quickJs.canExecute())
            check(toolsDir.isDirectory || toolsDir.mkdirs())
            if (!script.isFile || sha256(script) != ENGINE_SHA256) {
                val temp = File(toolsDir, "yt-dlp.new")
                context.resources.openRawResource(R.raw.ytdlp).use { input -> temp.outputStream().use(input::copyTo) }
                check(sha256(temp) == ENGINE_SHA256)
                check(temp.renameTo(script))
            }
            context.resources.openRawResource(R.raw.native_runner).use { input -> launcher.outputStream().use(input::copyTo) }
            Log.i("SleepProbe", "native_initialized elapsedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)}")
        } catch (e: Exception) { throw SourceFailure(SourceProblem.TOOLS, e) }
    }

    fun metadata(url: String, canceled: () -> Boolean, deadlineNanos: Long, legacyComparison: Boolean = false,
        comparisonClient: String? = null, playlist: Boolean = false): String {
        require(comparisonClient == null || comparisonClient in setOf("visionos", "web_safari"))
        if (canceled()) throw CancellationException()
        val work = File(context.cacheDir, "source-${UUID.randomUUID()}")
        check(work.mkdirs())
        val pidFile = File(work, "process.pid")
        val args = if (playlist) listOf("--ignore-config", "--no-cache-dir", "--no-colors", "--no-warnings",
            "--no-plugin-dirs", "--no-remote-components", "--socket-timeout", "5", "--retries", "0",
            "--extractor-retries", "0", "--flat-playlist", "--skip-download", "--dump-single-json",
            "--playlist-end", "10001", "--", url)
        else if (legacyComparison) listOf(
            // Vergleich mit dem bisherigen DownloadEngine-Metadatenschritt, keine Konvertierung.
            "--verbose", "--ignore-config", "--no-playlist", "--no-cache-dir", "--no-colors", "--no-warnings",
            "--no-plugin-dirs", "--no-remote-components", "--socket-timeout", "25", "--retries", "2",
            "--extractor-retries", "2", "--js-runtimes", "quickjs:${quickJs.path}",
            "-f", if (comparisonClient == null) "bestaudio/best" else "bestaudio[vcodec=none]",
            "--skip-download", "--dump-single-json", "--no-progress") +
            (comparisonClient?.let { listOf("--extractor-args", "youtube:player_client=$it;player_skip=js;skip=dash") } ?: emptyList()) +
            listOf("--", url)
        else listOf("--verbose", "--ignore-config", "--no-playlist", "--no-cache-dir", "--no-colors",
            "--no-plugin-dirs", "--no-remote-components", "--socket-timeout", "5", "--retries", "0",
            "--extractor-retries", "0", "--js-runtimes", "quickjs:${quickJs.path}",
            // Bewährter Unterbau; Client-Kontext beibehalten, langsame Web-JS-Quelle vermeiden.
            "--extractor-args", "youtube:player_client=visionos;player_skip=js;skip=hls,dash",
            "--skip-download", "--dump-single-json", "--no-check-formats", "--format",
            "bestaudio[protocol=https][vcodec=none][acodec=opus][ext=webm]/bestaudio[protocol=https][vcodec=none][acodec!=none][ext=m4a]",
            "--", url)
        val builder = ProcessBuilder(listOf(python.path, "-u", launcher.path, pidFile.path,
            if (legacyComparison) "script" else "resolver", script.path) + args).directory(work)
        builder.environment().apply {
            put("LD_LIBRARY_PATH", "${File(runtime.home, "lib")}:$nativeDir")
            put("SSL_CERT_FILE", runtime.certificates.path)
            put("PYTHONHOME", runtime.home.path)
            put("HOME", toolsDir.path); put("TMPDIR", work.path)
            put("PATH", nativeDir.path + ":" + System.getenv("PATH").orEmpty())
            put("PYTHONUNBUFFERED", "1")
        }
        val process = try { builder.start() } catch (e: Exception) {
            work.deleteRecursively(); throw SourceFailure(SourceProblem.TOOLS, e)
        }
        Log.i("SleepProbe", "native_process_started")
        val out = StringBuilder(); val err = StringBuilder()
        val readerError = AtomicReference<Exception?>(null)
        fun reader(stream: java.io.InputStream, buffer: StringBuilder, limit: Int) = Thread {
            try { stream.bufferedReader().useLines { lines -> lines.forEach { line ->
                if (buffer === err) {
                    val phase = when {
                        "Downloading webpage" in line -> "WEBPAGE"
                        "Downloading player" in line -> "PLAYER"
                        "Downloading" in line && "API JSON" in line -> "API_JSON"
                        "Solving" in line && "challenge" in line -> "JS_CHALLENGE"
                        "PO Token" in line -> "PO_TOKEN_NOTICE"
                        "HTTP Error 403" in line -> "HTTP_403"
                        "timed out" in line -> "NETWORK_TIMEOUT"
                        "Sign in" in line -> "LOGIN_REQUIRED"
                        "Requested format is not available" in line -> "NO_AUDIO_FORMAT"
                        "Python " in line && line.startsWith("[debug]") -> "PYTHON_READY"
                        else -> null
                    }
                    if (phase != null) Log.i("SleepProbe", "extractor_phase=$phase")
                }
                if (buffer.length + line.length > limit) throw java.io.IOException("Output limit")
                buffer.append(line).append('\n')
            } } } catch (e: Exception) { readerError.compareAndSet(null, e) }
        }.apply { isDaemon = true; start() }
        val stdout = reader(process.inputStream, out, 8 * 1024 * 1024)
        val stderr = reader(process.errorStream, err, 128 * 1024)
        var finished = false
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                if (canceled() || Thread.currentThread().isInterrupted) throw CancellationException()
                if (System.nanoTime() >= deadlineNanos) throw SourceFailure(SourceProblem.TIMEOUT)
                if (readerError.get() != null) throw SourceFailure(SourceProblem.PROVIDER)
            }
            stdout.join(2000); stderr.join(2000)
            if (canceled()) throw CancellationException()
            if (stdout.isAlive || stderr.isAlive || readerError.get() != null) throw SourceFailure(SourceProblem.PROVIDER)
            if (process.exitValue() != 0) {
                // Nur Kategorien weiterreichen. Keine signierten URLs oder Rohdiagnosen protokollieren.
                val problem = err.toString().lowercase().let { when {
                    "requested format" in it || "no video formats" in it -> SourceProblem.NO_AUDIO
                    "not a bot" in it -> SourceProblem.PROVIDER
                    "private" in it || "unavailable" in it || "sign in" in it || "not available" in it -> SourceProblem.UNAVAILABLE
                    "timed out" in it || "network is unreachable" in it || "unable to resolve" in it -> SourceProblem.NETWORK
                    else -> SourceProblem.PROVIDER
                } }
                throw SourceFailure(problem)
            }
            finished = true
            return out.toString()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); throw CancellationException()
        } finally {
            if (!finished || process.isAlive) {
                val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull()
                if (pid != null && pid > 1) runCatching { Os.kill(-pid, OsConstants.SIGTERM) }
                process.destroy(); runCatching { process.waitFor(300, TimeUnit.MILLISECONDS) }
                if (pid != null && pid > 1) runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
                if (process.isAlive) process.destroyForcibly()
            }
            runCatching { process.inputStream.close(); process.errorStream.close(); process.outputStream.close() }
            runCatching { stdout.join(1000); stderr.join(1000) }
            // Ausschließlich das eigene, hier erstellte inaktive Arbeitsverzeichnis.
            if (work.parentFile?.canonicalFile == context.cacheDir.canonicalFile && work.name.startsWith("source-")) work.deleteRecursively()
        }
    }

    companion object {
        const val ENGINE_VERSION = "2026.10.26"
        const val ENGINE_SHA256 = "e51e69e89489f199530f13d32a4342da3ddb2cf34842f364603a066db05afbf3"
        private val lock = Any()
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) {
                val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n)
            } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
