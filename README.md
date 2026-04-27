# Voice Agent

On-device voice assistant for Android. Push-to-talk text mode uses Android `SpeechRecognizer`; voice-conversation mode feeds raw audio directly into Gemma's multimodal input (fully on-device, no cloud STT). An opt-in vision channel in voice-conversation mode lets the user ask spoken questions about the camera view ("what is this?") — a single CameraX frame is threaded into pass 2 of the agent loop alongside the transcript. On-device LLM is Gemma 4 E4B (default) via [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM), running on the device's GPU. Agentic tool-calling loop, tiered memory store, and a Compose chat UI. The underlying model is swappable at runtime via the in-app picker or at build time via `engine/ModelProfile.kt`.

> **Status:** early. Push-to-talk, text chat, and a hands-free voice-conversation mode (on-device transcription + optional camera input + TTS replies + barge-in) work end-to-end on a Snapdragon 8 Elite. Barge-in uses `VOICE_COMMUNICATION` HAL-level AEC + best-effort software `AcousticEchoCanceler`; per-phase VAD threshold tuning is the next step. iOS port is deferred.

## Hardware requirements

LLM inference uses LiteRT-LM's GPU/OpenCL backend. That means **Qualcomm Snapdragon only** for now — the runtime relies on `libOpenCL.so` from Qualcomm's vendor namespace. Verified device: Samsung Galaxy S26+ (Snapdragon 8 Elite). Other Snapdragon 8 Gen 2 / Gen 3 / Elite devices should work; non-Snapdragon devices (Tensor, Exynos, Dimensity) do not — see `CLAUDE.md` for the device matrix.

The model itself is **not** bundled in the APK. You push it to the device once before first launch (see below). Default model is Gemma 4 E4B (~3.4 GB on disk); the smaller E2B variant (~2.4 GB) is also supported and selectable from the in-app picker.

## Repo layout

```
voice-agent/
  android/      # Kotlin / Jetpack Compose app
  ios/          # (future) Swift port
  shared/       # (future) cross-platform assets
  LICENSES/     # third-party license texts (fonts)
  CLAUDE.md     # architecture, constraints, gotchas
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

## Test

```bash
cd android
~/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle testDebugUnitTest
```

57 JVM unit tests, no emulator or device required. Coverage areas: AgentEngine ↔ LlmEngine wiring (text, audio two-pass, audio+image two-pass), WAV header construction (LlmEngineTest), TTS sentence-splitting (including CJK), arithmetic-tool parser, BuiltinTools shape, memory store tier CRUD, MemoryTools normalization. (Tool-call dispatch itself is owned by the LiteRT-LM SDK and is exercised on-device.)

## Architecture

See [`CLAUDE.md`](CLAUDE.md) for the full architectural overview, layer responsibilities, and the non-obvious constraints (Kotlin 2.3 requirement, GPU backend selection, 16 KB native-lib alignment, IME layout pattern, TTS threading rules, etc.).

## Third-party assets

This repo bundles two open-source fonts under the SIL Open Font License 1.1:

- **Inter** by Rasmus Andersson — `LICENSES/Inter-OFL.txt`
- **Fraunces** by Phaedra Charles — `LICENSES/Fraunces-OFL.txt`

LiteRT-LM and android-vad are pulled as Gradle dependencies; their licenses apply.

## License

(To be added — picking a license is on the short-term TODO. Until then, all rights reserved.)
