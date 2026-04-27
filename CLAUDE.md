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

Models are not bundled in the APK. Push the active model to the device before first run. The default model is Gemma 4 E4B (~3.4 GB on disk; E2B is ~2.4 GB):

```bash
adb push gemma-4-E4B-it.litertlm /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/
```

E2B is also supported; push it to the same directory if you want to use it via the in-app model picker. `VoiceAgentApp` restores the last-picked model from `SharedPreferences`; `ChatViewModel` derives the path from `getExternalFilesDir(null)/<fileName>`.

## Architecture

**Hybrid on-device voice agent.** Voice-conversation mode is fully on-device: audio goes directly into Gemma's multimodal input, no cloud STT. Push-to-talk text mode still uses Android `SpeechRecognizer` (which may phone home). TTS is Android `TextToSpeech` in both modes. An opt-in **vision channel** in voice-conversation mode threads a single camera frame into pass 2 of the agent loop so the user can ask spoken questions about what the lens sees.

### Data Flow

**Push-to-talk (default):** mic button → `SpeechEngine` (Android `SpeechRecognizer`) → `AgentEngine.run(text, …)` → text bubble (silent reply).

**Voice-conversation mode:** `AudioCaptureEngine` (`AudioRecord` 16 kHz mono PCM_16BIT) → `VadProcessor` (Silero, FRAME_SIZE_512) → `AgentEngine.run(audioBytes, imageJpeg?, …)` → two-pass transcribe + reply → `TtsEngine` (Android `TextToSpeech`) → `onDone` re-arms `AudioCaptureEngine`. When the camera toggle is on, `CameraEngine.captureJpeg()` snaps a frame at endpoint and pass 2 routes through `LlmEngine.generateStream(text, imageJpeg, …)` so Gemma sees the image alongside the transcript.

Both modes live in `ChatViewModel` / `ChatScreen`. No separate `VoiceViewModel` / `VoiceScreen`. UI shows a phase pill: Listening / Thinking / Speaking. Barge-in during THINKING is supported; mic is stopped during SPEAKING (half-duplex fallback — see Key Constraints).

**Multilingual** (automatic): the first sentence of every model reply is run through ML Kit on-device Language ID; `TtsEngine.setLanguageTag(tag)` aligns the TTS voice before sentences are queued. In push-to-talk mode the LID tag also drives `EXTRA_LANGUAGE` on the next `SpeechRecognizer.startListening()` call. In voice-conversation mode language is determined from Gemma's transcript output, not from STT. First-launch defaults to `Locale.getDefault()`.

### Layer responsibilities

**`engine/`** — LLM and agent logic; no Android UI dependencies
- `ModelProfile` / `Models.current`: **single point of truth for everything model-specific** — file name, KV-cache budget, sampler defaults. Swap models by editing `Models.current` (see "Switching the underlying model" below). The model's chat template (turn delimiters, tool-call wire format) lives inside the `.litertlm` weights and is applied internally by the SDK; no app-side template is needed.
- `LlmEngine`: thin wrapper around `com.google.ai.edge.litertlm`. Holds a single `Engine` and `Conversation`. Reads `maxNumTokens` and sampler config from the active `ModelProfile`. `initialize()` mmaps the model file (< 1 s); GPU shader compilation is deferred to the first `generateStream()` call (can take 30–90 s). `generateStream(userInput, history, systemInstruction, tools)` resets the `Conversation` per call and creates a fresh one with `automaticToolCalling = true`. Audio overload: `generateStream(audioBytes, …)` wraps raw 16-bit LE mono 16 kHz PCM in a 44-byte WAV/RIFF header before passing as `Content.AudioBytes` — the SDK's miniaudio decoder requires a container format, not raw PCM. `EngineConfig.audioBackend = Backend.CPU()` is set explicitly; leaving it at the SDK default causes SIGSEGV in the engine worker at audio prefill. Image+text overload: `generateStream(userInput, imageJpeg, …)` passes `Contents.of(Content.ImageBytes(jpeg), Content.Text(text))` in a single `sendMessageAsync` so the vision encoder runs alongside text prefill — no two-step "show then ask" handshake.
- `AgentEngine`: thin orchestrator over `LlmEngine`. Owns the base system instruction and the registered `ToolSet`s (`BuiltinTools` + `MemoryTools`); delegates streaming + tool dispatch to the SDK. Composes the per-turn system instruction by concatenating the base instruction, memory-tool guidance, and the current memory context (built just-in-time via `MemoryStore.buildContext()`). Returns a `Flow<String>` of visible text tokens. Audio-input overload `run(audioBytes, imageJpeg?, history, onTranscript)` is **two-pass**: (1) `transcribe(audio)` — no tools, no history, transcribe-only system instruction, **image OMITTED** so the transcript stays a faithful record of speech; collected output is the verbatim transcript, passed to `onTranscript` to fill the user-side bubble. (2) `run(transcript, history)` — normal text turn with full tools and history; if `imageJpeg != null`, pass 2 routes through `LlmEngine.generateStream(text, imageJpeg, …)` so Gemma sees image + transcript together. Two-pass replaced the earlier single-pass design (audio + a `TranscriptionTools` tool set registered) which was unreliable when the model dropped the tool call; that design has been deleted.

