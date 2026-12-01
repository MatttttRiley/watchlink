package com.philbert.watchlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.philbert.watchlink.notify.BridgeUiState
import com.philbert.watchlink.notify.Phase

@Composable
fun MainScreen(
    state: BridgeUiState,
    onSendTest: () -> Unit,
    onLink: () -> Unit,
    onNotificationAccess: () -> Unit,
    onFindWatch: () -> Unit,
    onRetry: () -> Unit,
    onUnlink: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("WatchLink", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
        Text(
            "Notifications from this phone, on a watch that stays paired to its iPhone.",
            style = MaterialTheme.typography.bodyMedium,
            color = Ink.copy(alpha = 0.75f),
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = CardWhite),
            shape = RoundedCornerShape(18.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(phaseLabel(state.phase), style = MaterialTheme.typography.titleMedium, color = MossDark)
                Text(
                    state.watchName ?: "No watch linked",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Medium,
                )
                state.watchId?.let {
                    Text("Watch id $it", style = MaterialTheme.typography.bodySmall, color = Ink.copy(alpha = 0.6f))
                }
                state.fingerprint?.let {
                    Text("Check code $it", style = MaterialTheme.typography.bodyMedium)
                }
                Text(state.detail, style = MaterialTheme.typography.bodyMedium)
                if (state.queued > 0) {
                    Text("${state.queued} waiting to send", style = MaterialTheme.typography.bodySmall)
                }
                state.lastSend?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Ink.copy(alpha = 0.7f))
                }
            }
        }
        Button(onClick = onSendTest, modifier = Modifier.fillMaxWidth()) {
            Text("Send test notification")
        }
        OutlinedButton(onClick = onLink, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.watchId == null) "Link a watch" else "Link again")
        }
        if (!state.notificationAccess) {
            OutlinedButton(onClick = onNotificationAccess, modifier = Modifier.fillMaxWidth()) {
                Text("Allow notification access")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onFindWatch, enabled = state.phase == Phase.READY) {
                Text("Ring the watch")
            }
            TextButton(onClick = onRetry, enabled = state.phase != Phase.UNLINKED) {
                Text("Retry")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onUnlink, enabled = state.watchId != null) {
                Text("Unlink")
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Call audio, SMS sending, and Health Connect are not in this build.",
            style = MaterialTheme.typography.bodySmall,
            color = Ink.copy(alpha = 0.6f),
        )
    }
}

private fun phaseLabel(phase: Phase): String = when (phase) {
    Phase.UNLINKED -> "Not linked"
    Phase.SCANNING -> "Scanning"
    Phase.CONNECTING -> "Connecting"
    Phase.DISCOVERING -> "Connecting"
    Phase.HANDSHAKING -> "Checking the link"
    Phase.BONDING -> "Bonding"
    Phase.READY -> "Connected"
    Phase.RECONNECTING -> "Reconnecting"
    Phase.AUTH_FAILED -> "Link rejected"
}
