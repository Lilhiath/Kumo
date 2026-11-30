package com.example.tuio.net

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/**
 * Can Kumo receive messages with the screen off? Without a server there are no "push"
 * notifications: the app must stay alive in the background, and several Android (or phone maker)
 * settings can stop it. Here we check everything that can be checked and open the right setting
 * to fix it.
 */
object BackgroundHealth {

    enum class Check {
        /** Android battery optimization (Doze): Kumo must be exempted from it. */
        BATTERY,
        /** Background usage restricted by the user or by Android ("Restricted"). */
        RESTRICTED,
        /** Notifications disabled: messages arrive but the user doesn't know. */
        NOTIFICATIONS,
        /** Extra battery saver from the maker (Xiaomi, Huawei, Samsung...): not verifiable, the user confirms it. */
        MAKER,
    }

    class Status(val check: Check, val ok: Boolean)

    /** All checks. [makerDone] = the user confirmed they fixed the maker's one. */
    fun checks(context: Context, makerDone: Boolean): List<Status> = buildList {
        val pm = context.getSystemService(PowerManager::class.java)
        add(Status(Check.BATTERY, pm?.isIgnoringBatteryOptimizations(context.packageName) != false))

        val am = context.getSystemService(ActivityManager::class.java)
        var restricted = am?.isBackgroundRestricted == true
        if (Build.VERSION.SDK_INT >= 30) {
            val usm = context.getSystemService(UsageStatsManager::class.java)
            if (usm?.appStandbyBucket == UsageStatsManager.STANDBY_BUCKET_RESTRICTED) restricted = true
        }
        add(Status(Check.RESTRICTED, !restricted))

        add(Status(Check.NOTIFICATIONS, NotificationManagerCompat.from(context).areNotificationsEnabled()))

        if (makerName() != null) add(Status(Check.MAKER, makerDone))
    }

    fun hasProblems(context: Context, makerDone: Boolean) = checks(context, makerDone).any { !it.ok }

    /**
     * Maker name if the phone has its own battery saver, on top of Android's, known for killing
     * background apps (see dontkillmyapp.com). null = stock Android.
     */
    fun makerName(): String? {
        val m = (Build.MANUFACTURER ?: "").lowercase()
        return MAKERS.firstOrNull { m.contains(it) }?.let { Build.MANUFACTURER.replaceFirstChar(Char::titlecase) }
    }

    /** Opens the setting that fixes the check. false = no screen available. */
    fun open(context: Context, check: Check): Boolean {
        val pkg = context.packageName
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        val candidates = when (check) {
            Check.BATTERY -> listOf(
                // Direct dialog "Let Kumo stay active?": one tap and done.
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                details,
            )
            // App info → Battery → "Unrestricted".
            Check.RESTRICTED -> listOf(details)
            Check.NOTIFICATIONS -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
                details,
            )
            Check.MAKER -> MAKER_SCREENS.map { (p, c) -> Intent().setComponent(ComponentName(p, c)) } + details
        }
        for (intent in candidates) {
            val ok = runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
            if (ok) return true
        }
        return false
    }

    private val MAKERS = listOf(
        "xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "realme", "oneplus", "vivo", "iqoo",
        "samsung", "asus", "meizu", "letv", "tecno", "infinix", "itel", "blackview", "ulefone", "wiko",
    )

    /** Makers' "autostart / protected apps" screens: try the first one that exists. */
    private val MAKER_SCREENS = listOf(
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
        "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
        "com.asus.mobilemanager" to "com.asus.mobilemanager.autostart.AutoStartActivity",
        "com.letv.android.letvsafe" to "com.letv.android.letvsafe.AutobootManageActivity",
        "com.meizu.safe" to "com.meizu.safe.security.SHOW_APPSEC",
        "com.transsion.phonemaster" to "com.cyin.himgr.autostart.AutoStartActivity",
    )
}
