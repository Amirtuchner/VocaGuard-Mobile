package io.vocaguard.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.vocaguard.R
import io.vocaguard.billing.BillingManager
import io.vocaguard.service.ServerDetectionManager
import io.vocaguard.service.ServerDetectionManager.OrgJoinResult
import io.vocaguard.service.TrialEndLeave
import kotlinx.coroutines.launch

/**
 * Organizations (2026-12-14): an employer pays for its people's protection.
 * Settings card: join with the invite code from the employer, or see/leave the
 * organization. The organization sees scam warnings on the member's calls in its
 * dashboard — never recordings or transcripts — which the texts here say plainly.
 */
@Composable
fun OrganizationCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var orgName by remember { mutableStateOf(ServerDetectionManager.getOrgName()) }
    var seat by remember { mutableStateOf(ServerDetectionManager.hasOrgSeat()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }

    fun reload() {
        orgName = ServerDetectionManager.getOrgName()
        seat = ServerDetectionManager.hasOrgSeat()
        BillingManager.getInstance(context).onMembershipChanged()
    }

    // The admin may have removed this member (or paused the plan) since the last
    // daily registration: re-check whenever Settings opens.
    LaunchedEffect(Unit) {
        if (ServerDetectionManager.refreshOrganization()) reload()
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(if (orgName.isEmpty()) R.string.org_title_join else R.string.org_title_member),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            if (orgName.isEmpty()) {
                Text(
                    text = stringResource(R.string.org_join_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                JoinOrgForm(busy = busy, onJoin = { code ->
                    busy = true
                    message = null
                    scope.launch {
                        val r = ServerDetectionManager.joinOrganization(code)
                        busy = false
                        if (r == OrgJoinResult.OK) {
                            reload()
                            TrialEndLeave.clear(context)
                            message = context.getString(R.string.org_joined, ServerDetectionManager.getOrgName())
                        } else {
                            message = context.getString(joinErrorRes(r))
                        }
                    }
                })
            } else {
                Text(
                    text = stringResource(if (seat) R.string.org_member_body else R.string.org_suspended_body, orgName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { confirmLeave = true }, enabled = !busy) {
                    Text(stringResource(R.string.org_leave_button))
                }
            }
            message?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.org_leave_confirm_title, orgName)) },
            text = { Text(stringResource(R.string.org_leave_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    busy = true
                    message = null
                    scope.launch {
                        val ok = ServerDetectionManager.leaveOrganization()
                        busy = false
                        if (ok) reload() else message = context.getString(R.string.org_err_network)
                    }
                }) { Text(stringResource(R.string.org_leave_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.org_cancel)) }
            },
        )
    }
}

/** "I have an organization code" on the paywall: an employee whose own free trial
 *  is over joins here; the seat unlocks the app at once (BillingManager status). */
@Composable
fun JoinOrgDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.org_title_join)) },
        text = {
            Column {
                Text(stringResource(R.string.org_join_body), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(12.dp))
                JoinOrgForm(busy = busy, onJoin = { code ->
                    busy = true
                    error = null
                    scope.launch {
                        val r = ServerDetectionManager.joinOrganization(code)
                        busy = false
                        if (r == OrgJoinResult.OK) {
                            TrialEndLeave.clear(context)
                            BillingManager.getInstance(context).onMembershipChanged()
                            onDismiss()
                        } else {
                            error = context.getString(joinErrorRes(r))
                        }
                    }
                })
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.org_cancel)) }
        },
    )
}

@Composable
private fun JoinOrgForm(busy: Boolean, onJoin: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    // Codes look like ABCD-2345; accept any case and spacing, the server normalizes.
    val ready = code.count { it.isLetterOrDigit() } == 8
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.uppercase().take(12) },
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.org_code_label)) },
            placeholder = { Text("XXXX-XXXX") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrect = false),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
        } else {
            Button(onClick = { onJoin(code) }, enabled = ready) { Text(stringResource(R.string.org_join_button)) }
        }
    }
}

private fun joinErrorRes(r: OrgJoinResult): Int = when (r) {
    OrgJoinResult.BAD_CODE     -> R.string.org_err_bad_code
    OrgJoinResult.EXPIRED      -> R.string.org_err_expired
    OrgJoinResult.SEATS_FULL   -> R.string.org_err_seats_full
    OrgJoinResult.OTHER_ORG    -> R.string.org_err_other_org
    OrgJoinResult.SUSPENDED    -> R.string.org_err_suspended
    OrgJoinResult.RATE_LIMITED -> R.string.org_err_rate_limited
    else                       -> R.string.org_err_network
}