**`voice/`** — Audio + camera sensor wrappers; all Android APIs, no LLM dependency
- `AudioCaptureEngine`: opens `AudioRecord` (16 kHz mono PCM_16BIT, `VOICE_COMMUNICATION` source — routes through the HAL's AEC pipeline; `AudioManager.mode = MODE_IN_COMMUNICATION` set for the capture lifetime so playback is routed through the same VoIP pipeline and the hardware AEC sees the far-end reference). Best-effort software `AcousticEchoCanceler` attached after init; logs `"AudioRecord ready, AEC=true|false"`. Emits `AudioCaptureEvent.Started`, `AudioCaptureEvent.SpeechStart` (silence→speech transition, used by `ChatViewModel` to detect barge-in during THINKING), `AudioCaptureEvent.Final` (raw PCM, no header), `AudioCaptureEvent.Error`. When running, captures continuously: after each VAD speech→silence transition the loop resets per-utterance state and keeps reading frames. `MAX_UTTERANCE_SECONDS` cap emits `Final` and resets without exiting the loop. `ChatViewModel.enterSpeaking()` calls `audioCapture?.stop()` to go half-duplex during SPEAKING; `onSpeakingFinished()` re-arms with a 300 ms settling window. Checks `RECORD_AUDIO` permission before opening; emits `Error` if denied. `start()` is idempotent; runs on `Dispatchers.IO` via its own `CoroutineScope`.
- `VadProcessor`: thin wrapper over `android-vad` Silero (`VadSilero`). Frame size locked at `FRAME_SIZE_512` (512 samples = 32 ms at 16 kHz). `isSpeech(frame: ShortArray): Boolean` returns the internally debounced result.
- `SpeechEngine`: wraps Android `SpeechRecognizer` (must be created on main thread). Used only in push-to-talk text mode. Emits `SpeechEvent.Partial`, `SpeechEvent.Final`, `SpeechEvent.Error`. `startListening(language: String? = null)` accepts a BCP-47 tag; when null, falls back to the device system language.
- `TtsEngine`: wraps Android `TextToSpeech`. `speak(chunk, isLast)` queues sentences; `onDone` fires after the utterance marked `isLast`. `stop()` sets `@Volatile suppressOnDone = true` before calling `tts.stop()` — because `TextToSpeech.stop()` routes the in-flight utterance through `onError` (which our listener funnels to the same completion path as `onDone`), the flag prevents the barge-in stop from re-arming the mic alongside the new turn. `suppressOnDone` is cleared on the next `speak(isLast=true)` so normal turn completion still fires. Static `extractSentences(buffer)` splits a `StringBuilder` at ASCII `.!?` and CJK `。！？` boundaries for low-latency streaming. `setLanguage(locale): Boolean` switches the TTS voice. `setLanguageTag(tag): Boolean` normalizes ML Kit's bare `"zh"` → `Locale.SIMPLIFIED_CHINESE` before calling `setLanguage` (Android TTS doesn't resolve a voice for region-less `zh`).
- `LanguageDetector`: wraps ML Kit on-device Language Identification (`com.google.mlkit:language-id`, ~3 MB bundled, no Play Services dep). `suspend fun detect(text): String?` returns BCP-47 or null for blank/undetermined/failure.
- `CameraEngine`: CameraX wrapper used by voice-conversation mode's optional vision channel. `attach(lifecycleOwner, previewView, onError)` binds `Preview` + `ImageCapture(CAPTURE_MODE_MINIMIZE_LATENCY)` to the currently selected camera (defaults to back); `detach()` unbinds without releasing; `release()` shuts down the executor (called from `ChatViewModel.onCleared`). `flipCamera()` toggles between front and back by updating the selector and re-calling `attach()` with cached inputs — the UI doesn't need to participate. `isFront(): Boolean` reflects the current selection. `suspend captureJpeg(): ByteArray?` takes a single in-memory frame, decodes the JPEG to apply `ImageInfo.rotationDegrees`, and re-encodes — `Content.ImageBytes` carries no orientation metadata, so the bytes have to be upright before they leave the engine. `suspend captureBest(n=2): ByteArray?` fires `n` captures in burst and returns the sharpest one (highest Laplacian variance over a downsampled grayscale); `ChatViewModel.sendAudioMessage` calls this, not the single-shot overload. Permission re-check inside `attach`; null return on capture/permission failure so callers can degrade to audio-only.

