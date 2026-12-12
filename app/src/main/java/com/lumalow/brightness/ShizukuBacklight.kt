package com.lumalow.brightness

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shizuku UserService backend. Works with Shizuku started by ADB or root, and with Sui. */
object ShizukuBacklight {
    @Volatile private var context: Context? = null
    @Volatile private var remote: IShizukuBacklightService? = null
    private var connection: ServiceConnection? = null
    private val lock = Any()

    fun attach(context: Context) {
        this.context = context.applicationContext
    }

    fun status(): EngineResult {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return EngineResult(false, message = "Shizuku 未运行。请先安装并启动 Shizuku，再返回授权。")
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            return EngineResult(false, message = "Shizuku 版本过低，请升级到 v11 或更高版本。")
        }
        val granted = runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)
        if (!granted) return EngineResult(false, message = "Shizuku 已运行，但尚未授权微光。")
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val mode = when (uid) {
            0 -> "Root"
            2000 -> "ADB / Shell"
            else -> "UID $uid"
        }
        return EngineResult(true, message = "Shizuku 已授权（$mode）。")
    }

    fun requestPermission(requestCode: Int) {
        if (!Shizuku.pingBinder()) error("Shizuku 未运行，请先启动 Shizuku。")
        if (Shizuku.isPreV11()) error("Shizuku 版本过低，请升级。")
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return
        Shizuku.requestPermission(requestCode)
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs {
        val ctx = context ?: error("请先打开微光并重试。")
        return Shizuku.UserServiceArgs(
            ComponentName(ctx, ShizukuBacklightService::class.java)
        )
            .daemon(false)
            .version(BuildConfig.VERSION_CODE)
            .processNameSuffix("backlight")
    }

    private fun ensureBound(): IShizukuBacklightService {
        remote?.let { if (runCatching { it.asBinder().pingBinder() }.getOrDefault(false)) return it }
        synchronized(lock) {
            remote?.let { if (runCatching { it.asBinder().pingBinder() }.getOrDefault(false)) return it }
            val ctx = context ?: error("请先打开微光并重试。")
            val args = userServiceArgs()
            val latch = CountDownLatch(1)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    remote = IShizukuBacklightService.Stub.asInterface(binder)
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    remote = null
                }
            }
            connection = conn
            try {
                Shizuku.bindUserService(args, conn)
                if (!latch.await(12, TimeUnit.SECONDS)) {
                    throw IllegalStateException("Shizuku 用户服务连接超时。")
                }
                return remote ?: throw IllegalStateException("Shizuku 用户服务未返回 Binder。")
            } catch (e: Exception) {
                runCatching { Shizuku.unbindUserService(args, conn, true) }
                throw e
            } finally {
                connection = null
            }
        }
    }

    @Synchronized
    fun shell(command: String): EngineResult {
        return try {
            val result = ensureBound().execute(command)
            val split = result.indexOf('\n')
            val code = if (split >= 0) result.substring(0, split).trim().toIntOrNull() ?: -1 else -1
            val output = if (split >= 0) result.substring(split + 1).trim() else result.trim()
            EngineResult(code == 0, null, output.ifBlank { if (code == 0) "Shizuku 命令完成。" else "Shizuku 命令失败（$code）。" })
        } catch (e: Exception) {
            EngineResult(false, message = "Shizuku 执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun listTargets(): EngineResult {
        val result = shell(RootBacklight.SCAN_SCRIPT)
        if (!result.ok) return result
        val nodes = RootBacklight.nodesFromResult(RootBacklight.Result(0, result.message))
        if (nodes.isEmpty()) return EngineResult(false, message = "Shizuku 找不到可读背光节点。")
        val node = nodes.first()
        val probe = writeNode(node, node.current)
        if (!probe.ok) {
            return EngineResult(false, message = "节点可读，但 Shizuku 身份无权写入：${probe.message}\n如果 Shizuku 由 ADB 启动，请尝试改用 Root 启动 Shizuku。")
        }
        return EngineResult(true, message = "Shizuku 背光节点可写，共 ${nodes.size} 个。")
    }

    fun targets(): List<BrightnessTarget> {
        val result = shell(RootBacklight.SCAN_SCRIPT)
        if (!result.ok) return emptyList()
        return RootBacklight.nodesFromResult(RootBacklight.Result(0, result.message)).map {
            BrightnessTarget(Backend.SHIZUKU, it.path, RootBacklight.displayName(it), it.max, it.current, it.path)
        }
    }

    fun read(target: BrightnessTarget): EngineResult {
        val result = shell("cat ${RootBacklight.quote(target.id)} 2>/dev/null")
        return EngineResult(result.ok, result.message.toIntOrNull(), result.message)
    }

    fun write(target: BrightnessTarget, value: Int): EngineResult = writeNode(
        RootBacklight.Node(target.id, target.max, target.current), value
    )

    private fun writeNode(node: RootBacklight.Node, value: Int): EngineResult {
        if (value !in 0..node.max) return EngineResult(false, message = "亮度超出范围。")
        val path = RootBacklight.quote(node.path)
        val result = shell("printf '%s\\n' $value > $path 2>/dev/null || exit 1; cat $path 2>/dev/null")
        val actual = result.message.toIntOrNull()
        return if (result.ok && actual == value) EngineResult(true, actual, "Shizuku 写入成功。")
        else EngineResult(false, actual, "Shizuku 写入失败或驱动返回 $actual（目标 $value）。")
    }
}
