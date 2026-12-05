package com.scluzlep.fxplusmodule.xposed

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Reads an APK's real signing certificate directly from its APK Signing Block
 * (v3.1 / v3 / v2) or JAR v1 signature block (.RSA/.DSA/.EC under META-INF), bypassing
 * in-process `PackageManager` / `PackageInfo.CREATOR` spoofing hooks.
 */
object ApkSigningCertReader {

    private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    private const val ZIP_EOCD_SIG = 0x06054b50
    private const val ZIP_EOCD_MIN_SIZE = 22
    private const val ZIP_MAX_COMMENT_SIZE = 65535

    private const val ID_V31_BLOCK = 0x1b93ad61
    private const val ID_V3_BLOCK = 0xf05368c0.toInt()
    private const val ID_V2_BLOCK = 0x7109871a

    private const val MAX_SIGNING_BLOCK_BYTES = 16L * 1024L * 1024L

    private interface ByteSource : Closeable {
        val length: Long
        fun readAt(offset: Long, dst: ByteArray, dstOff: Int = 0, len: Int = dst.size)
    }

    private class RafByteSource(file: File) : ByteSource {
        private val raf = RandomAccessFile(file, "r")
        override val length: Long = raf.length()
        override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int) {
            raf.seek(offset)
            raf.readFully(dst, dstOff, len)
        }
        override fun close() = raf.close()
    }

    private class ArrayByteSource(private val data: ByteArray) : ByteSource {
        override val length: Long = data.size.toLong()
        override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int) {
            val start = offset.toInt()
            System.arraycopy(data, start, dst, dstOff, len)
        }
        override fun close() = Unit
    }

    fun readSigningSha1(apkFile: File): String? {
        val certDer = readSigningCertDer(apkFile) ?: return null
        return sha1ColonHex(certDer)
    }

    fun readSigningSha1(apkBytes: ByteArray): String? {
        val certDer = readSigningCertDer(apkBytes) ?: return null
        return sha1ColonHex(certDer)
    }

    fun sha1ColonHex(certDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(certDer)
        return digest.joinToString(":") { byte ->
            String.format(Locale.US, "%02X", byte.toInt() and 0xFF)
        }
    }

    fun readSigningCertDer(apkFile: File): ByteArray? {
        if (!apkFile.isFile) return null
        val v23 = runCatching {
            RafByteSource(apkFile).use { extractV2OrV3CertDer(it) }
        }.getOrNull()
        if (v23 != null) return v23

        return runCatching {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (isV1SignatureEntry(entry)) {
                        val cert = zip.getInputStream(entry).use { stream ->
                            extractLeafCertFromPkcs7Stream(stream)
                        }
                        if (cert != null) return@use cert
                    }
                }
                null
            }
        }.getOrNull()
    }

    fun readSigningCertDer(apkBytes: ByteArray): ByteArray? {
        val v23 = runCatching {
            ArrayByteSource(apkBytes).use { extractV2OrV3CertDer(it) }
        }.getOrNull()
        if (v23 != null) return v23

        return runCatching {
            ZipInputStream(ByteArrayInputStream(apkBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (isV1SignatureEntry(entry)) {
                        val cert = extractLeafCertFromPkcs7Stream(zis)
                        if (cert != null) return@use cert
                    }
                    entry = zis.nextEntry
                }
                null
            }
        }.getOrNull()
    }

    private fun isV1SignatureEntry(entry: ZipEntry): Boolean {
        if (entry.isDirectory) return false
        val name = entry.name.uppercase(Locale.US)
        if (!name.startsWith("META-INF/") || name.indexOf('/', 9) >= 0) return false
        return name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")
    }

    private fun extractLeafCertFromPkcs7Stream(stream: InputStream): ByteArray? {
        val cf = CertificateFactory.getInstance("X.509")
        val certs = cf.generateCertificates(stream).filterIsInstance<X509Certificate>()
        if (certs.isEmpty()) return null
        val leaf = certs.firstOrNull { it.basicConstraints == -1 } ?: certs.first()
        return leaf.encoded
    }

    private fun extractV2OrV3CertDer(src: ByteSource): ByteArray? {
        val fileLen = src.length
        if (fileLen < ZIP_EOCD_MIN_SIZE) return null

        val searchLen = minOf(fileLen, (ZIP_EOCD_MIN_SIZE + ZIP_MAX_COMMENT_SIZE).toLong()).toInt()
        val tailStart = fileLen - searchLen
        val tail = ByteArray(searchLen)
        src.readAt(tailStart, tail)

        var cdOffset = -1L
        for (pos in searchLen - ZIP_EOCD_MIN_SIZE downTo 0) {
            if (readInt32Le(tail, pos) == ZIP_EOCD_SIG) {
                val commentLen = readUInt16Le(tail, pos + 20)
                if (pos + ZIP_EOCD_MIN_SIZE + commentLen == searchLen) {
                    cdOffset = readUInt32Le(tail, pos + 16)
                    break
                }
            }
        }
        if (cdOffset < 32L || cdOffset > fileLen - ZIP_EOCD_MIN_SIZE) return null

        val footerBuf = ByteArray(24)
        src.readAt(cdOffset - 24L, footerBuf)
        for (i in 0 until 16) {
            if (footerBuf[8 + i] != APK_SIG_BLOCK_MAGIC[i]) return null
        }

        val blockSizeFooter = readInt64Le(footerBuf, 0)
        if (blockSizeFooter < 24L || blockSizeFooter > MAX_SIGNING_BLOCK_BYTES) return null

        val blockStart = cdOffset - 8L - blockSizeFooter
        if (blockStart < 0L) return null

        val headerBuf = ByteArray(8)
        src.readAt(blockStart, headerBuf)
        val blockSizeHeader = readInt64Le(headerBuf, 0)
        if (blockSizeHeader != blockSizeFooter) return null

        val pairsStart = blockStart + 8L
        val pairsEnd = cdOffset - 24L
        if (pairsStart >= pairsEnd) return null

        val blocksById = HashMap<Int, ByteArray>()
        var cursor = pairsStart
        val pairLenBuf = ByteArray(8)
        val idBuf = ByteArray(4)
        while (cursor + 12L <= pairsEnd) {
            src.readAt(cursor, pairLenBuf)
            cursor += 8L
            val pairLen = readInt64Le(pairLenBuf, 0)
            if (pairLen < 4L || cursor + pairLen > pairsEnd) break
            src.readAt(cursor, idBuf)
            val id = readInt32Le(idBuf, 0)
            val valueLen = (pairLen - 4L).toInt()
            if (id == ID_V31_BLOCK || id == ID_V3_BLOCK || id == ID_V2_BLOCK) {
                val value = ByteArray(valueLen)
                src.readAt(cursor + 4L, value)
                blocksById[id] = value
            }
            cursor += pairLen
        }

        val schemeBytes = blocksById[ID_V31_BLOCK]
            ?: blocksById[ID_V3_BLOCK]
            ?: blocksById[ID_V2_BLOCK]
            ?: return null

        return parseSignerCertificate(schemeBytes)
    }

    private fun parseSignerCertificate(schemeValue: ByteArray): ByteArray? {
        val buf = ByteBuffer.wrap(schemeValue).order(ByteOrder.LITTLE_ENDIAN)
        val signers = readLengthPrefixedSlice(buf) ?: return null
        while (signers.hasRemaining()) {
            val signer = readLengthPrefixedSlice(signers) ?: return null
            val signedData = readLengthPrefixedSlice(signer) ?: continue
            // digests sequence comes before certificates sequence
            if (readLengthPrefixedSlice(signedData) == null) continue
            val certificates = readLengthPrefixedSlice(signedData) ?: continue
            val certSlice = readLengthPrefixedSlice(certificates) ?: continue
            val out = ByteArray(certSlice.remaining())
            certSlice.get(out)
            if (out.isNotEmpty()) return out
        }
        return null
    }

    private fun readLengthPrefixedSlice(parent: ByteBuffer): ByteBuffer? {
        if (parent.remaining() < 4) return null
        val len = parent.int
        if (len < 0 || len > parent.remaining()) return null
        val oldLimit = parent.limit()
        val start = parent.position()
        parent.limit(start + len)
        val slice = parent.slice().order(ByteOrder.LITTLE_ENDIAN)
        parent.limit(oldLimit)
        parent.position(start + len)
        return slice
    }

    private fun readUInt16Le(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt32Le(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun readUInt32Le(buf: ByteArray, off: Int): Long {
        return readInt32Le(buf, off).toLong() and 0xFFFFFFFFL
    }

    private fun readInt64Le(buf: ByteArray, off: Int): Long {
        val lo = readUInt32Le(buf, off)
        val hi = readUInt32Le(buf, off + 4)
        return lo or (hi shl 32)
    }
}
