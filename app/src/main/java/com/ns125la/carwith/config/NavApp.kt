package com.ns125la.carwith.config

import android.content.Context

/**
 * Supported navigation apps that can be launched onto the off-screen VirtualDisplay,
 * ordered by default auto-detection priority: Amap -> Baidu -> Tencent -> Amap Auto.
 */
enum class NavApp(
    val packageName: String,
    val displayName: String,
    val fallbackActivity: String? = null
) {
    AMAP(
        packageName = "com.autonavi.minimap",
        displayName = "高德地图",
        fallbackActivity = "com.autonavi.map.activity.SplashActivity"
    ),
    BAIDU(
        packageName = "com.baidu.BaiduMap",
        displayName = "百度地图",
        fallbackActivity = "com.baidu.baidumaps.WelcomeScreen"
    ),
    TENCENT(
        packageName = "com.tencent.map",
        displayName = "腾讯地图",
        fallbackActivity = "com.tencent.map.WelcomeActivity"
    ),
    AMAP_AUTO(
        packageName = "com.autonavi.amapauto",
        displayName = "高德车机版",
        fallbackActivity = "com.autonavi.amapauto.MainMapActivity"
    );

    companion object {
        val PRIORITY_ORDER: List<NavApp> = listOf(AMAP, BAIDU, TENCENT, AMAP_AUTO)

        fun fromPackage(pkg: String?): NavApp? =
            PRIORITY_ORDER.firstOrNull { it.packageName == pkg }

        fun isInstalled(context: Context, app: NavApp): Boolean {
            return runCatching {
                val pm = context.packageManager
                pm.getLaunchIntentForPackage(app.packageName) != null ||
                    pm.getPackageInfo(app.packageName, 0) != null
            }.getOrDefault(false)
        }

        fun installedApps(context: Context): List<NavApp> =
            PRIORITY_ORDER.filter { isInstalled(context, it) }

        /**
         * Resolves the active navigation app:
         * 1) User's saved choice if still installed.
         * 2) Otherwise first installed app in priority order: Amap -> Baidu -> Tencent -> Amap Auto.
         * 3) Falls back to AMAP if none of them are installed.
         */
        fun resolveActive(context: Context, preferredPackage: String?): NavApp {
            val preferred = fromPackage(preferredPackage)
            if (preferred != null && isInstalled(context, preferred)) {
                return preferred
            }
            return installedApps(context).firstOrNull() ?: AMAP
        }
    }
}
