# Scenario: `model-swap-e2b-to-e4b`

| axis | value |
|---|---|
| input | push-to-talk text |
| vision | off |
| model | Gemma 4 E2B → E4B mid-session |
| memory | warm |
| encoder | present |

Exercises the in-place model switch path. `chat.switchModel` wraps
`llm.close()` + `Models.current = profile` + `llm.initialize(newPath)`,
so the second `model.loaded` mem snapshot fires after the swap.
Useful for spotting GPU shader-cache reuse (or non-reuse) and for
measuring the 30–90s shader recompile on the cold E4B path.

## Setup

1. In-app picker → Gemma 4 **E2B**. Restart app.
2. Encoder ONNX in place.
3. `adb shell setprop debug.va.preload_memory true`
4. Chat clear.
5. `am force-stop` + fresh launch — first `model.loaded` anchor for E2B.

## Conversation script

1. (E2B) "What time is it?"
2. (E2B) "What's twenty-three times forty-seven?"
3. (E2B) "Tell me about my project."
4. **In-app picker → Gemma 4 E4B.** Wait for the chat to re-enable.
   The second `model.loaded` mem snapshot fires here, plus a
   `chat.switchModel` latency line. The turn counter resets via
   `clearMessages` is NOT triggered by the swap (history is cleared
   inside `switchModel` directly), so prior `turn.5.complete` state
   carries forward.
5. (E4B) "What languages do I speak?"
6. (E4B) "Remember that I prefer concise answers."
7. (E4B) "What did I tell you about my answer-style preference?"

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/model-swap-e2b-to-e4b-$(date +%Y%m%d-%H%M%S).log
```
