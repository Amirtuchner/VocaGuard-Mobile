package io.vocaguard.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Which SIM VocaGuard protects (2026-12-13). On a dual-SIM phone the number-detection
 * call used to go out on whatever SIM the phone picked, and the forwarding codes went
 * to the default SIM — so the "wrong" line could end up protected. Setup now asks
 * which line to protect; the detection call, the forwarding on/off codes and the
 * re-enable worker all go through the chosen SIM. With one SIM (or no choice stored)
 * everything behaves exactly as before.
 */
object SimChoice {
    private const val TAG = "SimChoice"
    private const val PREFS = "vg_sim_choice"
    private const val KEY_SUB_ID = "sub_id"

    data class Sim(val subId: Int, val slot: Int, val carrier: String)

    /** Active SIMs, ordered by slot. Needs READ_PHONE_STATE (a required permission). */
    @SuppressLint("MissingPermission")
    fun activeSims(ctx: Context): List<Sim> = try {
        val sm = ctx.getSystemService(SubscriptionManager::class.java)
        sm?.activeSubscriptionInfoList.orEmpty()
            .map { Sim(it.subscriptionId, it.simSlotIndex,
                       (it.carrierName ?: it.displayName ?: "").toString()) }
            .sortedBy { it.slot }
    } catch (e: Exception) {
        Log.w(TAG, "activeSims failed: ${e.message}")
        emptyList()
    }

    /** The chosen SIM's id, or INVALID if none chosen / that SIM is no longer active. */
    fun chosenSubId(ctx: Context): Int {
        val id = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_SUB_ID, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        return if (activeSims(ctx).any { it.subId == id }) id
               else SubscriptionManager.INVALID_SUBSCRIPTION_ID
    }

    fun choose(ctx: Context, subId: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_SUB_ID, subId).apply()
    }

    /** The chosen SIM, else the phone's default calling SIM. */
    fun effectiveSubId(ctx: Context): Int {
        val chosen = chosenSubId(ctx)
        return if (chosen != SubscriptionManager.INVALID_SUBSCRIPTION_ID) chosen
               else SubscriptionManager.getDefaultVoiceSubscriptionId()
    }

    /** TelephonyManager bound to the chosen SIM (USSD codes go to that SIM's carrier). */
    fun telephony(ctx: Context): TelephonyManager {
        val base = ctx.getSystemService(TelephonyManager::class.java)
        val chosen = chosenSubId(ctx)
        return if (chosen != SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            base.createForSubscriptionId(chosen) else base
    }

    @SuppressLint("MissingPermission")
    private fun phoneAccountFor(ctx: Context, subId: Int): PhoneAccountHandle? {
        // Matching a calling account to a SIM needs Android 11; on 10 the call uses
        // the default SIM (as before this feature).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val telecom = ctx.getSystemService(TelecomManager::class.java)
            val tm = ctx.getSystemService(TelephonyManager::class.java)
            telecom?.callCapablePhoneAccounts?.firstOrNull { tm.getSubscriptionId(it) == subId }
        } catch (e: Exception) {
            Log.w(TAG, "phoneAccountFor failed: ${e.message}")
            null
        }
    }

    /**
     * Place a call to [number] (a USSD/MMI code or the detection number) on the
     * chosen SIM. Without a chosen SIM it is the plain ACTION_CALL used before.
     * Throws like startActivity does, so callers keep their error handling.
     */
    @SuppressLint("MissingPermission")
    fun call(ctx: Context, number: String) {
        val uri = Uri.fromParts("tel", number, null)
        val chosen = chosenSubId(ctx)
        val handle = if (chosen != SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            phoneAccountFor(ctx, chosen) else null
        if (handle != null) {
            try {
                ctx.getSystemService(TelecomManager::class.java)
                    .placeCall(uri, Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    })
                return
            } catch (e: Exception) {
                Log.w(TAG, "placeCall on chosen SIM failed, using ACTION_CALL: ${e.message}")
            }
        }
        ctx.startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The number the SIM itself reports, or "" (many Israeli SIMs report none).
     *  Needs READ_PHONE_NUMBERS on Android 11+, which setup asks for (optional). */
    @SuppressLint("MissingPermission", "HardwareIds")
    fun simReportedNumber(ctx: Context, subId: Int = effectiveSubId(ctx)): String = try {
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) "" else
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.getSystemService(SubscriptionManager::class.java)?.getPhoneNumber(subId).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(SubscriptionManager::class.java)
                ?.getActiveSubscriptionInfo(subId)?.number.orEmpty()
        }
    } catch (e: Exception) {
        ""
    }
}