**`ui/`** — MVVM, Compose, no direct engine/voice dependency beyond ViewModels
- `ChatViewModel` / `ChatScreen`: text chat + push-to-talk voice input + voice-conversation mode (toggle-driven, hands-free; `AudioCaptureEngine` captures audio, `AgentEngine.run(audioBytes, imageJpeg?, …)` transcribes + replies, `TtsEngine` speaks the reply; mic is stopped during SPEAKING via `enterSpeaking()` and re-armed after a 300 ms settling window). Auto-loads the model on init (no manual load panel). Voice-mode state is `voiceModeActive: Boolean`, `voicePhase: VoicePhase {IDLE, LISTENING, THINKING, SPEAKING}`, and `cameraActive: Boolean` on `ChatUiState`. `inFlightTurn: Job?` tracks the active agent coroutine so THINKING-phase barge-in (`handleSpeechStart`) can cancel it. Barge-in path (THINKING only): `SpeechStart` during THINKING → `tts.stop()` (sets `suppressOnDone`) → `llm.cancelInFlight()` → `inFlightTurn.cancel()` → phase = LISTENING; `sendAudioMessage`'s `finally` uses a Job-equality guard (`coroutineContext[Job] === inFlightTurn`) so it doesn't clobber `isLoading` for the replacement turn. Vision channel: when `cameraActive` is true, `ChatScreen` renders a `PreviewView` inside the measured input region, and `sendAudioMessage` calls `cameraEngine.captureJpeg()` on `Dispatchers.IO` between VAD endpoint and `agent.run`. Camera lifecycle is bound from `ChatScreen` via `DisposableEffect` keyed on `cameraActive`; the `CameraEngine` singleton is held on the ViewModel for stable access. Camera toggle is hidden outside voice-conversation mode.

**`tools/BuiltinTools`** — Implements `com.google.ai.edge.litertlm.ToolSet`. Tool methods are declared as `@Tool`-annotated Kotlin methods (`getCurrentTime`, `calculate`, `navigateTo`) with `@ToolParam`-annotated parameters; the SDK auto-converts camelCase to snake_case and surfaces the descriptions to the model. Constructor takes a nullable `Context` — production passes the Application (needed by `navigateTo` to fire a Maps intent); JVM unit tests pass nothing and intent-firing tools no-op gracefully.

