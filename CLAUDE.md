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
Mic → VadProcessor (Silero) → SpeechEngine (Android SpeechRecognizer)
    → AgentEngine (Gemma 4 E2B tool loop) → TtsEngine (Android TextToSpeech)
```

**Currently wired** (in `ChatViewModel`): push-to-talk mic button → `SpeechEngine` → `AgentEngine` → text bubble. `VadProcessor`, `TtsEngine`, and `VoiceStateMachine` exist as files (with unit tests) but are NOT yet referenced by the ViewModel — they are scaffolding for Phase 2. There is no separate `VoiceViewModel` / `VoiceScreen`; chat and voice both live in the chat surface.

### Layer responsibilities

**`engine/`** — LLM and agent logic; no Android UI dependencies
- `ModelProfile` / `Models.current`: **single point of truth for everything model-specific** — file name, KV-cache budget, sampler defaults, chat template. Swap models by editing `Models.current` (see "Switching the underlying model" below).
- `ChatTemplate`: interface for the model's prompt format. `GemmaChatTemplate` is the only impl today; add another (e.g. `Llama3ChatTemplate`, `ChatMlTemplate`) when targeting a non-Gemma model.
- `LlmEngine`: thin wrapper around `com.google.ai.edge.litertlm`. Holds a single `Engine` and `Conversation`. Reads `maxNumTokens` and sampler config from the active `ModelProfile`. `initialize()` mmaps the model file (< 1 s); GPU shader compilation is deferred to the first `generateStream()` call (can take 30–90 s).
- `AgentEngine`: Kotlin-native tool-calling loop. Streams tokens from `LlmEngine`, scans for `template.toolCallOpenTag` / `toolCallCloseTag`, executes the registered `Tool.handler` suspend function, calls `template.toolExchange(...)` to format the result, and resumes generation. Emits only visible (non-tool) tokens to callers.
- `Tool`: data class — `name`, `description`, `parametersSchema` (JSON-Schema string), suspend `handler`.

**`voice/`** — Audio pipeline; all Android APIs, no LLM dependency
- `VadProcessor`: wraps android-vad (Silero DNN), captures 16 kHz audio on `Dispatchers.IO`, fires `onSpeechStart`/`onSpeechEnd` callbacks.
- `SpeechEngine`: wraps Android `SpeechRecognizer` (must be created on main thread). Emits `SpeechEvent.Partial`, `SpeechEvent.Final`, `SpeechEvent.Error` via a `SharedFlow`.
- `TtsEngine`: wraps Android `TextToSpeech`. `speak(chunk, isLast)` queues sentences; the `onDone` callback fires after the utterance marked `isLast`. Static `extractSentences(buffer)` splits a `StringBuilder` at `.`, `!`, `?` boundaries for low-latency streaming.
- `VoiceStateMachine`: `StateFlow<VoiceState>` with states `IDLE → LISTENING → RECOGNIZING → PROCESSING → SPEAKING`.

**`ui/`** — MVVM, Compose, no direct engine/voice dependency beyond ViewModels
- `ChatViewModel` / `ChatScreen`: text chat + push-to-talk voice input. Auto-loads the model on init (no manual load panel). The chat surface is the only screen — there is no separate `VoiceViewModel` / `VoiceScreen` yet.

**`tools/BuiltinTools`** — Registers `get_current_time` and `calculate` with `AgentEngine` at app startup.

**`VoiceAgentApp`** — Manual DI. Constructs `LlmEngine` and `AgentEngine`, registers builtin tools. ViewModels pull singletons via `app.llm` / `app.agent`.

### Prompt format (active template — Gemma 4)

The active `ChatTemplate` is `GemmaChatTemplate`. Structure:

```
<bos><start_of_turn>user
[SYSTEM]...[/SYSTEM]

