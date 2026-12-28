package io.vocaguard.ui

import android.content.Intent
import io.vocaguard.R
import androidx.compose.ui.res.stringResource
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
    // The language may have been changed in setup since the ViewModel was made.
    LaunchedEffect(Unit) { viewModel.refreshLocale() }
    var showPrivacyPolicy by remember { mutableStateOf(false) }
    var showTerms by remember { mutableStateOf(false) }
    var alertTypeExpanded by remember { mutableStateOf(false) }
    var reportEndpointInput by remember(reportEndpointUrl) { mutableStateOf(reportEndpointUrl) }
    var showMessengerTipDialog by remember { mutableStateOf(false) }
    var advancedExpanded by remember { mutableStateOf(false) }
    var showDeleteDataDialog by remember { mutableStateOf(false) }
    var showUninstallDialog by remember { mutableStateOf(false) }
    // Optional "why are you leaving?" answer for the delete dialog (the uninstall
    // dialog keeps its own, see UninstallDialog).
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

    if (showTerms) {
        LegalDocDialog(LegalDoc.TERMS, onDismiss = { showTerms = false })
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
                text = stringResource(R.string.nav_settings),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        // ── Demo / review: preview a monitored call with a sample scam alert ────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.set_demo_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_demo_body),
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
                    }) { Text(stringResource(R.string.set_demo_button)) }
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

        // ── Organization (employer-paid seat) ─────────────────────────────────
        if (serverRegistered) {
            item { OrganizationCard() }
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
                    try { viewModel.saveSeniorName(); android.widget.Toast.makeText(context, context.getString(R.string.set_name_saved), android.widget.Toast.LENGTH_SHORT).show() }
                    catch (e: Exception) { android.widget.Toast.makeText(context, context.getString(R.string.set_failed, e.message), android.widget.Toast.LENGTH_SHORT).show() }
                },
                seniorPhoneInput = seniorPhoneInput,
                onSeniorPhoneChange = { seniorPhoneInput = it; viewModel.updateSeniorPhoneNumber(it) },
                onSeniorPhoneSave = {
                    try { viewModel.saveSeniorPhoneNumber(); android.widget.Toast.makeText(context, context.getString(R.string.set_phone_saved), android.widget.Toast.LENGTH_SHORT).show() }
                    catch (e: Exception) { android.widget.Toast.makeText(context, context.getString(R.string.set_failed, e.message), android.widget.Toast.LENGTH_SHORT).show() }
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
                        text = stringResource(R.string.set_sensitivity),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_sensitivity_body),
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
                        Text(stringResource(R.string.set_fewer_alerts), style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(R.string.set_more_alerts), style = MaterialTheme.typography.labelSmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.set_language_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_language_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    // Match by language, not exact tag ("ru" / "ru-RU", "he" / "iw", "ar-IL").
                    val currentLang = io.vocaguard.LocaleHelper.uiLanguage(locale)
                    val localeLabel = DetectionSettings.SUPPORTED_LOCALES
                        .firstOrNull { io.vocaguard.LocaleHelper.uiLanguage(it.first) == currentLang }?.second ?: locale
                    ExposedDropdownMenuBox(
                        expanded = localeDropdownExpanded,
                        onExpandedChange = { localeDropdownExpanded = !localeDropdownExpanded }
                    ) {
                        OutlinedTextField(
                            value = localeLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.ob_language)) },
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
                        text = stringResource(R.string.set_alert_sounds),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_alert_sounds_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = stringResource(R.string.set_tts),
                        description = stringResource(R.string.set_tts_body),
                        checked = enableTts,
                        onCheckedChange = { viewModel.setEnableTts(it) }
                    )
                    AlertToggleRow(
                        label = stringResource(R.string.set_alarm),
                        description = stringResource(R.string.set_alarm_body),
                        checked = enableSound,
                        onCheckedChange = { viewModel.setEnableSound(it) }
                    )
                    AlertToggleRow(
                        label = stringResource(R.string.set_vibration),
                        description = stringResource(R.string.set_vibration_body),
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
                    title = { Text(stringResource(R.string.set_messenger_title)) },
                    text = {
                        Text(
                            stringResource(R.string.set_messenger_body)
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { showMessengerTipDialog = false }) {
                            Text(stringResource(R.string.set_got_it))
                        }
                    }
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.perm_message_scanning),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_msgscan_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = stringResource(R.string.set_scan_messages),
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
                                    text = stringResource(R.string.set_notif_access_required),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.set_notif_access_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { permissionsManager.openNotificationListenerSettings() }
                                ) {
                                    Text(stringResource(R.string.set_open_notif_access))
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── Test my sound (2026-12-28) ──────────────────────────────────────────
        item {
            var showSoundTest by remember { mutableStateOf(false) }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.sound_test_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_sound_test_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = { showSoundTest = true }) {
                        Text(stringResource(R.string.sound_test_start))
                    }
                }
            }
            if (showSoundTest) SoundTestDialog(onDismiss = { showSoundTest = false })
        }

        // ── Caller Names (contacts opt-in) ──────────────────────────────────────
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.perm_label_contacts),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = stringResource(R.string.set_show_caller_names),
                        description = stringResource(R.string.set_caller_names_body),
                        // On only when it can actually work: the setting (default on)
                        // AND the contacts permission. Tapping it while off asks for it.
                        checked = showCallerNames && androidx.core.content.ContextCompat.checkSelfPermission(
                            context, android.Manifest.permission.READ_CONTACTS
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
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
                        text = stringResource(R.string.perm_label_screening),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_screening_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    AlertToggleRow(
                        label = stringResource(R.string.ob_block_known),
                        description = stringResource(R.string.set_screening_ask),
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
                        text = stringResource(R.string.set_theme),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_theme_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    val themeOptions = listOf(
                        io.vocaguard.data.DetectionSettings.THEME_SYSTEM to stringResource(R.string.set_theme_system),
                        io.vocaguard.data.DetectionSettings.THEME_LIGHT  to stringResource(R.string.set_theme_light),
                        io.vocaguard.data.DetectionSettings.THEME_DARK   to stringResource(R.string.set_theme_dark)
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
                            text = stringResource(R.string.set_alert_filters),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                        )
                        TextButton(onClick = { alertTypeExpanded = !alertTypeExpanded }) {
                            Text(if (alertTypeExpanded) stringResource(R.string.set_hide) else stringResource(R.string.set_customize))
                        }
                    }
                    Text(
                        text = stringResource(R.string.set_alert_filters_body),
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
                        text = stringResource(R.string.set_model),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_model_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.checkForModelUpdate() },
                        enabled = modelUpdateStatus != "Checking…",
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (modelUpdateStatus == "Checking…") stringResource(R.string.set_checking) else stringResource(R.string.set_check_model))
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
                Text(if (advancedExpanded) stringResource(R.string.set_hide_advanced) else stringResource(R.string.set_advanced))
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.home_blocklist),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_blocklist_body),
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
                            Text(stringResource(R.string.set_syncing))
                        } else {
                            Text(stringResource(R.string.set_sync_now))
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
                        text = stringResource(R.string.set_report_agg),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_report_agg_body),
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
                        label = { Text(stringResource(R.string.set_endpoint_label)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.saveReportEndpointUrl() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (reportEndpointSaved) stringResource(R.string.set_saved) else stringResource(R.string.set_save_endpoint))
                    }
                }
            }
        }

        if (advancedExpanded) item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.set_backup),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.set_backup_body),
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
                                    }, context.getString(R.string.set_export_settings)
                                ))
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.set_export)) }
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.set_import)) }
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
                        text = stringResource(R.string.set_system_settings),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    OutlinedButton(
                        onClick = { permissionsManager.openOverlaySettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.set_overlay_perm)) }
                    OutlinedButton(
                        onClick = { permissionsManager.openAppSettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.set_app_perms)) }
                    OutlinedButton(
                        onClick = { showPrivacyPolicy = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.ob_privacy_heading)) }
                    OutlinedButton(
                        onClick = { showTerms = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.ob_terms_heading)) }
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
                        text = stringResource(R.string.set_data_privacy),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.set_delete_body),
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
                    ) { Text(stringResource(R.string.set_delete_my_account)) }
                    OutlinedButton(
                        onClick = { showUninstallDialog = true },
                        enabled = !accountBusy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text(stringResource(R.string.set_uninstall)) }
                }
            }
        }
    }

    if (showDeleteDataDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDataDialog = false },
            title = { Text(stringResource(R.string.set_delete_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.set_delete_dialog))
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
                    Text(stringResource(R.string.set_delete_account), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDataDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showUninstallDialog) {
        UninstallDialog(viewModel, onDismiss = { showUninstallDialog = false })
    }
    ForwardingCheckDialogs(viewModel)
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
fun PrivacyPolicyDialog(onDismiss: () -> Unit) = LegalDocDialog(LegalDoc.PRIVACY, onDismiss)

/** The two bundled legal documents; each has en/he/ru/ar files in assets. */
enum class LegalDoc(val baseName: String, @androidx.annotation.StringRes val title: Int) {
    PRIVACY("privacy_policy", R.string.ob_privacy_heading),
    TERMS("terms_of_use", R.string.ob_terms_heading),
}

/** Shows [doc] in the app's language (translations say the English version governs);
 *  English for any other language. */
@Composable
fun LegalDocDialog(doc: LegalDoc, onDismiss: () -> Unit) {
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
                        text = stringResource(doc.title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.set_close)) }
                }
                HorizontalDivider()
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewClient = WebViewClient()
                            val lang = io.vocaguard.LocaleHelper.uiLanguage(
                                io.vocaguard.data.DetectionSettings.getInstance(ctx).locale)
                            val suffix = when (lang) {
                                "iw" -> "_he"
                                "ru" -> "_ru"
                                "ar" -> "_ar"
                                else -> ""
                            }
                            loadUrl("file:///android_asset/${doc.baseName}$suffix.html")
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
                    text = stringResource(R.string.set_senior),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.set_senior_body),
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
                        text = stringResource(R.string.set_family),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.set_family_body),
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
                                text = stringResource(R.string.set_perms_required),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            if (!hasSmsPermission)
                                Text(stringResource(R.string.set_perm_sms),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer)
                            if (!hasCallPermission)
                                Text(stringResource(R.string.set_perm_call),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer)
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(onClick = onGrantPermissions) {
                                Text(stringResource(R.string.set_open_app_perms))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                }

                // ── Name of the senior ─────────────────────────────────────
                Text(
                    text = stringResource(R.string.set_protected_name),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(R.string.set_protected_name_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = seniorNameInput,
                        onValueChange = onSeniorNameChange,
                        label = { Text(stringResource(R.string.set_name_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = onSeniorNameSave, modifier = Modifier.align(Alignment.CenterVertically)) {
                        Text(stringResource(R.string.set_save))
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // ── Phone number of the senior (caller ID) ─────────────────
                Text(
                    text = stringResource(R.string.set_protected_phone),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isUS) stringResource(R.string.set_protected_phone_us)
                           else stringResource(R.string.set_protected_phone_il),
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
                        Text(stringResource(R.string.set_save))
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // ── Phone call alert toggle ────────────────────────────────
                AlertToggleRow(
                    label = stringResource(R.string.set_call_alert),
                    description = stringResource(R.string.set_call_alert_body),
                    checked = callAlert,
                    onCheckedChange = onCallAlert
                )

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                // ── Contact list ───────────────────────────────────────────
                Text(
                    text = stringResource(R.string.set_family_contacts),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(R.string.set_family_contacts_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (contacts.isEmpty()) {
                    Text(
                        text = stringResource(R.string.set_no_contacts),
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
                                    text = if (index == 0) stringResource(R.string.set_primary_contact) else stringResource(R.string.set_sms_only),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (index == 0) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onRemoveContact(contact.phoneNumber) }) {
                                Text(stringResource(R.string.set_remove), color = MaterialTheme.colorScheme.error)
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
                        label = { Text(stringResource(R.string.set_name)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = newContactPhone,
                        onValueChange = onNewContactPhone,
                        label = { Text(stringResource(R.string.set_phone)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onAddContact,
                    enabled = newContactName.isNotBlank() && newContactPhone.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.set_add_contact)) }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                // ── Test alert button ──────────────────────────────────────
                OutlinedButton(
                    onClick = onTestAlert,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.set_send_test))
                }
                Text(
                    text = stringResource(R.string.set_send_test_body),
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

@Composable
private fun ScamType.displayName(): String = stringResource(labelRes())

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
                text = stringResource(R.string.set_fwd_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (enabled)
                    stringResource(R.string.set_fwd_active)
                else
                    stringResource(R.string.set_fwd_inactive),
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
                ) { Text(stringResource(R.string.common_enable)) }
                OutlinedButton(
                    onClick = onDisable,
                    enabled = enabled && !busy,
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.set_disable)) }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = when {
                    busy        -> stringResource(R.string.set_fwd_updating)
                    !registered -> stringResource(R.string.set_fwd_activate_first)
                    else        -> stringResource(R.string.set_fwd_disable_note)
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
                text = stringResource(R.string.set_server_detection),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.set_server_body),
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
                    label = { Text(stringResource(R.string.set_your_phone)) },
                    placeholder = { Text(if (isUS) "+12025551234" else "+972501234567") },
                    isError = phoneWarning != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = phoneWarning
                        ?: if (isUS) stringResource(R.string.set_include_cc_us)
                           else stringResource(R.string.set_include_cc_il),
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
                        isRegistering        -> stringResource(R.string.st_registering)
                        phoneWarning != null -> stringResource(R.string.ob_use_anyway)
                        else                 -> stringResource(R.string.set_register)
                    })
                }
            } else {
                Text(
                    text = stringResource(R.string.set_registered),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.set_sip_ext, sipExtension),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onUnregister,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.set_unregister)) }
            }

            if (status.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    // Status text may be Hebrew now: judge failure by wording in either language.
                    color = if (Regex("failed|could not|couldn't|can't|invalid|error|" +
                            "לא הצלחנו|לא ניתן|נכשלה|שגוי|не удалось|ошибка|неверн|تعذّر|فشل|غير صحيح",
                            RegexOption.IGNORE_CASE).containsMatchIn(status))
                        MaterialTheme.colorScheme.error
                    else if (registered)
                        MaterialTheme.colorScheme.secondary
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Reason codes the server accepts (token_server.DELETION_REASONS) → what the user sees. */
private val leavingReasons = listOf(
    "no_ring"   to R.string.leave_no_ring,
    "audio"     to R.string.leave_audio,
    "no_scams"  to R.string.leave_no_scams,
    "price"     to R.string.leave_price,
    "privacy"   to R.string.leave_privacy,
    "battery"   to R.string.leave_battery,
    "switching" to R.string.leave_switching,
    "other"     to R.string.leave_other,
)


/** The cancel code went through the dialer, so only the user saw the carrier's
 *  answer. Ask before deleting anything; offer fixes if it didn't work. Shared by
 *  Settings and the paywall's "Not now" exit. */
@Composable
internal fun ForwardingCheckDialogs(viewModel: SettingsViewModel) {
    val fwdCheck by viewModel.forwardingCheck.collectAsStateWithLifecycle()
    fwdCheck?.let { check ->
        val ctx = androidx.compose.ui.platform.LocalContext.current
        if (!check.showFixes) {
            AlertDialog(
                onDismissRequest = { viewModel.cancelForwardingCheck() },
                title = { Text(stringResource(R.string.set_fwd_check_title)) },
                text = {
                    Text(stringResource(R.string.set_fwd_check_body))
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(true) }) { Text(stringResource(R.string.set_fwd_yes_off)) }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(false) }) { Text(stringResource(R.string.set_fwd_not_sure)) }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = { viewModel.cancelForwardingCheck() },
                title = { Text(stringResource(R.string.set_fwd_fix_title)) },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(stringResource(R.string.set_fwd_fix_body))
                        OutlinedButton(
                            onClick = { viewModel.retryForwardingOff(viewModel.deactivationCode()) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.set_try_again)) }
                        viewModel.strongDeactivationCode?.let { strong ->
                            OutlinedButton(
                                onClick = { viewModel.retryForwardingOff(strong) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.set_cancel_all_fwd, strong)) }
                        }
                        OutlinedButton(
                            onClick = {
                                try {
                                    ctx.startActivity(Intent(android.telecom.TelecomManager.ACTION_SHOW_CALL_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (_: Exception) { }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.set_open_call_settings)) }
                        Text(stringResource(R.string.set_fwd_fix_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (check.thenUninstall)
                                stringResource(R.string.set_fwd_uninstall_anyway_note)
                            else
                                stringResource(R.string.set_fwd_delete_anyway_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.forwardingCheckAnswer(true) }) { Text(stringResource(R.string.set_fwd_off_now)) }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.proceedWithForwardingOn() }) {
                        Text(if (check.thenUninstall) stringResource(R.string.set_uninstall_anyway) else stringResource(R.string.set_delete_anyway),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            )
        }
    }
}

