package com.lumalow.brightness

import kotlin.math.roundToInt

/**
 * Locks the display to its highest refresh rate mode via SurfaceFlinger (transaction 1035)
 * to prevent OEM idle refresh-rate drops (e.g. 120Hz -> 60Hz) from resetting ultra-low OLED brightness.
 */
object RefreshRateLock {
    data class DisplayMode(val id: Int, val width: Int, val height: Int, val fps: Float) {
        val index: Int get() = (id - 1).coerceAtLeast(0)
        val fpsInt: Int get() = fps.roundToInt()
    }

    private val MODE_REGEX = Regex(
        """DisplayModeRecord\{mMode=\{id=(\d+),\s*width=(\d+),\s*height=(\d+),\s*fps=([0-9]+(?:\.[0-9]+)?)"""
    )
    private val ACTIVE_ID_REGEX = Regex("""(?:mActiveModeId|activeModeId|modeId)\s*[=:]?\s*(\d+)""")

    private fun runShell(backend: Backend, command: String): EngineResult = when (backend) {
        Backend.ROOT -> {
            val r = RootBacklight.execute(command)
            EngineResult(r.isSuccess, null, r.output)
        }
        Backend.SHIZUKU -> ShizukuBacklight.shell(command)
        Backend.ADB -> AdbBacklight.shell(command)
        Backend.ACCESSIBILITY -> EngineResult(false, message = "无障碍模式不支持锁定刷新率。")
    }

    fun supports(backend: Backend): Boolean = backend != Backend.ACCESSIBILITY

    fun findHighestMode(backend: Backend): DisplayMode? {
        if (!supports(backend)) return null
        val dump = runShell(
            backend,
            "dumpsys display | grep -E 'DisplayModeRecord|activeModeId|mActiveModeId|mBaseDisplayInfo' | head -n 60"
        )
        if (!dump.ok || dump.message.isBlank()) return null

        val modes = MODE_REGEX.findAll(dump.message).mapNotNull { m ->
            val id = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val width = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val height = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val fps = m.groupValues[4].toFloatOrNull() ?: return@mapNotNull null
            if (id > 0 && width > 0 && height > 0 && fps > 0f) DisplayMode(id, width, height, fps) else null
        }.distinctBy { it.id }.toList()

        if (modes.isEmpty()) return null

        val activeId = ACTIVE_ID_REGEX.find(dump.message)?.groupValues?.get(1)?.toIntOrNull()
        val activeMode = activeId?.let { id -> modes.firstOrNull { it.id == id } } ?: modes.first()
        val sameResolution = modes.filter { it.width == activeMode.width && it.height == activeMode.height }
            .ifEmpty { modes }

        if (sameResolution.map { it.fpsInt }.distinct().size <= 1) return null
        return sameResolution.maxByOrNull { it.fps }
    }

    fun lock(backend: Backend): EngineResult {
        if (!supports(backend)) return EngineResult(false, message = "当前模式不支持锁高刷。")
        val mode = findHighestMode(backend)
            ?: return EngineResult(false, message = "未检测到多档刷新率模式，跳过锁刷。")
        val result = runShell(backend, "service call SurfaceFlinger 1035 i32 ${mode.index} >/dev/null")
        return if (result.ok) {
            EngineResult(true, mode.fpsInt, "已锁定 ${mode.fpsInt}Hz（模式索引 ${mode.index}）")
        } else {
            EngineResult(false, message = "锁高刷失败：${result.message}")
        }
    }

    fun unlock(backend: Backend): EngineResult {
        if (!supports(backend)) return EngineResult(false, message = "当前模式不支持锁高刷。")
        val result = runShell(backend, "service call SurfaceFlinger 1035 i32 -1 >/dev/null")
        return if (result.ok) {
            EngineResult(true, null, "已恢复系统自动刷新率。")
        } else {
            EngineResult(false, message = "恢复刷新率失败：${result.message}")
        }
    }
}
