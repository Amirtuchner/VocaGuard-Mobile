package io.vocaguard.ui

import android.content.Intent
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
private const val TOTAL_STEPS = 6  // Terms · Permissions · Activate · Keep-running · Messages · Done
private const val PERMISSIONS_STEP = 1
private const val ACTIVATE_STEP = 2
private const val BATTERY_STEP = 3
private const val MESSAGES_STEP = 4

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
    onFinish: () -> Unit
) {
    var step by remember { mutableStateOf(0) }
    var termsAccepted by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Re-check system permission states whenever the user returns from system settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    var callScreeningOk  by remember { mutableStateOf(permissionsManager.isCallScreeningEnabled()) }
    var notificationListenerOk by remember { mutableStateOf(permissionsManager.hasNotificationListenerAccess()) }
    var batteryUnrestricted by remember { mutableStateOf(isBatteryUnrestricted(context)) }
    var missingPerms by remember { mutableStateOf(missingPermissions(context)) }
    var fullScreenOk by remember { mutableStateOf(canFullScreen(context)) }
    // After a request comes back still missing something with no rationale to show,
    // Android won't ask again: only the app's settings page can grant it now.
    var permsBlocked by remember { mutableStateOf(false) }
    val permissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        missingPerms = missingPermissions(context)
        val act = context as? android.app.Activity
        permsBlocked = missingPerms.isNotEmpty() && act != null &&
            missingPerms.none { p -> act.shouldShowRequestPermissionRationale(p) }
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                missingPerms = missingPermissions(context)
                if (missingPerms.isEmpty()) permsBlocked = false
                fullScreenOk = canFullScreen(context)
                callScreeningOk = permissionsManager.isCallScreeningEnabled()
                notificationListenerOk = permissionsManager.hasNotificationListenerAccess()
                batteryUnrestricted = isBatteryUnrestricted(context)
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
            title = { Text("A quick call to find your number") },
            text = {
                Text(
                    "VocaGuard will now call its own number for a few seconds to detect " +
                    "your phone number. Your phone's call screen will open — this is " +
                    "normal, you don't need to do anything.\n\n" +
                    "When the call ends, VocaGuard comes back to finish setup. If it " +
                    "doesn't, tap the VocaGuard notification or open the app again."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showDetectNotice = false
                    viewModel.verifyNumberThenActivate()
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { showDetectNotice = false }) { Text("Cancel") }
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
    val requestPerms: () -> Unit = {
        if (permsBlocked) {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null))
            )
        } else {
            permissionsLauncher.launch(PermissionsManager.REQUIRED_PERMISSIONS)
        }
    }

    val totalSteps = TOTAL_STEPS
    val displayStep = step
    fun nextStep() { step += 1 }
    fun prevStep() { step -= 1 }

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
                    onAcceptChange = { termsAccepted = it }
                )
                PERMISSIONS_STEP -> PermissionsStep(
                    allGranted    = missingPerms.isEmpty(),
                    blocked       = permsBlocked,
                    onAllow       = requestPerms,
                    fullScreenOk  = fullScreenOk,
                    onAllowFullScreen = {
                        try {
                            context.startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    Uri.fromParts("package", context.packageName, null))
                            )
                        } catch (_: Exception) { }
                    }
                )
                ACTIVATE_STEP -> RegistrationStep(
                    phoneInput      = serverPhoneInput,
                    onPhoneChange   = viewModel::updateServerPhoneInput,
                    // Manual "Register this number" also enables forwarding silently.
                    onRegister      = { viewModel.activateProtection(serverPhoneInput) },
                    phoneWarning    = phoneWarning,
                    onRegisterAnyway = { viewModel.activateProtection(serverPhoneInput, force = true) },
                    onActivate      = onActivate,
                    onChangeNumber  = {
                        viewModel.unregisterFromServer()
                        viewModel.updateServerPhoneInput("")
                    },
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
                BATTERY_STEP -> BatteryOptimizationStep(
                    isDone   = batteryUnrestricted,
                    onEnable = enableBattery
                )
                MESSAGES_STEP -> NotificationListenerStep(
                    isDone   = notificationListenerOk,
                    onEnable = { permissionsManager.openNotificationListenerSettings() }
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
                TextButton(onClick = { prevStep() }) { Text("Back") }
            } else {
                Spacer(Modifier.width(64.dp))
            }

            val lastStep = TOTAL_STEPS - 1  // Done
            Button(
                onClick = {
                    when {
                        // Soft-gate: skipping the battery step un-granted risks missed calls.
                        step == PERMISSIONS_STEP && missingPerms.isNotEmpty() -> showPermsWarning = true
                        step == BATTERY_STEP && !batteryUnrestricted -> showBatteryWarning = true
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
                    step == lastStep -> "Get Started"
                    // Optional page: say plainly that moving on means skipping it.
                    step == MESSAGES_STEP && !notificationListenerOk -> "Skip"
                    else -> "Next"
                })
            }
        }
    }

    if (showPermsWarning) {
        AlertDialog(
            onDismissRequest = { showPermsWarning = false },
            icon = { Icon(Icons.Default.Warning, contentDescription = null) },
            title = { Text("VocaGuard can't connect calls yet") },
            text = {
                Text("Without these permissions your protected calls can't ring or be answered. " +
                    "You can allow them now, or later from the home screen.")
            },
            confirmButton = {
                TextButton(onClick = { showPermsWarning = false; requestPerms() }) { Text("Allow") }
            },
            dismissButton = {
                TextButton(onClick = { showPermsWarning = false; nextStep() }) { Text("Skip anyway") }
            }
        )
    }

    if (showBatteryWarning) {
        AlertDialog(
            onDismissRequest = { showBatteryWarning = false },
            icon = { Icon(Icons.Default.Warning, contentDescription = null) },
            title = { Text("Keep VocaGuard working?") },
            text = {
                Text(
                    "If you skip this, Android may put VocaGuard to sleep to save battery — " +
                    "and it could miss scam calls. We strongly recommend allowing it."
                )
            },
            confirmButton = {
                TextButton(onClick = { showBatteryWarning = false; enableBattery() }) {
                    Text("Allow")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatteryWarning = false; nextStep() }) {
                    Text("Skip anyway")
                }
            }
        )
    }
}

