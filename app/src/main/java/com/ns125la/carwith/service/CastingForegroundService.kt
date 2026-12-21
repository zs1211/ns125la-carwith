package com.ns125la.carwith.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.ns125la.carwith.R
import com.ns125la.carwith.config.AppPrefs
import com.ns125la.carwith.config.NavApp
import com.ns125la.carwith.config.TestDashboard
import com.ns125la.carwith.display.VirtualDisplayManager
import com.ns125la.carwith.encoder.BannerBitmapRenderer
import com.ns125la.carwith.encoder.BottomBandBitmapRenderer
import com.ns125la.carwith.encoder.GlSurfaceScaler
import com.ns125la.carwith.encoder.H264SurfaceEncoder
import com.ns125la.carwith.encoder.LatencyClockBitmapRenderer
import com.ns125la.carwith.encoder.StandbyBitmapRenderer
import com.ns125la.carwith.network.DashboardBleManager
import com.ns125la.carwith.network.P2pConnectionManager
import com.ns125la.carwith.protocol.CarbitServer
import com.ns125la.carwith.ui.MainActivity
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CastingForegroundService : Service() {

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    enum class MirrorMode {
        STANDBY,
        CASTING
    }

    inner class LocalBinder : Binder() {
        fun getService(): CastingForegroundService = this@CastingForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var p2pManager: P2pConnectionManager
    private lateinit var bleManager: DashboardBleManager
    private lateinit var displayManager: VirtualDisplayManager
    private lateinit var appPrefs: AppPrefs
    private lateinit var locationProvider: DashboardLocationProvider
    private var locationForeground = false
    private var surfaceScaler: GlSurfaceScaler? = null
    private var previewSurface: Surface? = null
    private var encoder: H264SurfaceEncoder? = null
    private var server: CarbitServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var virtualDisplayKeepAliveJob: Job? = null
    private var standbyAnimJob: Job? = null
    private var latencyTestJob: Job? = null

    @Volatile
    var isLatencyTestActive: Boolean = false
        private set

    private val logLock = Any()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var persistentLogger: PersistentLogger? = null

    private val logListeners = mutableSetOf<(String) -> Unit>()
    var stateListener: ((ConnectionState, MirrorMode) -> Unit)? = null
    var errorListener: ((String) -> Unit)? = null
    var bindConflictListener: ((port: Int, message: String) -> Unit)? = null
    var displaySizeListener: ((width: Int, height: Int, isPortrait: Boolean) -> Unit)? = null

    @Volatile
    private var preConnecting = false

    @Volatile
    private var isShuttingDown = false

    /** True while the dashboard connection should stay alive / auto-recover if dropped. */
    @Volatile
    private var keepConnectionAlive = false

    /** True when the user explicitly tapped "Pause Cast" while staying connected. */
    @Volatile
    private var userPausedCast = false

    @Volatile
    private var autoReconnecting = false

    @Volatile
    private var reconnectHeldForCall = false

    @Volatile
    var isDashboardStreaming: Boolean = false
        private set

    private var reconnectJob: Job? = null
    private var linkWatchJob: Job? = null
    private var controlLostJob: Job? = null
    private var boundHost: String? = null
    private var linkMissStreak = 0
    private val peerSeen = AtomicBoolean(false)
    @Volatile
    private var dashboardHuName: String = ""
    @Volatile
    private var dashboardChannel: String = ""

    val isAutoReconnecting: Boolean
        get() = autoReconnecting

    val isReconnectHeldForCall: Boolean
        get() = reconnectHeldForCall

    val isBleScanning: Boolean
        get() = ::bleManager.isInitialized && bleManager.isScanning()

    val isBlePreConnecting: Boolean
        get() = preConnecting

    val vehicleDisplayName: String
        get() = resolveVehicleBadgeLabel()

    val isStandbyCasting: Boolean
        get() = connectionState == ConnectionState.CONNECTED &&
            isDashboardStreaming &&
            (mirrorMode == MirrorMode.STANDBY || isPortraitMode)

    @Volatile
    var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set

    @Volatile
    var mirrorMode: MirrorMode = MirrorMode.STANDBY
        private set

    // Base landscape size used for the virtual display and encoder.
    // negotiated* keeps the dashboard's reported size so a test model can be cleared.
    private var negotiatedLandscapeWidth: Int = 800
    private var negotiatedLandscapeHeight: Int = 480
    private var baseLandscapeWidth: Int = 800
    private var baseLandscapeHeight: Int = 480
    private var currentFps: Int = 30
    private var currentBitRate: Int = 3_000_000

    var isPortraitMode: Boolean = true
        private set

    var currentWidth: Int = PORTRAIT_WIDTH
        private set

    var currentHeight: Int = PORTRAIT_HEIGHT
        private set

    val isVirtualDisplayActive: Boolean
        get() = displayManager.displayId > 0

    override fun onCreate() {
        super.onCreate()
        persistentLogger = PersistentLogger(this).also { logger ->
            val recent = logger.readRecentLines(MAX_LOG_LINES)
            synchronized(logLock) {
                logBuffer.clear()
                recent.forEach { logBuffer.addLast(it) }
            }
        }
        appPrefs = AppPrefs(this)
        initEstimatedPortraitSize()
        p2pManager = P2pConnectionManager(this, ::emitLog)
        bleManager = DashboardBleManager(this, ::emitLog)
        displayManager = VirtualDisplayManager(this).apply { onLog = ::emitLog }
        locationProvider = DashboardLocationProvider(this, ::emitLog)
        createNotificationChannel()
        enterForeground(notificationTextFor(connectionState, mirrorMode))
        ensureDashboardLocation()
        DashboardNotificationListener.NotificationBridge.register { payload ->
            // Only overlay & forward real notifications while actively casting navigation to the dashboard
            if (connectionState != ConnectionState.CONNECTED || mirrorMode != MirrorMode.CASTING || !isDashboardStreaming) {
                return@register
            }
            val isCall = payload.appName.contains("来电") || payload.appName.contains("通话")
            val hhmm = payload.dateTime.takeLast(8).take(5)
            showBannerOnStream(
                appName = payload.appName,
                title = payload.title,
                content = payload.content,
                timeText = hhmm,
                isCall = isCall,
                iconPngBytes = payload.iconPngBytes,
                durationMs = if (isCall) 8_000L else 5_500L
            )
            server?.sendPhoneNotification(
                appName = payload.appName,
                title = payload.title,
                content = payload.content,
                dateTime = payload.dateTime,
                iconPngBytes = payload.iconPngBytes
            )
        }
        restoreTestDashboardSize()
        emitLog("--- 服务启动 (日志目录: ${getLogDirectoryPath()}) ---")
        emitLog("系统: ${VirtualDisplayManager.describeDevice()}")
        activeTestDashboard()?.let {
            emitLog("测试车型 ${it.label} · ${it.resolutionText}（测试使用）")
        }
        if (appPrefs.renderScaleTenths == AppPrefs.RENDER_SCALE_2_5X) {
            emitLog("横屏分辨率倍数 2.5x（测试使用）")
        }
        ensureLinkWatch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isShuttingDown = false
        enterForeground(notificationTextFor(connectionState, mirrorMode))
        ensureDashboardLocation()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun addLogListener(listener: (String) -> Unit) {
        synchronized(logLock) {
            logListeners.add(listener)
        }
    }

    fun removeLogListener(listener: (String) -> Unit) {
        synchronized(logLock) {
            logListeners.remove(listener)
        }
    }

    fun getLogSnapshot(): String {
        synchronized(logLock) {
            return logBuffer.joinToString("\n")
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
        }
        persistentLogger?.clearTodayLog()
    }

    fun getLogDirectoryPath(): String {
        return persistentLogger?.logDirectoryPath ?: ""
    }

    fun probeDashboardCapabilities(): Boolean {
        val ok = server?.probeDashboardCapabilities() ?: false
        if (!ok) {
            emitLog("探测仪表能力失败：当前未与车机建立 10922 连接")
        }
        return ok
    }

    fun sendTestNotification(): Boolean {
        val now = Date()
        val dateTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(now)
        val iconPng = runCatching {
            val drawable = runCatching { packageManager.getApplicationIcon("com.tencent.mm") }
                .getOrElse { applicationInfo.loadIcon(packageManager) }
            val bmp = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, 48, 48)
            drawable.draw(canvas)
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, baos)
            baos.toByteArray()
        }.getOrNull()

        val shownOnStream = showBannerOnStream(
            appName = "微信",
            title = "测试联系人",
            content = "这是一条叠加在仪表投屏画面顶部的测试消息",
            timeText = hhmm,
            isCall = false,
            iconPngBytes = iconPng,
            durationMs = 5_500L
        )
        val sentPxc = server?.sendPhoneNotification(
            appName = "微信",
            title = "测试联系人",
            content = "这是一条叠加在仪表投屏画面顶部的测试消息",
            dateTime = dateTime,
            iconPngBytes = iconPng,
            force = true
        ) ?: false
        emitLog("触发测试横幅: 投屏叠加=$shownOnStream, PXC=$sentPxc")
        return shownOnStream || sentPxc
    }

    private fun showBannerOnStream(
        appName: String,
        title: String,
        content: String,
        timeText: String,
        isCall: Boolean,
        iconPngBytes: ByteArray?,
        durationMs: Long
    ): Boolean {
        val scaler = surfaceScaler ?: return false
        return runCatching {
            val bmp = BannerBitmapRenderer.render(
                appName = appName,
                title = title,
                content = content,
                timeText = timeText,
                isCall = isCall,
                iconPngBytes = iconPngBytes
            )
            scaler.showNotificationBanner(bmp, durationMs)
            emitLog("已在投屏画面叠加悬浮横幅 [$appName] $title: ${content.take(36)}")
            true
        }.getOrDefault(false)
    }

    fun appendExternalLog(msg: String) {
        emitLog(msg)
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        surfaceScaler?.setPreviewSurface(surface)
    }

    fun startBleAutoPreConnect() {
        if (!appPrefs.autoPreConnect || !appPrefs.hasVehicleConfig) {
            bleManager.stopScanning()
            stateListener?.invoke(connectionState, mirrorMode)
            return
        }
        if (connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.CONNECTING) {
            return
        }
        bleManager.startScanning(targetSsidHint = appPrefs.ssid) { detected ->
            serviceScope.launch {
                if (!appPrefs.autoPreConnect) return@launch
                if (connectionState == ConnectionState.DISCONNECTED || connectionState == ConnectionState.ERROR) {
                    emitLog("BLE 感应到仪表 [${detected.name}]，触发后台静默连接...")
                    preConnectDashboard(
                        dashboardIp = appPrefs.dashboardIp,
                        ssid = appPrefs.ssid
                    )
                }
            }
        }
        stateListener?.invoke(connectionState, mirrorMode)
    }

    fun stopBleAutoPreConnect() {
        bleManager.stopScanning()
        stateListener?.invoke(connectionState, mirrorMode)
    }

    /**
     * Silently connects Wi-Fi Direct P2P + 10930/10922 handshake and defaults the dashboard
     * to the animated standby screen without starting Amap casting.
     */
    fun preConnectDashboard(
        dashboardIp: String = appPrefs.dashboardIp,
        ssid: String = appPrefs.ssid
    ) {
        if (preConnecting || connectionState == ConnectionState.CONNECTING ||
            connectionState == ConnectionState.CONNECTED
        ) {
            return
        }
        preConnecting = true
        stateListener?.invoke(connectionState, mirrorMode)

        val existingAddr = p2pManager.findLocalP2pAddress()
        if (existingAddr != null) {
            preConnecting = false
            stateListener?.invoke(connectionState, mirrorMode)
            emitLog("预连：检测到已有 p2p 网卡 IP (${existingAddr.hostAddress})，直接建立协议通道")
            val targetIp = resolveTargetDashboardIp(dashboardIp, existingAddr, null)
            val p2pNet = p2pManager.findOutboundNetwork(existingAddr, targetIp)
            startServerAndEncoder(existingAddr, targetIp, p2pNet, isPreConnect = true)
            return
        }

        if (!appPrefs.preferWifiP2p || !p2pManager.hasP2pPermission()) {
            preConnecting = false
            stateListener?.invoke(connectionState, mirrorMode)
            emitLog("预连：未启用原生 P2P 或缺少附近 Wi-Fi 权限，等待手动点击连接或投屏")
            return
        }

        p2pManager.connectViaWifiP2p(
            ssidHint = ssid,
            timeoutMs = 10_000L,
            onConnected = { network, localAddr, gwIp ->
                preConnecting = false
                val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                serviceScope.launch {
                    stateListener?.invoke(connectionState, mirrorMode)
                    if (connectionState == ConnectionState.DISCONNECTED || connectionState == ConnectionState.ERROR) {
                        bleManager.stopScanning()
                        startServerAndEncoder(localAddr, targetIp, network, isPreConnect = true)
                    }
                }
            },
            onFailed = { reason ->
                preConnecting = false
                emitLog("后台静默预连未完成（不影响手动连接）: $reason")
                serviceScope.launch {
                    stateListener?.invoke(connectionState, mirrorMode)
                }
            }
        )
    }

    private fun resolveTargetDashboardIp(
        configuredIp: String,
        localAddr: InetAddress,
        detectedGwIp: String?
    ): String {
        val resolved = P2pConnectionManager.resolveDashboardIp(configuredIp, localAddr, detectedGwIp)
        if (configuredIp.isNotBlank() && resolved != configuredIp.trim()) {
            emitLog("自动适配车机网关 IP: $resolved（原配置 ${configuredIp.trim()} 与本机 ${localAddr.hostAddress} 不在同网段）")
        }
        return resolved
    }

    /**
     * Connects to the dashboard. When [autoStartCast] is false, the dashboard enters the animated
     * standby screen once connected. When true, it immediately streams Amap navigation.
     */
    fun connectDashboard(
        dashboardIp: String = appPrefs.dashboardIp,
        ssid: String = appPrefs.ssid,
        passphrase: String = appPrefs.passphrase,
        autoStartCast: Boolean = false
    ) {
        if (connectionState == ConnectionState.CONNECTED && server != null) {
            if (autoStartCast) {
                startCasting(dashboardIp, ssid, passphrase)
            }
            return
        }
        // A tap during auto-reconnect used to cancel the only in-flight attempt and then
        // return because the state was still CONNECTING, leaving nothing driving the link.
        if (autoReconnecting && connectionState == ConnectionState.CONNECTING) {
            keepConnectionAlive = true
            if (autoStartCast) {
                userPausedCast = false
                mirrorMode = MirrorMode.CASTING
                emitLog("自动重连进行中，连上后直接进入投屏")
            }
            updateState(ConnectionState.CONNECTING, mirrorMode)
            return
        }
        cancelAutoReconnect()
        keepConnectionAlive = true
        bleManager.stopScanning()
        preConnecting = false
        if (autoStartCast) {
            userPausedCast = false
            mirrorMode = MirrorMode.CASTING
        } else {
            userPausedCast = false
            mirrorMode = MirrorMode.STANDBY
        }
        if (connectionState == ConnectionState.CONNECTING) {
            updateState(ConnectionState.CONNECTING, mirrorMode)
            return
        }

        acquireWakeLock()
        updateState(ConnectionState.CONNECTING, mirrorMode)

        val existingAddr = p2pManager.findLocalP2pAddress()
        if (existingAddr != null) {
            val targetIp = resolveTargetDashboardIp(dashboardIp, existingAddr, null)
            val p2pNet = p2pManager.findOutboundNetwork(existingAddr, targetIp)
            startServerAndEncoder(existingAddr, targetIp, p2pNet, isPreConnect = !autoStartCast)
            return
        }

        val fallbackToDirectAp: () -> Unit = {
            if (ssid.isNotBlank() && passphrase.isNotBlank()) {
                p2pManager.connectToDirectAp(
                    ssid = ssid,
                    passphrase = passphrase,
                    onConnected = { network, localAddr, gwIp ->
                        val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                        serviceScope.launch {
                            if (connectionState == ConnectionState.CONNECTING || connectionState == ConnectionState.CONNECTED) {
                                startServerAndEncoder(localAddr, targetIp, network, isPreConnect = !autoStartCast)
                            }
                        }
                    },
                    onFailed = { err ->
                        emitLog(err)
                        serviceScope.launch {
                            if (connectionState != ConnectionState.DISCONNECTED) {
                                failConnectionWithNotice("未连接到车机热点，可手动重试")
                            }
                        }
                    }
                )
            } else {
                emitLog("未检测到 p2p 网卡 IP 且未填写热点 SSID，回退监听 0.0.0.0")
                startServerAndEncoder(
                    InetAddress.getByName("0.0.0.0"),
                    dashboardIp,
                    null,
                    isPreConnect = !autoStartCast
                )
            }
        }

        val isSoftApOnlySsid = ssid.isNotBlank() &&
            passphrase.isNotBlank() &&
            !ssid.startsWith("DIRECT-", ignoreCase = true)

        if (!isSoftApOnlySsid && appPrefs.preferWifiP2p && p2pManager.hasP2pPermission()) {
            p2pManager.connectViaWifiP2p(
                ssidHint = ssid,
                timeoutMs = 6_000L,
                onConnected = { network, localAddr, gwIp ->
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    serviceScope.launch {
                        if (connectionState == ConnectionState.CONNECTING || connectionState == ConnectionState.CONNECTED) {
                            startServerAndEncoder(localAddr, targetIp, network, isPreConnect = !autoStartCast)
                        }
                    }
                },
                onFailed = { p2pErr ->
                    emitLog("原生 P2P 未连通 ($p2pErr)，自动切换至车机热点直连...")
                    serviceScope.launch {
                        if (connectionState == ConnectionState.CONNECTING) {
                            fallbackToDirectAp()
                        }
                    }
                }
            )
            return
        }

        fallbackToDirectAp()
    }

    /**
     * Starts casting Amap navigation to the dashboard. If not yet connected, automatically
     * connects first and begins streaming Amap as soon as the dashboard channel is ready.
     */
    fun startCasting(
        dashboardIp: String = appPrefs.dashboardIp,
        ssid: String = appPrefs.ssid,
        passphrase: String = appPrefs.passphrase
    ) {
        userPausedCast = false
        mirrorMode = MirrorMode.CASTING

        if (connectionState == ConnectionState.CONNECTED && server != null) {
            keepConnectionAlive = true
            acquireWakeLock()
            stopStandbyAnimation()
            if (isPortraitMode) {
                setOrientation(false)
            } else if (encoder == null) {
                val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, false)
                reconfigureEncoderAndDisplay(w, h, currentFps, currentBitRate, keepDisplay = true)
            }
            requestImmediateKeyFrame()
            emitLog("已切换至高德导航投屏")
            updateState(ConnectionState.CONNECTED, MirrorMode.CASTING)
            return
        }

        connectDashboard(dashboardIp, ssid, passphrase, autoStartCast = true)
    }

    /**
     * Pauses Amap casting and switches the dashboard to the animated standby screen without
     * disconnecting the P2P/Carbit link.
     */
    fun pauseCasting() {
        userPausedCast = true
        mirrorMode = MirrorMode.STANDBY
        if (connectionState == ConnectionState.CONNECTED && isDashboardStreaming) {
            enableStandbyStream(pausedByUser = true, isPortraitOp = isPortraitMode)
            emitLog("已暂停导航投屏，车机切换至动态屏保（保持连接）")
        } else {
            emitLog("已暂停投屏")
        }
        updateState(connectionState, MirrorMode.STANDBY)
    }

    private fun failConnectionWithNotice(message: String) {
        stopStandbyAnimation()
        keepConnectionAlive = false
        isDashboardStreaming = false
        mirrorMode = MirrorMode.STANDBY
        server?.stop()
        server = null
        p2pManager.disconnectDirectAp()
        releaseWakeLock()
        updateState(ConnectionState.ERROR, MirrorMode.STANDBY)
        errorListener?.invoke(message)
        startBleAutoPreConnect()
    }

    private fun outboundBindLog(localAddr: InetAddress, network: android.net.Network?): String {
        return when {
            network != null -> "10930 绑定仪表网络 ${localAddr.hostAddress}"
            localAddr.isAnyLocalAddress -> "10930 无仪表网卡地址，不绑定网络"
            else -> "10930 未找到持有 ${localAddr.hostAddress} 的网络，按路由发送"
        }
    }

    private fun startServerAndEncoder(
        localAddr: InetAddress,
        dashboardIp: String,
        p2pNet: android.net.Network?,
        isPreConnect: Boolean = false
    ) {
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        if (displayManager.displayId <= 0) {
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        }

        ensureDashboardLocation()
        server?.stop()
        val peerConnectedLogged = AtomicBoolean(false)
        var builtServer: CarbitServer? = null
        val newServer = CarbitServer(
            scope = serviceScope,
            onNegotiatedSize = { width, height, fps, bitRate ->
                serviceScope.launch {
                    negotiatedLandscapeWidth = maxOf(width, height)
                    negotiatedLandscapeHeight = minOf(width, height)
                    currentFps = fps
                    currentBitRate = bitRate
                    val test = activeTestDashboard()
                    if (test != null) {
                        emitLog(
                            "仪表上报 ${width}x${height}，测试车型 ${test.label} · ${test.resolutionText} 保持不变（测试使用）"
                        )
                        return@launch
                    }
                    baseLandscapeWidth = negotiatedLandscapeWidth
                    baseLandscapeHeight = negotiatedLandscapeHeight
                    val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
                    reconfigureEncoderAndDisplay(w, h, fps, bitRate, keepDisplay = true)
                }
            },
            onDashboardInfo = { huName, channel ->
                val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
                val insetBefore = resolveDashboardBottomInsetPx(encH)
                dashboardHuName = huName
                dashboardChannel = channel
                val insetAfter = resolveDashboardBottomInsetPx(encH)
                if (insetBefore != insetAfter && activeTestDashboard() == null) {
                    serviceScope.launch {
                        emitLog("识别到车机 ${huName.ifBlank { channel }}，底部避让调整为 ${insetAfter}px")
                        reconfigureForCurrentSize()
                    }
                }
            },
            onPeerConnected = peer@{
                if (server !== builtServer) return@peer
                peerSeen.set(true)
                if (peerConnectedLogged.compareAndSet(false, true)) {
                    serviceScope.launch {
                        emitLog(if (isPreConnect) "预连成功！仪表通道就绪，默认显示动态屏保" else "已发现并连接车辆设备")
                    }
                }
            },
            onStreamingChanged = stream@{ streaming ->
                if (server !== builtServer) return@stream
                serviceScope.launch {
                    isDashboardStreaming = streaming
                    if (streaming) {
                        acquireWakeLock()
                        if (isLatencyTestActive) {
                            startLatencyTestStream()
                        } else if (mirrorMode == MirrorMode.STANDBY || isPortraitMode) {
                            enableStandbyStream(
                                pausedByUser = userPausedCast || (mirrorMode == MirrorMode.CASTING && isPortraitMode),
                                isPortraitOp = isPortraitMode
                            )
                        } else {
                            stopStandbyAnimation()
                            if (isPortraitMode) {
                                setOrientation(false)
                            } else if (encoder == null) {
                                val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, false)
                                reconfigureEncoderAndDisplay(w, h, currentFps, currentBitRate, keepDisplay = true)
                            }
                            requestImmediateKeyFrame()
                        }
                        updateState(ConnectionState.CONNECTED, mirrorMode)
                    } else if (server != null) {
                        stopStandbyAnimation()
                        latencyTestJob?.cancel()
                        latencyTestJob = null
                        updateState(ConnectionState.CONNECTED, mirrorMode)
                    }
                }
            },
            onRequestKeyFrame = {
                requestImmediateKeyFrame()
            },
            onBindConflict = { port, msg ->
                serviceScope.launch {
                    keepConnectionAlive = false
                    userPausedCast = false
                    isDashboardStreaming = false
                    mirrorMode = MirrorMode.STANDBY
                    stopStandbyAnimation()
                    cancelAutoReconnect()
                    if (server === builtServer) {
                        server = null
                        boundHost = null
                    }
                    p2pManager.disconnectDirectAp()
                    releaseWakeLock()
                    updateState(ConnectionState.ERROR, MirrorMode.STANDBY)
                    bindConflictListener?.invoke(port, msg)
                    errorListener?.invoke(msg)
                }
            },
            onControlPlaneChanged = { up ->
                if (server === builtServer) {
                    handleControlPlaneChanged(up)
                }
            },
            currentGpsFix = { locationProvider.fix },
            onLog = ::emitLog
        )
        builtServer = newServer
        server = newServer
        peerSeen.set(false)
        emitLog(outboundBindLog(localAddr, p2pNet))
        val started = newServer.start(localAddr, dashboardIp, p2pNet)
        if (!started) {
            if (server === newServer) server = null
            return
        }
        boundHost = localAddr.hostAddress
        linkMissStreak = 0
        keepConnectionAlive = true
        updateState(ConnectionState.CONNECTED, mirrorMode)
    }

    private var customPortraitWidth: Int = PORTRAIT_WIDTH
    private var customPortraitHeight: Int = PORTRAIT_HEIGHT

    private fun initEstimatedPortraitSize() {
        val dm = resources.displayMetrics
        val screenW = minOf(dm.widthPixels, dm.heightPixels)
        val screenH = maxOf(dm.widthPixels, dm.heightPixels)
        if (screenW <= 0 || screenH <= 0) return
        // Subtract approximate status bar + compact AmapControlActivity top bar (~88dp)
        val reservedPx = (88f * dm.density).toInt()
        val usableH = (screenH - reservedPx).coerceAtLeast(screenW)
        val ratio = usableH.toDouble() / screenW.toDouble()
        customPortraitWidth = PORTRAIT_WIDTH
        customPortraitHeight = ((PORTRAIT_WIDTH * ratio).toInt() and 1.inv()).coerceIn(1280, 2240)
        if (isPortraitMode) {
            currentWidth = customPortraitWidth
            currentHeight = customPortraitHeight
        }
    }

    fun updatePortraitViewportSize(containerW: Int, containerH: Int) {
        if (containerW <= 0 || containerH <= 0) return
        val ratio = containerH.toDouble() / containerW.toDouble()
        val desiredH = ((PORTRAIT_WIDTH * ratio).toInt() and 1.inv()).coerceIn(1280, 2240)
        if (kotlin.math.abs(desiredH - customPortraitHeight) <= 16) return
        customPortraitWidth = PORTRAIT_WIDTH
        customPortraitHeight = desiredH
        if (isPortraitMode) {
            currentWidth = customPortraitWidth
            currentHeight = customPortraitHeight
            if (displayManager.displayId > 0) {
                reconfigureEncoderAndDisplay(
                    currentWidth,
                    currentHeight,
                    currentFps,
                    currentBitRate,
                    keepDisplay = true
                )
            }
        }
    }

    fun toggleOrientation() {
        setOrientation(!isPortraitMode)
    }

    fun setOrientation(portrait: Boolean) {
        if (isPortraitMode == portrait && displayManager.displayId > 0) return
        isPortraitMode = portrait
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        currentWidth = targetW
        currentHeight = targetH

        val label = if (isPortraitMode) "竖屏" else "横屏"
        if (!isPortraitMode && mirrorMode == MirrorMode.CASTING) {
            stopStandbyAnimation()
        }
        if (displayManager.displayId > 0) {
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = true)
            val suffix = when {
                connectionState == ConnectionState.CONNECTED && mirrorMode == MirrorMode.CASTING && isPortraitMode ->
                    "（仪表自动切换屏保防花屏）"
                connectionState == ConnectionState.CONNECTED && mirrorMode == MirrorMode.CASTING && !isPortraitMode ->
                    "（已自动恢复仪表投屏）"
                else -> ""
            }
            emitLog("已切换虚拟屏方向 -> $label (${targetW}x${targetH})$suffix")
        } else {
            emitLog("已预设虚拟屏方向 -> $label (${targetW}x${targetH})")
            displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
        }
        if (connectionState == ConnectionState.CONNECTED) {
            updateState(connectionState, mirrorMode)
        }
    }

    fun resetVirtualDisplay() {
        val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
        reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        emitLog("已强制重建虚拟屏 (${targetW}x${targetH})")
    }

    private fun activeTestDashboard(): TestDashboard? = TestDashboard.fromId(appPrefs.testDashboardId)

    private fun restoreTestDashboardSize() {
        val test = activeTestDashboard() ?: return
        baseLandscapeWidth = test.width
        baseLandscapeHeight = test.height
    }

    /**
     * Debug-only vehicle size. Empty id follows the dashboard report.
     * A selected model replaces both the virtual display and the encoded video.
     */
    fun setTestDashboard(id: String) {
        val test = TestDashboard.fromId(id)
        appPrefs.testDashboardId = test?.id.orEmpty()
        if (test == null) {
            baseLandscapeWidth = negotiatedLandscapeWidth
            baseLandscapeHeight = negotiatedLandscapeHeight
            emitLog("已关闭测试车型，使用 ${baseLandscapeWidth}x${baseLandscapeHeight}")
        } else {
            baseLandscapeWidth = test.width
            baseLandscapeHeight = test.height
            emitLog("已切换测试车型 ${test.label} · ${test.resolutionText}（测试使用）")
        }
        reconfigureForCurrentSize()
    }

    fun setRenderScaleTenths(tenths: Int) {
        val normalized = if (tenths >= AppPrefs.RENDER_SCALE_2_5X) {
            AppPrefs.RENDER_SCALE_2_5X
        } else {
            AppPrefs.RENDER_SCALE_2X
        }
        appPrefs.renderScaleTenths = normalized
        val label = if (normalized == AppPrefs.RENDER_SCALE_2_5X) "2.5x" else "2x"
        emitLog("已切换横屏分辨率倍数 $label（测试使用）")
        reconfigureForCurrentSize()
    }

    private fun reconfigureForCurrentSize() {
        val displayReady = displayManager.displayId > 0
        if (displayReady || encoder != null) {
            val (w, h) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
            reconfigureEncoderAndDisplay(w, h, currentFps, currentBitRate, keepDisplay = displayReady)
        }
    }

    private fun resolveDashboardBottomInsetPx(encHeight: Int): Int {
        if (encHeight < 144) return 0
        if (!needsBottomSpeedometerInset()) return 0
        // NWG150 and NWT150 share a 1024×600 panel and overlay the same bottom-center
        // speedometer pill (~16% of 600px = 96px) over the cast view.
        return ((encHeight * NWG150_BOTTOM_INSET_RATIO).toInt() and 1.inv())
            .coerceIn(48, encHeight / 3)
    }

    private fun needsBottomSpeedometerInset(): Boolean {
        val test = activeTestDashboard()
        if (test != null) return test.bottomInset
        return dashboardHuName.contains("NWG150", ignoreCase = true) ||
            dashboardHuName.contains("NWT150", ignoreCase = true) ||
            dashboardChannel == "49905" ||
            appPrefs.ssid.contains("NWG150", ignoreCase = true) ||
            appPrefs.ssid.contains("NWT150", ignoreCase = true)
    }

    private fun bottomInsetModelLabel(): String {
        activeTestDashboard()?.let { return it.badge }
        val raw = dashboardHuName.ifBlank { appPrefs.ssid }
        return when {
            raw.contains("NWT150", ignoreCase = true) -> "NWT150"
            else -> "NWG150"
        }
    }

    private fun computeTargetSize(baseW: Int, baseH: Int, portrait: Boolean): Pair<Int, Int> {
        if (portrait) {
            return customPortraitWidth to customPortraitHeight
        }
        // Density stays 400. 2x keeps the previous buffer (800x480 -> 1600x960).
        // 2.5x makes each dashboard pixel one dp (800x480 -> 2000x1200).
        val encW = maxOf(baseW, baseH)
        val encH = minOf(baseW, baseH)
        val safeH = (encH - resolveDashboardBottomInsetPx(encH)).coerceAtLeast(240)
        return scaleDashboardPxToVirtual(encW) to scaleDashboardPxToVirtual(safeH)
    }

    private fun scaleDashboardPxToVirtual(px: Int): Int {
        val scaled = if (appPrefs.renderScaleTenths == AppPrefs.RENDER_SCALE_2_5X) {
            (px.toLong() * UNIFIED_DPI + 80L) / 160L
        } else {
            px.toLong() * 2L
        }
        return (scaled.toInt() and 1.inv()).coerceAtLeast(2)
    }

    private fun reconfigureEncoderAndDisplay(
        width: Int,
        height: Int,
        fps: Int,
        bitRate: Int,
        keepDisplay: Boolean
    ) {
        currentWidth = width
        currentHeight = height
        val effectiveDpi = UNIFIED_DPI

        val scaler = surfaceScaler ?: GlSurfaceScaler(width, height).also {
            surfaceScaler = it
            it.setPreviewSurface(previewSurface)
            it.encoderBackpressureCheck = {
                val s = server
                val blocked = s != null && s.isStreaming && s.pendingFrameCount() >= ENCODER_BACKPRESSURE_THRESHOLD
                if (blocked) s?.recordBackpressureSkip()
                blocked
            }
        }
        scaler.updateInputSize(width, height)
        scaler.setTargetEncoderFps(fps)
        val scalerInputSurface = scaler.inputSurface ?: return

        val oldEncoder = encoder
        val standbyMode = mirrorMode == MirrorMode.STANDBY || isPortraitMode
        val needEncoder = server != null && (!isPortraitMode || standbyMode || isLatencyTestActive)
        if (needEncoder) {
            val encW = maxOf(baseLandscapeWidth, baseLandscapeHeight)
            val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
            val bottomInset = if (standbyMode || isLatencyTestActive) 0 else resolveDashboardBottomInsetPx(encH)
            scaler.setEncoderBottomInsetPx(bottomInset)
            if (bottomInset > 0) {
                scaler.setEncoderBottomBandBitmap(
                    BottomBandBitmapRenderer.render(
                        context = this,
                        width = encW,
                        height = bottomInset
                    )
                )
                emitLog("已启用 ${bottomInsetModelLabel()} 底部避让与熊猫底栏: bottomInset=${bottomInset}px (有效投屏区 ${encW}x${encH - bottomInset})")
            } else {
                scaler.setEncoderBottomBandBitmap(null)
            }
            val enc = H264SurfaceEncoder(encW, encH, fps, bitRate, onLog = ::emitLog) { nal, ts, isKeyFrame ->
                if (!isPortraitMode || mirrorMode == MirrorMode.STANDBY || isPortraitMode || isLatencyTestActive) {
                    server?.enqueueH264Frame(nal, ts, isKeyFrame)
                }
            }
            enc.start()
            val encSurface = enc.inputSurface
            if (encSurface != null) {
                if (isLatencyTestActive) {
                    stopStandbyAnimation()
                    scaler.setEncoderSurface(encSurface)
                    encoder = enc
                    server?.prepareForKeyFrame()
                    startLatencyTestStream()
                } else {
                    if (standbyMode) {
                        startStandbyAnimation(
                            encW = encW,
                            encH = encH,
                            pausedByUser = userPausedCast || (mirrorMode == MirrorMode.CASTING && isPortraitMode),
                            isPortraitOp = isPortraitMode
                        )
                    } else {
                        stopStandbyAnimation()
                    }
                    scaler.setEncoderSurface(encSurface)
                    encoder = enc
                    server?.prepareForKeyFrame()
                }
            } else {
                enc.stop()
                scaler.setEncoderSurface(null)
                encoder = null
            }
        } else {
            stopStandbyAnimation()
            scaler.setEncoderBottomInsetPx(0)
            scaler.setEncoderBottomBandBitmap(null)
            scaler.setEncoderSurface(null)
            encoder = null
        }

        val dispId = if (keepDisplay && displayManager.displayId > 0) {
            displayManager.resizeOrCreateDisplay(width, height, effectiveDpi, scalerInputSurface)
        } else {
            displayManager.createDisplay(width, height, effectiveDpi, scalerInputSurface)
        }
        // Stop old encoder only after GlSurfaceScaler has detached its EGLSurface
        oldEncoder?.stop()

        if (dispId > 0) {
            startVirtualDisplayKeepAlive()
        }
        emitLog("VirtualDisplay 就绪 (id=$dispId, ${width}x${height}@${fps}fps, dpi=$effectiveDpi)")
        displaySizeListener?.invoke(currentWidth, currentHeight, isPortraitMode)
    }

    fun injectMotionEvent(event: android.view.MotionEvent, viewWidth: Float, viewHeight: Float): Boolean {
        return displayManager.injectMotionEvent(event, viewWidth, viewHeight, currentWidth, currentHeight)
    }

    fun injectTap(x: Float, y: Float) {
        Thread { displayManager.injectTap(x, y) }.start()
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        Thread { displayManager.injectSwipe(x1, y1, x2, y2) }.start()
    }

    fun injectBackKey() {
        Thread { displayManager.injectBackKey() }.start()
    }

    fun queryVirtualDisplayImeShowState(): VirtualDisplayManager.VirtualImeShowState? {
        return displayManager.queryVirtualDisplayImeShowState()
    }

    fun setVirtualDisplayImePolicyHide(): Boolean {
        return displayManager.setImePolicyHide()
    }

    fun setVirtualDisplayImePolicyFallback(): Boolean {
        return displayManager.setImePolicyFallback()
    }

    fun focusDisplaySync(targetDisplayId: Int, taskId: Int = -1) {
        displayManager.focusDisplay(targetDisplayId, taskId)
    }

    fun focusVirtualDisplaySync() {
        val id = displayManager.displayId
        if (id > 0) {
            displayManager.focusDisplay(id)
        }
    }

    fun focusDisplay(targetDisplayId: Int, taskId: Int = -1) {
        Thread { displayManager.focusDisplay(targetDisplayId, taskId) }.start()
    }

    fun focusVirtualDisplay() {
        val id = displayManager.displayId
        if (id > 0) {
            Thread { displayManager.focusDisplay(id) }.start()
        }
    }

    fun getActiveNavApp(): NavApp = NavApp.resolveActive(this, appPrefs.navAppPackage)

    fun setNavApp(app: NavApp) {
        val prev = getActiveNavApp()
        appPrefs.navAppPackage = app.packageName
        emitLog("已切换默认导航地图: ${prev.displayName} -> ${app.displayName} (${app.packageName})")
        if (displayManager.displayId > 0) {
            val ok = displayManager.launchAppOnVirtualDisplay(app.packageName, app.fallbackActivity)
            emitLog(if (ok) "已在虚拟屏切换至${app.displayName}" else "切换启动${app.displayName}失败")
        }
    }

    fun launchAmapOnVirtualDisplay(): Boolean {
        val app = getActiveNavApp()
        if (displayManager.displayId <= 0) {
            val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
        }
        val ok = displayManager.launchAppOnVirtualDisplay(app.packageName, app.fallbackActivity)
        emitLog(
            if (ok) "已在虚拟屏启动${app.displayName}"
            else "启动${app.displayName}失败（请确认已安装${app.displayName}并授权 Shizuku）"
        )
        return ok
    }

    fun runScreenOffDiagnostic(onComplete: (VirtualDisplayManager.ScreenOffDiagResult) -> Unit) {
        if (!displayManager.isShizukuReady()) {
            onComplete(
                VirtualDisplayManager.ScreenOffDiagResult(
                    passed = false,
                    summary = "Shizuku 未就绪，请先授权 Shizuku 后再执行诊断。",
                    fullReport = "ERROR: Shizuku not ready"
                )
            )
            return
        }
        val needInit = displayManager.displayId <= 0
        if (needInit) {
            val app = getActiveNavApp()
            val (targetW, targetH) = computeTargetSize(baseLandscapeWidth, baseLandscapeHeight, isPortraitMode)
            reconfigureEncoderAndDisplay(targetW, targetH, currentFps, currentBitRate, keepDisplay = false)
            displayManager.launchAppOnVirtualDisplay(app.packageName, app.fallbackActivity)
        }
        acquireWakeLock()
        emitLog("开始执行息屏投屏诊断（将自动息屏 4 秒后唤醒）...")
        serviceScope.launch(Dispatchers.IO) {
            if (needInit) {
                delay(1500)
            }
            val result = displayManager.runScreenOffDiagnostic()
            serviceScope.launch(Dispatchers.Main) {
                onComplete(result)
            }
        }
    }

    fun isShizukuReady(): Boolean = displayManager.isShizukuReady()

    /**
     * Disconnects the dashboard link and stops video encoding while keeping the local VirtualDisplay
     * and Amap preview alive so the user can continue using or re-connect without losing routes.
     */
    fun disconnectDashboard(releaseDisplay: Boolean = false, blocking: Boolean = false) {
        keepConnectionAlive = false
        userPausedCast = false
        isDashboardStreaming = false
        mirrorMode = MirrorMode.STANDBY
        stopStandbyAnimation()
        cancelAutoReconnect()
        boundHost = null
        linkMissStreak = 0
        preConnecting = false
        bleManager.stopScanning()
        server?.stop()
        server = null
        surfaceScaler?.setEncoderSurface(null)
        encoder?.stop()
        encoder = null
        p2pManager.disconnectDirectAp()
        releaseWakeLock()
        if (releaseDisplay) {
            stopVirtualDisplayKeepAlive()
            displayManager.release(blocking = blocking)
            surfaceScaler?.release()
            surfaceScaler = null
        }
        updateState(ConnectionState.DISCONNECTED, MirrorMode.STANDBY)
        emitLog(if (releaseDisplay) "投屏服务与虚拟屏已停止" else "已断开车机连接（本地高德预览保留）")
    }

    private fun startVirtualDisplayKeepAlive() {
        if (virtualDisplayKeepAliveJob?.isActive == true) return
        virtualDisplayKeepAliveJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive && displayManager.displayId > 0) {
                displayManager.keepVirtualDisplayAwake()
                delay(VIRTUAL_DISPLAY_KEEPALIVE_MS)
            }
        }
    }

    private fun stopVirtualDisplayKeepAlive() {
        virtualDisplayKeepAliveJob?.cancel()
        virtualDisplayKeepAliveJob = null
    }

    private fun acquireWakeLock() {
        runCatching {
            val existing = wakeLock
            if (existing == null || !existing.isHeld) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NS125LA:CastWakeLock").apply {
                        setReferenceCounted(false)
                        acquire(WAKE_LOCK_TIMEOUT_MS)
                    }
                    emitLog("已开启后台 CPU 防休眠锁 (WakeLock)")
                }
            }
        }
        runCatching {
            val existingWifi = wifiLock
            if (existingWifi == null || !existingWifi.isHeld) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "NS125LA:CastWifiLock").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    emitLog("已开启低延迟 Wi-Fi 防休眠锁 (WifiLock)")
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
            wakeLock = null
        }
        runCatching {
            wifiLock?.let { wfl ->
                if (wfl.isHeld) wfl.release()
            }
            wifiLock = null
        }
    }

    private fun resolveVehicleBadgeLabel(): String {
        activeTestDashboard()?.let { return it.badge }
        val raw = (dashboardHuName.ifBlank { appPrefs.ssid }).uppercase()
        return when {
            raw.contains("NWT150") -> "NWT150"
            raw.contains("NWG150") -> "NWG150"
            raw.contains("NS150LA") -> "NS150LA"
            raw.contains("NS150GX") -> "NS150GX"
            raw.contains("NS125LA") || raw.contains("-LA-") || raw.contains("LA-") -> "NS125LA"
            dashboardHuName.isNotBlank() -> dashboardHuName.take(12)
            else -> "MOTO HI"
        }
    }

    private fun readPhoneBatteryPercent(): Int {
        return runCatching {
            val bm = getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }.getOrDefault(-1)
    }

    private fun startStandbyAnimation(
        encW: Int,
        encH: Int,
        pausedByUser: Boolean,
        isPortraitOp: Boolean
    ) {
        standbyAnimJob?.cancel()
        val statusText = when {
            isPortraitOp -> "手机选点中"
            pausedByUser -> "投屏已暂停"
            else -> "待机 · 可开始投屏"
        }
        val linkText = "BLE 已就绪 · Wi-Fi 已连接"
        val vehicleLabel = resolveVehicleBadgeLabel()
        val scaler = surfaceScaler ?: return

        // Push the first frame synchronously so the encoder immediately has a texture
        scaler.setEncoderStandbyBitmap(
            StandbyBitmapRenderer.render(
                width = encW,
                height = encH,
                statusText = statusText,
                linkText = linkText,
                vehicleLabel = vehicleLabel,
                phoneBatteryPct = readPhoneBatteryPercent(),
                isPausedMode = pausedByUser || isPortraitOp
            )
        )

        standbyAnimJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive && (mirrorMode == MirrorMode.STANDBY || isPortraitMode)) {
                delay(STANDBY_ANIM_INTERVAL_MS)
                val activeScaler = surfaceScaler ?: break
                val bmp = StandbyBitmapRenderer.render(
                    width = encW,
                    height = encH,
                    statusText = statusText,
                    linkText = linkText,
                    vehicleLabel = vehicleLabel,
                    phoneBatteryPct = readPhoneBatteryPercent(),
                    isPausedMode = pausedByUser || isPortraitOp
                )
                activeScaler.setEncoderStandbyBitmap(bmp)
            }
        }
    }

    private fun stopStandbyAnimation() {
        standbyAnimJob?.cancel()
        standbyAnimJob = null
        surfaceScaler?.setEncoderStandbyBitmap(null)
    }

    fun startLatencyTest(): Boolean {
        isLatencyTestActive = true
        emitLog(
            "启动延迟测试（毫秒时钟投屏）: conn=$connectionState streaming=$isDashboardStreaming " +
                "fps=$currentFps br=${currentBitRate / 1000}kbps"
        )
        if (connectionState == ConnectionState.DISCONNECTED || connectionState == ConnectionState.ERROR) {
            if (appPrefs.hasVehicleConfig) {
                connectDashboard(
                    dashboardIp = appPrefs.dashboardIp,
                    ssid = appPrefs.ssid,
                    passphrase = appPrefs.passphrase,
                    autoStartCast = true
                )
            }
        }
        startLatencyTestStream()
        return true
    }

    fun stopLatencyTest() {
        if (!isLatencyTestActive && latencyTestJob == null) return
        isLatencyTestActive = false
        latencyTestJob?.cancel()
        latencyTestJob = null
        surfaceScaler?.setEncoderStandbyBitmap(null)
        emitLog("已停止延迟测试，恢复正常投屏画面")
        if (connectionState == ConnectionState.CONNECTED && isDashboardStreaming) {
            if (mirrorMode == MirrorMode.STANDBY || isPortraitMode) {
                enableStandbyStream(
                    pausedByUser = userPausedCast || (mirrorMode == MirrorMode.CASTING && isPortraitMode),
                    isPortraitOp = isPortraitMode
                )
            } else {
                requestImmediateKeyFrame()
            }
        }
    }

    private fun startLatencyTestStream() {
        stopStandbyAnimation()
        latencyTestJob?.cancel()
        val encW = maxOf(baseLandscapeWidth, baseLandscapeHeight)
        val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
        val scaler = surfaceScaler ?: GlSurfaceScaler(currentWidth, currentHeight).also {
            surfaceScaler = it
            it.setPreviewSurface(previewSurface)
            it.encoderBackpressureCheck = {
                val s = server
                val blocked = s != null && s.isStreaming && s.pendingFrameCount() >= ENCODER_BACKPRESSURE_THRESHOLD
                if (blocked) s?.recordBackpressureSkip()
                blocked
            }
        }
        scaler.setTargetEncoderFps(currentFps)
        scaler.setEncoderBottomInsetPx(0)
        scaler.setEncoderBottomBandBitmap(null)

        if (encoder == null && server != null) {
            val enc = H264SurfaceEncoder(encW, encH, currentFps, currentBitRate, onLog = ::emitLog) { nal, ts, isKeyFrame ->
                server?.enqueueH264Frame(nal, ts, isKeyFrame)
            }
            enc.start()
            val encSurface = enc.inputSurface
            if (encSurface != null) {
                scaler.setEncoderSurface(encSurface)
                encoder = enc
                server?.prepareForKeyFrame()
            } else {
                enc.stop()
                scaler.setEncoderSurface(null)
                encoder = null
            }
        } else if (server != null) {
            server?.prepareForKeyFrame()
        }

        requestImmediateKeyFrame()
        latencyTestJob = serviceScope.launch(Dispatchers.Default) {
            var seq = 0L
            while (isActive && isLatencyTestActive) {
                val activeScaler = surfaceScaler ?: break
                val s = server
                val q = s?.pendingFrameCount() ?: 0
                if (s != null && s.isStreaming && q >= ENCODER_BACKPRESSURE_THRESHOLD) {
                    s.recordBackpressureSkip()
                    delay(8L)
                    continue
                }
                val fps = currentFps.coerceIn(15, 30)
                val intervalMs = (1000L / fps).coerceAtLeast(16L)
                val frameStartMs = SystemClock.elapsedRealtime()
                seq++
                val bmp = LatencyClockBitmapRenderer.render(
                    width = encW,
                    height = encH,
                    nowMs = System.currentTimeMillis(),
                    frameSeq = seq,
                    targetFps = fps,
                    pendingQueue = q
                )
                activeScaler.setEncoderStandbyBitmap(bmp, mirrorToPreview = true)
                val renderCostMs = SystemClock.elapsedRealtime() - frameStartMs
                val sleepMs = (intervalMs - renderCostMs).coerceAtLeast(4L)
                delay(sleepMs)
            }
        }
    }

    private fun enableStandbyStream(pausedByUser: Boolean = false, isPortraitOp: Boolean = false) {
        val encW = maxOf(baseLandscapeWidth, baseLandscapeHeight)
        val encH = minOf(baseLandscapeWidth, baseLandscapeHeight)
        val scaler = surfaceScaler ?: GlSurfaceScaler(currentWidth, currentHeight).also {
            surfaceScaler = it
            it.setPreviewSurface(previewSurface)
            it.encoderBackpressureCheck = {
                val s = server
                val blocked = s != null && s.isStreaming && s.pendingFrameCount() >= ENCODER_BACKPRESSURE_THRESHOLD
                if (blocked) s?.recordBackpressureSkip()
                blocked
            }
        }
        scaler.setTargetEncoderFps(currentFps)
        scaler.setEncoderBottomInsetPx(0)
        scaler.setEncoderBottomBandBitmap(null)

        if (encoder == null) {
            val enc = H264SurfaceEncoder(encW, encH, currentFps, currentBitRate, onLog = ::emitLog) { nal, ts, isKeyFrame ->
                server?.enqueueH264Frame(nal, ts, isKeyFrame)
            }
            enc.start()
            val encSurface = enc.inputSurface
            if (encSurface != null) {
                scaler.setEncoderSurface(encSurface)
                encoder = enc
                server?.prepareForKeyFrame()
            } else {
                enc.stop()
                scaler.setEncoderSurface(null)
                encoder = null
            }
        } else {
            server?.prepareForKeyFrame()
        }
        startStandbyAnimation(encW, encH, pausedByUser, isPortraitOp)
        requestImmediateKeyFrame()
        emitLog("已向仪表推送动态时钟屏保 (${encW}x${encH})")
    }

    private fun notificationTextFor(conn: ConnectionState, mode: MirrorMode): String = when {
        autoReconnecting && reconnectHeldForCall ->
            "通话中 · 挂断后自动重连仪表"
        autoReconnecting && conn == ConnectionState.CONNECTING ->
            "车机连接已断开 · 正在自动重连"
        conn == ConnectionState.CONNECTING ->
            "正在搜索并连接车机…"
        conn == ConnectionState.CONNECTED && isPortraitMode && mode == MirrorMode.CASTING ->
            "已连接车机 · 竖屏选点中（仪表屏保）"
        conn == ConnectionState.CONNECTED && mode == MirrorMode.CASTING && isDashboardStreaming ->
            getString(R.string.notify_streaming)
        conn == ConnectionState.CONNECTED && mode == MirrorMode.CASTING ->
            "已连接车机 · 等待仪表画面"
        conn == ConnectionState.CONNECTED ->
            "已连接车机（动态屏保待机）· 点开始投屏切高德"
        conn == ConnectionState.ERROR ->
            "未找到车辆设备 · 请启动车辆后重试"
        else ->
            getString(R.string.notify_idle)
    }

    private fun ensureLinkWatch() {
        if (linkWatchJob?.isActive == true) return
        linkWatchJob = serviceScope.launch {
            while (isActive) {
                delay(CastLinkRecovery.WATCH_INTERVAL_MS)
                if (!keepConnectionAlive || autoReconnecting) {
                    linkMissStreak = 0
                    continue
                }
                if (connectionState != ConnectionState.CONNECTED) {
                    linkMissStreak = 0
                    continue
                }
                val host = boundHost
                if (!CastLinkRecovery.isBindAddressWatchable(host)) {
                    linkMissStreak = 0
                    continue
                }
                val up = p2pManager.isLocalAddressUp(host)
                linkMissStreak = CastLinkRecovery.nextMissStreak(linkMissStreak, up)
                if (CastLinkRecovery.shouldReconnect(linkMissStreak)) {
                    linkMissStreak = 0
                    emitLog("本机投屏地址 $host 已消失，准备自动重连")
                    onCastLinkLost()
                }
            }
        }
    }

    private fun handleControlPlaneChanged(up: Boolean) {
        if (up) {
            controlLostJob?.cancel()
            controlLostJob = null
            return
        }
        if (!keepConnectionAlive || autoReconnecting) return
        if (connectionState != ConnectionState.CONNECTED) return
        controlLostJob?.cancel()
        controlLostJob = serviceScope.launch {
            delay(CastLinkRecovery.CONTROL_LOST_GRACE_MS)
            if (!keepConnectionAlive || autoReconnecting) return@launch
            if (connectionState != ConnectionState.CONNECTED) return@launch
            emitLog("仪表控制通道已断开，准备自动重连")
            onCastLinkLost()
        }
    }

    private fun onCastLinkLost() {
        if (!keepConnectionAlive || autoReconnecting || isShuttingDown) return
        autoReconnecting = true
        isDashboardStreaming = false
        stopStandbyAnimation()
        linkMissStreak = 0
        controlLostJob?.cancel()
        emitLog("车机链路已断开，准备自动重连")
        detachServer()
        p2pManager.disconnectDirectAp()
        updateState(ConnectionState.CONNECTING, mirrorMode)

        val dashboardIp = appPrefs.dashboardIp
        val ssid = appPrefs.ssid
        val passphrase = appPrefs.passphrase
        reconnectJob = serviceScope.launch {
            val sessionStart = SystemClock.elapsedRealtime()
            var deadline = sessionStart + CastLinkRecovery.MAX_WINDOW_MS
            var attempt = 0
            var restored = false
            var heldForCall = false
            var consecutiveFailures = 0
            var postCallAttempt = false
            try {
                acquireWakeLock()
                while (isActive && keepConnectionAlive && SystemClock.elapsedRealtime() < deadline) {
                    val callTooLong = SystemClock.elapsedRealtime() - sessionStart >= CastLinkRecovery.MAX_CALL_HOLD_MS
                    if (isPhoneCallActive() && !callTooLong) {
                        if (!heldForCall) {
                            heldForCall = true
                            reconnectHeldForCall = true
                            emitLog("检测到通话，暂停扫描仪表，挂断后自动重连（导航保持在后台）")
                            p2pManager.dropP2pGroup()
                            updateState(ConnectionState.CONNECTING, mirrorMode)
                        }
                        deadline = SystemClock.elapsedRealtime() + CastLinkRecovery.MAX_WINDOW_MS
                        delay(CastLinkRecovery.CALL_POLL_MS)
                        continue
                    }
                    if (heldForCall) {
                        heldForCall = false
                        reconnectHeldForCall = false
                        consecutiveFailures = 0
                        postCallAttempt = true
                        val resumeReason = if (callTooLong) "通话持续过久，改为直接重连" else "通话已结束，等待无线恢复后重连仪表"
                        emitLog(resumeReason)
                        p2pManager.resetChannel()
                        updateState(ConnectionState.CONNECTING, mirrorMode)
                        delay(CastLinkRecovery.POST_CALL_SETTLE_MS)
                        if (!keepConnectionAlive || !isActive) break
                    } else if (consecutiveFailures > 0 &&
                        consecutiveFailures % CastLinkRecovery.CHANNEL_RESET_AFTER_FAILURES == 0
                    ) {
                        emitLog("连续扫描未发现仪表，重置 Wi-Fi Direct 后再试")
                        p2pManager.resetChannel()
                        delay(500)
                        if (!keepConnectionAlive || !isActive) break
                    }
                    attempt++
                    emitLog("自动重连第 $attempt 次")
                    val timeout = if (postCallAttempt) {
                        postCallAttempt = false
                        CastLinkRecovery.POST_CALL_P2P_TIMEOUT_MS
                    } else {
                        CastLinkRecovery.P2P_ATTEMPT_TIMEOUT_MS
                    }
                    if (attemptReconnect(dashboardIp, ssid, passphrase, timeout)) {
                        restored = true
                        break
                    }
                    consecutiveFailures++
                    if (!keepConnectionAlive || !isActive) break
                    delay(CastLinkRecovery.retryDelayMs(attempt))
                }
            } finally {
                reconnectHeldForCall = false
                reconnectJob = null
                if (restored) {
                    autoReconnecting = false
                    updateState(connectionState, mirrorMode)
                    emitLog("自动重连成功，已恢复车机连接")
                } else if (keepConnectionAlive && isActive) {
                    autoReconnecting = false
                    keepConnectionAlive = false
                    mirrorMode = MirrorMode.STANDBY
                    detachServer()
                    p2pManager.dropP2pGroup()
                    releaseWakeLock()
                    updateState(ConnectionState.ERROR, MirrorMode.STANDBY)
                    emitLog("自动重连超时，可点击左上角状态重试")
                    errorListener?.invoke("车机自动重连未成功，可点击左上角状态重试")
                }
            }
        }
    }

    private fun isPhoneCallActive(): Boolean {
        val mode = (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode ?: return false
        return CastLinkRecovery.isCallAudioMode(mode)
    }

    private suspend fun attemptReconnect(
        dashboardIp: String,
        ssid: String,
        passphrase: String,
        p2pTimeoutMs: Long
    ): Boolean {
        peerSeen.set(false)
        acquireWakeLock()
        updateState(ConnectionState.CONNECTING, mirrorMode)

        val existing = p2pManager.findLocalP2pAddress()
        val linked = when {
            existing != null -> {
                val targetIp = resolveTargetDashboardIp(dashboardIp, existing, null)
                val p2pNet = p2pManager.findOutboundNetwork(existing, targetIp)
                startServerAndEncoder(existing, targetIp, p2pNet, isPreConnect = mirrorMode == MirrorMode.STANDBY)
                server != null
            }
            appPrefs.preferWifiP2p && p2pManager.hasP2pPermission() -> {
                connectP2pAndServe(dashboardIp, ssid, p2pTimeoutMs)
            }
            ssid.isNotBlank() && passphrase.isNotBlank() -> {
                connectApAndServe(dashboardIp, ssid, passphrase)
            }
            else -> false
        }
        if (!linked || !keepConnectionAlive) {
            detachServer()
            p2pManager.dropP2pGroup()
            return false
        }
        if (awaitDashboardPeer(boundHost)) {
            return true
        }
        detachServer()
        p2pManager.dropP2pGroup()
        return false
    }

    private suspend fun connectP2pAndServe(dashboardIp: String, ssid: String, p2pTimeoutMs: Long): Boolean {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { p2pManager.cancelWifiP2pAttempt() }
            p2pManager.connectViaWifiP2p(
                ssidHint = ssid,
                timeoutMs = p2pTimeoutMs,
                onConnected = { network, localAddr, gwIp ->
                    if (!keepConnectionAlive) {
                        if (cont.isActive) cont.resume(false)
                        return@connectViaWifiP2p
                    }
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    startServerAndEncoder(localAddr, targetIp, network, isPreConnect = mirrorMode == MirrorMode.STANDBY)
                    if (cont.isActive) cont.resume(server != null)
                },
                onFailed = { reason ->
                    emitLog("自动重连暂未连上 ($reason)")
                    if (cont.isActive) cont.resume(false)
                }
            )
        }
    }

    private suspend fun connectApAndServe(dashboardIp: String, ssid: String, passphrase: String): Boolean {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { p2pManager.disconnectDirectAp() }
            p2pManager.connectToDirectAp(
                ssid = ssid,
                passphrase = passphrase,
                onConnected = { network, localAddr, gwIp ->
                    if (!keepConnectionAlive) {
                        if (cont.isActive) cont.resume(false)
                        return@connectToDirectAp
                    }
                    val targetIp = resolveTargetDashboardIp(dashboardIp, localAddr, gwIp)
                    startServerAndEncoder(localAddr, targetIp, network, isPreConnect = mirrorMode == MirrorMode.STANDBY)
                    if (cont.isActive) cont.resume(server != null)
                },
                onFailed = { reason ->
                    emitLog("自动重连暂未连上 ($reason)")
                    if (cont.isActive) cont.resume(false)
                }
            )
        }
    }

    private suspend fun awaitDashboardPeer(host: String?): Boolean {
        val deadline = SystemClock.elapsedRealtime() + CastLinkRecovery.PEER_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!keepConnectionAlive) return false
            if (peerSeen.get()) return true
            if (CastLinkRecovery.isBindAddressWatchable(host) && !p2pManager.isLocalAddressUp(host)) {
                return false
            }
            delay(400)
        }
        return peerSeen.get()
    }

    private fun detachServer() {
        val dying = server
        server = null
        boundHost = null
        dying?.stop()
    }

    private fun cancelAutoReconnect() {
        autoReconnecting = false
        reconnectHeldForCall = false
        controlLostJob?.cancel()
        controlLostJob = null
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun enterForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (locationForeground) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureDashboardLocation() {
        if (!::locationProvider.isInitialized) return
        if (!locationProvider.start()) return
        if (locationForeground) return
        locationForeground = true
        enterForeground(notificationTextFor(connectionState, mirrorMode))
    }

    private fun updateState(newConnState: ConnectionState, newMirrorMode: MirrorMode) {
        connectionState = newConnState
        mirrorMode = newMirrorMode
        if (!isShuttingDown) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIFICATION_ID, buildNotification(notificationTextFor(newConnState, newMirrorMode)))
            }
        }
        serviceScope.launch {
            stateListener?.invoke(newConnState, newMirrorMode)
        }
    }

    private fun requestImmediateKeyFrame() {
        encoder?.requestSyncFrame()
        surfaceScaler?.requestRedrawToEncoder()
    }

    private fun emitLog(msg: String) {
        val entry = "[${timeFormat.format(Date())}] $msg"
        val snapshotListeners: List<(String) -> Unit>
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(entry)
            snapshotListeners = logListeners.toList()
        }
        persistentLogger?.appendLine(entry)
        snapshotListeners.forEach { it.invoke(entry) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun removeForegroundNotification() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /**
     * Shuts down casting, virtual display, foreground notification, and stops the service.
     * Used when the user swipes the app away from recents or exits while idle.
     */
    fun shutdownAndStopSelf() {
        isShuttingDown = true
        bleManager.stopScanning()
        disconnectDashboard(releaseDisplay = true, blocking = true)
        removeForegroundNotification()
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User explicitly swiped/killed the app from recents: tear down everything
        // synchronously (including VirtualDisplay & Amap) and remove foreground notification.
        shutdownAndStopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isShuttingDown = true
        isLatencyTestActive = false
        latencyTestJob?.cancel()
        latencyTestJob = null
        if (::locationProvider.isInitialized) locationProvider.stop()
        bleManager.stopScanning()
        DashboardNotificationListener.NotificationBridge.unregister()
        disconnectDashboard(releaseDisplay = true, blocking = true)
        removeForegroundNotification()
        persistentLogger?.close()
        persistentLogger = null
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "ns125la_cast"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_LOG_LINES = 500
        private const val ENCODER_BACKPRESSURE_THRESHOLD = 2
        private const val NWG150_BOTTOM_INSET_RATIO = 0.16f
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val VIRTUAL_DISPLAY_KEEPALIVE_MS = 15_000L
        private const val STANDBY_ANIM_INTERVAL_MS = 500L

        private const val PORTRAIT_WIDTH = 960
        private const val PORTRAIT_HEIGHT = 1840
        // Must stay identical across portrait/landscape so VirtualDisplay.resize()
        // never triggers CONFIG_DENSITY (which recreates Amap's Activity and aborts navigation).
        private const val UNIFIED_DPI = 400
    }
}
