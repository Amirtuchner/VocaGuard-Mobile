package io.vocaguard

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.tenjin.android.TenjinSDK
import io.vocaguard.service.ServerDetectionManager
import io.vocaguard.service.VocaGuardSipManager

class VocaGuardApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        // Load registration prefs before SIP so credentials are available at init time
        ServerDetectionManager.init(this)
        // Keep SIP endpoint registered so Asterisk can reach us immediately when a call is
        // accepted — but only once the user has an account. Starting the Linphone core
        // loads its native libraries on the main thread (~15 s measured on a fresh
        // emulator install, 2026-12-03); on a new install that froze the first screen
        // behind the permission prompts and Android killed the app as not responding
        // (partner report: "crashes at the permissions step"). Before registration
        // there are no credentials to use anyway; registration calls
        // VocaGuardSipManager.reinitialize(), which starts the core then.
        if (ServerDetectionManager.isRegistered()) {
            VocaGuardSipManager.initialize(this)
        }
        // Daily server check-in that follows DID changes. Scheduled on every process
        // start (incoming-call push, boot, update), not only when the UI opens.
        // KEEP policy → no-op if already scheduled.
        io.vocaguard.service.DidSyncWorker.schedule(this)
        // Weekly "VocaGuard checked N calls" (or "no calls — check forwarding").
        io.vocaguard.service.WeeklySummaryWorker.schedule(this)

        // Tenjin attribution core events. connect() sends the Install event (first
        // ever call) and an App Open event (each call). Calling it from
        // ProcessLifecycleOwner's ON_START fires it on every app foreground — not just
        // cold starts — so App Open counts are accurate (Tenjin's required setup).
        // Skipped if no API key is configured (local.properties: tenjin_api_key=...).
        if (BuildConfig.TENJIN_API_KEY.isNotEmpty()) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    try {
                        val tenjin = TenjinSDK.getInstance(this@VocaGuardApplication, BuildConfig.TENJIN_API_KEY)
                        // Tell Tenjin the install source is Google Play (otherwise it logs
                        // "source_app_store=unspecified", hurting attribution accuracy).
                        tenjin.setAppStore(TenjinSDK.AppStoreType.googleplay)
                        tenjin.connect()
                    } catch (e: Exception) {
                        Log.w("VocaGuardApp", "Tenjin connect failed: ${e.message}")
                    }
                }
            })
        }
    }
}
