package com.hebron.preloadviewer

import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Copies every entry of an APK into a new one, replacing AndroidManifest.xml
 * and dropping any existing signature files under META-INF (the old
 * MANIFEST.MF, and any .SF, .RSA, .DSA or .EC file), since the manifest
 * changed and the old signature no longer matches it.
 *
 * The output is UNSIGNED and not necessarily byte-aligned the way `zipalign`
 * would leave it — on a modern device it must still be run through
 * `zipalign` and `apksigner` (see the bundled PC script) before it can be
 * installed.
 */
object ApkRepackager {

    private val SIGNATURE_FILE = Regex("^META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC))$", RegexOption.IGNORE_CASE)

    fun rewriteManifestAndStripSignature(input: InputStream, output: OutputStream, newManifest: ByteArray) {
        ZipInputStream(input).use { zin ->
            ZipOutputStream(output).use { zout ->
                var entry = zin.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (!SIGNATURE_FILE.matches(name)) {
                        if (name.equals("AndroidManifest.xml", ignoreCase = true)) {
                            writeEntry(zout, name, entry.method, newManifest)
                        } else {
                            val bytes = zin.readBytes()
                            writeEntry(zout, name, entry.method, bytes)
                        }
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }

    private fun writeEntry(zout: ZipOutputStream, name: String, method: Int, bytes: ByteArray) {
        val entry = ZipEntry(name)
        if (method == ZipEntry.STORED) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            val crc = CRC32()
            crc.update(bytes)
            entry.crc = crc.value
        } else {
            entry.method = ZipEntry.DEFLATED
        }
        zout.putNextEntry(entry)
        zout.write(bytes)
        zout.closeEntry()
    }
}
