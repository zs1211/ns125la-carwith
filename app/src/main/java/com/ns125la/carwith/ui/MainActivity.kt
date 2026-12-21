package com.ns125la.carwith.ui

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.transition.TransitionManager
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ns125la.carwith.R
import com.ns125la.carwith.config.AppPrefs
import com.ns125la.carwith.config.WifiQrParser
import com.ns125la.carwith.databinding.ActivityMainBinding
import com.ns125la.carwith.databinding.DialogVehicleActionsBinding
import com.ns125la.carwith.display.VirtualDisplayManager
import com.ns125la.carwith.service.CastingForegroundService
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var displayHelper: VirtualDisplayManager

    private var castService: CastingForegroundService? = null
    private var previewSurface: Surface? = null
    private var breathingAnimator: AnimatorSet? = null

    private var downX = 0f
    private var downY = 0f
    private var previewTapDownX = 0f
    private var previewTapDownY = 0f
    private var previewTapIsSingleFinger = false
    private val imeProbeExecutor = Executors.newSingleThreadExecutor()
    private var isResettingFallbackIme = false
    private var lastHandledImeShowSeq: Long = -1L
    private var lastFallbackRecoveryMs: Long = 0L
    private var tapProbeToken: Long = 0L
    private var hasCheckedInitialShizuku = false
    private var activityResumed = false
    private var focusOverlayCount = 0

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        castService?.appendExternalLog("权限结果: $results")
        renderServiceState(castService)
        castService?.startBleAutoPreConnect()
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchWifiQrScanner()
        } else {
            Toast.makeText(this, "需要相机权限才能扫码连接仪表", Toast.LENGTH_LONG).show()
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_RESULT)
            ?: return@registerForActivityResult
        handleScannedWifiAndConnect(raw)
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku 授权成功"
            } else {
                "Shizuku 授权被拒绝"
            }
            castService?.appendExternalLog(msg)
            renderServiceState(castService)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CastingForegroundService.LocalBinder
            val svc = binder.getService()
            castService = svc
            attachServiceListeners(svc)
            svc.setPreviewSurface(previewSurface)
            renderServiceState(svc)
            updatePreviewAspectRatio(svc.currentWidth, svc.currentHeight, animate = false)
            updatePlaceholderVisibility()
            svc.appendExternalLog("主界面已连接前台投屏服务")

            // Auto-launch Amap in portrait mode on cold entry (same as before)
            if (!svc.isVirtualDisplayActive && svc.isShizukuReady()) {
                svc.setOrientation(true)
                svc.launchAmapOnVirtualDisplay()
                updatePlaceholderVisibility()
            }
            updateVirtualDisplayFocusPolicy()
            svc.startBleAutoPreConnect()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            castService = null
        }
    }

    private fun attachServiceListeners(svc: CastingForegroundService) {
        svc.stateListener = { _, _ ->
            runOnUiThread { renderServiceState(castService) }
        }
        svc.errorListener = { msg ->
            runOnUiThread {
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
        svc.bindConflictListener = { port, msg ->
            runOnUiThread {
                showPortConflictDialog(port, msg)
            }
        }
        svc.displaySizeListener = { w, h, portrait ->
            runOnUiThread {
                updatePreviewAspectRatio(w, h)
                updateOrientationButton(portrait)
                updatePlaceholderVisibility()
                updateVirtualDisplayFocusPolicy()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        displayHelper = VirtualDisplayManager(this)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }

        requestNeededPermissions()

        val svcIntent = Intent(this, CastingForegroundService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        setupClicks()
        setupFloatingShadow()
        setupPreviewAndTouch()
        renderServiceState(null)

        checkInitialShizukuAuthorization()
    }

    private fun checkInitialShizukuAuthorization() {
        if (!prefs.hasSeenGuide) {
            startActivity(Intent(this, GuideActivity::class.java))
            return
        }
        if (hasCheckedInitialShizuku) return
        hasCheckedInitialShizuku = true
        if (!displayHelper.isShizukuReady()) {
            val intent = Intent(this, SettingsActivity::class.java).apply {
                putExtra(SettingsActivity.EXTRA_GUIDE_SHIZUKU, true)
            }
            startActivity(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        val svc = castService
        if (svc != null) {
            attachServiceListeners(svc)
            svc.setPreviewSurface(previewSurface)
            updatePreviewAspectRatio(svc.currentWidth, svc.currentHeight, animate = false)
            updateOrientationButton(svc.isPortraitMode)
            updatePlaceholderVisibility()
        }
        renderServiceState(svc)
        if (prefs.hasSeenGuide && !hasCheckedInitialShizuku) {
            checkInitialShizukuAuthorization()
            updateVirtualDisplayFocusPolicy()
            return
        }
        // If user just returned from Settings after granting Shizuku, launch Amap in portrait
        if (svc != null &&
            !svc.isVirtualDisplayActive &&
            svc.isShizukuReady()
        ) {
            svc.setOrientation(true)
            svc.launchAmapOnVirtualDisplay()
        }
        svc?.startBleAutoPreConnect()
        updateVirtualDisplayFocusPolicy()
    }

    override fun onPause() {
        activityResumed = false
        isResettingFallbackIme = false
        tapProbeToken++
        updateVirtualDisplayFocusPolicy()
        super.onPause()
    }

    private fun setupFloatingShadow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val skyShadow = 0xFF1A6FA8.toInt()
            binding.previewCard.outlineAmbientShadowColor = skyShadow
            binding.previewCard.outlineSpotShadowColor = skyShadow
            binding.layoutActionDock.outlineAmbientShadowColor = skyShadow
            binding.layoutActionDock.outlineSpotShadowColor = skyShadow
        }
    }

    private fun setupClicks() {
        binding.layoutConnectionStatus.setOnClickListener {
            showVehicleActionsSheet()
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnToggleCast.setOnClickListener {
            val svc = castService ?: return@setOnClickListener
            if (svc.mirrorMode == CastingForegroundService.MirrorMode.CASTING) {
                svc.pauseCasting()
            } else {
                if (!prefs.hasVehicleConfig) {
                    showVehicleActionsSheet()
                    return@setOnClickListener
                }
                svc.startCasting(prefs.dashboardIp, prefs.ssid, prefs.passphrase)
                if (!svc.isVirtualDisplayActive && svc.isShizukuReady()) {
                    svc.launchAmapOnVirtualDisplay()
                }
            }
        }

        binding.btnToggleOrientation.setOnClickListener {
            val svc = castService ?: return@setOnClickListener
            svc.toggleOrientation()
            updateOrientationButton(svc.isPortraitMode)
        }
    }

    private fun syncVirtualImeBaseline() {
        val svc = castService ?: return
        if (!svc.isVirtualDisplayActive || !svc.isShizukuReady()) return
        runCatching {
            imeProbeExecutor.execute {
                val latest = svc.queryVirtualDisplayImeShowState()?.latestShow ?: return@execute
                runOnUiThread {
                    if (latest.seq > lastHandledImeShowSeq) {
                        lastHandledImeShowSeq = latest.seq
                    }
                }
            }
        }
    }

    /**
     * In DISPLAY_IME_POLICY_FALLBACK_DISPLAY mode, the system IME pops up natively on
     * Display 0 and binds directly to Amap's EditText (no clipboard or proxy). On Android 17,
     * AOSP b/421886264 can leave Amap's InsetsController stuck at requestedVisibleTypes=511
     * after a failed RemoteInsetsControlTarget show, causing subsequent taps to be cancelled
     * immediately at PHASE_CLIENT_REPORT_REQUESTED_VISIBLE_TYPES. When that happens, briefly
     * pulse focus to Display 0 and back to reset Amap's 511 -> 503, then re-tap the same point.
     */
    private fun scheduleFallbackImeRecoveryCheck(tx: Float, ty: Float) {
        val svc = castService ?: return
        if (!activityResumed || !svc.isVirtualDisplayActive || !svc.isShizukuReady()) return
        if (isResettingFallbackIme) return

        val tapElapsedMs = SystemClock.elapsedRealtime()
        val tapUptimeMs = SystemClock.uptimeMillis()
        val token = ++tapProbeToken
        for (delayMs in longArrayOf(280L, 560L)) {
            binding.root.postDelayed({
                if (token != tapProbeToken || !activityResumed || isResettingFallbackIme) {
                    return@postDelayed
                }
                runCatching {
                    imeProbeExecutor.execute {
                        val state = svc.queryVirtualDisplayImeShowState() ?: return@execute
                        runOnUiThread {
                            if (token != tapProbeToken || !activityResumed || isResettingFallbackIme) {
                                return@runOnUiThread
                            }
                            if (state.inputShown) {
                                state.latestShow?.let {
                                    if (it.seq > lastHandledImeShowSeq) {
                                        lastHandledImeShowSeq = it.seq
                                    }
                                }
                                tapProbeToken++
                                return@runOnUiThread
                            }
                            val req = state.latestShow ?: return@runOnUiThread
                            val recentByClock = req.timestampMs == 0L ||
                                (req.timestampMs in (tapElapsedMs - 50L)..(tapElapsedMs + 3000L)) ||
                                (req.timestampMs in (tapUptimeMs - 50L)..(tapUptimeMs + 3000L))
                            if (req.seq > lastHandledImeShowSeq && recentByClock && req.isStuckFailure) {
                                lastHandledImeShowSeq = req.seq
                                tapProbeToken++
                                recoverStuckFallbackIme(tx, ty, req)
                            }
                        }
                    }
                }
            }, delayMs)
        }
    }

    private fun recoverStuckFallbackIme(
        tx: Float,
        ty: Float,
        req: VirtualDisplayManager.VirtualImeShowRequest
    ) {
        val svc = castService ?: return
        if (!activityResumed || !svc.isVirtualDisplayActive || isResettingFallbackIme) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastFallbackRecoveryMs < 1500L) return
        lastFallbackRecoveryMs = now

        Log.i(
            "MainActivity",
            "Recovering stuck fallback IME seq=${req.seq} status=${req.status} phase=${req.phase} tap=(${tx.toInt()},${ty.toInt()})"
        )
        isResettingFallbackIme = true
        updateVirtualDisplayFocusPolicy()
        val mainTaskId = taskId
        runCatching {
            imeProbeExecutor.execute {
                // Step 1: Switch virtual display to HIDE to detach its stuck
                // ImeInsetsSourceProvider.mPendingControlTarget from Display 0's
                // RemoteInsetsControlTarget, then focus MainActivity on Display 0
                // so both Display 0's mImeControlTarget (-> WindowState) and Amap's
                // client InsetsController (511 -> 503) reset cleanly.
                svc.setVirtualDisplayImePolicyHide()
                svc.focusDisplaySync(0, mainTaskId)
            }
        }

        binding.root.postDelayed({
            isResettingFallbackIme = false
            updateVirtualDisplayFocusPolicy()
            if (!activityResumed || !svc.isVirtualDisplayActive) return@postDelayed
            runCatching {
                imeProbeExecutor.execute {
                    // Step 2: Re-enable FALLBACK_DISPLAY and return focus to the
                    // virtual display before re-tapping the search input.
                    svc.setVirtualDisplayImePolicyFallback()
                    svc.focusVirtualDisplaySync()
                }
            }
            binding.root.postDelayed({
                if (!activityResumed || !svc.isVirtualDisplayActive) return@postDelayed
                svc.injectTap(tx, ty)
                binding.root.postDelayed({ syncVirtualImeBaseline() }, 180L)
            }, 120L)
        }, 120L)
    }

    private fun showVehicleActionsSheet() {
        val svc = castService
        val connState = svc?.connectionState ?: CastingForegroundService.ConnectionState.DISCONNECTED
        val isAutoReconnecting = svc?.isAutoReconnecting == true
        val isCastingNav = svc?.mirrorMode == CastingForegroundService.MirrorMode.CASTING
        val hasConfig = prefs.hasVehicleConfig
        val vehicleName = svc?.vehicleDisplayName ?: resolveLocalVehicleName()

        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogVehicleActionsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        holdFocusForOverlay(dialog)

        val dotColorRes = when (connState) {
            CastingForegroundService.ConnectionState.CONNECTED -> R.color.status_green
            CastingForegroundService.ConnectionState.CONNECTING -> R.color.status_amber
            CastingForegroundService.ConnectionState.ERROR -> R.color.brand_red
            CastingForegroundService.ConnectionState.DISCONNECTED ->
                if (!hasConfig) R.color.status_amber else R.color.accent_cyan
        }
        sheetBinding.viewSheetDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColorRes))

        if (!hasConfig) {
            sheetBinding.tvSheetTitle.text = "绑定车机"
            sheetBinding.tvSheetSubtitle.text = "打开仪表投屏/连接界面，扫码即可自动保存并连接，也可前往设置手动填写。"
            sheetBinding.layoutSheetVehicleInfo.visibility = View.GONE

            sheetBinding.btnSheetPrimary.visibility = View.VISIBLE
            sheetBinding.btnSheetPrimary.text = "扫码绑定车机"
            sheetBinding.btnSheetPrimary.setIconResource(R.drawable.ic_qr_scan)
            sheetBinding.btnSheetPrimary.iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
            sheetBinding.btnSheetPrimary.iconPadding = (8 * resources.displayMetrics.density).roundToInt()
            sheetBinding.btnSheetPrimary.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.white))
            sheetBinding.btnSheetPrimary.setOnClickListener {
                dialog.dismiss()
                launchWifiQrScanner()
            }

            sheetBinding.btnSheetSecondary.visibility = View.VISIBLE
            sheetBinding.btnSheetSecondary.text = "手动配置连接"
            sheetBinding.btnSheetSecondary.icon = null
            sheetBinding.btnSheetSecondary.setOnClickListener {
                dialog.dismiss()
                startActivity(Intent(this, SettingsActivity::class.java))
            }

            sheetBinding.btnSheetDanger.visibility = View.GONE
            dialog.show()
            return
        }

        sheetBinding.tvSheetTitle.text = vehicleName
        sheetBinding.layoutSheetVehicleInfo.visibility = View.VISIBLE
        sheetBinding.tvSheetSsid.text = prefs.ssid

        when (connState) {
            CastingForegroundService.ConnectionState.DISCONNECTED,
            CastingForegroundService.ConnectionState.ERROR -> {
                sheetBinding.tvSheetSubtitle.text = if (connState == CastingForegroundService.ConnectionState.ERROR) {
                    "上次连接未成功，请确认车辆已通电，点击下方立即重连或重新扫码。"
                } else {
                    "车辆通电并靠近后会自动连接，也可以现在手动发起连接。"
                }

                sheetBinding.btnSheetPrimary.visibility = View.VISIBLE
                sheetBinding.btnSheetPrimary.icon = null
                sheetBinding.btnSheetPrimary.text = if (connState == CastingForegroundService.ConnectionState.ERROR) {
                    "重新连接"
                } else {
                    "手动连接"
                }
                sheetBinding.btnSheetPrimary.setOnClickListener {
                    dialog.dismiss()
                    svc?.connectDashboard(
                        dashboardIp = prefs.dashboardIp,
                        ssid = prefs.ssid,
                        passphrase = prefs.passphrase,
                        autoStartCast = false
                    )
                    Toast.makeText(this, "正在连接车机…", Toast.LENGTH_SHORT).show()
                }

                sheetBinding.btnSheetSecondary.visibility = View.VISIBLE
                sheetBinding.btnSheetSecondary.text = "扫码更换车机"
                sheetBinding.btnSheetSecondary.setIconResource(R.drawable.ic_qr_scan)
                sheetBinding.btnSheetSecondary.setOnClickListener {
                    dialog.dismiss()
                    launchWifiQrScanner()
                }

                sheetBinding.btnSheetDanger.visibility = View.GONE
            }

            CastingForegroundService.ConnectionState.CONNECTING -> {
                sheetBinding.tvSheetSubtitle.text = when {
                    svc?.isReconnectHeldForCall == true ->
                        "正在通话，已暂停扫描仪表。挂断后会自动重连，导航仍在后台运行。"
                    isAutoReconnecting ->
                        "正在自动重新连接车机，请稍候或取消当前连接。"
                    else ->
                        "正在建立车机无线连接，连上后将自动进入仪表屏保。"
                }

                sheetBinding.btnSheetPrimary.visibility = View.GONE
                sheetBinding.btnSheetSecondary.visibility = View.GONE
                sheetBinding.btnSheetDanger.visibility = View.VISIBLE
                sheetBinding.btnSheetDanger.text = "取消连接"
                sheetBinding.btnSheetDanger.setOnClickListener {
                    dialog.dismiss()
                    svc?.disconnectDashboard()
                }
            }

            CastingForegroundService.ConnectionState.CONNECTED -> {
                sheetBinding.tvSheetSubtitle.text = if (isCastingNav) {
                    "车机已连接，当前正在向仪表投送高德导航。"
                } else {
                    "车机已连接，当前仪表处于纯黑屏保待机状态。"
                }

                sheetBinding.btnSheetPrimary.visibility = View.GONE
                sheetBinding.btnSheetSecondary.visibility = View.VISIBLE
                sheetBinding.btnSheetSecondary.text = "扫码切换车机"
                sheetBinding.btnSheetSecondary.setIconResource(R.drawable.ic_qr_scan)
                sheetBinding.btnSheetSecondary.setOnClickListener {
                    dialog.dismiss()
                    launchWifiQrScanner()
                }

                sheetBinding.btnSheetDanger.visibility = View.VISIBLE
                sheetBinding.btnSheetDanger.text = "断开连接"
                sheetBinding.btnSheetDanger.setOnClickListener {
                    dialog.dismiss()
                    svc?.disconnectDashboard()
                }
            }
        }

        dialog.show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewAndTouch() {
        binding.previewStage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val w = castService?.currentWidth ?: 960
            val h = castService?.currentHeight ?: 1840
            updatePreviewAspectRatio(w, h, animate = false)
        }

        binding.surfacePreview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                previewSurface = holder.surface
                castService?.setPreviewSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                previewSurface = holder.surface
                castService?.setPreviewSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                previewSurface = null
                castService?.setPreviewSurface(null)
            }
        })

        binding.surfacePreview.setOnTouchListener { v, event ->
            val svc = castService ?: return@setOnTouchListener false
            if (!svc.isVirtualDisplayActive) return@setOnTouchListener false
            val vw = v.width.toFloat().coerceAtLeast(1f)
            val vh = v.height.toFloat().coerceAtLeast(1f)

            val tapSlopPx = 28f * resources.displayMetrics.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    previewTapDownX = event.x
                    previewTapDownY = event.y
                    previewTapIsSingleFinger = event.pointerCount == 1
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    previewTapIsSingleFinger = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (previewTapIsSingleFinger &&
                        hypot(event.x - previewTapDownX, event.y - previewTapDownY) > tapSlopPx
                    ) {
                        previewTapIsSingleFinger = false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (previewTapIsSingleFinger &&
                        hypot(event.x - previewTapDownX, event.y - previewTapDownY) <= tapSlopPx
                    ) {
                        val tapTx = ((event.x / vw) * svc.currentWidth).coerceIn(0f, svc.currentWidth.toFloat())
                        val tapTy = ((event.y / vh) * svc.currentHeight).coerceIn(0f, svc.currentHeight.toFloat())
                        scheduleFallbackImeRecoveryCheck(tapTx, tapTy)
                    }
                    previewTapIsSingleFinger = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    previewTapIsSingleFinger = false
                }
            }

            // Prefer real-time multi-touch injection (supports pinch-to-zoom & smooth drag)
            if (svc.injectMotionEvent(event, vw, vh)) {
                return@setOnTouchListener true
            }

            // Fallback to shell tap/swipe when direct binder injection is unavailable
            val tx = ((event.x / vw) * svc.currentWidth).coerceIn(0f, svc.currentWidth.toFloat())
            val ty = ((event.y / vh) * svc.currentHeight).coerceIn(0f, svc.currentHeight.toFloat())
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = tx
                    downY = ty
                }
                MotionEvent.ACTION_UP -> {
                    if (hypot(tx - downX, ty - downY) < 20f) {
                        svc.injectTap(tx, ty)
                    } else {
                        svc.injectSwipe(downX, downY, tx, ty)
                    }
                }
            }
            true
        }
    }

    private fun updatePreviewAspectRatio(videoW: Int, videoH: Int, animate: Boolean = true) {
        val stageW = binding.previewStage.width - binding.previewStage.paddingLeft - binding.previewStage.paddingRight
        val stageH = binding.previewStage.height - binding.previewStage.paddingTop - binding.previewStage.paddingBottom
        if (stageW <= 0 || stageH <= 0 || videoW <= 0 || videoH <= 0) return

        val isPortrait = videoH > videoW
        binding.ridingSceneBg.setShowScooterScene(!isPortrait)
        val density = resources.displayMetrics.density
        val videoRatio = videoW.toFloat() / videoH.toFloat()

        // Unified 16dp content column: Card 2 always matches full stage width (equal to Card 1 & Dock)
        val targetW: Int = stageW
        val targetH: Int = if (isPortrait) {
            castService?.updatePortraitViewportSize(stageW, stageH)
            stageH
        } else {
            (stageW / videoRatio).roundToInt().coerceIn(1, stageH)
        }

        val cardGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        val lp = binding.previewCard.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(targetW, targetH, cardGravity)

        val shadowInset = (14 * density).roundToInt()
        val shadowW = (targetW - shadowInset * 2).coerceAtLeast(1)
        val shadowH = (targetH - (8 * density).roundToInt()).coerceAtLeast(1)
        val shadowLp = binding.viewFloatingShadow.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(shadowW, shadowH, cardGravity)

        if (lp.width != targetW || lp.height != targetH || lp.gravity != cardGravity) {
            if (animate) {
                TransitionManager.beginDelayedTransition(binding.previewStage)
            }
            lp.width = targetW
            lp.height = targetH
            lp.gravity = cardGravity
            binding.previewCard.layoutParams = lp

            shadowLp.width = shadowW
            shadowLp.height = shadowH
            shadowLp.gravity = cardGravity
            binding.viewFloatingShadow.layoutParams = shadowLp
        }

        binding.previewCardWrapper.translationY = 0f
        binding.viewFloatingShadow.translationY = 12 * density

        val dockShiftY = if (isPortrait) 0f else -(stageH - targetH).coerceAtLeast(0).toFloat()
        val targetBgAlpha = if (isPortrait) 0.35f else 1.0f
        if (animate) {
            binding.layoutActionDock.animate().translationY(dockShiftY).setDuration(260L).start()
            binding.ridingSceneBg.animate().alpha(targetBgAlpha).setDuration(260L).start()
        } else {
            binding.layoutActionDock.translationY = dockShiftY
            binding.ridingSceneBg.alpha = targetBgAlpha
        }
    }

    private fun hasAllRequiredPermissions(): Boolean {
        val locGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val nearbyGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return locGranted && nearbyGranted && displayHelper.isShizukuReady()
    }

    private fun startBreathingLight() {
        if (breathingAnimator?.isRunning == true) return
        val sx = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.SCALE_X, 0.85f, 1.45f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        val sy = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.SCALE_Y, 0.85f, 1.45f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        val alpha = ObjectAnimator.ofFloat(binding.viewStatusHalo, View.ALPHA, 0.16f, 0.50f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            duration = 900L
        }
        breathingAnimator = AnimatorSet().apply {
            playTogether(sx, sy, alpha)
            start()
        }
    }

    private fun stopBreathingLight() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        binding.viewStatusHalo.scaleX = 1f
        binding.viewStatusHalo.scaleY = 1f
        binding.viewStatusHalo.alpha = 0.24f
    }

    private fun renderServiceState(svc: CastingForegroundService?) {
        val connState = svc?.connectionState ?: CastingForegroundService.ConnectionState.DISCONNECTED
        val mirrorMode = svc?.mirrorMode ?: CastingForegroundService.MirrorMode.STANDBY
        val isAutoReconnecting = svc?.isAutoReconnecting == true
        val isBleScanning = svc?.isBleScanning == true
        val isBlePreConnecting = svc?.isBlePreConnecting == true
        val isCastingNav = mirrorMode == CastingForegroundService.MirrorMode.CASTING
        val vehicleName = svc?.vehicleDisplayName?.takeIf { prefs.hasVehicleConfig }
            ?: resolveLocalVehicleName()

        val dotColorRes: Int
        val titleText: String
        val subtitleText: String

        when (connState) {
            CastingForegroundService.ConnectionState.CONNECTED -> {
                dotColorRes = R.color.status_green
                titleText = vehicleName
                subtitleText = when {
                    isCastingNav && svc?.isPortraitMode == true -> "已连接 · 仪表屏保中"
                    isCastingNav && svc?.isDashboardStreaming == true -> "已连接 · 正在投屏"
                    isCastingNav -> "已连接 · 等待仪表画面"
                    else -> "已连接 · 仪表屏保中"
                }
                startBreathingLight()
            }
            CastingForegroundService.ConnectionState.CONNECTING -> {
                dotColorRes = R.color.status_amber
                titleText = vehicleName
                subtitleText = when {
                    svc?.isReconnectHeldForCall == true -> "通话中 · 挂断后重连"
                    isAutoReconnecting -> "正在重新连接"
                    else -> "正在连接"
                }
                startBreathingLight()
            }
            CastingForegroundService.ConnectionState.ERROR -> {
                when {
                    isBlePreConnecting -> {
                        dotColorRes = R.color.accent_cyan
                        titleText = vehicleName
                        subtitleText = "已发现附近车辆"
                        startBreathingLight()
                    }
                    isBleScanning -> {
                        dotColorRes = R.color.accent_cyan
                        titleText = vehicleName
                        subtitleText = "通电靠近后自动连接"
                        startBreathingLight()
                    }
                    else -> {
                        dotColorRes = R.color.brand_red
                        titleText = vehicleName
                        subtitleText = "连接失败 · 轻点重试"
                        stopBreathingLight()
                    }
                }
            }
            CastingForegroundService.ConnectionState.DISCONNECTED -> {
                when {
                    !hasAllRequiredPermissions() -> {
                        dotColorRes = R.color.brand_red
                        titleText = "待完成权限授权"
                        subtitleText = "请先在设置中授予必要权限"
                        stopBreathingLight()
                    }
                    !prefs.hasVehicleConfig -> {
                        dotColorRes = R.color.status_amber
                        titleText = "未绑定车机"
                        subtitleText = "轻点扫码绑定或连接"
                        stopBreathingLight()
                    }
                    isBlePreConnecting -> {
                        dotColorRes = R.color.accent_cyan
                        titleText = vehicleName
                        subtitleText = "已发现附近车辆"
                        startBreathingLight()
                    }
                    isBleScanning -> {
                        dotColorRes = R.color.accent_cyan
                        titleText = vehicleName
                        subtitleText = "通电靠近后自动连接"
                        startBreathingLight()
                    }
                    else -> {
                        dotColorRes = R.color.status_amber
                        titleText = vehicleName
                        subtitleText = "未连接 · 轻点连接或扫码"
                        stopBreathingLight()
                    }
                }
            }
        }

        binding.tvConnectionStatus.text = titleText
        binding.tvConnectionSubtitle.text = subtitleText

        val dotColor = ContextCompat.getColor(this, dotColorRes)
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.viewStatusHalo.backgroundTintList = ColorStateList.valueOf(dotColor)

        val white = ContextCompat.getColor(this, R.color.white)
        if (isCastingNav) {
            binding.btnToggleCast.text = if (connState == CastingForegroundService.ConnectionState.CONNECTING) {
                "连接并投屏中…"
            } else {
                "暂停投屏"
            }
            binding.btnToggleCast.setIconResource(R.drawable.ic_cast_stop)
            binding.btnToggleCast.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.brand_red)
            )
            binding.btnToggleCast.setTextColor(white)
            binding.btnToggleCast.iconTint = ColorStateList.valueOf(white)
        } else {
            binding.btnToggleCast.setText(R.string.action_start_cast)
            binding.btnToggleCast.setIconResource(R.drawable.ic_cast_play)
            binding.btnToggleCast.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent_cyan)
            )
            binding.btnToggleCast.setTextColor(white)
            binding.btnToggleCast.iconTint = ColorStateList.valueOf(white)
        }

        binding.ridingSceneBg.setRidingActive(
            connState == CastingForegroundService.ConnectionState.CONNECTED && isCastingNav
        )
        updateOrientationButton(svc?.isPortraitMode ?: true)
        updatePlaceholderVisibility()
        updateVirtualDisplayFocusPolicy()
    }

    private fun updateOrientationButton(isPortrait: Boolean) {
        binding.btnToggleOrientation.text = if (isPortrait) "横屏" else "竖屏"
    }

    private fun showPortConflictDialog(port: Int, message: String) {
        val oemPkg = "com.sundirohonda.app"
        val hasOemApp = runCatching {
            packageManager.getPackageInfo(oemPkg, 0)
            true
        }.getOrDefault(false)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("投屏端口 $port 被占用")
            .setMessage(
                "$message\n\n原因：原厂新大洲本田 App 会在后台常驻占用 10920–10922 端口，仅划掉后台任务可能无法释放，需要点一次「强行停止」。"
            )
            .setNegativeButton("知道了", null)

        if (hasOemApp) {
            builder.setPositiveButton("去强停原厂 App") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$oemPkg")
                        }
                    )
                }.onFailure {
                    Toast.makeText(this, "无法打开原厂 App 详情页，请手动在系统设置中强行停止", Toast.LENGTH_LONG).show()
                }
            }
        }
        holdFocusForOverlay(builder.show())
    }

    private fun updatePlaceholderVisibility() {
        val active = castService?.isVirtualDisplayActive == true
        binding.layoutPreviewPlaceholder.visibility = if (active) View.GONE else View.VISIBLE
        updateVirtualDisplayFocusPolicy()
        if (active) {
            syncVirtualImeBaseline()
        }
    }

    /**
     * While the virtual display is active, MainActivity must not take window focus
     * on display 0; otherwise physical taps on the preview steal top-display focus
     * and IMMS client ownership from Amap on the virtual display.
     */
    private fun updateVirtualDisplayFocusPolicy() {
        val vdActive = castService?.isVirtualDisplayActive == true
        val releaseFocus = activityResumed && vdActive && focusOverlayCount == 0 && !isResettingFallbackIme
        val flag = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (releaseFocus) {
            window.addFlags(flag)
        } else {
            window.clearFlags(flag)
        }
    }

    private fun holdFocusForOverlay(dialog: Dialog, onDismiss: (() -> Unit)? = null) {
        focusOverlayCount += 1
        updateVirtualDisplayFocusPolicy()
        dialog.setOnDismissListener {
            focusOverlayCount = (focusOverlayCount - 1).coerceAtLeast(0)
            updateVirtualDisplayFocusPolicy()
            onDismiss?.invoke()
        }
    }

    private fun launchWifiQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        qrScanLauncher.launch(
            QrScanActivity.createIntent(
                this,
                "请对准仪表 Wi-Fi 二维码，扫完即自动保存并连接"
            )
        )
    }

    private fun resolveLocalVehicleName(): String {
        if (!prefs.hasVehicleConfig) return "未绑定车机"
        val ssid = prefs.ssid
        return when {
            ssid.contains("NWT150", ignoreCase = true) -> "NWT150"
            ssid.contains("NWG150", ignoreCase = true) -> "NWG150"
            ssid.contains("150LA", ignoreCase = true) -> "NS150LA"
            ssid.contains("150GX", ignoreCase = true) -> "NS150GX"
            ssid.contains("LA", ignoreCase = true) -> "NS125LA"
            ssid.isNotBlank() -> ssid.removePrefix("DIRECT-")
            else -> "已绑定车机"
        }
    }

    private fun handleScannedWifiAndConnect(raw: String) {
        val parsed = WifiQrParser.parse(raw)
        if (parsed == null) {
            castService?.appendExternalLog("首页扫码未能识别 Wi-Fi 信息，原始内容: $raw")
            holdFocusForOverlay(
                MaterialAlertDialogBuilder(this)
                    .setTitle("未识别到 Wi-Fi 信息")
                    .setMessage("扫描到的内容：\n$raw\n\n未匹配到标准 Wi-Fi / 车机热点格式。")
                    .setPositiveButton("复制内容") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Scanned QR", raw))
                        Toast.makeText(this, "已复制扫码内容", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            )
            return
        }

        // Persist as the new default dashboard Wi-Fi config for future launches
        prefs.ssid = parsed.ssid
        parsed.passphrase?.let { prefs.passphrase = it }
        parsed.dashboardIp?.let { prefs.dashboardIp = it }

        val svc = castService
        val summary = buildString {
            append("SSID=").append(prefs.ssid)
            if (parsed.passphrase != null) append(", 密码已更新")
            if (parsed.dashboardIp != null) append(", IP=").append(prefs.dashboardIp)
        }
        svc?.appendExternalLog("首页扫码已覆盖默认 Wi-Fi 配置并触发连接: $summary")
        Toast.makeText(this, "已保存并连接：${prefs.ssid}", Toast.LENGTH_LONG).show()

        if (svc != null) {
            if (svc.connectionState == CastingForegroundService.ConnectionState.CONNECTING ||
                svc.connectionState == CastingForegroundService.ConnectionState.CONNECTED
            ) {
                svc.disconnectDashboard()
            }
            svc.connectDashboard(prefs.dashboardIp, prefs.ssid, prefs.passphrase, autoStartCast = false)
            if (!svc.isVirtualDisplayActive && svc.isShizukuReady()) {
                svc.launchAmapOnVirtualDisplay()
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        permLauncher.launch(perms.toTypedArray())
    }

    override fun onDestroy() {
        stopBreathingLight()
        tapProbeToken++
        isResettingFallbackIme = false
        imeProbeExecutor.shutdownNow()
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        val svc = castService
        val shouldStopIdleService = isFinishing && (
            svc == null ||
                svc.connectionState == CastingForegroundService.ConnectionState.DISCONNECTED ||
                svc.connectionState == CastingForegroundService.ConnectionState.ERROR
            )
        svc?.apply {
            setPreviewSurface(null)
            stateListener = null
            errorListener = null
            bindConflictListener = null
            displaySizeListener = null
            if (shouldStopIdleService) {
                shutdownAndStopSelf()
            }
        }
        runCatching { unbindService(serviceConn) }
        if (shouldStopIdleService) {
            runCatching { stopService(Intent(this, CastingForegroundService::class.java)) }
        }
        super.onDestroy()
    }
}
