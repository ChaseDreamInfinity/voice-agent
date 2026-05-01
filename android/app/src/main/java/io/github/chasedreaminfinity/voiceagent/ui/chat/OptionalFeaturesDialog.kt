package io.github.chasedreaminfinity.voiceagent.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Lists optional model files the user can install in-app:
 *  - **Smart-turn classifier** (~8.7 MB) — semantic backchannel
 *    filtering during voice-conversation mode. Without it, mid-TTS
 *    barge-in still works via the 2 s sustained-voicing fast-path,
 *    but short utterances during the assistant's reply are dropped.
 *  - **Sentence encoder** (~487 MB) — semantic top-k retrieval over
 *    the memory store. Without it, recall falls back to recency.
 *
 * The Kokoro on-device English voice is intentionally NOT here: it's
 * feature-flagged off (`RoutingTtsEngine.KOKORO_ENABLED = false`) and
 * the routing layer skips it entirely. Add it here if/when the flag
 * flips on.
 *
 * Each row shows installed status + size + a Download/Re-download
 * button. The shared `activeDownload` panel below the rows shows
 * progress for whichever download is currently running. Only one
 * download runs at a time (enforced by the ChatViewModel — calling
 * the next `downloadX()` cancels any in-flight job).
 */
@Composable
fun OptionalFeaturesDialog(
    smartTurnInstalled: Boolean,
    encoderInstalled: Boolean,
    activeDownload: ActiveDownload?,
    isOnMeteredNetwork: Boolean,
    onDownloadSmartTurn: () -> Unit,
    onDownloadEncoder: () -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Optional features") },
        text = {
            Column {
                FeatureRow(
                    title = "Smart-turn classifier",
                    description = "Filters backchannels (\"yeah\", \"uh-huh\") from real interrupts during voice-conversation mode.",
                    sizeLabel = "8.7 MB",
                    installed = smartTurnInstalled,
                    busy = activeDownload != null,
                    onDownload = onDownloadSmartTurn,
                )
                Spacer(Modifier.height(12.dp))
                FeatureRow(
                    title = "Sentence encoder",
                    description = "Enables semantic top-k retrieval over the memory store. Without it, recall falls back to recency.",
                    sizeLabel = "487 MB",
                    installed = encoderInstalled,
                    busy = activeDownload != null,
                    onDownload = onDownloadEncoder,
                )
                if (activeDownload != null) {
                    Spacer(Modifier.height(16.dp))
                    DialogDownloadPanel(
                        download = activeDownload,
                        onCancel = onCancelDownload,
                    )
                }
                if (isOnMeteredNetwork && activeDownload == null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Cellular network — downloads will count against your data plan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun FeatureRow(
    title: String,
    description: String,
    sizeLabel: String,
    installed: Boolean,
    busy: Boolean,
    onDownload: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(8.dp))
            val statusText = if (installed) "installed" else sizeLabel
            val statusColor = if (installed) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outline
            Text(
                "· $statusText",
                style = MaterialTheme.typography.bodySmall,
                color = statusColor,
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Spacer(Modifier.height(6.dp))
        Button(
            onClick = onDownload,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (installed) "Re-download" else "Download")
        }
    }
}

@Composable
private fun DialogDownloadPanel(
    download: ActiveDownload,
    onCancel: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (download.errorMessage != null) {
            Text(
                "${download.label} failed: ${download.errorMessage}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            return@Column
        }
        Text(
            "Downloading ${download.label}",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(4.dp))
        val total = download.totalBytes
        if (total != null && total > 0) {
            LinearProgressIndicator(
                progress = { (download.bytesRead.toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val pct = if (total != null && total > 0) {
                "${download.bytesRead * 100 / total}%"
            } else {
                "${download.bytesRead / 1024} KB"
            }
            Text(
                pct,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}
