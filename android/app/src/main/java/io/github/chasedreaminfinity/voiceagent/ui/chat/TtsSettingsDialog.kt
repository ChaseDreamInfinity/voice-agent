package io.github.chasedreaminfinity.voiceagent.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Icon
import io.github.chasedreaminfinity.voiceagent.voice.ElevenLabsModels
import io.github.chasedreaminfinity.voiceagent.voice.ElevenLabsVoices
import io.github.chasedreaminfinity.voiceagent.voice.RoutingTtsEngine

/**
 * Four-control settings dialog: backend toggle + ElevenLabs API key
 * (password-style with show/hide) + voice picker + ElevenLabs model
 * picker. Apply persists via [ChatViewModel.applyTtsSettings] which
 * writes SharedPreferences and triggers [RoutingTtsEngine.reload].
 *
 * Voice and model pickers are greyed out (and disabled) when System
 * TTS is the selected backend — both are ElevenLabs-specific. The API
 * key field is always editable so the user can paste a key before
 * switching to the cloud backend.
 */
@Composable
fun TtsSettingsDialog(
    initialBackend: String,
    initialVoiceId: String,
    initialModelId: String,
    initialApiKey: String,
    onApply: (backend: String, voiceId: String, modelId: String, apiKey: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var backend by remember { mutableStateOf(initialBackend) }
    var voiceId by remember { mutableStateOf(initialVoiceId) }
    var modelId by remember { mutableStateOf(initialModelId) }
    var apiKey by remember { mutableStateOf(initialApiKey) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("TTS settings") },
        text = {
            Column {
                Text("Backend", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                BackendOption(
                    label = "ElevenLabs (auto-fallback)",
                    selected = backend == RoutingTtsEngine.BACKEND_ELEVENLABS,
                    onSelect = { backend = RoutingTtsEngine.BACKEND_ELEVENLABS },
                )
                BackendOption(
                    label = "Android system TTS only",
                    selected = backend == RoutingTtsEngine.BACKEND_SYSTEM,
                    onSelect = { backend = RoutingTtsEngine.BACKEND_SYSTEM },
                )
                Spacer(Modifier.height(12.dp))
                Text("ElevenLabs API key", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                ApiKeyField(value = apiKey, onValueChange = { apiKey = it })
                Spacer(Modifier.height(12.dp))
                Text("Voice", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                VoicePicker(
                    voiceId = voiceId,
                    enabled = backend == RoutingTtsEngine.BACKEND_ELEVENLABS,
                    onPick = { voiceId = it },
                )
                Spacer(Modifier.height(12.dp))
                Text("Model", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                ModelPicker(
                    modelId = modelId,
                    enabled = backend == RoutingTtsEngine.BACKEND_ELEVENLABS,
                    onPick = { modelId = it },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(backend, voiceId, modelId, apiKey); onDismiss() }) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun BackendOption(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ApiKeyField(
    value: String,
    onValueChange: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        placeholder = { Text("sk_...") },
        visualTransformation = if (visible) VisualTransformation.None
        else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) Icons.Outlined.VisibilityOff
                    else Icons.Outlined.Visibility,
                    contentDescription = if (visible) "Hide key" else "Show key",
                )
            }
        },
    )
}

@Composable
private fun VoicePicker(
    voiceId: String,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val activeName = ElevenLabsVoices.displayNameFor(voiceId)
    Box {
        Surface(
            shape = RoundedCornerShape(8.dp),
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { expanded = true },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = activeName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            ElevenLabsVoices.PRESETS.forEach { v ->
                DropdownMenuItem(
                    text = { Text(v.displayName) },
                    onClick = {
                        expanded = false
                        onPick(v.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ModelPicker(
    modelId: String,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val activeName = ElevenLabsModels.displayNameFor(modelId)
    Box {
        Surface(
            shape = RoundedCornerShape(8.dp),
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { expanded = true },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = activeName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            ElevenLabsModels.PRESETS.forEach { m ->
                DropdownMenuItem(
                    text = { Text(m.displayName) },
                    onClick = {
                        expanded = false
                        onPick(m.id)
                    },
                )
            }
        }
    }
}
