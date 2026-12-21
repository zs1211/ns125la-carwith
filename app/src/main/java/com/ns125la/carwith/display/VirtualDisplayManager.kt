package com.ns125la.carwith.display

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.Method
import java.util.concurrent.Executors

/**
 * Creates and dynamically resizes a VirtualDisplay backed by the MediaCodec input Surface,
 * and launches Amap directly onto that display ID via Shizuku / ActivityOptions.
 */
class VirtualDisplayManager(private val context: Context) {

    var onLog: ((String) -> Unit)? = null

    private var virtualDisplay: VirtualDisplay? = null
    private var shizukuDisplayManager: Any? = null
    private var shizukuDisplayCallback: Any? = null
    private var shizukuVirtualDevice: Any? = null
    private var shizukuVirtualDeviceToken: IBinder? = null
    private var shizukuDisplayId: Int = -1
    private val inputExecutor = Executors.newSingleThreadExecutor()
    private var cachedInputManager: Any? = null
    private var cachedInjectMethod: Method? = null
    private var cachedSetDisplayIdMethod: Method? = null
    private var directInputUnavailable = false
    private var cachedPowerManager: Any? = null
    private var cachedUserActivityMethod: Method? = null
    private var powerKeepAliveUnavailable = false

    val displayId: Int
        get() = if (shizukuDisplayId > 0) shizukuDisplayId else (virtualDisplay?.display?.displayId ?: -1)