**`tools/MemoryTools`** — Second `ToolSet`. `@Tool` methods `rememberFact(key, value, category)`, `forgetFact(key)`, `noteThis(key, value)` are how the model writes to the tiered memory store *during* a normal turn. We deliberately do not run a second post-turn LLM extraction pass (the pattern the Python `agent-starter` reference uses) — that would double Gemma's per-turn inference cost on-device. Tool-based extraction is also more transparent: the user sees what got remembered because it was a visible tool call.

**`memory/`** — Three-tier memory store, adapted from a Python `agent-starter` reference. Persisted via Room (SQLite) at `<filesDir>/../databases/memory.db`; legacy `facts.json` / `episodes.json` from earlier builds are absorbed via a one-shot migration on first launch and renamed `.migrated.<ts>`.
- `MemoryStore`: orchestrator. Tier 1 = semantic facts (durable, key-indexed, category-tagged). Tier 2 = episodes (one per chat session, with summary + timestamps). Tier 3 = working notes (in-process `MutableMap<String,String>`, cleared on `startSession()`). `startSession()` garbage-collects any pre-existing episode row whose `summary == null` — this sweeps both crash-orphaned open sessions and sessions whose summarization task was interrupted before it could write back. `suspend buildContext(query)` formats the three tiers into the prompt block injected by `AgentEngine`; semantic top-k retrieval via `factIndex` / `episodeIndex` when an [Encoder] is wired and the query is non-null, recency-only fallback otherwise. Hard cap `MAX_CONTEXT_CHARS = 2400` so a fact-rich user can't blow Gemma's KV budget. Each rendered fact line carries a `(age, ◆/◆◆/◆◆◆)` suffix derived from `updatedAt` and `confidence`. `recallFacts(query, k)` is the read-side tool surface (returns `List<SemanticFact>` ordered by cosine).
- `db/AppDatabase` (Room v=1, `exportSchema=true`) + `FactEntity` / `EpisodeEntity` / `FactDao` / `EpisodeDao` / `MemoryConverters`. Each entity has a nullable `embedding: BLOB` column populated lazily by the encoder. Tests use `FakeFactDao` / `FakeEpisodeDao` (in-memory MutableList implementations of the same interfaces) to avoid pulling Robolectric in.
- `embeddings/Encoder` (interface) + `OnnxEncoder` (production impl) + `EmbeddingIndex` (in-memory cosine index, brute-force scan). `OnnxEncoder` lazy-loads `model.onnx` + `tokenizer.json` from `<filesDir>/embeddings/` (pushed via adb, not bundled). Tokenizer is the HuggingFace fast tokenizer via `ai.djl.huggingface:tokenizers`. Encoder is fail-open: missing files → `encode()` returns null → `MemoryStore` skips embedding writes silently and retrieval falls back to recency. `MemoryStore.ensureEmbeddingsBackfilled()` (called from `VoiceAgentApp.onCreate` on a background coroutine) backfills any rows that pre-date the encoder install.
- `JsonStore`: legacy / migration-only. Read once on first launch with the new build to ingest existing facts/episodes into Room; never written through. KDoc explicitly marks it as the migration path.
- `EpisodeSummarizer`: at session end (chat clear), runs a one-shot `LlmEngine.generateStream(...)` with a "summarize the conversation" prompt and writes the result back via `MemoryStore.setSessionSummary(...)`. Tools are passed `emptyList()` so the model can't recursively call `rememberFact` during summarization. MVP scope writes only `summary` (not `topics` / `tasks_completed` — those fields stay empty). **No sentinel writes**: empty history → early return (no row written); inference exception or blank model output → skip the `setSessionSummary` call, leaving `summary = null`. The `startSession()` GC sweep (see `MemoryStore`) prunes those null-summary rows on the next session start.
- **No barge-in for memory writes either**: `MemoryTools` methods bridge the SDK's synchronous tool dispatch to `MemoryStore`'s suspend functions via `runBlocking`. The internal mutex keeps tier writes safe under concurrent invocation.

