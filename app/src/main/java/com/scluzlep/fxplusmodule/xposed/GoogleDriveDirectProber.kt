package com.scluzlep.fxplusmodule.xposed

import android.content.Context
import android.os.Build
import com.scluzlep.fxplusmodule.config.ConfigContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * Clean-room prober and cache for Google frontend endpoints (`www.googleapis.com` / Drive API).
 * Discovers reachable IPv4/IPv6 Google frontends on the current network, verifies real-SNI or
 * `g.cn`-SNI TLS with Google Trust Services certificate checks + Drive API HTTP 401 probing,
 * and falls back cleanly to system networking when no endpoint is reachable.
 */
object GoogleDriveDirectProber {

    enum class SniMode {
        REAL,
        FORGED_GCN
    }

    data class VerifiedEndpoint(
        val ip: String,
        val sniMode: SniMode,
        val latencyMs: Int,
        val verifiedAtMs: Long
    )

    data class ProbeSnapshot(
        val scanning: Boolean,
        val endpoints: List<VerifiedEndpoint>,
        val lastProbedAtMs: Long,
        val lastError: String?
    )

    private data class CidrV4(val network: Int, val prefixLen: Int)

    internal const val PROBE_HOST = "www.googleapis.com"
    internal const val FORGED_SNI = "g.cn"
    private const val CACHE_KEY_PAYLOAD = "payload_json"
    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val NEGATIVE_COOLDOWN_MS = 45_000L
    private const val FAILURE_COOLDOWN_MS = 90_000L

    private const val TARGET_VERIFIED = 6
    private const val MAX_SCAN_CANDIDATES = 960
    private const val BATCH_SIZE = 96
    private const val SCAN_BUDGET_MS = 14_000L
    private const val TCP_CONNECT_TIMEOUT_MS = 1_500
    private const val TLS_HTTP_TIMEOUT_MS = 3_500
    private const val PROBE_THREADS = 24

    private val GFE_HOST_OCTETS = intArrayOf(100, 113, 155, 132, 138, 91, 123)
    private val GFE_IPV4_CIDRS = listOf(
        "142.250.0.0/15",
        "172.217.0.0/16",
        "172.253.0.0/16",
        "173.194.0.0/16",
        "74.125.0.0/16",
        "192.178.0.0/15",
        "64.233.160.0/19",
        "66.102.0.0/20",
        "108.177.0.0/17",
        "209.85.128.0/17",
        "216.58.192.0/19",
        "216.239.32.0/19",
        "108.170.192.0/18",
        "72.14.192.0/18"
    )
    private val GFE_IPV6_PREFIXES = listOf("2404:6800", "2607:f8b0", "2a00:1450", "2800:3f0")
    private val GFE_IPV6_HOST_SUFFIXES = intArrayOf(0x5f, 0x64, 0x84, 0x8a, 0x8b, 0x71, 0x54)

    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cacheLoaded: Boolean = false

    @Volatile
    private var cachedEndpoints: List<VerifiedEndpoint> = emptyList()

    @Volatile
    private var lastProbedAtMs: Long = 0L

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var activeScanThread: Thread? = null

    private val pendingScanWaiters = mutableListOf<() -> Unit>()
    private val failedUntilByCanonicalIp = ConcurrentHashMap<String, Long>()
    private val ipLookupByCanonicalIp = ConcurrentHashMap<String, VerifiedEndpoint>()
    private val executorLock = Any()

    @Volatile
    private var probeExecutor: ExecutorService? = null

    @Volatile
    var logInfo: (String) -> Unit = {}

    @Volatile
    var logWarn: (String, Throwable?) -> Unit = { _, _ -> }

    fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun snapshot(context: Context? = appContext): ProbeSnapshot {
        val ctx = context ?: appContext
        ensureLoadedFromDisk(ctx)
        val now = System.currentTimeMillis()
        val live = cachedEndpoints.filter { now - it.verifiedAtMs < CACHE_TTL_MS }
        return synchronized(lock) {
            ProbeSnapshot(
                scanning = activeScanThread != null,
                endpoints = live,
                lastProbedAtMs = lastProbedAtMs,
                lastError = lastError
            )
        }
    }

