package io.vocaguard.ui

import android.Manifest
import androidx.compose.ui.res.stringResource
import io.vocaguard.R
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.media.MediaPlayer
import android.provider.ContactsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.CallMissed
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import io.vocaguard.data.CallDirection
import io.vocaguard.data.CallTranscript
import io.vocaguard.data.ContactsHelper
import io.vocaguard.data.DetectionSettings
import io.vocaguard.data.ScamType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryTab(viewModel: HistoryViewModel = viewModel()) {
    val displayed    by viewModel.displayedTranscripts.collectAsStateWithLifecycle()
    val filter       by viewModel.filter.collectAsStateWithLifecycle()
    val hasMore      by viewModel.hasMore.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    // Bumped on every resume (e.g. back from the Contacts app after "Add") so EVERY
    // card re-runs its contact-name lookup — not just the one whose Add was tapped —
    // and all rows for that number switch from the bare number to the name.
    var contactsVersion by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) contactsVersion++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    var reportingTranscript by remember { mutableStateOf<CallTranscript?>(null) }
    var transcriptToDelete  by remember { mutableStateOf<CallTranscript?>(null) }
    var exportMenuExpanded  by remember { mutableStateOf(false) }
    var typeDropdownExpanded by remember { mutableStateOf(false) }

    val scamTypes = enumValues<ScamType>()
        .filter { it != ScamType.UNKNOWN }
        .map { it.name }

    val isFilterActive = filter.searchQuery.isNotBlank() ||
        filter.scamTypeFilter != null || filter.showScamOnly

    // Delete confirmation dialog
    transcriptToDelete?.let { transcript ->
        AlertDialog(
            onDismissRequest = { transcriptToDelete = null },
            title = { Text(stringResource(R.string.hist_delete_title)) },
            text = { Text(stringResource(R.string.hist_delete_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.delete(transcript.id)
                        transcriptToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { transcriptToDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    reportingTranscript?.let { transcript ->
        ReportScamDialog(
            initialPhoneNumber = transcript.phoneNumber,
            onConfirm = { phoneNumber, scamType ->
                viewModel.reportScamNumber(phoneNumber, scamType, transcript.id)
                reportingTranscript = null
            },
            onDismiss = { reportingTranscript = null }
        )
    }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvent.collect { event ->
            when (event) {
                is SnackbarEvent.Success -> snackbarHostState.showSnackbar(event.message)
                is SnackbarEvent.Error -> snackbarHostState.showSnackbar(
                    message = event.message,
                    duration = SnackbarDuration.Long
                )
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    if (displayed.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (isFilterActive) {
                    Text(
                        text = stringResource(R.string.hist_no_match),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = { viewModel.clearFilters() }) { Text(stringResource(R.string.hist_clear_filters)) }
                } else {
                    Text(
                        text = stringResource(R.string.hist_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.hist_empty_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    } else {

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ── Header ────────────────────────────────────────────────────────────
        item {
            Spacer(modifier = Modifier.height(28.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.nav_call_history),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Box {
                    TextButton(onClick = { exportMenuExpanded = true }) { Text(stringResource(R.string.set_export)) }
                    DropdownMenu(
                        expanded = exportMenuExpanded,
                        onDismissRequest = { exportMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.hist_export_text)) },
                            onClick = {
                                exportMenuExpanded = false
                                val text = viewModel.exportAsText()
                                ctx.startActivity(Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, text)
                                        putExtra(Intent.EXTRA_SUBJECT, "VocaGuard Call History")
                                    }, ctx.getString(R.string.hist_export_chooser)
                                ))
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.hist_export_csv_item)) },
                            onClick = {
                                exportMenuExpanded = false
                                val csv = viewModel.exportAsCsv()
                                ctx.startActivity(Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/csv"
                                        putExtra(Intent.EXTRA_TEXT, csv)
                                        putExtra(Intent.EXTRA_SUBJECT, "VocaGuard Call History")
                                    }, ctx.getString(R.string.hist_export_csv_chooser)
                                ))
                            }
                        )
                    }
                }
            }
        }

        // ── Search bar ────────────────────────────────────────────────────────
        item {
            OutlinedTextField(
                value = filter.searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                placeholder = { Text(stringResource(R.string.hist_search)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (filter.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.hist_clear_search))
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = MaterialTheme.shapes.medium
            )
        }

        // ── Filter chips ──────────────────────────────────────────────────────
        item {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                FilterChip(
                    selected = filter.showScamOnly,
                    onClick = { viewModel.setShowScamOnly(!filter.showScamOnly) },
                    label = { Text(stringResource(R.string.hist_scams_only)) }
                )

                // Scam type chip
                ExposedDropdownMenuBox(
                    expanded = typeDropdownExpanded,
                    onExpandedChange = { typeDropdownExpanded = !typeDropdownExpanded }
                ) {
                    FilterChip(
                        selected = filter.scamTypeFilter != null,
                        onClick = { typeDropdownExpanded = true },
                        label = {
                            Text(
                                filter.scamTypeFilter?.let { scamTypeLabel(it) }
                                    ?: stringResource(R.string.hist_all_types)
                            )
                        },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeDropdownExpanded)
                        },
                        modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = typeDropdownExpanded,
                        onDismissRequest = { typeDropdownExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.hist_all_types)) },
                            onClick = { viewModel.setScamTypeFilter(null); typeDropdownExpanded = false }
                        )
                        scamTypes.forEach { type ->
                            DropdownMenuItem(
                                text = {
                                    Text(scamTypeLabel(type))
                                },
                                onClick = {
                                    viewModel.setScamTypeFilter(type)
                                    typeDropdownExpanded = false
                                }
                            )
                        }
                    }
                }
            }
        }

        // ── Recordings ────────────────────────────────────────────────────────
        item {
            val recordingsDir = File(ctx.getExternalFilesDir(null), "recordings")
            var recordings by remember {
                mutableStateOf(
                    recordingsDir.listFiles()
                        ?.filter { it.extension == "wav" }
                        ?.sortedByDescending { it.lastModified() }
                        ?: emptyList()
                )
            }
            if (recordings.isNotEmpty()) {
                var recordingsExpanded by remember { mutableStateOf(false) }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { recordingsExpanded = !recordingsExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.hist_recordings, recordings.size),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Icon(
                                imageVector = if (recordingsExpanded) Icons.Default.KeyboardArrowUp
                                              else Icons.Default.KeyboardArrowDown,
                                contentDescription = null
                            )
                        }
                        if (recordingsExpanded) {
                            Spacer(modifier = Modifier.height(8.dp))
                            recordings.forEach { file ->
                                RecordingItem(
                                    file = file,
                                    onDelete = {
                                        file.delete()
                                        recordings = recordingsDir.listFiles()
                                            ?.filter { it.extension == "wav" }
                                            ?.sortedByDescending { it.lastModified() }
                                            ?: emptyList()
                                    }
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                        }
                    }
                }
            }
        }

        // ── Transcript list ───────────────────────────────────────────────────
        items(displayed, key = { it.id }) { transcript ->
            TranscriptCard(
                transcript = transcript,
                contactsVersion = contactsVersion,
                onDelete = { transcriptToDelete = transcript },
                onReport = { reportingTranscript = transcript },
                onWhitelist = {
                    if (transcript.phoneNumber.isNotEmpty()) {
                        viewModel.addToWhitelist(transcript.phoneNumber, transcript.id)
                    }
                }
            )
        }

        // ── Load more ─────────────────────────────────────────────────────────
        if (hasMore) {
            item {
                OutlinedButton(
                    onClick = { viewModel.loadMore() },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.hist_load_more)) }
            }
        }

        item { Spacer(modifier = Modifier.height(8.dp)) }
    }
    } // end else
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter)
    )
    } // end outer Box
}

