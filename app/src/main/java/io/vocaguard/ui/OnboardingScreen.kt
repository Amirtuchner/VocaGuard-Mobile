package io.vocaguard.ui

import androidx.compose.foundation.clickable
import android.content.Intent
import io.vocaguard.R
import androidx.compose.ui.res.stringResource
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.ui.text.withStyle
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import android.telephony.TelephonyManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.vocaguard.service.ServerDetectionManager

// Minimal, senior-friendly onboarding: just Terms → Activate → Done. Everything that
// used to force the user into Android system settings (call screening, notification
// listener for SMS scanning, battery optimization) is removed from the required flow —
// the hardest friction for elderly users (pilot feedback 2026-11-12). Those are now
// optional one-taps on the final screen / in Settings.
// 2026-12-02: message protection (notification access) is back as an OPTIONAL page —
// link checking is useless if nobody grants access — with a plain Skip, no warning.
// The page also serves as Play's required disclosure before notification access.
// 2026-12-07: + Permissions step (explained, instead of system dialogs on first launch).
// 2026-12-09: 6 → 4 screens for older users. "Keep running" (battery) is now the last
// stage of Permissions; "Messages" (notification access) moved out of setup to the
// home screen's "protect your messages" card, as it isn't needed for call protection.
private const val TOTAL_STEPS = 4  // Terms · Permissions (+ battery) · Activate · Done
private const val PERMISSIONS_STEP = 1
private const val ACTIVATE_STEP = 2

/** Android 14+: may this app show a full-screen ring on the lock screen? */
private fun canFullScreen(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT < 34 ||
        context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()

private fun missingPermissions(context: android.content.Context): List<String> =
    PermissionsManager.REQUIRED_PERMISSIONS.filter {
        // POST_NOTIFICATIONS is only a runtime permission from Android 13.
        (it != android.Manifest.permission.POST_NOTIFICATIONS || android.os.Build.VERSION.SDK_INT >= 33) &&
        androidx.core.content.ContextCompat.checkSelfPermission(context, it) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

/** True if the app is exempt from battery optimization (won't be frozen in the background). */
private fun isBatteryUnrestricted(context: android.content.Context): Boolean {
    val pm = context.getSystemService(android.os.PowerManager::class.java)
    return pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
}

/**
 * Full-screen setup wizard shown once after install.
 * Guides the user through setup: terms, activation, background running, optional
 * message protection, done.
 */
@Composable
fun OnboardingScreen(
    permissionsManager: PermissionsManager,
    viewModel: SettingsViewModel = viewModel(),
    // Senior Mode (large text, simpler screens), offered on the first page so the
    // rest of setup is already large (2026-12-09). Lives in MainActivity's theme.
    seniorMode: Boolean = false,
    onSeniorModeChange: (Boolean) -> Unit = {},
    onFinish: () -> Unit
) {
    // Setup is read by older users first: high-contrast colours, larger body text.
    io.vocaguard.ui.theme.HighContrastLight(seniorMode) {
        // Surface (not a bare Box) so text without an explicit colour gets onBackground;
        // a Box left LocalContentColor at its default black, unreadable in dark mode (2026-12-17).
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            OnboardingContent(permissionsManager, viewModel, seniorMode, onSeniorModeChange, onFinish)
        }
    }
}

/** A clear edge for every box in setup (pale fills alone vanished on light screens). */
@Composable
private fun cardBorder() = androidx.compose.foundation.BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline)

/** "Read the full terms / privacy policy": a bordered button with bold dark text
 *  and an open icon, so it stands out from the card (was blue text on pale blue). */
@Composable
private fun DocLinkButton(
    text: String,
    icon: ImageVector = Icons.Default.Description,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        border = androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.primary
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            fontWeight = FontWeight.Bold,
            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
        )
    }
}

