# Profiling capture protocol

Tooling to characterize the voice-agent pipeline across modes (latency +
memory) using the structured `PROFILE.*` lines emitted by
`engine/profiling/Profiler.kt`. Logcat-only — no microbenchmark module,
no Macrobenchmark APK.

## Prereqs

- Debug APK installed (`gradle :app:installDebug`). `BuildConfig.PROFILE_ENABLED`
  is `true` only on debug, so release builds emit no PROFILE lines.
- Connected Snapdragon device (S26+ is the dev target).
- Model files pushed to `/sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/`
  for the variants you'll switch between (E2B, E4B).

## Scenarios

Seven curated scenarios, defined in `scripts/<scenario>.md`. Each script
covers 6–8 turns: short ask, long ask, multi-clause sentence, tool call,
memory write, memory read, silence/timeout. Repeat 3× per scenario; the
summarizer's p50/p90/p99 stack across all reps for the same scenario id.

| # | Name | Input | Vision | Model | Memory | Encoder |
|---|---|---|---|---|---|---|
| 1 | `cold-text-e2b` | PTT | off | E2B | empty | absent |
| 2 | `cold-text-e4b` | PTT | off | E4B | empty | absent |
| 3 | `cold-voice-e4b` | voice | off | E4B | empty | absent |
| 4 | `cold-voice-vision-e4b` | voice | on | E4B | empty | absent |
| 5 | `warm-text-e4b-encoder` | PTT | off | E4B | warm | present |
| 6 | `warm-voice-e4b-encoder` | voice | off | E4B | warm | present |
| 7 | `model-swap-e2b-to-e4b` | PTT | off | E2B → E4B | warm | present |

### Setup mechanics per axis

- **Model**: switch via the in-app picker (top of the chat screen). Choice
  persists in `SharedPreferences`; restart the app between scenarios that
  change it so the cold-start anchors fire fresh.
- **Vision**: toggle the camera button while in voice-conversation mode.
- **Warm memory state**: `adb shell setprop debug.va.preload_memory true`,
  then launch. The debug-only fixture loader (`WarmMemoryFixture` in
  `app/src/debug/.../profiling/`) seeds 50 facts + 5 episodes from
  `app/src/debug/assets/profiling/warm_memory.json` once per process.
  Clear with `adb shell setprop debug.va.preload_memory ""` and a chat
  clear (which calls `MemoryStore.startSession()` whose GC sweeps).
- **Encoder presence**: rename `<filesDir>/embeddings/model.onnx` to
  `model.onnx.disabled` between cold/warm runs:

  ```bash
  adb shell mv \
    /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/model.onnx \
    /sdcard/Android/data/io.github.chasedreaminfinity.voiceagent/files/embeddings/model.onnx.disabled
  ```

## Capture (per scenario, per rep)

```bash
SCENARIO=cold-text-e4b
TS=$(date +%Y%m%d-%H%M%S)

# Force a fresh process so the cold-start anchors fire.
adb shell am force-stop io.github.chasedreaminfinity.voiceagent
adb logcat -c
adb shell am start -n io.github.chasedreaminfinity.voiceagent/.MainActivity

# … run the scripted conversation from scripts/<scenario>.md …

adb logcat -d -s PROFILE > scripts/profiling/runs/${SCENARIO}-${TS}.log
```

## Summarize

```bash
cd scripts/profiling
python3 summarize.py runs/cold-text-e4b-*.log runs/cold-voice-e4b-*.log
# … etc.
```

Outputs land in `out/`:
- `latency.csv` — every PROFILE.LATENCY line, with mode columns split out.
- `memory.csv`  — every PROFILE.MEM line.
- `events.csv`  — every PROFILE.EVENT line.
- `summary.md`  — per-scenario tables + cross-scenario p50 comparison
                  (the at-a-glance read).

Pass multiple files for the same scenario id (e.g. three reps) — the
summarizer aggregates them. Pass files from different scenarios in one
run to get the comparison table populated for those cells.

## What gets measured

`engine/profiling/Profiler.kt` is the single emit surface. Three line
shapes:

```
PROFILE.LATENCY phase=<phase> mode=<csv> turn=<id|-> ms=<n>
PROFILE.EVENT   name=<name>   mode=<csv> turn=<id|-> [<kv pairs>]
PROFILE.MEM     label=<label> mode=<csv> turn=<id|-> pssKb=... privateDirtyKb=... ...
```

`mode=` carries `input=text|voice,vision=on|off,model=e2b|e4b,mem=cold|warm,enc=absent|present`.

The seven memory snapshot anchors (`Profiler.memSnapshot`):
1. `app.onCreate` — once per process.
2. `model.loaded` — once per `LlmEngine.initialize`.
3. `model.firstInferenceComplete` — once per engine instance.
4. `voice.entered` — every voice-mode entry.
5. `camera.bound` — every camera enable.
6. `turn.5.complete` — once per session at the 5-turn mark.
7. `idle.return` — every 5th turn after TTS finishes.

Latency phases worth knowing (full list in `Profiler.kt` call sites):
`llm.initialize`, `llm.ttft.text|audio|imageText`, `agent.pass1.transcribe`,
`agent.pass2.reply|replyImage`, `agent.run.text`, `agent.composeSystemInstruction`,
`mem.buildContext`, `mem.recallFacts`, `mem.encode.write`,
`encoder.load`, `encoder.encode`, `tool.<name>`, `tts.system.initialize`,
`audio.record.init`, `audio.aec.init`, `audio.vad.init`, `audio.routing.acquire|release`,
`camera.bind`, `camera.captureBest`.

## systrace / perfetto on release builds

`<profileable android:shell="true">` in the manifest lets `adb shell perfetto`
attach to any build. Useful when the structured logs aren't enough — e.g.
to see frame timing or thread-state breakdowns alongside the PROFILE
lines.

```bash
adb shell perfetto -c - --txt -o /data/misc/perfetto-traces/voice.trace <<'EOF'
buffers: { size_kb: 65536 }
data_sources: { config: { name: "linux.ftrace" ftrace_config: { ftrace_events: "sched/sched_switch" atrace_apps: "io.github.chasedreaminfinity.voiceagent" } } }
duration_ms: 30000
EOF
adb pull /data/misc/perfetto-traces/voice.trace
# open in https://ui.perfetto.dev
```

## Pre-Play-Store cleanup

Before any public release, remove the `<profileable>` tag from
`AndroidManifest.xml` (or move it to `app/src/debug/AndroidManifest.xml`
so it merges only on debug builds). Profileable + a release APK lets a
local-shell adversary attach systrace to the user's process.
