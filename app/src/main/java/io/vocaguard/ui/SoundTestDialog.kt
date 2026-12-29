package io.vocaguard.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.vocaguard.R
import io.vocaguard.service.VocaGuardSipManager
import io.vocaguard.service.VocaGuardSipManager.SoundTestError
import io.vocaguard.service.VocaGuardSipManager.SoundTestResult
import io.vocaguard.service.VocaGuardSipManager.SoundTestRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.vocaguard.service.VocaGuardSipManager.SoundTestStage

/**
 * "Test my sound" (2026-12-28): a 12-second echo call to the server. The user
 * speaks and hears themselves back through the same path a real call uses, so a
 * phone whose voice doesn't reach callers (user …9497, Galaxy S26+) is caught
 * before a real caller is. Used from Settings and from the last setup screen.
 */
@Composable
fun SoundTestDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state by VocaGuardSipManager.soundTest.collectAsState()
    val micDb by VocaGuardSipManager.liveMicDb.collectAsState()
    val scope = rememberCoroutineScope()
    var micDenied by remember { mutableStateOf(false) }
    // "Nearby devices" asked at most once per dialog before a test; after that the
    // CAR_NOT_USED result offers it again (2026-12-29).
    var btAsked by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) VocaGuardSipManager.startSoundTest() else micDenied = true
    }

    fun startWithMic() {
        micDenied = false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) VocaGuardSipManager.startSoundTest()
        else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun openAppSettings() {
        try {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", context.packageName, null))
            )
        } catch (_: Exception) { }
    }

    // Car / Bluetooth headset: the call can play there only with "Nearby devices".
    // Granted → let Linphone list the car, then (re)start the test.
    var btFromResult by remember { mutableStateOf(false) }
    val btLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        android.util.Log.i("SoundTestDialog", "Nearby devices: granted=$granted")
        if (granted) {
            VocaGuardSipManager.onBluetoothPermissionGranted()
            scope.launch { delay(700); startWithMic() }
        } else if (btFromResult) {
            // Refused for good earlier: Android shows nothing, only the settings page can allow it.
            val act = context as? android.app.Activity
            if (act == null || !act.shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                openAppSettings()
            }
        } else startWithMic()
    }

    fun start() {
        if (!btAsked && !VocaGuardSipManager.hasBluetoothPermission(context) &&
            VocaGuardSipManager.bluetoothHeadsetConnected(context)
        ) {
            btAsked = true
            btFromResult = false
            btLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else startWithMic()
    }

    fun allowCar() {
        btFromResult = true
        btLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    // Open on the intro (not a previous result); closing the dialog (or leaving
    // the screen) ends the test call.
    DisposableEffect(Unit) {
        VocaGuardSipManager.stopSoundTest()
        onDispose { VocaGuardSipManager.stopSoundTest() }
    }

    val close = {
        VocaGuardSipManager.stopSoundTest()
        onDismiss()
    }
    val running = state.stage == SoundTestStage.CONNECTING || state.stage == SoundTestStage.LISTENING

    AlertDialog(
        onDismissRequest = { if (!running) close() },
        icon = {
            when {
                state.stage == SoundTestStage.DONE && state.result == SoundTestResult.OK ->
                    Icon(Icons.Default.CheckCircle, null, tint = Color(0xFF2E7D32), modifier = Modifier.size(40.dp))
                state.stage == SoundTestStage.DONE || state.stage == SoundTestStage.FAILED || micDenied ->
                    Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(40.dp))
                else -> Icon(Icons.Default.Mic, null, modifier = Modifier.size(40.dp))
            }
        },
        title = {
            Text(
                text = when {
                    state.stage == SoundTestStage.DONE -> when (state.result) {
                        SoundTestResult.OK -> stringResource(R.string.sound_test_ok_title)
                        SoundTestResult.NO_ECHO -> stringResource(R.string.sound_test_noecho_title)
                        SoundTestResult.CAR_NOT_USED -> stringResource(R.string.sound_test_car_title)
                        else -> stringResource(R.string.sound_test_nomic_title)
                    }
                    else -> stringResource(R.string.sound_test_title)
                },
                textAlign = TextAlign.Center
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when {
                    micDenied -> Text(stringResource(R.string.sound_test_mic_needed))
                    state.stage == SoundTestStage.IDLE -> Text(stringResource(R.string.sound_test_intro))
                    state.stage == SoundTestStage.CONNECTING -> {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.sound_test_connecting))
                    }
                    state.stage == SoundTestStage.LISTENING -> {
                        Text(
                            stringResource(R.string.sound_test_speak),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        // Live mic level: -70 dB (silence) … -10 dB (loud speech).
                        LinearProgressIndicator(
                            progress = { ((micDb + 70f) / 60f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(10.dp)
                        )
                        Text(stringResource(R.string.sound_test_seconds, state.secondsLeft))
                        // Where it plays: there is no speaker button, users looked for one.
                        state.route?.let { r ->
                            Text(
                                stringResource(when (r) {
                                    SoundTestRoute.SPEAKER -> R.string.sound_test_on_speaker
                                    SoundTestRoute.HEADSET -> R.string.sound_test_on_headset
                                    SoundTestRoute.EARPIECE -> R.string.sound_test_on_earpiece
                                }),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    state.stage == SoundTestStage.DONE -> Text(
                        when (state.result) {
                            SoundTestResult.OK -> stringResource(R.string.sound_test_ok_body)
                            SoundTestResult.NO_ECHO -> stringResource(R.string.sound_test_noecho_body)
                            SoundTestResult.CAR_NOT_USED -> stringResource(R.string.sound_test_car_body)
                            else -> stringResource(R.string.sound_test_nomic_body)
                        }
                    )
                    state.stage == SoundTestStage.FAILED -> Text(
                        when (state.error) {
                            SoundTestError.BUSY -> stringResource(R.string.sound_test_err_busy)
                            SoundTestError.NOT_REGISTERED -> stringResource(R.string.sound_test_err_setup)
                            else -> stringResource(R.string.sound_test_err_connect)
                        }
                    )
                }
            }
        },
        confirmButton = {
            when {
                running -> {}
                state.stage == SoundTestStage.IDLE && !micDenied ->
                    TextButton(onClick = { start() }) { Text(stringResource(R.string.sound_test_start)) }
                state.stage == SoundTestStage.DONE && state.result == SoundTestResult.OK ->
                    TextButton(onClick = close) { Text(stringResource(R.string.common_done)) }
                state.stage == SoundTestStage.DONE && state.result == SoundTestResult.CAR_NOT_USED &&
                    !VocaGuardSipManager.hasBluetoothPermission(context) ->
                    TextButton(onClick = { allowCar() }) { Text(stringResource(R.string.sound_test_allow)) }
                else ->
                    TextButton(onClick = { start() }) { Text(stringResource(R.string.sound_test_again)) }
            }
        },
        dismissButton = {
            when {
                running -> TextButton(onClick = close) { Text(stringResource(R.string.common_cancel)) }
                state.stage == SoundTestStage.DONE && state.result == SoundTestResult.OK -> {}
                else -> TextButton(onClick = close) {
                    Text(stringResource(if (state.stage == SoundTestStage.IDLE) R.string.common_cancel else R.string.common_done))
                }
            }
        }
    )
}