    fun getStatusSummary(context: Context): String {
        val snap = snapshot(context)
        if (snap.scanning) {
            return if (snap.endpoints.isNotEmpty()) {
                "正在重新探测节点（当前可用 ${snap.endpoints.size} 个）"
            } else {
                "正在扫描可用 Google 前端节点..."
            }
        }
        val best = snap.endpoints.firstOrNull()
        if (best != null) {
            val modeText = if (best.sniMode == SniMode.FORGED_GCN) "SNI 伪装(g.cn)" else "真实 SNI"
            return "已缓存 ${snap.endpoints.size} 个可用节点 · 主节点 ${best.ip} (${best.latencyMs} ms, $modeText)"
        }
        val err = snap.lastError
        return if (!err.isNullOrBlank()) {
            "暂无可用直连节点（$err），当前自动回退系统网络"
        } else {
            "尚未探测，首次访问 Google Drive 或点击「立即探测」后启用"
        }
    }

    fun resolveActiveEndpoints(
        context: Context? = appContext,
        maxWaitMs: Long = 10_000L
    ): List<VerifiedEndpoint> {
        val ctx = context ?: appContext
        ensureLoadedFromDisk(ctx)
        val now = System.currentTimeMillis()
        val valid = filterUsableEndpoints(cachedEndpoints, now)
        if (valid.isNotEmpty()) return valid

        val inCooldown = synchronized(lock) {
            activeScanThread == null &&
                cachedEndpoints.isEmpty() &&
                lastProbedAtMs > 0L &&
                (now - lastProbedAtMs) < NEGATIVE_COOLDOWN_MS
        }
        if (inCooldown || maxWaitMs <= 0L) {
            if (!inCooldown && ctx != null) {
                probeAsync(ctx, forceRescan = false)
            }
            return emptyList()
        }

        val latch = CountDownLatch(1)
        probeAsync(ctx, forceRescan = false) {
            latch.countDown()
        }
        runCatching {
            latch.await(maxWaitMs, TimeUnit.MILLISECONDS)
        }
        return filterUsableEndpoints(cachedEndpoints, System.currentTimeMillis())
    }

    fun findEndpointByIp(ip: String?): VerifiedEndpoint? {
        if (ip.isNullOrBlank()) return null
        val key = canonicalIpKey(ip) ?: return null
        return ipLookupByCanonicalIp[key]
    }

    fun recordFailure(ip: String?) {
        if (ip.isNullOrBlank()) return
        val key = canonicalIpKey(ip) ?: return
        failedUntilByCanonicalIp[key] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
        synchronized(lock) {
            val current = cachedEndpoints
            val reordered = current.filterNot { canonicalIpKey(it.ip) == key } +
                current.filter { canonicalIpKey(it.ip) == key }
            if (reordered != current) {
                cachedEndpoints = reordered
            }
        }
    }

