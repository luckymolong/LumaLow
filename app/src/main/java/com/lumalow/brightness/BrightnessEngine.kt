package com.lumalow.brightness

import android.content.Context

/** All user-selectable control paths share the same target model. */
enum class Backend(val label: String) {
    ROOT("Root"),
    SHIZUKU("Shizuku"),
    ADB("无线调试 ADB"),
    ACCESSIBILITY("无障碍 / 系统亮度")
}

data class EngineResult(
    val ok: Boolean,
    val value: Int? = null,
    val message: String = ""
)

data class BrightnessTarget(
    val backend: Backend,
    val id: String,
    val label: String,
    val max: Int,
    val current: Int,
    val path: String? = null,
    val nativeScale: Boolean = true
) {
    val percent: Int get() = if (max > 0) current * 100 / max else 0
}

object BrightnessEngine {
    fun targets(context: Context, backend: Backend): EngineResult {
        return when (backend) {
            Backend.ROOT -> {
                val root = RootBacklight.hasRoot()
                if (!root.isSuccess || root.output.trim() != "0") {
                    return EngineResult(false, message = "Root 未授权或设备没有 su。")
                }
                val listed = RootBacklight.listNodes()
                val nodes = RootBacklight.parseNodes(listed)
                if (nodes.isEmpty()) EngineResult(false, message = listed.output.ifBlank { "没有背光节点。" })
                else EngineResult(true, message = "Root 已就绪", value = nodes.size)
            }
            Backend.SHIZUKU -> {
                val status = ShizukuBacklight.status()
                if (!status.ok) status
                else ShizukuBacklight.listTargets()
            }
            Backend.ADB -> {
                val status = AdbBacklight.status()
                if (!status.ok) status
                else AdbBacklight.listTargets()
            }
            Backend.ACCESSIBILITY -> AccessibilityBacklight.target(context)
        }
    }

    fun targetsFromResult(backend: Backend, result: EngineResult): List<BrightnessTarget> {
        if (!result.ok) return emptyList()
        return when (backend) {
            Backend.ROOT -> RootBacklight.listTargets().map {
                BrightnessTarget(backend, it.path, RootBacklight.displayName(it), it.max, it.current, it.path)
            }
            Backend.SHIZUKU -> ShizukuBacklight.targets()
            Backend.ADB -> AdbBacklight.targets()
            Backend.ACCESSIBILITY -> AccessibilityBacklight.targets()
        }
    }

    fun read(context: Context, target: BrightnessTarget): EngineResult = when (target.backend) {
        Backend.ROOT -> {
            val r = RootBacklight.read(target.id, target.max)
            EngineResult(r.isSuccess, r.output.toIntOrNull(), r.output)
        }
        Backend.SHIZUKU -> ShizukuBacklight.read(target)
        Backend.ADB -> AdbBacklight.read(target)
        Backend.ACCESSIBILITY -> AccessibilityBacklight.read(context, target)
    }

    fun write(context: Context, target: BrightnessTarget, value: Int): EngineResult {
        if (value !in 0..target.max) return EngineResult(false, message = "亮度超出范围。")
        return when (target.backend) {
            Backend.ROOT -> {
                val r = RootBacklight.write(target.id, target.max, value)
                EngineResult(r.isSuccess, r.output.toIntOrNull(), r.output)
            }
            Backend.SHIZUKU -> ShizukuBacklight.write(target, value)
            Backend.ADB -> AdbBacklight.write(target, value)
            Backend.ACCESSIBILITY -> AccessibilityBacklight.write(context, target, value)
        }
    }
}
