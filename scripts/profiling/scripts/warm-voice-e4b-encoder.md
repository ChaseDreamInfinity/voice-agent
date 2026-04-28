# Scenario: `warm-voice-e4b-encoder`

| axis | value |
|---|---|
| input | voice-conversation |
| vision | off |
| model | Gemma 4 E4B |
| memory | warm |
| encoder | present |

Voice equivalent of `warm-text-e4b-encoder`. Stresses the same memory
+ encoder paths but through the two-pass audio pipeline so the
LLM-side cost dominates the per-turn latency, not memory retrieval.
Pair with `cold-voice-e4b` to see the warm-memory delta in voice mode.

## Setup

1. In-app picker → Gemma 4 E4B. Restart app.
2. Encoder ONNX in place.
3. `adb shell setprop debug.va.preload_memory true`
4. Chat clear.
5. `am force-stop` + fresh launch.
6. Tap voice-conversation toggle. Camera off.

## Conversation script

Speak each line aloud.

1. "What time is it?"
2. "What's twenty-three times forty-seven?"
3. "Tell me about my project."
4. "What languages do I speak?"
5. "Remember that I prefer concise answers."
6. "What did I tell you about my answer-style preference?"
7. Pause 10 s, then say "Are you still there?"

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/warm-voice-e4b-encoder-$(date +%Y%m%d-%H%M%S).log
```
