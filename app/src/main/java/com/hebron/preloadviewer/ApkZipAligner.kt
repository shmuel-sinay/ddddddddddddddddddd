package com.hebron.preloadviewer

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Re-implements the part of Google's `zipalign` tool that installation
 * actually depends on: every STORED (uncompressed) entry's data must start
 * on a 4-byte boundary within the file, via the same "alignment" extra-field
 * trick zipalign itself uses. This matters most for `resources.arsc`: Android
 * refuses to install an app (targeting API 30+) whose resources.arsc isn't
 * both uncompressed and 4-byte aligned.
 *
 * Validated against the real `zipalign -c` tool before being ported here.
 */
object ApkZipAligner {

    fun align(input: InputStream, output: OutputStream) {
        ZipInputStream(input).use { zin ->
            CountingOutputStream(output).use { cout ->
                ZipOutputStream(cout).use { zout ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        val data = zin.readBytes()
                        val out = ZipEntry(entry.name)
                        if (entry.method == ZipEntry.STORED) {
                            out.method = ZipEntry.STORED
                            out.size = data.size.toLong()
                            val crc = CRC32()
                            crc.update(data)
                            out.crc = crc.value
                            out.extra = alignmentExtra(cout.count, out.name)
                        } else {
                            out.method = ZipEntry.DEFLATED
                        }
                        zout.putNextEntry(out)
                        zout.write(data)
                        zout.closeEntry()
                        zin.closeEntry()
                        entry = zin.nextEntry
                    }
                }
            }
        }
    }

    /** Extra-field bytes that pad the local header so the entry's data starts 4-byte aligned. */
    private fun alignmentExtra(streamPositionBeforeHeader: Long, name: String): ByteArray? {
        val fixedHeaderSize = 30 + name.toByteArray(Charsets.UTF_8).size
        val positionIfNoExtra = streamPositionBeforeHeader + fixedHeaderSize
        val pad = ((4 - (positionIfNoExtra % 4)) % 4).toInt()
        if (pad == 0) return null
        // An extra-field TLV header is itself 4 bytes (id + length), so when we need
        // only 1–3 padding bytes we still need a 4-byte TLV, pushing data 4 bytes later.
        val extraLen = if (pad < 4) pad + 4 else pad
        val bb = ByteBuffer.allocate(extraLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(0x0000) // zipalign's own "alignment" extra-field id
        bb.putShort((extraLen - 4).toShort())
        return bb.array()
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0
            private set
        override fun write(b: Int) {
            out.write(b)
            count++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }
}
