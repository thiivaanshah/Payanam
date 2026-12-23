/*
 * SPDX-License-Identifier: AGPL-3.0-only
 *
 * Fork-only: the "Cave sync" settings card (docs/sync/DESIGN.md). Shared by Android and desktop.
 * shortcut: English-only labels, not in UiStrings; move them there if this ever goes upstream.
 */
package io.payanam.core.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.payanam.presentation.sync.CaveSync
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsCaveSyncCard(expanded: Boolean, onToggleExpanded: () -> Unit) {
    SettingsCard(title = "Cave sync", icon = Icons.Default.Sync, expanded = expanded, onToggleExpanded = onToggleExpanded) {
        SettingsCaveSyncSection()
    }
}

@Composable
fun SettingsCaveSyncSection() {
    val state by CaveSync.state.collectAsState()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val status = state.status
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "End-to-end encrypted sync through your own server. The server only stores ciphertext.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when {
            !state.available -> Text("Unlock the database to set up sync.", style = MaterialTheme.typography.bodyMedium)
            status?.configured == true -> {
                Text("Connected to ${status.url}", style = MaterialTheme.typography.bodyMedium)
                val last = status.lastSyncAt?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "never"
                Text(
                    "Last sync: $last · pending ${status.pending}" +
                        if (status.parked > 0) " · ${status.parked} in conflict" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                (state.message ?: status.lastError)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { scope.launch { CaveSync.syncNow() } }, enabled = !state.busy) {
                        Text(if (state.busy) "Syncing…" else "Sync now")
                    }
                    OutlinedButton(onClick = { scope.launch { CaveSync.disconnect() } }, enabled = !state.busy) {
                        Text("Disconnect")
                    }
                }
            }
            else -> ConnectForm(busy = state.busy, error = error) { url, token, pass ->
                scope.launch {
                    error = null
                    runCatching { CaveSync.connect(url, token, pass) }
                        .onFailure { error = it.message ?: it::class.simpleName }
                }
            }
        }
    }
}

@Composable
private fun ConnectForm(busy: Boolean, error: String?, onConnect: (String, String, String) -> Unit) {
    var url by remember { mutableStateOf("https://") }
    var token by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = url, onValueChange = { url = it }, label = { Text("Server URL") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = token, onValueChange = { token = it }, label = { Text("Server token") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = pass, onValueChange = { pass = it }, label = { Text("Sync passphrase (same on every device)") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Button(
            onClick = { onConnect(url, token, pass) },
            enabled = !busy && url.length > 8 && token.isNotBlank() && pass.length >= 8,
        ) { Text(if (busy) "Connecting…" else "Connect") }
    }
}
