# Scenario: `cold-voice-vision-e4b`

| axis | value |
|---|---|
| input | voice-conversation |
| vision | **on** |
| model | Gemma 4 E4B |
| memory | empty |
| encoder | absent |

Voice mode + camera on. Exercises `camera.bind`, `camera.captureBest`,
and the `agent.pass2.replyImage` reply path. The camera frame is
captured per-turn at VAD endpoint, so each turn's first-audio latency
folds in burst capture (~300–600 ms) + image-prefill cost on the LLM.

## Setup

1. In-app picker → Gemma 4 E4B. Restart app.
2. Encoder ONNX renamed to `.disabled`.
3. `setprop debug.va.preload_memory ""`.
4. Chat clear.
5. `am force-stop` + fresh launch.
6. Tap voice-conversation toggle.
7. Tap camera toggle. Verify preview renders. Wait for `camera.bound`
   log line.

## Conversation script

Point the camera at something visible (a notebook, a coffee mug,
your laptop) and speak each line. Don't change the framing mid-turn —
the captured frame is the one in view at VAD endpoint.

1. "What is this?"
2. "Tell me three things about what you see."
3. "If I had to describe this to a child, what would I say?"
4. "What time is it?" (forces a non-vision turn — vision channel is
   per-turn but the LLM still gets the captured image)
5. "Please remember that my favorite cuisine is Thai."
6. "What did I tell you about my food preferences?"

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/cold-voice-vision-e4b-$(date +%Y%m%d-%H%M%S).log
```
