package com.scluzlep.fxplusmodule.xposed

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.security.auth.x500.X500Principal
import javax.security.cert.X509Certificate as LegacyX509Certificate
import kotlin.random.Random

class GoogleDriveDirectTest {

    @Test
    fun numericIpParsingHandlesIpv4Ipv6AndRejectsHostnames() {
        assertArrayEquals(
            byteArrayOf(142.toByte(), 250.toByte(), 199.toByte(), 113.toByte()),
            GoogleDriveDirectProber.parseNumericIpBytes("142.250.199.113")
        )
        assertNull(GoogleDriveDirectProber.parseNumericIpBytes("www.googleapis.com"))
        assertNull(GoogleDriveDirectProber.parseNumericIpBytes("142.250.999.1"))
        assertNull(GoogleDriveDirectProber.parseNumericIpBytes("142.250.01.1"))

        val v6A = GoogleDriveDirectProber.parseNumericIpBytes("2404:6800:4004:c00::64")
        val v6B = GoogleDriveDirectProber.parseNumericIpBytes("[2404:6800:4004:0c00:0000:0000:0000:0064]")
        assertNotNull(v6A)
        assertEquals(16, v6A!!.size)
        assertArrayEquals(v6A, v6B)
        assertEquals(
            GoogleDriveDirectProber.canonicalIpKey("2404:6800:4004:c00::64"),
            GoogleDriveDirectProber.canonicalIpKey("2404:6800:4004:0c00:0:0:0:64")
        )
    }

    @Test
    fun candidateGenerationProducesDiverseValidIps() {
        val v4Only = GoogleDriveDirectProber.generateCandidateIps(includeIpv6 = false, maxCount = 80, random = Random(7))
        assertEquals(80, v4Only.size)
        assertTrue(v4Only.all { '.' in it && GoogleDriveDirectProber.parseNumericIpBytes(it)?.size == 4 })

        val mixed = GoogleDriveDirectProber.generateCandidateIps(includeIpv6 = true, maxCount = 80, random = Random(7))
        assertEquals(80, mixed.size)
        assertTrue(mixed.any { ':' in it && GoogleDriveDirectProber.parseNumericIpBytes(it)?.size == 16 })
        assertTrue(mixed.all { GoogleDriveDirectProber.parseNumericIpBytes(it) != null })
    }

    @Test
    fun driveProbeRequires401WithBearerOrJsonAndTrustsGoogleRootsOnly() {
        val valid401 = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Bearer realm=\"https://accounts.google.com/\"\r\nContent-Type: application/json\r\n\r\n{}"
        val invalid400 = "HTTP/1.1 400 Bad Request\r\nContent-Type: text/html\r\n\r\nBad"
        val invalid200 = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\nCaptive Portal"

        assertTrue(GoogleDriveDirectProber.isValidDriveProbeResponse(valid401))
        assertFalse(GoogleDriveDirectProber.isValidDriveProbeResponse(invalid400))
        assertFalse(GoogleDriveDirectProber.isValidDriveProbeResponse(invalid200))

        val gtsLeaf = FakeX509Cert("CN=g.cn", "CN=WE2,O=Google Trust Services,C=US", listOf(listOf(2, "g.cn")))
        val mitmLeaf = FakeX509Cert("CN=*.googleapis.com", "CN=Reqable Proxy CA", listOf(listOf(2, "www.googleapis.com")))
        assertTrue(GoogleDriveDirectProber.isGoogleTrustChain(arrayOf(gtsLeaf)))
        assertFalse(GoogleDriveDirectProber.isGoogleTrustChain(arrayOf(mitmLeaf)))
    }

    @Test
    fun forgedSessionAugmentsLeafSanWhilePreservingCertMetadata() {
        val realLeaf = FakeX509Cert(
            subject = "CN=g.cn",
            issuer = "CN=WE2,O=Google Trust Services,C=US",
            sans = listOf(listOf(2, "g.cn"), listOf(2, "*.g.cn"))
        )
        val wrappedSession = GoogleDriveDirectHook.ForgedHostSslSession(
            delegate = FakeSslSession(arrayOf(realLeaf)),
            originalHost = "www.googleapis.com"
        )
        assertEquals("www.googleapis.com", wrappedSession.peerHost)
        val leafOut = wrappedSession.peerCertificates[0] as X509Certificate
        assertEquals(realLeaf.issuerX500Principal, leafOut.issuerX500Principal)
        val dnsNames = leafOut.subjectAlternativeNames.mapNotNull { it.getOrNull(1)?.toString() }
        assertTrue(dnsNames.contains("g.cn"))
        assertTrue(dnsNames.contains("www.googleapis.com"))
    }

