# Scenario: `cold-text-e2b`

| axis | value |
|---|---|
| input | push-to-talk text |
| vision | off |
| model | Gemma 4 E2B |
| memory | empty |
| encoder | absent |

## Setup

1. In-app picker → Gemma 4 E2B. Restart app.
2. Encoder ONNX renamed to `.disabled` (see README).
3. `setprop debug.va.preload_memory ""` (ensure no warm fixture).
4. Chat clear (sweeps any prior session, resets turn counter).
5. `adb shell am force-stop` + fresh launch — captures `app.onCreate`
   and `model.loaded` anchors.

## Conversation script

Run each line as a separate text turn (type, send, wait for full reply).

1. **Short ask** — "What time is it?"
2. **Tool call** — "What's 23 times 47?" (exercises `tool.calculate`)
3. **Long ask** — "Explain how a transformer-based language model works in two paragraphs."
4. **Multi-clause** — "I'm planning a trip, maybe to Iceland or Norway, sometime next spring; what should I pack?"
5. **Memory write** — "Please remember that my favorite cuisine is Thai." (exercises `tool.rememberFact`)
6. **Memory read** — "What did I tell you about my food preferences?" (exercises `tool.recallFact`)
7. **Silence** — pause 10 s, then send "Are you still there?" (sanity check, idle path).

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/cold-text-e2b-$(date +%Y%m%d-%H%M%S).log
```
