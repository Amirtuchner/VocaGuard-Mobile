package io.vocaguard.ui

import android.content.Intent
import io.vocaguard.R
import androidx.compose.ui.res.stringResource
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Sos
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.vocaguard.alert.FamilyAlertSender
import io.vocaguard.data.FamilyGuardSettings
import io.vocaguard.data.ScamType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Simplified home screen designed for seniors.
 *
 * Shows:
 *  - A large, clear protection status indicator
 *  - A prominent scam-alert banner (when a scam is active)
 *  - One-tap "Call Family" button for the primary caregiver contact
 *  - Clean layout with no charts or complex UI
 */
@Composable
fun SeniorHomeScreen(
    isProtected: Boolean = true,
    scamAlertActive: Boolean = false,
    scamAlertMessage: String = ""
) {
    val context = LocalContext.current
    val familySettings = remember { FamilyGuardSettings.getInstance(context) }
    val primaryContact = remember { familySettings.contacts.firstOrNull() }
    val scope = rememberCoroutineScope()
    var panicSent by remember { mutableStateOf(false) }

    // Re-enable the panic button 60 s after it was tapped, in case the alert failed or
    // the user needs to resend.
    LaunchedEffect(panicSent) {
        if (panicSent) {
            delay(60_000L)
            panicSent = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {

        Spacer(modifier = Modifier.height(8.dp))

        // Xiaomi / Redmi / POCO with Autostart off: calls won't ring once the app is closed.
        AutostartWarningCard()

        // ── Scam alert banner ─────────────────────────────────────────────────
        if (scamAlertActive) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = stringResource(R.string.senior_scam_alert),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(72.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.senior_danger),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (scamAlertMessage.isNotBlank()) scamAlertMessage
                               else stringResource(R.string.senior_danger_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // ── Protection status indicator ───────────────────────────────────────
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isProtected && !scamAlertActive)
                    MaterialTheme.colorScheme.tertiaryContainer
                else
                    MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    Icons.Default.Security,
                    contentDescription = stringResource(R.string.senior_status),
                    tint = if (isProtected) MaterialTheme.colorScheme.tertiary
                           else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(80.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = if (isProtected) stringResource(R.string.home_protection_active) else stringResource(R.string.senior_not_active),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    color = if (isProtected) MaterialTheme.colorScheme.onTertiaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (isProtected)
                        stringResource(R.string.senior_watching)
                    else
                        stringResource(R.string.senior_finish_setup),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ── Call family member button ──────────────────────────────────────────
        if (primaryContact != null) {
            Button(
                onClick = {
                    val intent = Intent(
                        Intent.ACTION_DIAL,
                        Uri.parse("tel:${primaryContact.phoneNumber}")
                    )
                    context.startActivity(intent)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(80.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(
                    Icons.Default.Call,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(
                        text = stringResource(R.string.senior_call_contact, primaryContact.name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.senior_family_contact),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f)
                    )
                }
            }
        }

        // ── Panic button — sends immediate alert to caregiver ─────────────────
        if (familySettings.isEnabled && primaryContact != null) {
            Button(
                onClick = {
                    if (!panicSent) {
                        panicSent = true
                        scope.launch {
                            FamilyAlertSender(context).sendAlert(
                                scamType = ScamType.UNKNOWN,
                                confidence = 1.0f,
                                customMessage = "HELP: ${familySettings.seniorName.ifBlank { "Your family member" }} pressed the panic button and needs assistance."
                            )
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(80.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (panicSent) MaterialTheme.colorScheme.surfaceVariant
                                     else MaterialTheme.colorScheme.error
                ),
                enabled = !panicSent
            ) {
                Icon(
                    Icons.Outlined.Sos,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(
                        text = if (panicSent) stringResource(R.string.senior_alert_sent) else stringResource(R.string.senior_panic),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = if (panicSent) stringResource(R.string.senior_family_notified)
                               else stringResource(R.string.senior_tap_alert),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (panicSent) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onError.copy(alpha = 0.8f)
                    )
                }
            }
        }

        // ── Reassurance message ───────────────────────────────────────────────
        Text(
            text = stringResource(R.string.senior_auto),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
    }
}
