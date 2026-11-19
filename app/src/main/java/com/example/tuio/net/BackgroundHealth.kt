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
 * Può Kumo ricevere i messaggi a schermo spento? Senza server non esistono notifiche "push":
 * l'app deve restare attiva in background, e diverse impostazioni di Android (o del produttore
 * del telefono) possono fermarla. Qui si controlla tutto ciò che si può controllare e si apre
 * l'impostazione giusta per sistemarlo.
 */
object BackgroundHealth {

    enum class Check {
        /** Ottimizzazione batteria di Android (Doze): Kumo deve esserne escluso. */
        BATTERY,
        /** Uso in background limitato dall'utente o da Android ("Con restrizioni"). */
        RESTRICTED,
        /** Notifiche disattivate: i messaggi arrivano ma l'utente non lo sa. */
        NOTIFICATIONS,
        /** Risparmio energetico aggiuntivo del produttore (Xiaomi, Huawei, Samsung...): non verificabile, lo conferma l'utente. */
        MAKER,
    }

    class Status(val check: Check, val ok: Boolean)

    /** Tutti i controlli. [makerDone] = l'utente ha confermato di aver sistemato quello del produttore. */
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
     * Nome del produttore se il telefono ha un risparmio energetico suo, oltre a quello di Android,
     * noto per chiudere le app in background (vedi dontkillmyapp.com). null = Android standard.
     */
    fun makerName(): String? {
        val m = (Build.MANUFACTURER ?: "").lowercase()
        return MAKERS.firstOrNull { m.contains(it) }?.let { Build.MANUFACTURER.replaceFirstChar(Char::titlecase) }
    }

    /** Apre l'impostazione che sistema il controllo. false = nessuna schermata disponibile. */
    fun open(context: Context, check: Check): Boolean {
        val pkg = context.packageName
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        val candidates = when (check) {
            Check.BATTERY -> listOf(
                // Finestra diretta "Consentire a Kumo di restare attivo?": un tocco e fatto.
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                details,
            )
            // Info app → Batteria → "Senza restrizioni".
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

    /** Schermate "avvio automatico / app protette" dei produttori: si prova la prima che esiste. */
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