    @Test
    fun cacheJsonRoundTripsEndpoints() {
        val sample = listOf(
            GoogleDriveDirectProber.VerifiedEndpoint("142.250.199.113", GoogleDriveDirectProber.SniMode.FORGED_GCN, 88, 123456L),
            GoogleDriveDirectProber.VerifiedEndpoint("2404:6800:4004:c00::64", GoogleDriveDirectProber.SniMode.REAL, 65, 123456L)
        )
        val encoded = GoogleDriveDirectProber.encodeCacheJson(sample, 123456L, null)
        val (decoded, probedAt, err) = GoogleDriveDirectProber.decodeCacheJson(encoded)
        assertEquals(sample, decoded)
        assertEquals(123456L, probedAt)
        assertNull(err)
    }

    private class FakeX509Cert(
        subject: String,
        issuer: String,
        private val sans: Collection<List<*>>
    ) : X509Certificate() {
        private val subjectPrincipal = X500Principal(subject)
        private val issuerPrincipal = X500Principal(issuer)
        override fun getSubjectAlternativeNames(): MutableCollection<MutableList<*>> =
            sans.map { it.toMutableList() }.toMutableList()
        override fun getIssuerAlternativeNames(): MutableCollection<MutableList<*>>? = null
        override fun getEncoded(): ByteArray = byteArrayOf(1, 2, 3)
        override fun verify(key: PublicKey?) = Unit
        override fun verify(key: PublicKey?, sigProvider: String?) = Unit
        override fun toString(): String = "FakeX509Cert"
        override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()
        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getExtensionValue(oid: String?): ByteArray? = null
        override fun checkValidity() = Unit
        override fun checkValidity(date: Date?) = Unit
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): BigInteger = BigInteger.ONE
        @Suppress("DEPRECATION")
        override fun getIssuerDN(): Principal = issuerPrincipal
        @Suppress("DEPRECATION")
        override fun getSubjectDN(): Principal = subjectPrincipal
        override fun getIssuerX500Principal(): X500Principal = issuerPrincipal
        override fun getSubjectX500Principal(): X500Principal = subjectPrincipal
        override fun getNotBefore(): Date = Date(0L)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = byteArrayOf()
        override fun getSignature(): ByteArray = byteArrayOf()
        override fun getSigAlgName(): String = "SHA256withRSA"
        override fun getSigAlgOID(): String = "1.2.840.113549.1.1.11"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getExtendedKeyUsage(): MutableList<String>? = null
        override fun getBasicConstraints(): Int = -1
    }

    private class FakeSslSession(private val certs: Array<Certificate>) : SSLSession {
        override fun getId(): ByteArray = byteArrayOf(1)
        override fun getSessionContext(): SSLSessionContext? = null
        override fun getCreationTime(): Long = 0L
        override fun getLastAccessedTime(): Long = 0L
        override fun invalidate() = Unit
        override fun isValid(): Boolean = true
        override fun putValue(name: String?, value: Any?) = Unit
        override fun getValue(name: String?): Any? = null
        override fun removeValue(name: String?) = Unit
        override fun getValueNames(): Array<String> = emptyArray()
        override fun getPeerCertificates(): Array<Certificate> = certs
        override fun getLocalCertificates(): Array<Certificate>? = null
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getPeerCertificateChain(): Array<LegacyX509Certificate> = emptyArray()
        override fun getPeerPrincipal(): Principal = (certs[0] as X509Certificate).subjectX500Principal
        override fun getLocalPrincipal(): Principal? = null
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getProtocol(): String = "TLSv1.3"
        override fun getPeerHost(): String = "g.cn"
        override fun getPeerPort(): Int = 443
        override fun getPacketBufferSize(): Int = 16384
        override fun getApplicationBufferSize(): Int = 16384
    }
}
