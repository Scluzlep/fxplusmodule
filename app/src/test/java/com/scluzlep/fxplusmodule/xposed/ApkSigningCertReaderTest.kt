package com.scluzlep.fxplusmodule.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ApkSigningCertReaderTest {

    @Test
    fun parsesSyntheticV2AndPrioritizesV3OverV2() {
        val v2Cert = "FAKE_V2_X509_CERT_BYTES".toByteArray()
        val v3Cert = "FAKE_V3_X509_CERT_BYTES".toByteArray()

        val v2OnlyApk = buildSyntheticApkWithSigningBlock(
            pairs = listOf(0x7109871a to buildSchemePayload(v2Cert))
        )
        assertEquals(ApkSigningCertReader.sha1ColonHex(v2Cert), ApkSigningCertReader.readSigningSha1(v2OnlyApk))

        val v2AndV3Apk = buildSyntheticApkWithSigningBlock(
            pairs = listOf(
                0x7109871a to buildSchemePayload(v2Cert),
                0xf05368c0.toInt() to buildSchemePayload(v3Cert)
            )
        )
        assertEquals(ApkSigningCertReader.sha1ColonHex(v3Cert), ApkSigningCertReader.readSigningSha1(v2AndV3Apk))
        assertNull(ApkSigningCertReader.readSigningSha1(ByteArray(32)))
    }

    @Test
    fun readsExactSha1FromRealFx9012And9108Apks() {
        val apk9012 = resolveRepoRelativeFile("../apk/base.apk")
        assumeTrue("FX 9012 APK missing", apk9012.isFile)
        assertEquals(
            "61:ED:37:7E:85:D3:86:A8:DF:EE:6B:86:4B:D8:5B:0B:FA:A5:AF:81",
            ApkSigningCertReader.readSigningSha1(apk9012)
        )

        val apk9108 = resolveRepoRelativeFile("../FX Explorer_v9.1.0.8_9108.apk")
        assumeTrue("FX 9108 APK missing", apk9108.isFile)
        assertEquals(
            "61:ED:37:7E:85:D3:86:A8:DF:EE:6B:86:4B:D8:5B:0B:FA:A5:AF:81",
            ApkSigningCertReader.readSigningSha1(apk9108)
        )
    }

    private fun buildSchemePayload(certBytes: ByteArray): ByteArray {
        val certs = lengthPrefixed(lengthPrefixed(certBytes))
        val digests = lengthPrefixed(byteArrayOf(1, 2, 3, 4))
        val signedData = lengthPrefixed(concat(digests, certs))
        val signer = lengthPrefixed(signedData)
        return lengthPrefixed(signer)
    }

    private fun buildSyntheticApkWithSigningBlock(pairs: List<Pair<Int, ByteArray>>): ByteArray {
        val prefixPadding = ByteArray(64)
        val pairsOut = ByteArrayOutputStream()
        for ((id, value) in pairs) {
            val pairLen = 4L + value.size.toLong()
            pairsOut.write(u64Le(pairLen))
            pairsOut.write(u32Le(id))
            pairsOut.write(value)
        }
        val pairsBytes = pairsOut.toByteArray()
        // blockSize = pairsBytes.size + 8 (footer size field) + 16 (magic)
        val blockSize = pairsBytes.size.toLong() + 24L
        val cdOffset = prefixPadding.size + 8 + blockSize.toInt()
        val cdBytes = ByteArray(16)
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054b50)
            putShort(0)
            putShort(0)
            putShort(0)
            putShort(0)
            putInt(cdBytes.size)
            putInt(cdOffset)
            putShort(0)
        }.array()

        return concat(
            prefixPadding,
            u64Le(blockSize),
            pairsBytes,
            u64Le(blockSize),
            "APK Sig Block 42".toByteArray(Charsets.US_ASCII),
            cdBytes,
            eocd
        )
    }

    private fun lengthPrefixed(data: ByteArray): ByteArray = concat(u32Le(data.size), data)
    private fun u32Le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun u64Le(v: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun resolveRepoRelativeFile(relativePath: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, relativePath),
            File(cwd, "../$relativePath"),
            File(cwd.parentFile ?: cwd, relativePath)
        )
        return candidates.firstOrNull { it.isFile } ?: File(cwd, relativePath)
    }
}