// ── Step composables ──────────────────────────────────────────────────────────

@Composable
private fun TermsStep(accepted: Boolean, onAcceptChange: (Boolean) -> Unit) {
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
        // Only the spoken alerts change for now (screens are English until the UI is
        // translated), so say so — an unlabelled "עברית" that changed nothing on
        // screen looked broken (2026-12-07 setup review).
        Text("Voice alert language", style = MaterialTheme.typography.labelMedium,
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
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (sel) MaterialTheme.colorScheme.primary
                                         else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (sel) MaterialTheme.colorScheme.onPrimary
                                       else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) { Text(label, style = MaterialTheme.typography.labelMedium) }
            }
        }

        // Staff access hides behind a long-press on the title: a visible "Employee /
        // admin access" button on every new user's first screen was just noise.
        var showAdminDialog by remember { mutableStateOf(false) }
        StepIcon(icon = Icons.Default.Shield, isDone = accepted)
        Text(
            "Welcome to VocaGuard",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures(onLongPress = { showAdminDialog = true })
            }
        )
        Text(
            "VocaGuard listens to calls from unknown numbers and warns you the moment it " +
            "hears a scam.",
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
                    "Your privacy is protected. VocaGuard never uploads, sells, or shares your " +
                    "contacts — they stay on your phone. We only ask for the permissions needed " +
                    "to screen and connect your calls, and nothing more.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        var showFullTerms by remember { mutableStateOf(false) }
        TextButton(onClick = { showFullTerms = !showFullTerms }) {
            Text(if (showFullTerms) "Hide the full terms" else "Read the full Terms of Use and Privacy Policy")
        }
        if (showFullTerms) Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    "Terms of Use",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
                TermsBullet("VocaGuard routes your calls through a secure server to detect scams in real time.")
                TermsBullet("No call audio is stored. Audio is processed in memory and discarded immediately after the call.")
                TermsBullet("VocaGuard does not guarantee 100% scam detection. Some scam calls may not be identified.")
                TermsBullet("By using this app you release VocaGuard from any claims or liability for undetected scam calls or resulting financial loss.")
                TermsBullet("Where the law requires it (for example, calls involving US or Canadian numbers), callers hear a short notice before the call connects: \"This call may be recorded and monitored for fraud protection. By staying on the line, you consent to this.\" Calls between Israeli numbers do not play it.")
                TermsBullet("By enabling call forwarding you consent to this analysis and accept sole responsibility for compliance with call monitoring laws in your jurisdiction.")
                TermsBullet("Subscription billing is handled through Google Play.")

                Spacer(Modifier.height(8.dp))
                Text(
                    "Privacy Policy",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
                TermsBullet("Your phone number and FCM device token are stored on our server (Hetzner, Germany) to route scam alerts to your device. You can request deletion at any time.")
                TermsBullet("Call transcripts of flagged calls are stored locally on your device only and are never uploaded to our servers.")
                TermsBullet("Anonymous crash reports are sent to Firebase Crashlytics. They contain no call audio or phone numbers.")
                TermsBullet("We do not sell, rent, or share your personal data with third parties. We do not use advertising networks.")
                TermsBullet("When the Notification Listener is enabled, only messages from unknown senders are analysed. Messages from saved contacts are never scanned and no message content is transmitted to our servers.")
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Checkbox(checked = accepted, onCheckedChange = onAcceptChange)
            Spacer(Modifier.width(8.dp))
            Text(
                "I have read and agree to the Terms of Use and Privacy Policy",
                style = MaterialTheme.typography.bodyMedium
            )
        }
        if (!accepted) {
            Text(
                "* Required to continue",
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
                    TextButton(onClick = { showAdminDialog = false; adminError = false }) { Text("Cancel") }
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
        title       = "Welcome to VocaGuard",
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
private fun NotificationListenerStep(isDone: Boolean, onEnable: () -> Unit) {
    StepLayout(
        icon        = Icons.Default.Notifications,
        title       = "Protect Your Messages",
        description = "VocaGuard can warn you about scam messages and dangerous links in SMS, " +
            "WhatsApp, Telegram, Facebook Messenger and Instagram. To do this it needs " +
            "access to your notifications.\n\n" +
            "Messages are checked on your phone. Only links are sent to our server to be " +
            "checked — never the message or who sent it.\n\nOptional: you can turn this on " +
            "later in Settings.",
        isDone      = isDone,
        actionLabel = "Turn on",
        onAction    = onEnable
    )
}

@Composable
private fun BatteryOptimizationStep(isDone: Boolean, onEnable: () -> Unit) {
    StepLayout(
        icon        = Icons.Default.BatteryChargingFull,
        title       = "Allow Background Running",
        description = "Android may put VocaGuard to sleep to save battery, which stops it from screening your calls. Tap Allow so VocaGuard can keep protecting you at all times.",
        isDone      = isDone,
        actionLabel = "Allow",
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
    val showManual = detectionFailed || phoneWarning != null
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = Icons.Default.CloudUpload, isDone = isRegistered)
        Text(
            text = "Activate Protection",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = "One tap — VocaGuard detects your number with a quick call to itself, then turns on scam detection and call forwarding automatically. No typing needed.",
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
        // Primary one-tap CTA: detect number → register → enable forwarding.
        Button(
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
                    isRegistered    -> "Protected ✓"
                    detectionFailed -> "Try detecting again"
                    else            -> "Activate protection"
                })
            }
        }

        if (!isRegistered) {
            if (showManual) {
                Text(
                    text = "Or enter your number — we'll text you a code to confirm it.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                OutlinedTextField(
                    value = phoneInput,
                    onValueChange = onPhoneChange,
                    label = { Text("Phone number with country code") },
                    placeholder = { Text("+972 50 123 4567") },
                    isError = phoneWarning != null,
                    supportingText = {
                        Text(phoneWarning ?: "Include your country code (e.g. Israel: +972 50 123 4567).")
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = if (phoneWarning != null) onRegisterAnyway else onRegister,
                    enabled = !busy && phoneInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (phoneWarning != null) "Use this number anyway" else "Text me a code") }
            }
        } else {
            // Registered. Forwarding is set by the same Activate tap; if the carrier
            // didn't accept it, offer an inline retry here (still one screen).
            if (forwardingEnabled) {
                Text(
                    text = "Call forwarding is on ✓",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center
                )
            } else {
                Button(onClick = onEnableForwarding, modifier = Modifier.fillMaxWidth()) {
                    Text("Turn on call forwarding")
                }
            }
            TextButton(onClick = onChangeNumber, modifier = Modifier.fillMaxWidth()) {
                Text("Change number")
            }
        }
        }
        if (status.isNotEmpty()) {
            // Progress ("Detecting your number…") used to show in red — everything
            // that wasn't "registered" counted as an error. Only real failures are red.
            val failed = Regex("couldn't|could not|failed|invalid|error", RegexOption.IGNORE_CASE)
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

@Composable
private fun CallForwardingStep(
    activationCode: String,
    isVerizon: Boolean,
    isEnabled: Boolean,
    onDial: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    val code = activationCode
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = Icons.Default.PhoneForwarded, isDone = isEnabled)
        Text(
            text = "Enable Call Forwarding",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = if (isVerizon)
                "Forward your incoming calls through VocaGuard's server so scammer voices can be analyzed in real time. After dialing, wait for the confirmation tone, then hang up."
            else
                "Forward your incoming calls through VocaGuard's server so scammer voices can be analyzed in real time.",
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            Text(
                text = code,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
            )
        }
        Button(onClick = onDial, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Call, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Dial Now")
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Checkbox(checked = isEnabled, onCheckedChange = onToggle)
            Spacer(Modifier.width(8.dp))
            Text(
                text = "I've dialled the code and call forwarding is active",
                style = MaterialTheme.typography.bodyMedium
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
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        StepIcon(icon = Icons.Default.CheckCircle, isDone = isRegistered)
        Text(
            text = if (isRegistered) "You're protected!" else "Almost there",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = if (isRegistered)
                "VocaGuard is now watching your calls for scams. You can just tap Get Started."
            else
                "Tap Back and press “Activate protection” to finish turning on your protection.",
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(8.dp))
        Text(
            text = "Optional — for even stronger protection:",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OptionalExtra(
            label = "Block known scam numbers",
            done = callScreeningOk,
            onEnable = onEnableCallScreening
        )
        Text(
            text = "You can turn these on later in Settings.",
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
            Text(
                text = "Tip: to remove VocaGuard later, use Settings → Uninstall VocaGuard. It " +
                    "switches your calls back to normal for you. (Removing it another way? " +
                    "Dial $code first.)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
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
    fullScreenOk: Boolean,
    onAllowFullScreen: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        StepIcon(icon = Icons.Default.Security, isDone = allGranted && fullScreenOk)
        Text(
            "Let VocaGuard handle your calls",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            "Android will ask you to allow a few things. Here's why:",
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        PermissionReason(Icons.Default.Phone, "Phone calls",
            "to ring you and connect your protected calls")
        PermissionReason(Icons.Default.Mic, "Microphone",
            "so the caller can hear you on protected calls")
        PermissionReason(Icons.Default.Notifications, "Notifications",
            "to ring for incoming calls and warn you about scams")
        if (!allGranted) {
            Button(onClick = onAllow, modifier = Modifier.fillMaxWidth()) {
                Text(if (blocked) "Open settings to allow" else "Allow")
            }
            if (blocked) {
                Text(
                    "Android won't ask again. In settings, tap Permissions and allow Phone, " +
                        "Microphone and Notifications, then come back.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.error
                )
            }
        } else if (!fullScreenOk) {
            // Android 14+: without this, a call on a locked phone is only a notification.
            Text(
                "One more: let calls appear on your lock screen.",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )
            Button(onClick = onAllowFullScreen, modifier = Modifier.fillMaxWidth()) {
                Text("Allow full-screen calls")
            }
        } else {
            Text("✓ Done", style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun PermissionReason(icon: ImageVector, title: String, why: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold)) { append(title) }
                append(" — $why")
            },
            style = MaterialTheme.typography.bodyMedium
        )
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
                text = "✓ Done",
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
                MaterialTheme.colorScheme.primary
            else
                MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
