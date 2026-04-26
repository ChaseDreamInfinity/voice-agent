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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.chasedreaminfinity.voiceagent.VoiceAgentApp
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
                Text(
                    "Voice Agent",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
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
                    .onSizeChanged { size ->
                        inputRegionHeight = with(density) { size.height.toDp() }
                    }
                    .windowInsetsPadding(
                        WindowInsets.ime.union(WindowInsets.navigationBars)
                    ),
            ) {
                ChatInput(state, vm)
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
    onSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Anchor content to TOP (not centered) so it stays in place when the available
    // height changes due to keyboard show/hide — `Arrangement.Center` would re-center
    // each frame as the column shrinks, making the content appear to shift up/down.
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
            error != null -> "Model load failed: $error"
            !modelReady && isLoading -> "Loading Gemma 4 E2B — first launch may take 60–90 s"
            else -> "Gemma 4 E2B · On-device"
        }
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = if (error != null) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.outline,
        )
        if (!modelReady && isLoading) {
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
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
// Model load panel
// ---------------------------------------------------------------------------

@Composable
private fun ModelLoadPanel(state: ChatUiState, vm: ChatViewModel, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(12.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
            }
            Column {
                Text(
                    "Voice Agent",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Powered by Gemma 4 E2B · On-device",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }

        HorizontalDivider()

        OutlinedTextField(
            value = state.modelPath,
            onValueChange = vm::updateModelPath,
            label = { Text("Model path on device") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !state.isLoading,
        )

        state.error?.let { err ->
            Text(
                err,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Button(
            onClick = vm::loadModel,
            enabled = !state.isLoading && state.modelPath.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            if (state.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.width(8.dp))
                Text("Loading model…")
            } else {
                Text("Load Model")
            }
        }

        if (state.isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                "Initializing GPU kernels — first launch may take 60–90 s",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    "adb push ${Models.current.fileName}\n" +
                        "  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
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

    val displayText = if (state.isRecording) state.partialTranscript else text
    val placeholder = if (state.isRecording) "Listening…" else "Message…"
    val inputEnabled = modelActive && !state.isRecording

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
                        onValueChange = { if (!state.isRecording) text = it },
                        enabled = inputEnabled,
                        readOnly = state.isRecording,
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
                    state.isRecording -> FilledIconButton(
                        onClick = vm::stopRecording,
                        modifier = Modifier.size(40.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error
                                .copy(alpha = micPulse),
                        ),
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = "Stop recording")
                    }
                    text.isNotBlank() -> FilledIconButton(
                        onClick = ::send,
                        enabled = modelActive,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send")
                    }
                    else -> FilledIconButton(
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
            }
    }
}
