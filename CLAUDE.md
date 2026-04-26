# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repo Layout

Multi-platform monorepo. Today only `android/` exists; `ios/` and `shared/` are placeholders for the deferred iOS port and any cross-platform assets (model card, prompt templates, tool schemas).

```
voice-agent/
  android/      # Kotlin / Jetpack Compose app — the only active module
  ios/          # (future) Swift port
  shared/       # (future) cross-platform assets
  CLAUDE.md
  README.md     # (later)
```

All paths in this file are relative to the repo root unless noted. All Gradle commands run from `android/`.

## Build & Run Commands

There is no `gradlew` script in the repo. Use Gradle 8.13 directly, from `android/`:

```bash
cd android

# Assemble debug APK
~/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle :app:assembleDebug

# Install on connected device
~/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle :app:installDebug

# Run all JVM unit tests (no emulator needed)
~/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle testDebugUnitTest

# Run a single test class
~/.gradle/wrapper/dists/gradle-8.13-bin/5xuhj0ry160q40clulazy9h7d/gradle-8.13/bin/gradle testDebugUnitTest --tests "io.github.chasedreaminfinity.voiceagent.engine.AgentEngineTest"
```

Gradle binary hash may change if the wrapper cache is cleared; if so, find it with:
```bash
find ~/.gradle/wrapper/dists/gradle-8.13-bin -name "gradle" -type f
```

## Dev environment prerequisites

- **Android Studio** at `/Applications/Android Studio.app` — its bundled JetBrains Runtime (JBR) 21 satisfies the toolchain pin in `android/gradle/gradle-daemon-jvm.properties`. Gradle cannot auto-download JBR on macOS aarch64, so `android/gradle.properties` hardcodes `org.gradle.java.installations.paths=/Applications/Android Studio.app/Contents/jbr`. If Android Studio lives elsewhere on your machine, edit that line in `android/gradle.properties` (project-local) or move the override to `~/.gradle/gradle.properties` (user-global, not committed).
- **Android SDK 36** (Android 16, "Baklava") installed via Android Studio's SDK Manager — required by `compileSdk = 36`.
- **Connected Snapdragon device** for end-to-end inference verification — the dev target is Samsung S26+ (Snapdragon 8 Elite).

## Model File Setup

The model (~2.4 GB) is not bundled in the APK. Push it to the device before first run:

```bash
adb push gemma-4-E2B-it.litertlm /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/
```

`ChatViewModel` initializes the path from `getExternalFilesDir(null)/gemma-4-E2B-it.litertlm`.

## Architecture

**"Half-cascade" on-device voice agent:** STT and TTS use Android OS APIs (may phone home), the LLM runs fully on-device via LiteRT-LM.

### Data Flow

Target architecture (full Phase 2):
```
Mic → VAD (Silero) → SpeechEngine (Android SpeechRecognizer)
    → AgentEngine (Gemma 4 E2B tool loop) → TtsEngine (Android TextToSpeech)
```

**Currently wired** (in `ChatViewModel`):
- **Push-to-talk** (default): mic button → `SpeechEngine` → `AgentEngine` → text bubble (silent reply).
- **Voice-conversation mode** (toggle via the voice-conversation button next to the mic): same capture path, but the streamed reply is fed sentence-by-sentence into `TtsEngine.speak(...)`, and `UtteranceProgressListener.onDone` re-arms `SpeechEngine.startListening()` automatically. The mic stays paused while TTS is playing — half-duplex gating prevents the speaker→mic feedback loop. No barge-in (interruption requires Phase-D AEC work, see "Out of scope" below). UI shows a pill above the input row with the current phase: Listening / Thinking / Speaking. The `android-vad` Silero dependency is on the classpath but no `VadProcessor.kt` wrapper has landed yet. There is no separate `VoiceViewModel` / `VoiceScreen`; both modes live in the chat surface.

### Layer responsibilities

**`engine/`** — LLM and agent logic; no Android UI dependencies
- `ModelProfile` / `Models.current`: **single point of truth for everything model-specific** — file name, KV-cache budget, sampler defaults. Swap models by editing `Models.current` (see "Switching the underlying model" below). The model's chat template (turn delimiters, tool-call wire format) lives inside the `.litertlm` weights and is applied internally by the SDK; no app-side template is needed.
- `LlmEngine`: thin wrapper around `com.google.ai.edge.litertlm`. Holds a single `Engine` and `Conversation`. Reads `maxNumTokens` and sampler config from the active `ModelProfile`. `initialize()` mmaps the model file (< 1 s); GPU shader compilation is deferred to the first `generateStream()` call (can take 30–90 s). `generateStream(userInput, history, systemInstruction, tools)` resets the `Conversation` per call and creates a fresh one with `automaticToolCalling = true`, so the SDK invokes registered `@Tool` methods natively.
- `AgentEngine`: thin orchestrator over `LlmEngine`. Owns the assistant's system instruction and the registered `ToolSet`; delegates streaming + tool dispatch to the SDK. Returns a `Flow<String>` of visible text tokens (tool calls fire silently inside the SDK).