/** "Uninstall VocaGuard?": forwarding off → (optional reason) → delete account →
 *  Android's uninstall prompt. Shared by Settings and the paywall's "Not now" exit. */
@Composable
internal fun UninstallDialog(
    viewModel: SettingsViewModel,
    onDismiss: () -> Unit,
    // From the end-of-trial payment screen's "Leave": same steps, plus "you can come
    // back any time from Google Play".
    leavingFromPaywall: Boolean = false,
) {
    var leaveReason by remember { mutableStateOf<String?>(null) }
    var leaveNote by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (leavingFromPaywall) R.string.leave_dialog_title else R.string.set_uninstall_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(if (leavingFromPaywall) R.string.leave_dialog_body else R.string.set_uninstall_dialog))
                if (leavingFromPaywall) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.leave_come_back), fontWeight = FontWeight.SemiBold)
                }
                LeavingReasonPicker(leaveReason, { leaveReason = it }, leaveNote, { leaveNote = it })
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    viewModel.deleteAccount(thenUninstall = true, reason = leaveReason, note = leaveNote)
                }
            ) {
                Text(stringResource(if (leavingFromPaywall) R.string.leave_button else R.string.set_uninstall_button),
                    color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** Optional "why are you leaving?" question in the delete / uninstall dialogs. */
@Composable
internal fun LeavingReasonPicker(
    selected: String?,
    onSelect: (String) -> Unit,
    note: String,
    onNote: (String) -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    Text(stringResource(R.string.set_leave_title), fontWeight = FontWeight.SemiBold)
    Text(
        stringResource(R.string.set_leave_body),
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
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
        }
    }
    if (selected != null) {
        OutlinedTextField(
            value = note,
            onValueChange = { onNote(it.take(300)) },
            label = { Text(stringResource(R.string.set_leave_more)) },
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
