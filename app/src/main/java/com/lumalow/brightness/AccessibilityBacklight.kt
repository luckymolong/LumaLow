package com.lumalow.brightness

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo

object AccessibilityBacklight {
    @Volatile var service: BrightnessAccessibilityService? = null

    fun enabled(context: Context): Boolean {
        if (service != null) return true
        val expected = ComponentName(context, BrightnessAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any {
            it.equals(expected, true) || it.substringAfter('/') == expected.substringAfter('/')
        }
    }

    fun canWriteSettings(context: Context): Boolean = Settings.System.canWrite(context)

    fun maxValue(): Int {
        val id = android.content.res.Resources.getSystem()
            .getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        return if (id > 0) android.content.res.Resources.getSystem().getInteger(id).coerceIn(1, 65535) else 255
    }

    fun target(context: Context): EngineResult {
        if (!enabled(context)) return EngineResult(false, message = "请先启用“微光”无障碍服务。")
        val value = read(context, null).value ?: 0
        return EngineResult(true, message = if (canWriteSettings(context)) "系统亮度接口可用。" else "无障碍滑块模式已就绪。")
    }

    fun targets(): List<BrightnessTarget> = listOf(
        BrightnessTarget(
            Backend.ACCESSIBILITY, "system_brightness", "系统亮度滑块", maxValue(), 0,
            nativeScale = false
        )
    )

    fun read(context: Context, target: BrightnessTarget?): EngineResult {
        val value = Settings.System.getInt(
            context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1
        )
        return if (value >= 0) EngineResult(true, value, "$value")
        else EngineResult(false, message = "无法读取系统亮度。")
    }

    /** Slider mode never steals focus; the Activity explicitly opens the display page first. */
    fun write(context: Context, target: BrightnessTarget, value: Int, allowOpen: Boolean = false): EngineResult {
        if (value !in 0..target.max) return EngineResult(false, message = "亮度超出范围。")
        if (canWriteSettings(context)) {
            return try {
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                val ok = Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
                val actual = read(context, target).value
                if (ok && actual != null) EngineResult(true, actual, "系统亮度已设置为 $value，读回 $actual。")
                else EngineResult(false, actual, "系统亮度写入被拒绝，实际值 $actual。")
            } catch (e: Exception) {
                EngineResult(false, message = "系统亮度写入失败：${e.message}")
            }
        }

        val accessibility = service
        if (accessibility == null) return EngineResult(false, message = "无障碍服务未运行。")
        if (allowOpen) {
            context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val slider = accessibility.findBrightnessSlider()
            ?: return EngineResult(false, message = "未找到系统亮度滑块。请手动打开“设置 → 显示 → 亮度”后重试。")
        val sliderMax = slider.rangeInfo?.max?.toInt() ?: return EngineResult(false, message = "无法读取亮度滑块范围。")
        val sliderValue = (value.toLong() * sliderMax / target.max).coerceIn(0L, sliderMax.toLong()).toInt()
        val args = Bundle().apply { putLong(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, sliderValue.toLong()) }
        val changed = slider.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
        if (!changed) return EngineResult(false, message = "系统拒绝操作亮度滑块。")
        val deadline = System.currentTimeMillis() + 2_500
        var actual = read(context, target).value
        while ((actual == null || actual !in (value - 2)..(value + 2)) && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
            actual = read(context, target).value
        }
        return if (actual != null && actual in (value - 2)..(value + 2)) {
            EngineResult(true, actual, "无障碍已调节亮度，读回 $actual。")
        } else {
            EngineResult(false, actual, "滑块已操作，但系统亮度读回 $actual；厂商可能限制了最低档位。")
        }
    }

    fun prepareSlider(context: Context) {
        if (service?.findBrightnessSlider() == null) {
            context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val deadline = System.currentTimeMillis() + 4_000
            while (service?.findBrightnessSlider() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
        }
    }
}

class BrightnessAccessibilityService : AccessibilityService() {
    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBacklight.service = this
    }

    override fun onDestroy() {
        AccessibilityBacklight.service = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}

    fun findBrightnessSlider(): AccessibilityNodeInfo? {
        if (windows.isEmpty()) return null
        for (window in windows) {
            val root = window.root ?: continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 600) {
                val node = queue.removeFirst()
                visited++
                if (node.className?.toString() == "android.widget.SeekBar" &&
                    (node.rangeInfo?.max ?: -1f) >= 100f && node.isEnabled
                ) {
                    return node
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
