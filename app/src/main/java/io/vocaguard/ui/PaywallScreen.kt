package io.vocaguard.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.vocaguard.R

@Composable
fun PaywallScreen(
    onSubscribeClick: () -> Unit,
    onRestoreClick: () -> Unit,
    priceLine: String? = null,
    // Returns true if the reviewer/testing code was accepted (premium granted).
    onRedeemCode: (String) -> Boolean = { false },
    // "Not now": turn call forwarding off and remove the app. Without it, a returning
    // user whose trial is over had no way out of this screen while their calls were
    // forwarded to VocaGuard (partner report 2026-12-09).
    onLeaveClick: (() -> Unit)? = null,
    // Label for that exit; default = turn forwarding off and remove the app.
    leaveLabel: String? = null,
    leaveStatus: String = "",
    leaveBusy: Boolean = false,
    // Shown from the "3 days left" warning, during the trial (not after it).
    trialDaysLeft: Int? = null,
    // "I have an organization code": only once the number is registered (the server
    // needs it to add the user to the organization).
    showOrgCode: Boolean = io.vocaguard.service.ServerDetectionManager.isRegistered(),
) {
    var showOrgJoin by remember { mutableStateOf(false) }
    if (showOrgJoin) JoinOrgDialog(onDismiss = { showOrgJoin = false })

    // Hidden reviewer access: tap the title 7× to open a code entry (for Google
    // app review — the code is supplied in Play Console → App access).
    var titleTaps by remember { mutableStateOf(0) }
    var showCodeDialog by remember { mutableStateOf(false) }
    var codeText by remember { mutableStateOf("") }
    var codeError by remember { mutableStateOf(false) }

    if (showCodeDialog) {
        AlertDialog(
            onDismissRequest = { showCodeDialog = false; codeError = false },
            title = { Text(stringResource(R.string.paywall_code_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = codeText,
                        onValueChange = { codeText = it; codeError = false },
                        singleLine = true,
                        isError = codeError,
                        label = { Text(stringResource(R.string.paywall_code_label)) },
                    )
                    if (codeError) {
                        Text(
                            stringResource(R.string.paywall_code_invalid),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (onRedeemCode(codeText)) showCodeDialog = false else codeError = true
                }) { Text(stringResource(R.string.paywall_code_unlock)) }
            },
            dismissButton = {
                TextButton(onClick = { showCodeDialog = false; codeError = false }) { Text(stringResource(R.string.paywall_code_cancel)) }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Default.Shield,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(72.dp),
        )

        Spacer(Modifier.height(16.dp))

        Text(
            text = "VocaGuard",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable {
                titleTaps++
                if (titleTaps >= 7) { titleTaps = 0; showCodeDialog = true }
            },
        )

        Spacer(Modifier.height(4.dp))

        Text(
            text = stringResource(R.string.paywall_tagline),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Only users whose free trial is over ever see this screen.
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (trialDaysLeft != null)
                androidx.compose.ui.res.pluralStringResource(R.plurals.paywall_trial_ends_in, trialDaysLeft, trialDaysLeft)
            else stringResource(R.string.paywall_trial_ended),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(32.dp))

        val features = listOf(
            stringResource(R.string.paywall_feature_detection),
            stringResource(R.string.paywall_feature_alerts),
            stringResource(R.string.paywall_feature_family),
            stringResource(R.string.paywall_feature_history),
            stringResource(R.string.paywall_feature_senior),
        )
        features.forEach { feature ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start,
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = feature,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }

        Spacer(Modifier.height(40.dp))

        Button(
            onClick = onSubscribeClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                text = stringResource(R.string.paywall_subscribe),
                style = MaterialTheme.typography.titleMedium,
            )
        }

        Spacer(Modifier.height(8.dp))

        Text(
            text = priceLine ?: stringResource(R.string.paywall_price_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        // The two choices: Subscribe (above) or Leave.
        if (onLeaveClick != null) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onLeaveClick,
                enabled = !leaveBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text(
                    leaveLabel ?: stringResource(R.string.paywall_leave),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
            }
            if (leaveStatus.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    leaveStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Not a third choice: for people who already pay (new phone / reinstall).
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRestoreClick) {
            Text(stringResource(R.string.paywall_restore))
        }
        // An employer pays instead (organization seat).
        if (showOrgCode) {
            TextButton(onClick = { showOrgJoin = true }) {
                Text(stringResource(R.string.paywall_org_code))
            }
        }
    }
}
