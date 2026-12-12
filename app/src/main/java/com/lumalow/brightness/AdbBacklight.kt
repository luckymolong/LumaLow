package com.lumalow.brightness

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** On-device ADB client: Android 11+ wireless debugging, no PC or bundled adb binary. */
object AdbBacklight {
    private const val PREFS = "adb_wireless"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "connect_port"
    private const val KEY_CERT = "cert"
    private const val KEY_KEY = "private_key"
    private var session: Kadb? = null
    private var sessionEndpoint = ""

    @Synchronized
    fun initialize() {
        val prefs = appContext()?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?: error("ADB 尚未初始化")
        val cert = prefs.getString(KEY_CERT, null)
        val key = prefs.getString(KEY_KEY, null)
        if (cert != null && key != null) {
            runCatching {
                KadbCert.set(Base64.decode(cert, Base64.NO_WRAP), Base64.decode(key, Base64.NO_WRAP))
            }.onSuccess { return }
        }
        // Long-lived app-specific host identity. Re-pairing is only needed if it is removed.
        val generated = KadbCert.get(notAfter = System.currentTimeMillis() + 10L * 365 * 24 * 60 * 60 * 1000)
        prefs.edit()
            .putString(KEY_CERT, Base64.encodeToString(generated.first, Base64.NO_WRAP))
            .putString(KEY_KEY, Base64.encodeToString(generated.second, Base64.NO_WRAP))
            .apply()
    }

    @Volatile private var context: Context? = null
    fun attach(context: Context) {
        this.context = context.applicationContext
        runCatching { initialize() }
    }

    private fun appContext(): Context? = context

    fun saveEndpoint(host: String, port: Int) {
        require(port in 1..65535)
        closeSession()
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_HOST, host)
            ?.putInt(KEY_PORT, port)
            ?.apply()
    }

    fun endpoint(): Pair<String, Int>? {
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return null
        val host = prefs.getString(KEY_HOST, null) ?: return null
        val port = prefs.getInt(KEY_PORT, -1)
        return if (port in 1..65535) host to port else null
    }

    @Synchronized
    fun closeSession() {
        runCatching { session?.close() }
        session = null
        sessionEndpoint = ""
    }

    private fun connection(): Kadb {
        val ctx = context ?: error("请先打开微光并重试。")
        initialize()
        val endpoint = endpoint() ?: error("尚未配置无线调试连接端口。")
        val existing = session
        if (existing != null && sessionEndpoint == "${endpoint.first}:${endpoint.second}" && existing.connectionCheck()) {
            return existing
        }
        closeSession()
        return Kadb.create(endpoint.first, endpoint.second, connectTimeout = 5_000, socketTimeout = 10_000).also {
            session = it
            sessionEndpoint = "${endpoint.first}:${endpoint.second}"
        }
    }

    @Synchronized
    fun shell(command: String): EngineResult {
        return try {
            val response = connection().shell(command)
            EngineResult(response.exitCode == 0, null, response.allOutput.trim())
        } catch (e: Exception) {
            closeSession()
            EngineResult(false, message = "ADB 连接失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun status(): EngineResult {
        if (Build.VERSION.SDK_INT < 30) return EngineResult(false, message = "无线调试需要 Android 11 或更高版本。")
        if (endpoint() == null) return EngineResult(false, message = "尚未配对或填写连接端口。")
        val result = shell("id -u")
        if (!result.ok) return result
        return if (result.message.trim() == "2000") EngineResult(true, message = "ADB shell 已连接（UID 2000）。")
        else EngineResult(false, message = "意外的 shell 身份：${result.message}")
    }

    fun listTargets(): EngineResult {
        val result = shell(RootBacklight.SCAN_SCRIPT)
        if (!result.ok) return result
        val nodes = RootBacklight.nodesFromResult(RootBacklight.Result(0, result.message))
        if (nodes.isEmpty()) return EngineResult(false, message = "ADB shell 找不到可读背光节点。")
        // Probe by writing the current value back; this checks SELinux without changing brightness.
        val node = nodes.first()
        val probe = writeNode(node, node.current)
        if (!probe.ok) {
            return EngineResult(false, message = "节点可读，但 shell 无权写入：${probe.message}\n此设备无法通过普通 ADB 修改真实背光。")
        }
        return EngineResult(true, message = "ADB 背光节点可写，共 ${nodes.size} 个。")
    }

    fun targets(): List<BrightnessTarget> {
        val result = shell(RootBacklight.SCAN_SCRIPT)
        if (!result.ok) return emptyList()
        return RootBacklight.nodesFromResult(RootBacklight.Result(0, result.message)).map {
            BrightnessTarget(Backend.ADB, it.path, RootBacklight.displayName(it), it.max, it.current, it.path)
        }
    }

    fun read(target: BrightnessTarget): EngineResult {
        val r = shell("cat ${RootBacklight.quote(target.id)} 2>/dev/null")
        return EngineResult(r.ok, r.message.toIntOrNull(), r.message)
    }

    fun write(target: BrightnessTarget, value: Int): EngineResult = writeNode(
        RootBacklight.Node(target.id, target.max, target.current), value
    )

    private fun writeNode(node: RootBacklight.Node, value: Int): EngineResult {
        if (value !in 0..node.max) return EngineResult(false, message = "亮度超出范围。")
        val p = RootBacklight.quote(node.path)
        val result = shell("printf '%s\\n' $value > $p 2>/dev/null || exit 1; cat $p 2>/dev/null")
        val actual = result.message.toIntOrNull()
        return if (result.ok && actual == value) EngineResult(true, actual, "ADB 写入成功。")
        else EngineResult(false, actual, "ADB 写入失败或驱动返回 $actual（目标 $value）。")
    }

    suspend fun pair(host: String, port: Int, code: String) {
        require(port in 1..65535)
        require(code.matches(Regex("[0-9]{6}")))
        initialize()
        withContext(Dispatchers.IO) {
            Kadb.pair(host, port, code, name = "LumaLow")
        }
    }

    /** Finds the main wireless-debugging service; the pairing port is intentionally not reused. */
    suspend fun discoverConnectPort(context: Context): Int? = withTimeoutOrNull(15_000) {
        suspendCancellableCoroutine { continuation ->
            val nsd = context.getSystemService(NsdManager::class.java)
            val handler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            var discovery: NsdManager.DiscoveryListener? = null
            var resolving = false

            fun cleanup() {
                discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
                discovery = null
            }

            fun finish(port: Int?) {
                if (finished.compareAndSet(false, true)) {
                    cleanup()
                    if (continuation.isActive) continuation.resume(port)
                }
            }

            val resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolving = false
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    finish(serviceInfo.port.takeIf { it in 1..65535 })
                }
            }

            discovery = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!resolving && serviceInfo.serviceName.startsWith("adb")) {
                        resolving = true
                        @Suppress("DEPRECATION")
                        runCatching { nsd.resolveService(serviceInfo, resolveListener) }
                            .onFailure { resolving = false }
                    }
                }
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { finish(null) }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { cleanup() }
            }
            runCatching {
                nsd.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery)
            }.onFailure { finish(null) }
            continuation.invokeOnCancellation { handler.post { finish(null) } }
        }
    }
}