**`VoiceAgentApp`** — Manual DI. Constructs `LlmEngine`, `MemoryStore.create(this)` (which owns the `AppDatabase` + `OnnxEncoder` lifecycles), `BuiltinTools(this)`, `MemoryTools(memory)`, and `AgentEngine(llm, listOf(builtinTools, memoryTools), memory)`. After construction, launches `memory.ensureEmbeddingsBackfilled()` on an app-scoped IO coroutine — backfills embeddings for any rows pre-dating the encoder install. ViewModels pull singletons via `app.llm` / `app.agent` / `app.memory`.

### Prompt format and tool calling

The model's chat template (turn delimiters, tool-call wire format) lives inside the `.litertlm` weights file and is applied by the LiteRT-LM SDK internally. The app never serializes `<start_of_turn>` / `<tool_call>` strings or any other model-specific markup — `LlmEngine` hands the SDK a `userInput`, structured `initialMessages` (history), an optional `systemInstruction`, and a list of `ToolProvider`s, and the SDK does the rest.

Tool calls are dispatched by the SDK via `automaticToolCalling = true` in `ConversationConfig`. The SDK detects a tool call in the model's output, reflects on the `@Tool`-annotated method matching the call's name, invokes it with the parsed arguments, and feeds the return value back as a `Content.ToolResponse` for continuation — no app-side text scanning. Tool definitions are typed Kotlin methods on a `ToolSet` (see `tools/BuiltinTools.kt`).

### Switching the underlying model

`Models.current` defaults to `GEMMA_4_E4B`. E4B is measurably better than E2B at the two-pass audio transcription contract and at language matching when the conversation switches languages mid-thread. E2B is kept in `Models.all` for comparison. The runtime is model-agnostic. To add a new profile:

1. Add a new `ModelProfile` constant in `engine/ModelProfile.kt` (e.g. `Models.GEMMA_4_1B = ModelProfile(displayName = "...", fileName = "...", maxTokens = ...)`) and add it to `Models.all`. Change `Models.current` to point at it, or let the user pick it via the in-app model picker. The chat template is already encoded in the `.litertlm` weights — no app-side template change needed.

2. Push the new model file to the device sandbox: `adb push <new-file>.litertlm /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/`.

3. Test on a Snapdragon device — the `per_layer_embedder` arch used by Gemma 4 only works with `Backend.GPU()` (OpenCL). A different model architecture may unlock `Backend.GpuArtisan` (Vulkan), which would broaden device support.

4. If audio input stops working after a swap, verify the new model supports multimodal (audio) input. If the vision channel stops working (camera frame ignored or SIGSEGV), verify the new model supports multimodal (vision) input and that `visionBackend = Backend.CPU()` + `maxNumImages = 1` are still set in `EngineConfig`. If tool calling stops working, verify the model is function-call-trained.

The model picker is in-app; `Models.current` is persisted via `SharedPreferences` so the user's choice survives restarts.

## Key Constraints

**Kotlin 2.3.0 is required** — litertlm 0.10.2 embeds binary metadata that requires Kotlin ≥ 2.3. Hilt is incompatible with Kotlin 2.3 (max Hilt 2.55 supports 2.2.x; next compatible version needs AGP 9.0). DI is manual.

**All LLM inference must run on `Dispatchers.IO`** — `Engine.initialize()` and `conversation.sendMessageAsync().collect` are blocking JNI calls. Running on `Dispatchers.Main` causes ANR/crash.

