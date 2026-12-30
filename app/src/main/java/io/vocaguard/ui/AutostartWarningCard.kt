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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.vocaguard.R
import io.vocaguard.service.ServerDetectionManager

/**
 * Home-screen warning (2026-12-30) for Xiaomi / Redmi / POCO phones whose Autostart is
 * off: calls won't ring once the app is closed (see [XiaomiAutostart]). Covers users who
 * finished setup before setup asked for it. Gone once Autostart is on.
 */
@Composable
fun AutostartWarningCard(modifier: Modifier = Modifier) {
    if (!XiaomiAutostart.isXiaomi) return
    val context = LocalContext.current
    var ok by remember { mutableStateOf(XiaomiAutostart.isOk(context)) }
    var opened by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (opened) { XiaomiAutostart.onReturnedFromSettings(context); opened = false }
                ok = XiaomiAutostart.isOk(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    if (ok || !ServerDetectionManager.isRegistered()) return

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3CD))
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFB26A00))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_autostart_title),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    color = Color(0xFF5C3B00))
            }
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.home_autostart_body),
                style = MaterialTheme.typography.bodyMedium, color = Color(0xFF5C3B00))
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { opened = XiaomiAutostart.open(context) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.home_autostart_button)) }
        }
    }
}
