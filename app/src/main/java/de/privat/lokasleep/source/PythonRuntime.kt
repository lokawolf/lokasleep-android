// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.source

import android.system.Os
import java.io.File
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream

/** Unpacks the pinned Python payload shipped with the APK into the app's private storage. */
internal class PythonRuntime(private val archive: File, private val directory: File) {
    val home = File(directory, "usr")
    val certificates = File(home, "lib/python3.14/site-packages/certifi/cacert.pem")

    fun prepare() {
        if (certificates.isFile) return
        val staging = File(directory.parentFile, "${directory.name}.new")
        try {
            check(staging.deleteRecursively() && staging.mkdirs())
            unpack(staging)
            check(File(staging, certificates.relativeTo(directory).path).isFile)
            check(directory.deleteRecursively() && staging.renameTo(directory))
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun unpack(staging: File) {
        val root = staging.canonicalFile
        fun entryPath(parent: File, name: String): File {
            check(!File(name).isAbsolute)
            val destination = File(parent, name)
            check(destination.canonicalPath.startsWith(root.path + File.separator))
            return destination
        }

        XZInputStream(archive.inputStream().buffered(), 65536).use { compressed ->
            TarArchiveInputStream(compressed).use { tar ->
                val hardLinks = mutableListOf<Pair<File, File>>()
                var total = 0L
                var entries = 0
                while (true) {
                    val entry = tar.nextEntry ?: break
                    total += entry.size
                    check(++entries <= 20_000 && total in 0..(200L * 1024 * 1024))
                    val destination = entryPath(root, entry.name)
                    destination.parentFile?.mkdirs()
                    when {
                        entry.isDirectory -> check(destination.isDirectory || destination.mkdirs())
                        entry.isSymbolicLink -> {
                            entryPath(checkNotNull(destination.parentFile), entry.linkName)
                            Os.symlink(entry.linkName, destination.path)
                        }
                        entry.isLink -> hardLinks.add(destination to entryPath(root, entry.linkName))
                        entry.isFile -> destination.outputStream().use { tar.copyTo(it) }
                        else -> error("Unsupported runtime archive entry")
                    }
                }
                hardLinks.forEach { (destination, source) ->
                    check(source.isFile && !java.nio.file.Files.isSymbolicLink(source.toPath()))
                    Os.link(source.path, destination.path)
                }
            }
        }
    }
}