@Composable
private fun OnboardingContent(
    permissionsManager: PermissionsManager,
    viewModel: SettingsViewModel,
    seniorMode: Boolean,
    onSeniorModeChange: (Boolean) -> Unit,
    onFinish: () -> Unit
) {
    // Already registered (setup was left half-way, e.g. "Not now" on the payment
    // screen closes the app): resume at Activate, not the first screen (12-27).
    val resumeAtActivate = remember {
        try { io.vocaguard.service.ServerDetectionManager.isRegistered() } catch (_: Exception) { false }
    }
    var step by remember { mutableStateOf(if (resumeAtActivate) ACTIVATE_STEP else 0) }
    var termsAccepted by remember { mutableStateOf(resumeAtActivate) }
    // Next on Activate while registered but not forwarding: try forwarding first. It
    // goes through the payment check, so a returning user whose trial is over gets the
    // payment screen; before 12-27, Next skipped both.
    var fwdTried by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Re-check system permission states whenever the user returns from system settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    var callScreeningOk  by remember { mutableStateOf(permissionsManager.isCallScreeningEnabled()) }
    var batteryUnrestricted by remember { mutableStateOf(isBatteryUnrestricted(context)) }
    var missingPerms by remember { mutableStateOf(missingPermissions(context)) }
    var fullScreenOk by remember { mutableStateOf(canFullScreen(context)) }
    // Xiaomi / Redmi / POCO only (always true elsewhere): MIUI's Autostart switch.
    var autostartOk by remember { mutableStateOf(XiaomiAutostart.isOk(context)) }
    // Per-row status (allowed / can ask / Android won't ask again). A permission
    // Android won't ask for again can only be allowed on the app's settings page,
    // which the guide dialog walks the user through (2026-12-15).
    var permStatuses by remember { mutableStateOf(permStatuses(context)) }
    val permsBlocked = PermGroup.entries.filter { it.required }.let { req ->
        req.any { permStatuses[it] != PermStatus.GRANTED } &&
            req.none { permStatuses[it] == PermStatus.ASK }
    }
    // Settings steps shown on the screen itself (step 3's "tap %s"); null = hidden.
    var permStepsName by remember { mutableStateOf<String?>(null) }
    // One "Allow" tap runs every request in turn (2026-12-17): Android's permission
    // popups, then background running, then lock-screen calls. allowChain = next stage
    // (-1 = idle); each finished request bumps chainTick, which starts the next one.
    var allowChain by remember { mutableIntStateOf(-1) }
    // Until the user has tapped Allow once, the bottom button IS the Allow button: the
    // in-page one sat below the fold on small screens, so users saw only "Next" (12-27).
    var allowTried by rememberSaveable { mutableStateOf(false) }
    var chainTick by remember { mutableIntStateOf(0) }
    // "Android will ask one last time" before the second (final) system popup.
    var lastChanceGroups by remember { mutableStateOf<List<PermGroup>?>(null) }
    val permissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        missingPerms = missingPermissions(context)
        permStatuses = permStatuses(context)
        if (allowChain >= 0) chainTick++
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                missingPerms = missingPermissions(context)
                permStatuses = permStatuses(context)
                fullScreenOk = canFullScreen(context)
                callScreeningOk = permissionsManager.isCallScreeningEnabled()
                batteryUnrestricted = isBatteryUnrestricted(context)
                autostartOk = XiaomiAutostart.isOk(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val serverRegistered    by viewModel.serverRegistered.collectAsStateWithLifecycle()
    val serverRegStatus     by viewModel.serverRegStatus.collectAsStateWithLifecycle()
    val serverIsRegistering by viewModel.serverIsRegistering.collectAsStateWithLifecycle()
    val serverPhoneInput    by viewModel.serverPhoneInput.collectAsStateWithLifecycle()
    val phoneWarning        by viewModel.phoneWarning.collectAsStateWithLifecycle()
    val activationCode      by viewModel.serverActivationCode.collectAsStateWithLifecycle()
    val callForwardingEnabled by viewModel.callForwardingEnabled.collectAsStateWithLifecycle()
    val awaitingNumberVerify by viewModel.awaitingNumberVerify.collectAsStateWithLifecycle()
    val detectionFailed     by viewModel.detectionFailed.collectAsStateWithLifecycle()
    val smsCodePhone        by viewModel.smsCodePhone.collectAsStateWithLifecycle()
    val paymentRequired     by viewModel.paymentRequired.collectAsStateWithLifecycle()

    // Returning user whose free trial is already over: setup stops here, before call
    // forwarding, until they subscribe (or restore / enter a staff code). Then it
    // turns forwarding on and carries on with the remaining steps.
    if (paymentRequired) {
        val billing = io.vocaguard.billing.BillingManager.getInstance(context)
        val billingStatus by billing.status.collectAsStateWithLifecycle()
        val priceLine by billing.priceLine.collectAsStateWithLifecycle()
        LaunchedEffect(billingStatus) {
            if (billingStatus == io.vocaguard.billing.SubscriptionStatus.Active) {
                viewModel.continueAfterPayment()
            }
        }
        val activity = context as? android.app.Activity
        PaywallScreen(
            onSubscribeClick = { activity?.let { billing.startSubscriptionFlow(it) } },
            onRestoreClick   = { billing.restore(context) },
            priceLine        = priceLine,
            onRedeemCode     = { code -> billing.redeemReviewerCode(code) },
            // Nothing is switched on yet (no forwarding), so "not now" just closes.
            onLeaveClick     = { activity?.finishAndRemoveTask() },
            leaveLabel       = stringResource(R.string.paywall_not_now),
        )
        return
    }

    val callScreeningLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { callScreeningOk = permissionsManager.isCallScreeningEnabled() }

    // One-tap activation: detect the user's number, then register + enable call
    // forwarding in a single step. The CLI-capture verification call both reveals the
    // number (works where the SIM doesn't expose it, e.g. Israeli SIMs) and proves it
    // to the server. Only if that fails is manual entry offered (then an SMS code
    // proves the typed number). Server registration + forwarding follow automatically.
    // The detection call hands the screen to the phone's own call UI. Unannounced, that
    // looks like the app crashing (tester report 2026-12-02), so explain it first. A
    // retry after a failed detection skips the notice: the user has already seen it.
    var showDetectNotice by remember { mutableStateOf(false) }
    val onActivate: () -> Unit = {
        if (detectionFailed) viewModel.verifyNumberThenActivate() else showDetectNotice = true
    }
    if (showDetectNotice) {
        AlertDialog(
            onDismissRequest = { showDetectNotice = false },
            title = { Text(stringResource(R.string.ob_detect_title)) },
            text = {
                Text(
                    stringResource(R.string.ob_detect_body)
                )
            },
            confirmButton = {
                Button(onClick = {
                    showDetectNotice = false
                    viewModel.verifyNumberThenActivate()
                }) { Text(stringResource(R.string.common_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { showDetectNotice = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    // Battery-optimization exemption prompt (a single system "Allow" dialog) — hoisted
    // so the nav bar's soft-gate can trigger it too.
    val enableBattery: () -> Unit = {
        try {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + context.packageName))
            )
        } catch (e: Exception) {
            context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
    // Soft-gate: if the user tries to move past the battery step without granting it,
    // warn once that calls may be missed — but let them proceed (no hard block).
    var showBatteryWarning by remember { mutableStateOf(false) }
    var showPermsWarning by remember { mutableStateOf(false) }
    val guideEach = stringResource(R.string.perm_guide_each)
    val guideAny = stringResource(R.string.perm_guide_any)
    val groupNames = PermGroup.entries.associateWith { stringResource(it.sysName) }
    /** Ask Android for [groups] (those it will still ask for); READ_PHONE_NUMBERS
     *  (optional) rides along with Phone to cross-check the detected number. */
    fun launchAsk(groups: List<PermGroup>) {
        val perms = groups.filter { permStatuses[it] == PermStatus.ASK }
            .flatMap { it.perms }.filter { !isPermGranted(context, it) }.toMutableList()
        if (PermGroup.PHONE in groups) perms += android.Manifest.permission.READ_PHONE_NUMBERS
        markPermsAsked(context, perms)
        permissionsLauncher.launch(perms.toTypedArray())
    }
    /** Android's popup — but if a required permission was refused once already, this
     *  is Android's LAST ask: explain first, so it isn't refused for good by accident. */
    fun askFor(groups: List<PermGroup>) {
        val asked = askedPerms(context)
        val refusedOnce = groups.filter { g ->
            g.required && permStatuses[g] == PermStatus.ASK &&
                g.perms.any { !isPermGranted(context, it) && it in asked }
        }
        if (refusedOnce.isNotEmpty()) lastChanceGroups = groups else launchAsk(groups)
    }
    fun openAppSettings() {
        try {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null))
            )
        } catch (_: Exception) { }
    }
    // Blocked → straight to the app's settings page; the steps stay on the setup
    // screen for when the user comes back (no extra popup on the way).
    val requestPerms: () -> Unit = {
        if (permsBlocked) { permStepsName = guideEach; openAppSettings() }
        else askFor(PermGroup.entries.toList())   // Contacts optional: refusing it doesn't block setup
    }
    // Background running and lock-screen calls: launched for a result so the chain
    // continues when the user comes back from Android's box / settings page.
    val batteryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        batteryUnrestricted = isBatteryUnrestricted(context)
        if (allowChain >= 0) chainTick++
    }
    val fullScreenLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        fullScreenOk = canFullScreen(context)
        if (allowChain >= 0) chainTick++
    }
    val autostartLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        XiaomiAutostart.onReturnedFromSettings(context)
        autostartOk = XiaomiAutostart.isOk(context)
        if (allowChain >= 0) chainTick++
    }
    fun runAllowChain() {
        while (true) {
            when (allowChain) {
                0 -> {
                    allowChain = 1
                    if (PermGroup.entries.any { permStatuses[it] == PermStatus.ASK }) {
                        askFor(PermGroup.entries.toList()); return
                    }
                }
                1 -> {
                    allowChain = 2
                    if (!isBatteryUnrestricted(context)) {
                        try {
                            batteryLauncher.launch(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                .setData(Uri.parse("package:" + context.packageName)))
                            return
                        } catch (_: Exception) {
                            try {
                                batteryLauncher.launch(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                return
                            } catch (_: Exception) { }
                        }
                    }
                }
                2 -> {
                    allowChain = 3
                    if (!canFullScreen(context)) {
                        try {
                            fullScreenLauncher.launch(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.fromParts("package", context.packageName, null)))
                            return
                        } catch (_: Exception) { }
                    }
                }
                3 -> {
                    allowChain = 4
                    if (!XiaomiAutostart.isOk(context) &&
                        XiaomiAutostart.open(context) { autostartLauncher.launch(it) }) return
                }
                else -> { allowChain = -1; return }
            }
        }
    }
    LaunchedEffect(chainTick) { if (chainTick > 0 && allowChain >= 0) runAllowChain() }
    // Tapping one row asks for just that permission. Users (Xiaomi, 12-27) tapped the
    // circles expecting checkboxes and nothing happened.
    val onAskGroup: (PermGroup) -> Unit = { g ->
        if (permStatuses[g] == PermStatus.BLOCKED) { permStepsName = guideEach; openAppSettings() }
        else askFor(listOf(g))
    }
    val onAskBattery: () -> Unit = {
        try {
            batteryLauncher.launch(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:" + context.packageName)))
        } catch (_: Exception) {
            try { batteryLauncher.launch(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            catch (_: Exception) { }
        }
    }
    val onAskFullScreen: () -> Unit = {
        try {
            fullScreenLauncher.launch(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                Uri.fromParts("package", context.packageName, null)))
        } catch (_: Exception) { }
    }
    val onAskAutostart: () -> Unit = { XiaomiAutostart.open(context) { autostartLauncher.launch(it) } }
    val onAllowAll: () -> Unit = {
        allowTried = true
        // Only the settings page can allow what's left: go there with the steps on screen.
        if (permsBlocked && batteryUnrestricted && fullScreenOk && autostartOk) requestPerms()
        else { allowChain = 0; runAllowChain() }
    }
    lastChanceGroups?.let { groups ->
        val names = groups.filter { g ->
            g.required && permStatuses[g] == PermStatus.ASK
        }.joinToString(", ") { groupNames[it].orEmpty() }
        AlertDialog(
            onDismissRequest = { lastChanceGroups = null },
            icon = { Icon(Icons.Default.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.perm_again_title)) },
            text = { Text(stringResource(R.string.perm_again_body, names)) },
            confirmButton = {
                Button(onClick = { lastChanceGroups = null; launchAsk(groups) }) {
                    Text(stringResource(R.string.perm_again_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    lastChanceGroups = null
                    if (allowChain >= 0) chainTick++
                }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    val totalSteps = TOTAL_STEPS
    val displayStep = step
    fun nextStep() { step += 1 }
    fun prevStep() { step -= 1 }
    // Forwarding came on after that Next tap (possibly after paying): carry on.
    LaunchedEffect(callForwardingEnabled) {
        if (fwdTried && callForwardingEnabled && step == ACTIVATE_STEP) step = ACTIVATE_STEP + 1
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // ── Progress dots ────────────────────────────────────────────────────
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(totalSteps) { index ->
                Box(
                    modifier = Modifier
                        .size(if (index == displayStep) 12.dp else 8.dp)
                        .background(
                            color = if (index == displayStep)
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.outlineVariant,
                            shape = CircleShape
                        )
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // ── Step content ─────────────────────────────────────────────────────
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
            when (step) {
                0 -> TermsStep(
                    accepted       = termsAccepted,
                    onAcceptChange = { termsAccepted = it },
                    seniorMode     = seniorMode,
                    onSeniorModeChange = onSeniorModeChange,
                )
                PERMISSIONS_STEP -> PermissionsStep(
                    allGranted    = missingPerms.isEmpty(),
                    blocked       = permsBlocked,
                    onAllow       = onAllowAll,
                    statuses      = permStatuses,
                    onChangePermissions = { permStepsName = guideAny; openAppSettings() },
                    // Hide the steps once what they were for is allowed.
                    settingsSteps = permStepsName?.takeIf { it == guideAny || missingPerms.isNotEmpty() ||
                        permStatuses.values.any { s -> s == PermStatus.BLOCKED } },
                    fullScreenOk  = fullScreenOk,
                    batteryOk     = batteryUnrestricted,
                    autostartOk   = autostartOk,
                    showAllowButton = allowTried,
                    onAskGroup    = onAskGroup,
                    onAskBattery  = onAskBattery,
                    onAskFullScreen = onAskFullScreen,
                    onAskAutostart = onAskAutostart,
                )
                ACTIVATE_STEP -> RegistrationStep(
                    phoneInput      = serverPhoneInput,
                    onPhoneChange   = viewModel::updateServerPhoneInput,
                    // Manual "Register this number" also enables forwarding silently.
                    onRegister      = { viewModel.activateProtection(serverPhoneInput) },
                    phoneWarning    = phoneWarning,
                    onRegisterAnyway = { viewModel.activateProtection(serverPhoneInput, force = true) },
                    onActivate      = onActivate,
                    // Turns the old number's forwarding off and deletes its account first.
                    onChangeNumber  = viewModel::changeNumber,
                    registeredPhone = if (serverRegistered) viewModel.registeredPhoneDisplay() else "",
                    simMismatch     = if (serverRegistered) viewModel.simMismatchNumber() else null,
                    isRegistering   = serverIsRegistering,
                    isDetecting     = awaitingNumberVerify,
                    isRegistered    = serverRegistered,
                    status          = serverRegStatus,
                    forwardingEnabled = callForwardingEnabled,
                    onEnableForwarding = viewModel::enableCallForwarding,
                    detectionFailed = detectionFailed,
                    smsCodePhone    = smsCodePhone,
                    onSubmitCode    = viewModel::submitSmsCode,
                    onResendCode    = viewModel::resendSmsCode,
                    onCancelCode    = viewModel::cancelSmsVerification
                )
                TOTAL_STEPS - 1 -> AllSetStep(
                    isRegistered         = serverRegistered,
                    callScreeningOk      = callScreeningOk,
                    onEnableCallScreening = { callScreeningLauncher.launch(permissionsManager.createCallScreeningIntent()) }
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // ── Navigation buttons ───────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (step > 0) {
                TextButton(onClick = { prevStep() }) { Text(stringResource(R.string.onboarding_back)) }
            } else {
                Spacer(Modifier.width(64.dp))
            }

            val lastStep = TOTAL_STEPS - 1  // Done
            val bottomAllow = step == PERMISSIONS_STEP && !allowTried &&
                (missingPerms.isNotEmpty() || !batteryUnrestricted || !fullScreenOk || !autostartOk)
            Button(
                onClick = {
                    when {
                        bottomAllow -> onAllowAll()
                        step == ACTIVATE_STEP && serverRegistered && !callForwardingEnabled && !fwdTried -> {
                            fwdTried = true
                            viewModel.enableCallForwarding()
                        }
                        // Soft-gate: skipping the battery step un-granted risks missed calls.
                        step == PERMISSIONS_STEP && missingPerms.isNotEmpty() -> showPermsWarning = true
                        step == PERMISSIONS_STEP && !batteryUnrestricted -> showBatteryWarning = true
                        step < lastStep -> nextStep()
                        else -> onFinish()
                    }
                },
                // Activate is the one step the app can't work without: no account,
                // no forwarding, no protection. (It offers manual entry if detection fails.)
                enabled = when (step) {
                    0 -> termsAccepted
                    ACTIVATE_STEP -> serverRegistered
                    else -> true
                },
                modifier = Modifier.defaultMinSize(minWidth = 120.dp)
            ) {
                Text(when {
                    bottomAllow -> stringResource(R.string.common_allow)
                    step == lastStep -> stringResource(R.string.onboarding_get_started)
                    else -> stringResource(R.string.onboarding_next)
                })
            }
        }
    }

    if (showPermsWarning) {
        AlertDialog(
            onDismissRequest = { showPermsWarning = false },
            icon = { Icon(Icons.Default.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.ob_perms_warn_title)) },
            text = {
                Text(stringResource(R.string.ob_perms_warn_body))
            },
            confirmButton = {
                TextButton(onClick = { showPermsWarning = false; onAllowAll() }) { Text(stringResource(R.string.common_allow)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showPermsWarning = false
                    // Battery is on the same screen: still ask for it once before moving on.
                    if (!batteryUnrestricted) showBatteryWarning = true else nextStep()
                }) { Text(stringResource(R.string.common_skip_anyway)) }
            }
        )
    }

    if (showBatteryWarning) {
        AlertDialog(
            onDismissRequest = { showBatteryWarning = false },
            icon = { Icon(Icons.Default.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.ob_battery_warn_title)) },
            text = {
                Text(
                    stringResource(R.string.ob_battery_warn_body)
                )
            },
            confirmButton = {
                TextButton(onClick = { showBatteryWarning = false; enableBattery() }) {
                    Text(stringResource(R.string.common_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatteryWarning = false; nextStep() }) {
                    Text(stringResource(R.string.common_skip_anyway))
                }
            }
        )
    }
}

// ── Step composables ──────────────────────────────────────────────────────────

@Composable
private fun TermsStep(
    accepted: Boolean,
    onAcceptChange: (Boolean) -> Unit,
    seniorMode: Boolean,
    onSeniorModeChange: (Boolean) -> Unit,
) {
    val scrollState = rememberScrollState()
    // The whole step scrolls: its content (privacy card + full terms + consent row +
    // staff field) is taller than the fixed step area, and the parent Box centers an
    // overflowing child, which clipped the consent checkbox off the bottom. Scrolling
    // the whole column guarantees every element — including the checkbox — is reachable.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Language selection — picks the app language. For now it sets the spoken-alert
        // (TTS) voice and the speech locale immediately; on-screen text switches too once
        // the UI strings are translated (Phase 2). Tapping reloads the screen to apply it.
        val langCtx = LocalContext.current
        val langDs = remember { io.vocaguard.data.DetectionSettings.getInstance(langCtx) }
        val selectedLang = io.vocaguard.LocaleHelper.uiLanguage(langDs.locale)
        // The app language: screen text (via LocaleHelper) and the spoken-alert voice.
        // Screens show English until the values-iw/-ru/-ar translations are added.
        Text(stringResource(R.string.ob_language), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                Triple("English", "en-US", "en"),
                Triple("עברית", "he-IL", "iw"),
                Triple("Русский", "ru-RU", "ru"),
                Triple("العربية", "ar-SA", "ar"),
            ).forEach { (label, tag, code) ->
                val sel = selectedLang == code
                Button(
                    onClick = {
                        langDs.locale = tag
                        (langCtx as? android.app.Activity)?.recreate()
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    border = if (sel) null else cardBorder(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (sel) MaterialTheme.colorScheme.primary
                                         else MaterialTheme.colorScheme.surface,
                        contentColor = if (sel) MaterialTheme.colorScheme.onPrimary
                                       else MaterialTheme.colorScheme.onSurface
                    )
                ) { Text(label, style = MaterialTheme.typography.labelMedium) }
            }
        }

        // Large text & simpler screens: right under the language, before anything
        // to read, so an older user gets big text for the whole setup.
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSeniorModeChange(!seniorMode) },
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            border = cardBorder()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ob_senior_title), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.ob_senior_body), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = seniorMode, onCheckedChange = onSeniorModeChange)
            }
        }

        // Staff access hides behind a long-press on the title: a visible "Employee /
        // admin access" button on every new user's first screen was just noise.
        var showAdminDialog by remember { mutableStateOf(false) }
        StepIcon(icon = Icons.Default.Shield, isDone = accepted)
        Text(
            stringResource(R.string.ob_welcome_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures(onLongPress = { showAdminDialog = true })
            }
        )
        Text(
            stringResource(R.string.ob_welcome_body),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // Prominent, plain-language privacy promise — directly addresses users' top
        // concern: that granting permissions gives the app "control of my contacts"
        // (pilot feedback 2026-11-12). Shown before the legal text so it's not missed.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Lock, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.ob_privacy_promise),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        var showFullTerms by remember { mutableStateOf(false) }
        DocLinkButton(
            if (showFullTerms) stringResource(R.string.ob_terms_hide) else stringResource(R.string.ob_terms_show)
        ) { showFullTerms = !showFullTerms }
        if (showFullTerms) Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium,
            border = cardBorder()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    stringResource(R.string.ob_terms_heading),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
                TermsBullet(stringResource(R.string.ob_terms_1))
                TermsBullet(stringResource(R.string.ob_terms_2))
                TermsBullet(stringResource(R.string.ob_terms_3))
                TermsBullet(stringResource(R.string.ob_terms_4))
                TermsBullet(stringResource(R.string.ob_terms_5))
                TermsBullet(stringResource(R.string.ob_terms_6))
                TermsBullet(stringResource(R.string.ob_terms_7))
                var showTermsDoc by remember { mutableStateOf(false) }
                DocLinkButton(stringResource(R.string.ob_terms_full)) { showTermsDoc = true }
                if (showTermsDoc) LegalDocDialog(LegalDoc.TERMS, onDismiss = { showTermsDoc = false })

                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.ob_privacy_heading),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
                TermsBullet(stringResource(R.string.ob_privacy_1))
                TermsBullet(stringResource(R.string.ob_privacy_2))
                TermsBullet(stringResource(R.string.ob_privacy_3))
                TermsBullet(stringResource(R.string.ob_privacy_4))
                TermsBullet(stringResource(R.string.ob_privacy_5))
                // The full policy, in the app's language (same viewer as Settings).
                var showPolicy by remember { mutableStateOf(false) }
                DocLinkButton(stringResource(R.string.ob_privacy_full)) { showPolicy = true }
                if (showPolicy) PrivacyPolicyDialog(onDismiss = { showPolicy = false })
                // Translations only: the English terms are the binding version.
                val governing = stringResource(R.string.ob_terms_governing)
                if (governing.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(governing, style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Checkbox(checked = accepted, onCheckedChange = onAcceptChange)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.ob_terms_agree),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        if (!accepted) {
            Text(
                stringResource(R.string.ob_terms_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        // Employee / admin access — VocaGuard staff enter a key to use the app for
        // free (no payment details; skips the paywall). Internal; English-only.
        // Opened by long-pressing the title above.
        var adminKey by remember { mutableStateOf("") }
        var adminError by remember { mutableStateOf(false) }
        var adminOk by remember { mutableStateOf(false) }
        if (adminOk) {
            Text(
                "✓ Employee access unlocked — the app is free for you.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (showAdminDialog) {
            AlertDialog(
                onDismissRequest = { showAdminDialog = false; adminError = false },
                title = { Text("Employee access") },
                text = {
                    Column {
                        OutlinedTextField(
                            value = adminKey,
                            onValueChange = { adminKey = it; adminError = false },
                            singleLine = true,
                            isError = adminError,
                            label = { Text("Admin key") }
                        )
                        if (adminError) {
                            Text(
                                "Invalid key",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val ok = io.vocaguard.billing.BillingManager
                            .getInstance(langCtx).redeemReviewerCode(adminKey)
                        if (ok) { adminOk = true; showAdminDialog = false } else adminError = true
                    }) { Text("Unlock") }
                },
                dismissButton = {
                    TextButton(onClick = { showAdminDialog = false; adminError = false }) { Text(stringResource(R.string.common_cancel)) }
                }
            )
        }
    }
}

@Composable
private fun TermsBullet(text: String) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
        Text("•  ", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f))
    }
}

@Composable
private fun WelcomeStep() {
    StepLayout(
        icon        = Icons.Default.Shield,
        title       = stringResource(R.string.ob_welcome_title),
        description = "Let's get you set up in a few quick steps so VocaGuard can protect you from scam calls."
    )
}

@Composable
private fun CallScreeningStep(isDone: Boolean, onEnable: () -> Unit) {
    StepLayout(
        icon        = Icons.Default.Phone,
        title       = "Set as Call Screener",
        description = "Set VocaGuard as your default call screening app to identify and filter known scam numbers before your phone rings.",
        isDone      = isDone,
        actionLabel = "Enable",
        onAction    = onEnable
    )
}

@Composable
private fun RegistrationStep(
    phoneInput: String,
    onPhoneChange: (String) -> Unit,
    onRegister: () -> Unit,
    phoneWarning: String?,
    onRegisterAnyway: () -> Unit,
    onActivate: () -> Unit,
    onChangeNumber: () -> Unit,
    registeredPhone: String,
    simMismatch: String?,
    isRegistering: Boolean,
    isDetecting: Boolean,
    isRegistered: Boolean,
    status: String,
    forwardingEnabled: Boolean,
    onEnableForwarding: () -> Unit,
    detectionFailed: Boolean,
    smsCodePhone: String?,
    onSubmitCode: (String) -> Unit,
    onResendCode: () -> Unit,
    onCancelCode: () -> Unit
) {
    val busy = isRegistering || isDetecting
    // Manual entry only once automatic detection has failed (or a typed number needs
    // fixing): the detection call is reliable and proves the number, typing isn't.
    // "Not your number?" means detection found the wrong one (other SIM, a number the
    // user doesn't want protected): detecting again would find it again, so go
    // straight to typing (2026-12-15 user report).
    var wantsManual by rememberSaveable { mutableStateOf(false) }
    val showManual = detectionFailed || phoneWarning != null || wantsManual
    // Scrolls: the step area is a fixed-height centred Box, which clips an overflowing child.
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = Icons.Default.CloudUpload, isDone = isRegistered)
        Text(
            text = stringResource(R.string.ob_activate_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(R.string.ob_activate_body),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (smsCodePhone != null && !isRegistered) {
            // A code is on its way: that's the only thing to do on this screen now.
            SmsCodeEntry(
                phone    = smsCodePhone,
                busy     = busy,
                onSubmit = onSubmitCode,
                onResend = onResendCode,
                onCancel = onCancelCode
            )
        } else {
        // Dual-SIM: ask which line to protect, so the detection call and the forwarding
        // codes go out on that SIM (otherwise the other line could end up protected).
        if (!isRegistered) {
            val simCtx = LocalContext.current
            val sims = remember { io.vocaguard.service.SimChoice.activeSims(simCtx) }
            if (sims.size >= 2) {
                var chosen by remember {
                    val stored = io.vocaguard.service.SimChoice.chosenSubId(simCtx)
                    val def = android.telephony.SubscriptionManager.getDefaultVoiceSubscriptionId()
                    mutableStateOf(when {
                        sims.any { it.subId == stored } -> stored
                        sims.any { it.subId == def }    -> def
                        else                            -> sims.first().subId
                    })
                }
                LaunchedEffect(chosen) { io.vocaguard.service.SimChoice.choose(simCtx, chosen) }
                Text(
                    text = stringResource(R.string.ob_which_sim),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Column(Modifier.fillMaxWidth()) {
                    sims.forEach { sim ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) { chosen = sim.subId }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = chosen == sim.subId, enabled = !busy,
                                onClick = { chosen = sim.subId })
                            Text(
                                stringResource(R.string.ob_sim_label, sim.slot + 1, sim.carrier).trimEnd(' ', '–', '-'),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            }
        }
        // Primary one-tap CTA: detect number → register → enable forwarding.
        // Hidden while the user is typing a number themselves (it would detect the
        // number they just said is wrong); a small link below brings it back.
        if (!(wantsManual && !isRegistered)) Button(
            onClick = onActivate,
            enabled = !busy && !isRegistered,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Text(when {
                    isRegistered    -> stringResource(R.string.ob_protected_check)
                    detectionFailed -> stringResource(R.string.ob_try_detect_again)
                    else            -> stringResource(R.string.ob_activate_button)
                })
            }
        }

        if (!isRegistered) {
            if (showManual) {
                Text(
                    text = stringResource(if (wantsManual) R.string.ob_manual_hint_direct else R.string.ob_manual_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                OutlinedTextField(
                    value = phoneInput,
                    onValueChange = onPhoneChange,
                    label = { Text(stringResource(R.string.ob_phone_label)) },
                    placeholder = { Text("+972 50 123 4567") },
                    isError = phoneWarning != null,
                    supportingText = {
                        Text(phoneWarning ?: stringResource(R.string.ob_phone_support))
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                val submitLabel = if (phoneWarning != null) stringResource(R.string.ob_use_anyway)
                                  else stringResource(R.string.ob_text_me_code)
                val onSubmit = if (phoneWarning != null) onRegisterAnyway else onRegister
                if (wantsManual) {
                    // The main action on this screen now: a filled button.
                    Button(onClick = onSubmit, enabled = !busy && phoneInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text(submitLabel) }
                    TextButton(onClick = { wantsManual = false }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ob_detect_auto))
                    }
                } else {
                    OutlinedButton(onClick = onSubmit, enabled = !busy && phoneInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text(submitLabel) }
                }
            }
        } else {
            // Registered. Show WHICH number, so a wrong one (other SIM, typo) is
            // obvious and "Change number" below makes sense. Kept left-to-right
            // inside Hebrew/Arabic text.
            if (registeredPhone.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.ob_protected_number, androidx.core.text.BidiFormatter.getInstance().unicodeWrap(registeredPhone, androidx.core.text.TextDirectionHeuristicsCompat.LTR)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
            // Cross-check: the SIM reports a different number than the one detected.
            if (simMismatch != null) {
                Text(
                    text = stringResource(R.string.ob_sim_mismatch, androidx.core.text.BidiFormatter.getInstance().unicodeWrap(simMismatch, androidx.core.text.TextDirectionHeuristicsCompat.LTR)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
            }
            // Forwarding is set by the same Activate tap; if the carrier
            // didn't accept it, offer an inline retry here (still one screen).
            if (forwardingEnabled) {
                Text(
                    text = stringResource(R.string.ob_forwarding_on),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center
                )
            } else {
                Button(onClick = onEnableForwarding, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.ob_turn_on_forwarding))
                }
            }
            // Was a small "Change number" text link that older users missed.
            DocLinkButton(stringResource(R.string.ob_not_your_number), Icons.Default.Edit) {
                wantsManual = true
                onChangeNumber()
            }
        }
        }
        if (status.isNotEmpty()) {
            // Progress ("Detecting your number…") used to show in red — everything
            // that wasn't "registered" counted as an error. Only real failures are red.
            val failed = Regex("couldn't|could not|can't|failed|invalid|error|too many|expired|isn't right|" +
                "לא הצלחנו|לא ניתן|נכשלה|שגוי|יותר מדי|פג|" +
                "не удалось|ошибка|неверн|слишком много|истёк|" +
                "تعذّر|فشل|غير صحيح|كثيرة جداً|انتهت صلاحية|لا يمكن", RegexOption.IGNORE_CASE)
                .containsMatchIn(status)
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                color = when {
                    isRegistered -> MaterialTheme.colorScheme.primary
                    failed       -> MaterialTheme.colorScheme.error
                    else         -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Final onboarding screen. Confirms protection is on, and offers the previously-forced
 * permissions (call screening, battery) as CLEARLY OPTIONAL one-taps — a senior can just
 * tap "Get Started", while a caregiver can switch on the extras. Nothing here blocks finishing.
 */
@Composable
private fun AllSetStep(
    isRegistered: Boolean,
    callScreeningOk: Boolean,
    onEnableCallScreening: () -> Unit
) {
    // Scrolls: the "important notice" box was clipped on smaller / large-text screens.
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = Icons.Default.CheckCircle, isDone = isRegistered)
        Text(
            text = if (isRegistered) stringResource(R.string.ob_allset_title) else stringResource(R.string.ob_almost),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = if (isRegistered)
                stringResource(R.string.ob_allset_body)
            else
                stringResource(R.string.ob_allset_body_no),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.ob_optional_extra),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OptionalExtra(
            label = stringResource(R.string.ob_block_known),
            done = callScreeningOk,
            onEnable = onEnableCallScreening
        )
        // 2026-12-28: a 12-second echo test, so a phone whose voice doesn't reach
        // callers is found now instead of by the first real caller.
        if (isRegistered) {
            var showSoundTest by remember { mutableStateOf(false) }
            OptionalExtra(
                label = stringResource(R.string.ob_sound_test),
                done = false,
                onEnable = { showSoundTest = true }
            )
            if (showSoundTest) SoundTestDialog(onDismiss = { showSoundTest = false })
        }
        Text(
            text = stringResource(R.string.ob_later_in_settings),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        // Forwarding lives at the carrier and survives uninstall. Said here, after
        // setup, as a tip — on the Activate screen it read as "this app can break your
        // calls" at the moment people decide whether to trust it (2026-12-07).
        if (isRegistered) {
            val ctx = LocalContext.current
            val code = remember { ServerDetectionManager.getDeactivationCode(ctx) }
            Spacer(Modifier.height(8.dp))
            // "Important notice" box (was a small "Tip:" line, 2026-12-15).
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.medium,
                border = cardBorder()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Info, contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ob_important_notice),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        text = stringResource(R.string.ob_uninstall_tip, code),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

/** Explains the runtime permissions BEFORE Android's dialogs appear, and recovers
 *  when they were denied for good (only the app's settings page can grant them). */
@Composable
private fun PermissionsStep(
    allGranted: Boolean,
    blocked: Boolean,
    onAllow: () -> Unit,
    statuses: Map<PermGroup, PermStatus>,
    onChangePermissions: () -> Unit,
    settingsSteps: String?,
    fullScreenOk: Boolean,
    batteryOk: Boolean,
    autostartOk: Boolean,
    showAllowButton: Boolean,
    onAskGroup: (PermGroup) -> Unit,
    onAskBattery: () -> Unit,
    onAskFullScreen: () -> Unit,
    onAskAutostart: () -> Unit,
) {
    // Everything the single Allow handles besides Android's permission popups.
    val extrasOk = fullScreenOk && batteryOk && autostartOk
    Column(
        // Scrolls: with per-row buttons and the "Change permissions" link (and Senior
        // Mode's larger text) the step is taller than the screen.
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        StepIcon(icon = Icons.Default.Security, isDone = allGranted && extrasOk)
        Text(
            stringResource(R.string.ob_perm_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            stringResource(R.string.ob_perm_intro),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        // One row per request, with why it's needed. A single "Allow" below asks for
        // all of them in turn (2026-12-17); each row turns ✓ once it's allowed.
        PermissionReason(Icons.Default.Phone, stringResource(R.string.ob_perm_phone),
            stringResource(R.string.ob_perm_phone_why), statuses[PermGroup.PHONE] == PermStatus.GRANTED) { onAskGroup(PermGroup.PHONE) }
        PermissionReason(Icons.Default.Mic, stringResource(R.string.ob_perm_mic),
            stringResource(R.string.ob_perm_mic_why), statuses[PermGroup.MIC] == PermStatus.GRANTED) { onAskGroup(PermGroup.MIC) }
        PermissionReason(Icons.Default.Notifications, stringResource(R.string.ob_perm_notif),
            stringResource(R.string.ob_perm_notif_why), statuses[PermGroup.NOTIF] == PermStatus.GRANTED) { onAskGroup(PermGroup.NOTIF) }
        PermissionReason(Icons.Default.BatteryChargingFull, stringResource(R.string.ob_perm_bg),
            stringResource(R.string.ob_perm_bg_why), batteryOk, onAskBattery)
        // Xiaomi / Redmi / POCO: without Autostart, calls don't ring once the app is closed.
        if (XiaomiAutostart.isXiaomi) PermissionReason(Icons.Default.PowerSettingsNew,
            stringResource(R.string.ob_perm_autostart), stringResource(R.string.ob_perm_autostart_why),
            autostartOk, onAskAutostart)
        // Android 14+ only; older phones always allow it, so no row.
        if (android.os.Build.VERSION.SDK_INT >= 34) PermissionReason(Icons.Default.ScreenLockPortrait,
            stringResource(R.string.ob_perm_fs), stringResource(R.string.ob_perm_fs_why), fullScreenOk, onAskFullScreen)
        // Optional (no "Extra:" prefix in the text any more): say so in the title.
        PermissionReason(Icons.Default.Contacts,
            stringResource(R.string.perm_label_contacts) + " (" + stringResource(R.string.common_optional) + ")",
            stringResource(R.string.perm_desc_contacts), statuses[PermGroup.CONTACTS] == PermStatus.GRANTED) { onAskGroup(PermGroup.CONTACTS) }
        if (android.os.Build.VERSION.SDK_INT >= 31) PermissionReason(Icons.Default.Bluetooth,
            stringResource(R.string.ob_perm_nearby) + " (" + stringResource(R.string.common_optional) + ")",
            stringResource(R.string.ob_perm_nearby_why), statuses[PermGroup.NEARBY] == PermStatus.GRANTED) { onAskGroup(PermGroup.NEARBY) }
        if (!(allGranted && extrasOk)) {
            if (!allGranted) {
                // "Only this time" for the microphone expires minutes after setup, so the
                // first protected call would have no audio (2026-12-13).
                Text(
                    stringResource(R.string.ob_perm_mic_while_using),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
            val settingsOnly = blocked && extrasOk
            if (!settingsOnly) Text(
                stringResource(R.string.ob_perm_one_tap),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )
            // Blocked: opens the step-by-step settings guide (was a red error line).
            // Before the first tap the bottom bar button is "Allow"; this one is for retries.
            if (showAllowButton) Button(onClick = onAllow, modifier = Modifier.fillMaxWidth()) {
                Text(if (settingsOnly) stringResource(R.string.ob_open_settings_allow) else stringResource(R.string.common_allow))
            }
        } else {
            Text(stringResource(R.string.common_done), style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
        // How to allow it in the phone's settings, kept on screen for when the user
        // comes back from the settings page.
        if (settingsSteps != null) Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
            border = cardBorder()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Settings, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.perm_guide_title),
                        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                }
                Text(stringResource(R.string.perm_guide_body, settingsSteps),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        // Always there: to fix a wrong choice (e.g. microphone "Only this time"), even
        // after everything shows as allowed.
        TextButton(onClick = onChangePermissions, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.perm_change), fontWeight = FontWeight.Bold,
                textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)
        }
    }
}

@Composable
private fun PermissionReason(icon: ImageVector, title: String, why: String, granted: Boolean, onAsk: () -> Unit) {
    // Allowed before the user did anything here (Android grants lock-screen calls to
    // calling apps at install): a ✓ on arrival read as a pre-ticked checkbox (12-29).
    val alreadyAllowed = remember { granted }
    // The whole row is the tap target while not allowed (the circle looks like a checkbox).
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()
        .then(if (granted) Modifier else Modifier.clickable(onClick = onAsk))) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)) { append(title) }
                    append(" — $why")
                },
                style = MaterialTheme.typography.bodyMedium
            )
            if (granted && alreadyAllowed) {
                Text(
                    stringResource(R.string.perm_already_allowed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        // ✓ once allowed; an empty circle until then (the one "Allow" below asks for it).
        if (granted) {
            Icon(Icons.Default.CheckCircle, contentDescription = stringResource(R.string.perm_allowed),
                tint = androidx.compose.ui.graphics.Color(0xFF1B7A4E), modifier = Modifier.size(28.dp))
        } else {
            Icon(Icons.Default.RadioButtonUnchecked, contentDescription = null,
                tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(28.dp))
        }
    }
}

// ── Permission status (per row) ──────────────────────────────────────────────

/** Rows of the permissions screen, grouped as Android's settings page shows them. */
private enum class PermGroup(val perms: List<String>, @androidx.annotation.StringRes val sysName: Int, val required: Boolean) {
    PHONE(listOf(android.Manifest.permission.READ_PHONE_STATE, android.Manifest.permission.ANSWER_PHONE_CALLS,
        android.Manifest.permission.CALL_PHONE), R.string.perm_sys_phone, true),
    MIC(listOf(android.Manifest.permission.RECORD_AUDIO), R.string.perm_sys_mic, true),
    NOTIF(listOf(android.Manifest.permission.POST_NOTIFICATIONS), R.string.perm_sys_notif, true),
    CONTACTS(listOf(android.Manifest.permission.READ_CONTACTS), R.string.perm_sys_contacts, false),
    // "Nearby devices" (Android 12+): without it calls can't play through a car or
    // Bluetooth headset; asked during setup so nobody meets it while driving (12-29).
    // Empty list before Android 12 → always counts as allowed.
    NEARBY(if (android.os.Build.VERSION.SDK_INT >= 31) listOf(android.Manifest.permission.BLUETOOTH_CONNECT)
        else emptyList(), R.string.perm_sys_nearby, false),
}

/** GRANTED; ASK = Android will still show its dialog; BLOCKED = asked before, denied,
 *  and Android won't ask again (only the app's settings page can allow it). */
private enum class PermStatus { GRANTED, ASK, BLOCKED }

private const val PERM_PREFS = "vg_perm_asked"

private fun isPermGranted(context: android.content.Context, perm: String): Boolean =
    (perm == android.Manifest.permission.POST_NOTIFICATIONS && android.os.Build.VERSION.SDK_INT < 33) ||
        androidx.core.content.ContextCompat.checkSelfPermission(context, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

/** Remembers which permissions were requested: before the first request Android also
 *  reports "no rationale", which would otherwise look like "won't ask again". */
private fun markPermsAsked(context: android.content.Context, perms: List<String>) {
    val prefs = context.getSharedPreferences(PERM_PREFS, android.content.Context.MODE_PRIVATE)
    prefs.edit().putStringSet("asked", (prefs.getStringSet("asked", emptySet()) ?: emptySet()) + perms).apply()
}

private fun askedPerms(context: android.content.Context): Set<String> =
    context.getSharedPreferences(PERM_PREFS, android.content.Context.MODE_PRIVATE)
        .getStringSet("asked", emptySet()) ?: emptySet()

private fun permStatuses(context: android.content.Context): Map<PermGroup, PermStatus> {
    val asked = askedPerms(context)
    val act = context as? android.app.Activity
    return PermGroup.entries.associateWith { g ->
        val missing = g.perms.filter { !isPermGranted(context, it) }
        when {
            missing.isEmpty() -> PermStatus.GRANTED
            act != null && missing.all { it in asked && !act.shouldShowRequestPermissionRationale(it) } -> PermStatus.BLOCKED
            else -> PermStatus.ASK
        }
    }
}

@Composable
private fun OptionalExtra(label: String, done: Boolean, onEnable: () -> Unit) {
    if (done) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Default.CheckCircle, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        OutlinedButton(onClick = onEnable, modifier = Modifier.fillMaxWidth(0.85f)) {
            Text(label)
        }
    }
}

// ── Shared layout helpers ─────────────────────────────────────────────────────

@Composable
private fun StepLayout(
    icon: ImageVector,
    title: String,
    description: String,
    isDone: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = icon, isDone = isDone)
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (actionLabel != null && onAction != null && !isDone) {
            Button(
                onClick = onAction,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(actionLabel)
            }
        }
        if (isDone) {
            Text(
                text = stringResource(R.string.common_done),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun StepIcon(icon: ImageVector, isDone: Boolean) {
    Box(
        modifier = Modifier
            .size(100.dp)
            .background(
                color = if (isDone)
                    MaterialTheme.colorScheme.primaryContainer
                else
                    MaterialTheme.colorScheme.surfaceVariant,
                shape = CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = if (isDone) Icons.Default.CheckCircle else icon,
            contentDescription = null,
            modifier = Modifier.size(52.dp),
            tint = if (isDone)
                MaterialTheme.colorScheme.onPrimaryContainer
            else
                MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