{user message}<end_of_turn>
<start_of_turn>model
```

Tool call format: `<tool_call>{"name": "...", "arguments": {...}}</tool_call>`
Tool result injection: `<tool_result>...</tool_result>`

Different models will use different formats — see `engine/ModelProfile.kt`.

### Switching the underlying model

Gemma 4 E2B is the v1 model, but the runtime is model-agnostic. To swap in a different model:

1. **If the new model uses the same chat template (e.g. another Gemma variant):** add a new `ModelProfile` constant in `engine/ModelProfile.kt` (`Models.GEMMA_4_1B = ModelProfile(displayName = "...", fileName = "...", maxTokens = ..., template = GemmaChatTemplate())`), then change `Models.current = GEMMA_4_1B`. That's the entire change.

2. **If the new model uses a different chat template (Llama 3, Phi-3, ChatML, etc.):** also implement a new `ChatTemplate` (`render()`, `toolExchange()`, `toolCallOpenTag`, `toolCallCloseTag`, `toolCallInstructions`), then reference it in the new `ModelProfile`.

3. Push the new model file to the device sandbox: `adb push <new-file>.litertlm /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/`.

4. Test on a Snapdragon device — Gemma's `per_layer_embedder` arch only worked with `Backend.GPU()` (OpenCL). A different model architecture may unlock `Backend.GpuArtisan` (Vulkan), which would broaden device support.

The model swap is **not user-facing** — there's no in-app picker. End users get whichever model the build was assembled with.

## Key Constraints

**Kotlin 2.3.0 is required** — litertlm 0.10.2 embeds binary metadata that requires Kotlin ≥ 2.3. Hilt is incompatible with Kotlin 2.3 (max Hilt 2.55 supports 2.2.x; next compatible version needs AGP 9.0). DI is manual.

**All LLM inference must run on `Dispatchers.IO`** — `Engine.initialize()` and `conversation.sendMessageAsync().collect` are blocking JNI calls. Running on `Dispatchers.Main` causes ANR/crash.

**Backend selection for Snapdragon** — Use `Backend.GPU()` (OpenCL path), which works on Snapdragon 8 Elite (S26+) **provided** the manifest declares `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` inside `<application>` — this grants the app access to `/vendor/lib64/libOpenCL.so` via the nativeloader namespace. Without this declaration, `Backend.GPU()` fails with "Can not find OpenCL library on this device". `Backend.GpuArtisan()` (Vulkan/WebGPU) is rejected immediately for the `per_layer_embedder` architecture used by `gemma-4-E2B-it.litertlm`. `Backend.NPU()` requires `libLiteRtRuntimeDispatch_QnnHtp.so` not shipped in the AAR — causes a ~6 s startup timeout. Use `maxNumTokens=4000` (model's KV budget; 1024 is too small and causes tensor allocation failures on prefill).

**16 KB page-size alignment** — Android 16 enforces 16 KB page alignment for native libs. `jniLibs { useLegacyPackaging = true }` in `android/app/build.gradle.kts` extracts `.so` files to disk at install time so the runtime loader can map them — that's why the app installs and runs on the S26+ today. **But `adb install` still warns**, and Google Play upload (Nov 2025+ for Android 15+ targets) hard-rejects APKs whose `.so` files weren't *linked* with `-Wl,-z,max-page-size=16384`. Today we ship `android-vad 2.0.1`, which bundles unaligned `libonnxruntime.so`, `libonnxruntime4j_jni.so`, `libvad_jni.so`. **Fix at Phase D:** bump to `android-vad ≥ 2.0.10` (July 2025 release explicitly added 16 KB alignment for both Silero and WebRTC models). The bump also requires rewriting `voice/VadProcessor.kt` against the new builder API (2.0.7 removed `setContinuousSpeechListener`, moved `Model` / `SampleRate` / `Mode` packages, deleted `VadListener`).

**`SpeechEngine` must be constructed on the main thread** — call `createOnMainThread()` inside `withContext(Dispatchers.Main)`.

**`TtsEngine.onDone` runs on the TTS internal thread, not Main** — `UtteranceProgressListener.onDone()` is invoked on an internal TTS thread. Any call to `SpeechRecognizer` (which requires the main thread) from inside `onDone` must be dispatched: `viewModelScope.launch(Dispatchers.Main) { speech.startListening() }`. Calling `startListening()` directly from `onDone` crashes with "SpeechRecognizer called from non-main thread".

**`TextToSpeech.speak("")` fires `onError`, not `onDone`** — passing an empty string to `tts.speak()` with `isLast=true` causes the utterance progress listener to call `onError` instead of `onDone`, leaving the voice state machine stuck in `SPEAKING`. When the response buffer is fully drained by sentence extraction, use `" "` (single space) as the final chunk so TTS completes normally.

**Chat input must lift with IME without resizing the conversation pane** — Samsung One UI's IME animation on S26+ causes a visible "jump up then down" of the conversation when the parent `Column` uses `imePadding()`. The validated layout in `ChatScreen` is: `Box(fillMaxSize)` stacking the message list and the input, with the input as a `Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))` overlay and the `LazyColumn` carrying ~88.dp bottom contentPadding so the latest message clears the floating input. Manifest stays on `windowSoftInputMode="adjustNothing"`. Do NOT apply `imePadding()` to the parent column.

## Testing

JVM unit tests, no emulator required:
- `AgentEngineTest`: scripts model responses via a private test-only `FakeLlmEngine` subclass; covers plain response, tool invocation, unknown-tool error, history inclusion.
- `AgentEnginePromptTest`: pins the Gemma chat-template structure (single SYSTEM block in first user turn; no duplicated turn opens across multi-turn history).
- `TtsEngineTest`: covers `TtsEngine.extractSentences()` sentence-splitting edge cases.
- `BuiltinToolsTest`: covers the recursive-descent calculator (precedence, associativity, parens, unary minus, error paths).
