package com.ns125la.carwith.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ns125la.carwith.R
import com.ns125la.carwith.config.AppPrefs
import com.ns125la.carwith.config.NavApp
import com.ns125la.carwith.config.TestDashboard
import com.ns125la.carwith.databinding.ActivitySettingsBinding
import com.ns125la.carwith.display.VirtualDisplayManager
import com.ns125la.carwith.encoder.LatencyClockBitmapRenderer
import com.ns125la.carwith.net.PortalApiClient
import com.ns125la.carwith.service.CastingForegroundService
import com.ns125la.carwith.service.DashboardNotificationListener
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs
    private lateinit var displayHelper: VirtualDisplayManager

    private var castService: CastingForegroundService? = null
    private var pendingDiagResult: VirtualDisplayManager.ScreenOffDiagResult? = null

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            appendLogLine(line)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        castService?.appendExternalLog("手动申请权限结果: $results")
        updateAllPermissionStates()
        val anyDenied = results.values.any { !it }
        if (anyDenied) {
            Toast.makeText(this, "部分权限未授予，可在系统应用设置中手动开启", Toast.LENGTH_LONG).show()
        } else {
            castService?.startBleAutoPreConnect()
            Toast.makeText(this, "权限已授予", Toast.LENGTH_SHORT).show()
        }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            updateShizukuUi()
            val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku 授权成功"
            } else {
                "Shizuku 授权被拒绝"
            }
            castService?.appendExternalLog(msg)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CastingForegroundService.LocalBinder
            castService = binder.getService().apply {
                binding.tvLog.text = getLogSnapshot().let {
                    if (it.isEmpty()) "暂无日志" else "$it\n"
                }
                scrollLogsToBottom()
                addLogListener(logListener)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            castService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        displayHelper = VirtualDisplayManager(this)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }

        loadSavedConfig()
        updateAllPermissionStates()
        setupClicks()

        val svcIntent = Intent(this, CastingForegroundService::class.java)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        if (intent.getBooleanExtra(EXTRA_GUIDE_SHIZUKU, false) && !displayHelper.isShizukuReady()) {
            binding.root.post {
                if (!isFinishing && !displayHelper.isShizukuReady()) {
                    showShizukuGuideDialog()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadSavedConfig()
        updateAllPermissionStates()
        pendingDiagResult?.let { pending ->
            pendingDiagResult = null
            showScreenOffDiagResultDialog(pending)
        }
    }

    private fun loadSavedConfig() {
        if (prefs.hasVehicleConfig) {
            binding.layoutVehicleInfo.visibility = View.VISIBLE
            binding.tvVehicleEmptyHint.visibility = View.GONE
            binding.tvSsidValue.text = prefs.ssid
            binding.tvPassphraseValue.text = prefs.passphrase.ifBlank { "无密码（P2P 直连）" }
            binding.tvDashboardIpValue.text = prefs.dashboardIp
        } else {
            binding.layoutVehicleInfo.visibility = View.GONE
            binding.tvVehicleEmptyHint.visibility = View.VISIBLE
        }
        binding.swPushWechat.isChecked = prefs.pushWechatNotify
        binding.swPushCall.isChecked = prefs.pushCallNotify
        updateNavAppUi()
        refreshTestDashboardUi()
        refreshRenderScaleUi()
    }

    private fun refreshTestDashboardUi() {
        val chosen = TestDashboard.fromId(prefs.testDashboardId)
        binding.tvTestDashboardValue.text = if (chosen == null) {
            "跟随仪表"
        } else {
            "${chosen.badge} · ${chosen.resolutionText}"
        }
    }

    private fun showTestDashboardPickerDialog() {
        val options = listOf<TestDashboard?>(null) + TestDashboard.entries
        val labels = arrayOf(
            getString(R.string.debug_test_dashboard_follow),
            getString(R.string.debug_test_dashboard_ns125la),
            getString(R.string.debug_test_dashboard_ns150la),
            getString(R.string.debug_test_dashboard_nwg150),
            getString(R.string.debug_test_dashboard_nwt150)
        )
        val current = TestDashboard.fromId(prefs.testDashboardId)
        val checkedIdx = options.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.debug_test_dashboard_title)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options[which]
                val id = chosen?.id.orEmpty()
                if (castService != null) {
                    castService?.setTestDashboard(id)
                } else {
                    prefs.testDashboardId = id
                }
                refreshTestDashboardUi()
                val message = if (chosen == null) {
                    "已恢复跟随仪表上报的分辨率"
                } else {
                    "测试使用：${chosen.label} · ${chosen.resolutionText}"
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshRenderScaleUi() {
        binding.tvRenderScaleValue.text = if (prefs.renderScaleTenths == AppPrefs.RENDER_SCALE_2_5X) {
            "2.5 倍"
        } else {
            "2 倍"
        }
    }

    private fun showRenderScalePickerDialog() {
        val tenthsOptions = intArrayOf(AppPrefs.RENDER_SCALE_2X, AppPrefs.RENDER_SCALE_2_5X)
        val labels = arrayOf(
            getString(R.string.debug_render_scale_2x),
            getString(R.string.debug_render_scale_25x)
        )
        val checkedIdx = if (prefs.renderScaleTenths == AppPrefs.RENDER_SCALE_2_5X) 1 else 0
        AlertDialog.Builder(this)
            .setTitle(R.string.debug_render_scale_title)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val tenths = tenthsOptions[which]
                if (castService != null) {
                    castService?.setRenderScaleTenths(tenths)
                } else {
                    prefs.renderScaleTenths = tenths
                }
                refreshRenderScaleUi()
                val label = if (tenths == AppPrefs.RENDER_SCALE_2_5X) "2.5 倍" else "2 倍"
                Toast.makeText(this, "测试使用：横屏分辨率 $label", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateNavAppUi() {
        val installed = NavApp.installedApps(this)
        if (installed.isEmpty()) {
            binding.tvNavAppValue.text = "未安装支持地图"
            binding.tvNavAppValue.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
        } else {
            val active = NavApp.resolveActive(this, prefs.navAppPackage)
            binding.tvNavAppValue.text = active.displayName
            binding.tvNavAppValue.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        }
    }

    private fun showNavAppPickerDialog() {
        val allApps = NavApp.PRIORITY_ORDER
        val installedSet = NavApp.installedApps(this).toSet()
        val active = NavApp.resolveActive(this, prefs.navAppPackage)
        val labels = allApps.map { app ->
            val tag = if (app in installedSet) "已安装" else "未安装"
            "${app.displayName}（$tag）"
        }.toTypedArray()
        val checkedIdx = allApps.indexOf(active).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("选择导航地图")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = allApps[which]
                if (chosen !in installedSet) {
                    Toast.makeText(this, "手机尚未安装${chosen.displayName}", Toast.LENGTH_SHORT).show()
                    return@setSingleChoiceItems
                }
                if (castService != null) {
                    castService?.setNavApp(chosen)
                } else {
                    prefs.navAppPackage = chosen.packageName
                }
                updateNavAppUi()
                Toast.makeText(this, "已切换导航地图为：${chosen.displayName}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setupClicks() {
        binding.btnBack.setOnClickListener { finish() }

        binding.cardNavApp.setOnClickListener {
            showNavAppPickerDialog()
        }

        binding.btnPermShizuku.setOnClickListener {
            if (displayHelper.isShizukuReady()) {
                castService?.appendExternalLog("Shizuku 已就绪且已授权")
            } else {
                val requested = displayHelper.requestShizukuPermission()
                if (requested) {
                    castService?.appendExternalLog("已请求 Shizuku 授权")
                } else {
                    showShizukuGuideDialog()
                }
            }
            updateShizukuUi()
        }

        binding.btnPermWifi.setOnClickListener {
            val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms += Manifest.permission.NEARBY_WIFI_DEVICES
            }
            permLauncher.launch(perms.toTypedArray())
        }

        binding.btnPermBle.setOnClickListener {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            permLauncher.launch(perms)
        }

        binding.btnPermCamera.setOnClickListener {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA))
        }

        binding.btnPermBattery.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnReopenShizuku.setOnClickListener { openShizukuApp() }
        binding.btnReopenWifi.setOnClickListener { openAppPermissionSettings() }
        binding.btnReopenBle.setOnClickListener { openAppPermissionSettings() }
        binding.btnReopenCamera.setOnClickListener { openAppPermissionSettings() }
        binding.btnReopenBattery.setOnClickListener { openBatterySettings() }

        binding.rowTestDashboard.setOnClickListener {
            showTestDashboardPickerDialog()
        }

        binding.rowRenderScale.setOnClickListener {
            showRenderScalePickerDialog()
        }

        binding.btnResetDisplay.setOnClickListener {
            castService?.resetVirtualDisplay()
            castService?.launchAmapOnVirtualDisplay()
            val navName = NavApp.resolveActive(this, prefs.navAppPackage).displayName
            Toast.makeText(this, "已重置虚拟屏并重新启动$navName", Toast.LENGTH_SHORT).show()
        }

        binding.btnScreenOffDiag.setOnClickListener {
            startScreenOffDiagnostic()
        }

        binding.btnLatencyTest.setOnClickListener {
            startLatencyTestDialog()
        }

        binding.btnProbeDashboard.setOnClickListener {
            val ok = castService?.probeDashboardCapabilities() == true
            if (ok) {
                Toast.makeText(this, "已发送仪表能力探测请求，请查看下方日志输出", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "当前未连接到车机，请先连上车机后再探测", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnOpenGuide.setOnClickListener {
            startActivity(Intent(this, GuideActivity::class.java))
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates()
        }

        binding.btnAbout.setOnClickListener {
            showAboutDialog()
        }

        binding.btnNotifyAccess.setOnClickListener { openNotificationListenerSettings() }
        binding.btnReopenNotifyAccess.setOnClickListener { openNotificationListenerSettings() }

        binding.swPushWechat.setOnCheckedChangeListener { _, isChecked ->
            prefs.pushWechatNotify = isChecked
            castService?.appendExternalLog("微信消息推送开关 -> ${if (isChecked) "开启" else "关闭"}")
        }

        binding.swPushCall.setOnCheckedChangeListener { _, isChecked ->
            prefs.pushCallNotify = isChecked
            castService?.appendExternalLog("来电提醒推送开关 -> ${if (isChecked) "开启" else "关闭"}")
        }

        binding.btnUploadLogs.setOnClickListener {
            promptUploadLogs()
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = castService?.getLogSnapshot().orEmpty()
            if (text.isBlank()) {
                Toast.makeText(this, "暂无可复制的日志", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_logs_label), text))
            Toast.makeText(this, "已复制运行日志", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            castService?.clearLogs()
            binding.tvLog.text = ""
            Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAllPermissionStates() {
        updateShizukuUi()
        updateRuntimePermissionsUi()
        updateBatteryOptUi()
        updateNotifyAccessUi()
    }

    private fun hasPerm(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun updateShizukuUi() {
        val granted = displayHelper.isShizukuReady()
        binding.tvPermShizukuState.visibility = if (granted) View.VISIBLE else View.GONE
        binding.btnReopenShizuku.visibility = if (granted) View.VISIBLE else View.GONE
        binding.btnPermShizuku.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun updateRuntimePermissionsUi() {
        val wifiGranted = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                hasPerm(Manifest.permission.NEARBY_WIFI_DEVICES))
        binding.tvPermWifiState.visibility = if (wifiGranted) View.VISIBLE else View.GONE
        binding.btnReopenWifi.visibility = if (wifiGranted) View.VISIBLE else View.GONE
        binding.btnPermWifi.visibility = if (wifiGranted) View.GONE else View.VISIBLE

        val bleGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        binding.tvPermBleState.visibility = if (bleGranted) View.VISIBLE else View.GONE
        binding.btnReopenBle.visibility = if (bleGranted) View.VISIBLE else View.GONE
        binding.btnPermBle.visibility = if (bleGranted) View.GONE else View.VISIBLE

        val cameraGranted = hasPerm(Manifest.permission.CAMERA)
        binding.tvPermCameraState.visibility = if (cameraGranted) View.VISIBLE else View.GONE
        binding.btnReopenCamera.visibility = if (cameraGranted) View.VISIBLE else View.GONE
        binding.btnPermCamera.visibility = if (cameraGranted) View.GONE else View.VISIBLE
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun updateBatteryOptUi() {
        val granted = isIgnoringBatteryOptimizations()
        binding.tvPermBatteryState.visibility = if (granted) View.VISIBLE else View.GONE
        binding.btnReopenBattery.visibility = if (granted) View.VISIBLE else View.GONE
        binding.btnPermBattery.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun openAppPermissionSettings() {
        val opened = runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(this, "无法打开应用设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openShizukuApp() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        val opened = launch != null && runCatching {
            startActivity(launch)
            true
        }.getOrDefault(false)
        if (!opened) openAppPermissionSettings()
    }

    private fun openBatterySettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            true
        }.getOrDefault(false)
        if (!opened) openAppPermissionSettings()
    }

    private fun openNotificationListenerSettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(this, "无法直接打开系统通知使用权页面，请到系统设置中开启", Toast.LENGTH_LONG).show()
        } else {
            castService?.appendExternalLog("已跳转系统「通知使用权」设置页")
        }
    }

    private fun updateNotifyAccessUi() {
        val granted = DashboardNotificationListener.isNotificationAccessEnabled(this)
        binding.tvNotifyAccessState.visibility = if (granted) View.VISIBLE else View.GONE
        binding.btnNotifyAccess.visibility = if (granted) View.GONE else View.VISIBLE
        binding.btnReopenNotifyAccess.visibility = if (granted) View.VISIBLE else View.GONE
        binding.swPushWechat.isEnabled = granted
        binding.swPushCall.isEnabled = granted
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(this, "已加入电池优化白名单，息屏后台保活已开启", Toast.LENGTH_SHORT).show()
            return
        }
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        val launched = runCatching { startActivity(directIntent); true }.getOrDefault(false)
        if (!launched) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                }
            }
        }
        castService?.appendExternalLog("已请求忽略电池优化（后台保活）")
    }

    private fun getAppVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "0.3.3" }
    }

    private fun checkForUpdates() {
        val currentVersion = getAppVersionName()
        binding.btnCheckUpdate.isEnabled = false
        binding.btnCheckUpdate.text = "检查中…"
        lifecycleScope.launch {
            val result = PortalApiClient.fetchLatestVersion()
            if (isFinishing || isDestroyed) return@launch
            binding.btnCheckUpdate.isEnabled = true
            binding.btnCheckUpdate.text = getString(R.string.action_check_update)

            result.onSuccess { info ->
                if (PortalApiClient.compareVersions(info.versionName, currentVersion) > 0) {
                    val sizeMb = if (info.apkSize > 0) {
                        String.format("%.2f MB", info.apkSize / (1024.0 * 1024.0))
                    } else {
                        ""
                    }
                    val detail = buildString {
                        append("当前版本：v").append(currentVersion)
                        append("\n最新版本：v").append(info.versionName)
                        if (sizeMb.isNotEmpty()) append(" ($sizeMb)")
                        if (info.updatedAt.isNotEmpty()) append("\n更新时间：").append(info.updatedAt)
                        if (info.notes.isNotEmpty()) append("\n\n更新说明：\n").append(info.notes)
                    }
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("发现新版本")
                        .setMessage(detail)
                        .setPositiveButton("立即下载") { _, _ ->
                            runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.apkUrl)))
                            }
                        }
                        .setNegativeButton("稍后再说", null)
                        .show()
                } else {
                    Toast.makeText(
                        this@SettingsActivity,
                        "当前已是最新版本 (v$currentVersion)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                castService?.appendExternalLog("检查更新失败: ${err.message}")
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("检查更新失败")
                    .setMessage("无法连接到更新服务器（${err.message ?: "网络异常"}）。\n\n你也可以直接在浏览器访问下载页。")
                    .setPositiveButton("打开下载页") { _, _ ->
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PortalApiClient.PORTAL_URL)))
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }
    }

    private fun startScreenOffDiagnostic() {
        val svc = castService
        if (svc == null) {
            Toast.makeText(this, "投屏服务尚未就绪，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        if (!svc.isShizukuReady()) {
            showShizukuGuideDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("息屏投屏诊断测试")
            .setMessage(
                "点击「开始测试」后，手机将自动息屏约 4 秒并自动点亮，用于检测息屏后虚拟屏和高德导航是否保持运行。\n\n" +
                    "测试期间请勿触碰屏幕；若手机设有锁屏密码，亮屏后解锁即可查看并一键上报结果。"
            )
            .setPositiveButton("开始测试") { _, _ ->
                binding.btnScreenOffDiag.isEnabled = false
                binding.btnScreenOffDiag.text = "正在执行息屏诊断…"
                svc.runScreenOffDiagnostic { result ->
                    if (isFinishing || isDestroyed) return@runScreenOffDiagnostic
                    binding.btnScreenOffDiag.isEnabled = true
                    binding.btnScreenOffDiag.text = getString(R.string.action_screen_off_diag)
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        showScreenOffDiagResultDialog(result)
                    } else {
                        pendingDiagResult = result
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showScreenOffDiagResultDialog(result: VirtualDisplayManager.ScreenOffDiagResult) {
        val title = if (result.passed) "息屏诊断通过" else "息屏诊断发现异常"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(result.summary)
            .setPositiveButton("一键上报给开发者") { _, _ ->
                val fullPayload = buildString {
                    appendLine(result.fullReport)
                    val appLogs = castService?.getLogSnapshot().orEmpty()
                    if (appLogs.isNotBlank()) {
                        appendLine()
                        appendLine("---------- 应用运行日志 ----------")
                        appendLine(appLogs)
                    }
                }
                uploadLogsNow(
                    logText = fullPayload,
                    note = if (result.passed) "息屏诊断-通过" else "息屏诊断-异常"
                )
            }
            .setNeutralButton("复制报告") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("NS125LA ScreenOff Diag", result.fullReport))
                Toast.makeText(this, "已复制完整诊断报告", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun promptUploadLogs() {
        val logText = castService?.getLogSnapshot().orEmpty()
        if (logText.isBlank()) {
            Toast.makeText(this, "暂无可上报的日志", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "选填：例如 荣耀手机锁屏后断流 / 连不上仪表"
            setSingleLine(false)
            maxLines = 3
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (8 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("一键上报诊断日志")
            .setMessage("将上传当前运行日志及机型信息（不含个人隐私），用于快速定位问题。")
            .setView(container)
            .setPositiveButton("确认上报") { _, _ ->
                uploadLogsNow(logText, input.text?.toString().orEmpty().trim())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun uploadLogsNow(logText: String, note: String) {
        val appVersion = getAppVersionName()
        val device = VirtualDisplayManager.describeDevice()
        binding.btnUploadLogs.isEnabled = false
        binding.btnUploadLogs.text = "上报中…"
        lifecycleScope.launch {
            val result = PortalApiClient.uploadLogs(
                appVersion = appVersion,
                device = device,
                note = note,
                logText = logText
            )
            if (isFinishing || isDestroyed) return@launch
            binding.btnUploadLogs.isEnabled = true
            binding.btnUploadLogs.text = getString(R.string.action_upload_logs)

            result.onSuccess { reportId ->
                castService?.appendExternalLog("日志已上报成功，回执单号: $reportId")
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("上报成功")
                    .setMessage("日志已上传至服务器。\n\n回执单号：$reportId\n\n你可以将单号发给开发者以便快速排查。")
                    .setPositiveButton("复制单号") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_report_label), reportId))
                        Toast.makeText(this@SettingsActivity, "已复制单号：$reportId", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("完成", null)
                    .show()
            }.onFailure { err ->
                castService?.appendExternalLog("日志上报失败: ${err.message}")
                Toast.makeText(
                    this@SettingsActivity,
                    "上报失败：${err.message ?: "请检查网络"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showAboutDialog() {
        val versionName = getAppVersionName()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.about_dialog_title))
            .setMessage(getString(R.string.about_dialog_message, versionName))
            .setPositiveButton("官网与下载") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PortalApiClient.PORTAL_URL)))
                }
            }
            .setNeutralButton("项目 GitHub") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_GITHUB_URL)))
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showShizukuGuideDialog() {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (binderAlive) {
            AlertDialog.Builder(this)
                .setTitle("需要 Shizuku 授权")
                .setMessage(
                    "检测到 Shizuku 服务正在运行，但尚未对本应用授权。\n\n" +
                        "授权后即可在离屏虚拟屏中运行完整版高德地图并支持息屏导航。"
                )
                .setPositiveButton("立即授权") { _, _ ->
                    displayHelper.requestShizukuPermission()
                }
                .setNegativeButton("稍后再说", null)
                .show()
            return
        }

        val shizukuLaunchIntent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        val installed = shizukuLaunchIntent != null
        val message = if (installed) {
            "本应用需要借助 Shizuku 在离屏虚拟屏中运行高德地图（无需 Root）。\n\n" +
                "1. 点击下方「打开 Shizuku」，通过「无线调试」启动服务；\n" +
                "2. 启动成功后返回本页面；\n" +
                "3. 点击「检查 / 授权 Shizuku」并选择始终允许。"
        } else {
            "本应用需要借助 Shizuku 在离屏虚拟屏中运行高德地图（无需 Root）。\n\n" +
                "1. 先下载安装并打开 Shizuku；\n" +
                "2. 按官方教程通过「无线调试」启动服务；\n" +
                "3. 启动后返回本页面点击「检查 / 授权 Shizuku」。"
        }

        AlertDialog.Builder(this)
            .setTitle("请先启动并授权 Shizuku")
            .setMessage(message)
            .setPositiveButton(if (installed) "打开 Shizuku" else "查看安装教程") { _, _ ->
                if (shizukuLaunchIntent != null) {
                    runCatching { startActivity(shizukuLaunchIntent) }
                } else {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_GUIDE_URL)))
                    }
                }
            }
            .setNegativeButton("我知道了", null)
            .show()
    }

    private fun appendLogLine(line: String) {
        if (binding.tvLog.text == "暂无日志") {
            binding.tvLog.text = ""
        }
        binding.tvLog.append("$line\n")
        scrollLogsToBottom()
    }

    private fun scrollLogsToBottom() {
        binding.scrollLogs.post {
            binding.scrollLogs.scrollTo(0, binding.tvLog.bottom)
        }
    }

    private var latencyDialog: AlertDialog? = null
    private var latencyTickHandler: Handler? = null
    private var latencyTickRunnable: Runnable? = null

    private fun startLatencyTestDialog() {
        val svc = castService
        if (svc == null) {
            Toast.makeText(this, "投屏服务尚未就绪，请稍后重试", Toast.LENGTH_SHORT).show()
            return
        }
        if (svc.connectionState == CastingForegroundService.ConnectionState.DISCONNECTED &&
            !prefs.hasVehicleConfig
        ) {
            Toast.makeText(this, "尚未绑定车机，请先在首页扫码连接仪表", Toast.LENGTH_LONG).show()
            return
        }

        svc.startLatencyTest()

        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, (12 * dp).toInt())
            setBackgroundColor(Color.BLACK)
        }

        val tvStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
        }
        val tvClock = TextView(this).apply {
            textSize = 36f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, (14 * dp).toInt(), 0, (14 * dp).toInt())
            text = LatencyClockBitmapRenderer.formatTimestamp()
        }
        val tvHint = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            text = "将手机屏幕与摩托车仪表同框拍照\n手机时间减去仪表时间即为实际端到端延迟\n（每 5 秒自动记录流控与延迟日志，方便上报分析）"
        }

        container.addView(tvStatus)
        container.addView(tvClock)
        container.addView(tvHint)

        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                tvClock.text = LatencyClockBitmapRenderer.formatTimestamp()
                val curSvc = castService
                tvStatus.text = when {
                    curSvc == null -> "服务未连接"
                    curSvc.isDashboardStreaming -> "● 正在向仪表实时投送毫秒时钟"
                    curSvc.connectionState == CastingForegroundService.ConnectionState.CONNECTED ->
                        "● 已连接车机，等待仪表进入投屏画面…"
                    curSvc.connectionState == CastingForegroundService.ConnectionState.CONNECTING ->
                        "● 正在自动连接车机…"
                    else -> "● 未连接车机，请先打开仪表投屏页"
                }
                handler.postDelayed(this, 16L)
            }
        }
        latencyTickHandler = handler
        latencyTickRunnable = tick
        handler.post(tick)

        latencyDialog?.dismiss()
        latencyDialog = AlertDialog.Builder(this)
            .setTitle("投屏延迟测试（手机本机时钟）")
            .setView(container)
            .setCancelable(true)
            .setPositiveButton("停止测试") { d, _ -> d.dismiss() }
            .setOnDismissListener {
                stopLatencyTestUi()
            }
            .show()
    }

    private fun stopLatencyTestUi() {
        latencyTickRunnable?.let { latencyTickHandler?.removeCallbacks(it) }
        latencyTickRunnable = null
        latencyTickHandler = null
        latencyDialog = null
        castService?.stopLatencyTest()
    }

    override fun onDestroy() {
        stopLatencyTestUi()
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        castService?.removeLogListener(logListener)
        runCatching { unbindService(serviceConn) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_GUIDE_SHIZUKU = "extra_guide_shizuku"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_GUIDE_URL = "https://ns125la.cloud/"
        private const val PROJECT_GITHUB_URL = "https://github.com/zs1211/ns125la-carwith"
    }
}