**`voice/`** — Audio pipeline; all Android APIs, no LLM dependency
- `SpeechEngine`: wraps Android `SpeechRecognizer` (must be created on main thread). Emits `SpeechEvent.Partial`, `SpeechEvent.Final`, `SpeechEvent.Error` via a `SharedFlow`.
- `TtsEngine`: wraps Android `TextToSpeech`. `speak(chunk, isLast)` queues sentences; the `onDone` callback fires after the utterance marked `isLast`. Static `extractSentences(buffer)` splits a `StringBuilder` at `.`, `!`, `?` boundaries for low-latency streaming.

**`ui/`** — MVVM, Compose, no direct engine/voice dependency beyond ViewModels
- `ChatViewModel` / `ChatScreen`: text chat + push-to-talk voice input + voice-conversation mode (toggle-driven, hands-free; assistant speaks via `TtsEngine` and the mic auto-re-arms after `onDone`). Auto-loads the model on init (no manual load panel). The chat surface is the only screen — there is no separate `VoiceViewModel` / `VoiceScreen`. Voice-mode state is tracked by `voiceModeActive: Boolean` and `voicePhase: VoicePhase {IDLE, LISTENING, THINKING, SPEAKING}` on `ChatUiState`. Half-duplex gating prevents speaker→mic feedback: while `voicePhase != LISTENING`, `SpeechEngine.startListening()` is never called.

**`tools/BuiltinTools`** — Implements `com.google.ai.edge.litertlm.ToolSet`. Tool methods are declared as `@Tool`-annotated Kotlin methods (`getCurrentTime`, `calculate`, `navigateTo`) with `@ToolParam`-annotated parameters; the SDK auto-converts camelCase to snake_case and surfaces the descriptions to the model. Constructor takes a nullable `Context` — production passes the Application (needed by `navigateTo` to fire a Maps intent); JVM unit tests pass nothing and intent-firing tools no-op gracefully.

**`VoiceAgentApp`** — Manual DI. Constructs `LlmEngine`, `BuiltinTools(this)`, and `AgentEngine(llm, BuiltinTools(this))`. ViewModels pull singletons via `app.llm` / `app.agent`.

### Prompt format and tool calling

The model's chat template (turn delimiters, tool-call wire format) lives inside the `.litertlm` weights file and is applied by the LiteRT-LM SDK internally. The app never serializes `<start_of_turn>` / `<tool_call>` strings or any other model-specific markup — `LlmEngine` hands the SDK a `userInput`, structured `initialMessages` (history), an optional `systemInstruction`, and a list of `ToolProvider`s, and the SDK does the rest.

Tool calls are dispatched by the SDK via `automaticToolCalling = true` in `ConversationConfig`. The SDK detects a tool call in the model's output, reflects on the `@Tool`-annotated method matching the call's name, invokes it with the parsed arguments, and feeds the return value back as a `Content.ToolResponse` for continuation — no app-side text scanning. Tool definitions are typed Kotlin methods on a `ToolSet` (see `tools/BuiltinTools.kt`).

### Switching the underlying model

Gemma 4 E2B is the v1 model, but the runtime is model-agnostic. To swap:

1. Add a new `ModelProfile` constant in `engine/ModelProfile.kt` (e.g. `Models.GEMMA_4_1B = ModelProfile(displayName = "...", fileName = "...", maxTokens = ...)`) and change `Models.current` to point at it. The chat template is already encoded in the `.litertlm` weights — no app-side template change needed.

2. Push the new model file to the device sandbox: `adb push <new-file>.litertlm /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/`.

3. Test on a Snapdragon device — Gemma's `per_layer_embedder` arch only worked with `Backend.GPU()` (OpenCL). A different model architecture may unlock `Backend.GpuArtisan` (Vulkan), which would broaden device support.

4. If tool calling stops working after a swap, the new model may not be function-call-trained (e.g. generic instruction-tuned vs. a function-tuned variant like FunctionGemma). Verify with the device smoke tests; consider a function-tuned variant.

The model swap is **not user-facing** — there's no in-app picker. End users get whichever model the build was assembled with.

## Key Constraints

**Kotlin 2.3.0 is required** — litertlm 0.10.2 embeds binary metadata that requires Kotlin ≥ 2.3. Hilt is incompatible with Kotlin 2.3 (max Hilt 2.55 supports 2.2.x; next compatible version needs AGP 9.0). DI is manual.

