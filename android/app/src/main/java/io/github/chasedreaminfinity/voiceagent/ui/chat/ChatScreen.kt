package io.github.chasedreaminfinity.voiceagent.ui.chat

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.camera.view.PreviewView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.chasedreaminfinity.voiceagent.VoiceAgentApp
import io.github.chasedreaminfinity.voiceagent.engine.ModelProfile
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.model.Message

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as VoiceAgentApp
    val vm: ChatViewModel = viewModel(factory = ChatViewModel.factory(app))
    val state by vm.state.collectAsState()
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) listState.animateScrollToItem(0)
    }

    // Suppress the system screen-off timeout while voice-conversation mode is
    // active OR a model download is in progress. Without this the screen
    // sleeps and Android's power-saving cuts the mic / suspends the network
    // stack. View.setKeepScreenOn flips the window's FLAG_KEEP_SCREEN_ON;
    // effect is scoped to this composable + cleared on dispose so text-only
    // sessions keep their normal timeout behavior.
    val view = LocalView.current
    val keepOn = state.voiceModeActive || state.activeDownload != null
    DisposableEffect(keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }

    // Top bar — flat Surface (no elevation/shadow), single hairline below.
    // Hardcoded height (110.dp = status + bar) so Samsung's IME animation
    // can't shrink the status-bar inset and shift everything below.
    Column(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(110.dp)
                .background(MaterialTheme.colorScheme.surface),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 50.dp, start = 20.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                ModelPicker(
                    activeModel = state.activeModel,
                    available = state.availableModels,
                    enabled = !state.isLoading,
                    onPick = vm::switchModel,
                    modifier = Modifier.weight(1f),
                )
                // Generic audio-settings affordance — neutral across
                // backends because the dialog lets the user pick which
                // TTS engine to use. Always shown.
                var showTtsDialog by remember { mutableStateOf(false) }
                IconButton(onClick = { showTtsDialog = true }) {
                    Icon(
                        Icons.Outlined.Tune,
                        contentDescription = "TTS settings",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (showTtsDialog) {
                    TtsSettingsDialog(
                        initialBackend = vm.currentTtsBackend(),
                        initialVoiceId = vm.currentVoiceId(),
                        initialModelId = vm.currentModelId(),
                        initialApiKey = vm.currentApiKey(),
                        onApply = vm::applyTtsSettings,
                        onDismiss = { showTtsDialog = false },
                    )
                }
                // Optional-features dialog — smart-turn / encoder
                // downloads. Distinct from the TTS settings dialog
                // because the two domains are unrelated.
                var showFeaturesDialog by remember { mutableStateOf(false) }
                IconButton(onClick = { showFeaturesDialog = true }) {
                    Icon(
                        Icons.Outlined.CloudDownload,
                        contentDescription = "Optional features",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (showFeaturesDialog) {
                    OptionalFeaturesDialog(
                        smartTurnInstalled = vm.smartTurnInstalled(),
                        encoderInstalled = vm.encoderInstalled(),
                        activeDownload = state.activeDownload,
                        isOnMeteredNetwork = vm.isOnMeteredNetwork(),
                        onDownloadSmartTurn = vm::downloadSmartTurn,
                        onDownloadEncoder = vm::downloadEncoder,
                        onCancelDownload = vm::cancelDownload,
                        onDismiss = { showFeaturesDialog = false },
                    )
                }
                if (state.modelReady && state.messages.isNotEmpty()) {
                    IconButton(onClick = vm::clearMessages) {
                        Icon(
                            Icons.Outlined.Add,
                            contentDescription = "New chat",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        // Hairline separator under the top bar.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        // Stack messages and input as a Box so the input can be a bottom overlay
        // that lifts with the IME WITHOUT resizing the conversation pane. This
        // is the entire point: only the input row moves above the keyboard, the
        // message list stays put.
        val density = LocalDensity.current
        var inputRegionHeight by remember { mutableStateOf(0.dp) }
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                state.messages.isEmpty() -> EmptyState(
                    modelReady = state.modelReady,
                    isLoading = state.isLoading,
                    error = state.error,
                    activeDownload = state.activeDownload,
                    activeModel = state.activeModel,
                    isOnMeteredNetwork = vm::isOnMeteredNetwork,
                    onDownload = vm::downloadActiveModel,
                    onCancelDownload = vm::cancelDownload,
                    onSuggestion = vm::sendMessage,
                )
                else -> MessageList(
                    state = state,
                    listState = listState,
                    bottomReserve = inputRegionHeight,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    // onSizeChanged must come BEFORE windowInsetsPadding in the chain
                    // so it measures the OUTER node (bar + nav-bar / IME insets). If
                    // it came after, it would only see the bar's intrinsic content
                    // size and the LazyColumn would under-pad.
                    //
                    // Camera preview (when active) is part of this region too —
                    // putting it inside the measured node makes the LazyColumn's
                    // bottomReserve grow automatically so messages aren't clipped.
                    .onSizeChanged { size ->
                        inputRegionHeight = with(density) { size.height.toDp() }
                    }
                    .windowInsetsPadding(
                        WindowInsets.ime.union(WindowInsets.navigationBars)
                    ),
            ) {
                Column {
                    if (state.cameraActive) CameraPreviewBlock(vm, isFront = state.cameraIsFront)
                    ChatInput(state, vm)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Header model picker — ChatGPT/Claude-style: tap the title to switch models
// ---------------------------------------------------------------------------

@Composable
private fun ModelPicker(
    activeModel: ModelProfile,
    available: List<ModelProfile>,
    enabled: Boolean,
    onPick: (ModelProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clickable(enabled = enabled) { expanded = true }
                .padding(vertical = 4.dp),
        ) {
            Text(
                text = activeModel.displayName,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Icon(
                Icons.Filled.ArrowDropDown,
                contentDescription = "Switch model",
                tint = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                modifier = Modifier.size(28.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            available.forEach { profile ->
                val isActive = profile.fileName == activeModel.fileName
                DropdownMenuItem(
                    text = { Text(profile.displayName) },
                    onClick = {
                        expanded = false
                        if (!isActive) onPick(profile)
                    },
                    trailingIcon = if (isActive) {
                        {
                            Icon(
                                Icons.Outlined.Check,
                                contentDescription = "Active model",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else null,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Empty / welcome state
// ---------------------------------------------------------------------------

@Composable
private fun EmptyState(
    modelReady: Boolean,
    isLoading: Boolean,
    error: String?,
    activeDownload: ActiveDownload?,
    activeModel: ModelProfile,
    isOnMeteredNetwork: () -> Boolean,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // "Model file not found" is the recoverable error the in-app
    // downloader handles. Any other error keeps the original red-text
    // path. Loose substring match is sufficient — the message comes
    // from ChatViewModel.loadModel() and is stable.
    val isMissingModel = error?.contains("not found", ignoreCase = true) == true &&
        activeModel.downloadUrl != null
    val downloading = activeDownload != null && activeDownload.errorMessage == null
    val downloadFailed = activeDownload?.errorMessage != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp)
            .padding(top = 80.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(
            modifier = Modifier
                .size(80.dp)
                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Outlined.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            "How can I help?",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        val subtitle = when {
            downloading && activeDownload != null -> {
                val total = activeDownload.totalBytes
                val read = activeDownload.bytesRead
                val pct = if (total != null && total > 0) " · ${(read * 100 / total)}%" else ""
                "Downloading ${activeDownload.label}$pct"
            }
            downloadFailed && activeDownload != null ->
                "Download failed: ${activeDownload.errorMessage}"
            isMissingModel -> "${activeModel.displayName} not installed"
            error != null -> "Model load failed: $error"
            !modelReady && isLoading -> "Loading ${Models.current.displayName}"
            else -> "${Models.current.displayName} · On-device"
        }
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = if (downloadFailed || (error != null && !isMissingModel))
                MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.outline,
        )
        if (!modelReady && isLoading && !downloading && !isMissingModel) {
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
            )
        }
        if (downloading && activeDownload != null) {
            Spacer(Modifier.height(12.dp))
            DownloadProgressPanel(
                bytesRead = activeDownload.bytesRead,
                totalBytes = activeDownload.totalBytes,
                onCancel = onCancelDownload,
            )
        } else if (isMissingModel || downloadFailed) {
            Spacer(Modifier.height(16.dp))
            DownloadCallToAction(
                profile = activeModel,
                isMetered = isOnMeteredNetwork(),
                isRetry = downloadFailed,
                onDownload = onDownload,
            )
        }
        Spacer(Modifier.height(32.dp))
        listOf(
            "What time is it right now?",
            "Tell me a quick fun fact",
            "Calculate 15% tip on \$47",
        ).forEach { suggestion ->
            SuggestionChip(
                onClick = { onSuggestion(suggestion) },
                label = { Text(suggestion) },
                enabled = modelReady,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun DownloadCallToAction(
    profile: ModelProfile,
    isMetered: Boolean,
    isRetry: Boolean,
    onDownload: () -> Unit,
) {
    val sizeLabel = profile.approximateBytes
        .takeIf { it > 0 }
        ?.let { humanReadableBytes(it) }
        ?: ""
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
            val verb = if (isRetry) "Retry download" else "Download"
            val tail = if (sizeLabel.isNotEmpty()) " ($sizeLabel)" else ""
            Text("$verb ${profile.displayName}$tail")
        }
        if (isMetered) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Cellular network detected — this will count against your data plan.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
    }
}

@Composable
private fun DownloadProgressPanel(
    bytesRead: Long,
    totalBytes: Long?,
    onCancel: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (totalBytes != null && totalBytes > 0) {
            LinearProgressIndicator(
                progress = { (bytesRead.toFloat() / totalBytes).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(6.dp))
        val label = if (totalBytes != null && totalBytes > 0) {
            "${humanReadableBytes(bytesRead)} of ${humanReadableBytes(totalBytes)}"
        } else {
            humanReadableBytes(bytesRead)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Download continues if you switch apps. If the process is killed, retry to resume from where it left off.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

private fun humanReadableBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = bytes.toDouble() / 1024.0
    var unitIdx = 0
    while (v >= 1024.0 && unitIdx < units.lastIndex) {
        v /= 1024.0
        unitIdx++
    }
    return if (v >= 100.0) "%.0f %s".format(v, units[unitIdx])
    else "%.1f %s".format(v, units[unitIdx])
}

// ---------------------------------------------------------------------------
// Message list
// ---------------------------------------------------------------------------

@Composable
private fun MessageList(
    state: ChatUiState,
    listState: LazyListState,
    bottomReserve: Dp,
    modifier: Modifier = Modifier,
) {
    val isStreaming = state.isLoading && state.modelReady
    // bottomReserve is the measured height of the floating input region, which
    // already includes the navigation-bar / IME insets. With reverseLayout=true,
    // growing the bottom contentPadding pushes the newest message up — so the
    // latest message always sits just above the input bar, whether the keyboard
    // is open or closed.
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 12.dp, end = 12.dp, top = 8.dp,
            bottom = bottomReserve + 8.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        reverseLayout = true,
    ) {
        val reversed = state.messages.asReversed()
        items(reversed, key = { it.id }) { msg ->
            val isLatest = msg === reversed.first()
            MessageBubble(
                message = msg,
                showCursor = isLatest && msg.role == Message.Role.ASSISTANT && isStreaming,
            )
        }
    }
}

@Composable
private fun MessageBubble(message: Message, showCursor: Boolean) {
    val isUser = message.role == Message.Role.USER

    val cursorAlpha by rememberInfiniteTransition(label = "cursor").animateFloat(
        initialValue = 1f, targetValue = 0f,
        animationSpec = infiniteRepeatable(
            tween(800, easing = LinearEasing), RepeatMode.Reverse,
        ),
        label = "alpha",
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (!isUser) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.width(8.dp))
        }

        // Symmetric corners (no asymmetric tail) — calmer, more uniform than the
        // typical chat-bubble silhouette. Both user and assistant use soft warm
        // tones with low contrast against the cream background.
        val bubbleColor = if (isUser) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant
        val textColor = if (isUser) MaterialTheme.colorScheme.onSecondaryContainer
        else MaterialTheme.colorScheme.onSurfaceVariant
        Box(
            modifier = Modifier
                .widthIn(max = 288.dp)
                .background(bubbleColor, RoundedCornerShape(18.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            when {
                // Before the first token arrives: show animated thinking dots
                showCursor && message.text.isEmpty() -> ThinkingDots()
                // Streaming: text + blinking cursor
                showCursor -> Row {
                    Text(
                        text = message.text,
                        color = textColor,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "▌",
                        color = MaterialTheme.colorScheme.primary.copy(alpha = cursorAlpha),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                // Final / user message
                else -> Text(
                    text = message.text,
                    color = textColor,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (isUser) Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun ThinkingDots() {
    val transition = rememberInfiniteTransition(label = "dots")
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp),
    ) {
        repeat(3) { i ->
            val alpha by transition.animateFloat(
                initialValue = 0.25f, targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(700, delayMillis = i * 220, easing = FastOutSlowInEasing),
                    RepeatMode.Reverse,
                ),
                label = "dot$i",
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .alpha(alpha)
                    .background(MaterialTheme.colorScheme.outline, CircleShape),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Input bar
// ---------------------------------------------------------------------------

@Composable
private fun ChatInput(state: ChatUiState, vm: ChatViewModel) {
    var text by remember { mutableStateOf("") }

    fun send() {
        val t = text.trim()
        if (t.isNotEmpty()) { vm.sendMessage(t); text = "" }
    }

    val modelActive = state.modelReady && !state.isLoading
    val micPulse by rememberInfiniteTransition(label = "mic").animateFloat(
        initialValue = 0.55f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(650, easing = FastOutSlowInEasing), RepeatMode.Reverse,
        ),
        label = "pulse",
    )

    val voiceMode = state.voiceModeActive
    val displayText = if (state.isRecording) state.partialTranscript else text
    val placeholder = when {
        voiceMode -> "Voice mode active"
        state.isRecording -> "Listening…"
        else -> "Message…"
    }
    val inputEnabled = modelActive && !state.isRecording && !voiceMode

    // Flat surface with a single hairline along the top — no shadow / no elevation.
    Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        if (state.isLoading && state.modelReady) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
        }
        if (voiceMode) {
            VoicePhasePill(state.voicePhase)
        }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // BasicTextField inside a custom pill avoids the M3 TextField's
                // ~56.dp min-height (reserved for a floating-label slot we don't use).
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .background(
                            color = if (inputEnabled) MaterialTheme.colorScheme.surfaceVariant
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(20.dp),
                        )
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (displayText.isEmpty()) {
                        Text(
                            placeholder,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                .copy(alpha = 0.6f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    BasicTextField(
                        value = displayText,
                        onValueChange = { if (!state.isRecording && !voiceMode) text = it },
                        enabled = inputEnabled,
                        readOnly = state.isRecording || voiceMode,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.width(8.dp))
                when {
                    state.isRecording && !voiceMode -> FilledIconButton(
                        onClick = vm::stopRecording,
                        modifier = Modifier.size(40.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error
                                .copy(alpha = micPulse),
                        ),
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = "Stop recording")
                    }
                    text.isNotBlank() && !voiceMode -> FilledIconButton(
                        onClick = ::send,
                        enabled = modelActive,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send")
                    }
                    !voiceMode -> FilledIconButton(
                        onClick = vm::startRecording,
                        enabled = modelActive,
                        modifier = Modifier.size(40.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        Icon(Icons.Outlined.Mic, contentDescription = "Voice input")
                    }
                }
                Spacer(Modifier.width(8.dp))
                if (voiceMode) {
                    // Camera toggle is voice-mode-only: vision answers a
                    // spoken question about the view, so it's meaningless
                    // outside the audio path.
                    FilledIconButton(
                        onClick = vm::toggleCamera,
                        modifier = Modifier.size(40.dp),
                        colors = if (state.cameraActive) IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) else IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        Icon(
                            Icons.Outlined.PhotoCamera,
                            contentDescription = if (state.cameraActive) "Turn off camera"
                            else "Turn on camera",
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledIconButton(
                        onClick = vm::exitVoiceMode,
                        modifier = Modifier.size(40.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Exit voice mode")
                    }
                } else {
                    FilledIconButton(
                        onClick = vm::enterVoiceMode,
                        enabled = modelActive,
                        modifier = Modifier.size(40.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    ) {
                        Icon(
                            Icons.Outlined.RecordVoiceOver,
                            contentDescription = "Start voice conversation",
                        )
                    }
                }
            }
    }
}

// ---------------------------------------------------------------------------
// Vision channel preview — shown above the input bar inside the measured
// input region, so the LazyColumn's bottomReserve grows automatically and
// messages are never clipped behind the preview.
// ---------------------------------------------------------------------------

@Composable
private fun CameraPreviewBlock(vm: ChatViewModel, isFront: Boolean) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    DisposableEffect(Unit) {
        vm.cameraEngine().attach(lifecycleOwner, previewView) { msg -> vm.onCameraError(msg) }
        // Use the null-safe variant so a config-change race that cleared the
        // ViewModel before onDispose runs doesn't lazily construct a fresh
        // CameraEngine just to call detach() on it.
        onDispose { vm.detachCameraIfBound() }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )
        // Flip-camera button overlaid on the preview's top-right. Stays inside
        // the preview rectangle so it doesn't compete with the input bar's
        // existing controls. Tinted by the active camera so the user can tell
        // at a glance which way they're pointing.
        FilledIconButton(
            onClick = vm::flipCamera,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .size(36.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Icon(
                Icons.Outlined.Cameraswitch,
                contentDescription = if (isFront) "Switch to back camera" else "Switch to front camera",
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun VoicePhasePill(phase: VoicePhase) {
    val (label, color) = when (phase) {
        VoicePhase.LISTENING -> "Listening…" to MaterialTheme.colorScheme.primary
        VoicePhase.THINKING -> "Thinking…" to MaterialTheme.colorScheme.outline
        VoicePhase.SPEAKING -> "Speaking…" to MaterialTheme.colorScheme.tertiary
        VoicePhase.IDLE -> return
    }
    val pulse by rememberInfiniteTransition(label = "phasePulse").animateFloat(
        initialValue = 0.4f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse,
        ),
        label = "alpha",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .alpha(pulse)
                .background(color, CircleShape),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            color = color,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}
