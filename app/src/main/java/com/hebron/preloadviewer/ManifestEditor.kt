package com.hebron.preloadviewer

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal binary AXML (compiled AndroidManifest.xml) editor.
 *
 * It does exactly one thing: find every <category android:name=
 * "android.intent.category.LAUNCHER"/> element and cut it out of the byte
 * stream, so the activity it belonged to is no longer shown in the
 * launcher. The MAIN action, if present, is left alone, so the activity
 * can still be started explicitly (e.g. by this app's own activity list).
 *
 * AXML layout (see the AOSP ResourceTypes.h ResXMLTree_* structures): after
 * the top XML chunk header comes a string pool chunk, then a flat sequence
 * of node chunks (start/end namespace, start/end element, text). There is
 * no parent chunk that stores a running total of its children's size, so
 * removing a pair of (start element, end element) bytes only requires
 * patching the single 4-byte size field of the top-level XML chunk.
 */
object ManifestEditor {

    class NoLauncherIconFoundException : Exception("No launcher icon (category LAUNCHER) was found in this manifest")

    private const val CHUNK_STRING_POOL = 0x0001
    private const val CHUNK_XML_START_ELEMENT = 0x0102
    private const val CHUNK_XML_END_ELEMENT = 0x0103

    private const val TARGET_STRING = "android.intent.category.LAUNCHER"

    /** Returns a new manifest with every launcher category element removed. Throws if none was found. */
    fun removeLauncherIcon(manifest: ByteArray): ByteArray {
        var bytes = manifest
        var removedAny = false

        while (true) {
            val launcherStringIndex = findStringIndex(bytes, TARGET_STRING) ?: break
            val range = findElementUsingString(bytes, "category", launcherStringIndex) ?: break
            bytes = cutRange(bytes, range.first, range.second)
            removedAny = true
        }

        if (!removedAny) throw NoLauncherIconFoundException()
        return bytes
    }

    /** True if this manifest currently declares a launcher icon. */
    fun hasLauncherIcon(manifest: ByteArray): Boolean =
        findStringIndex(manifest, TARGET_STRING) != null &&
            findElementUsingString(manifest, "category", findStringIndex(manifest, TARGET_STRING)!!) != null

    // ---- string pool ----

    private fun bb(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    private data class StringPool(val strings: List<String>, val chunkStart: Int, val chunkSize: Int)

    private fun readStringPool(b: ByteArray, chunkStart: Int): StringPool {
        val buf = bb(b)
        val size = buf.getInt(chunkStart + 4)
        val stringCount = buf.getInt(chunkStart + 8)
        val flags = buf.getInt(chunkStart + 16)
        val stringsStart = buf.getInt(chunkStart + 20)
        val isUtf8 = (flags and 0x100) != 0
        val strings = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val entryOffset = buf.getInt(chunkStart + 28 + 4 * i)
            var p = chunkStart + stringsStart + entryOffset
            if (isUtf8) {
                // char length (1 or 2 bytes), then byte length (1 or 2 bytes)
                fun readLen(): Int {
                    val v = b[p].toInt() and 0xFF
                    return if (v and 0x80 != 0) {
                        val v2 = ((v and 0x7F) shl 8) or (b[p + 1].toInt() and 0xFF)
                        p += 2; v2
                    } else {
                        p += 1; v
                    }
                }
                readLen() // char length, unused
                val byteLen = readLen()
                strings.add(String(b, p, byteLen, Charsets.UTF_8))
            } else {
                val charLen = buf.getShort(p).toInt() and 0xFFFF
                p += 2
                strings.add(String(b, p, charLen * 2, Charsets.UTF_16LE))
            }
        }
        return StringPool(strings, chunkStart, size)
    }

    private fun findStringIndex(b: ByteArray, target: String): Int? {
        // The top chunk header is 8 bytes (type, headerSize=8, size); the string
        // pool chunk starts right after it.
        val pool = readStringPool(b, 8)
        val idx = pool.strings.indexOf(target)
        return if (idx >= 0) idx else null
    }

    // ---- node stream ----

    /**
     * Walks the node stream looking for a START_ELEMENT named [elementName]
     * that has an attribute whose raw string value is [stringIndex], then
     * finds its matching END_ELEMENT (the very next END_ELEMENT chunk, since
     * these are leaf elements with no children in a manifest).
     * Returns the (start, endExclusive) byte range to delete, or null.
     */
    private fun findElementUsingString(b: ByteArray, elementName: String, stringIndex: Int): Pair<Int, Int>? {
        val buf = bb(b)
        val pool = readStringPool(b, 8)
        val elementNameIndex = pool.strings.indexOf(elementName)
        if (elementNameIndex < 0) return null

        var off = pool.chunkStart + pool.chunkSize
        while (off + 8 <= b.size) {
            val type = buf.getShort(off).toInt() and 0xFFFF
            val size = buf.getInt(off + 4)
            if (size <= 0 || off + size > b.size) break

            if (type == CHUNK_STRING_POOL) {
                off += size
                continue
            }

            if (type == CHUNK_XML_START_ELEMENT) {
                val nameIdx = buf.getInt(off + 20)
                if (nameIdx == elementNameIndex) {
                    // Node chunk layout: header(8) + lineNumber(4) + comment(4) + ns(4) + name(4)
                    // + attributeStart(2) + attributeSize(2) + attributeCount(2) + idIndex(2)
                    // + classIndex(2) + styleIndex(2)  => attributes begin at off+36.
                    val attrSize = buf.getShort(off + 26).toInt() and 0xFFFF
                    val attrCount = buf.getShort(off + 28).toInt() and 0xFFFF
                    var attrOff = off + 36
                    var matched = false
                    for (i in 0 until attrCount) {
                        val rawValue = buf.getInt(attrOff + 8)
                        if (rawValue == stringIndex) matched = true
                        attrOff += attrSize
                    }
                    if (matched) {
                        // find the matching END_ELEMENT: the next node chunk after this one's attributes
                        var endOff = off + size
                        while (endOff + 8 <= b.size) {
                            val t2 = buf.getShort(endOff).toInt() and 0xFFFF
                            val s2 = buf.getInt(endOff + 4)
                            if (s2 <= 0 || endOff + s2 > b.size) return null
                            if (t2 == CHUNK_XML_END_ELEMENT) {
                                return Pair(off, endOff + s2)
                            }
                            // Unexpected: a leaf <category/> should be followed immediately by its
                            // end element (possibly after whitespace text nodes) — skip those.
                            if (t2 != CHUNK_XML_START_ELEMENT) {
                                endOff += s2
                                continue
                            }
                            return null
                        }
                        return null
                    }
                }
            }
            off += size
        }
        return null
    }

    private fun cutRange(b: ByteArray, start: Int, endExclusive: Int): ByteArray {
        val removed = endExclusive - start
        val out = ByteArray(b.size - removed)
        System.arraycopy(b, 0, out, 0, start)
        System.arraycopy(b, endExclusive, out, start, b.size - endExclusive)
        // Patch the top-level XML chunk's total size (offset 4, 4 bytes, little-endian).
        val newSize = out.size
        out[4] = (newSize and 0xFF).toByte()
        out[5] = ((newSize shr 8) and 0xFF).toByte()
        out[6] = ((newSize shr 16) and 0xFF).toByte()
        out[7] = ((newSize shr 24) and 0xFF).toByte()
        return out
    }
}
