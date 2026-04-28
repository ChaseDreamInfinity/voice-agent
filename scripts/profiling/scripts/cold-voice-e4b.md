# Scenario: `cold-voice-e4b`

| axis | value |
|---|---|
| input | voice-conversation |
| vision | off |
| model | Gemma 4 E4B |
| memory | empty |
| encoder | absent |

Voice-mode equivalent of `cold-text-e4b`. Exercises the
`agent.pass1.transcribe` + `agent.pass2.reply` two-pass path that
text mode skips.

## Setup

1. In-app picker → Gemma 4 E4B. Restart app.
2. Encoder ONNX renamed to `.disabled`.
3. `setprop debug.va.preload_memory ""`.
4. Chat clear.
5. `am force-stop` + fresh launch.
6. After model loads, tap the voice-conversation toggle. Wait for
   `voice.entered` log line (visible under `adb logcat -s PROFILE`).
7. **Camera off** — do not toggle the camera button.

## Conversation script

Speak each line aloud. Wait for the reply to finish before the next
turn (mid-TTS barge-in is disabled in this build, see CLAUDE.md).

1. "What time is it?"
2. "What's twenty-three times forty-seven?"
3. "Explain how a transformer-based language model works in two paragraphs."
4. "I'm planning a trip, maybe to Iceland or Norway, sometime next spring; what should I pack?"
5. "Please remember that my favorite cuisine is Thai."
6. "What did I tell you about my food preferences?"
7. Pause 10 s, then say "Are you still there?"

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/cold-voice-e4b-$(date +%Y%m%d-%H%M%S).log
```
