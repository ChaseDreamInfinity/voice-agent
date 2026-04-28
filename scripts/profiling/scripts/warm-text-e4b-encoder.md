# Scenario: `warm-text-e4b-encoder`

| axis | value |
|---|---|
| input | push-to-talk text |
| vision | off |
| model | Gemma 4 E4B |
| memory | **warm** (50 facts + 5 episodes) |
| encoder | **present** |

Exercises the `mem.buildContext` + `mem.recallFacts` + `encoder.encode`
costs that the cold scenarios bypass (recency-only retrieval). Pair
with `cold-text-e4b` to isolate the memory-tier overhead.

## Setup

1. In-app picker → Gemma 4 E4B. Restart app.
2. Encoder ONNX in place (rename `.disabled` back if needed):
   ```bash
   adb shell mv \
     /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/model.onnx.disabled \
     /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/model.onnx
   ```
3. `adb shell setprop debug.va.preload_memory true`
4. Chat clear (resets turn counter; the warm fixture loads on the
   next process start, not on chat clear).
5. `am force-stop` + fresh launch — `WarmMemoryFixture` populates
   the store with the 50-fact + 5-episode bundle.

## Conversation script

The warm-fixture facts are deliberately neutral; biasing prompts
toward them will exercise semantic recall on the encoder.

1. "What time is it?"
2. "What's twenty-three times forty-seven?"
3. "Tell me about my project."
4. "What languages do I speak?"
5. "Remember that I prefer concise answers."
6. "What did I just tell you about my answer-style preference?"
7. Pause 10 s, then "Are you still there?"

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/warm-text-e4b-encoder-$(date +%Y%m%d-%H%M%S).log
```
