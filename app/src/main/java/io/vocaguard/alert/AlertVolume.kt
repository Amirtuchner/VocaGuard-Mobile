package io.vocaguard.alert

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.vocaguard.data.DetectionSettings
import kotlin.math.roundToInt

/**
 * Volume of the spoken warning and alert tones (2026-12-15 user report: the voice
 * alert was far too loud and the volume keys didn't lower it).
 *
 * Alerts play on the ALARM stream so they're heard over a SIP call. They used to
 * force that stream to MAX and never restore it (which also left the user's alarm
 * clock at full volume), while the call screen's volume keys only changed the call
 * volume. Now:
 *  - an alert plays at a remembered level ([DetectionSettings.alertVolume], default 50%);
 *  - volume keys pressed while an alert is playing change that level, and it is kept
 *    for next time;
 *  - the alarm stream goes back to the user's own level when the alert ends.
 */
object AlertVolume {
    private const val TAG = "AlertVolume"
    private const val STREAM = AudioManager.STREAM_ALARM
    /** Never quieter than this: a warning nobody hears is useless. */
    private const val MIN_FRACTION = 0.15f
    /** Restore even if TTS never reports the end (engine killed, etc.). */
    private const val FALLBACK_RESTORE_MS = 30_000L
    private const val RESTORE_DELAY_MS = 600L

    private val main = Handler(Looper.getMainLooper())
    private var savedVolume: Int? = null
    private val restoreRunnable = Runnable { restoreNow() }
    private var appContext: Context? = null

    /** True while an alert is playing (volume keys then adjust the alert). */
    @Volatile var isActive: Boolean = false
        private set

    /** Call before the tones / speech start. Safe to call again while active. */
    @Synchronized
    fun begin(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        if (savedVolume == null) savedVolume = am.getStreamVolume(STREAM)
        val max = am.getStreamMaxVolume(STREAM)
        val frac = DetectionSettings.getInstance(ctx).alertVolume.coerceIn(MIN_FRACTION, 1f)
        val target = (max * frac).roundToInt().coerceIn(1, max)
        try {
            am.setStreamVolume(STREAM, target, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't set alarm volume (Do Not Disturb?)", e)
        }
        isActive = true
        main.removeCallbacks(restoreRunnable)
        main.postDelayed(restoreRunnable, FALLBACK_RESTORE_MS)
    }

    /** Volume key while an alert plays. Returns true if handled. */
    @Synchronized
    fun adjust(context: Context, raise: Boolean): Boolean {
        if (!isActive) return false
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val max = am.getStreamMaxVolume(STREAM)
        val minStep = (max * MIN_FRACTION).roundToInt().coerceAtLeast(1)
        val now = am.getStreamVolume(STREAM)
        val next = (if (raise) now + 1 else now - 1).coerceIn(minStep, max)
        try {
            am.setStreamVolume(STREAM, next, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't set alarm volume", e)
        }
        if (max > 0) DetectionSettings.getInstance(context).alertVolume = next.toFloat() / max
        return true
    }

    /** Call when the alert finished; puts the user's alarm volume back shortly after. */
    fun end() {
        main.removeCallbacks(restoreRunnable)
        main.postDelayed(restoreRunnable, RESTORE_DELAY_MS)
    }

    @Synchronized
    private fun restoreNow() {
        val saved = savedVolume
        val ctx = appContext
        isActive = false
        savedVolume = null
        if (saved == null || ctx == null) return
        try {
            ctx.getSystemService(AudioManager::class.java)?.setStreamVolume(STREAM, saved, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't restore alarm volume", e)
        }
    }
}