    fun createDisplay(width: Int, height: Int, dpi: Int = 160, surface: Surface): Int {
        release(blocking = true)

        // Prefer creating an ALWAYS_UNLOCKED + OWN_DISPLAY_GROUP + TRUSTED VirtualDisplay
        // via Shizuku's IDisplayManager so locking the phone screen never pauses Amap.
        if (isShizukuReady() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val privId = createPrivilegedDisplayViaShizuku(width, height, dpi, surface)
            if (privId > 0) {
                applyOrientationLock(privId, width, height)
                return privId
            }
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        // Request WMS to destroy virtual display content on removal/process death so Amap
        // never gets reparented onto the phone's main screen if the app is killed or uninstalled.
        virtualDisplay = try {
            dm.createVirtualDisplay(
                "NS125LA-CastDisplay",
                width,
                height,
                dpi,
                surface,
                baseFlags or VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
            )
        } catch (_: SecurityException) {
            dm.createVirtualDisplay(
                "NS125LA-CastDisplay",
                width,
                height,
                dpi,
                surface,
                baseFlags
            )
        }
        val id = displayId
        onLog?.invoke("已创建普通虚拟屏 id=$id（应用进程，无 NEVER_BLANK）")
        if (id > 0 && isShizukuReady()) {
            applyOrientationLock(id, width, height)
            logActualDisplayFlags(id)
        }
        return id
    }

    /**
     * Resizes the existing VirtualDisplay in-place and swaps its Surface without destroying
     * the displayId, allowing Amap to smoothly switch between landscape and portrait layouts
     * while preserving navigation/search state.
     */
    fun resizeOrCreateDisplay(width: Int, height: Int, dpi: Int = 160, surface: Surface): Int {
        if (shizukuDisplayId > 0 && shizukuDisplayManager != null && shizukuDisplayCallback != null) {
            val ok = resizePrivilegedDisplayViaShizuku(width, height, dpi, surface)
            if (ok) {
                if (isShizukuReady()) {
                    applyOrientationLock(shizukuDisplayId, width, height)
                }
                return shizukuDisplayId
            }
        }
        val existing = virtualDisplay
        if (existing != null && displayId > 0) {
            existing.setSurface(surface)
            existing.resize(width, height, dpi)
            if (isShizukuReady()) {
                applyOrientationLock(displayId, width, height)
            }
            return displayId
        }
        return createDisplay(width, height, dpi, surface)
    }

    private fun createPrivilegedDisplayViaShizuku(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            displayIgnoresActivitySizeRestrictions = false
            // Android 17 only applies OVERRIDE_ANY_ORIENTATION_TO_USER on the default
            // large screen. A trusted virtual display has to opt in by itself.
            prepareVirtualDisplayResizeApi()
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "display") as? IBinder ?: return -1
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val idm = asInterface.invoke(null, wrapped) ?: return -1

            // Build VirtualDisplayConfig without VIRTUAL_DISPLAY_FLAG_PUBLIC so AOSP
            // VirtualDisplayAdapter sets FLAG_PRIVATE | FLAG_NEVER_BLANK. Even if an OEM ROM
            // (e.g. Honor MagicOS) ignores FLAG_OWN_DISPLAY_GROUP and forces the display into
            // DisplayGroup 0, FLAG_NEVER_BLANK prevents DisplayManagerService.requestPowerState()
            // from pushing the virtual display into DOZE/OFF when the phone screen turns off.
            val basePrivateFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                VIRTUAL_DISPLAY_FLAG_CAN_SHOW_WITH_INSECURE_KEYGUARD
            // TRUSTED / OWN_DISPLAY_GROUP / ALWAYS_UNLOCKED need privileged permissions.
            // HarmonyOS shell often lacks ADD_TRUSTED_DISPLAY, so those attempts are retried
            // without them. Omitting PUBLIC still lets the system mark the display private
            // and attach FLAG_NEVER_BLANK.
            // DEVICE_DISPLAY_GROUP satisfies AOSP's requirement for ALWAYS_UNLOCKED without
            // setting OWN_DISPLAY_GROUP. OnePlus ColorOS drops NEVER_BLANK whenever
            // OWN_DISPLAY_GROUP is set, then still forces the display into Group 0, so the
            // old pair can never be both "stay powered" and "ignore keyguard".
            val deviceGroupFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            val trustedPrivateFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            // Without OWN_DISPLAY_GROUP (and without displayGroupName), AOSP / MagicOS attaches
            // FLAG_NEVER_BLANK to private virtual displays instead of relying on an independent
            // DisplayGroup (which Honor MagicOS 11 forces back into Group 0).
            val trustedNoGroupFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            val untrustedGroupFlags = basePrivateFlags or
                VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            val publicFallbackFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or trustedPrivateFlags

            val createMethod = idm.javaClass.methods.firstOrNull { m ->
                m.name == "createVirtualDisplay" &&
                    m.parameterTypes.isNotEmpty() &&
                    m.parameterTypes[0].name == "android.hardware.display.VirtualDisplayConfig"
            } ?: return -1

            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val cbStubClass = Class.forName("android.hardware.display.IVirtualDisplayCallback\$Stub")

            fun newCallback(): Any {
                return createVirtualDisplayCallbackBinder()
                    ?: java.lang.reflect.Proxy.newProxyInstance(
                        cbStubClass.classLoader,
                        arrayOf(cbInterface)
                    ) { _, method, _ ->
                        when (method.name) {
                            "asBinder" -> android.os.Binder()
                            "toString" -> "NS125LA-VirtualDisplayCallback"
                            "hashCode" -> 0
                            "equals" -> false
                            else -> null
                        }
                    }
            }

            fun releaseQuietly(cb: Any) {
                runCatching {
                    val rel = idm.javaClass.getMethod("releaseVirtualDisplay", cbInterface)
                    rel.invoke(idm, cb)
                }
            }

            var createdWithIgnoreRestrictions = false
            fun invokeCreate(flags: Int, useGroupName: Boolean): Pair<Int, Any> {
                val cb = newCallback()
                val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
                val builderCtor = builderClass.getConstructor(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                val builder = builderCtor.newInstance("NS125LA-CastDisplay", width, height, dpi)
                builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
                builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
                if (useGroupName) {
                    // Also set an explicit displayGroupName when requesting OWN_DISPLAY_GROUP
                    // as a second hint for LogicalDisplayMapper to assign a dedicated DisplayGroup.
                    runCatching {
                        builderClass.getMethod("setDisplayGroupName", String::class.java)
                            .invoke(builder, "NS125LA-CastGroup")
                    }
                }
                val requestedIgnoreRestrictions = applyIgnoreActivitySizeRestrictions(builder, builderClass, flags)
                val config = builderClass.getMethod("build").invoke(builder)

                val args = Array<Any?>(createMethod.parameterTypes.size) { idx ->
                    val pt = createMethod.parameterTypes[idx]
                    when {
                        pt.name == "android.hardware.display.VirtualDisplayConfig" -> config
                        pt.name == "android.hardware.display.IVirtualDisplayCallback" -> cb
                        pt == String::class.java -> "com.android.shell"
                        pt == Int::class.javaPrimitiveType -> -1
                        else -> null
                    }
                }
                val createdId = (createMethod.invoke(idm, *args) as? Int) ?: -1
                createdWithIgnoreRestrictions = createdId > 0 && requestedIgnoreRestrictions
                return createdId to cb
            }

            data class DisplayAttempt(val flags: Int, val useGroupName: Boolean, val tag: String)

            val attempts = listOf(
                DisplayAttempt(deviceGroupFlags, false, "NEVER_BLANK+DEVICE_GROUP"),
                DisplayAttempt(trustedPrivateFlags, true, "NEVER_BLANK+ALWAYS_UNLOCKED"),
                DisplayAttempt(trustedNoGroupFlags, false, "NEVER_BLANK+TRUSTED_NO_GROUP"),
                DisplayAttempt(basePrivateFlags, false, "NEVER_BLANK+PRIVATE"),
                DisplayAttempt(untrustedGroupFlags, true, "NEVER_BLANK+UNTRUSTED"),
                DisplayAttempt(publicFallbackFlags, true, "PUBLIC+ALWAYS_UNLOCKED")
            )
            var chosenId = -1
            var chosenCallback: Any? = null
            var chosenVirtualDevice: Any? = null
            var chosenVirtualDeviceToken: IBinder? = null
            var chosenIgnoresRestrictions = false
            var modeTag = ""
            var unsafeFallback: DisplayAttempt? = null

            for ((index, attempt) in attempts.withIndex()) {
                val created = runCatching { invokeCreate(attempt.flags, attempt.useGroupName) }.getOrElse { t ->
                    val cause = t.cause ?: t
                    Log.w("VirtualDisplay", "VirtualDisplay attempt ${attempt.tag} failed", cause)
                    onLog?.invoke(
                        "虚拟屏创建失败 (${attempt.tag}): ${cause.javaClass.simpleName}: ${cause.message}"
                    )
                    -1 to null
                }
                val createdId = created.first
                val createdCb = created.second
                if (createdId <= 0 || createdCb == null) {
                    if (index < attempts.lastIndex) {
                        onLog?.invoke("改为尝试 ${attempts[index + 1].tag}")
                    }
                    continue
                }

                val inspected = inspectDisplayFlags(createdId, attempt.tag)
                if (attempt.tag == "NEVER_BLANK+DEVICE_GROUP" &&
                    inspected?.keepsPictureWhilePhoneSleeps() != true
                ) {
                    onLog?.invoke(
                        "虚拟屏 (${attempt.tag}, id=$createdId) 未能同时保持亮屏与忽略锁屏，释放并尝试下一方案"
                    )
                    releaseQuietly(createdCb)

                    // On Android 17+, IDisplayManager.createVirtualDisplay forces OWN/DEVICE_GROUP
                    // displays back into Group 0 and clears FLAG_NEVER_BLANK. Creating the display
                    // under a shell-owned VirtualDevice (with CDM association) gives it a dedicated
                    // DisplayGroup > 0 and ALWAYS_UNLOCKED so phone sleep/keyguard never blanks it.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        onLog?.invoke("改为尝试 VIRTUAL_DEVICE（独立虚拟设备显示组）")
                        val vdmResult = createDisplayViaVirtualDevice(
                            width = width,
                            height = height,
                            dpi = dpi,
                            surface = surface,
                            newCallback = ::newCallback
                        )
                        if (vdmResult != null) {
                            val vdmInspected = inspectDisplayFlags(vdmResult.displayId, "VIRTUAL_DEVICE")
                            if (vdmInspected != null && vdmInspected.keepsPictureWhilePhoneSleeps()) {
                                chosenId = vdmResult.displayId
                                chosenCallback = vdmResult.callback
                                chosenVirtualDevice = vdmResult.virtualDevice
                                chosenVirtualDeviceToken = vdmResult.token
                                chosenIgnoresRestrictions = vdmResult.ignoresActivitySizeRestrictions
                                modeTag = "VIRTUAL_DEVICE"
                                break
                            }
                            onLog?.invoke(
                                "虚拟屏 (VIRTUAL_DEVICE, id=${vdmResult.displayId}) 未获得独立显示组或常亮锁屏标志，释放并继续回退"
                            )
                            releaseQuietly(vdmResult.callback)
                            closeVirtualDeviceQuietly(vdmResult.virtualDevice)
                        }
                    }

                    if (index < attempts.lastIndex) {
                        onLog?.invoke("改为尝试 ${attempts[index + 1].tag}")
                    }
                    continue
                }
                if (inspected == null || inspected.isScreenOffSafe) {
                    if (inspected != null && inspected.blanksWhenPhoneSleeps()) {
                        onLog?.invoke(
                            "虚拟屏落在主屏组且无 ALWAYS_UNLOCKED，息屏后锁屏会清掉图层，车机可能黑屏"
                        )
                    }
                    chosenId = createdId
                    chosenCallback = createdCb
                    chosenIgnoresRestrictions = createdWithIgnoreRestrictions
                    modeTag = attempt.tag
                    break
                }

                // Confirmed unsafe for screen-off: forced into main Group 0 without FLAG_NEVER_BLANK.
                if (unsafeFallback == null) {
                    unsafeFallback = attempt
                }
                onLog?.invoke(
                    "虚拟屏 (${attempt.tag}, id=$createdId) 落入主屏 Group 0 且无 NEVER_BLANK，息屏会被连带 DOZE，释放并尝试下一方案"
                )
                releaseQuietly(createdCb)
                if (index < attempts.lastIndex) {
                    onLog?.invoke("改为尝试 ${attempts[index + 1].tag}")
                }
            }

            if (chosenId <= 0 && unsafeFallback != null) {
                onLog?.invoke("所有候选标志均未获得 NEVER_BLANK 或独立 DisplayGroup，回退使用 ${unsafeFallback.tag}")
                val fallbackResult = runCatching {
                    invokeCreate(unsafeFallback.flags, unsafeFallback.useGroupName)
                }.getOrNull()
                if (fallbackResult != null && fallbackResult.first > 0) {
                    chosenId = fallbackResult.first
                    chosenCallback = fallbackResult.second
                    chosenIgnoresRestrictions = createdWithIgnoreRestrictions
                    modeTag = unsafeFallback.tag
                    inspectDisplayFlags(chosenId, "$modeTag/fallback")
                }
            }

            if (chosenId > 0 && chosenCallback != null) {
                shizukuDisplayManager = idm
                shizukuDisplayCallback = chosenCallback
                shizukuVirtualDevice = chosenVirtualDevice
                shizukuVirtualDeviceToken = chosenVirtualDeviceToken
                shizukuDisplayId = chosenId
                displayIgnoresActivitySizeRestrictions = chosenIgnoresRestrictions
                Log.i("VirtualDisplay", "Created privileged VirtualDisplay id=$chosenId ($modeTag)")
                onLog?.invoke("已通过 Shizuku 创建特权虚拟屏 (id=$chosenId, $modeTag)")
                if (chosenIgnoresRestrictions && virtualDisplayResizeApiEnabled) {
                    onLog?.invoke("虚拟屏将忽略应用的横竖屏和比例限制")
                }
            } else {
                closeVirtualDeviceQuietly(chosenVirtualDevice)
                onLog?.invoke("Shizuku 特权虚拟屏返回无效 id=$chosenId，将降级为普通虚拟屏")
            }
            chosenId
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Log.w("VirtualDisplay", "createPrivilegedDisplayViaShizuku failed, falling back", t)
            onLog?.invoke("Shizuku 特权虚拟屏创建失败，降级为普通虚拟屏: ${cause.javaClass.simpleName}: ${cause.message}")
            -1
        }
    }

    private data class VirtualDeviceDisplayResult(
        val displayId: Int,
        val callback: Any,
        val virtualDevice: Any,
        val token: IBinder,
        val ignoresActivitySizeRestrictions: Boolean
    )

    private fun createDisplayViaVirtualDevice(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        newCallback: () -> Any
    ): VirtualDeviceDisplayResult? {
        var virtualDevice: Any? = null
        return try {
            val associationId = ensureShellCdmAssociationId()
            if (associationId == null) {
                onLog?.invoke("VIRTUAL_DEVICE 创建跳过：未能获取 com.android.shell 的 CDM associationId")
                return null
            }

            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "virtualdevice") as? IBinder ?: run {
                onLog?.invoke("VIRTUAL_DEVICE 创建跳过：系统未提供 virtualdevice 服务")
                return null
            }
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val vdmStub = Class.forName("android.companion.virtual.IVirtualDeviceManager\$Stub")
            val ivdm = vdmStub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: return null

            val paramsBuilderClass = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder")
            val paramsBuilder = paramsBuilderClass.getConstructor().newInstance()
            // VirtualDeviceParams.LOCK_STATE_ALWAYS_UNLOCKED = 1
            runCatching {
                paramsBuilderClass.getMethod("setLockState", Int::class.javaPrimitiveType)
                    .invoke(paramsBuilder, 1)
            }
            runCatching {
                paramsBuilderClass.getMethod("setName", String::class.java)
                    .invoke(paramsBuilder, "NS125LA-CastDevice")
            }
            val params = paramsBuilderClass.getMethod("build").invoke(paramsBuilder)

            val createDeviceMethod = ivdm.javaClass.methods.firstOrNull { m ->
                m.name == "createVirtualDevice" &&
                    m.parameterTypes.any { it.name == "android.companion.virtual.VirtualDeviceParams" }
            } ?: ivdm.javaClass.methods.firstOrNull { it.name == "createVirtualDevice" }
                ?: run {
                    onLog?.invoke("VIRTUAL_DEVICE 创建跳过：未找到 IVirtualDeviceManager.createVirtualDevice")
                    return null
                }

            val token = android.os.Binder()
            val createDeviceArgs = Array<Any?>(createDeviceMethod.parameterTypes.size) { idx ->
                val pt = createDeviceMethod.parameterTypes[idx]
                when {
                    pt == IBinder::class.java || pt.name == "android.os.IBinder" -> token
                    pt.name == "android.content.AttributionSource" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        android.content.AttributionSource.Builder(2000)
                            .setPackageName("com.android.shell")
                            .build()
                    }
                    pt == String::class.java -> "com.android.shell"
                    pt == Int::class.javaPrimitiveType -> associationId
                    pt.name == "android.companion.virtual.VirtualDeviceParams" -> params
                    pt.isInterface && pt.name.startsWith("android.companion.virtual.") -> {
                        createNoOpBinderProxy(pt)
                    }
                    else -> null
                }
            }
            virtualDevice = createDeviceMethod.invoke(ivdm, *createDeviceArgs)
            if (virtualDevice == null) {
                onLog?.invoke("VIRTUAL_DEVICE 创建失败：createVirtualDevice 返回 null")
                return null
            }

            val cb = newCallback()
            val vdmFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED or
                VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP
            val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = builderClass.getConstructor(
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).newInstance("NS125LA-CastDisplay", width, height, dpi)
            builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, vdmFlags)
            builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
            val ignoresRestrictions = applyIgnoreActivitySizeRestrictions(builder, builderClass, vdmFlags)
            val config = builderClass.getMethod("build").invoke(builder)

            // Android 16 QPR2 / Android 17 moved createVirtualDisplay onto IVirtualDevice;
            // Android 14–16 expose it on IVirtualDeviceManager. Support both.
            val ivdAsBinder = virtualDevice.javaClass.getMethod("asBinder").invoke(virtualDevice) as? IBinder
            val wrappedIvd = if (ivdAsBinder != null) {
                val ivdStub = Class.forName("android.companion.virtual.IVirtualDevice\$Stub")
                ivdStub.getMethod("asInterface", IBinder::class.java)
                    .invoke(null, ShizukuBinderWrapper(ivdAsBinder))
            } else null

            val ivdCreateDisplay = wrappedIvd?.javaClass?.methods?.firstOrNull { m ->
                m.name == "createVirtualDisplay" &&
                    m.parameterTypes.any { it.name == "android.hardware.display.VirtualDisplayConfig" }
            }
            val createdId: Int = if (ivdCreateDisplay != null) {
                val args = Array<Any?>(ivdCreateDisplay.parameterTypes.size) { idx ->
                    val pt = ivdCreateDisplay.parameterTypes[idx]
                    when {
                        pt.name == "android.hardware.display.VirtualDisplayConfig" -> config
                        pt.name == "android.hardware.display.IVirtualDisplayCallback" -> cb
                        pt == String::class.java -> "com.android.shell"
                        else -> null
                    }
                }
                (ivdCreateDisplay.invoke(wrappedIvd, *args) as? Int) ?: -1
            } else {
                val createDisplayMethod = ivdm.javaClass.methods.firstOrNull { m ->
                    m.name == "createVirtualDisplay" &&
                        m.parameterTypes.any { it.name == "android.hardware.display.VirtualDisplayConfig" }
                } ?: run {
                    onLog?.invoke("VIRTUAL_DEVICE 创建跳过：未找到 createVirtualDisplay 接口")
                    closeVirtualDeviceQuietly(virtualDevice)
                    return null
                }
                val createDisplayArgs = Array<Any?>(createDisplayMethod.parameterTypes.size) { idx ->
                    val pt = createDisplayMethod.parameterTypes[idx]
                    when {
                        pt.name == "android.hardware.display.VirtualDisplayConfig" -> config
                        pt.name == "android.hardware.display.IVirtualDisplayCallback" -> cb
                        pt.name == "android.companion.virtual.IVirtualDevice" -> virtualDevice
                        pt == String::class.java -> "com.android.shell"
                        else -> null
                    }
                }
                (createDisplayMethod.invoke(ivdm, *createDisplayArgs) as? Int) ?: -1
            }

            if (createdId <= 0) {
                onLog?.invoke("VIRTUAL_DEVICE 创建虚拟屏失败：返回 id=$createdId")
                closeVirtualDeviceQuietly(virtualDevice)
                return null
            }
            VirtualDeviceDisplayResult(
                displayId = createdId,
                callback = cb,
                virtualDevice = virtualDevice,
                token = token,
                ignoresActivitySizeRestrictions = ignoresRestrictions
            )
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Log.w("VirtualDisplay", "createDisplayViaVirtualDevice failed", cause)
            onLog?.invoke("VIRTUAL_DEVICE 创建失败: ${cause.javaClass.simpleName}: ${cause.message}")
            closeVirtualDeviceQuietly(virtualDevice)
            null
        }
    }

    private fun ensureShellCdmAssociationId(): Int? {
        val pkg = "com.android.shell"
        val mac = SHELL_CDM_MAC_ADDRESS
        queryShellCdmAssociationIdViaBinder(pkg)?.let { return it }
        val existingList = runShizukuCmdWithOutput(arrayOf("cmd", "companiondevice", "list", "0"))
        parseCdmAssociationId(existingList, pkg, mac)?.let { return it }

        val associateCmds = listOf(
            arrayOf("cmd", "companiondevice", "associate", "0", pkg, mac, "android.app.role.COMPANION_DEVICE_APP_STREAMING", "true"),
            arrayOf("cmd", "companiondevice", "associate", "0", pkg, mac, "android.app.role.COMPANION_DEVICE_APP_STREAMING", "false"),
            arrayOf("cmd", "companiondevice", "associate", "0", pkg, mac, "android.app.role.COMPANION_DEVICE_APP_STREAMING"),
            arrayOf("cmd", "companiondevice", "associate", "0", pkg, mac, "android.app.role.COMPANION_DEVICE_NEARBY_DEVICE_STREAMING"),
            arrayOf("cmd", "companiondevice", "associate", "0", pkg, mac, "android.app.role.COMPANION_DEVICE_AUTOMOTIVE_PROJECTION")
        )
        var lastAssocOut = ""
        var lastListOut = existingList
        for (cmd in associateCmds) {
            lastAssocOut = runShizukuCmdWithOutput(cmd)
            queryShellCdmAssociationIdViaBinder(pkg)?.let { id ->
                onLog?.invoke("已创建 shell CDM 关联 (associationId=$id)")
                return id
            }
            lastListOut = runShizukuCmdWithOutput(arrayOf("cmd", "companiondevice", "list", "0"))
            parseCdmAssociationId(lastListOut, pkg, mac)?.let { id ->
                onLog?.invoke("已创建 shell CDM 关联 (associationId=$id)")
                return id
            }
            Log.w("VirtualDisplay", "CDM associate attempt failed: ${lastAssocOut.trim()}")
        }
        val assocSummary = lastAssocOut.replace('\n', ' ').trim().take(180)
        val listSummary = lastListOut.replace('\n', ' ').trim().take(180)
        onLog?.invoke("CDM 关联详情: assoc=[$assocSummary] list=[$listSummary]")
        return null
    }

    private fun queryShellCdmAssociationIdViaBinder(pkg: String): Int? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val rawBinder = smClass.getMethod("getService", String::class.java)
                .invoke(null, "companiondevice") as? IBinder ?: return null
            val stubClass = Class.forName("android.companion.ICompanionDeviceManager\$Stub")
            val icdm = stubClass.getMethod("asInterface", IBinder::class.java)
                .invoke(null, ShizukuBinderWrapper(rawBinder)) ?: return null
            val getAssocMethod = icdm.javaClass.methods.firstOrNull { m ->
                m.name == "getAssociations" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: return null
            val list = getAssocMethod.invoke(icdm, pkg, 0) as? List<*> ?: return null
            val validProfiles = setOf(
                "android.app.role.COMPANION_DEVICE_APP_STREAMING",
                "android.app.role.COMPANION_DEVICE_NEARBY_DEVICE_STREAMING",
                "android.app.role.COMPANION_DEVICE_AUTOMOTIVE_PROJECTION"
            )
            var fallbackId: Int? = null
            for (item in list) {
                if (item == null) continue
                val revoked = runCatching {
                    item.javaClass.getMethod("isRevoked").invoke(item) as? Boolean
                }.getOrNull() ?: false
                if (revoked) continue
                val id = runCatching {
                    item.javaClass.getMethod("getId").invoke(item) as? Int
                }.getOrNull() ?: continue
                if (id <= 0) continue
                val profile = runCatching {
                    item.javaClass.getMethod("getDeviceProfile").invoke(item) as? String
                }.getOrNull()
                if (profile in validProfiles) return id
                if (fallbackId == null) fallbackId = id
            }
            fallbackId
        }.getOrNull()
    }

    private fun createNoOpBinderProxy(interfaceClass: Class<*>): Any {
        val descriptor = interfaceClass.name
        val binder = object : android.os.Binder() {
            override fun onTransact(
                code: Int,
                data: android.os.Parcel,
                reply: android.os.Parcel?,
                flags: Int
            ): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(descriptor)
                    return true
                }
                if (reply != null && (flags and FLAG_ONEWAY) == 0) {
                    reply.writeNoException()
                }
                return true
            }
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            interfaceClass.classLoader,
            arrayOf(interfaceClass)
        ) { _, method, _ ->
            when (method.name) {
                "asBinder" -> binder
                "toString" -> "NS125LA-${interfaceClass.simpleName}"
                "hashCode" -> binder.hashCode()
                "equals" -> false
                else -> null
            }
        }
    }

    private fun closeVirtualDeviceQuietly(virtualDevice: Any?) {
        if (virtualDevice == null) return
        runCatching {
            val asBinder = virtualDevice.javaClass.getMethod("asBinder").invoke(virtualDevice) as? IBinder
            if (asBinder != null && isShizukuReady()) {
                val stub = Class.forName("android.companion.virtual.IVirtualDevice\$Stub")
                val wrappedIvd = stub.getMethod("asInterface", IBinder::class.java)
                    .invoke(null, ShizukuBinderWrapper(asBinder))
                wrappedIvd?.javaClass?.getMethod("close")?.invoke(wrappedIvd)
                return
            }
            virtualDevice.javaClass.getMethod("close").invoke(virtualDevice)
        }
    }

    /**
     * Refreshes userActivity exclusively on the VirtualDisplay's own DisplayGroup via Shizuku
     * IPowerManager so OEM ROMs (e.g. Honor MagicOS) never auto-sleep the VirtualDisplay after
     * the phone's 30s/60s screen timeout, while letting the phone's main screen sleep normally.
     */
    fun keepVirtualDisplayAwake() {
        val id = displayId
        if (id <= 0 || !isShizukuReady() || powerKeepAliveUnavailable) return
        try {
            if (cachedPowerManager == null || cachedUserActivityMethod == null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
                }
                val smClass = Class.forName("android.os.ServiceManager")
                val getService = smClass.getMethod("getService", String::class.java)
                val rawBinder = getService.invoke(null, "power") as? IBinder ?: return
                val wrapped = ShizukuBinderWrapper(rawBinder)
                val stubClass = Class.forName("android.os.IPowerManager\$Stub")
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                val pm = asInterface.invoke(null, wrapped) ?: return

                // Only use the 4-arg display-scoped overload: userActivity(int displayId, long time, int event, int flags)
                // so we never wake up the phone's main display.
                val method = pm.javaClass.methods.firstOrNull { m ->
                    m.name == "userActivity" &&
                        m.parameterTypes.size == 4 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                        m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[3] == Int::class.javaPrimitiveType
                }
                if (method == null) {
                    powerKeepAliveUnavailable = true
                    return
                }
                cachedPowerManager = pm
                cachedUserActivityMethod = method
            }
            // USER_ACTIVITY_EVENT_OTHER = 0, USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1
            cachedUserActivityMethod?.invoke(
                cachedPowerManager,
                id,
                android.os.SystemClock.uptimeMillis(),
                0,
                1
            )
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "keepVirtualDisplayAwake failed", t)
            powerKeepAliveUnavailable = true
        }
    }

    private fun createVirtualDisplayCallbackBinder(): Any? {
        return try {
            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val descriptor = "android.hardware.display.IVirtualDisplayCallback"
            val binder = object : android.os.Binder() {
                override fun onTransact(
                    code: Int,
                    data: android.os.Parcel,
                    reply: android.os.Parcel?,
                    flags: Int
                ): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(descriptor)
                        return true
                    }
                    return true
                }
            }
            // Wrap our local Binder as IVirtualDisplayCallback proxy
            java.lang.reflect.Proxy.newProxyInstance(
                cbInterface.classLoader,
                arrayOf(cbInterface)
            ) { _, method, _ ->
                when (method.name) {
                    "asBinder" -> binder
                    "toString" -> "NS125LA-VDCB"
                    "hashCode" -> binder.hashCode()
                    "equals" -> false
                    else -> null
                }
            }
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "createVirtualDisplayCallbackBinder failed", t)
            null
        }
    }

    private fun resizePrivilegedDisplayViaShizuku(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Boolean {
        val idm = shizukuDisplayManager ?: return false
        val cb = shizukuDisplayCallback ?: return false
        return try {
            val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
            val setSurface = idm.javaClass.getMethod("setVirtualDisplaySurface", cbInterface, Surface::class.java)
            setSurface.invoke(idm, cb, surface)
            val resize = idm.javaClass.getMethod(
                "resizeVirtualDisplay",
                cbInterface,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            resize.invoke(idm, cb, width, height, dpi)
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "resizePrivilegedDisplayViaShizuku failed", t)
            false
        }
    }

    @Volatile
    private var appliedOrientationKey: String? = null

    @Volatile
    private var displayIgnoresActivitySizeRestrictions = false

    private var virtualDisplayResizeApiPrepared = false

    private var virtualDisplayResizeApiEnabled = false

    /**
     * Android 17 ignores OVERRIDE_ANY_ORIENTATION_TO_USER unless the activity is
     * on the default display and that display is large. Opting the trusted virtual
     * display in is what makes a portrait-locked map fill the landscape cast.
     */
    private fun prepareVirtualDisplayResizeApi() {
        if (virtualDisplayResizeApiPrepared || Build.VERSION.SDK_INT < ANDROID_16_SDK || !isShizukuReady()) {
            return
        }
        virtualDisplayResizeApiPrepared = true
        if (queryVdmForceAppUniversalResizableApi() == true) {
            virtualDisplayResizeApiEnabled = true
            return
        }
        val cmds = listOf(
            arrayOf(
                "device_config", "put", "large_screen_experiences_app_compat",
                "vdm_force_app_universal_resizable_api", "true"
            ),
            arrayOf(
                "cmd", "device_config", "put", "large_screen_experiences_app_compat",
                "vdm_force_app_universal_resizable_api", "true"
            )
        )
        val enabled = cmds.any { cmd ->
            val result = runShizukuCmdResult(cmd)
            result.exitCode == 0
        }
        virtualDisplayResizeApiEnabled = enabled || queryVdmForceAppUniversalResizableApi() == true
        if (!virtualDisplayResizeApiEnabled) {
            onLog?.invoke("未能打开虚拟屏忽略横竖屏限制的系统开关，高德横屏可能仍是黑边")
        }
    }

    private fun queryVdmForceAppUniversalResizableApi(): Boolean? {
        return runCatching {
            val flagsClass = Class.forName("com.android.window.flags.Flags")
            val method = flagsClass.getMethod("vdmForceAppUniversalResizableApi")
            method.invoke(null) as? Boolean
        }.getOrNull()
    }

    /**
     * @return true when the builder accepted the request. System server still
     * ignores it unless the display is trusted and the aconfig flag is on.
     */
    private fun applyIgnoreActivitySizeRestrictions(builder: Any, builderClass: Class<*>, flags: Int): Boolean {
        if (Build.VERSION.SDK_INT < ANDROID_16_SDK) return false
        if ((flags and VIRTUAL_DISPLAY_FLAG_TRUSTED) == 0) return false
        val method = builderClass.methods.firstOrNull { candidate ->
            candidate.name == "setIgnoreActivitySizeRestrictions" &&
                candidate.parameterTypes.size == 1 &&
                (candidate.parameterTypes[0] == java.lang.Boolean.TYPE ||
                    candidate.parameterTypes[0] == java.lang.Boolean::class.java)
        } ?: return false
        return try {
            method.invoke(builder, true)
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "setIgnoreActivitySizeRestrictions failed", t)
            false
        }
    }

    /**
     * Must finish before Amap starts or before a landscape resize is observed.
     * On Android 17, OVERRIDE_ANY_ORIENTATION_TO_USER only fills the default
     * display, and only when that display is large (sw >= 600dp). The cast
     * display is neither, so landscape fill comes from
     * VirtualDisplayConfig.setIgnoreActivitySizeRestrictions instead.
     * lock 0 keeps the display's current natural orientation, which is
     * landscape after a wide resize.
     */
    private fun applyOrientationLock(targetDisplayId: Int, width: Int, height: Int) {
        if (targetDisplayId <= 0 || !isShizukuReady()) return
        // Apply once up front so a just-created display can accept IME, then again
        // after wm reconfigure in case the first call raced DisplayContent creation.
        applyFallbackImePolicy(targetDisplayId)
        val landscape = width > height
        val key = "$targetDisplayId:${if (landscape) "L" else "P"}"
        if (appliedOrientationKey == key) return
        val id = targetDisplayId.toString()
        val commands = listOf(
            arrayOf("wm", "set-ignore-orientation-request", "-d", id, "true"),
            arrayOf("wm", "fixed-to-user-rotation", "-d", id, "enabled"),
            arrayOf("wm", "user-rotation", "-d", id, "lock", "0")
        )
        val failures = mutableListOf<String>()
        for (cmd in commands) {
            val result = runShizukuCmdResult(cmd)
            if (result.exitCode != 0) {
                failures += "${cmd.drop(1).joinToString(" ")} rc=${result.exitCode} ${compactShellOutput(result.output)}"
            }
        }
        applyFallbackImePolicy(targetDisplayId)
        if (failures.isEmpty()) {
            appliedOrientationKey = key
            onLog?.invoke("虚拟屏方向策略已生效 id=$id ${if (landscape) "横屏" else "竖屏"}")
        } else {
            onLog?.invoke("虚拟屏方向策略失败 id=$id: ${failures.joinToString(" | ")}")
        }
        if (landscape &&
            Build.VERSION.SDK_INT >= ANDROID_17_SDK &&
            !(displayIgnoresActivitySizeRestrictions && virtualDisplayResizeApiEnabled)
        ) {
            onLog?.invoke("安卓 17 虚拟屏未忽略应用横竖屏限制，高德可能仍是竖屏黑边")
        }
        if (landscape) scheduleLandscapeSnapshot(targetDisplayId)
    }

    private fun scheduleLandscapeSnapshot(targetDisplayId: Int) {
        Thread({
            try {
                Thread.sleep(400)
                if (!isShizukuReady()) return@Thread
                val id = targetDisplayId.toString()
                val windowDump = runShizukuCmdResult(
                    arrayOf(
                        "sh", "-c",
                        "dumpsys window displays | grep -A 40 'mDisplayId=$id' | head -n 50"
                    )
                )
                val activityDump = runShizukuCmdResult(
                    arrayOf(
                        "sh", "-c",
                        "dumpsys activity activities | grep -A 25 'com.autonavi.minimap' | head -n 80"
                    )
                )
                onLog?.invoke(buildLandscapeSnapshotLine(targetDisplayId, windowDump, activityDump))
            } catch (t: Throwable) {
                onLog?.invoke("横屏窗口快照失败: ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "LandscapeSnapshot").start()
    }

    private fun buildLandscapeSnapshotLine(
        targetDisplayId: Int,
        windowDump: ShellResult,
        activityDump: ShellResult
    ): String {
        if (windowDump.exitCode < 0 && activityDump.exitCode < 0) {
            return "横屏窗口快照失败 id=$targetDisplayId " +
                "window rc=${windowDump.exitCode} ${compactShellOutput(windowDump.output)} " +
                "activity rc=${activityDump.exitCode} ${compactShellOutput(activityDump.output)}"
        }
        val display = sectionAfter(windowDump.output, "mDisplayId=$targetDisplayId")
        val amap = sectionAround(activityDump.output, "com.autonavi.minimap")
        val cur = firstMatch(display, """cur=(\d+x\d+)""") ?: firstMatch(display, """init=(\d+x\d+)""") ?: "未知"
        val rot = firstMatch(display, """mRotation=(\d)""")
            ?: firstMatch(display, """rotation=(\d)""")
            ?: "未知"
        val ignore = firstMatch(display, """[Ii]gnoreOrientationRequest=(true|false)""") ?: "未知"
        val bounds = firstMatch(amap, """(?:mBounds|bounds)=Rect\(([^)]*)\)""") ?: "未知"
        val requested = firstMatch(amap, """(?:mRequestedOrientation|requestedOrientation)=(-?\d+|[A-Z0-9_]+)""")
            ?: "未知"
        val sizeCompat = firstMatch(amap, """(?:mInSizeCompatMode|inSizeCompatMode)=(true|false)""")
            ?: if (amap.contains("mSizeCompatBounds=Rect(")) "true" else if (amap.isBlank()) "未知" else "false"
        val letterbox = firstMatch(
            amap,
            """(?:isLetterboxedForFixedOrientationAndAspectRatio|letterboxed)=(true|false)"""
        ) ?: "未知"
        val amapState = if (amap.isBlank()) "未找到" else "bounds=$bounds req=$requested sizeCompat=$sizeCompat letterbox=$letterbox"
        return "横屏窗口快照 id=$targetDisplayId cur=$cur rot=$rot ignore=$ignore amap=$amapState"
    }

    private fun applyFallbackImePolicy(targetDisplayId: Int) {
        // Use DISPLAY_IME_POLICY_FALLBACK_DISPLAY so the system IME (e.g. SogouIME) pops up
        // natively on the phone's main display (Display 0) while keeping its InputConnection
        // bound directly to the virtual display's EditText (no clipboard or proxy view),
        // and keeping the dashboard cast completely free of keyboard chrome.
        if (!setDisplayImePolicy(targetDisplayId, DISPLAY_IME_POLICY_FALLBACK_DISPLAY)) {
            onLog?.invoke("虚拟屏主屏兜底输入法策略未生效 id=$targetDisplayId")
        }
    }

    fun setImePolicyHide(): Boolean {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return false
        return setDisplayImePolicy(id, DISPLAY_IME_POLICY_HIDE)
    }

    fun setImePolicyFallback(): Boolean {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return false
        return setDisplayImePolicy(id, DISPLAY_IME_POLICY_FALLBACK_DISPLAY)
    }

    private fun setDisplayImePolicy(targetDisplayId: Int, policy: Int): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "window") as? IBinder ?: return false
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.view.IWindowManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val wm = asInterface.invoke(null, wrapped) ?: return false
            val method = wm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.invoke(wm, targetDisplayId, policy)
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "setDisplayImePolicy failed", t)
            false
        }
    }

    /**
     * Injects a real-time multi-touch MotionEvent (supports pinch-to-zoom, two-finger rotate/tilt,
     * smooth dragging, and long-press) directly into the VirtualDisplay via Shizuku IInputManager.
     * Returns false if direct injection is unavailable so caller can fall back to shell input.
     */
    fun injectMotionEvent(
        sourceEvent: MotionEvent,
        viewWidth: Float,
        viewHeight: Float,
        displayWidth: Int,
        displayHeight: Int
    ): Boolean {
        val id = displayId
        if (id <= 0 || !isShizukuReady() || directInputUnavailable) return false
        if (!ensureDirectInputReady()) return false
        if (viewWidth <= 0f || viewHeight <= 0f || displayWidth <= 0 || displayHeight <= 0) return false

        val pointerCount = sourceEvent.pointerCount
        if (pointerCount <= 0) return false

        val props = Array(pointerCount) { i ->
            MotionEvent.PointerProperties().also { sourceEvent.getPointerProperties(i, it) }
        }
        val coords = Array(pointerCount) { i ->
            MotionEvent.PointerCoords().also {
                sourceEvent.getPointerCoords(i, it)
                it.x = ((it.x / viewWidth) * displayWidth).coerceIn(0f, displayWidth.toFloat())
                it.y = ((it.y / viewHeight) * displayHeight).coerceIn(0f, displayHeight.toFloat())
                if (it.pressure <= 0f) it.pressure = 1f
                if (it.size <= 0f) it.size = 1f
            }
        }

        val mapped = MotionEvent.obtain(
            sourceEvent.downTime,
            sourceEvent.eventTime,
            sourceEvent.action,
            pointerCount,
            props,
            coords,
            sourceEvent.metaState,
            sourceEvent.buttonState,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )

        inputExecutor.execute {
            try {
                cachedSetDisplayIdMethod?.invoke(mapped, id)
                cachedInjectMethod?.invoke(cachedInputManager, mapped, INJECT_ASYNC)
            } catch (t: Throwable) {
                Log.w("VirtualDisplay", "Direct injectInputEvent failed", t)
                directInputUnavailable = true
            } finally {
                runCatching { mapped.recycle() }
            }
        }
        return true
    }

    /**
     * Promotes [targetDisplayId] (and optionally [taskId]) to the system's top-focused display
     * via Shizuku IActivityTaskManager so InputMethodManager recognizes windows on that display
     * as the active served client without requiring an extra manual tap.
     */
    fun focusDisplay(targetDisplayId: Int, taskId: Int = -1): Boolean {
        if (targetDisplayId < 0 || !isShizukuReady()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "activity_task") as? IBinder ?: return false
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
            val atm = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: return false

            var succeeded = false
            if (taskId > 0) {
                val setFocusedTask = atm.javaClass.methods.firstOrNull { m ->
                    m.name == "setFocusedTask" && m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType
                }
                if (setFocusedTask != null) {
                    runCatching {
                        setFocusedTask.invoke(atm, taskId)
                        succeeded = true
                    }
                }
            }
            val focusTopTask = atm.javaClass.methods.firstOrNull { m ->
                m.name == "focusTopTask" && m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (focusTopTask != null) {
                runCatching {
                    focusTopTask.invoke(atm, targetDisplayId)
                    succeeded = true
                }
            }
            succeeded
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "focusDisplay($targetDisplayId, task=$taskId) failed", t)
            false
        }
    }

    /**
     * Queries whether the system IME is currently shown plus the latest client-originated
     * TYPE_SHOW entry on our VirtualDisplay from `dumpsys input_method`, so MainActivity can
     * detect Android 17's b/421886264 stuck-511 cancellation and pulse focus to recover it.
     */
    fun queryVirtualDisplayImeShowState(): VirtualImeShowState? {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return null
        val raw = runShizukuCmdWithOutput(
            arrayOf("sh", "-c", "dumpsys input_method | grep -E -A 3 'TYPE_SHOW|mInputShown='")
        )
        if (raw.isBlank()) return null
        return parseVirtualDisplayImeShowState(raw, id)
    }

    private fun ensureDirectInputReady(): Boolean {
        if (cachedInputManager != null && cachedInjectMethod != null && cachedSetDisplayIdMethod != null) {
            return true
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "input") as? IBinder ?: return false
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val im = asInterface.invoke(null, wrapped) ?: return false
            val injectMethod = im.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            val setDisplayId = InputEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
            cachedInputManager = im
            cachedInjectMethod = injectMethod
            cachedSetDisplayIdMethod = setDisplayId
            true
        } catch (t: Throwable) {
            Log.w("VirtualDisplay", "ensureDirectInputReady failed", t)
            directInputUnavailable = true
            false
        }
    }

    fun injectTap(x: Float, y: Float) {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(arrayOf("input", "-d", id.toString(), "tap", x.toInt().toString(), y.toInt().toString()))
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int = 180) {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(
            arrayOf(
                "input", "-d", id.toString(), "swipe",
                x1.toInt().toString(), y1.toInt().toString(),
                x2.toInt().toString(), y2.toInt().toString(),
                durationMs.toString()
            )
        )
    }

    fun injectBackKey() {
        val id = displayId
        if (id <= 0 || !isShizukuReady()) return
        runShizukuCmd(arrayOf("input", "-d", id.toString(), "keyevent", "4"))
    }

    data class VirtualImeShowRequest(
        val seq: Long,
        val timestampMs: Long,
        val packageName: String,
        val status: String,
        val phase: String
    ) {
        val isStuckFailure: Boolean
            get() = status == "STATUS_FAIL" || (
                status == "STATUS_CANCEL" && (
                    phase == "PHASE_CLIENT_REPORT_REQUESTED_VISIBLE_TYPES" ||
                        phase == "PHASE_SERVER_ALREADY_VISIBLE" ||
                        phase == "PHASE_SHELL_ANIMATION_RUNNING"
                    )
                )
    }

    data class VirtualImeShowState(
        val inputShown: Boolean,
        val latestShow: VirtualImeShowRequest?
    )

    data class ScreenOffDiagResult(
        val passed: Boolean,
        val summary: String,
        val fullReport: String
    )

    /**
     * Runs an automated bright -> screen-off (4s) -> wake diagnostic via Shizuku shell to verify
     * whether the VirtualDisplay stays ON (via FLAG_NEVER_BLANK / own DisplayGroup) and keeps Amap
     * alive when the phone screen is turned off.
     */
    fun runScreenOffDiagnostic(): ScreenOffDiagResult {
        val targetId = displayId
        if (!isShizukuReady()) {
            return ScreenOffDiagResult(
                passed = false,
                summary = "Shizuku 未就绪，无法执行息屏诊断。",
                fullReport = "ERROR: Shizuku not ready"
            )
        }
        if (targetId <= 0) {
            return ScreenOffDiagResult(
                passed = false,
                summary = "虚拟屏尚未创建，请先启动虚拟屏后重试。",
                fullReport = "ERROR: VirtualDisplay not active (displayId=$targetId)"
            )
        }

        val script = """
            echo "=== 0. BRIGHT DISPLAY ==="
            dumpsys display | grep -E 'DisplayDeviceInfo\{"NS125LA-CastDisplay"|mDisplayId=0$|mDisplayId=$targetId$|mDisplayGroupId=|mFlags=|displayId $targetId,' | grep -v 'BrightnessEvent' | head -n 45
            echo "=== 0.5 DISPLAY GROUPS ==="
            dumpsys display | grep -A 8 'Display Groups:' | head -n 16
            input keyevent 223
            sleep 4
            echo "=== 1. DIM DISPLAY ==="
            dumpsys display | grep -E 'DisplayDeviceInfo\{"NS125LA-CastDisplay"|DisplayDeviceInfo\{"内置屏幕"|mDisplayId=0$|mDisplayId=$targetId$|mDisplayGroupId=|mState=' | grep -v 'BrightnessEvent' | head -n 40
            echo "=== 2. POWER ==="
            dumpsys power | grep -iE 'mWakefulness|powerGroupId|Power Group' | head -n 20
            echo "=== 3. SF ==="
            dumpsys SurfaceFlinger | grep -iE -A 4 'NS125LA-CastDisplay|LayerStack=$targetId$' | head -n 30
            echo "=== 4. WINDOWS ==="
            dumpsys window windows | grep -iE -B 1 -A 2 'mDisplayId=$targetId |displayId=$targetId,' | head -n 30
            echo "=== 5. ACTIVITY ==="
            dumpsys activity activities | awk 'index(${'$'}0, "Display #$targetId"){p=1} index(${'$'}0, "Display #") && index(${'$'}0, "Display #$targetId")==0{p=0} p' | head -n 40
            echo "=== 6. WIN DETAIL ==="
            dumpsys window windows | grep -A 24 'mDisplayId=$targetId ' | head -n 80
            input keyevent 224
        """.trimIndent()

        val rawOutput = runShizukuCmdWithOutput(arrayOf("sh", "-c", script))

        val brightSection = rawOutput.substringAfter("=== 0. BRIGHT DISPLAY ===", "")
            .substringBefore("=== 0.5 DISPLAY GROUPS ===")
        val dimSection = rawOutput.substringAfter("=== 1. DIM DISPLAY ===", "")
            .substringBefore("=== 2. POWER ===")
        val sfSection = rawOutput.substringAfter("=== 3. SF ===", "")
            .substringBefore("=== 4. WINDOWS ===")
        val winSection = rawOutput.substringAfter("=== 4. WINDOWS ===", "")
            .substringBefore("=== 5. ACTIVITY ===")
        val actSection = rawOutput.substringAfter("=== 5. ACTIVITY ===", "")
            .substringBefore("=== 6. WIN DETAIL ===")
        val winDetail = rawOutput.substringAfter("=== 6. WIN DETAIL ===", "")

        val brightVdLine = brightSection.lines().firstOrNull { it.contains("DisplayDeviceInfo") && it.contains("NS125LA-CastDisplay") }.orEmpty()
        val dimVdLine = dimSection.lines().firstOrNull { it.contains("DisplayDeviceInfo") && it.contains("NS125LA-CastDisplay") }.orEmpty()

        val hasNeverBlank = brightVdLine.contains("FLAG_NEVER_BLANK")
        val hasPrivate = brightVdLine.contains("FLAG_PRIVATE")
        val hasOwnGroupFlag = brightVdLine.contains("FLAG_OWN_DISPLAY_GROUP")
        val hasAlwaysUnlocked = brightVdLine.contains("FLAG_ALWAYS_UNLOCKED")

        val brightGroupId = Regex("displayId\\s+$targetId,\\s*displayGroupId\\s+(\\d+)")
            .find(brightSection)?.groupValues?.getOrNull(1)
            ?: Regex("mDisplayId=$targetId\\s*\\n\\s*mDisplayGroupId=(\\d+)")
                .find(brightSection)?.groupValues?.getOrNull(1)
            ?: "未知"

        val dimVdState = Regex("state\\s+([A-Z_]+)").find(dimVdLine)?.groupValues?.getOrNull(1) ?: "未知"
        val sfPowerMode = Regex("powerMode=([A-Za-z_]+)").find(sfSection)?.groupValues?.getOrNull(1) ?: "未知"
        val hasAmapWin = winSection.contains("com.autonavi.minimap")
        val amapZeroAlpha = winSection.contains("alpha=0.0") && !winSection.contains("NewMapActivity")

        val displaySleeping = actSection.contains("mSleeping=true") || actSection.contains("isSleeping=true")
        val hasSurface = winDetail.contains("mHasSurface=true")
        val surfaceDestroyed = winDetail.contains("mHasSurface=false") && !hasSurface
        val contentGone = displaySleeping || surfaceDestroyed
        val powerHeld = dimVdState == "ON" && !sfPowerMode.equals("Doze", ignoreCase = true) &&
            !sfPowerMode.equals("Off", ignoreCase = true)
        val passed = powerHeld && !contentGone

        val deviceInfo = describeDevice()
        val verdict = when {
            passed -> "✅ 通过：息屏 4 秒后虚拟屏保持 ON（未进入 DOZE）"
            contentGone -> "❌ 异常：息屏后虚拟屏电源仍为 $dimVdState，但高德图层已停止（sleeping=$displaySleeping, surface=${if (surfaceDestroyed) "已销毁" else "仍在"}）"
            else -> "❌ 异常：息屏后虚拟屏状态=$dimVdState, SF powerMode=$sfPowerMode"
        }

        val summary = buildString {
            appendLine(verdict)
            appendLine("机型：$deviceInfo")
            appendLine("虚拟屏 ID：$targetId  |  DisplayGroupId：$brightGroupId")
            appendLine("关键标志：NEVER_BLANK=${if (hasNeverBlank) "有" else "无"} / PRIVATE=${if (hasPrivate) "有" else "无"} / OWN_GROUP=${if (hasOwnGroupFlag) "有" else "无"} / ALWAYS_UNLOCKED=${if (hasAlwaysUnlocked) "有" else "无"}")
            appendLine("息屏后虚拟屏 state：$dimVdState  |  SF powerMode：$sfPowerMode")
            append("息屏后高德窗口：${if (hasAmapWin) (if (amapZeroAlpha) "仅见隐藏窗口(alpha=0)" else "存活") else "未检测到"}")
            if (contentGone) {
                appendLine()
                append("息屏后活动栈：${if (displaySleeping) "已休眠" else "未标休眠"}，窗口表面：${if (surfaceDestroyed) "已销毁" else if (hasSurface) "仍在" else "未知"}")
            } else if (!hasAlwaysUnlocked && brightGroupId == "0" && hasNeverBlank) {
                appendLine()
                append("风险：主屏组且无 ALWAYS_UNLOCKED，息屏后图层可能被清成黑屏")
            }
        }

        val fullReport = buildString {
            appendLine("========== NS125LA 息屏投屏诊断报告 ==========")
            appendLine(summary)
            appendLine()
            appendLine("---------- 原始系统快照 ----------")
            appendLine(rawOutput.ifBlank { "(Shizuku 命令无输出)" })
            appendLine("==============================================")
        }

        onLog?.invoke("息屏诊断完成: $verdict (id=$targetId, group=$brightGroupId, NEVER_BLANK=$hasNeverBlank, dimState=$dimVdState, sf=$sfPowerMode)")
        return ScreenOffDiagResult(passed = passed, summary = summary, fullReport = fullReport)
    }

    private fun logActualDisplayFlags(id: Int) {
        inspectDisplayFlags(id, "NORMAL")
    }

    private fun inspectDisplayFlags(id: Int, modeTag: String): ActualDisplayFlags? {
        if (id <= 0 || !isShizukuReady()) return null
        val raw = runShizukuCmdWithOutput(
            arrayOf(
                "sh", "-c",
                "dumpsys display | grep -E 'NS125LA-CastDisplay|mDisplayId=$id\$|mDisplayGroupId=' | grep -v BrightnessEvent | head -n 40"
            )
        )
        val parsed = parseActualDisplayFlags(id, raw)
        if (parsed == null) {
            onLog?.invoke("虚拟屏实际标志 ($modeTag, id=$id)：dumpsys 未找到该屏")
            return null
        }
        fun yn(v: Boolean) = if (v) "有" else "无"
        val groupLabel = parsed.groupId?.toString() ?: "未知"
        onLog?.invoke(
            "虚拟屏实际标志 ($modeTag, id=$id) state=${parsed.state} group=$groupLabel " +
                "NEVER_BLANK=${yn(parsed.hasNeverBlank)} PRIVATE=${yn(parsed.hasPrivate)} " +
                "OWN_GROUP=${yn(parsed.hasOwnGroup)} ALWAYS_UNLOCKED=${yn(parsed.hasAlwaysUnlocked)} " +
                "TRUSTED=${yn(parsed.hasTrusted)} screenOffSafe=${parsed.isScreenOffSafe}"
        )
        return parsed
    }

    private data class ShellResult(val exitCode: Int, val output: String)

    private fun runShizukuCmdResult(cmd: Array<String>): ShellResult {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, cmd, null, null) as Process
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            val exitCode = proc.waitFor()
            val output = if (stderr.isNotBlank()) "$stdout\n$stderr" else stdout
            ShellResult(exitCode, output.trim())
        } catch (t: Throwable) {
            ShellResult(-1, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun runShizukuCmdWithOutput(cmd: Array<String>): String {
        val result = runShizukuCmdResult(cmd)
        return if (result.exitCode == 0) result.output else "${result.output}\n[exit ${result.exitCode}]"
    }

    private fun compactShellOutput(raw: String): String {
        return raw.replace(Regex("\\s+"), " ").trim().take(160).ifBlank { "无输出" }
    }

    private fun sectionAfter(dump: String, marker: String): String {
        val start = dump.indexOf(marker)
        if (start < 0) return ""
        val end = dump.indexOf("\nDisplay:", start + marker.length).let { found ->
            if (found < 0) (start + 8000).coerceAtMost(dump.length) else found
        }
        return dump.substring(start, end)
    }

    private fun sectionAround(dump: String, marker: String): String {
        val start = dump.indexOf(marker)
        if (start < 0) return ""
        return dump.substring((start - 400).coerceAtLeast(0), (start + 5000).coerceAtMost(dump.length))
    }

    private fun firstMatch(text: String, pattern: String): String? {
        if (text.isEmpty()) return null
        return Regex(pattern).find(text)?.groupValues?.getOrNull(1)
    }

    private fun runShizukuCmd(cmd: Array<String>): Boolean {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, cmd, null, null) as Process
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission(requestCode: Int = 1001): Boolean {
        return try {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile
    private var lastLaunchedPackage: String? = null

    private val fullscreenCompatPackages = mutableSetOf<String>()

    /**
     * Portrait-locked map apps get letterboxed on the landscape virtual display.
     * Android 14–16 can still be pushed through with compat overrides. Android 17
     * only honors OVERRIDE_ANY_ORIENTATION_TO_USER on the default large screen, so
     * the virtual display itself has to ignore activity size restrictions.
     */
    private fun ensureNavAppFillsDisplay(packageName: String) {
        if (!isShizukuReady() || packageName.isBlank()) return
        val alreadyApplied = synchronized(fullscreenCompatPackages) {
            packageName in fullscreenCompatPackages
        }
        val changes = listOf("OVERRIDE_ANY_ORIENTATION_TO_USER", "FORCE_RESIZE_APP")
        val failures = mutableListOf<String>()
        for (change in changes) {
            val cmd = if (alreadyApplied) {
                arrayOf("am", "compat", "enable", "--no-kill", change, packageName)
            } else {
                arrayOf("am", "compat", "enable", change, packageName)
            }
            val result = runShizukuCmdResult(cmd)
            if (result.exitCode != 0) {
                failures += "$change rc=${result.exitCode} ${compactShellOutput(result.output)}"
            }
        }
        if (failures.isEmpty()) {
            val firstSuccess = synchronized(fullscreenCompatPackages) {
                fullscreenCompatPackages.add(packageName)
            }
            if (firstSuccess) {
                onLog?.invoke(
                    when {
                        displayIgnoresActivitySizeRestrictions && virtualDisplayResizeApiEnabled ->
                            "已让虚拟屏忽略 $packageName 的横竖屏限制"
                        Build.VERSION.SDK_INT >= ANDROID_17_SDK ->
                            "已下发兼容覆盖，但安卓 17 的虚拟屏不再靠它铺满"
                        else ->
                            "已允许 $packageName 在横屏虚拟屏铺满"
                    }
                )
            }
        } else if (displayIgnoresActivitySizeRestrictions && virtualDisplayResizeApiEnabled) {
            onLog?.invoke("兼容覆盖未生效，横屏铺满改由虚拟屏忽略尺寸限制")
        } else {
            synchronized(fullscreenCompatPackages) {
                fullscreenCompatPackages.remove(packageName)
            }
            onLog?.invoke("横屏铺满失败 $packageName: ${failures.joinToString(" | ")}")
        }
    }

    /**
     * Launches a navigation app (e.g. Amap / Baidu / Tencent) onto the VirtualDisplay.
     */
    fun launchAppOnVirtualDisplay(
        packageName: String = "com.autonavi.minimap",
        fallbackActivity: String? = "com.autonavi.map.activity.SplashActivity"
    ): Boolean {
        val targetDisplayId = displayId
        if (targetDisplayId <= 0) return false
        lastLaunchedPackage = packageName
        ensureNavAppFillsDisplay(packageName)

        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: if (!fallbackActivity.isNullOrBlank()) {
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(packageName, fallbackActivity)
                }
            } else {
                null
            }
        launchIntent?.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )

        if (isShizukuReady()) {
            val comp = launchIntent?.component?.flattenToShortString()
                ?: fallbackActivity?.let { "$packageName/$it" }
            if (comp != null && launchViaShizukuShell(comp, targetDisplayId)) return true
            if (runShizukuCmd(
                    arrayOf(
                        "am", "start",
                        "--display", targetDisplayId.toString(),
                        "--activity-exclude-from-recents",
                        "--activity-single-top",
                        "-a", "android.intent.action.MAIN",
                        "-c", "android.intent.category.LAUNCHER",
                        packageName
                    )
                )
            ) {
                return true
            }
        }

        if (launchIntent != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val options = ActivityOptions.makeBasic().apply {
                setLaunchDisplayId(targetDisplayId)
            }
            return try {
                context.startActivity(launchIntent, options.toBundle())
                true
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }

    private fun launchViaShizukuShell(component: String, targetDisplayId: Int): Boolean {
        if (!isShizukuReady()) return false
        val cmd = arrayOf(
            "am", "start",
            "--display", targetDisplayId.toString(),
            "--activity-exclude-from-recents",
            "--activity-single-top",
            "-n", component
        )
        return runShizukuCmd(cmd)
    }

    fun release(blocking: Boolean = false) {
        val vd = virtualDisplay
        val idm = shizukuDisplayManager
        val cb = shizukuDisplayCallback
        val vdev = shizukuVirtualDevice
        val id = displayId
        virtualDisplay = null
        shizukuDisplayManager = null
        shizukuDisplayCallback = null
        shizukuVirtualDevice = null
        shizukuVirtualDeviceToken = null
        shizukuDisplayId = -1
        appliedOrientationKey = null
        displayIgnoresActivitySizeRestrictions = false
        if (vd == null && (idm == null || cb == null) && vdev == null) return

        val cleanup: () -> Unit = {
            if (id > 0 && isShizukuReady()) {
                // Stop active navigation app before releasing the VirtualDisplay so Android does not
                // reparent its task back onto the phone's main display.
                val pkgToStop = lastLaunchedPackage ?: "com.autonavi.minimap"
                runShizukuCmd(arrayOf("am", "force-stop", pkgToStop))
            }
            if (idm != null && cb != null) {
                runCatching {
                    val cbInterface = Class.forName("android.hardware.display.IVirtualDisplayCallback")
                    val rel = idm.javaClass.getMethod("releaseVirtualDisplay", cbInterface)
                    rel.invoke(idm, cb)
                }
            }
            closeVirtualDeviceQuietly(vdev)
            runCatching { vd?.release() }
            Unit
        }
        if (blocking) {
            cleanup()
        } else {
            Thread(cleanup, "VirtualDisplayRelease").start()
        }
    }

    companion object {
        internal data class ActualDisplayFlags(
            val displayId: Int,
            val state: String,
            val groupId: Int?,
            val hasNeverBlank: Boolean,
            val hasPrivate: Boolean,
            val hasOwnGroup: Boolean,
            val hasAlwaysUnlocked: Boolean,
            val hasTrusted: Boolean
        ) {
            /**
             * Confirmed unsafe only when the system placed our display into main Group 0
             * AND stripped FLAG_NEVER_BLANK (e.g. Honor MagicOS 11 when OWN_DISPLAY_GROUP is set).
             */
            val isScreenOffSafe: Boolean
                get() = hasNeverBlank || groupId != 0

            /**
             * True when phone sleep would blank the cast: the virtual display stays in the
             * default group, keeps power via NEVER_BLANK, but keyguard still applies because
             * ALWAYS_UNLOCKED was stripped. Display.state stays ON while the layers are cleared.
             */
            fun blanksWhenPhoneSleeps(): Boolean {
                return groupId == 0 && hasNeverBlank && !hasAlwaysUnlocked
            }

            /**
             * Phone sleep keeps updating the cast only when this display is outside the default
             * group, or it both stays powered and ignores the keyguard.
             */
            fun keepsPictureWhilePhoneSleeps(): Boolean {
                val separateGroup = groupId != null && groupId != 0
                return separateGroup || (hasNeverBlank && hasAlwaysUnlocked)
            }
        }

        internal fun parseVirtualDisplayImeShowState(
            raw: String,
            targetDisplayId: Int
        ): VirtualImeShowState? {
            if (targetDisplayId <= 0 || raw.isBlank()) return null
            val inputShown = Regex("mInputShown=(true|false)")
                .findAll(raw)
                .lastOrNull()
                ?.groupValues
                ?.getOrNull(1) == "true"

            val headerRegex = Regex("#(\\d+)\\s+TYPE_SHOW\\s+-\\s+(STATUS_[A-Z_]+)\\s+-\\s+([^:\\s]+):")
            val timestampRegex = Regex("timestamp=(\\d+)")
            val phaseRegex = Regex("\\b(PHASE_[A-Z0-9_]+)\\b")
            val displayRegex = Regex("\\bdisplayId=$targetDisplayId\\b")

            val lines = raw.lines()
            var best: VirtualImeShowRequest? = null
            var idx = 0
            while (idx < lines.size) {
                val header = headerRegex.find(lines[idx])
                if (header != null) {
                    val seq = header.groupValues[1].toLongOrNull()
                    val status = header.groupValues[2]
                    val pkg = header.groupValues[3]
                    val blockEnd = minOf(lines.size, idx + 5)
                    val blockLines = mutableListOf(lines[idx])
                    var nextIdx = idx + 1
                    while (nextIdx < blockEnd) {
                        val line = lines[nextIdx]
                        if (line.trim() == "--" || headerRegex.containsMatchIn(line)) break
                        blockLines += line
                        nextIdx++
                    }
                    val block = blockLines.joinToString("\n")
                    if (seq != null &&
                        block.contains("ORIGIN_CLIENT") &&
                        displayRegex.containsMatchIn(block)
                    ) {
                        val ts = timestampRegex.find(block)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                        val phase = phaseRegex.find(block)?.groupValues?.getOrNull(1).orEmpty()
                        if (best == null || seq > best.seq) {
                            best = VirtualImeShowRequest(
                                seq = seq,
                                timestampMs = ts,
                                packageName = pkg,
                                status = status,
                                phase = phase
                            )
                        }
                    }
                    idx = nextIdx
                } else {
                    idx++
                }
            }
            return VirtualImeShowState(inputShown = inputShown, latestShow = best)
        }

        internal fun parseActualDisplayFlags(id: Int, raw: String): ActualDisplayFlags? {
            val vdLines = raw.lines().filter { it.contains("NS125LA-CastDisplay") }
            if (vdLines.isEmpty()) return null
            val deviceLine = vdLines.firstOrNull { it.contains("DisplayDeviceInfo") } ?: vdLines.first()
            val combined = vdLines.joinToString("\n")

            val groupId = Regex("displayId\\s+$id,\\s*displayGroupId\\s+(\\d+)")
                .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("mDisplayId=$id\\s*\\n(?:[^\\n]*\\n){0,4}?\\s*mDisplayGroupId=(\\d+)")
                    .find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

            val state = Regex("state\\s+([A-Z_]+)").find(deviceLine)?.groupValues?.getOrNull(1) ?: "未知"
            return ActualDisplayFlags(
                displayId = id,
                state = state,
                groupId = groupId,
                hasNeverBlank = combined.contains("FLAG_NEVER_BLANK"),
                hasPrivate = combined.contains("FLAG_PRIVATE"),
                hasOwnGroup = combined.contains("FLAG_OWN_DISPLAY_GROUP"),
                hasAlwaysUnlocked = combined.contains("FLAG_ALWAYS_UNLOCKED"),
                hasTrusted = combined.contains("FLAG_TRUSTED")
            )
        }

        fun describeDevice(): String {
            val extras = listOf(
                "hw_sc.build.platform.version",
                "ro.build.version.emui"
            ).mapNotNull { key ->
                readSystemProperty(key).takeIf { it.isNotBlank() }?.let { "$key=$it" }
            }
            return buildString {
                append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                append(" (Android ").append(Build.VERSION.RELEASE)
                append(" / API ").append(Build.VERSION.SDK_INT).append(')')
                if (Build.DISPLAY.isNotBlank()) append(" build=").append(Build.DISPLAY)
                if (extras.isNotEmpty()) append(' ').append(extras.joinToString(" "))
            }
        }

        private fun readSystemProperty(key: String): String {
            return runCatching {
                val cls = Class.forName("android.os.SystemProperties")
                cls.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, key, "") as? String
            }.getOrNull().orEmpty()
        }

        internal fun parseCdmAssociationId(
            listOutput: String,
            packageName: String,
            macAddress: String
        ): Int? {
            var fallbackId: Int? = null
            for (line in listOutput.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (!trimmed.contains(packageName, ignoreCase = false)) continue
                val parsedId = Regex("^(\\d+)\\b").find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("\\bid=(\\d+)\\b").find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: continue
                if (trimmed.contains(macAddress, ignoreCase = true)) {
                    return parsedId
                }
                if (fallbackId == null) {
                    fallbackId = parsedId
                }
            }
            return fallbackId
        }

        // Hidden DisplayManager flags
        private const val SHELL_CDM_MAC_ADDRESS = "02:00:4e:53:12:5a"
        private const val VIRTUAL_DISPLAY_FLAG_CAN_SHOW_WITH_INSECURE_KEYGUARD = 1 shl 5
        private const val VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
        private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
        private const val ANDROID_16_SDK = 36
        private const val ANDROID_17_SDK = 37
        private const val DISPLAY_IME_POLICY_FALLBACK_DISPLAY = 1
        private const val DISPLAY_IME_POLICY_HIDE = 2
        private const val INJECT_ASYNC = 0
        private const val INJECT_WAIT_FOR_FINISH = 2
    }
}
