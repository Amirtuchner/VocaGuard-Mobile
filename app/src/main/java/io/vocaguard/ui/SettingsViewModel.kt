package io.vocaguard.ui

import android.app.Application
import io.vocaguard.R
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.vocaguard.billing.BillingManager
import io.vocaguard.billing.SubscriptionStatus
import io.vocaguard.data.CommunityScamSync
import io.vocaguard.data.DetectionSettings
import io.vocaguard.service.ErrorReporter
import io.vocaguard.data.FamilyContact
import io.vocaguard.data.FamilyGuardSettings
import io.vocaguard.data.NetworkScamChecker
import io.vocaguard.data.ScamType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONObject

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val context: Context = application.applicationContext
    private val detectionSettings = DetectionSettings.getInstance(context)
    private val networkChecker    = NetworkScamChecker.getInstance(context)
    private val communitySync     = CommunityScamSync.getInstance(context)
    private val familySettings    = FamilyGuardSettings.getInstance(context)

    private val _sensitivity = MutableStateFlow(detectionSettings.sensitivity)
    val sensitivity: StateFlow<Int> = _sensitivity.asStateFlow()

    private val _locale = MutableStateFlow(detectionSettings.locale)
    val locale: StateFlow<String> = _locale.asStateFlow()

    private val _apiKey = MutableStateFlow(networkChecker.getApiKey())
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()

    private val _enableTts = MutableStateFlow(detectionSettings.enableTts)
    val enableTts: StateFlow<Boolean> = _enableTts.asStateFlow()

    private val _enableSound = MutableStateFlow(detectionSettings.enableSound)
    val enableSound: StateFlow<Boolean> = _enableSound.asStateFlow()

    private val _enableVibration = MutableStateFlow(detectionSettings.enableVibration)
    val enableVibration: StateFlow<Boolean> = _enableVibration.asStateFlow()

    private val _messageScanEnabled = MutableStateFlow(detectionSettings.messageScanEnabled)
    val messageScanEnabled: StateFlow<Boolean> = _messageScanEnabled.asStateFlow()

    private val _showCallerNames = MutableStateFlow(detectionSettings.showCallerNames)
    val showCallerNames: StateFlow<Boolean> = _showCallerNames.asStateFlow()

    private val _themePreference = MutableStateFlow(detectionSettings.themePreference)
    val themePreference: StateFlow<String> = _themePreference.asStateFlow()

    private val _apiKeySaved = MutableStateFlow(false)
    val apiKeySaved: StateFlow<Boolean> = _apiKeySaved.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncStatus = MutableStateFlow("")
    val syncStatus: StateFlow<String> = _syncStatus.asStateFlow()

    private val _importResult = MutableStateFlow("")
    val importResult: StateFlow<String> = _importResult.asStateFlow()

    // ── Per-scam-type alert toggles ───────────────────────────────────────────

    private val _alertTypeEnabled = MutableStateFlow(
        ScamType.entries.associateWith { detectionSettings.isAlertEnabledFor(it) }
    )
    val alertTypeEnabled: StateFlow<Map<ScamType, Boolean>> = _alertTypeEnabled.asStateFlow()

    // ── Report submission endpoint ─────────────────────────────────────────────

    private val _reportEndpointUrl = MutableStateFlow(detectionSettings.reportEndpointUrl)
    val reportEndpointUrl: StateFlow<String> = _reportEndpointUrl.asStateFlow()

    private val _reportEndpointSaved = MutableStateFlow(false)
    val reportEndpointSaved: StateFlow<Boolean> = _reportEndpointSaved.asStateFlow()

    // ── Model update ──────────────────────────────────────────────────────────

    private val _modelUpdateStatus = MutableStateFlow("")
    val modelUpdateStatus: StateFlow<String> = _modelUpdateStatus.asStateFlow()

    init {
        // Auto-check for a model update once per day in the background.
        viewModelScope.launch {
            val manager = io.vocaguard.ml.ModelUpdateManager.getInstance(getApplication())
            if (manager.isAutoCheckDue()) {
                val result = manager.checkAndDownload()
                // Only surface the status if there's actually something new — don't
                // override an empty status with "up to date" on every launch.
                if (result.contains("updated", ignoreCase = true) ||
                    result.contains("failed", ignoreCase = true)) {
                    _modelUpdateStatus.value = result
                    if (result.contains("failed", ignoreCase = true)) {
                        ErrorReporter.report(getApplication(), "Model update failed: $result")
                    }
                }
            }
        }
    }

    // ── Family Guard Mode ─────────────────────────────────────────────────────

    private val _familyGuardEnabled = MutableStateFlow(familySettings.isEnabled)
    val familyGuardEnabled: StateFlow<Boolean> = _familyGuardEnabled.asStateFlow()

    private val _seniorModeEnabled = MutableStateFlow(familySettings.seniorModeEnabled)
    val seniorModeEnabled: StateFlow<Boolean> = _seniorModeEnabled.asStateFlow()

    private val _seniorName = MutableStateFlow(familySettings.seniorName)
    val seniorName: StateFlow<String> = _seniorName.asStateFlow()

    private val _seniorPhoneNumber = MutableStateFlow(familySettings.seniorPhoneNumber)
    val seniorPhoneNumber: StateFlow<String> = _seniorPhoneNumber.asStateFlow()

    private val _callAlertEnabled = MutableStateFlow(familySettings.callAlertEnabled)
    val callAlertEnabled: StateFlow<Boolean> = _callAlertEnabled.asStateFlow()

    private val _familyContacts = MutableStateFlow(familySettings.contacts)
    val familyContacts: StateFlow<List<FamilyContact>> = _familyContacts.asStateFlow()

    private val _testAlertMessage = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val testAlertMessage: SharedFlow<String> = _testAlertMessage.asSharedFlow()

    // ── Sensitivity ───────────────────────────────────────────────────────────

    fun setSensitivity(value: Int) {
        val clamped = value.coerceIn(0, 100)
        _sensitivity.value = clamped
        detectionSettings.sensitivity = clamped
    }

    // ── Locale ────────────────────────────────────────────────────────────────

    /** Re-read the saved language: setup's language buttons save it directly and the
     *  activity is recreated, but this ViewModel (and its copy) survives that. */
    fun refreshLocale() {
        _locale.value = detectionSettings.locale
    }

    fun setLocale(locale: String) {
        _locale.value = locale
        detectionSettings.locale = locale
        // The server detects calls in the app language: tell it right away.
        io.vocaguard.service.VocaGuardFcmService.refreshToken()
    }

    // ── Alert toggles ─────────────────────────────────────────────────────────

    fun setEnableTts(value: Boolean) {
        _enableTts.value = value
        detectionSettings.enableTts = value
    }

    fun setEnableSound(value: Boolean) {
        _enableSound.value = value
        detectionSettings.enableSound = value
    }

    fun setEnableVibration(value: Boolean) {
        _enableVibration.value = value
        detectionSettings.enableVibration = value
    }

    fun setMessageScanEnabled(value: Boolean) {
        _messageScanEnabled.value = value
        detectionSettings.messageScanEnabled = value
    }

    /** Opt-in to using contacts for caller names (requires READ_CONTACTS). Turning it
     *  off also stops contacts being read even if the OS permission is still granted. */
    fun setShowCallerNames(value: Boolean) {
        _showCallerNames.value = value
        detectionSettings.showCallerNames = value
    }

    /** Re-read the opt-in — History's "Add contact" flow can turn it on directly. */
    fun reloadShowCallerNames() {
        _showCallerNames.value = detectionSettings.showCallerNames
    }

    fun setThemePreference(theme: String) {
        _themePreference.value = theme
        detectionSettings.themePreference = theme
    }

    // ── API key ───────────────────────────────────────────────────────────────

    fun updateApiKey(key: String) {
        _apiKey.value = key
        _apiKeySaved.value = false
    }

    fun saveApiKey() {
        networkChecker.setApiKey(_apiKey.value.trim())
        _apiKeySaved.value = true
    }

    // ── Community sync ────────────────────────────────────────────────────────

    fun syncNow() {
        if (_isSyncing.value) return
        _isSyncing.value = true
        _syncStatus.value = ""
        viewModelScope.launch {
            val count = communitySync.sync(force = true)
            _syncStatus.value = when {
                count >= 0 -> "Imported $count numbers"
                communitySync.lastSyncError.isNotEmpty() -> "Sync failed: ${communitySync.lastSyncError}"
                else -> "Sync failed — check your connection"
            }
            if (count < 0) {
                ErrorReporter.report(getApplication(), "Blocklist sync failed: ${communitySync.lastSyncError}")
            }
            _isSyncing.value = false
        }
    }

    // ── Backup / restore ──────────────────────────────────────────────────────

    /**
     * Returns a JSON string of all user-configurable settings, suitable for
     * sharing as a backup file.
     */
    fun buildSettingsJson(): String = JSONObject().apply {
        put("sensitivity", detectionSettings.sensitivity)
        put("locale", detectionSettings.locale)
        put("apiKey", networkChecker.getApiKey())
        put("enableTts", detectionSettings.enableTts)
        put("enableSound", detectionSettings.enableSound)
        put("enableVibration", detectionSettings.enableVibration)
    }.toString(2)

    /**
     * Parses a JSON string previously produced by [buildSettingsJson] and
     * applies the values. Returns true on success, false if the JSON was invalid.
     */
    fun applySettingsJson(json: String): Boolean {
        return try {
            val obj = JSONObject(json)
            if (obj.has("sensitivity")) {
                val s = obj.getInt("sensitivity").coerceIn(0, 100)
                detectionSettings.sensitivity = s
                _sensitivity.value = s
            }
            if (obj.has("locale")) {
                val l = obj.getString("locale")
                detectionSettings.locale = l
                _locale.value = l
            }
            if (obj.has("apiKey")) {
                val k = obj.getString("apiKey")
                networkChecker.setApiKey(k)
                _apiKey.value = k
            }
            if (obj.has("enableTts")) {
                val v = obj.getBoolean("enableTts")
                detectionSettings.enableTts = v
                _enableTts.value = v
            }
            if (obj.has("enableSound")) {
                val v = obj.getBoolean("enableSound")
                detectionSettings.enableSound = v
                _enableSound.value = v
            }
            if (obj.has("enableVibration")) {
                val v = obj.getBoolean("enableVibration")
                detectionSettings.enableVibration = v
                _enableVibration.value = v
            }
            _importResult.value = str(R.string.st_import_ok)
            true
        } catch (e: Exception) {
            _importResult.value = str(R.string.st_import_bad)
            false
        }
    }

    fun clearImportResult() {
        _importResult.value = ""
    }

    // ── Per-scam-type alert toggles ───────────────────────────────────────────

    fun setAlertTypeEnabled(scamType: ScamType, enabled: Boolean) {
        detectionSettings.setAlertEnabled(scamType, enabled)
        _alertTypeEnabled.value = _alertTypeEnabled.value + (scamType to enabled)
    }

    // ── Call forwarding ───────────────────────────────────────────────────────

    private val _callForwardingEnabled = MutableStateFlow(detectionSettings.callForwardingEnabled)
    val callForwardingEnabled: StateFlow<Boolean> = _callForwardingEnabled.asStateFlow()

    fun setCallForwardingEnabled(value: Boolean) {
        detectionSettings.callForwardingEnabled = value
        _callForwardingEnabled.value = value
        if (value) io.vocaguard.TenjinEvents.send(context, io.vocaguard.TenjinEvents.CALL_FORWARDING_ENABLED)
    }

    // ── Report endpoint ───────────────────────────────────────────────────────

    fun updateReportEndpointUrl(url: String) {
        _reportEndpointUrl.value = url
        _reportEndpointSaved.value = false
    }

    fun saveReportEndpointUrl() {
        detectionSettings.reportEndpointUrl = _reportEndpointUrl.value.trim()
        _reportEndpointSaved.value = true
    }

    // ── Model update ──────────────────────────────────────────────────────────

    fun checkForModelUpdate() {
        if (_modelUpdateStatus.value == "Checking…") return
        _modelUpdateStatus.value = str(R.string.st_checking)
        viewModelScope.launch {
            val result = io.vocaguard.ml.ModelUpdateManager.getInstance(getApplication())
                .checkAndDownload()
            _modelUpdateStatus.value = result
        }
    }

    // ── Family Guard actions ──────────────────────────────────────────────────

    fun setFamilyGuardEnabled(enabled: Boolean) {
        familySettings.isEnabled = enabled
        _familyGuardEnabled.value = enabled
    }

    fun setSeniorModeEnabled(enabled: Boolean) {
        familySettings.seniorModeEnabled = enabled
        _seniorModeEnabled.value = enabled
    }

    fun updateSeniorName(name: String) {
        _seniorName.value = name
    }

    fun saveSeniorName() {
        familySettings.seniorName = _seniorName.value
    }

    fun updateSeniorPhoneNumber(phone: String) {
        _seniorPhoneNumber.value = phone
    }

    fun saveSeniorPhoneNumber() {
        familySettings.seniorPhoneNumber = _seniorPhoneNumber.value
    }

    fun setCallAlertEnabled(enabled: Boolean) {
        familySettings.callAlertEnabled = enabled
        _callAlertEnabled.value = enabled
    }

    fun addFamilyContact(name: String, phoneNumber: String) {
        familySettings.addContact(FamilyContact(name = name.trim(), phoneNumber = phoneNumber.trim()))
        _familyContacts.value = familySettings.contacts
    }

    fun removeFamilyContact(phoneNumber: String) {
        familySettings.removeContact(phoneNumber)
        _familyContacts.value = familySettings.contacts
    }

    fun sendTestAlert() {
        viewModelScope.launch {
            val permManager = PermissionsManager(context)
            when {
                !familySettings.isEnabled ->
                    _testAlertMessage.emit("Enable Family Guard first")
                familySettings.contacts.isEmpty() ->
                    _testAlertMessage.emit("Add at least one contact first")
                else -> {
                    val sender = io.vocaguard.alert.FamilyAlertSender(context)
                    sender.sendAlert(
                        scamType   = io.vocaguard.data.ScamType.IRS_SCAM,
                        confidence = 0.92f
                    )
                    sender.makeCallAlert(
                        scamType                 = io.vocaguard.data.ScamType.IRS_SCAM,
                        confidence               = 0.92f,
                        delayBeforeCallMs        = 0L,
                        ignoreCallAlertEnabled   = true
                    )
                    val count = familySettings.contacts.size
                    _testAlertMessage.emit("Test alert sent to $count contact${if (count > 1) "s" else ""}")
                }
            }
        }
    }

    /** A UI string in the app's chosen language. Looked up per call (not via the
     *  Application's resources, which keep the language the process started with),
     *  so picking Hebrew during setup applies to these status lines immediately. */
    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any?): String =
        io.vocaguard.LocaleHelper.wrap(getApplication()).getString(id, *args)

    // ── Data deletion ─────────────────────────────────────────────────────────

    private val _deleteDataStatus = MutableStateFlow("")
    val deleteDataStatus: StateFlow<String> = _deleteDataStatus.asStateFlow()

    /** True while "Delete my account" / "Uninstall VocaGuard" is running. */
    private val _accountBusy = MutableStateFlow(false)
    val accountBusy: StateFlow<Boolean> = _accountBusy.asStateFlow()

    /** Set once the account is gone (the status line turns green). */
    private val _accountDeleted = MutableStateFlow(false)
    val accountDeleted: StateFlow<Boolean> = _accountDeleted.asStateFlow()

    /** A delete/uninstall paused because the app couldn't see whether the carrier
     *  accepted the cancel code (it went through the dialer). The UI asks the user
     *  what their phone showed, then calls [forwardingCheckAnswer]. 2026-12-07: a
     *  user's ##21# silently failed; their account was deleted and calls kept being
     *  forwarded to a number with nothing behind it. */
    data class ForwardingCheck(
        val thenUninstall: Boolean,
        val reason: String?,
        val note: String,
        /** The user already said it didn't work / wasn't sure: show the fix steps. */
        val showFixes: Boolean = false,
    )
    private val _forwardingCheck = MutableStateFlow<ForwardingCheck?>(null)
    val forwardingCheck: StateFlow<ForwardingCheck?> = _forwardingCheck.asStateFlow()

    /** ##21# on GSM; ##002# (cancel EVERY forwarding type) is the stronger retry. */
    fun deactivationCode(): String = sdm.getDeactivationCode(getApplication())
    val strongDeactivationCode: String? get() =
        deactivationCode().takeIf { it.startsWith("##") }?.let { "##002#" }

    /** The user's answer to "did your phone say forwarding was cancelled?". */
    fun forwardingCheckAnswer(cancelled: Boolean) {
        val c = _forwardingCheck.value ?: return
        if (cancelled) {
            _forwardingCheck.value = null
            deleteAccount(c.thenUninstall, c.reason, c.note, forwardingOff = true)
        } else {
            _forwardingCheck.value = c.copy(showFixes = true)
        }
    }

    /** "Try again" from the fix steps: re-send a cancel code, then ask again. */
    fun retryForwardingOff(code: String) {
        val c = _forwardingCheck.value ?: return
        viewModelScope.launch {
            _forwardingCheck.value = null
            _accountBusy.value = true
            _deleteDataStatus.value = str(R.string.st_fwd_turning_off)
            val r = disableForwardingNow(code)
            _accountBusy.value = false
            when (r) {
                ForwardingOff.CONFIRMED -> {
                    setCallForwardingEnabled(false)
                    deleteAccount(c.thenUninstall, c.reason, c.note, forwardingOff = true)
                }
                // Back to the question: what did the phone show this time?
                else -> { _deleteDataStatus.value = ""; _forwardingCheck.value = c.copy(showFixes = false) }
            }
        }
    }

    /** Gave up on turning forwarding off. Delete: go ahead (the server remembers the
     *  number 30 days and texts them if a forwarded call still arrives). Uninstall:
     *  KEEP the account, so the server's uninstall SMS (dead push token) still fires. */
    fun proceedWithForwardingOn() {
        val c = _forwardingCheck.value ?: return
        _forwardingCheck.value = null
        if (c.thenUninstall) {
            _deleteDataStatus.value = ""
            openUninstallPrompt()
        } else {
            deleteAccount(false, c.reason, c.note, forwardingOff = true)
        }
    }

    fun cancelForwardingCheck() {
        _forwardingCheck.value = null
        _deleteDataStatus.value = ""
    }

    /**
     * "Delete my account" (and the first part of "Uninstall VocaGuard"):
     *  1. turn off call forwarding — it lives at the carrier and would otherwise keep
     *     sending the user's calls to a number with no account behind it;
     *  2. delete the account on the server;
     *  3. wipe everything stored on the phone.
     * Each step must succeed before the next: if the server can't be reached we stop
     * and keep everything, because the auth token wiped in step 3 is the only thing
     * that can delete the account later. With [thenUninstall], Android's uninstall
     * prompt opens at the end.
     */
    fun deleteAccount(
        thenUninstall: Boolean, reason: String? = null, note: String = "",
        forwardingOff: Boolean = false,
    ) {
        if (_accountBusy.value) return
        viewModelScope.launch {
            _accountBusy.value = true
            try {
                if (!forwardingOff && (sdm.isRegistered() || detectionSettings.callForwardingEnabled)) {
                    _deleteDataStatus.value = str(R.string.st_fwd_turning_off)
                    when (disableForwardingNow()) {
                        ForwardingOff.FAILED -> {
                            _deleteDataStatus.value =
                                str(R.string.st_fwd_off_failed, sdm.getDeactivationCode(getApplication()))
                            return@launch
                        }
                        // Went through the dialer: only the user saw the carrier's answer.
                        ForwardingOff.UNCONFIRMED -> {
                            _deleteDataStatus.value = ""
                            _forwardingCheck.value = ForwardingCheck(thenUninstall, reason, note)
                            return@launch
                        }
                        ForwardingOff.CONFIRMED -> Unit
                    }
                    setCallForwardingEnabled(false)
                }
                if (forwardingOff) setCallForwardingEnabled(false)
                _deleteDataStatus.value = str(R.string.st_deleting)
                if (!sdm.deleteFromServer(reason, note)) {
                    _deleteDataStatus.value =
                        str(R.string.st_delete_no_server)
                    return@launch
                }
                wipeLocalData()
                _accountDeleted.value = true
                _deleteDataStatus.value = str(R.string.st_deleted)
                // Start over at onboarding: its "Activate protection" registers AND turns
                // forwarding back on. (Settings' "Register with Server" only registers, so
                // re-registering there left forwarding off.) For uninstall, onboarding sits
                // under Android's prompt, so backing out of it lands there too.
                if (!thenUninstall) kotlinx.coroutines.delay(1_500)
                context.startActivity(
                    Intent(context, io.vocaguard.MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                if (thenUninstall) openUninstallPrompt()
            } finally {
                _accountBusy.value = false
            }
        }
    }

    private suspend fun wipeLocalData() {
        io.vocaguard.service.TrialEndLeave.wipeLocalData(context)
        io.vocaguard.service.TrialEndLeave.clear(context)
        _familyGuardEnabled.value = false
        _familyContacts.value = emptyList()
        _serverRegistered.value = false
        _serverSipExtension.value = ""
        _serverActivationCode.value = ""
    }

    /** Cancel call forwarding: silent USSD first; if the carrier rejects that, dial the
     *  code (the dialer shows the carrier's answer). False only if neither could run. */
    enum class ForwardingOff { CONFIRMED, UNCONFIRMED, FAILED }

    /** Send the cancel code. CONFIRMED only when the carrier answered the silent
     *  request; via the dialer the answer is on screen where the app can't read it
     *  (Android lets only the system phone app query forwarding status). */
    private suspend fun disableForwardingNow(
        code: String = sdm.getDeactivationCode(getApplication())
    ): ForwardingOff {
        val silentOk = kotlinx.coroutines.withTimeoutOrNull(12_000) { trySilentUssd(code) } ?: false
        Log.i("VGAccount", "cancel forwarding silent ok=$silentOk code=$code")
        if (silentOk) return ForwardingOff.CONFIRMED
        return try {
            io.vocaguard.service.SimChoice.call(context, code)   // on the protected SIM
            kotlinx.coroutines.delay(6_000)   // let the carrier answer before asking the user
            ForwardingOff.UNCONFIRMED
        } catch (e: Exception) {
            Log.w("VGAccount", "dialing $code failed: ${e.message}")
            ForwardingOff.FAILED
        }
    }

    /** Android's own "Uninstall VocaGuard?" prompt (the user confirms with one tap);
     *  falls back to the app's system settings page, which has an Uninstall button. */
    private fun openUninstallPrompt() {
        val pkg = Uri.fromParts("package", context.packageName, null)
        try {
            context.startActivity(Intent(Intent.ACTION_DELETE, pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w("VGAccount", "uninstall prompt failed: ${e.message}")
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    // ── Subscription status ───────────────────────────────────────────────────

    val billingStatus: StateFlow<SubscriptionStatus> =
        BillingManager.getInstance(application).status

    // ── Server Detection registration ─────────────────────────────────────────

    private val sdm = io.vocaguard.service.ServerDetectionManager

    private val _serverRegistered = MutableStateFlow(sdm.isRegistered())
    val serverRegistered: StateFlow<Boolean> = _serverRegistered.asStateFlow()

    private val _serverPhoneInput = MutableStateFlow(sdm.getPhoneNumber())
    val serverPhoneInput: StateFlow<String> = _serverPhoneInput.asStateFlow()

    private val _serverSipExtension = MutableStateFlow(sdm.getSipExtension())
    val serverSipExtension: StateFlow<String> = _serverSipExtension.asStateFlow()

    private val _serverActivationCode = MutableStateFlow(sdm.getActivationCode(getApplication()))
    val serverActivationCode: StateFlow<String> = _serverActivationCode.asStateFlow()

    private val _serverRegStatus = MutableStateFlow("")
    val serverRegStatus: StateFlow<String> = _serverRegStatus.asStateFlow()

    private val _serverIsRegistering = MutableStateFlow(false)
    val serverIsRegistering: StateFlow<Boolean> = _serverIsRegistering.asStateFlow()

    /** True while the one-tap flow is placing/awaiting the number-detection call. */
    private val _awaitingNumberVerify = MutableStateFlow(false)
    val awaitingNumberVerify: StateFlow<Boolean> = _awaitingNumberVerify.asStateFlow()

    /** Set when a TYPED number fails [io.vocaguard.service.PhoneValidation]; the UI shows
     *  it under the field and turns the button into "Use this number anyway". */
    private val _phoneWarning = MutableStateFlow<String?>(null)
    val phoneWarning: StateFlow<String?> = _phoneWarning.asStateFlow()

    /** True once automatic number detection has failed (or couldn't start): only then
     *  does onboarding offer manual entry, so people take the reliable path first. */
    private val _detectionFailed = MutableStateFlow(false)
    val detectionFailed: StateFlow<Boolean> = _detectionFailed.asStateFlow()

    /** The number an SMS verification code was sent to, while we wait for the user to
     *  type it in (null = no code pending). Typed numbers, and re-claiming an existing
     *  account on a new install, are proven this way. */
    private val _smsCodePhone = MutableStateFlow<String?>(null)
    val smsCodePhone: StateFlow<String?> = _smsCodePhone.asStateFlow()

    /** What to do once the number is proven: true = also enable call forwarding
     *  (onboarding one-tap), false = register only (Settings card). */
    private var smsThenForward = true

    init {
        // When the server pushes back the device's own number (CLI-capture onboarding),
        // auto-fill it and continue straight into registration + call forwarding.
        viewModelScope.launch {
            io.vocaguard.service.VocaGuardFcmService.numberVerifiedFlow.collect { v ->
                if (v != null && v.phone.isNotBlank() && _awaitingNumberVerify.value) {
                    _awaitingNumberVerify.value = false
                    io.vocaguard.service.VocaGuardFcmService.numberVerifiedFlow.value = null
                    updateServerPhoneInput(v.phone)
                    _serverRegStatus.value = str(R.string.st_number_detected, v.phone)
                    // From the network — trusted; the ticket proves it to the server.
                    activateProtection(v.phone, force = true, ticket = v.ticket)
                }
            }
        }
    }

    /** Detection didn't produce a number: reveal manual entry, pre-filled with the
     *  SIM's number when the phone exposes it. */
    private fun markDetectionFailed(message: String) {
        _detectionFailed.value = true
        if (_serverPhoneInput.value.isBlank()) {
            val sim = io.vocaguard.service.PhoneNumberHelper.readSimNumber(context)
            if (sim.isNotBlank()) _serverPhoneInput.value = sim
        }
        _serverRegStatus.value = message
    }

    /** /register refused for lack of proof → text a code to that number. */
    private fun needsProof(result: io.vocaguard.service.ServerDetectionManager.RegistrationResult): Boolean =
        result.errorCode == io.vocaguard.service.ServerDetectionManager.ERR_SMS_REQUIRED ||
            result.errorCode == io.vocaguard.service.ServerDetectionManager.ERR_VERIFICATION_REQUIRED

    /**
     * The device's push token, retrying while Google Play services reports a passing
     * failure. 2026-12-13 a user's setup stopped at "Could not get FCM token:
     * SERVICE_NOT_AVAILABLE" (Play services couldn't reach Google for a moment);
     * Google's guidance for that error is to retry with backoff. Up to 4 tries over
     * ~17 s; the returned task fails only if all of them do.
     */
    private fun fcmTokenWithRetry(): com.google.android.gms.tasks.Task<String> {
        val tcs = com.google.android.gms.tasks.TaskCompletionSource<String>()
        viewModelScope.launch {
            var last: Exception = Exception("no token")
            for (wait in longArrayOf(0, 2_000, 5_000, 10_000)) {
                if (wait > 0) kotlinx.coroutines.delay(wait)
                try {
                    val token = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.google.android.gms.tasks.Tasks.await(
                            com.google.firebase.messaging.FirebaseMessaging.getInstance().token,
                            20, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    if (!token.isNullOrEmpty()) { tcs.trySetResult(token); return@launch }
                } catch (e: Exception) {
                    last = (e as? java.util.concurrent.ExecutionException)?.cause as? Exception ?: e
                    Log.w("VGActivate", "FCM token attempt failed: ${last.message}")
                }
            }
            tcs.trySetException(last)
        }
        return tcs.task
    }

    /** Text a 6-digit code to [phone]; the UI then shows the code field. */
    fun startSmsVerification(phone: String, thenForward: Boolean = smsThenForward) {
        smsThenForward = thenForward
        _serverIsRegistering.value = true
        _serverRegStatus.value = str(R.string.st_sending_code, phone)
        fcmTokenWithRetry()
            .addOnSuccessListener { fcmToken ->
                viewModelScope.launch {
                    val s = sdm.requestSmsCode(phone, fcmToken)
                    _serverIsRegistering.value = false
                    _serverRegStatus.value = when (s) {
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.SENT -> {
                            _smsCodePhone.value = phone
                            str(R.string.st_code_sent, phone)
                        }
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.RATE_LIMITED ->
                            str(R.string.st_too_many)
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.UNSUPPORTED ->
                            str(R.string.st_cant_send)
                        else -> str(R.string.st_send_failed)
                    }
                }
            }
            .addOnFailureListener { e ->
                _serverIsRegistering.value = false
                _serverRegStatus.value = str(R.string.st_no_device_token, e.message)
            }
    }

    fun resendSmsCode() {
        _smsCodePhone.value?.let { startSmsVerification(it) }
    }

    fun cancelSmsVerification() {
        _smsCodePhone.value = null
        _serverRegStatus.value = ""
    }

    /** Check the typed code; on success register with the resulting ticket. */
    fun submitSmsCode(code: String) {
        val phone = _smsCodePhone.value ?: return
        if (_serverIsRegistering.value) return
        _serverIsRegistering.value = true
        _serverRegStatus.value = str(R.string.st_checking_code)
        fcmTokenWithRetry()
            .addOnSuccessListener { fcmToken ->
                viewModelScope.launch {
                    val (s, ticket) = sdm.checkSmsCode(phone, fcmToken, code)
                    _serverIsRegistering.value = false
                    when (s) {
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.OK -> {
                            _smsCodePhone.value = null
                            if (smsThenForward) activateProtection(phone, force = true, ticket = ticket)
                            else registerWithServer(force = true, ticket = ticket, phoneOverride = phone)
                        }
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.WRONG ->
                            _serverRegStatus.value = str(R.string.st_code_wrong)
                        io.vocaguard.service.ServerDetectionManager.SmsStatus.EXPIRED ->
                            _serverRegStatus.value = str(R.string.st_code_expired)
                        else ->
                            _serverRegStatus.value = str(R.string.st_check_failed)
                    }
                }
            }
            .addOnFailureListener { e ->
                _serverIsRegistering.value = false
                _serverRegStatus.value = str(R.string.st_no_device_token, e.message)
            }
    }

    fun updateServerPhoneInput(phone: String) {
        if (phone != _serverPhoneInput.value) _phoneWarning.value = null   // edited → re-check
        _serverPhoneInput.value = phone
    }

    /** The number to register, or null when it looks wrong and the user hasn't
     *  confirmed yet (warning shown). [force] = "use anyway" / trusted source. */
    private fun checkedPhone(raw: String, force: Boolean): String? {
        val r = io.vocaguard.service.PhoneValidation.check(context, raw)
        return when {
            r.valid -> { _phoneWarning.value = null; r.normalized }
            force   -> { _phoneWarning.value = null; raw.trim() }
            else    -> { _phoneWarning.value = r.message; null }
        }
    }

    fun registerWithServer(force: Boolean = false, ticket: String = "", phoneOverride: String? = null) {
        if (_serverIsRegistering.value) return
        val phone = checkedPhone(phoneOverride ?: _serverPhoneInput.value, force) ?: return
        _serverPhoneInput.value = phone
        _serverIsRegistering.value = true
        _serverRegStatus.value = str(R.string.st_registering)
        fcmTokenWithRetry()
            .addOnSuccessListener { fcmToken ->
                viewModelScope.launch {
                    val result = sdm.register(phone, fcmToken, ticket)
                    if (!result.success && needsProof(result) && ticket.isEmpty()) {
                        _serverIsRegistering.value = false
                        startSmsVerification(phone, thenForward = false)
                        return@launch
                    }
                    if (result.success) {
                        _serverRegistered.value = true
                        io.vocaguard.TenjinEvents.send(context, io.vocaguard.TenjinEvents.REGISTERED)
                        _serverSipExtension.value = result.sipExtension
                        _serverActivationCode.value = sdm.getActivationCode(getApplication())
                        _serverRegStatus.value =
                            str(R.string.st_registered_dial, sdm.getActivationCode(getApplication()))
                        io.vocaguard.service.VocaGuardSipManager.reinitialize(getApplication())
                    } else {
                        _serverRegStatus.value = str(R.string.st_reg_failed, result.error)
                        ErrorReporter.report(getApplication(), str(R.string.st_reg_failed, result.error))
                    }
                    _serverIsRegistering.value = false
                }
            }
            .addOnFailureListener { e ->
                _serverRegStatus.value = str(R.string.st_no_fcm, e.message)
                ErrorReporter.report(getApplication(), "FCM token error: ${e.message}")
                _serverIsRegistering.value = false
            }
    }

    /** Shown when auto-detection + the Hint picker both yield no number. */
    fun promptManualEntry() {
        _serverRegStatus.value = str(R.string.st_detect_failed_manual)
    }

    /**
     * One-tap "detect my number": CLI-capture verification. Asks the server for a
     * nonce, places a brief call to the verification DID with the nonce as DTMF, and
     * waits for the server to push back the ANI (this device's real number), which the
     * [numberVerifiedFlow] observer feeds into [activateProtection]. Carrier-agnostic —
     * works where getLine1Number / the Hint API return nothing (e.g. Israeli SIMs).
     * Falls back to manual entry on any failure or a ~35s timeout.
     */
    fun verifyNumberThenActivate() {
        if (_serverIsRegistering.value || _awaitingNumberVerify.value) return
        _awaitingNumberVerify.value = true
        _serverRegStatus.value = str(R.string.st_detecting)
        fcmTokenWithRetry()
            .addOnSuccessListener { fcmToken ->
                viewModelScope.launch {
                    val vs = sdm.startNumberVerification(fcmToken)
                    if (!vs.success) {
                        _awaitingNumberVerify.value = false
                        markDetectionFailed(str(R.string.st_detect_start_failed))
                        return@launch
                    }
                    // Dial the verification DID; the commas are post-dial pauses after
                    // which the dialer emits the nonce as DTMF (same as a conference PIN).
                    val dial = "${vs.verifyNumber},,${vs.code}"
                    try {
                        io.vocaguard.service.SimChoice.call(context, dial)   // on the protected SIM
                        Log.i("VGActivate", "placed number-detect call to $dial")
                        _serverRegStatus.value = str(R.string.st_detect_calling)
                    } catch (e: Exception) {
                        _awaitingNumberVerify.value = false
                        Log.w("VGActivate", "number-detect ACTION_CALL failed: ${e.message}")
                        markDetectionFailed(str(R.string.st_detect_call_failed))
                        return@launch
                    }
                    // Timeout → fall back to manual entry if nothing came back.
                    kotlinx.coroutines.delay(35_000)
                    if (_awaitingNumberVerify.value) {
                        _awaitingNumberVerify.value = false
                        if (!_serverRegistered.value) {
                            markDetectionFailed(str(R.string.st_detect_timeout))
                        }
                    }
                }
            }
            .addOnFailureListener { e ->
                _awaitingNumberVerify.value = false
                markDetectionFailed(str(R.string.st_no_device_token, e.message))
            }
    }

    /**
     * One-tap activation for the simplified onboarding: register with the server
     * AND silently enable call forwarding (no dialer), in a single step. Falls back
     * to the manual "dial this code" flow if the silent USSD fails on the carrier.
     */
    fun activateProtection(phoneNumber: String, force: Boolean = false, ticket: String = "") {
        if (_serverIsRegistering.value) return
        if (phoneNumber.isBlank()) {
            _serverRegStatus.value = str(R.string.st_pick_number)
            return
        }
        val phone = checkedPhone(phoneNumber, force) ?: return
        _serverPhoneInput.value = phone
        _serverIsRegistering.value = true
        _serverRegStatus.value = str(R.string.st_activating)
        fcmTokenWithRetry()
            .addOnSuccessListener { fcmToken ->
                viewModelScope.launch {
                    val result = sdm.register(phone, fcmToken, ticket)
                    Log.i("VGActivate", "register success=${result.success} ext=${result.sipExtension} err=${result.error} ${result.errorCode}")
                    if (!result.success && needsProof(result)) {
                        // A typed number, or this number already has an account (e.g.
                        // after a reinstall): prove it with an SMS code, then continue.
                        _serverIsRegistering.value = false
                        startSmsVerification(phone, thenForward = true)
                        return@launch
                    }
                    if (!result.success) {
                        _serverRegStatus.value = str(R.string.st_activation_failed, result.error)
                        ErrorReporter.report(getApplication(), str(R.string.st_activation_failed, result.error))
                        _serverIsRegistering.value = false
                        return@launch
                    }
                    _serverRegistered.value = true
                    io.vocaguard.TenjinEvents.send(context, io.vocaguard.TenjinEvents.REGISTERED)
                    _serverSipExtension.value = result.sipExtension
                    _serverActivationCode.value = sdm.getActivationCode(getApplication())
                    io.vocaguard.service.VocaGuardSipManager.reinitialize(getApplication())
                    // Returning user whose free trial is already used up: payment
                    // first, then call forwarding (continueAfterPayment).
                    if (paymentGate()) {
                        _serverIsRegistering.value = false
                        return@launch
                    }
                    turnOnForwardingAfterRegister()
                    _serverIsRegistering.value = false
                }
            }
            .addOnFailureListener { e ->
                _serverRegStatus.value = str(R.string.st_no_fcm, e.message)
                ErrorReporter.report(getApplication(), "FCM token error: ${e.message}")
                _serverIsRegistering.value = false
            }
    }

    /** Setup paused on the payment screen: the user's free trial is over and they
     *  have no subscription. Forwarding stays off until they pay. */
    private val _paymentRequired = MutableStateFlow(false)
    val paymentRequired: StateFlow<Boolean> = _paymentRequired.asStateFlow()

    /** True (and shows the payment screen) when setup must wait for payment. */
    private suspend fun paymentGate(): Boolean {
        if (!io.vocaguard.billing.BillingManager.getInstance(context).needsPaymentNow()) return false
        _paymentRequired.value = true
        _serverRegStatus.value = ""
        return true
    }

    /** Call forwarding (silent USSD → auto-dial fallback) once registered. */
    private suspend fun turnOnForwardingAfterRegister() {
        if (enableForwardingNow()) {
            setCallForwardingEnabled(true)
            _serverRegStatus.value = str(R.string.st_protection_active)
        } else {
            _serverRegStatus.value = str(R.string.st_registered_tap_fwd)
        }
    }

    /** They paid (or restored a purchase / entered a staff code): finish what setup
     *  skipped — turn on call forwarding — and let onboarding carry on. */
    fun continueAfterPayment() {
        if (!_paymentRequired.value) return
        _paymentRequired.value = false
        viewModelScope.launch {
            _serverIsRegistering.value = true
            _serverRegStatus.value = str(R.string.st_activating)
            try {
                turnOnForwardingAfterRegister()
            } finally {
                _serverIsRegistering.value = false
            }
        }
    }

    /** Enable call forwarding. Tries a silent USSD first (works on some carriers);
     *  if that's rejected (common for CF supplementary-service codes), auto-dials the
     *  code via ACTION_CALL — the reliable path, same as the user dialing it (brief
     *  dialer flash). Returns true if either path was triggered. */
    private suspend fun enableForwardingNow(): Boolean {
        val code = sdm.getActivationCode(getApplication())
        if (code.isEmpty()) { Log.w("VGActivate", "no activation code — can't enable forwarding"); return false }
        val silentOk = kotlinx.coroutines.withTimeoutOrNull(12_000) { trySilentUssd(code) } ?: false
        Log.i("VGActivate", "silent USSD ok=$silentOk code=$code")
        if (silentOk) return true
        // Dialing needs VocaGuard on screen: from the background (e.g. the user is still
        // on the call screen after the detection call) Android drops the start silently
        // and we'd report "Protection active" with forwarding never set. Wait for the user
        // to come back (the "finish setup" notification prompts them).
        val inFront = kotlinx.coroutines.withTimeoutOrNull(60_000) {
            io.vocaguard.MainActivity.isInForeground.first { it }
        } ?: false
        if (!inFront) {
            Log.w("VGActivate", "app not in foreground — leaving forwarding to the manual button")
            return false
        }
        return try {
            io.vocaguard.service.SimChoice.call(context, code)   // on the protected SIM
            Log.i("VGActivate", "dialed CF code via ACTION_CALL: $code")
            true
        } catch (e: Exception) {
            Log.w("VGActivate", "ACTION_CALL for CF failed: ${e.message}")
            false
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun trySilentUssd(code: String): Boolean =
        io.vocaguard.service.TrialEndLeave.sendSilentUssd(context, code)

    /** True while the Call Forwarding card is sending a code to the carrier. */
    private val _forwardingBusy = MutableStateFlow(false)
    val forwardingBusy: StateFlow<Boolean> = _forwardingBusy.asStateFlow()

    /** Enable call forwarding on its own — onboarding's inline retry and the Settings
     *  card. The state flips only once the code actually went to the carrier. */
    fun enableCallForwarding() {
        if (_forwardingBusy.value) return
        viewModelScope.launch {
            _forwardingBusy.value = true
            try {
                if (paymentGate()) return@launch   // trial over, not paid: pay first
                if (enableForwardingNow()) setCallForwardingEnabled(true)
            } finally {
                _forwardingBusy.value = false
            }
        }
    }

    /** Turn call forwarding off (Settings card): pause protection, keep the account. */
    fun disableCallForwarding() {
        if (_forwardingBusy.value) return
        viewModelScope.launch {
            _forwardingBusy.value = true
            try {
                if (disableForwardingNow() != ForwardingOff.FAILED) setCallForwardingEnabled(false)
            } finally {
                _forwardingBusy.value = false
            }
        }
    }

    /** The registered number for display: Israeli numbers as 05X-XXX-XXXX, others +digits. */
    fun registeredPhoneDisplay(): String = displayNumber(sdm.getPhoneNumber())

    private fun displayNumber(raw: String): String {
        val d = raw.filter(Char::isDigit)
        if (d.isEmpty()) return ""
        return when {
            d.startsWith("972") && d.length == 12 -> "0${d.substring(3, 5)}-${d.substring(5, 8)}-${d.substring(8)}"
            d.startsWith("05") && d.length == 10  -> "${d.substring(0, 3)}-${d.substring(3, 6)}-${d.substring(6)}"
            else -> "+$d"
        }
    }

    /**
     * Cross-check (2026-12-13): the number the protected SIM itself reports, when it
     * differs from the registered (detected) one — formatted for display — else null.
     * Many Israeli SIMs report no number; then there's nothing to compare and no warning.
     */
    fun simMismatchNumber(): String? {
        val sim = io.vocaguard.service.SimChoice.simReportedNumber(context).filter(Char::isDigit)
        val reg = sdm.getPhoneNumber().filter(Char::isDigit)
        if (sim.length < 9 || reg.length < 9) return null
        return if (sim.takeLast(9) != reg.takeLast(9)) displayNumber(sim) else null
    }

    /**
     * Setup's "Change number" (the registered number is wrong, e.g. the detection
     * call went out on the other SIM of a dual-SIM phone). Undo it fully before
     * letting the user enter another number: turn its call forwarding off and delete
     * its account on the server — clearing only the phone's copy (as before
     * 2026-12-13) left the wrong number forwarding its calls to VocaGuard.
     * Stops (keeping everything) if forwarding can't be cancelled or the server
     * can't be reached, since the stored auth token is needed to delete later.
     */
    fun changeNumber() {
        if (_accountBusy.value) return
        viewModelScope.launch {
            _accountBusy.value = true
            try {
                if (sdm.isRegistered() || detectionSettings.callForwardingEnabled) {
                    _serverRegStatus.value = str(R.string.st_fwd_turning_off)
                    // UNCONFIRMED = went through the dialer, whose screen showed the
                    // carrier's answer; good enough here, the user is watching.
                    if (disableForwardingNow() == ForwardingOff.FAILED) {
                        _serverRegStatus.value =
                            str(R.string.st_fwd_off_failed, sdm.getDeactivationCode(getApplication()))
                        return@launch
                    }
                    setCallForwardingEnabled(false)
                }
                if (sdm.isRegistered()) {
                    _serverRegStatus.value = str(R.string.st_deleting)
                    if (!sdm.deleteFromServer()) {
                        _serverRegStatus.value = str(R.string.st_delete_no_server)
                        return@launch
                    }
                }
                unregisterFromServer()
                _serverRegStatus.value = ""
                updateServerPhoneInput("")
            } finally {
                _accountBusy.value = false
            }
        }
    }

    fun unregisterFromServer() {
        _smsCodePhone.value = null
        sdm.clear()
        _serverRegistered.value = false
        _serverSipExtension.value = ""
        _serverActivationCode.value = ""
        _serverRegStatus.value = str(R.string.st_unregistered)
        io.vocaguard.service.VocaGuardSipManager.reinitialize(getApplication())
    }
}
