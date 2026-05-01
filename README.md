# Voice Agent

On-device voice assistant for Android. Push-to-talk text mode uses Android `SpeechRecognizer`; voice-conversation mode feeds raw audio directly into Gemma's multimodal input (fully on-device, no cloud STT). An opt-in vision channel in voice-conversation mode lets the user ask spoken questions about the camera view ("what is this?") — a single CameraX frame is threaded into pass 2 of the agent loop alongside the transcript. On-device LLM is Gemma 4 E4B (default) via [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM), running on the device's GPU. TTS goes through a three-backend routing layer: [ElevenLabs](https://elevenlabs.io) cloud streaming (default when an API key is configured; set `ELEVENLABS_API_KEY` in `android/local.properties`), on-device [Kokoro-82M](https://huggingface.co/hexgrad/Kokoro-82M) ONNX for English (wired up but feature-flagged off via `RoutingTtsEngine.KOKORO_ENABLED = false`), and Android `TextToSpeech` as the fallback floor. Agentic tool-calling loop, tiered memory store, and a Compose chat UI. The underlying LLM is swappable at runtime via the in-app picker or at build time via `engine/ModelProfile.kt`.

> **Status:** early. Push-to-talk, text chat, and a hands-free voice-conversation mode (on-device transcription + optional camera input + TTS replies) work end-to-end on a Snapdragon 8 Elite. Barge-in works during both THINKING and SPEAKING: THINKING-phase interrupts cancel immediately; SPEAKING-phase interrupts are filtered by an on-device smart-turn classifier (backchannel vs. real interrupt), with a 2 s sustained-voicing fast-path as a fallback when the model file isn't present. iOS port is deferred.

## Hardware requirements

LLM inference uses LiteRT-LM's GPU/OpenCL backend. That means **Qualcomm Snapdragon only** for now — the runtime relies on `libOpenCL.so` from Qualcomm's vendor namespace. Verified device: Samsung Galaxy S26+ (Snapdragon 8 Elite). Other Snapdragon 8 Gen 2 / Gen 3 / Elite devices should work; non-Snapdragon devices (Tensor, Exynos, Dimensity) do not — see `CLAUDE.md` for the device matrix.

The APK is **arm64-v8a only**. Non-arm64 devices cannot install it.

The model itself is **not** bundled in the APK. You push it to the device once before first launch (see below). Default model is Gemma 4 E4B (~3.4 GB on disk); the smaller E2B variant (~2.4 GB) is also supported and selectable from the in-app picker.

## Repo layout

```
voice-agent/
  android/      # Kotlin / Jetpack Compose app
  docs/         # architecture diagrams (SVG)
  LICENSES/     # third-party license texts (fonts, vendored binaries)
  CLAUDE.md     # architecture, constraints, gotchas
  LICENSE       # Apache 2.0
  NOTICE        # third-party attribution
  README.md
```

## Build

Prereqs: Android Studio (bundles the JetBrains Runtime 21 needed by the Gradle daemon), Android SDK 36, a connected Snapdragon-class Android device.

```bash
cd android
~/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle :app:installDebug
```

The first build pulls down the Gradle wrapper and dependencies (~5 min on a cold cache). Subsequent incremental builds finish in seconds. See `CLAUDE.md` for full Gradle command syntax and a note on the JBR path override if your Android Studio isn't at `/Applications/Android Studio.app`.

### Push the model to the device

Download `gemma-4-E4B-it.litertlm` from Hugging Face (search `litert-community/gemma-4-E4B-it-litert-lm`), then:

```bash
adb push gemma-4-E4B-it.litertlm \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/
```

The app auto-loads the model from that path on launch. E2B is also supported; push it to the same directory and switch via the in-app model picker.

### Push the sentence encoder (optional, enables semantic memory retrieval)

Memory retrieval falls back to recency-only when the encoder isn't present. To enable semantic top-k retrieval over `rememberFact` entries:

```bash
# 1. Export the model to ONNX (one-time, on your laptop). Requires `pip install optimum[exporters] sentence-transformers`.
optimum-cli export onnx \
  --model sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2 \
  encoder_export/

# 2. Push the two files the runtime needs.
adb push encoder_export/model.onnx \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/model.onnx
adb push encoder_export/tokenizer.json \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/tokenizer.json
```

The encoder loads lazily on first use; restart the app after pushing. New `rememberFact` writes get embedded automatically; existing facts (including the JSON-migrated ones) are backfilled in the background once the encoder is loaded.

### Push the Kokoro English voice (optional, currently feature-flagged off)

The on-device Kokoro path is wired up but disabled by default — set `RoutingTtsEngine.KOKORO_ENABLED = true` in `voice/RoutingTtsEngine.kt` to re-enable. With the flag off, English routes to Android `TextToSpeech` like every other locale and the Kokoro init (model load + warm-up) is skipped entirely. With the flag on, pushing Kokoro-82M opts the English path over to an on-device ONNX voice model — runs fully on-device, no cloud. CJK and other non-English locales continue to use system TTS regardless of the flag.

```bash
# Kokoro acoustic model (~86 MB) and one voice from onnx-community/Kokoro-82M-v1.0-ONNX
adb push model.onnx \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/kokoro/model.onnx
adb push voices/af_heart.bin \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/kokoro/voices/af_heart.bin
adb push vocab.json \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/kokoro/vocab.json

# Phoneme dictionary (word → IPA; from lookbe/open-phonemizer-onnx or any
# compatible en_us phoneme dict keyed by language block)
adb push phoneme_dict.json \
  /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/kokoro/phoneme_dict.json
```

If any of those files are missing or fail to load, the routing layer silently falls back to `TextToSpeech` for English — same fail-open contract as the encoder. The routing decision is made at first-sentence language detection time, so English voice-mode replies pick Kokoro, Chinese / Japanese / etc. continue to use the system voice.

Light text normalization runs only on the Kokoro path (currencies, percentages, ordinals, abbreviations, URLs, etc.) — system TTS does its own. See `voice/EnglishTextNormalizer.kt` for scope.

## Test

```bash
cd android
~/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle testDebugUnitTest
```

211 JVM unit tests, no emulator or device required. Coverage areas: AgentEngine ↔ LlmEngine wiring (text, audio two-pass, audio+image two-pass), WAV header construction (LlmEngineTest), TTS sentence-splitting including clause-level chunking (SentenceExtractorTest), English text normalization for Kokoro (numbers, currencies, ordinals, time, year, abbreviations, URLs — EnglishTextNormalizerTest + EnglishNormalizerRealisticTest), Kokoro phoneme tokenizer, OOV G2P (KokoroPhonemizerOovTest), TTS routing layer (three-backend: ElevenLabs / Kokoro / System, per-turn sticky fallback, setOnDone forwarding — RoutingTtsEngineTest), ElevenLabs engine (blank-key fail-open, JSON body shape including default `eleven_v3` model id, idempotent setVoiceId / setModelId, carry-byte streaming for odd-byte chunked reads — ElevenLabsTtsEngineTest), arithmetic-tool parser, BuiltinTools shape, memory store tier CRUD, MemoryTools normalization, embedding index + semantic retrieval, JSON→Room migration. (Tool-call dispatch itself is owned by the LiteRT-LM SDK and is exercised on-device.)

## Architecture

See [`CLAUDE.md`](CLAUDE.md) for the full architectural overview, layer responsibilities, and the non-obvious constraints (Kotlin 2.3 requirement, GPU backend selection, 16 KB native-lib alignment, IME layout pattern, TTS threading rules, etc.).

## Third-party assets

This repo bundles two open-source fonts under the SIL Open Font License 1.1:

- **Inter** by Rasmus Andersson — `LICENSES/Inter-OFL.txt`
- **Fraunces** by Phaedra Charles — `LICENSES/Fraunces-OFL.txt`

It also vendors one binary into the source tree — `libc++_shared.so` (LLVM C++
runtime, Apache 2.0 + LLVM exceptions) — required by DJL's tokenizer JNI; see
[`LICENSES/libcxx_shared-NOTICE.md`](LICENSES/libcxx_shared-NOTICE.md) for
provenance and replacement instructions.

Runtime dependencies pulled via Gradle (LiteRT-LM, ONNX Runtime, android-vad,
Compose, Room, CameraX, kotlinx, DJL tokenizers, ML Kit Language ID,
JTransforms) are listed with their respective licenses in [`NOTICE`](NOTICE).
The model weights (Gemma 4, smart-turn, Kokoro, sentence encoder) are
**not** bundled in this repo or in the APK — they're downloaded and pushed
to the device by the developer; see [`NOTICE`](NOTICE) for upstream
attribution and licenses.

## License

Apache License 2.0 — see [`LICENSE`](LICENSE). Third-party attribution
lives in [`NOTICE`](NOTICE) and per-asset texts under [`LICENSES/`](LICENSES/).
