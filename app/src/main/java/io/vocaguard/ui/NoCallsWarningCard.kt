package io.vocaguard.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.vocaguard.R
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.TranscriptRepository
import io.vocaguard.service.ServerDetectionManager

private const val WEEK_MS = 7 * 24 * 3600_000L

/**
 * Home-screen warning (2026-12-13): forwarding is supposed to be on, the user has had
 * VocaGuard for over a week, yet no call reached it in the last 7 days. That usually
 * means call forwarding is off at the carrier (in Nov-Dec 2026 two users went three
 * weeks without a forwarded call while the app looked fine). Stays until a call
 * arrives; "Check forwarding" re-sends the forwarding code.
 */
@Composable
fun NoCallsWarningCard(settingsViewModel: SettingsViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val settings = remember { DetectionSettings.getInstance(context) }
    val forwardingOn by settingsViewModel.callForwardingEnabled.collectAsStateWithLifecycle()
    val busy by settingsViewModel.forwardingBusy.collectAsStateWithLifecycle()
    val since = remember { System.currentTimeMillis() - WEEK_MS }
    val callsThisWeek by remember { TranscriptRepository.getInstance(context).countAllCallsSince(since) }
        .collectAsStateWithLifecycle(initialValue = -1)
    var resent by remember { mutableStateOf(false) }

    val installedLongEnough = settings.installTimestamp in 1..since
    val show = ServerDetectionManager.isRegistered() && forwardingOn && installedLongEnough &&
        callsThisWeek == 0 && !resent
    if (!show) return

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3CD))
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFB26A00))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_no_calls_title),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    color = Color(0xFF5C3B00))
            }
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.home_no_calls_body),
                style = MaterialTheme.typography.bodyMedium, color = Color(0xFF5C3B00))
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { settingsViewModel.enableCallForwarding(); resent = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.home_no_calls_button)) }
        }
    }
}
