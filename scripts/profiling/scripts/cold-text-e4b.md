# Scenario: `cold-text-e4b`

| axis | value |
|---|---|
| input | push-to-talk text |
| vision | off |
| model | Gemma 4 E4B |
| memory | empty |
| encoder | absent |

Same conversation script as `cold-text-e2b.md`, only the model varies.
The pair is for comparing E2B vs E4B p50 latency for the same prompts —
the cross-scenario table in `summary.md` will show the deltas inline.

## Setup

1. In-app picker → Gemma 4 E4B. Restart app.
2. Encoder ONNX renamed to `.disabled`.
3. `setprop debug.va.preload_memory ""`.
4. Chat clear.
5. `am force-stop` + fresh launch.

## Conversation script

See `cold-text-e2b.md`. Same prompts, same order.

## Capture

```bash
adb logcat -d -s PROFILE > scripts/profiling/runs/cold-text-e4b-$(date +%Y%m%d-%H%M%S).log
```