@Composable
fun TranscriptCard(
    transcript: CallTranscript,
    contactsVersion: Int = 0,
    onDelete: () -> Unit,
    onReport: () -> Unit,
    onWhitelist: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var markedFalsePositive by remember(transcript.id, transcript.isFalsePositive) { mutableStateOf(transcript.isFalsePositive) }
    val dateFormat = remember { SimpleDateFormat("MMM d, yyyy  h:mm a", Locale.ENGLISH) }
    val isScam = transcript.detectedScamTypes.isNotEmpty()

    val context = LocalContext.current
    var contactName by remember(transcript.phoneNumber) { mutableStateOf<String?>(null) }
    // Bumped when the user returns from the "add contact" screen so the name
    // lookup re-runs and the card switches from the bare number to the name.
    var contactRefresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(transcript.phoneNumber, contactRefresh, contactsVersion) {
        if (transcript.phoneNumber.isNotEmpty()) {
            contactName = withContext(Dispatchers.IO) {
                ContactsHelper.getContactName(context, transcript.phoneNumber)
            }
            // Right after Save, the contacts provider may not have aggregated the
            // new contact yet, so PhoneLookup can miss it — retry briefly.
            var tries = 0
            while (contactName == null && contactRefresh > 0 && tries++ < 3) {
                delay(700)
                contactName = withContext(Dispatchers.IO) {
                    ContactsHelper.getContactName(context, transcript.phoneNumber)
                }
            }
        }
    }
    val addContactLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { contactRefresh++ }

    fun openAddContact() {
        // System "new contact" editor, pre-filled with the number.
        // Needs no WRITE_CONTACTS permission — the Contacts app saves it.
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            putExtra(ContactsContract.Intents.Insert.PHONE, transcript.phoneNumber)
            // Return to VocaGuard after Save instead of staying in Contacts
            putExtra("finishActivityOnSaveCompleted", true)
        }
        try {
            addContactLauncher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(R.string.hist_no_contacts_app), Toast.LENGTH_SHORT).show()
        }
    }
    // Names need BOTH the "Show caller names" opt-in (off by default, for privacy) and
    // READ_CONTACTS — without either, the lookup returns null and the card could never
    // switch to the new name. So when Add is tapped while names are off, ASK (never flip
    // the opt-in silently); on "Turn on" get the permission, enable the setting, then
    // open the editor. On "Not now" the editor still opens — the contact is just saved.
    val detectionSettings = remember { DetectionSettings.getInstance(context) }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) detectionSettings.showCallerNames = true
        openAddContact()
    }
    var showNamesOptIn by remember { mutableStateOf(false) }
    if (showNamesOptIn) {
        AlertDialog(
            onDismissRequest = { showNamesOptIn = false },
            icon = { Icon(Icons.Default.PersonAdd, contentDescription = null) },
            title = { Text(stringResource(R.string.hist_names_title)) },
            text = {
                Text(
                    stringResource(R.string.hist_names_body)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showNamesOptIn = false
                    val hasContacts = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.READ_CONTACTS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasContacts) {
                        detectionSettings.showCallerNames = true
                        openAddContact()
                    } else {
                        contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                    }
                }) { Text(stringResource(R.string.common_turn_on)) }
            },
            dismissButton = {
                TextButton(onClick = { showNamesOptIn = false; openAddContact() }) { Text(stringResource(R.string.common_not_now)) }
            }
        )
    }

    fun placeCall() {
        // Server numbers are bare "972…" digits — not dialable without the "+".
        val tel = Uri.fromParts("tel", io.vocaguard.data.PhoneFormat.dialable(transcript.phoneNumber), null)
        try {
            context.startActivity(
                Intent(Intent.ACTION_CALL, tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: SecurityException) {
            // CALL_PHONE not granted — open the dialer instead
            context.startActivity(
                Intent(Intent.ACTION_DIAL, tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    var showScamCallConfirm by remember { mutableStateOf(false) }
    if (showScamCallConfirm) {
        AlertDialog(
            onDismissRequest = { showScamCallConfirm = false },
            icon = {
                Icon(Icons.Default.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            title = { Text(stringResource(R.string.hist_callback_title)) },
            text = {
                Text(
                    stringResource(R.string.hist_callback_body)
                )
            },
            confirmButton = {
                TextButton(onClick = { showScamCallConfirm = false }) { Text(stringResource(R.string.hist_dont_call)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showScamCallConfirm = false; placeCall() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.hist_call_anyway)) }
            }
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = when {
                isScam && markedFalsePositive -> MaterialTheme.colorScheme.surfaceVariant
                isScam -> MaterialTheme.colorScheme.errorContainer
                else -> MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = dateFormat.format(Date(transcript.timestamp)),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        val directionIcon = when (transcript.direction) {
                            CallDirection.OUTGOING -> Icons.AutoMirrored.Filled.CallMade
                            CallDirection.MISSED   -> Icons.Default.CallMissed
                            CallDirection.DECLINED -> Icons.Default.CallEnd
                            else                   -> Icons.AutoMirrored.Filled.CallReceived
                        }
                        val directionLabel = stringResource(when (transcript.direction) {
                            CallDirection.OUTGOING -> R.string.hist_dir_outgoing
                            CallDirection.MISSED   -> R.string.hist_dir_missed
                            CallDirection.DECLINED -> R.string.hist_dir_declined
                            else                   -> R.string.hist_dir_incoming
                        })
                        val directionCallLabel = stringResource(when (transcript.direction) {
                            CallDirection.OUTGOING -> R.string.hist_dir_outgoing_call
                            CallDirection.MISSED   -> R.string.hist_dir_missed_call
                            CallDirection.DECLINED -> R.string.hist_dir_declined_call
                            else                   -> R.string.hist_dir_incoming_call
                        })
                        val directionTint = if (transcript.direction == CallDirection.MISSED)
                            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        Icon(
                            imageVector = directionIcon,
                            contentDescription = directionCallLabel,
                            tint = directionTint,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text(
                            text = directionLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = directionTint,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    if (transcript.phoneNumber.isNotEmpty()) {
                        if (contactName != null) {
                            Text(
                                text = contactName!!,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = transcript.phoneNumber,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = transcript.phoneNumber,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
            // Action buttons live on their own full-width row below the call
            // details so they never compete for horizontal space with the date /
            // direction line (3 buttons on missed calls used to clip "Missed" and
            // push Delete off-screen).
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
            ) {
                if (isScam && !markedFalsePositive && transcript.phoneNumber.isNotEmpty()) {
                    var whitelisted by remember { mutableStateOf(false) }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = {
                            onWhitelist()
                            whitelisted = true
                            markedFalsePositive = true
                        }) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = stringResource(R.string.hist_mark_safe),
                                tint = if (whitelisted) MaterialTheme.colorScheme.primary
                                       else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = stringResource(R.string.hist_btn_safe),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (!isScam || markedFalsePositive) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = {
                            onReport()
                        }) {
                            Icon(
                                imageVector = Icons.Default.Flag,
                                contentDescription = stringResource(R.string.hist_report_scam),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = stringResource(R.string.hist_report),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (transcript.phoneNumber.isNotEmpty() && contactName == null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = {
                            val hasContacts = ContextCompat.checkSelfPermission(
                                context, Manifest.permission.READ_CONTACTS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (hasContacts && detectionSettings.showCallerNames) openAddContact()
                            else showNamesOptIn = true
                        }) {
                            Icon(
                                imageVector = Icons.Default.PersonAdd,
                                contentDescription = stringResource(R.string.hist_add_contact),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = stringResource(R.string.hist_btn_add),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (transcript.phoneNumber.isNotEmpty()) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = {
                            // Calling back a flagged scammer is exactly what they want —
                            // make the user confirm unless they marked the call safe.
                            if (isScam && !markedFalsePositive) showScamCallConfirm = true
                            else placeCall()
                        }) {
                            Icon(
                                imageVector = Icons.Default.Phone,
                                contentDescription = stringResource(R.string.hist_call_back),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = stringResource(R.string.hist_btn_call),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = stringResource(R.string.common_delete),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (isScam && markedFalsePositive) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.hist_marked_safe),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (isScam) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    transcript.detectedScamTypes.forEach { type ->
                        SuggestionChip(
                            onClick = {},
                            label = {
                                Text(
                                    text = scamTypeLabel(type),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            val bodyText = when {
                transcript.direction == CallDirection.MISSED && transcript.text.isEmpty() ->
                    stringResource(R.string.hist_not_answered)
                transcript.direction == CallDirection.DECLINED && transcript.text.isEmpty() ->
                    stringResource(R.string.hist_you_declined)
                expanded -> transcript.text
                else -> transcript.text.take(120) + if (transcript.text.length > 120) "…" else ""
            }
            Text(
                text = bodyText,
                style = MaterialTheme.typography.bodySmall,
                color = if ((transcript.direction == CallDirection.MISSED || transcript.direction == CallDirection.DECLINED) && transcript.text.isEmpty())
                    MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified
            )

            if (transcript.text.length > 120) {
                Row(
                    modifier = Modifier.clickable { expanded = !expanded }.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (expanded) stringResource(R.string.hist_show_less) else stringResource(R.string.hist_show_more),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.KeyboardArrowUp
                                      else Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportScamDialog(
    initialPhoneNumber: String,
    onConfirm: (phoneNumber: String, scamType: ScamType) -> Unit,
    onDismiss: () -> Unit
) {
    var phoneNumber by remember { mutableStateOf(initialPhoneNumber) }
    var selectedScamType by remember { mutableStateOf(ScamType.UNKNOWN) }
    var expanded by remember { mutableStateOf(false) }

    val scamTypes = enumValues<ScamType>().toList()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hist_report_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = phoneNumber,
                    onValueChange = { phoneNumber = it },
                    label = { Text(stringResource(R.string.hist_phone_number)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = !expanded }
                ) {
                    OutlinedTextField(
                        value = stringResource(selectedScamType.labelRes()),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.hist_scam_type)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false }
                    ) {
                        scamTypes.forEach { scamType ->
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(scamType.labelRes()))
                                },
                                onClick = {
                                    selectedScamType = scamType
                                    expanded = false
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(phoneNumber, selectedScamType) },
                enabled = phoneNumber.isNotBlank()
            ) { Text(stringResource(R.string.hist_report)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

@Composable
private fun RecordingItem(file: File, onDelete: () -> Unit) {
    val ctx = LocalContext.current
    val dateFmt = remember { SimpleDateFormat("MMM d, yyyy  h:mm a", Locale.ENGLISH) }
    val sizeKb = file.length() / 1024
    val sizeText = if (sizeKb > 1024) "%.1f MB".format(sizeKb / 1024f) else "$sizeKb KB"
    var playing by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.hist_delete_recording)) },
            text = { Text(stringResource(R.string.hist_delete_file, file.name)) },
            confirmButton = {
                Button(
                    onClick = { showDeleteConfirm = false; player?.release(); player = null; onDelete() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    DisposableEffect(file.absolutePath) {
        onDispose { player?.release(); player = null }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = dateFmt.format(Date(file.lastModified())),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = sizeText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // Play/Stop
        IconButton(onClick = {
            if (playing) {
                player?.stop()
                player?.release()
                player = null
                playing = false
            } else {
                val mp = MediaPlayer()
                mp.setDataSource(file.absolutePath)
                mp.prepare()
                mp.setOnCompletionListener { playing = false; it.release(); player = null }
                mp.start()
                player = mp
                playing = true
            }
        }) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = if (playing) "Stop" else "Play",
                tint = if (playing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // Share
        IconButton(onClick = {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            ctx.startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "audio/wav"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, ctx.getString(R.string.hist_share_recording)
            ))
        }) {
            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.hist_share), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Delete
        IconButton(onClick = { showDeleteConfirm = true }) {
            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.common_delete), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