**Backend selection for Snapdragon** — Use `Backend.GPU()` (OpenCL path), which works on Snapdragon 8 Elite (S26+) **provided** the manifest declares `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` inside `<application>` — this grants the app access to `/vendor/lib64/libOpenCL.so` via the nativeloader namespace. Without this declaration, `Backend.GPU()` fails with "Can not find OpenCL library on this device". `Backend.GpuArtisan()` (Vulkan/WebGPU) is rejected immediately for the `per_layer_embedder` architecture used by Gemma 4 E4B. `Backend.NPU()` requires `libLiteRtRuntimeDispatch_QnnHtp.so` not shipped in the AAR — causes a ~6 s startup timeout. `EngineConfig.audioBackend = Backend.CPU()` must be set explicitly for the audio encoder — the SDK default causes SIGSEGV at audio prefill. `EngineConfig.visionBackend = Backend.CPU()` must also be set explicitly — the same null-deref SIGSEGV occurs in liblitertlm_jni (Thread-17) at vision prefill if omitted; `maxNumImages = 1` must also be present so the SDK pre-allocates the image-tensor slot. Use `maxNumTokens=4000` (model's KV budget; 1024 is too small and causes tensor allocation failures on prefill).

**16 KB page-size alignment** — Android 16 enforces 16 KB page alignment for native libs. `jniLibs { useLegacyPackaging = true }` in `android/app/build.gradle.kts` extracts `.so` files to disk at install time so the runtime loader can map them. **`adb install` still warns** and Google Play upload (Nov 2025+ for Android 15+ targets) hard-rejects APKs whose `.so` files weren't *linked* with `-Wl,-z,max-page-size=16384`. We now ship `android-vad 2.0.10`, which added 16 KB alignment for both Silero and WebRTC models. Whether the litertlm AAR's own `.so` files are fully compliant should be verified before a Play Store submission.

**APK is arm64-v8a only** — `ndk { abiFilters += "arm64-v8a" }` in `android/app/build.gradle.kts` restricts the build to the single ABI needed for Snapdragon targets. This cuts ~150 MB of native lib duplication (encoder + tokenizer + LiteRT-LM total ~50 MB per ABI). Non-arm64 devices (Tensor, Exynos, Dimensity) are excluded at the APK level regardless of OpenCL availability.

**Vendored `libc++_shared.so` (arm64-v8a)** — DJL's tokenizer native lib (`ai.djl.android:tokenizer-native`) requires `libc++_shared.so` but its AAR does not bundle it. The file is vendored at `android/app/src/main/jniLibs/arm64-v8a/libc++_shared.so`, extracted from PyTorch Android's AAR (same ABI, same NDK toolchain). If the DJL version is bumped, re-verify the shared lib compatibility — a mismatched C++ ABI version causes an immediate `dlopen` failure at runtime.

**`SpeechEngine` must be constructed on the main thread** — call `createOnMainThread()` inside `withContext(Dispatchers.Main)`.

**`TtsEngine.onDone` runs on the TTS internal thread, not Main** — `UtteranceProgressListener.onDone()` is invoked on an internal TTS thread. Any call to `SpeechRecognizer` (which requires the main thread) from inside `onDone` must be dispatched: `viewModelScope.launch(Dispatchers.Main) { speech.startListening() }`. Calling `startListening()` directly from `onDone` crashes with "SpeechRecognizer called from non-main thread".

**`TextToSpeech.speak("")` fires `onError`, not `onDone`** — passing an empty string to `tts.speak()` with `isLast=true` causes the utterance progress listener to call `onError` instead of `onDone`. `TtsEngine` routes both `onDone` and `onError` to the same `completeIfLast` path as belt-and-braces (so the state machine no longer hangs), but `tts.speak("")` is still treated as an empty-tail anti-pattern in `ChatViewModel.sendMessage` — pass `" "` (single space) instead when the buffer is drained.

**Voice-conversation mode barge-in is THINKING-only (half-duplex during SPEAKING)** — Samsung+Snapdragon platform AEC doesn't suppress TTS echo reliably, so the mic is stopped while the assistant speaks. `enterSpeaking()` calls `audioCapture?.stop()` before updating the phase to SPEAKING; `onSpeakingFinished()` re-arms the mic after a `POST_TTS_SETTLING_MS = 300` ms window for room echo to fade. Barge-in is therefore only possible during THINKING: `AudioCaptureEvent.SpeechStart` fires on VAD silence→speech; `ChatViewModel.handleSpeechStart()` returns early unless phase is THINKING, then calls `tts.stop()` (sets `suppressOnDone`) + `llm.cancelInFlight()` + `inFlightTurn.cancel()` and flips back to LISTENING. Mid-TTS interrupt is not possible in this build (Phase D work: software AEC on the capture path). `exitVoiceMode()` cancels `inFlightTurn` as cleanup.

**Memory writes use `runBlocking` from `MemoryTools`** — the LiteRT-LM SDK invokes `@Tool` methods synchronously on a worker thread (no suspending overload). `MemoryTools` therefore wraps `MemoryStore.upsertFact(...)` etc. in `runBlocking { ... }`. This is acceptable because (a) the call site is already off the main thread, (b) the suspend functions only contend on a per-instance `Mutex` for tier-write atomicity, and (c) actual I/O is a Room (SQLite) write to a local database (fast at this data scale). Do NOT call `MemoryStore` suspend functions from `Dispatchers.Main` directly.

**Memory persistence is unencrypted under `<filesDir>/../databases/memory.db`** — the Room database contains whatever the model decided to remember about the user. The Android Manifest sets `allowBackup="false"` so this content isn't auto-uploaded via Auto Backup, but on a rooted device the file is readable. Don't store secrets in memory; treat it like the conversation transcript itself.

**Language identification is text-based, not audio** — In push-to-talk mode, ML Kit LID runs on the `SpeechRecognizer` transcript, so the first turn uses `Locale.getDefault()` for STT. In voice-conversation mode, language is inferred from Gemma's transcript output (pass 1), not from audio directly — the transcript is always available before TTS starts, so LID never fires on an empty string. In both modes, TTS locale is updated from the model's first reply sentence each turn. If first-turn push-to-talk mistranscription becomes a complaint, a `PREF_LAST_LANGUAGE` persistence hook is a one-line addition.

**Chat input must lift with IME without resizing the conversation pane** — Samsung One UI's IME animation on S26+ causes a visible "jump up then down" of the conversation when the parent `Column` uses `imePadding()`. The validated layout in `ChatScreen` is: `Box(fillMaxSize)` stacking the message list and the input, with the input as a `Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))` overlay and the `LazyColumn` carrying ~88.dp bottom contentPadding so the latest message clears the floating input. Manifest stays on `windowSoftInputMode="adjustNothing"`. Do NOT apply `imePadding()` to the parent column.

## Testing

JVM unit tests (76 total), no emulator required:
- `AgentEngineTest`: covers AgentEngine ↔ LlmEngine wiring (plain response, history forwarded, system instruction supplied) via a `CapturingLlm` subclass. Includes coverage of the audio+image variant (`run(audio, imageJpeg, …)`) — pass 1 stays audio-only, pass 2 routes through the image+text overload, and a null `imageJpeg` falls through to the existing text-pass-2 path. Tool dispatch itself is owned by the SDK now and is exercised on-device, not in JVM tests.
- `LlmEngineTest`: verifies the 44-byte WAV/RIFF header written by `LlmEngine.pcm16ToWav` — field values, byte-rate scaling with channel count, and payload placement.
- `TtsEngineTest`: covers `TtsEngine.extractSentences()` sentence-splitting edge cases, including CJK terminators.
- `BuiltinToolsTest` (in `tools/`): invokes `BuiltinTools().getCurrentTime()` / `calculate(...)` directly and asserts the returned `Map<String, *>` shape. Arithmetic parser edge cases (precedence, associativity, parens, unary minus, error paths) are embedded here.
- `MemoryStoreTest`: tier CRUD + persistence round-trips + `buildContext()` formatting. Uses `TemporaryFolder` to give each test a fresh storage dir; this is why `MemoryStore` exposes an internal `(File)` constructor alongside the public `(Context)` one.
- `MemoryToolsTest`: covers `rememberFact` / `forgetFact` / `noteThis` happy paths plus key normalization (lowercase + trim) and unknown-category fallback to `OTHER`. The `runBlocking` in the tool methods means tests can call them directly without `runTest`.
