package com.lumalow.brightness

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.runBlocking
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : android.app.Activity() {
    private companion object {
        const val SHIZUKU_REQUEST_CODE = 2001
    }
    private lateinit var rootStatus: TextView
    private lateinit var rootDetail: TextView
    private lateinit var backendSpinner: Spinner
    private lateinit var nodeSpinner: Spinner
    private lateinit var valueText: TextView
    private lateinit var rangeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var numberInput: EditText
    private lateinit var applyNumberButton: Button
    private lateinit var applyButton: Button
    private lateinit var restoreButton: Button
    private lateinit var refreshButton: Button
    private lateinit var holdSwitch: Switch
    private lateinit var lockRefreshSwitch: Switch
    private lateinit var zeroSwitch: Switch
    private lateinit var logText: TextView
    private lateinit var adbStatus: TextView
    private lateinit var pairPortInput: EditText
    private lateinit var pairCodeInput: EditText
    private lateinit var connectPortInput: EditText
    private lateinit var adbPairButton: Button
    private lateinit var adbConnectButton: Button
    private lateinit var shizukuStatus: TextView
    private lateinit var shizukuOpenButton: Button
    private lateinit var shizukuAuthorizeButton: Button
    private lateinit var accessibilityStatus: TextView
    private lateinit var accessibilityEnableButton: Button
    private lateinit var settingsPermissionButton: Button

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("lumalow", MODE_PRIVATE) }
    private val available = mutableMapOf<Backend, List<BrightnessTarget>>()
    private val details = mutableMapOf<Backend, String>()
    private var nodes = emptyList<BrightnessTarget>()
    private var selected: BrightnessTarget? = null
    private var selectedBackend: Backend? = null
    private var busy = false
    private var pendingProgress = 0
    private var suppressBackend = false
    private var suppressHoldSwitch = false
    private var reboundGeneration = 0
    private var lastAppliedTarget: BrightnessTarget? = null
    private var lastAppliedValue: Int? = null
    private var resumeCount = 0

    private val modeNames = listOf("自动（推荐）", "Root", "Shizuku", "无线调试 ADB", "无障碍 / 系统亮度")
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                appendLog("Shizuku 授权成功。")
                Toast.makeText(this, "Shizuku 授权成功", Toast.LENGTH_SHORT).show()
            } else {
                appendLog("Shizuku 授权被拒绝。")
                Toast.makeText(this, "Shizuku 授权被拒绝", Toast.LENGTH_LONG).show()
            }
            updateShizukuStatus()
            discover()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        bindViews()
        configureInsets()
        bindActions()
        val holdRunning = getSystemService(ActivityManager::class.java)
            .getRunningServices(100).any { it.service.className == BrightnessHoldService::class.java.name }
        val holdPrefs = BrightnessHoldService.state(this)
        holdPrefs.edit().putBoolean(BrightnessHoldService.KEY_HOLD, holdRunning).apply()
        holdSwitch.isChecked = holdRunning
        lockRefreshSwitch.isChecked = holdPrefs.getBoolean(BrightnessHoldService.KEY_LOCK_REFRESH, true)
        backendSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modeNames)
        AdbBacklight.endpoint()?.let { connectPortInput.setText(it.second.toString()) }
        discover()
    }

    override fun onResume() {
        super.onResume()
        resumeCount++
        if (resumeCount > 1) {
            updateAccessibilityStatus()
            updateShizukuStatus()
            if (AccessibilityBacklight.enabled(this) && available[Backend.ACCESSIBILITY].isNullOrEmpty()) discover()
        }
    }

    private fun bindViews() {
        rootStatus = findViewById(R.id.root_status)
        rootDetail = findViewById(R.id.root_detail)
        backendSpinner = findViewById(R.id.backend_spinner)
        nodeSpinner = findViewById(R.id.node_spinner)
        valueText = findViewById(R.id.value_text)
        rangeText = findViewById(R.id.range_text)
        seek = findViewById(R.id.brightness_seek)
        numberInput = findViewById(R.id.brightness_number_input)
        applyNumberButton = findViewById(R.id.apply_number_button)
        applyButton = findViewById(R.id.apply_button)
        restoreButton = findViewById(R.id.restore_button)
        refreshButton = findViewById(R.id.refresh_button)
        holdSwitch = findViewById(R.id.hold_switch)
        lockRefreshSwitch = findViewById(R.id.lock_refresh_switch)
        zeroSwitch = findViewById(R.id.zero_switch)
        logText = findViewById(R.id.log_text)
        adbStatus = findViewById(R.id.adb_status)
        pairPortInput = findViewById(R.id.pair_port_input)
        pairCodeInput = findViewById(R.id.pair_code_input)
        connectPortInput = findViewById(R.id.connect_port_input)
        adbPairButton = findViewById(R.id.adb_pair_button)
        adbConnectButton = findViewById(R.id.adb_connect_button)
        shizukuStatus = findViewById(R.id.shizuku_status)
        shizukuOpenButton = findViewById(R.id.shizuku_open_button)
        shizukuAuthorizeButton = findViewById(R.id.shizuku_authorize_button)
        accessibilityStatus = findViewById(R.id.accessibility_status)
        accessibilityEnableButton = findViewById(R.id.accessibility_enable_button)
        settingsPermissionButton = findViewById(R.id.settings_permission_button)
    }

    private fun configureInsets() {
        if (Build.VERSION.SDK_INT >= 35) {
            val root = findViewById<ScrollView>(R.id.root)
            val left = root.paddingLeft
            val top = root.paddingTop
            val right = root.paddingRight
            val bottom = root.paddingBottom
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(left + bars.left, top + bars.top, right + bars.right, bottom + bars.bottom)
                insets
            }
        }
    }

    private fun bindActions() {
        refreshButton.setOnClickListener { discover() }
        applyButton.setOnClickListener { confirmApply(seekValue()) }
        applyNumberButton.setOnClickListener { applyNumberInput() }
        numberInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyNumberInput()
                true
            } else false
        }
        restoreButton.setOnClickListener { restoreBaseline() }
        backendSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!suppressBackend) applyMode(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        nodeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val target = nodes.getOrNull(position) ?: return
                selected = target
                prefs.edit().putString("selected_${target.backend.name}", target.id).apply()
                configureForNode(target)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                pendingProgress = progress
                updateValueLabel()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                numberInput.clearFocus()
                hideKeyboard(numberInput)
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        zeroSwitch.setOnCheckedChangeListener { _, _ -> selected?.let { configureForNode(it) } }
        lockRefreshSwitch.setOnCheckedChangeListener { _, checked ->
            BrightnessHoldService.state(this).edit()
                .putBoolean(BrightnessHoldService.KEY_LOCK_REFRESH, checked).apply()
            val target = selected
            val applied = lastAppliedTarget
            if (holdSwitch.isChecked && target != null && applied != null &&
                applied.backend == target.backend && applied.id == target.id
            ) {
                lastAppliedValue?.let { startHold(target, it, baseline(target)) }
            } else if (!checked && target != null && RefreshRateLock.supports(target.backend) &&
                BrightnessHoldService.state(this).getBoolean(BrightnessHoldService.KEY_REFRESH_LOCKED, false)
            ) {
                BrightnessHoldService.state(this).edit()
                    .putBoolean(BrightnessHoldService.KEY_REFRESH_LOCKED, false).apply()
                executor.execute { RefreshRateLock.unlock(target.backend) }
            }
        }
        holdSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressHoldSwitch) return@setOnCheckedChangeListener
            if (checked) {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
                val target = selected
                val applied = lastAppliedTarget
                if (target != null && applied != null && applied.backend == target.backend && applied.id == target.id) {
                    lastAppliedValue?.let { startHold(target, it, baseline(target)) }
                }
            } else {
                stopHold()
            }
        }
        adbPairButton.setOnClickListener { pairAdb() }
        adbConnectButton.setOnClickListener { connectAdb() }
        shizukuOpenButton.setOnClickListener { openShizuku() }
        shizukuAuthorizeButton.setOnClickListener { authorizeShizuku() }
        accessibilityEnableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        settingsPermissionButton.setOnClickListener {
            if (!Settings.System.canWrite(this)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
                }.onFailure { Toast.makeText(this, "此设备没有提供修改系统设置页面", Toast.LENGTH_LONG).show() }
            } else {
                Toast.makeText(this, "已获得修改系统设置权限", Toast.LENGTH_SHORT).show()
            }
            updateAccessibilityStatus()
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        val ready = !value && selected != null
        listOf(applyButton, applyNumberButton, restoreButton, refreshButton, adbPairButton, adbConnectButton, shizukuOpenButton, shizukuAuthorizeButton).forEach {
            it.isEnabled = !value
        }
        backendSpinner.isEnabled = !value
        nodeSpinner.isEnabled = ready
        seek.isEnabled = ready
        numberInput.isEnabled = ready
        applyButton.isEnabled = ready
        applyNumberButton.isEnabled = ready
        restoreButton.isEnabled = ready
        applyButton.alpha = if (ready) 1f else 0.55f
        restoreButton.alpha = if (ready) 1f else 0.55f
        pairPortInput.isEnabled = !value
        pairCodeInput.isEnabled = !value
        connectPortInput.isEnabled = !value
    }

    private fun discover() {
        if (busy) return
        setBusy(true)
        rootStatus.text = "正在检测四种控制方式…"
        rootDetail.text = "Root 首次授权时请在管理器中允许；Shizuku 需先启动再授权。"
        executor.execute {
            Backend.entries.forEach { backend ->
                val result = BrightnessEngine.targets(this, backend)
                val found = BrightnessEngine.targetsFromResult(backend, result)
                available[backend] = found
                details[backend] = result.message
            }
            mainHandler.post {
                adbStatus.text = details[Backend.ADB].orEmpty()
                adbStatus.setTextColor(color(R.color.muted))
                shizukuStatus.text = details[Backend.SHIZUKU].orEmpty()
                shizukuStatus.setTextColor(
                    if (available[Backend.SHIZUKU].isNullOrEmpty()) color(R.color.muted) else color(R.color.accent_dark)
                )
                updateAccessibilityStatus()
                val position = prefs.getInt("backend_mode", 0)
                suppressBackend = true
                backendSpinner.setSelection(position, false)
                suppressBackend = false
                applyMode(position)
                setBusy(false)
                appendLog("检测完成：" + Backend.entries.joinToString { "${it.label}=${available[it]?.size ?: 0}节点" })
            }
        }
    }

    private fun applyMode(position: Int) {
        val manual = Backend.entries.getOrNull(position - 1)
        selectedBackend = manual
        prefs.edit().putInt("backend_mode", position).apply()
        val found = if (manual != null) available[manual].orEmpty()
        else Backend.entries.firstNotNullOfOrNull { available[it]?.takeIf { list -> list.isNotEmpty() } }
        if (found.isNullOrEmpty()) {
            nodes = emptyList()
            selected = null
            nodeSpinner.adapter = null
            valueText.text = "—"
            rangeText.text = "当前方式不可用"
            numberInput.setText("")
            numberInput.hint = "输入亮度值"
            numberInput.error = null
            rootStatus.text = if (manual == null) "没有可用的控制方式" else "${manual.label}不可用"
            rootDetail.text = if (manual == null) "请配置下方 Root、Shizuku、ADB 或无障碍方式。"
            else details[manual] ?: "请检查权限配置后重新检测。"
            setBusy(false)
            return
        }
        val backend = found.first().backend
        selectedBackend = backend
        rootStatus.text = "${if (manual == null) "自动选用" else "正在使用"} ${backend.label}"
        rootDetail.text = details[backend] ?: "已就绪"
        showTargets(found)
        setBusy(false)
    }

    private fun showTargets(found: List<BrightnessTarget>) {
        nodes = found
        val saved = prefs.getString("selected_${found.first().backend.name}", null)
        val index = found.indexOfFirst { it.id == saved }.takeIf { it >= 0 } ?: 0
        selected = found[index]
        nodeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            found.map { "${it.label} · ${it.max} 级" }
        )
        nodeSpinner.setSelection(index, false)
        configureForNode(found[index])
    }

    private fun baseline(target: BrightnessTarget): Int {
        val key = "baseline_${target.backend.name}_${target.id}"
        return prefs.getInt(key, -1).takeIf { it in 0..target.max }
            ?: target.current.coerceIn(0, target.max)
    }

    private fun saveBaseline(target: BrightnessTarget) {
        val key = "baseline_${target.backend.name}_${target.id}"
        if (prefs.contains(key)) return
        executor.execute {
            val current = BrightnessEngine.read(this, target)
            if (current.ok && current.value != null && current.value in 0..target.max) {
                prefs.edit().putInt(key, current.value).apply()
            }
        }
    }

    private fun configureForNode(target: BrightnessTarget) {
        val min = if (zeroSwitch.isChecked || !target.nativeScale) 0 else 1
        seek.max = (target.max - min).coerceAtLeast(1)
        val actual = target.current.coerceIn(min, target.max)
        pendingProgress = actual - min
        seek.progress = pendingProgress
        rangeText.text = "可调范围：$min – ${target.max} · 恢复基准 ${baseline(target)}\n" +
            (target.path ?: "Settings.System.SCREEN_BRIGHTNESS")
        numberInput.setText(actual.toString())
        numberInput.hint = "$min – ${target.max}"
        numberInput.error = null
        updateValueLabel()
        saveBaseline(target)
        executor.execute {
            val current = BrightnessEngine.read(this, target)
            mainHandler.post {
                if (selected?.id == target.id && current.ok && current.value != null && !busy) {
                    pendingProgress = (current.value - min).coerceIn(0, seek.max)
                    seek.progress = pendingProgress
                    if (!numberInput.hasFocus()) {
                        numberInput.setText(current.value.coerceIn(min, target.max).toString())
                    }
                    updateValueLabel()
                }
            }
        }
    }

    private fun seekValue(): Int = pendingProgress + if (selected?.nativeScale == false || zeroSwitch.isChecked) 0 else 1

    private fun updateValueLabel() {
        val target = selected ?: return
        val value = seekValue().coerceIn(0, target.max)
        valueText.text = if (target.max >= 100) "$value\n${value * 100 / target.max}%" else "$value / ${target.max}"
        valueText.textSize = if (target.max >= 100) 36f else 32f
        if (!numberInput.hasFocus()) numberInput.setText(value.toString())
    }

    private fun applyNumberInput() {
        val target = selected
        if (target == null || busy) return
        val value = numberInput.text.toString().trim().toIntOrNull()
        val min = if (target.nativeScale && !zeroSwitch.isChecked) 1 else 0
        if (value == null) {
            numberInput.error = "请输入整数亮度值"
            numberInput.requestFocus()
            return
        }
        if (value !in min..target.max) {
            numberInput.error = "请输入 $min 到 ${target.max} 之间的数值"
            numberInput.requestFocus()
            return
        }
        numberInput.error = null
        numberInput.clearFocus()
        hideKeyboard(numberInput)
        pendingProgress = value - min
        seek.progress = pendingProgress
        updateValueLabel()
        confirmApply(value)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun confirmApply(value: Int) {
        val target = selected ?: return
        if (busy) return
        val min = if (target.nativeScale && !zeroSwitch.isChecked) 1 else 0
        val clamped = value.coerceIn(min, target.max)
        val message = if (target.backend == Backend.ACCESSIBILITY &&
            !AccessibilityBacklight.canWriteSettings(this)
        ) {
            "将打开系统“显示”设置并操作亮度滑块。此模式不能绕过厂商的最低亮度，退出该页面后无法保持。是否继续？"
        } else {
            "亮度 $clamped / ${target.max} 可能让屏幕几乎看不清。\n\n应用后会自动监测 12 秒；若系统将亮度改回，会立即开启保持。也可提前打开“保持亮度”。是否继续？"
        }
        if (isLowBrightness(target, clamped) || target.backend == Backend.ACCESSIBILITY) {
            AlertDialog.Builder(this)
                .setTitle(if (target.backend == Backend.ACCESSIBILITY) "确认无障碍调节" else "确认极低亮度")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("继续调节") { _, _ -> applyBrightness(clamped) }
                .show()
        } else applyBrightness(clamped)
    }

    private fun applyBrightness(value: Int) {
        val target = selected ?: return
        reboundGeneration++
        setBusy(true)
        appendLog("正在通过 ${target.backend.label} 写入 $value / ${target.max} …")
        executor.execute {
            if (target.backend == Backend.ACCESSIBILITY && !AccessibilityBacklight.canWriteSettings(this)) {
                AccessibilityBacklight.prepareSlider(this)
            }
            val result = BrightnessEngine.write(this, target, value)
            mainHandler.post {
                setBusy(false)
                val verified = result.ok && result.value != null &&
                    (if (target.backend == Backend.ACCESSIBILITY) kotlin.math.abs(result.value - value) <= 2
                     else result.value == value)
                if (verified) {
                    val base = baseline(target)
                    lastAppliedTarget = target
                    lastAppliedValue = value
                    appendLog("写入成功，读回 ${result.value} / ${target.max}（恢复基准 $base）。")
                    val autoLockLow = lockRefreshSwitch.isChecked &&
                        RefreshRateLock.supports(target.backend) &&
                        isLowBrightness(target, value)
                    if (holdSwitch.isChecked || autoLockLow) {
                        if (!holdSwitch.isChecked) {
                            suppressHoldSwitch = true
                            holdSwitch.isChecked = true
                            suppressHoldSwitch = false
                            appendLog("极低亮度已自动开启保持并锁定最高刷新率，防止静置降频回弹。")
                        }
                        startHold(target, value, base)
                    } else {
                        monitorRebound(target, value)
                    }
                } else {
                    appendLog("写入未通过校验：${result.message}（读回 ${result.value}）。")
                    Toast.makeText(this, "写入失败，请查看下方诊断信息", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun isLowBrightness(target: BrightnessTarget, value: Int): Boolean =
        value <= 1 || value.toLong() * 20 <= target.max.toLong()

    private fun isAtTarget(target: BrightnessTarget, actual: Int, expected: Int): Boolean {
        return if (target.backend == Backend.ACCESSIBILITY) {
            kotlin.math.abs(actual - expected) <= 2
        } else {
            actual == expected
        }
    }

    /** Watches the short window in which OEM display services commonly overwrite direct writes. */
    private fun monitorRebound(target: BrightnessTarget, value: Int) {
        if (target.backend == Backend.ACCESSIBILITY && !AccessibilityBacklight.canWriteSettings(this)) return
        val generation = ++reboundGeneration
        appendLog("已开启 12 秒防回弹监测；若系统改回亮度，将自动开启保持。")
        executor.execute {
            val deadline = SystemClock.elapsedRealtime() + 12_000L
            while (generation == reboundGeneration && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(1_000L)
                if (generation != reboundGeneration) return@execute
                val current = BrightnessEngine.read(this, target)
                val actual = current.value
                if (current.ok && actual != null && !isAtTarget(target, actual, value)) {
                    mainHandler.post {
                        if (generation == reboundGeneration) {
                            suppressHoldSwitch = true
                            holdSwitch.isChecked = true
                            suppressHoldSwitch = false
                            startHold(target, value, baseline(target))
                            appendLog("检测到系统将亮度改回 $actual，已自动开启保持服务并立即回写。")
                            Toast.makeText(this, "检测到亮度回弹，已自动开启保持", Toast.LENGTH_LONG).show()
                        }
                    }
                    return@execute
                }
            }
            mainHandler.post {
                if (generation == reboundGeneration) {
                    appendLog("防回弹监测完成，亮度保持稳定。")
                }
            }
        }
    }

    private fun startHold(target: BrightnessTarget, value: Int, base: Int) {
        reboundGeneration++
        lastAppliedTarget = target
        lastAppliedValue = value
        val intent = Intent(this, BrightnessHoldService::class.java)
            .setAction(BrightnessHoldService.ACTION_APPLY)
            .putExtra(BrightnessHoldService.KEY_BACKEND, target.backend.name)
            .putExtra(BrightnessHoldService.KEY_ID, target.id)
            .putExtra(BrightnessHoldService.KEY_LABEL, target.label)
            .putExtra(BrightnessHoldService.KEY_MAX, target.max)
            .putExtra(BrightnessHoldService.KEY_CURRENT, target.current)
            .putExtra(BrightnessHoldService.KEY_TARGET, value)
            .putExtra(BrightnessHoldService.KEY_BASELINE, base)
            .putExtra(BrightnessHoldService.KEY_LOCK_REFRESH, lockRefreshSwitch.isChecked)
        startForegroundService(intent)
    }

    private fun stopHold() {
        reboundGeneration++
        val holdPrefs = BrightnessHoldService.state(this)
        val wasLocked = holdPrefs.getBoolean(BrightnessHoldService.KEY_REFRESH_LOCKED, false)
        val lockedTarget = BrightnessHoldService.targetFromState(this) ?: selected
        holdPrefs.edit()
            .putBoolean(BrightnessHoldService.KEY_HOLD, false)
            .putBoolean(BrightnessHoldService.KEY_REFRESH_LOCKED, false)
            .apply()
        stopService(Intent(this, BrightnessHoldService::class.java))
        if (wasLocked && lockedTarget != null && RefreshRateLock.supports(lockedTarget.backend)) {
            executor.execute { RefreshRateLock.unlock(lockedTarget.backend) }
        }
    }

    private fun restoreBaseline() {
        val target = selected ?: return
        val value = baseline(target)
        if (busy) return
        AlertDialog.Builder(this)
            .setTitle("恢复默认亮度？")
            .setMessage("将通过 ${target.backend.label} 恢复到 $value / ${target.max}，并停止亮度保持。")
            .setNegativeButton("取消", null)
            .setPositiveButton("恢复") { _, _ ->
                stopHold()
                lastAppliedTarget = null
                lastAppliedValue = null
                setBusy(true)
                executor.execute {
                    if (target.backend == Backend.ACCESSIBILITY && !AccessibilityBacklight.canWriteSettings(this)) {
                        AccessibilityBacklight.prepareSlider(this)
                    }
                    if (RefreshRateLock.supports(target.backend)) RefreshRateLock.unlock(target.backend)
                    val result = BrightnessEngine.write(this, target, value)
                    mainHandler.post {
                        setBusy(false)
                        holdSwitch.isChecked = false
                        if (result.ok) {
                            appendLog("已恢复默认亮度，读回 ${result.value} / ${target.max}。")
                            configureForNode(target)
                        } else appendLog("恢复失败：${result.message}。可尝试通知栏恢复或重启设备。")
                    }
                }
            }
            .show()
    }

    private fun pairAdb() {
        if (busy) return
        val port = pairPortInput.text.toString().toIntOrNull()
        val code = pairCodeInput.text.toString()
        if (port == null || port !in 1..65535 || !code.matches(Regex("[0-9]{6}"))) {
            Toast.makeText(this, "请填写有效的配对端口和 6 位配对码", Toast.LENGTH_LONG).show()
            return
        }
        setBusy(true)
        adbStatus.text = "正在配对，请保持无线调试页面打开…"
        executor.execute {
            try {
                runBlocking { AdbBacklight.pair("127.0.0.1", port, code) }
                mainHandler.post {
                    pairCodeInput.setText("")
                    adbStatus.text = "配对成功，正在查找主连接端口…"
                    appendLog("ADB 配对成功。配对码已清除。")
                }
                val connectPort = runBlocking { AdbBacklight.discoverConnectPort(this@MainActivity) }
                if (connectPort != null) {
                    AdbBacklight.saveEndpoint("127.0.0.1", connectPort)
                    mainHandler.post { connectPortInput.setText(connectPort.toString()) }
                }
                val status = AdbBacklight.status()
                mainHandler.post {
                    adbStatus.text = status.message
                    adbStatus.setTextColor(if (status.ok) color(R.color.accent_dark) else color(R.color.warning))
                    if (!status.ok && connectPort == null) {
                        appendLog("未自动找到连接端口，请手动填写无线调试主页的“IP 地址和端口”。")
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    adbStatus.text = "配对失败：${e.message}"
                    appendLog("ADB 配对失败：${e.message}")
                }
            } finally {
                mainHandler.post {
                    pairCodeInput.setText("")
                    setBusy(false)
                    discover()
                }
            }
        }
    }

    private fun connectAdb() {
        if (busy) return
        val port = connectPortInput.text.toString().toIntOrNull()
        if (port == null || port !in 1..65535) {
            Toast.makeText(this, "请填写有效的连接端口", Toast.LENGTH_LONG).show()
            return
        }
        AdbBacklight.saveEndpoint("127.0.0.1", port)
        setBusy(true)
        adbStatus.text = "正在连接本机无线调试服务…"
        executor.execute {
            val status = AdbBacklight.status()
            mainHandler.post {
                adbStatus.text = status.message
                adbStatus.setTextColor(if (status.ok) color(R.color.accent_dark) else color(R.color.warning))
                appendLog("ADB 连接测试：${status.message}")
                setBusy(false)
                discover()
            }
        }
    }

    private fun authorizeShizuku() {
        try {
            ShizukuBacklight.requestPermission(SHIZUKU_REQUEST_CODE)
        } catch (e: Exception) {
            appendLog("Shizuku 授权失败：${e.message}")
            Toast.makeText(this, e.message ?: "Shizuku 授权失败", Toast.LENGTH_LONG).show()
        }
    }

    private fun openShizuku() {
        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            runCatching { startActivity(launch) }
                .onFailure { Toast.makeText(this, "无法打开 Shizuku", Toast.LENGTH_LONG).show() }
        } else {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/")))
            }.onFailure { Toast.makeText(this, "未安装 Shizuku，且无法打开下载页面", Toast.LENGTH_LONG).show() }
        }
    }

    private fun updateShizukuStatus() {
        val status = ShizukuBacklight.status()
        shizukuStatus.text = status.message
        shizukuStatus.setTextColor(if (status.ok) color(R.color.accent_dark) else color(R.color.muted))
    }

    private fun updateAccessibilityStatus() {
        val enabled = AccessibilityBacklight.enabled(this)
        val canWrite = AccessibilityBacklight.canWriteSettings(this)
        accessibilityStatus.text = when {
            enabled && canWrite -> "无障碍已启用 · 可直接写系统亮度"
            enabled -> "无障碍已启用 · 滑块模式"
            canWrite -> "已授权修改系统设置，但无障碍服务未启用"
            else -> "未启用 · 请授予无障碍权限"
        }
        accessibilityStatus.setTextColor(if (enabled) color(R.color.accent_dark) else color(R.color.muted))
    }

    private fun color(id: Int): Int = resources.getColor(id, theme)

    private fun appendLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logText.text = "$time  $message\n\n${logText.text}".take(4_000)
    }

    @Deprecated("Delivers the platform notification permission result")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            holdSwitch.isChecked = false
            appendLog("未授予通知权限，无法开启“保持亮度”。你可以在系统设置中重新允许。")
        }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
