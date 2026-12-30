package io.vocaguard.ui

import android.app.NotificationManager
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.vocaguard.R
import io.vocaguard.data.DetectionSettings
import io.vocaguard.ui.theme.NavyDark

@Composable
fun HomeTab(
    permissionsManager: PermissionsManager,
    viewModel: HomeViewModel = viewModel(),
    settingsViewModel: SettingsViewModel = viewModel()
) {
    var permissions by remember { mutableStateOf(permissionsManager.checkAllPermissions()) }
    var refreshKey by remember { mutableStateOf(0) }
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    val trendData by viewModel.trendData.collectAsStateWithLifecycle()

    var pendingSystemPerms by remember { mutableStateOf<List<String>>(emptyList()) }
    var showSystemGuide by remember { mutableStateOf(false) }

    val callScreeningLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        permissions = permissionsManager.checkAllPermissions()
        val remaining = pendingSystemPerms.drop(1)
        pendingSystemPerms = remaining
        refreshKey++
        if (remaining.isNotEmpty()) showSystemGuide = true
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissions = permissionsManager.checkAllPermissions()
        val sysPerms = mutableListOf<String>()
        if (permissions["Draw Overlay"] == false) sysPerms.add("Draw Overlay")
        if (permissions["Call Screening"] == false) sysPerms.add("Call Screening")
        if (sysPerms.isNotEmpty()) {
            pendingSystemPerms = sysPerms
            showSystemGuide = true
        }
    }

    LaunchedEffect(refreshKey) {
        permissions = permissionsManager.checkAllPermissions()
    }

    // Caller names (contacts): ask in place. If Android won't show the dialog any
    // more (denied twice), only the app's settings page can grant it.
    val homeActivity = LocalContext.current as? android.app.Activity
    val contactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissions = permissionsManager.checkAllPermissions()
        if (!granted && homeActivity?.shouldShowRequestPermissionRationale(
                android.Manifest.permission.READ_CONTACTS) == false) {
            permissionsManager.openAppSettings()
        }
    }

    // Call Screening is an OPTIONAL enhancement (block known scam numbers before the
    // phone rings) — it must NOT auto-prompt on landing after onboarding. Users enable
    // it deliberately by tapping the "Call Screening" row in the permissions list below
    // (or the optional button on the "You're protected" step). Earlier an auto-prompt
    // here fired the system "default call screening app" dialog unbidden.
    if (showSystemGuide && pendingSystemPerms.isNotEmpty()) {
        val currentPerm = pendingSystemPerms.first()
        if (currentPerm == "Call Screening") {
            LaunchedEffect(currentPerm) {
                showSystemGuide = false
                callScreeningLauncher.launch(permissionsManager.createCallScreeningIntent())
            }
        } else {
            SystemPermissionGuideDialog(
                permissionName = currentPerm,
                onOpen = {
                    showSystemGuide = false
                    when (currentPerm) {
                        "Draw Overlay"        -> permissionsManager.openOverlaySettings()
                        "Notification Access" -> permissionsManager.openNotificationListenerSettings()
                    }
                    val remaining = pendingSystemPerms.drop(1)
                    pendingSystemPerms = remaining
                    refreshKey++
                    if (remaining.isNotEmpty()) showSystemGuide = true
                },
                onSkip = {
                    showSystemGuide = false
                    val remaining = pendingSystemPerms.drop(1)
                    pendingSystemPerms = remaining
                    if (remaining.isNotEmpty()) showSystemGuide = true
                }
            )
        }
    }

    // Badge reflects only REQUIRED permissions — optional ones (Contacts, Notification
    // Access, Draw Overlay, Call Screening) being off must not report the app as broken.
    val allGranted = permissions
        .filterKeys { it in PermissionsManager.REQUIRED_PERMISSION_LABELS }
        .values.all { it }
    var permissionsExpanded by remember { mutableStateOf(!allGranted) }
    val context = LocalContext.current
    val callForwardingEnabled by settingsViewModel.callForwardingEnabled.collectAsStateWithLifecycle()
    val serverActivationCode by settingsViewModel.serverActivationCode.collectAsStateWithLifecycle()
    val forwardingCode = serverActivationCode.ifEmpty { "*21*+97233741493#" }

    // Android 14+: the incoming-call screen (the only thing that plays the ringtone)
    // can only open over the lock screen / another app through a full-screen intent.
    // Play grants that permission automatically only to approved calling apps
    // installed from Play, and users can switch it off — without it, a VocaGuard
    // call shows just a silent notification (2026-11-24). Re-checked on every resume
    // so the warning disappears as soon as the user allows it.
    var canFullScreen by remember { mutableStateOf(canUseFullScreenIntent(context)) }

    // Message protection needs Notification Access. Offered here, not in setup (setup
    // keeps only what calls need since 2026-12-09; it was a setup page 1.0.32–1.0.38). Hidden for good by "Not now", if the user turned message
    // scanning off in Settings, or as soon as access is granted (re-checked on resume).
    val detectionSettings = remember { DetectionSettings.getInstance(context) }
    var hasMessageAccess by remember { mutableStateOf(permissionsManager.hasNotificationListenerAccess()) }
    var messageCardDismissed by remember { mutableStateOf(detectionSettings.messageProtectionCardDismissed) }
    val showMessageCard = !hasMessageAccess && !messageCardDismissed && detectionSettings.messageScanEnabled

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // Back from Android settings (overlay, notification access, app
                // permissions): show the real state. This list only refreshed on
                // its own launcher results before, so rows looked stuck (2026-12-07).
                permissions = permissionsManager.checkAllPermissions()
                canFullScreen = canUseFullScreenIntent(context)
                hasMessageAccess = permissionsManager.hasNotificationListenerAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Logo banner — dark background matching the logo itself
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(NavyDark)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.vocaguard_logo),
                    contentDescription = stringResource(R.string.home_logo),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    contentScale = ContentScale.Fit
                )
            }
        }

        // "No calls reached VocaGuard in 7 days" — forwarding is probably off.
        item { NoCallsWarningCard(settingsViewModel, Modifier.padding(horizontal = 16.dp)) }
        // Xiaomi / Redmi / POCO with Autostart off: calls won't ring once the app is closed.
        item { AutostartWarningCard(Modifier.padding(horizontal = 16.dp)) }

        // Protection status badge — prominent, right below the logo
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (allGranted) MaterialTheme.colorScheme.tertiaryContainer
                                     else MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (allGranted) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (allGranted) MaterialTheme.colorScheme.tertiary
                               else MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = if (allGranted) stringResource(R.string.home_protection_active2) else stringResource(R.string.widget_status_setup_required),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (allGranted) MaterialTheme.colorScheme.onTertiaryContainer
                                    else MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = if (allGranted) stringResource(R.string.home_monitoring)
                                   else stringResource(R.string.home_perms_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (allGranted) MaterialTheme.colorScheme.onTertiaryContainer
                                    else MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }

        // Call forwarding warning banner
        if (!callForwardingEnabled && serverActivationCode.isNotEmpty()) item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f)
                )
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.home_fwd_off),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.home_fwd_off_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    // Turns forwarding on (silent code, else auto-dial), like Settings. It only
                    // opened the dialer before, so tapping seemed to do nothing (12-27). The
                    // payment check inside sends an unpaid user to the payment screen.
                    val fwdBusy by settingsViewModel.forwardingBusy.collectAsStateWithLifecycle()
                    Button(
                        onClick = { settingsViewModel.enableCallForwarding() },
                        enabled = !fwdBusy,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) {
                        Icon(Icons.Default.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.home_fix_now, forwardingCode))
                    }
                }
            }
        }

        // Full-screen call permission missing → calls arrive as a silent notification
        if (!canFullScreen) item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f)
                )
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.home_wont_ring),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.home_wont_ring_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { openFullScreenIntentSettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) {
                        Text(stringResource(R.string.common_allow_fullscreen))
                    }
                }
            }
        }

        // Offer message protection to users who onboarded before it existed
        if (showMessageCard) item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.home_msg_promo_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = stringResource(R.string.home_msg_promo_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            detectionSettings.messageProtectionCardDismissed = true
                            messageCardDismissed = true
                        }) { Text(stringResource(R.string.common_not_now)) }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = { permissionsManager.openNotificationListenerSettings() }) {
                            Text(stringResource(R.string.common_turn_on))
                        }
                    }
                }
            }
        }

        // Protection Score
        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                ProtectionScoreCard(stats.protectionScore, stats.installTimestamp)
            }
        }

        // Estimated Money Saved
        if (stats.estimatedMoneySaved > 0) item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                MoneySavedCard(stats.estimatedMoneySaved)
            }
        }

        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                StatsCard(stats)
            }
        }

        // Lifetime stats
        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                LifetimeStatsCard(stats)
            }
        }

        // Message scanning stats
        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                MessageStatsCard(stats.messagesScanned, stats.messagesFlagged)
            }
        }

        // Blocklist size
        if (stats.blocklistSize > 0) item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                BlocklistCard(stats.blocklistSize)
            }
        }

        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                TrendChartCard(trendData)
            }
        }

        // Permissions section header — tappable toggle
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { permissionsExpanded = !permissionsExpanded }
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_permissions),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (permissionsExpanded) Icons.Default.KeyboardArrowUp
                                  else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (permissionsExpanded) stringResource(R.string.common_collapse) else stringResource(R.string.common_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (permissionsExpanded) {
            items(permissions.toList()) { (name, granted) ->
                Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                    // Optional extras can be switched on AND off from here (an app can't
                    // revoke them itself, so "off" opens the matching system page).
                    val optional = permissionDefs.find { it.key == name }?.optional == true
                    PermissionItem(
                        name = name,
                        granted = granted,
                        onClick = if (granted && !optional) null else ({
                            when (name) {
                                "Draw Overlay"       -> permissionsManager.openOverlaySettings()
                                // The role dialog only works when started for a result.
                                "Call Screening"     -> if (granted) permissionsManager.openDefaultAppsSettings()
                                                        else callScreeningLauncher.launch(permissionsManager.createCallScreeningIntent())
                                "Notification Access"-> permissionsManager.openNotificationListenerSettings()
                                "Contacts"           -> if (granted) permissionsManager.openAppSettings()
                                                        else contactsLauncher.launch(android.Manifest.permission.READ_CONTACTS)
                                else                 -> permissionsManager.openAppSettings()
                            }
                        })
                    )
                }
            }

            if (!allGranted) {
                item {
                    Button(
                        onClick = {
                            val anyRuntimeMissing = PermissionsManager.REQUIRED_PERMISSIONS.any {
                                permissions.getOrDefault(
                                    when (it) {
                                        android.Manifest.permission.READ_PHONE_STATE -> "Phone State"
                                        android.Manifest.permission.ANSWER_PHONE_CALLS -> "Answer Calls"
                                        android.Manifest.permission.RECORD_AUDIO -> "Record Audio"
                                        android.Manifest.permission.POST_NOTIFICATIONS -> "Notifications"
                                        else -> it
                                    }, true
                                ) == false
                            }
                            if (anyRuntimeMissing) {
                                runtimePermLauncher.launch(PermissionsManager.REQUIRED_PERMISSIONS)
                            } else {
                                val sysPerms = mutableListOf<String>()
                                if (permissions["Draw Overlay"] == false) sysPerms.add("Draw Overlay")
                                if (permissions["Call Screening"] == false) sysPerms.add("Call Screening")
                                if (permissions["Notification Access"] == false) sysPerms.add("Notification Access")
                                if (sysPerms.isNotEmpty()) {
                                    pendingSystemPerms = sysPerms
                                    showSystemGuide = true
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        Icon(Icons.Default.Shield, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.home_set_up))
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(8.dp)) }
    }
}

@Composable
private fun StatsCard(stats: HomeStats) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.home_last_30),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                StatItem(label = stringResource(R.string.home_scam_calls), value = stats.scamCallsThisMonth.toString())
                StatItem(label = stringResource(R.string.home_calls_analyzed), value = stats.totalCallsThisMonth.toString())
            }

            if (stats.scamTypeBreakdown.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.home_breakdown),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                stats.scamTypeBreakdown
                    .entries
                    .sortedByDescending { it.value }
                    .forEach { (type, count) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = type.replace("_", " ")
                                    .lowercase()
                                    .replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = count.toString(),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
            }
        }
    }
}

