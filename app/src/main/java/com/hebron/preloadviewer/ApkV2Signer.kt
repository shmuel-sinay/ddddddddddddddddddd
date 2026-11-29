package com.hebron.preloadviewer

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.util.ArrayList

/**
 * Signs an already-aligned APK with APK Signature Scheme v2, using only
 * standard JCA calls (so it works with an AndroidKeyStore-backed key, whose
 * private key material never leaves the key store).
 *
 * This is a from-scratch, minimal implementation of the public v2 format
 * (source.android.com/security/apksigning/v2) — there is no official runtime
 * API for this on Android. Before being ported here, the exact same byte
 * layout and content-digest algorithm were validated against Google's own
 * `apksigner verify` tool (several real APKs, including one with an edited
 * manifest), and against the `com.android.tools.build:apksig` library
 * source, on a desktop JVM — not on an Android device, since none was
 * available while writing this.
 *
 * One known thing NOT replicated here: the optional 4096-byte "page
 * alignment" padding real apksigner adds around the Signing Block for
 * fs-verity support. That padding is optional — a v2 signature is fully
 * valid, and installs normally, without it.
 */
object ApkV2Signer {

    private const val CHUNK_SIZE = 1024 * 1024
    private const val V2_BLOCK_ID = 0x7109871a
    private const val SIG_ALGORITHM_ID = 0x0103 // RSASSA-PKCS1-v1_5 with SHA2-256
    private const val MAGIC = "APK Sig Block 42"

    fun sign(alignedApk: File, output: File, key: PrivateKey, cert: X509Certificate) {
        val all = alignedApk.readBytes()
        val eocdOffset = findEocd(all)
        val cdOffset = u32(all, eocdOffset + 16)
        val cdSize = u32(all, eocdOffset + 12)
        val eocdSize = all.size - eocdOffset

        val certDer = cert.encoded
        val pubKeyDer = cert.publicKey.encoded
        val sigLen = ((key as? RSAPrivateKey)?.modulus?.bitLength()?.plus(7)?.div(8)) ?: 256

        // Pass 1: a placeholder signature of the right length, to learn the exact
        // final block size before we know the real (content-digest-dependent) signature.
        val signedDataPlaceholder = buildSignedData(ByteArray(32), certDer)
        val sigRecordPlaceholder = concat(le32(SIG_ALGORITHM_ID), lengthPrefixed(ByteArray(sigLen)))
        val signerPlaceholder = concat(
            lengthPrefixed(signedDataPlaceholder),
            sequenceField(sigRecordPlaceholder),
            lengthPrefixed(pubKeyDer)
        )
        val signersPlaceholder = sequenceField(signerPlaceholder)
        val pairLen = 4L + signersPlaceholder.size
        val signingBlockTotalSize = 8L + (8L + pairLen) + 8L + 16L

        val finalCdOffset = cdOffset + signingBlockTotalSize

        // The bytes written to disk need the shifted CD offset so zip tools can find
        // the Central Directory in the final file.
        val eocdForDisk = all.copyOfRange(eocdOffset, eocdOffset + eocdSize)
        putU32(eocdForDisk, 16, finalCdOffset)

        // The bytes DIGESTED must look like the EOCD before the signing block was
        // inserted — CD-offset field equal to cdOffset (where the block starts), not
        // the shifted value — because that is what a verifier reconstructs when it
        // recomputes the digest. (Validated against apksigner's own verifier.)
        val eocdForDigest = all.copyOfRange(eocdOffset, eocdOffset + eocdSize)
        putU32(eocdForDigest, 16, cdOffset)

        RandomAccessFile(alignedApk, "r").use { raf ->
            val ch = raf.channel
            val chunkDigests = ArrayList<ByteArray>()
            digestChannelSection(ch, 0, cdOffset, chunkDigests)
            digestChannelSection(ch, cdOffset, cdSize, chunkDigests)
            digestBytesSection(eocdForDigest, chunkDigests)

            val top = MessageDigest.getInstance("SHA-256")
            top.update(0x5a.toByte())
            top.update(le32(chunkDigests.size))
            for (d in chunkDigests) top.update(d)
            val contentDigest = top.digest()

            val signedData = buildSignedData(contentDigest, certDer)
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(key)
            sig.update(signedData)
            val signature = sig.sign()

            val sigRecord = concat(le32(SIG_ALGORITHM_ID), lengthPrefixed(signature))
            val signer = concat(
                lengthPrefixed(signedData),
                sequenceField(sigRecord),
                lengthPrefixed(pubKeyDer)
            )
            val signers = sequenceField(signer)

            val idValuePair = concat(le32(V2_BLOCK_ID), signers)
            val pairsBytes = concat(le64(idValuePair.size.toLong()), idValuePair)
            val sizeFieldValue = (8 + pairsBytes.size + 8 + 16 - 8).toLong()

            val signingBlock = concat(
                le64(sizeFieldValue),
                pairsBytes,
                le64(sizeFieldValue),
                MAGIC.toByteArray(Charsets.US_ASCII)
            )

            FileOutputStream(output).use { fos ->
                raf.seek(0)
                val part1 = ByteArray(cdOffset.toInt())
                raf.readFully(part1)
                fos.write(part1)
                fos.write(signingBlock)
                val cdBytes = ByteArray(cdSize.toInt())
                raf.seek(cdOffset)
                raf.readFully(cdBytes)
                fos.write(cdBytes)
                fos.write(eocdForDisk)
            }
        }
    }

