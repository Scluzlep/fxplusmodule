package com.scluzlep.fxplusmodule.xposed

import android.content.Context
import android.os.Build
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.security.cert.X509Certificate as LegacyX509Certificate

/**
 * Redirects FX's Google Drive / OAuth backend traffic (`*.googleapis.com`) to probed
 * Google frontend IPs when enabled in settings, supporting automatic `g.cn` SNI fallback
 * over HTTP/1.1 while preserving real Google Trust Services certificate verification and
 * falling back to normal DNS/proxy routing when no direct node is reachable.
 */
object GoogleDriveDirectHook {

    internal val DIRECT_HOSTS = setOf(
        "www.googleapis.com",
        "oauth2.googleapis.com",
        "drive.googleapis.com",
        "content.googleapis.com"
    )

    internal val isInternalProbeThread: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private val bypassSessionWrap: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    private data class ForgedSocketState(
        val originalHost: String,
        val peerIp: String,
        @Volatile var verified: Boolean = false
    )

    private val forgedSockets = Collections.synchronizedMap(WeakHashMap<SSLSocket, ForgedSocketState>())
    private val hookedFactoryMethods = ConcurrentHashMap.newKeySet<String>()
    private val hookedSocketMethods = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var savedInstaller: FxHookInstaller? = null

    fun attachContext(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        GoogleDriveDirectProber.attachContext(ctx)
    }