**All LLM inference must run on `Dispatchers.IO`** — `Engine.initialize()` and `conversation.sendMessageAsync().collect` are blocking JNI calls. Running on `Dispatchers.Main` causes ANR/crash.

**Backend selection for Snapdragon** — Use `Backend.GPU()` (OpenCL path), which works on Snapdragon 8 Elite (S26+) **provided** the manifest declares `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` inside `<application>` — this grants the app access to `/vendor/lib64/libOpenCL.so` via the nativeloader namespace. Without this declaration, `Backend.GPU()` fails with "Can not find OpenCL library on this device". `Backend.GpuArtisan()` (Vulkan/WebGPU) is rejected immediately for the `per_layer_embedder` architecture used by `gemma-4-E2B-it.litertlm`. `Backend.NPU()` requires `libLiteRtRuntimeDispatch_QnnHtp.so` not shipped in the AAR — causes a ~6 s startup timeout. Use `maxNumTokens=4000` (model's KV budget; 1024 is too small and causes tensor allocation failures on prefill).

**16 KB page-size alignment** — Android 16 enforces 16 KB page alignment for native libs. `jniLibs { useLegacyPackaging = true }` in `android/app/build.gradle.kts` extracts `.so` files to disk at install time so the runtime loader can map them — that's why the app installs and runs on the S26+ today. **But `adb install` still warns**, and Google Play upload (Nov 2025+ for Android 15+ targets) hard-rejects APKs whose `.so` files weren't *linked* with `-Wl,-z,max-page-size=16384`. Today we ship `android-vad 2.0.1`, which bundles unaligned `libonnxruntime.so`, `libonnxruntime4j_jni.so`, `libvad_jni.so`. **Fix at Phase D:** bump to `android-vad ≥ 2.0.10` (July 2025 release explicitly added 16 KB alignment for both Silero and WebRTC models). The bump also requires writing the `voice/VadProcessor.kt` wrapper against the new builder API (2.0.7 removed `setContinuousSpeechListener`, moved `Model` / `SampleRate` / `Mode` packages, deleted `VadListener`).

**`SpeechEngine` must be constructed on the main thread** — call `createOnMainThread()` inside `withContext(Dispatchers.Main)`.

**`TtsEngine.onDone` runs on the TTS internal thread, not Main** — `UtteranceProgressListener.onDone()` is invoked on an internal TTS thread. Any call to `SpeechRecognizer` (which requires the main thread) from inside `onDone` must be dispatched: `viewModelScope.launch(Dispatchers.Main) { speech.startListening() }`. Calling `startListening()` directly from `onDone` crashes with "SpeechRecognizer called from non-main thread".

**`TextToSpeech.speak("")` fires `onError`, not `onDone`** — passing an empty string to `tts.speak()` with `isLast=true` causes the utterance progress listener to call `onError` instead of `onDone`. `TtsEngine` routes both `onDone` and `onError` to the same `completeIfLast` path as belt-and-braces (so the state machine no longer hangs), but `tts.speak("")` is still treated as an empty-tail anti-pattern in `ChatViewModel.sendMessage` — pass `" "` (single space) instead when the buffer is drained.

**Voice-conversation mode is half-duplex (no barge-in)** — the user cannot interrupt TTS by speaking. `SpeechRecognizer` is paused while TTS plays and only re-armed via the `onDone` callback. True duplex would require owning a custom `AudioRecord(VOICE_COMMUNICATION)` capture path with `AcousticEchoCanceler`, which is Phase D work (tracked alongside the `android-vad 2.0.10` bump and `VadProcessor.kt`). Until then: keep responses concise (already encoded in the system instruction).

**Chat input must lift with IME without resizing the conversation pane** — Samsung One UI's IME animation on S26+ causes a visible "jump up then down" of the conversation when the parent `Column` uses `imePadding()`. The validated layout in `ChatScreen` is: `Box(fillMaxSize)` stacking the message list and the input, with the input as a `Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))` overlay and the `LazyColumn` carrying ~88.dp bottom contentPadding so the latest message clears the floating input. Manifest stays on `windowSoftInputMode="adjustNothing"`. Do NOT apply `imePadding()` to the parent column.

## Testing

JVM unit tests, no emulator required:
- `AgentEngineTest`: covers AgentEngine ↔ LlmEngine wiring (plain response, history forwarded, system instruction supplied) via a `CapturingLlm` subclass. Tool dispatch itself is owned by the SDK now and is exercised on-device, not in JVM tests.
- `TtsEngineTest`: covers `TtsEngine.extractSentences()` sentence-splitting edge cases.
- `ArithmeticParserTest` + `BuiltinToolsTest` (in `tools/`): the parser tests cover precedence, associativity, parens, unary minus, error paths; the tool tests invoke `BuiltinTools().getCurrentTime()` / `calculate(...)` directly and assert the returned `Map<String, *>` shape.