    private fun digestChannelSection(ch: FileChannel, offset: Long, length: Long, out: MutableList<ByteArray>) {
        val sha256 = MessageDigest.getInstance("SHA-256")
        var pos = offset
        var remaining = length
        while (remaining > 0) {
            val chunkLen = minOf(CHUNK_SIZE.toLong(), remaining).toInt()
            val buf = ByteBuffer.allocate(chunkLen)
            while (buf.hasRemaining()) {
                val n = ch.read(buf, pos + (chunkLen - buf.remaining()))
                if (n < 0) throw EOFException()
            }
            sha256.reset()
            sha256.update(0xa5.toByte())
            sha256.update(le32(chunkLen))
            sha256.update(buf.array())
            out.add(sha256.digest())
            pos += chunkLen
            remaining -= chunkLen
        }
    }

    private fun digestBytesSection(data: ByteArray, out: MutableList<ByteArray>) {
        val sha256 = MessageDigest.getInstance("SHA-256")
        var pos = 0
        while (pos < data.size) {
            val chunkLen = minOf(CHUNK_SIZE, data.size - pos)
            sha256.reset()
            sha256.update(0xa5.toByte())
            sha256.update(le32(chunkLen))
            sha256.update(data, pos, chunkLen)
            out.add(sha256.digest())
            pos += chunkLen
        }
    }

    /** "length-prefixed sequence of length-prefixed values" field, for items.size()==1. */
    private fun sequenceField(vararg items: ByteArray): ByteArray {
        val inner = ByteArrayOutputStream()
        for (item in items) inner.write(lengthPrefixed(item))
        return lengthPrefixed(inner.toByteArray())
    }

    private fun buildSignedData(digest: ByteArray, certDer: ByteArray): ByteArray {
        val digestRecord = concat(le32(SIG_ALGORITHM_ID), lengthPrefixed(digest))
        val digestsSeq = sequenceField(digestRecord)
        val certsSeq = sequenceField(certDer)
        val attrsSeq = sequenceField() // empty: no items
        return concat(digestsSeq, certsSeq, attrsSeq)
    }

    private fun lengthPrefixed(content: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(4 + content.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(content.size)
        bb.put(content)
        return bb.array()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        for (p in parts) bos.write(p)
        return bos.toByteArray()
    }

    private fun le32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun le64(v: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
        b[off + 2] = ((v shr 16) and 0xFF).toByte()
        b[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun u32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun findEocd(data: ByteArray): Int {
        for (i in data.size - 22 downTo 0) {
            if (data[i] == 0x50.toByte() && data[i + 1] == 0x4b.toByte() &&
                data[i + 2] == 0x05.toByte() && data[i + 3] == 0x06.toByte()
            ) {
                val commentLen = (data[i + 20].toInt() and 0xFF) or ((data[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen == data.size) return i
            }
        }
        throw IllegalStateException("EOCD not found — not a valid zip")
    }
}