@Composable
private fun StatItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ProtectionScoreCard(score: Int, installTimestamp: Long) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.home_score),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "$score / 100",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                color = when {
                    score >= 80 -> MaterialTheme.colorScheme.primary
                    score >= 50 -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.error
                }
            )
            if (installTimestamp > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                // Live-updating elapsed time since install
                var now by remember { mutableStateOf(System.currentTimeMillis()) }
                LaunchedEffect(Unit) {
                    while (true) {
                        now = System.currentTimeMillis()
                        kotlinx.coroutines.delay(60_000L)
                    }
                }
                val elapsedMs = now - installTimestamp
                val totalMinutes = (elapsedMs / 60_000L).coerceAtLeast(1)
                val days = (totalMinutes / 1440).toInt()
                val hours = ((totalMinutes % 1440) / 60).toInt()
                val mins = (totalMinutes % 60).toInt()
                val res = LocalContext.current.resources
                fun q(id: Int, n: Int) = res.getQuantityString(id, n, n)
                val timeText = when {
                    days > 0 -> stringResource(R.string.home_protected_dhm,
                        q(R.plurals.duration_days, days), q(R.plurals.duration_hours, hours), q(R.plurals.duration_mins, mins))
                    hours > 0 -> stringResource(R.string.home_protected_hm,
                        q(R.plurals.duration_hours, hours), q(R.plurals.duration_mins, mins))
                    else -> stringResource(R.string.home_protected_m, q(R.plurals.duration_minutes, mins))
                }
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun MoneySavedCard(amount: Int) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.home_money_saved),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "${"%,d".format(amount)}$",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.tertiary
            )
            Text(
                text = stringResource(R.string.home_money_basis),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LifetimeStatsCard(stats: HomeStats) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.home_lifetime),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                StatItem(label = stringResource(R.string.home_total_calls), value = stats.totalCallsLifetime.toString())
                StatItem(label = stringResource(R.string.home_scams_blocked), value = stats.scamCallsLifetime.toString())
                StatItem(label = stringResource(R.string.home_clean_calls), value = stats.callsScreenedClean.toString())
            }
        }
    }
}