    internal fun isDirectHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return DIRECT_HOSTS.contains(host.trim().lowercase(Locale.US))
    }

    fun install(installer: FxHookInstaller) {
        savedInstaller = installer
        GoogleDriveDirectProber.logInfo = { msg -> installer.logInfo(msg) }
        GoogleDriveDirectProber.logWarn = { msg, err -> installer.logWarn(msg, err) }

        val getAllByNameMethod = runCatching {
            InetAddress::class.java.getDeclaredMethod("getAllByName", String::class.java)
        }.getOrNull()
        installer.install("gdrive-direct:InetAddress.getAllByName", getAllByNameMethod) { chain ->
            val host = chain.getArg(0) as? String
            if (!FxConfigBridge.current.enableGoogleDriveDirect ||
                isInternalProbeThread.get() == true ||
                !isDirectHost(host)
            ) {
                return@install chain.proceed()
            }

            val cleanHost = host!!.trim()
            val maxWait = if (Looper.myLooper() == Looper.getMainLooper()) 0L else 10_000L
            val endpoints = GoogleDriveDirectProber.resolveActiveEndpoints(appContext, maxWaitMs = maxWait)
            if (endpoints.isEmpty()) {
                return@install chain.proceed()
            }

            val addresses = endpoints.mapNotNull { ep ->
                val rawBytes = GoogleDriveDirectProber.parseNumericIpBytes(ep.ip) ?: return@mapNotNull null
                runCatching { InetAddress.getByAddress(cleanHost, rawBytes) }.getOrNull()
            }.toTypedArray()

            if (addresses.isNotEmpty()) {
                return@install addresses
            }
            chain.proceed()
        }

        val factories = linkedSetOf<Class<*>>()
        runCatching { SSLContext.getDefault().socketFactory?.javaClass }
            .getOrNull()?.let { factories.add(it) }
        runCatching { HttpsURLConnection.getDefaultSSLSocketFactory()?.javaClass }
            .getOrNull()?.let { factories.add(it) }
        for (clsName in listOf(
            "com.android.org.conscrypt.OpenSSLSocketFactoryImpl",
            "org.conscrypt.OpenSSLSocketFactoryImpl"
        )) {
            runCatching { Class.forName(clsName, false, SSLSocketFactory::class.java.classLoader) }
                .getOrNull()?.let { factories.add(it) }
        }
        for (factoryCls in factories) {
            ensureFactoryClassHooked(factoryCls, installer)
        }

        val socketClasses = linkedSetOf<Class<*>>()
        runCatching {
            (SSLContext.getDefault().socketFactory.createSocket() as? SSLSocket)?.use {
                socketClasses.add(it.javaClass)
            }
        }
        for (clsName in listOf(
            "com.android.org.conscrypt.ConscryptFileDescriptorSocket",
            "com.android.org.conscrypt.Java8FileDescriptorSocket",
            "com.android.org.conscrypt.ConscryptEngineSocket",
            "com.android.org.conscrypt.Java8EngineSocket",
            "com.android.org.conscrypt.OpenSSLSocketImpl"
        )) {
            runCatching { Class.forName(clsName, false, SSLSocket::class.java.classLoader) }
                .getOrNull()?.let { socketClasses.add(it) }
        }
        for (sockCls in socketClasses) {
            ensureSocketClassHooked(sockCls, installer)
        }
    }

    fun clearOnHotReload() {
        forgedSockets.clear()
        hookedFactoryMethods.clear()
        hookedSocketMethods.clear()
        savedInstaller = null
        GoogleDriveDirectProber.shutdownOnHotReload()
    }

    private fun ensureFactoryClassHooked(factoryClass: Class<*>, installer: FxHookInstaller) {
        val method = findConcreteMethod(
            factoryClass,
            "createSocket",
            Socket::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        ) ?: return

        val key = "${method.declaringClass.name}#${method.name}"
        if (!hookedFactoryMethods.add(key)) return

        installer.install("gdrive-direct:SSLSocketFactory.createSocket#$key", method) { chain ->
            if (!FxConfigBridge.current.enableGoogleDriveDirect || isInternalProbeThread.get() == true) {
                return@install chain.proceed()
            }
            val rawSocket = chain.getArg(0) as? Socket
            val host = chain.getArg(1) as? String
            if (rawSocket == null || !isDirectHost(host)) {
                return@install chain.proceed()
            }

            val peerIp = (rawSocket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress
                ?: rawSocket.inetAddress?.hostAddress
            val ep = GoogleDriveDirectProber.findEndpointByIp(peerIp)
            if (ep == null || ep.sniMode != GoogleDriveDirectProber.SniMode.FORGED_GCN || peerIp == null) {
                return@install chain.proceed()
            }

            val port = (chain.getArg(2) as? Int) ?: 443
            val autoClose = (chain.getArg(3) as? Boolean) ?: true
            val sslSocket = chain.proceed(
                arrayOf(rawSocket, GoogleDriveDirectProber.FORGED_SNI, port, autoClose)
            ) as? SSLSocket ?: return@install null

            savedInstaller?.let { activeInstaller ->
                ensureSocketClassHooked(sslSocket.javaClass, activeInstaller)
            }
            forgedSockets[sslSocket] = ForgedSocketState(
                originalHost = host!!.trim(),
                peerIp = peerIp
            )
            applyForgedSniAndHttp11(sslSocket)
            sslSocket
        }
    }

    private fun ensureSocketClassHooked(socketClass: Class<*>, installer: FxHookInstaller) {
        val handshakeMethod = findConcreteMethod(socketClass, "startHandshake")
        if (handshakeMethod != null) {
            val hsKey = "${handshakeMethod.declaringClass.name}#startHandshake"
            if (hookedSocketMethods.add(hsKey)) {
                installer.install("gdrive-direct:SSLSocket.startHandshake#$hsKey", handshakeMethod) { chain ->
                    val socket = chain.thisObject as? SSLSocket ?: return@install chain.proceed()
                    val state = forgedSockets[socket] ?: return@install chain.proceed()

                    applyForgedSniAndHttp11(socket)
                    try {
                        chain.proceed()
                    } catch (err: Throwable) {
                        GoogleDriveDirectProber.recordFailure(state.peerIp)
                        throw err
                    }

                    val wasBypassed = bypassSessionWrap.get()
                    bypassSessionWrap.set(true)
                    val rawSession = try {
                        socket.session
                    } finally {
                        bypassSessionWrap.set(wasBypassed)
                    }

                    val hostValid = HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(GoogleDriveDirectProber.FORGED_SNI, rawSession)
                    val chainValid = GoogleDriveDirectProber.isGoogleTrustChain(rawSession.peerCertificates)
                    if (!hostValid || !chainValid) {
                        GoogleDriveDirectProber.recordFailure(state.peerIp)
                        runCatching { socket.close() }
                        throw SSLPeerUnverifiedException(
                            "Google Trust verification failed for forged SNI (${GoogleDriveDirectProber.FORGED_SNI})"
                        )
                    }
                    state.verified = true
                    null
                }
            }
        }

        val getSessionMethod = findConcreteMethod(socketClass, "getSession")
        if (getSessionMethod != null) {
            val sessKey = "${getSessionMethod.declaringClass.name}#getSession"
            if (hookedSocketMethods.add(sessKey)) {
                installer.install("gdrive-direct:SSLSocket.getSession#$sessKey", getSessionMethod) { chain ->
                    val rawSession = chain.proceed() as? SSLSession ?: return@install null
                    if (bypassSessionWrap.get() == true) return@install rawSession
                    val socket = chain.thisObject as? SSLSocket ?: return@install rawSession
                    val state = forgedSockets[socket] ?: return@install rawSession
                    if (!state.verified) return@install rawSession
                    ForgedHostSslSession(rawSession, state.originalHost)
                }
            }
        }
    }

    private fun applyForgedSniAndHttp11(socket: SSLSocket) {
        runCatching {
            val params = socket.sslParameters
            params.serverNames = listOf(SNIHostName(GoogleDriveDirectProber.FORGED_SNI))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                params.applicationProtocols = arrayOf("http/1.1")
            }
            socket.sslParameters = params
        }
        runCatching {
            socket.javaClass.getMethod("setHostname", String::class.java)
                .invoke(socket, GoogleDriveDirectProber.FORGED_SNI)
        }
        runCatching {
            socket.javaClass.getMethod("setApplicationProtocols", Array<String>::class.java)
                .invoke(socket, arrayOf("http/1.1"))
        }
    }

    private fun findConcreteMethod(
        startClass: Class<*>,
        name: String,
        vararg paramTypes: Class<*>
    ): Method? {
        var cur: Class<*>? = startClass
        while (cur != null && cur != Any::class.java) {
            val m = runCatching { cur.getDeclaredMethod(name, *paramTypes) }.getOrNull()
            if (m != null && !Modifier.isAbstract(m.modifiers)) {
                return m
            }
            cur = cur.superclass
        }
        return null
    }

    /**
     * Wraps a verified `g.cn` [SSLSession] so `OkHostnameVerifier` / `HttpsURLConnection`
     * checks against the original Google host succeed while preserving all real peer certs.
     */
    internal class ForgedHostSslSession(
        private val delegate: SSLSession,
        private val originalHost: String
    ) : SSLSession {

        override fun getId(): ByteArray = delegate.id
        override fun getSessionContext(): SSLSessionContext? = delegate.sessionContext
        override fun getCreationTime(): Long = delegate.creationTime
        override fun getLastAccessedTime(): Long = delegate.lastAccessedTime
        override fun invalidate() = delegate.invalidate()
        override fun isValid(): Boolean = delegate.isValid
        override fun putValue(name: String?, value: Any?) = delegate.putValue(name, value)
        override fun getValue(name: String?): Any? = delegate.getValue(name)
        override fun removeValue(name: String?) = delegate.removeValue(name)
        override fun getValueNames(): Array<String> = delegate.valueNames
        override fun getLocalCertificates(): Array<Certificate>? = delegate.localCertificates
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getPeerCertificateChain(): Array<LegacyX509Certificate> = delegate.peerCertificateChain
        override fun getPeerPrincipal(): Principal = delegate.peerPrincipal
        override fun getLocalPrincipal(): Principal? = delegate.localPrincipal
        override fun getCipherSuite(): String = delegate.cipherSuite
        override fun getProtocol(): String = delegate.protocol
        override fun getPeerHost(): String = originalHost
        override fun getPeerPort(): Int = delegate.peerPort
        override fun getPacketBufferSize(): Int = delegate.packetBufferSize
        override fun getApplicationBufferSize(): Int = delegate.applicationBufferSize

        override fun getPeerCertificates(): Array<Certificate> {
            val orig = delegate.peerCertificates
            if (orig.isEmpty()) return orig
            val first = orig[0] as? X509Certificate ?: return orig
            val copy = orig.copyOf()
            copy[0] = SanAugmentedX509Certificate(first, originalHost)
            return copy
        }
    }

    internal class SanAugmentedX509Certificate(
        private val delegate: X509Certificate,
        private val extraDnsName: String
    ) : X509Certificate() {

        override fun getSubjectAlternativeNames(): MutableCollection<MutableList<*>> {
            val out = mutableListOf<MutableList<*>>()
            delegate.subjectAlternativeNames?.forEach { entry ->
                out.add(ArrayList(entry))
            }
            val alreadyPresent = out.any { entry ->
                entry.size >= 2 &&
                    (entry[0] as? Number)?.toInt() == 2 &&
                    extraDnsName.equals(entry[1]?.toString(), ignoreCase = true)
            }
            if (!alreadyPresent) {
                out.add(mutableListOf(2, extraDnsName))
            }
            return Collections.unmodifiableList(out)
        }

        override fun getEncoded(): ByteArray = delegate.encoded
        override fun verify(key: PublicKey?) = delegate.verify(key)
        override fun verify(key: PublicKey?, sigProvider: String?) = delegate.verify(key, sigProvider)
        override fun toString(): String = delegate.toString()
        override fun getPublicKey(): PublicKey = delegate.publicKey

        override fun hasUnsupportedCriticalExtension(): Boolean = delegate.hasUnsupportedCriticalExtension()
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = delegate.criticalExtensionOIDs
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = delegate.nonCriticalExtensionOIDs
        override fun getExtensionValue(oid: String?): ByteArray? = delegate.getExtensionValue(oid)

        override fun checkValidity() = delegate.checkValidity()
        override fun checkValidity(date: Date?) = delegate.checkValidity(date)
        override fun getVersion(): Int = delegate.version
        override fun getSerialNumber() = delegate.serialNumber
        @Suppress("DEPRECATION")
        override fun getIssuerDN(): Principal = delegate.issuerDN
        @Suppress("DEPRECATION")
        override fun getSubjectDN(): Principal = delegate.subjectDN
        override fun getIssuerX500Principal() = delegate.issuerX500Principal
        override fun getSubjectX500Principal() = delegate.subjectX500Principal
        override fun getNotBefore(): Date = delegate.notBefore
        override fun getNotAfter(): Date = delegate.notAfter
        override fun getTBSCertificate(): ByteArray = delegate.tbsCertificate
        override fun getSignature(): ByteArray = delegate.signature
        override fun getSigAlgName(): String = delegate.sigAlgName
        override fun getSigAlgOID(): String = delegate.sigAlgOID
        override fun getSigAlgParams(): ByteArray? = delegate.sigAlgParams
        override fun getIssuerUniqueID(): BooleanArray? = delegate.issuerUniqueID
        override fun getSubjectUniqueID(): BooleanArray? = delegate.subjectUniqueID
        override fun getKeyUsage(): BooleanArray? = delegate.keyUsage
        override fun getExtendedKeyUsage(): MutableList<String>? = delegate.extendedKeyUsage
        override fun getBasicConstraints(): Int = delegate.basicConstraints
        override fun getIssuerAlternativeNames(): MutableCollection<MutableList<*>>? =
            delegate.issuerAlternativeNames
    }
}
