package io.vocaguard.ui

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Xiaomi / Redmi / POCO "Autostart" (2026-12-30). With it off, MIUI / HyperOS holds back
 * high-priority pushes once the app has been swiped away or killed, so calls don't
 * ring: user …9799 (Redmi Note 10) missed three calls in a row, the pushes arrived only
 * when the phone woke up, and they left with "no ring". Android's battery exemption
 * doesn't cover it; it's a separate MIUI switch.
 */
object XiaomiAutostart {
    private const val TAG = "XiaomiAutostart"
    private const val PREFS = "vg_autostart"
    private const val KEY_CONFIRMED = "confirmed"
    /** MIUI's private AppOps op for Autostart (0 = allowed, 1 = blocked). */
    private const val OP_AUTO_START = 10008

    val isXiaomi: Boolean by lazy {
        listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.lowercase() in setOf("xiaomi", "redmi", "poco")
        }
    }

    /** true = on, false = off, null = the phone doesn't say. */
    fun state(context: Context): Boolean? {
        if (!isXiaomi) return true
        return try {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val m = AppOpsManager::class.java.getMethod("checkOpNoThrow",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
            when (m.invoke(ops, OP_AUTO_START, Process.myUid(), context.packageName) as Int) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> false
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Autostart state unknown: ${e.message}")
            null
        }
    }

    /** On, or the phone can't tell and the user has been to the setting once. */
    fun isOk(context: Context): Boolean = when (state(context)) {
        true -> true
        false -> false
        null -> context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CONFIRMED, false)
    }

    /** After a visit to the setting: when the phone can't report the switch, trust the visit. */
    fun onReturnedFromSettings(context: Context) {
        if (state(context) == null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_CONFIRMED, true).apply()
        }
        Log.i(TAG, "Back from Autostart settings: state=${state(context)}")
    }

    /** Screens to try in order: MIUI's Autostart list, its intent action, then App info
     *  (which has an "Autostart" switch on MIUI / HyperOS). */
    fun intents(context: Context): List<Intent> = listOf(
        Intent().setComponent(ComponentName("com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)),
    )

    /** Opens the first screen that exists; false if none could be opened. */
    fun open(context: Context, launch: (Intent) -> Unit = { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }): Boolean {
        for (i in intents(context)) {
            try { launch(i); return true } catch (e: Exception) {
                Log.w(TAG, "Can't open ${i.component ?: i.action}: ${e.message}")
            }
        }
        return false
    }
}