@Composable
private fun MessageStatsCard(scanned: Long, flagged: Long) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.perm_message_scanning),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                StatItem(label = stringResource(R.string.home_msgs_scanned), value = scanned.toString())
                StatItem(label = stringResource(R.string.home_scams_caught), value = flagged.toString())
            }
        }
    }
}

@Composable
private fun BlocklistCard(size: Int) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.home_blocklist),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = "%,d".format(size),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.home_known_scam_numbers),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun TrendChartCard(data: List<DailyCallCount>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.home_trend),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))

            if (data.isEmpty() || data.all { it.total == 0 }) {
                Text(
                    text = stringResource(R.string.home_no_calls_week),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val maxTotal = data.maxOf { it.total }.coerceAtLeast(1)
                val primaryColor = MaterialTheme.colorScheme.primary
                val errorColor   = MaterialTheme.colorScheme.error
                val surfaceColor = MaterialTheme.colorScheme.surfaceVariant

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data.forEach { day ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = day.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.End,
                                modifier = Modifier.width(34.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(10.dp)
                                    .background(surfaceColor, RoundedCornerShape(4.dp))
                            ) {
                                // Stacked bar: clean (blue) then scam (red)
                                val totalFraction = day.total.toFloat() / maxTotal
                                Row(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(totalFraction)
                                ) {
                                    val cleanCount = (day.total - day.scams).coerceAtLeast(0)
                                    if (cleanCount > 0) {
                                        Box(
                                            modifier = Modifier
                                                .weight(cleanCount.toFloat())
                                                .fillMaxHeight()
                                                .background(
                                                    primaryColor.copy(alpha = 0.7f),
                                                    RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp)
                                                )
                                        )
                                    }
                                    if (day.scams > 0) {
                                        val scamRoundedEnd = day.scams == day.total
                                        Box(
                                            modifier = Modifier
                                                .weight(day.scams.toFloat())
                                                .fillMaxHeight()
                                                .background(
                                                    errorColor.copy(alpha = 0.8f),
                                                    if (scamRoundedEnd) RoundedCornerShape(4.dp)
                                                    else RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)
                                                )
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "${day.total}",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.width(18.dp),
                                textAlign = TextAlign.Start
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(primaryColor.copy(alpha = 0.7f), RoundedCornerShape(2.dp))
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.home_clean), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(errorColor.copy(alpha = 0.8f), RoundedCornerShape(2.dp))
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.home_scam), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private data class PermissionDef(
    val key: String,
    @androidx.annotation.StringRes val label: Int,
    @androidx.annotation.StringRes val description: Int,
    val icon: ImageVector,
    val optional: Boolean = false
)

private val permissionDefs = listOf(
    // Keys are internal ids (checkAllPermissions map); label/description are shown.
    PermissionDef("Phone State",        R.string.perm_label_phone,     R.string.perm_desc_phone,     Icons.Default.Phone),
    PermissionDef("Answer Calls",       R.string.perm_label_calls,     R.string.perm_desc_calls,     Icons.Default.Call),
    PermissionDef("Record Audio",       R.string.perm_label_mic,       R.string.perm_desc_mic,       Icons.Default.Mic),
    PermissionDef("Notifications",      R.string.perm_label_notif,     R.string.perm_desc_notif,     Icons.Default.Notifications),
    PermissionDef("Call Screening",     R.string.perm_label_screening, R.string.perm_desc_screening, Icons.Default.Shield, optional = true),
    PermissionDef("Draw Overlay",       R.string.perm_label_overlay,   R.string.perm_desc_overlay,   Icons.Default.Layers, optional = true),
    PermissionDef("Contacts",           R.string.perm_label_contacts,  R.string.perm_desc_contacts,  Icons.Default.Person, optional = true),
    PermissionDef("Notification Access",R.string.perm_message_scanning, R.string.perm_desc_msgscan, Icons.Default.Notifications, optional = true),
)

@Composable
fun PermissionItem(name: String, granted: Boolean, onClick: (() -> Unit)? = null) {
    val def = permissionDefs.find { it.key == name }
    val label = def?.label?.let { stringResource(it) } ?: name
    val description = def?.description?.let { stringResource(it) } ?: ""
    val icon = def?.icon ?: Icons.Default.Shield
    val optional = def?.optional == true

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        colors = CardDefaults.cardColors(
            containerColor = if (granted) MaterialTheme.colorScheme.secondaryContainer
                             else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.secondary
                       else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (optional) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.common_optional),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                // What it's for — shown on or off (an off row used to say only "Tap to
                // turn on", so e.g. Call Screening gave no hint what it does, 2026-12-15).
                if (description.isNotBlank()) Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (granted) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
                val hint = when {
                    granted && optional -> stringResource(R.string.home_tap_turn_off)
                    granted       -> null
                    optional      -> stringResource(R.string.home_tap_turn_on)
                    else          -> stringResource(R.string.home_tap_enable)
                }
                if (hint != null) Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    // Only a missing REQUIRED permission is an error (red). An off
                    // optional one is a neutral choice, not a fault.
                    color = when {
                        granted  -> MaterialTheme.colorScheme.onSecondaryContainer
                        optional -> MaterialTheme.colorScheme.primary
                        else     -> MaterialTheme.colorScheme.error
                    }
                )
            }
            // Trailing status icon: check when on; red warning ONLY for a missing
            // required permission; nothing alarming for an off optional one.
            when {
                granted -> Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                !optional -> Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

private val systemPermDescriptions = mapOf(
    "Draw Overlay" to R.string.perm_guide_overlay,
    "Call Screening" to R.string.perm_guide_screening,
    "Notification Access" to R.string.perm_guide_msgscan,
)

@Composable
fun SystemPermissionGuideDialog(
    permissionName: String,
    onOpen: () -> Unit,
    onSkip: () -> Unit
) {
    val permissionKey = permissionName   // internal id, e.g. "Draw Overlay"
    @Suppress("NAME_SHADOWING")
    val permissionName = permissionDefs.find { it.key == permissionKey }?.label
        ?.let { stringResource(it) } ?: permissionName
    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text(stringResource(R.string.home_enable_perm, permissionName)) },
        text = {
            Text(
                text = systemPermDescriptions[permissionKey]?.let { stringResource(it) }
                    ?: stringResource(R.string.home_enable_perm_body, permissionName),
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(onClick = onOpen) { Text(stringResource(R.string.common_open_settings)) }
        },
        dismissButton = {
            TextButton(onClick = onSkip) { Text(stringResource(R.string.common_skip)) }
        }
    )
}

/** True when incoming calls can open the full-screen call screen (always true before Android 14). */
internal fun canUseFullScreenIntent(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
        context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

/** Opens the system page where the user allows full-screen calls for VocaGuard. */
internal fun openFullScreenIntentSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    // Some OEM builds lack the dedicated page — fall back to the app's details screen.
    try {
        context.startActivity(intent)
    } catch (e: android.content.ActivityNotFoundException) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