    fun clearCache(context: Context? = appContext) {
        val ctx = context ?: appContext
        synchronized(lock) {
            cachedEndpoints = emptyList()
            lastProbedAtMs = 0L
            lastError = null
            cacheLoaded = true
        }
        failedUntilByCanonicalIp.clear()
        ipLookupByCanonicalIp.clear()
        if (ctx != null) {
            runCatching {
                ctx.getSharedPreferences(ConfigContract.PREFS_NAME_GDRIVE_DIRECT_CACHE, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            }
        }
    }

    fun probeAsync(
        context: Context? = appContext,
        forceRescan: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val ctx = context ?: appContext
        if (ctx != null) attachContext(ctx)
        ensureLoadedFromDisk(ctx)

        val now = System.currentTimeMillis()
        if (!forceRescan) {
            val existing = filterUsableEndpoints(cachedEndpoints, now)
            if (existing.isNotEmpty()) {
                onComplete?.invoke()
                return
            }
        }

        synchronized(lock) {
            if (onComplete != null) {
                pendingScanWaiters.add(onComplete)
            }
            if (activeScanThread != null) {
                return
            }
            val thread = Thread({
                try {
                    runScanInternal(ctx)
                } finally {
                    val callbacks: List<() -> Unit>
                    synchronized(lock) {
                        activeScanThread = null
                        callbacks = pendingScanWaiters.toList()
                        pendingScanWaiters.clear()
                    }
                    for (cb in callbacks) {
                        runCatching { cb.invoke() }
                    }
                }
            }, "FxPlus-GDriveProbe").apply {
                isDaemon = true
            }
            activeScanThread = thread
            thread.start()
        }
    }

    fun shutdownOnHotReload() {
        synchronized(lock) {
            activeScanThread?.interrupt()
            activeScanThread = null
            pendingScanWaiters.clear()
        }
        synchronized(executorLock) {
            probeExecutor?.shutdownNow()
            probeExecutor = null
        }
        ipLookupByCanonicalIp.clear()
        failedUntilByCanonicalIp.clear()
    }

    private fun runScanInternal(context: Context?) {
        val prevProbeFlag = GoogleDriveDirectHook.isInternalProbeThread.get()
        GoogleDriveDirectHook.isInternalProbeThread.set(true)
        try {
            val startMs = System.currentTimeMillis()
            val includeIpv6 = hasGlobalUnicastIpv6()
            val candidates = generateCandidateIps(
                includeIpv6 = includeIpv6,
                maxCount = MAX_SCAN_CANDIDATES
            )
            val verified = Collections.synchronizedList(mutableListOf<VerifiedEndpoint>())
            val seenCanonical = ConcurrentHashMap.newKeySet<String>()
            val pool = getOrCreatePool()
            var errorNote: String? = null

            var offset = 0
            while (offset < candidates.size &&
                verified.size < TARGET_VERIFIED &&
                (System.currentTimeMillis() - startMs) < SCAN_BUDGET_MS &&
                !Thread.currentThread().isInterrupted
            ) {
                val end = minOf(offset + BATCH_SIZE, candidates.size)
                val batch = candidates.subList(offset, end)
                offset = end

                val tcpOpen = mutableListOf<Pair<String, Int>>()
                val tcpFutures: List<Future<Pair<String, Int>?>> = batch.map { ip ->
                    pool.submit(Callable<Pair<String, Int>?> {
                        val wasFlagged = GoogleDriveDirectHook.isInternalProbeThread.get()
                        GoogleDriveDirectHook.isInternalProbeThread.set(true)
                        try {
                            probeTcpConnect(ip)
                        } finally {
                            GoogleDriveDirectHook.isInternalProbeThread.set(wasFlagged)
                        }
                    })
                }
                for (f in tcpFutures) {
                    val res = runCatching { f.get(TCP_CONNECT_TIMEOUT_MS + 700L, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (res != null) {
                        tcpOpen.add(res)
                    }
                }

                if (tcpOpen.isEmpty()) continue
                tcpOpen.sortBy { it.second }

                // Cap simultaneous TLS checks per batch to keep latency tight
                val toVerify = tcpOpen.take(TARGET_VERIFIED * 3)
                val tlsFutures: List<Future<VerifiedEndpoint?>> = toVerify.map { (ip, tcpMs) ->
                    pool.submit(Callable<VerifiedEndpoint?> {
                        if (verified.size >= TARGET_VERIFIED) return@Callable null
                        val wasFlagged = GoogleDriveDirectHook.isInternalProbeThread.get()
                        GoogleDriveDirectHook.isInternalProbeThread.set(true)
                        try {
                            verifyGoogleFrontendTlsAndDrive(ip, tcpMs)
                        } finally {
                            GoogleDriveDirectHook.isInternalProbeThread.set(wasFlagged)
                        }
                    })
                }
                for (f in tlsFutures) {
                    val ep = runCatching { f.get(TLS_HTTP_TIMEOUT_MS * 2L + 800L, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (ep != null) {
                        val key = canonicalIpKey(ep.ip) ?: ep.ip
                        if (seenCanonical.add(key)) {
                            verified.add(ep)
                        }
                    }
                }
            }

            val sorted = verified.sortedBy {
                it.latencyMs + if (it.sniMode == SniMode.FORGED_GCN) 25 else 0
            }
            if (sorted.isEmpty()) {
                errorNote = "未发现直连节点"
            }

            val finishedAt = System.currentTimeMillis()
            synchronized(lock) {
                cachedEndpoints = sorted
                lastProbedAtMs = finishedAt
                lastError = errorNote
                cacheLoaded = true
            }
            refreshLookupIndex(sorted)
            failedUntilByCanonicalIp.clear()
            saveToDisk(context, sorted, finishedAt, errorNote)
            logInfo(
                "GDrive direct probe finished found=${sorted.size} ipv6=$includeIpv6 elapsed=${finishedAt - startMs}ms"
            )
        } catch (err: Throwable) {
            val finishedAt = System.currentTimeMillis()
            synchronized(lock) {
                lastProbedAtMs = finishedAt
                lastError = err.javaClass.simpleName
            }
            logWarn("GDrive direct probe failed", err)
        } finally {
            GoogleDriveDirectHook.isInternalProbeThread.set(prevProbeFlag)
        }
    }

    private fun probeTcpConnect(ip: String): Pair<String, Int>? {
        val bytes = parseNumericIpBytes(ip) ?: return null
        val t0 = System.nanoTime()
        return runCatching {
            Socket(Proxy.NO_PROXY).use { sock ->
                val addr = InetAddress.getByAddress(ip, bytes)
                sock.connect(InetSocketAddress(addr, 443), TCP_CONNECT_TIMEOUT_MS)
                val ms = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                ip to ms
            }
        }.getOrNull()
    }

    private fun verifyGoogleFrontendTlsAndDrive(ip: String, tcpMs: Int): VerifiedEndpoint? {
        val bytes = parseNumericIpBytes(ip) ?: return null
        val baseFactory = SSLContext.getDefault().socketFactory
        for (mode in listOf(SniMode.REAL, SniMode.FORGED_GCN)) {
            val sni = if (mode == SniMode.REAL) PROBE_HOST else FORGED_SNI
            val t0 = System.nanoTime()
            val ok = runCatching {
                val addr = InetAddress.getByAddress(ip, bytes)
                Socket(Proxy.NO_PROXY).use { raw ->
                    raw.connect(InetSocketAddress(addr, 443), TCP_CONNECT_TIMEOUT_MS)
                    raw.soTimeout = TLS_HTTP_TIMEOUT_MS
                    (baseFactory.createSocket(raw, sni, 443, true) as SSLSocket).use { tls ->
                        configureProbeSocket(tls, sni)
                        tls.startHandshake()
                        val session = tls.session
                        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(sni, session)) {
                            return@use false
                        }
                        if (!isGoogleTrustChain(session.peerCertificates)) {
                            return@use false
                        }
                        val req = buildString {
                            append("GET /drive/v3/about?fields=kind HTTP/1.1\r\n")
                            append("Host: ").append(PROBE_HOST).append("\r\n")
                            append("User-Agent: FxPlusDirectProbe/1.5\r\n")
                            append("Accept: application/json\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        val os = tls.outputStream
                        os.write(req.toByteArray(Charsets.US_ASCII))
                        os.flush()

                        val responseText = readUpTo(tls.inputStream, 1024)
                        isValidDriveProbeResponse(responseText)
                    }
                }
            }.getOrDefault(false)

            if (ok) {
                val rtt = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(tcpMs)
                return VerifiedEndpoint(
                    ip = ip,
                    sniMode = mode,
                    latencyMs = rtt,
                    verifiedAtMs = System.currentTimeMillis()
                )
            }
        }
        return null
    }

    private fun configureProbeSocket(tls: SSLSocket, sni: String) {
        val params = tls.sslParameters
        params.serverNames = listOf(SNIHostName(sni))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            params.applicationProtocols = arrayOf("http/1.1")
        }
        tls.sslParameters = params
        runCatching {
            tls.javaClass.getMethod("setHostname", String::class.java).invoke(tls, sni)
        }
    }

    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(512)
        while (baos.size() < maxBytes) {
            val want = minOf(buf.size, maxBytes - baos.size())
            val n = runCatching { input.read(buf, 0, want) }.getOrDefault(-1)
            if (n <= 0) break
            baos.write(buf, 0, n)
            val s = baos.toString("ISO-8859-1")
            if (s.contains("\r\n\r\n") && s.length >= 256) break
        }
        return baos.toString("ISO-8859-1")
    }

    private fun filterUsableEndpoints(list: List<VerifiedEndpoint>, nowMs: Long): List<VerifiedEndpoint> {
        return list.filter { ep ->
            if (nowMs - ep.verifiedAtMs >= CACHE_TTL_MS) return@filter false
            val key = canonicalIpKey(ep.ip) ?: return@filter false
            val cooldownUntil = failedUntilByCanonicalIp[key] ?: 0L
            cooldownUntil <= nowMs
        }
    }

    private fun refreshLookupIndex(endpoints: List<VerifiedEndpoint>) {
        ipLookupByCanonicalIp.clear()
        for (ep in endpoints) {
            canonicalIpKey(ep.ip)?.let { key ->
                ipLookupByCanonicalIp[key] = ep
            }
        }
    }

    private fun ensureLoadedFromDisk(context: Context?) {
        if (cacheLoaded || context == null) return
        synchronized(lock) {
            if (cacheLoaded) return
            cacheLoaded = true
            val raw = runCatching {
                context.getSharedPreferences(ConfigContract.PREFS_NAME_GDRIVE_DIRECT_CACHE, Context.MODE_PRIVATE)
                    .getString(CACHE_KEY_PAYLOAD, null)
            }.getOrNull()
            if (!raw.isNullOrBlank()) {
                val (eps, probedAt, err) = decodeCacheJson(raw)
                val now = System.currentTimeMillis()
                val live = eps.filter { now - it.verifiedAtMs < CACHE_TTL_MS }
                cachedEndpoints = live
                lastProbedAtMs = probedAt
                lastError = err
                refreshLookupIndex(live)
            }
        }
    }

    private fun saveToDisk(
        context: Context?,
        endpoints: List<VerifiedEndpoint>,
        probedAtMs: Long,
        errorNote: String?
    ) {
        if (context == null) return
        val json = encodeCacheJson(endpoints, probedAtMs, errorNote)
        runCatching {
            context.getSharedPreferences(ConfigContract.PREFS_NAME_GDRIVE_DIRECT_CACHE, Context.MODE_PRIVATE)
                .edit()
                .putString(CACHE_KEY_PAYLOAD, json)
                .apply()
        }
    }

    private fun getOrCreatePool(): ExecutorService {
        synchronized(executorLock) {
            val existing = probeExecutor
            if (existing != null && !existing.isShutdown && !existing.isTerminated) {
                return existing
            }
            val seq = AtomicInteger(1)
            val created = Executors.newFixedThreadPool(PROBE_THREADS) { r ->
                Thread(r, "FxPlus-Probe-${seq.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            probeExecutor = created
            return created
        }
    }

    private fun hasGlobalUnicastIpv6(): Boolean {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        !addr.isMulticastAddress
                    ) {
                        val b0 = addr.address[0].toInt() and 0xFF
                        // Global unicast 2000::/3 (0x20..0x3f); exclude fc00::/7 ULA
                        if (b0 in 0x20..0x3F) return true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    // ---- Pure-JVM helpers tested by GoogleDriveDirectTest ----

    internal fun generateCandidateIps(
        includeIpv6: Boolean = false,
        maxCount: Int = MAX_SCAN_CANDIDATES,
        random: Random = Random.Default
    ): List<String> {
        val prefixes24 = mutableListOf<Int>()
        for (cidrStr in GFE_IPV4_CIDRS) {
            val cidr = parseCidrV4(cidrStr) ?: continue
            val hostBits = 32 - cidr.prefixLen
            val subnet24Count = if (hostBits >= 8) 1 shl (hostBits - 8) else 1
            for (s in 0 until subnet24Count) {
                prefixes24.add(cidr.network + (s shl 8))
            }
        }
        prefixes24.shuffle(random)

        val octetsCopy = GFE_HOST_OCTETS.copyOf()
        val v4Set = LinkedHashSet<String>(maxCount)
        val firstPassCap = maxOf(1, maxCount / 2)
        for (prefix in prefixes24) {
            val o0 = GFE_HOST_OCTETS[random.nextInt(GFE_HOST_OCTETS.size)]
            v4Set.add(formatIpv4(prefix or o0))
            if (v4Set.size >= firstPassCap) break
        }
        var round = 0
        while (v4Set.size < maxCount && round < octetsCopy.size) {
            for (prefix in prefixes24) {
                val o = octetsCopy[(round + (prefix ushr 8)) % octetsCopy.size]
                v4Set.add(formatIpv4(prefix or o))
                if (v4Set.size >= maxCount) break
            }
            round++
        }
        val v4Candidates = v4Set.toList()

        if (!includeIpv6) {
            return v4Candidates.take(maxCount)
        }

        val v6Candidates = mutableListOf<String>()
        val targetV6 = (maxCount / 4).coerceAtLeast(16)
        val seenV6 = HashSet<String>()
        var attempts = 0
        while (v6Candidates.size < targetV6 && attempts < targetV6 * 6) {
            attempts++
            val pfx = GFE_IPV6_PREFIXES[random.nextInt(GFE_IPV6_PREFIXES.size)]
            val site = 0x4001 + random.nextInt(16)
            val sub = 0x0c00 + random.nextInt(32)
            val host = GFE_IPV6_HOST_SUFFIXES[random.nextInt(GFE_IPV6_HOST_SUFFIXES.size)]
            val ip6 = String.format(Locale.US, "%s:%x:%x::%x", pfx, site, sub, host)
            if (seenV6.add(ip6)) {
                v6Candidates.add(ip6)
            }
        }

        val merged = ArrayList<String>(maxCount)
        var i4 = 0
        var i6 = 0
        while (merged.size < maxCount && (i4 < v4Candidates.size || i6 < v6Candidates.size)) {
            repeat(3) {
                if (merged.size < maxCount && i4 < v4Candidates.size) {
                    merged.add(v4Candidates[i4++])
                }
            }
            if (merged.size < maxCount && i6 < v6Candidates.size) {
                merged.add(v6Candidates[i6++])
            }
        }
        return merged.distinct().take(maxCount)
    }

    internal fun isValidDriveProbeResponse(rawHttpResponse: String): Boolean {
        if (rawHttpResponse.isBlank()) return false
        val firstLineEnd = rawHttpResponse.indexOf('\n').let { if (it < 0) rawHttpResponse.length else it }
        val statusLine = rawHttpResponse.substring(0, firstLineEnd).trim()
        val statusOk = Regex("^HTTP/1\\.[01]\\s+401(\\s.*)?$", RegexOption.IGNORE_CASE)
            .matches(statusLine)
        if (!statusOk) return false

        val lower = rawHttpResponse.lowercase(Locale.US)
        val hasBearerChallenge = lower.contains("www-authenticate:") && lower.contains("bearer")
        val hasJsonType = lower.contains("application/json")
        return hasBearerChallenge || hasJsonType
    }

    internal fun isGoogleTrustChain(certs: Array<out Certificate>?): Boolean {
        if (certs == null || certs.isEmpty()) return false
        for (cert in certs) {
            val x509 = cert as? X509Certificate ?: continue
            val issuer = x509.issuerX500Principal?.name.orEmpty().lowercase(Locale.US)
            val subject = x509.subjectX500Principal?.name.orEmpty().lowercase(Locale.US)
            if (issuer.contains("google trust services") ||
                issuer.contains("gts root") ||
                issuer.contains("gts ca") ||
                issuer.contains("globalsign") ||
                subject.contains("google trust services") ||
                subject.contains("gts root")
            ) {
                return true
            }
        }
        return false
    }

    internal fun parseNumericIpBytes(ip: String): ByteArray? {
        var clean = ip.trim()
        if (clean.startsWith("[") && clean.endsWith("]") && clean.length >= 2) {
            clean = clean.substring(1, clean.length - 1)
        }
        val pct = clean.indexOf('%')
        if (pct >= 0) {
            clean = clean.substring(0, pct)
        }
        if (clean.isEmpty()) return null
        return if (clean.contains(':')) parseIpv6Bytes(clean) else parseIpv4Bytes(clean)
    }

    internal fun canonicalIpKey(ip: String): String? {
        val bytes = parseNumericIpBytes(ip) ?: return null
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun parseIpv4Bytes(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parseIpv6Bytes(ip: String): ByteArray? {
        val doubleColonCount = ip.windowed(2).count { it == "::" }
        if (doubleColonCount > 1 || ip.contains(":::")) return null

        val hasCompression = ip.contains("::")
        val halves = if (hasCompression) ip.split("::", limit = 2) else listOf(ip)
        val leftTokens = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val rightTokens = if (halves.size < 2 || halves[1].isEmpty()) emptyList() else halves[1].split(':')

        val leftGroups = parseIpv6SideTokens(leftTokens, allowTrailingIpv4 = !hasCompression) ?: return null
        val rightGroups = parseIpv6SideTokens(rightTokens, allowTrailingIpv4 = true) ?: return null

        val totalGroups = leftGroups.size + rightGroups.size
        if (hasCompression) {
            if (totalGroups > 8) return null
        } else {
            if (totalGroups != 8) return null
        }

        val out = ByteArray(16)
        var idx = 0
        for (g in leftGroups) {
            out[idx++] = ((g ushr 8) and 0xFF).toByte()
            out[idx++] = (g and 0xFF).toByte()
        }
        val zeros = 8 - totalGroups
        idx += zeros * 2
        for (g in rightGroups) {
            out[idx++] = ((g ushr 8) and 0xFF).toByte()
            out[idx++] = (g and 0xFF).toByte()
        }
        return out
    }

    private fun parseIpv6SideTokens(tokens: List<String>, allowTrailingIpv4: Boolean): List<Int>? {
        val groups = ArrayList<Int>(tokens.size + 1)
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (tok.isEmpty()) return null
            if (tok.contains('.')) {
                if (!allowTrailingIpv4 || i != tokens.lastIndex) return null
                val v4 = parseIpv4Bytes(tok) ?: return null
                groups.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                groups.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
            } else {
                if (tok.length > 4) return null
                val v = tok.toIntOrNull(16) ?: return null
                if (v !in 0..0xFFFF) return null
                groups.add(v)
            }
        }
        return groups
    }

    private fun parseCidrV4(cidr: String): CidrV4? {
        val slash = cidr.indexOf('/')
        if (slash <= 0) return null
        val ipBytes = parseIpv4Bytes(cidr.substring(0, slash)) ?: return null
        val prefix = cidr.substring(slash + 1).toIntOrNull() ?: return null
        if (prefix !in 0..32) return null
        val raw = ((ipBytes[0].toInt() and 0xFF) shl 24) or
            ((ipBytes[1].toInt() and 0xFF) shl 16) or
            ((ipBytes[2].toInt() and 0xFF) shl 8) or
            (ipBytes[3].toInt() and 0xFF)
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        return CidrV4(raw and mask, prefix)
    }

    private fun formatIpv4(raw: Int): String {
        return "${(raw ushr 24) and 0xFF}.${(raw ushr 16) and 0xFF}.${(raw ushr 8) and 0xFF}.${raw and 0xFF}"
    }

    internal fun encodeCacheJson(
        endpoints: List<VerifiedEndpoint>,
        probedAtMs: Long,
        lastError: String?
    ): String {
        val root = JSONObject()
        root.put("probed_at_ms", probedAtMs)
        if (!lastError.isNullOrBlank()) {
            root.put("last_error", lastError)
        }
        val arr = JSONArray()
        for (ep in endpoints) {
            val obj = JSONObject()
            obj.put("ip", ep.ip)
            obj.put("sni_mode", ep.sniMode.name)
            obj.put("latency_ms", ep.latencyMs)
            obj.put("verified_at_ms", ep.verifiedAtMs)
            arr.put(obj)
        }
        root.put("endpoints", arr)
        return root.toString()
    }

    internal fun decodeCacheJson(raw: String): Triple<List<VerifiedEndpoint>, Long, String?> {
        return runCatching {
            val root = JSONObject(raw)
            val probedAt = root.optLong("probed_at_ms", 0L)
            val err = root.optString("last_error", "").takeIf { it.isNotBlank() }
            val arr = root.optJSONArray("endpoints") ?: JSONArray()
            val list = ArrayList<VerifiedEndpoint>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ip = obj.optString("ip", "").trim()
                if (parseNumericIpBytes(ip) == null) continue
                val mode = runCatching {
                    SniMode.valueOf(obj.optString("sni_mode", SniMode.REAL.name))
                }.getOrDefault(SniMode.REAL)
                val latency = obj.optInt("latency_ms", 999).coerceAtLeast(1)
                val verifiedAt = obj.optLong("verified_at_ms", probedAt)
                list.add(VerifiedEndpoint(ip, mode, latency, verifiedAt))
            }
            Triple(list, probedAt, err)
        }.getOrElse {
            Triple(emptyList(), 0L, null)
        }
    }
}
