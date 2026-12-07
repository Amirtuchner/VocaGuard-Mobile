package io.vocaguard.ui

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.collect
import io.vocaguard.BuildConfig
import io.vocaguard.data.DetectionSettings
import android.telephony.TelephonyManager
import io.vocaguard.data.FamilyContact
import io.vocaguard.data.ScamType
import io.vocaguard.service.ServerDetectionManager

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(
    permissionsManager: PermissionsManager,
    onSeniorModeChanged: (Boolean) -> Unit = {},
    onThemeChanged: (String) -> Unit = {},
    viewModel: SettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val tm = context.getSystemService(TelephonyManager::class.java)
    val simCountry = tm?.simCountryIso?.lowercase() ?: ""
    val isUS = simCountry == "us" || simCountry == "ca"

    val sensitivity    by viewModel.sensitivity.collectAsStateWithLifecycle()
    val locale         by viewModel.locale.collectAsStateWithLifecycle()
    val apiKey         by viewModel.apiKey.collectAsStateWithLifecycle()
    val apiKeySaved    by viewModel.apiKeySaved.collectAsStateWithLifecycle()
    val isSyncing      by viewModel.isSyncing.collectAsStateWithLifecycle()
    val syncStatus     by viewModel.syncStatus.collectAsStateWithLifecycle()
    val importResult   by viewModel.importResult.collectAsStateWithLifecycle()
    val enableTts      by viewModel.enableTts.collectAsStateWithLifecycle()
    val enableSound    by viewModel.enableSound.collectAsStateWithLifecycle()
    val enableVibration by viewModel.enableVibration.collectAsStateWithLifecycle()
    val messageScanEnabled by viewModel.messageScanEnabled.collectAsStateWithLifecycle()
    val showCallerNames by viewModel.showCallerNames.collectAsStateWithLifecycle()
    val phoneWarning by viewModel.phoneWarning.collectAsStateWithLifecycle()
    val smsCodePhone by viewModel.smsCodePhone.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.reloadShowCallerNames() }
    val alertTypeEnabled by viewModel.alertTypeEnabled.collectAsStateWithLifecycle()
    val themePreference  by viewModel.themePreference.collectAsStateWithLifecycle()
    val reportEndpointUrl by viewModel.reportEndpointUrl.collectAsStateWithLifecycle()
    val reportEndpointSaved by viewModel.reportEndpointSaved.collectAsStateWithLifecycle()
    val modelUpdateStatus by viewModel.modelUpdateStatus.collectAsStateWithLifecycle()
    val callForwardingEnabled by viewModel.callForwardingEnabled.collectAsStateWithLifecycle()

    // Server Detection
    val serverRegistered     by viewModel.serverRegistered.collectAsStateWithLifecycle()
    val serverPhoneInput     by viewModel.serverPhoneInput.collectAsStateWithLifecycle()
    val serverSipExtension   by viewModel.serverSipExtension.collectAsStateWithLifecycle()
    val serverActivationCode by viewModel.serverActivationCode.collectAsStateWithLifecycle()
    val forwardingBusy       by viewModel.forwardingBusy.collectAsStateWithLifecycle()
    val serverRegStatus      by viewModel.serverRegStatus.collectAsStateWithLifecycle()
    val serverIsRegistering  by viewModel.serverIsRegistering.collectAsStateWithLifecycle()
    var serverPhoneField by remember(serverPhoneInput) { mutableStateOf(serverPhoneInput) }

    // Family Guard
    val familyGuardEnabled  by viewModel.familyGuardEnabled.collectAsStateWithLifecycle()
    val seniorModeEnabled   by viewModel.seniorModeEnabled.collectAsStateWithLifecycle()
    val seniorName          by viewModel.seniorName.collectAsStateWithLifecycle()
    val seniorPhoneNumber   by viewModel.seniorPhoneNumber.collectAsStateWithLifecycle()
    val callAlertEnabled    by viewModel.callAlertEnabled.collectAsStateWithLifecycle()
    val familyContacts      by viewModel.familyContacts.collectAsStateWithLifecycle()

    // Local slider state for smooth drag without flooding the ViewModel.
    var sliderValue by remember(sensitivity) { mutableStateOf(sensitivity.toFloat()) }
    var localeDropdownExpanded by remember { mutableStateOf(false) }
    var showPrivacyPolicy by remember { mutableStateOf(false) }
    var alertTypeExpanded by remember { mutableStateOf(false) }
    var reportEndpointInput by remember(reportEndpointUrl) { mutableStateOf(reportEndpointUrl) }
    var showMessengerTipDialog by remember { mutableStateOf(false) }
    var advancedExpanded by remember { mutableStateOf(false) }
    var showDeleteDataDialog by remember { mutableStateOf(false) }
    var showUninstallDialog by remember { mutableStateOf(false) }
    // Optional "why are you leaving?" answer, shared by both dialogs.
    var leaveReason by remember { mutableStateOf<String?>(null) }
    var leaveNote by remember { mutableStateOf("") }
    val deleteDataStatus by viewModel.deleteDataStatus.collectAsStateWithLifecycle()
    val accountBusy by viewModel.accountBusy.collectAsStateWithLifecycle()
    val accountDeleted by viewModel.accountDeleted.collectAsStateWithLifecycle()

    // Family Guard local state
    var newContactName by remember { mutableStateOf("") }
    var newContactPhone by remember { mutableStateOf("") }
    var seniorNameInput by remember(seniorName) { mutableStateOf(seniorName) }
    var seniorPhoneInput by remember(seniorPhoneNumber) { mutableStateOf(seniorPhoneNumber) }

    // Opt-in contacts permission for the "Show caller names" toggle. Granting flips the
    // pref on; denying leaves it off. The user is never asked for contacts anywhere else.
    val contactsPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> viewModel.setShowCallerNames(granted) }

    // Call Screening is an optional role (blocks known scam numbers before the phone
    // rings). It is enabled here on demand only — never auto-prompted. The OS role
    // screen is the source of truth, so we re-read the real state when it returns.
    var callScreeningOn by remember { mutableStateOf(permissionsManager.isCallScreeningEnabled()) }
    val callScreeningLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { callScreeningOn = permissionsManager.isCallScreeningEnabled() }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val json = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()?.readText()
            if (json != null) viewModel.applySettingsJson(json)
        }
    }

    if (showPrivacyPolicy) {
        PrivacyPolicyDialog(onDismiss = { showPrivacyPolicy = false })
    }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.testAlertMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = "Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        // ── Demo / review: preview a monitored call with a sample scam alert ────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Try it: demo scam call",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "See how VocaGuard protects you: this opens a sample monitored call with a scam warning. No real call is made.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(onClick = {
                        context.startActivity(
                            android.content.Intent(context, IncomingCallActivity::class.java).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                putExtra(IncomingCallActivity.EXTRA_DEMO, true)
                                putExtra(IncomingCallActivity.EXTRA_CALLER_NUMBER, "+1 555-0100")
                            }
                        )
                    }) { Text("Simulate scam call") }
                }
            }
        }

        // ── Server Detection card ──────────────────────────────────────────────
        item {
            ServerDetectionCard(
                registered     = serverRegistered,
                phoneField     = serverPhoneField,
                onPhoneChange  = { serverPhoneField = it; viewModel.updateServerPhoneInput(it) },
                sipExtension   = serverSipExtension,
                status         = serverRegStatus,
                isRegistering  = serverIsRegistering,
                onRegister     = { viewModel.registerWithServer() },
                phoneWarning   = phoneWarning,
                onRegisterAnyway = { viewModel.registerWithServer(force = true) },
                onUnregister   = { viewModel.unregisterFromServer() },
                isUS           = isUS,
                smsCodePhone   = smsCodePhone,
                onSubmitCode   = viewModel::submitSmsCode,
                onResendCode   = viewModel::resendSmsCode,
                onCancelCode   = viewModel::cancelSmsVerification
            )
        }

        // ── Call Forwarding card ───────────────────────────────────────────────
        item {
            CallForwardingCard(
                enabled         = callForwardingEnabled,
                registered      = serverRegistered,
                busy            = forwardingBusy,
                onEnable        = viewModel::enableCallForwarding,
                onDisable       = viewModel::disableCallForwarding
            )
        }

        // ── Senior Mode card ───────────────────────────────────────────────────
        item {
            SeniorModeCard(
                enabled  = seniorModeEnabled,
                onEnabledChange = { enabled ->
                    viewModel.setSeniorModeEnabled(enabled)
                    onSeniorModeChanged(enabled)
                }
            )
        }

        // ── Family Guard Mode card ─────────────────────────────────────────────
        item {
            FamilyGuardCard(
                enabled          = familyGuardEnabled,
                onEnabledChange  = { viewModel.setFamilyGuardEnabled(it) },
                isUS             = isUS,
                seniorNameInput  = seniorNameInput,
                onSeniorNameChange = { seniorNameInput = it; viewModel.updateSeniorName(it) },
                onSeniorNameSave = {
                    try { viewModel.saveSeniorName(); android.widget.Toast.makeText(context, "Name saved", android.widget.Toast.LENGTH_SHORT).show() }
                    catch (e: Exception) { android.widget.Toast.makeText(context, "Failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show() }
                },
                seniorPhoneInput = seniorPhoneInput,
                onSeniorPhoneChange = { seniorPhoneInput = it; viewModel.updateSeniorPhoneNumber(it) },
                onSeniorPhoneSave = {
                    try { viewModel.saveSeniorPhoneNumber(); android.widget.Toast.makeText(context, "Phone number saved", android.widget.Toast.LENGTH_SHORT).show() }
                    catch (e: Exception) { android.widget.Toast.makeText(context, "Failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show() }
                },
                callAlert        = callAlertEnabled,
                onCallAlert      = { viewModel.setCallAlertEnabled(it) },
                contacts         = familyContacts,
                newContactName   = newContactName,
                onNewContactName = { newContactName = it },
                newContactPhone  = newContactPhone,
                onNewContactPhone = { newContactPhone = it },
                onAddContact     = {
                    viewModel.addFamilyContact(newContactName, newContactPhone)
                    newContactName  = ""
                    newContactPhone = ""
                },
                onRemoveContact  = { viewModel.removeFamilyContact(it) },
                onTestAlert      = { viewModel.sendTestAlert() },
                // SMS alerts are sent server-side (Twilio) — no on-device SMS permission needed.
                hasSmsPermission = true,
                hasCallPermission = permissionsManager.hasCallPhone(),
                onGrantPermissions = { permissionsManager.openAppSettings() }
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Detection Sensitivity",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Higher sensitivity flags more calls but may produce false positives.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        onValueChangeFinished = { viewModel.setSensitivity(sliderValue.toInt()) },
                        valueRange = 0f..100f,
                        steps = 9,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Fewer alerts", style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("More alerts", style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Language / Locale",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Sets the language used for speech recognition and spoken alerts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    val localeLabel = DetectionSettings.SUPPORTED_LOCALES
                        .firstOrNull { it.first == locale }?.second ?: locale
                    ExposedDropdownMenuBox(
                        expanded = localeDropdownExpanded,
                        onExpandedChange = { localeDropdownExpanded = !localeDropdownExpanded }
                    ) {
                        OutlinedTextField(
                            value = localeLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Language") },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = localeDropdownExpanded)
                            },
                            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = localeDropdownExpanded,
                            onDismissRequest = { localeDropdownExpanded = false }
                        ) {
                            DetectionSettings.SUPPORTED_LOCALES.forEach { (tag, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        viewModel.setLocale(tag)
                                        localeDropdownExpanded = false
                                        // Reload so screen text and layout direction follow now.
                                        (context as? android.app.Activity)?.recreate()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Alert Sounds",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Choose how VocaGuard notifies you when a scam is detected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = "Spoken alert (TTS)",
                        description = "Reads the scam type aloud during the call",
                        checked = enableTts,
                        onCheckedChange = { viewModel.setEnableTts(it) }
                    )
                    AlertToggleRow(
                        label = "Alarm tone",
                        description = "Plays three warning beeps",
                        checked = enableSound,
                        onCheckedChange = { viewModel.setEnableSound(it) }
                    )
                    AlertToggleRow(
                        label = "Vibration",
                        description = "Vibrates the phone on detection",
                        checked = enableVibration,
                        onCheckedChange = { viewModel.setEnableVibration(it) }
                    )
                }
            }
        }

        // ── Message Scanning (SMS / WhatsApp / Telegram / Messenger) ────────────
        item {
            val hasAccess = permissionsManager.hasNotificationListenerAccess()

            if (showMessengerTipDialog) {
                AlertDialog(
                    onDismissRequest = { showMessengerTipDialog = false },
                    title = { Text("Enable Messenger Previews") },
                    text = {
                        Text(
                            "VocaGuard scans your Facebook Messenger notifications to detect scam " +
                            "messages before you open them.\n\n" +
                            "For this to work, Messenger must show message previews in notifications:\n\n" +
                            "1. Open Facebook Messenger\n" +
                            "2. Tap your profile picture (top left)\n" +
                            "3. Scroll down and tap Notifications & Sounds\n" +
                            "4. Make sure Preview in notifications is turned ON"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { showMessengerTipDialog = false }) {
                            Text("Got it")
                        }
                    }
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Message Scanning",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Scans SMS, WhatsApp, Telegram, Instagram, and Facebook Messenger notifications for " +
                            "scam patterns and dangerous links. When a scam is detected you receive a " +
                            "VocaGuard warning alongside the message. Requires Notification Access.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = "Scan messages",
                        description = "SMS, WhatsApp, Telegram, Instagram, Messenger",
                        checked = messageScanEnabled,
                        onCheckedChange = { enabled ->
                            viewModel.setMessageScanEnabled(enabled)
                            if (enabled) showMessengerTipDialog = true
                        }
                    )
                    if (!hasAccess) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "Notification Access required",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Grant VocaGuard Notification Access so it can read message " +
                                        "notification text. Messages are analysed on your phone; only " +
                                        "links in them are checked with VocaGuard's server.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { permissionsManager.openNotificationListenerSettings() }
                                ) {
                                    Text("Open Notification Access")
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── Caller Names (contacts opt-in) ──────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Caller Names",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = "Show caller names",
                        description = "Optional. Uses your contacts only to show who's calling — stays on your phone, never uploaded or shared.",
                        checked = showCallerNames,
                        onCheckedChange = { enabled ->
                            when {
                                !enabled -> viewModel.setShowCallerNames(false)
                                androidx.core.content.ContextCompat.checkSelfPermission(
                                    context, android.Manifest.permission.READ_CONTACTS
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED ->
                                    viewModel.setShowCallerNames(true)
                                else -> contactsPermLauncher.launch(android.Manifest.permission.READ_CONTACTS)
                            }
                        }
                    )
                }
            }
        }

        // ── Call Screening (optional) ───────────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Call Screening",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Optional. Lets VocaGuard screen incoming calls and block numbers " +
                            "reported as scams before your phone rings. Your call protection works " +
                            "without this — it's an extra layer.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = "Block known scam numbers",
                        description = "You'll be asked to set VocaGuard as your call-screening app.",
                        checked = callScreeningOn,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                // Launch the system role request to enable it.
                                callScreeningLauncher.launch(permissionsManager.createCallScreeningIntent())
                            } else {
                                // The role can't be revoked from inside the app — open the
                                // system default-apps settings so the user can change it.
                                // Routed through the launcher so the toggle re-reads the real
                                // state when they return.
                                callScreeningLauncher.launch(
                                    android.content.Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                                )
                            }
                        }
                    )
                }
            }
        }

        // ── App Theme ──────────────────────────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "App Theme",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Choose light, dark, or follow your system setting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    val themeOptions = listOf(
                        io.vocaguard.data.DetectionSettings.THEME_SYSTEM to "System default",
                        io.vocaguard.data.DetectionSettings.THEME_LIGHT  to "Light",
                        io.vocaguard.data.DetectionSettings.THEME_DARK   to "Dark"
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        themeOptions.forEach { (value, label) ->
                            FilterChip(
                                selected = themePreference == value,
                                onClick  = { viewModel.setThemePreference(value); onThemeChanged(value) },
                                label    = { Text(label) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }

        // ── Per-scam-type alert filter ──────────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Alert Filters",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                        )
                        TextButton(onClick = { alertTypeExpanded = !alertTypeExpanded }) {
                            Text(if (alertTypeExpanded) "Hide" else "Customize")
                        }
                    }
                    Text(
                        text = "Silence alerts for specific scam categories.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (alertTypeExpanded) {
                        Spacer(modifier = Modifier.height(8.dp))
                        ScamType.entries.forEach { scamType ->
                            val enabled = alertTypeEnabled[scamType] != false
                            AlertToggleRow(
                                label = scamType.displayName(),
                                description = "",
                                checked = enabled,
                                onCheckedChange = { viewModel.setAlertTypeEnabled(scamType, it) }
                            )
                        }
                    }
                }
            }
        }

        // ── ML model update ────────────────────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Detection Model",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Check for an updated scam detection model. The app must be restarted to use a newly downloaded model.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.checkForModelUpdate() },
                        enabled = modelUpdateStatus != "Checking…",
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (modelUpdateStatus == "Checking…") "Checking…" else "Check for Model Update")
                    }
                    if (modelUpdateStatus.isNotEmpty() && modelUpdateStatus != "Checking…") {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = modelUpdateStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // ── Advanced settings toggle ───────────────────────────────────────────
        item {
            OutlinedButton(
                onClick = { advancedExpanded = !advancedExpanded },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (advancedExpanded) "Hide Advanced Settings" else "Advanced Settings")
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Community Blocklist",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Download the latest community-reported scam numbers. Updated at most once every 24 hours.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.syncNow() },
                        enabled = !isSyncing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Syncing…")
                        } else {
                            Text("Sync Now")
                        }
                    }
                    if (syncStatus.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = syncStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Report Aggregation",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Optional: enter an HTTPS endpoint to contribute your scam reports to a community database. Only the phone number and scam type are sent — no transcript or personal data.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = reportEndpointInput,
                        onValueChange = {
                            reportEndpointInput = it
                            viewModel.updateReportEndpointUrl(it)
                        },
                        label = { Text("Endpoint URL (https://…)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.saveReportEndpointUrl() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (reportEndpointSaved) "Saved!" else "Save Endpoint")
                    }
                }
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Backup & Restore",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Export your settings to share or restore them on another device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val json = viewModel.buildSettingsJson()
                                context.startActivity(Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "application/json"
                                        putExtra(Intent.EXTRA_TEXT, json)
                                        putExtra(Intent.EXTRA_SUBJECT, "VocaGuard Settings Backup")
                                    }, "Export settings"
                                ))
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Export") }
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                            modifier = Modifier.weight(1f)
                        ) { Text("Import") }
                    }
                    if (importResult.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = importResult,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (importResult.startsWith("Settings")) MaterialTheme.colorScheme.secondary
                                    else MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "System Settings",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    OutlinedButton(
                        onClick = { permissionsManager.openOverlaySettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Configure Overlay Permission") }
                    OutlinedButton(
                        onClick = { permissionsManager.openAppSettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("App Permissions") }
                    OutlinedButton(
                        onClick = { showPrivacyPolicy = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Privacy Policy") }
                }
            }
        }

        // ── Data & Privacy card ───────────────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Data & Privacy",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Delete my account turns off call forwarding, deletes your account from " +
                            "the VocaGuard server, and erases your call history and settings on this phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (deleteDataStatus.isNotEmpty()) {
                        Text(
                            text = deleteDataStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                accountDeleted -> MaterialTheme.colorScheme.secondary
                                accountBusy    -> MaterialTheme.colorScheme.onSurfaceVariant
                                else           -> MaterialTheme.colorScheme.error
                            }
                        )
                    }
                    Button(
                        onClick = { showDeleteDataDialog = true },
                        enabled = !accountBusy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text("Delete my account") }
                    OutlinedButton(
                        onClick = { showUninstallDialog = true },
                        enabled = !accountBusy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text("Uninstall VocaGuard") }
                }
            }
        }
    }

    if (showDeleteDataDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDataDialog = false },
            title = { Text("Delete your account?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("VocaGuard will turn off call forwarding, delete your account from our server, " +
                        "and erase your call history and settings on this phone. Your calls will no longer " +
                        "be protected. This cannot be undone.")
                    LeavingReasonPicker(leaveReason, { leaveReason = it }, leaveNote, { leaveNote = it })
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDataDialog = false
                        viewModel.deleteAccount(thenUninstall = false, reason = leaveReason, note = leaveNote)
                    }
                ) {
                    Text("Delete account", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDataDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showUninstallDialog) {
        AlertDialog(
            onDismissRequest = { showUninstallDialog = false },
            title = { Text("Uninstall VocaGuard?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("VocaGuard will first turn off call forwarding and delete your account, so your " +
                        "calls keep reaching you normally. Then Android will ask you to confirm removing the app.")
                    LeavingReasonPicker(leaveReason, { leaveReason = it }, leaveNote, { leaveNote = it })
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUninstallDialog = false
                        viewModel.deleteAccount(thenUninstall = true, reason = leaveReason, note = leaveNote)
                    }
                ) {
                    Text("Uninstall", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUninstallDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
    // The cancel code went through the dialer, so only the user saw the carrier's
    // answer. Ask before deleting anything; offer fixes if it didn't work.
    val fwdCheck by viewModel.forwardingCheck.collectAsStateWithLifecycle()
    fwdCheck?.let { check ->
        val ctx = androidx.compose.ui.platform.LocalContext.current
        if (!check.showFixes) {
            AlertDialog(
                onDismissRequest = { viewModel.cancelForwardingCheck() },
                title = { Text("Is call forwarding off?") },
                text = {
                    Text("Your phone just showed a message from your carrier. Did it say call " +
                        "forwarding was cancelled, erased or deactivated?")
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(true) }) { Text("Yes, it's off") }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(false) }) { Text("No / Not sure") }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = { viewModel.cancelForwardingCheck() },
                title = { Text("Let's turn call forwarding off") },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("While it's on, your calls go to VocaGuard instead of to you. " +
                            "Make sure you have mobile signal (and on a dual-SIM phone, use the " +
                            "SIM you take calls on), then:")
                        OutlinedButton(
                            onClick = { viewModel.retryForwardingOff(viewModel.deactivationCode()) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Try again") }
                        viewModel.strongDeactivationCode?.let { strong ->
                            OutlinedButton(
                                onClick = { viewModel.retryForwardingOff(strong) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Cancel all forwarding ($strong)") }
                        }
                        OutlinedButton(
                            onClick = {
                                try {
                                    ctx.startActivity(Intent(android.telecom.TelecomManager.ACTION_SHOW_CALL_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (_: Exception) { }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Open phone call settings") }
                        Text("In call settings, look for Call forwarding (on Samsung: Supplementary " +
                            "services → Call forwarding) and turn \"Always forward\" off. If nothing " +
                            "works, your carrier can turn it off for you.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (check.thenUninstall)
                                "If you uninstall anyway, we'll text you how to turn it off."
                            else
                                "If you delete anyway and calls still come to us, we'll text you how to turn it off.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(true) }) { Text("It's off now") }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.proceedWithForwardingOn() }) {
                        Text(if (check.thenUninstall) "Uninstall anyway" else "Delete anyway",
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            )
        }
    }
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter)
    )
    } // end outer Box
}

// ---------------------------------------------------------------------------
// Privacy Policy Dialog
// ---------------------------------------------------------------------------

@Composable
fun PrivacyPolicyDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.85f),
            shape = MaterialTheme.shapes.large
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Privacy Policy",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                HorizontalDivider()
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewClient = WebViewClient()
                            loadUrl("file:///android_asset/privacy_policy.html")
                        }
                    },
                    onRelease = { webView -> webView.destroy() },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Senior Mode Card
// ---------------------------------------------------------------------------

@Composable
private fun SeniorModeCard(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Senior Mode",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Simplified home screen with larger text, voice guidance, and one-tap emergency access.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = enabled, onCheckedChange = onEnabledChange)
        }
    }
}

// ---------------------------------------------------------------------------
// Family Guard Mode Card
// ---------------------------------------------------------------------------

@Composable
private fun FamilyGuardCard(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    isUS: Boolean = false,
    seniorNameInput: String,
    onSeniorNameChange: (String) -> Unit,
    onSeniorNameSave: () -> Unit,
    seniorPhoneInput: String,
    onSeniorPhoneChange: (String) -> Unit,
    onSeniorPhoneSave: () -> Unit,
    callAlert: Boolean,
    onCallAlert: (Boolean) -> Unit,
    contacts: List<FamilyContact>,
    newContactName: String,
    onNewContactName: (String) -> Unit,
    newContactPhone: String,
    onNewContactPhone: (String) -> Unit,
    onAddContact: () -> Unit,
    onRemoveContact: (String) -> Unit,
    onTestAlert: () -> Unit,
    hasSmsPermission: Boolean,
    hasCallPermission: Boolean,
    onGrantPermissions: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {

            // ── Header with master toggle ──────────────────────────────────
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Family Guard Mode",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Notify caregivers by SMS and phone call when a scam is detected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = enabled, onCheckedChange = onEnabledChange)
            }

            if (enabled) {
                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                // ── Permission warnings ────────────────────────────────────
                if (!hasSmsPermission || !hasCallPermission) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Permissions required",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            if (!hasSmsPermission)
                                Text("• Send SMS — for text alerts",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer)
                            if (!hasCallPermission)
                                Text("• Call Phone — for voice alerts",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer)
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(onClick = onGrantPermissions) {
                                Text("Open App Permissions")
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                }

                // ── Name of the senior ─────────────────────────────────────
                Text(
                    text = "Protected person's name",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Used in SMS alert messages (e.g. \"Grandma's phone detected a scam\").",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = seniorNameInput,
                        onValueChange = onSeniorNameChange,
                        label = { Text("Name (e.g. Grandma)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = onSeniorNameSave, modifier = Modifier.align(Alignment.CenterVertically)) {
                        Text("Save")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // ── Phone number of the senior (caller ID) ─────────────────
                Text(
                    text = "Protected person's phone number",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isUS) "Used as the caller ID when alerting the caregiver (e.g. +12025551234)."
                           else "Used as the caller ID when alerting the caregiver (e.g. +972501234567).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = seniorPhoneInput,
                        onValueChange = onSeniorPhoneChange,
                        label = { Text(if (isUS) "+1..." else "+972...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = onSeniorPhoneSave, modifier = Modifier.align(Alignment.CenterVertically)) {
                        Text("Save")
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // ── Phone call alert toggle ────────────────────────────────
                AlertToggleRow(
                    label = "Phone call alert",
                    description = "After a scam call ends, VocaGuard calls the primary contact and plays a voice message.",
                    checked = callAlert,
                    onCheckedChange = onCallAlert
                )

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                // ── Contact list ───────────────────────────────────────────
                Text(
                    text = "Family Contacts",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "All contacts receive an SMS alert. Only the first contact also gets a phone call.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (contacts.isEmpty()) {
                    Text(
                        text = "No contacts added yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    contacts.forEachIndexed { index, contact ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(contact.name, style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text(contact.phoneNumber, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    text = if (index == 0) "Primary — SMS + phone call" else "SMS only",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (index == 0) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onRemoveContact(contact.phoneNumber) }) {
                                Text("Remove", color = MaterialTheme.colorScheme.error)
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp)
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Add contact fields
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newContactName,
                        onValueChange = onNewContactName,
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = newContactPhone,
                        onValueChange = onNewContactPhone,
                        label = { Text("Phone") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onAddContact,
                    enabled = newContactName.isNotBlank() && newContactPhone.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Add Contact") }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                // ── Test alert button ──────────────────────────────────────
                OutlinedButton(
                    onClick = onTestAlert,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Send Test Alert")
                }
                Text(
                    text = "Sends a simulated IRS Scam alert to all contacts without making a real phone call.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// ScamType display name helper
// ---------------------------------------------------------------------------

private fun ScamType.displayName(): String = when (this) {
    ScamType.UNKNOWN -> "Suspicious / Unknown"
    ScamType.IRS_SCAM -> "IRS / Tax Scam"
    ScamType.TECH_SUPPORT -> "Tech Support Scam"
    ScamType.BANK_FRAUD -> "Bank Fraud"
    ScamType.LOTTERY_PRIZE -> "Lottery / Prize Scam"
    ScamType.SOCIAL_SECURITY -> "Social Security Scam"
    ScamType.ROBOCALL -> "Robocall"
    ScamType.PHISHING -> "Phishing"
    ScamType.INSURANCE -> "Insurance Scam"
    ScamType.INVESTMENT_SCAM -> "Investment Scam"
    ScamType.DONATION_FRAUD -> "Donation Fraud"
    ScamType.ROMANCE_SCAM -> "Romance / Pig-Butchering Scam"
    ScamType.DELIVERY_SCAM -> "Delivery / Package Scam"
    ScamType.JOB_SCAM -> "Job / Recruitment Scam"
    ScamType.SOCIAL_ENGINEERING -> "Social Engineering Scam"
    ScamType.FAMILY_EMERGENCY -> "Family Emergency Scam"
}

// ---------------------------------------------------------------------------
// Call Forwarding Card
// ---------------------------------------------------------------------------

@Composable
private fun CallForwardingCard(
    enabled: Boolean,
    registered: Boolean,
    busy: Boolean,
    onEnable: () -> Unit,
    onDisable: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (enabled)
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
            else
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Call Forwarding",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (enabled)
                    "Active — incoming calls are routed through the VocaGuard server."
                else
                    "Inactive — calls ring your phone directly without server analysis.",
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled)
                    MaterialTheme.colorScheme.onSecondaryContainer
                else
                    MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(12.dp))
            // VocaGuard sends the code to the carrier itself (silently when the carrier
            // allows it, otherwise by dialing it) and only then flips the state. It used
            // to open the dialer and flip the state right away, so backing out of the
            // dialer left the card showing the wrong state.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onEnable,
                    enabled = !enabled && registered && !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Enable") }
                OutlinedButton(
                    onClick = onDisable,
                    enabled = enabled && !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Disable") }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = when {
                    busy        -> "Updating call forwarding with your carrier…"
                    !registered -> "Activate protection first, then you can turn forwarding on and off here."
                    else        -> "Disable pauses protection without deleting your account."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Alert Toggle Row (used in SettingsTab)
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// Server Detection Card
// ---------------------------------------------------------------------------

@Composable
private fun ServerDetectionCard(
    registered: Boolean,
    phoneField: String,
    onPhoneChange: (String) -> Unit,
    sipExtension: String,
    status: String,
    isRegistering: Boolean,
    onRegister: () -> Unit,
    phoneWarning: String? = null,
    onRegisterAnyway: () -> Unit = {},
    onUnregister: () -> Unit,
    isUS: Boolean = false,
    smsCodePhone: String? = null,
    onSubmitCode: (String) -> Unit = {},
    onResendCode: () -> Unit = {},
    onCancelCode: () -> Unit = {}
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (registered)
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
            else
                MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Server Detection",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Register your phone number so the VocaGuard server knows which device to alert.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))

            if (!registered && smsCodePhone != null) {
                SmsCodeEntry(
                    phone    = smsCodePhone,
                    busy     = isRegistering,
                    onSubmit = onSubmitCode,
                    onResend = onResendCode,
                    onCancel = onCancelCode
                )
            } else if (!registered) {
                OutlinedTextField(
                    value = phoneField,
                    onValueChange = onPhoneChange,
                    label = { Text("Your Phone Number") },
                    placeholder = { Text(if (isUS) "+12025551234" else "+972501234567") },
                    isError = phoneWarning != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = phoneWarning
                        ?: if (isUS) "Include the country code (e.g. +12025551234)."
                           else "Include the country code (e.g. +972501234567).",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (phoneWarning != null) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = if (phoneWarning != null) onRegisterAnyway else onRegister,
                    enabled = !isRegistering && phoneField.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(when {
                        isRegistering        -> "Registering…"
                        phoneWarning != null -> "Use this number anyway"
                        else                 -> "Register with Server"
                    })
                }
            } else {
                Text(
                    text = "Registered",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "SIP extension: $sipExtension",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onUnregister,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Unregister") }
            }

            if (status.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status.startsWith("Registered") || status.startsWith("Registering"))
                        MaterialTheme.colorScheme.secondary
                    else if (status.startsWith("Registration failed") || status.startsWith("Could not"))
                        MaterialTheme.colorScheme.error
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Reason codes the server accepts (token_server.DELETION_REASONS) → what the user sees. */
private val leavingReasons = listOf(
    "no_ring"   to "Calls didn't ring or didn't connect",
    "audio"     to "Poor call sound",
    "no_scams"  to "I don't get scam calls",
    "price"     to "Too expensive",
    "privacy"   to "Privacy concerns",
    "battery"   to "Battery or phone problems",
    "switching" to "I'm using a different app",
    "other"     to "Something else",
)

/** Optional "why are you leaving?" question in the delete / uninstall dialogs. */
@Composable
private fun LeavingReasonPicker(
    selected: String?,
    onSelect: (String) -> Unit,
    note: String,
    onNote: (String) -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    Text("Why are you leaving? (optional)", fontWeight = FontWeight.SemiBold)
    Text(
        "Your answer helps us improve VocaGuard. It isn't linked to your phone number.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(4.dp))
    leavingReasons.forEach { (code, label) ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .selectable(selected = selected == code, onClick = { onSelect(code) }, role = Role.RadioButton)
        ) {
            RadioButton(selected = selected == code, onClick = null)
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
        }
    }
    if (selected != null) {
        OutlinedTextField(
            value = note,
            onValueChange = { onNote(it.take(300)) },
            label = { Text("Tell us more (optional)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4
        )
    }
}

@Composable
private fun AlertToggleRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
