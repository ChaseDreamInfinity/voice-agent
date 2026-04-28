#!/usr/bin/env python3
"""Build the profiling report with plots from out/*.csv.

Reads `out/latency.csv`, `out/memory.csv`, `out/events.csv` (produced by
`summarize.py`) and emits:
  - `out/figures/*.png` — comparison plots
  - `out/report.md`     — executive report with embedded figures + tables
"""

from __future__ import annotations

import re
from pathlib import Path

import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

OUT = Path(__file__).resolve().parent / "out"
FIG = OUT / "figures"
FIG.mkdir(parents=True, exist_ok=True)

# Map raw scenario filenames → short labels for charts/tables. Order
# defines the column order in cross-scenario plots/tables.
SCENARIOS = {
    "cold-text-e4b-walkthrough": "text-E4B",
    "cold-text-e2b-walkthrough": "text-E2B",
    "cold-voice-e4b-walkthrough": "voice-E4B",
    "cold-voice-vision-e4b-walkthrough": "vision-E4B",
}
COLORS = {
    "text-E4B":  "#3b82f6",  # blue
    "text-E2B":  "#22c55e",  # green
    "voice-E4B": "#f59e0b",  # amber
    "vision-E4B":"#ef4444",  # red
}

# Phases worth surfacing in the per-phase comparison chart. Ordered by
# pipeline position (input → memory → LLM → TTS).
COMPARE_PHASES = [
    "agent.pass1.transcribe",
    "agent.composeSystemInstruction",
    "encoder.encode",
    "agent.run.text",
    "agent.pass2.reply",
    "agent.pass2.replyImage",
    "tool.rememberFact",
    "audio.routing.acquire",
    "camera.captureBest",
]

EVENT_PHASES = [
    "llm.ttft.text",
    "llm.ttft.audio",
    "llm.ttft.imageText",
    "chat.firstSpeakMs",
    "tts.system.utterance",
]

ANCHOR_ORDER = [
    "app.onCreate",
    "model.loaded",
    "voice.entered",
    "camera.bound",
    "model.firstInferenceComplete",
    "turn.5.complete",
    "idle.return",
]


def load() -> tuple[pd.DataFrame, pd.DataFrame, pd.DataFrame]:
    lat = pd.read_csv(OUT / "latency.csv")
    mem = pd.read_csv(OUT / "memory.csv")
    evt = pd.read_csv(OUT / "events.csv")
    lat["ms"] = pd.to_numeric(lat["ms"], errors="coerce")
    mem["pssKb"] = pd.to_numeric(mem["pssKb"], errors="coerce")
    mem["availMb"] = pd.to_numeric(mem["availMb"], errors="coerce")
    mem["uptimeMs"] = pd.to_numeric(mem["uptimeMs"], errors="coerce")
    return lat, mem, evt


def event_ms(evt: pd.DataFrame, name: str, scenario: str) -> pd.Series:
    """Pull `ms=<n>` out of the trailing kv string for a given event/scenario."""
    sub = evt[(evt["name"] == name) & (evt["scenario"] == scenario)]
    if sub.empty:
        return pd.Series(dtype=float)
    return sub["kv"].astype(str).str.extract(r"ms=(\d+)", expand=False).astype(float).dropna()


def percentile(series: pd.Series, p: float) -> float:
    return float(series.quantile(p / 100)) if not series.empty else float("nan")


def fmt_ms(v: float) -> str:
    if pd.isna(v):
        return "—"
    if v >= 1000:
        return f"{v / 1000:.2f}s"
    return f"{v:.0f}"


# --- Plots --------------------------------------------------------------------


def plot_first_speak(evt: pd.DataFrame) -> Path:
    """Bar chart: median + max chat.firstSpeakMs per scenario (where available),
    falling back to llm.ttft.text p50 for text-mode scenarios."""
    fig, ax = plt.subplots(figsize=(7, 3.5), dpi=140)
    rows = []
    for sc_raw, label in SCENARIOS.items():
        first = event_ms(evt, "chat.firstSpeakMs", sc_raw)
        if first.empty:
            # Text-mode scenarios don't emit chat.firstSpeakMs from voice
            # paths; use llm.ttft.text p50 as the analog (time from
            # stream-start to first text token).
            first = event_ms(evt, "llm.ttft.text", sc_raw)
        if first.empty:
            continue
        rows.append((label, first.median() / 1000, first.max() / 1000))

    labels = [r[0] for r in rows]
    p50 = [r[1] for r in rows]
    pmax = [r[2] for r in rows]
    x = np.arange(len(labels))
    width = 0.38

    bars1 = ax.bar(x - width/2, p50, width, label="p50",
                   color=[COLORS[l] for l in labels])
    bars2 = ax.bar(x + width/2, pmax, width, label="max",
                   color=[COLORS[l] for l in labels], alpha=0.5)

    for b, v in zip(bars1, p50):
        ax.text(b.get_x() + b.get_width()/2, v + 0.15, f"{v:.1f}s", ha="center", fontsize=8)
    for b, v in zip(bars2, pmax):
        ax.text(b.get_x() + b.get_width()/2, v + 0.15, f"{v:.1f}s", ha="center", fontsize=8)

    ax.set_xticks(x)
    ax.set_xticklabels(labels)
    ax.set_ylabel("seconds")
    ax.set_title("Time-to-first-audible-reply (chat.firstSpeakMs / llm.ttft.text)")
    ax.legend(loc="upper left")
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.grid(axis="y", linestyle=":", alpha=0.4)

    out = FIG / "01_first_speak.png"
    fig.tight_layout()
    fig.savefig(out)
    plt.close(fig)
    return out


def plot_phase_p50(lat: pd.DataFrame) -> Path:
    """Grouped bars: p50 ms for the load-bearing phases, by scenario."""
    fig, ax = plt.subplots(figsize=(11, 5), dpi=140)
    width = 0.20

    p50_by_sc: dict[str, list[float]] = {}
    for sc_raw, label in SCENARIOS.items():
        vals = []
        for ph in COMPARE_PHASES:
            sub = lat[(lat["scenario"] == sc_raw) & (lat["phase"] == ph)]["ms"].dropna()
            vals.append(percentile(sub, 50) if not sub.empty else np.nan)
        p50_by_sc[label] = vals

    x = np.arange(len(COMPARE_PHASES))
    for i, (label, vals) in enumerate(p50_by_sc.items()):
        offset = (i - 1.5) * width
        ax.bar(x + offset, [(v / 1000 if not np.isnan(v) else 0) for v in vals],
               width, label=label, color=COLORS[label])

    ax.set_xticks(x)
    ax.set_xticklabels(COMPARE_PHASES, rotation=30, ha="right")
    ax.set_ylabel("seconds (p50)")
    ax.set_title("Per-phase p50 latency by scenario")
    ax.legend(loc="upper right")
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.grid(axis="y", linestyle=":", alpha=0.4)

    out = FIG / "02_phase_p50.png"
    fig.tight_layout()
    fig.savefig(out)
    plt.close(fig)
    return out


def plot_voice_breakdown(lat: pd.DataFrame, evt: pd.DataFrame) -> Path:
    """Stacked bar: where time goes per voice turn (transcribe + ttft + tts)."""
    fig, ax = plt.subplots(figsize=(8, 4), dpi=140)
    voice_scs = ["cold-voice-e4b-walkthrough", "cold-voice-vision-e4b-walkthrough"]
    voice_lbls = ["voice-E4B", "vision-E4B"]

    components: dict[str, list[float]] = {
        "transcribe (pass 1)": [],
        "TTFT (pass 2)": [],
        "TTS playback (sum)": [],
    }
    chat_first: list[float] = []
    for sc in voice_scs:
        t1 = lat[(lat["scenario"] == sc) & (lat["phase"] == "agent.pass1.transcribe")]["ms"].median()
        ttft_name = "llm.ttft.imageText" if "vision" in sc else "llm.ttft.text"
        ttft = event_ms(evt, ttft_name, sc).median()
        utts = event_ms(evt, "tts.system.utterance", sc)
        # tts playback per turn ≈ count_per_turn × p50, but easier
        # proxy: total tts utterance time / number of turns, picked
        # from chat.firstSpeakMs n.
        n_turns = len(event_ms(evt, "chat.firstSpeakMs", sc))
        per_turn_tts = (utts.sum() / n_turns / 1000) if (n_turns and not utts.empty) else 0.0
        components["transcribe (pass 1)"].append(t1 / 1000)
        components["TTFT (pass 2)"].append(ttft / 1000)
        components["TTS playback (sum)"].append(per_turn_tts)
        chat_first.append(event_ms(evt, "chat.firstSpeakMs", sc).median() / 1000)

    bottoms = np.zeros(len(voice_lbls))
    palette = ["#1d4ed8", "#dc2626", "#16a34a"]
    for (cname, vals), color in zip(components.items(), palette):
        ax.bar(voice_lbls, vals, bottom=bottoms, label=cname, color=color, alpha=0.85)
        for i, v in enumerate(vals):
            if v > 0.3:
                ax.text(i, bottoms[i] + v / 2, f"{v:.1f}s", ha="center", va="center",
                        fontsize=9, color="white")
        bottoms += np.array(vals)

    # Mark the user-felt firstSpeakMs threshold inline
    for i, fv in enumerate(chat_first):
        ax.scatter(i, fv, marker="*", s=200, color="black", zorder=5)
        ax.text(i, fv + 0.4, f"chat.firstSpeakMs\n{fv:.1f}s", ha="center", fontsize=8)

    ax.set_ylabel("seconds")
    ax.set_title("Voice-mode per-turn time accounting (median)")
    ax.legend(loc="upper left")
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.grid(axis="y", linestyle=":", alpha=0.4)

    out = FIG / "03_voice_breakdown.png"
    fig.tight_layout()
    fig.savefig(out)
    plt.close(fig)
    return out


def plot_memory(mem: pd.DataFrame) -> Path:
    """One subplot per scenario, anchors along x. Bar = system free memory
    in MB (left axis); line = process PSS in MB (right axis). Both axes
    in MB so the eye doesn't have to convert. PSS is essentially flat,
    sysAvail is the dominant signal — exactly the point we want to make
    about GPU-resident memory being invisible to PSS."""
    scs = list(SCENARIOS.keys())
    fig, axes = plt.subplots(2, 2, figsize=(11, 6.5), dpi=140, sharey=False)
    axes = axes.flatten()
    for ax, sc_raw in zip(axes, scs):
        label = SCENARIOS[sc_raw]
        sub = mem[mem["scenario"] == sc_raw].sort_values("uptimeMs")
        if sub.empty:
            ax.set_title(f"{label} (no data)")
            ax.axis("off")
            continue
        x = np.arange(len(sub))
        ax.bar(x, sub["availMb"].values, color=COLORS[label], alpha=0.8,
               label="system free (MB)")
        ax.set_xticks(x)
        ax.set_xticklabels([_short(l) for l in sub["label"].values],
                           rotation=20, ha="right", fontsize=8)
        ax.set_ylabel("system free memory (MB)")
        ax.set_title(label)
        # Annotate bars with their MB values so the magnitude is legible
        for xi, v in zip(x, sub["availMb"].values):
            ax.text(xi, v + max(50, sub["availMb"].max() * 0.02),
                    f"{int(v):,}", ha="center", fontsize=7, color="#374151")

        ax2 = ax.twinx()
        pss_mb = sub["pssKb"].values / 1024
        ax2.plot(x, pss_mb, marker="o", color="black", linewidth=1.2,
                 label="process PSS (MB)")
        ax2.set_ylabel("process PSS (MB)", color="black")
        ax2.set_ylim(0, max(150, pss_mb.max() * 1.3))
        ax.spines["top"].set_visible(False)
        ax2.spines["top"].set_visible(False)
        ax.grid(axis="y", linestyle=":", alpha=0.4)

    fig.suptitle("Memory by anchor — bars: system free (MB, left) · line: process PSS (MB, right)",
                 fontsize=11)
    out = FIG / "04_memory.png"
    fig.tight_layout(rect=(0, 0, 1, 0.96))
    fig.savefig(out)
    plt.close(fig)
    return out


def _short(label: str) -> str:
    return {
        "app.onCreate": "onCreate",
        "model.loaded": "model.loaded",
        "voice.entered": "voice",
        "camera.bound": "camera",
        "model.firstInferenceComplete": "firstInfer",
        "turn.5.complete": "turn.5",
        "idle.return": "idle",
    }.get(label, label)


def plot_ttft_distribution(evt: pd.DataFrame) -> Path:
    """Box-and-whisker style strip plot of TTFT distributions per scenario.
    Uses the relevant ttft.* event for each."""
    fig, ax = plt.subplots(figsize=(8, 4), dpi=140)
    rows = []
    for sc_raw, label in SCENARIOS.items():
        # Pick the most-relevant ttft for the scenario
        if "vision" in sc_raw:
            data = event_ms(evt, "llm.ttft.imageText", sc_raw)
        elif "voice" in sc_raw:
            data = event_ms(evt, "llm.ttft.text", sc_raw)
        else:
            data = event_ms(evt, "llm.ttft.text", sc_raw)
        if not data.empty:
            rows.append((label, data.values))

    labels = [r[0] for r in rows]
    data = [r[1] / 1000 for r in rows]
    bp = ax.boxplot(data, labels=labels, patch_artist=True, widths=0.5, showmeans=True)
    for patch, lbl in zip(bp["boxes"], labels):
        patch.set_facecolor(COLORS[lbl])
        patch.set_alpha(0.7)
    ax.set_ylabel("seconds")
    ax.set_title("LLM time-to-first-token distribution\n(text+voice scenarios: ttft.text; vision: ttft.imageText)")
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.grid(axis="y", linestyle=":", alpha=0.4)

    out = FIG / "05_ttft_distribution.png"
    fig.tight_layout()
    fig.savefig(out)
    plt.close(fig)
    return out


# --- Tables -------------------------------------------------------------------


def headline_table(lat: pd.DataFrame, evt: pd.DataFrame) -> str:
    rows: list[list[str]] = []
    metrics = [
        ("agent.pass1.transcribe p50",     "phase",  "agent.pass1.transcribe", 50),
        ("agent.run.text p50",             "phase",  "agent.run.text",         50),
        ("agent.pass2.reply p50",          "phase",  "agent.pass2.reply",      50),
        ("agent.pass2.replyImage p50",     "phase",  "agent.pass2.replyImage", 50),
        ("llm.ttft.text p50",              "event",  "llm.ttft.text",          50),
        ("llm.ttft.audio p50",             "event",  "llm.ttft.audio",         50),
        ("llm.ttft.imageText p50",         "event",  "llm.ttft.imageText",     50),
        ("chat.firstSpeakMs p50",          "event",  "chat.firstSpeakMs",      50),
        ("chat.firstSpeakMs max",          "event",  "chat.firstSpeakMs",     100),
        ("encoder.encode p50",             "phase",  "encoder.encode",         50),
        ("mem.buildContext p50",           "phase",  "mem.buildContext",       50),
        ("camera.captureBest p50",         "phase",  "camera.captureBest",     50),
    ]
    header = ["metric"] + list(SCENARIOS.values())
    sep = ["---"] * len(header)
    rows.append(header)
    rows.append(sep)
    for name, kind, key, pct in metrics:
        row = [name]
        for sc_raw in SCENARIOS:
            if kind == "phase":
                series = lat[(lat["scenario"] == sc_raw) & (lat["phase"] == key)]["ms"].dropna()
            else:
                series = event_ms(evt, key, sc_raw)
            row.append(fmt_ms(percentile(series, pct)) if not series.empty else "—")
        rows.append(row)
    return "\n".join("| " + " | ".join(r) + " |" for r in rows)


def memory_table(mem: pd.DataFrame) -> str:
    """Render the per-anchor memory table with all values normalized to MB
    so the reader doesn't have to convert mentally. The PSS/Java/native
    columns are device-process metrics; sysAvail is system-wide free
    memory (drops as the LLM consumes GPU memory invisible to PSS)."""
    rows = [
        ["scenario", "anchor",
         "sysAvail (MB)", "Δ sysAvail (MB)",
         "PSS (MB)", "Java heap (MB)", "Native heap (MB)"],
        ["---"] * 7,
    ]
    for sc_raw, label in SCENARIOS.items():
        sub = mem[mem["scenario"] == sc_raw].sort_values("uptimeMs").reset_index(drop=True)
        if sub.empty:
            continue
        baseline = float(sub["availMb"].iloc[0]) if pd.notna(sub["availMb"].iloc[0]) else None
        for _, r in sub.iterrows():
            avail = float(r["availMb"]) if pd.notna(r["availMb"]) else None
            delta = (avail - baseline) if (avail is not None and baseline is not None) else None
            rows.append([
                label,
                str(r["label"]),
                f"{avail:,.0f}" if avail is not None else "—",
                (f"{delta:+,.0f}" if delta is not None else "—"),
                f"{r['pssKb'] / 1024:.1f}" if pd.notna(r["pssKb"]) else "—",
                f"{r['javaHeapKb'] / 1024:.1f}" if pd.notna(r["javaHeapKb"]) else "—",
                f"{r['nativeHeapKb'] / 1024:.1f}" if pd.notna(r["nativeHeapKb"]) else "—",
            ])
    return "\n".join("| " + " | ".join(r) + " |" for r in rows)


# --- Report -------------------------------------------------------------------


REPORT_TEMPLATE = """# Voice Agent profiling baseline

_Pre-optimization snapshot, captured on the dev target (Samsung S26+, Snapdragon 8 Elite, debug build with `BuildConfig.PROFILE_ENABLED = true`)._

## What this is

Four scripted scenarios run against the v1 instrumentation pass that landed today (`engine/profiling/Profiler.kt` + 12 file wraps + 7 memory anchors). Same 6–7 user prompts per scenario, same prompts across the three text/voice text scenarios for direct comparison. Numbers are p50 unless noted; `n` per phase is small (one rep per scenario), so treat distributions as directional rather than statistically settled.

| # | Scenario | Input | Vision | Model |
|---|---|---|---|---|
| 1 | `cold-text-e4b` | push-to-talk text | off | E4B |
| 2 | `cold-text-e2b` | push-to-talk text | off | E2B |
| 3 | `cold-voice-e4b` | voice-conversation | off | E4B |
| 4 | `cold-voice-vision-e4b` | voice-conversation | **on** | E4B |

`warm-*` and `model-swap` scenarios are deferred — the cold cells are enough to surface the load-bearing hot paths.

## Headline metrics

{headline_table}

![first-speak comparison](figures/01_first_speak.png)

## Where time goes

![per-phase p50](figures/02_phase_p50.png)

![voice mode breakdown](figures/03_voice_breakdown.png)

## TTFT distribution

![TTFT distribution](figures/05_ttft_distribution.png)

## Memory footprint

All values in **MB** (1 MB = 1024 KB). Four metrics:

- **sysAvail** — system-wide free memory reported by `ActivityManager.MemoryInfo.availMem`. Drops as the LLM allocates GPU memory (which is invisible to per-process metrics). The `Δ sysAvail` column is the change vs `app.onCreate` for that scenario, so positive numbers mean memory was freed and negative numbers mean it was consumed.
- **PSS** — proportional set size of our process, from `Debug.MemoryInfo.totalPss`. Counts CPU-side memory only.
- **Java heap** / **Native heap** — process-internal heap usage. Tiny in this app — almost everything lives outside the heap (mmap'd model file, GPU buffers, etc.).

Read order: `sysAvail` is the *real* memory cost; PSS/heap rows show the process is small even when its GPU footprint isn't.

![memory progression](figures/04_memory.png)

{memory_table}

## Findings

### 1. Model size is the dominant lever (text mode)

E2B is **~2.5× faster** end-to-end than E4B on the exact same 7 prompts: `agent.run.text` p50 4.34s → 1.66s, `llm.ttft.text` p50 2.65s → 1.19s, TTFT max 5.22s → 2.04s. GPU memory consumption (visible as `availMb` drop on `model.loaded`) drops from ~2.3 GB to ~1.5 GB. Quality difference is unmeasured here — that's a separate eval. But for any latency-sensitive surface, the model-size knob beats every other optimization we have on the table.

### 2. Voice mode adds ~1.5s for transcribe and bumps pass-2 TTFT

Same E4B, same prompts, just routed through voice instead of text:
- `agent.pass1.transcribe` p50 1.54s — pure overhead vs text mode.
- `llm.ttft.text` (pass 2) p50 3.04s vs 2.65s in text mode. ~+0.4s for the same prompts even after we paid for the audio pass — likely the model losing some prefill caching after audio prefill.
- `chat.firstSpeakMs` (user-felt latency) p50 **5.76s**, max 7.00s.
- Per-utterance TTS playback p50 2.91s, max 10.51s — long replies (transformer explanation, packing list) stretch the tail.

### 3. Vision is the largest latency tax we have

Camera-on more than doubles user-felt latency: `chat.firstSpeakMs` jumps from 5.76s to **12.74s p50** (max 17.46s). Decomposition:
- `camera.captureBest` 670ms (2-frame burst + Laplacian sharpness scoring).
- `agent.pass1.transcribe` slows from 1.54s → 2.80s — almost 2× even though the audio path is unchanged. Hypothesis: GPU contention with the vision encoder warming.
- `llm.ttft.imageText` (pass 2) p50 **7.94s** — vision-encoder + image-token + transcript prefill.
- CPU-side `encoder.encode` jumps from 16ms → 82ms. Suspected cause: camera preview consuming CPU bandwidth, contending with the embedding ONNX session (which runs on CPU). `mem.encode.write` and `tool.rememberFact` get dragged up by the same factor.

If vision becomes a focus, the shortest route to a win is probably (a) firing `camera.captureBest` in parallel with VAD endpoint detection rather than after, and (b) suppressing memory writes during a vision turn so the contended encode path doesn't appear in user-perceived latency.

### 4. Memory tier is cheap, but the encoder load is a one-shot cost

`mem.buildContext` p50 11–94ms across scenarios. The p99/max is 1.18–1.42s in every scenario — that's the lazy `encoder.load` (1.18–1.40s) firing on the first turn. Subsequent calls are sub-100ms even with the encoder doing real work.

`encoder.encode` p50 8–16ms in text/voice modes (CPU-only ONNX session). The vision-mode p50 of 82ms is the outlier and is contention-driven, not intrinsic.

### 5. Process PSS holds at ~94–101 MB across all scenarios; GPU is where it bleeds

The process resident set stays flat across the run: ~94 MB (text) → ~101 MB (voice) → ~98 MB (vision). System-wide free memory (`Δ sysAvail` column above) tells the real story. Per-anchor highlights from the table:

- **E4B model load**: 1.8–3.7 GB drop. The wide range is because the baseline `sysAvail` varies between runs (3.5 GB vs 5.7 GB free at `onCreate`), and the kernel reclaims more aggressively when free memory is already low — the *actual* GPU consumption is closer to the high end.
- **E2B model load**: ~1.7 GB drop. The cleanest comparison is the model-swap inside `text-E2B`: E4B → 1804 MB free, swap to E2B → 3907 MB free, so **E2B uses ~2.1 GB less GPU memory than E4B** when both are measured back-to-back on the same kernel state.
- **Camera bind**: ~160 MB drop (vision-E4B: 1816 → 1658 at `camera.bound`).
- **5 turns of conversation**: an additional ~400–700 MB drop (KV cache growth + ongoing GPU buffer use).

Java heap holds at ~12 MB. Native heap at ~4 MB. PSS doesn't capture GPU-resident allocations (LiteRT-LM holds weights and shaders on the GPU side), which is why the dominant memory consumer is invisible to standard process metrics. Anyone profiling by `dumpsys meminfo` alone will miss the actual cost.

## Anomalies worth investigating

1. **`llm.cancel` count = 2 in voice-E4B, 1 in vision-E4B.** These are VAD-triggered THINKING-phase barge-ins. Investigate whether they're real interrupts (user spoke too soon) or false positives from the Silero VAD picking up reverb / noise during the THINKING phase. If false positives, the post-TTS settling window may need extending or the VAD threshold raising.
2. **One extra `vad.speechEnd` in voice-E4B (8 endings for 7 prompts).** Probably a misfire on the post-prompt-7 settling silence.
3. **One `agent.pass1.transcribe` produced no `llm.ttft.audio` event in voice-E4B (8 transcribes, 7 ttfts).** That stream completed without emitting visible text — empty model output. Worth reproducing to see if it's flaky.
4. **`tts.system.initialize` 228ms (text-E4B) vs 566ms (text-E2B) vs 529–547ms (voice).** Variance at n=1; not actionable yet.

## Methodology

- Single rep per scenario, scripted prompts (text mode: typed; voice mode: spoken). Voice prompts wait for full TTS reply between turns (mid-TTS barge-in is disabled in this build).
- Capture: `adb logcat -d -s PROFILE > runs/<scenario>-walkthrough.log`.
- Aggregation: `summarize.py` (pure Python stdlib).
- Plots: `make_report.py` (matplotlib + pandas, dev-machine only — not part of the in-tree tooling).
- Memory state was *not* reset between runs (would have wiped the pushed Gemma model files), so the Room store carried over `tool.rememberFact` writes from earlier scenarios. The semantic-recall path may have surfaced facts from a prior turn unrelated to the current scenario; that's a known caveat.
- Encoder ONNX (`embeddings/model.onnx`) was present throughout, so the encoder.load + encoder.encode paths are exercised in every scenario including those nominally tagged "encoder absent" in the original plan.

## Next steps

In rough priority order:

1. **Run `warm-text-e4b-encoder`** to see what `mem.buildContext` looks like with semantic top-k actually selecting from a 50-fact + 5-episode store (vs the empty store these baselines saw).
2. **Reproduce the `llm.ttft.text` regression in voice-mode pass 2.** Hypothesis: a GPU prefill cache invalidation between audio and text prefill. If verified, an SDK config tweak might recover ~1s.
3. **Move `camera.captureBest` to overlap with VAD endpoint detection** — the burst capture is currently sequential (VAD finishes → capture starts). Overlapping would shave ~600ms off vision-mode user-felt latency.
4. **Tag this commit `profiling-baseline-v1`** so future runs (e.g. after a Kokoro re-enable, or after the SDK version bumps) have a reference to diff against.

## Source data

Raw logcat captures (one per scenario): `scripts/profiling/runs/`. Aggregated CSVs and the markdown summary that fed this report: `scripts/profiling/out/`. Re-render this report by re-running `summarize.py` then `make_report.py`.
"""


def main() -> None:
    lat, mem, evt = load()

    fig_first = plot_first_speak(evt)
    fig_phase = plot_phase_p50(lat)
    fig_voice = plot_voice_breakdown(lat, evt)
    fig_mem   = plot_memory(mem)
    fig_ttft  = plot_ttft_distribution(evt)
    print("wrote figures:")
    for f in [fig_first, fig_phase, fig_voice, fig_mem, fig_ttft]:
        print(f"  {f}")

    body = REPORT_TEMPLATE.format(
        headline_table=headline_table(lat, evt),
        memory_table=memory_table(mem),
    )
    out = OUT / "report.md"
    out.write_text(body, encoding="utf-8")
    print(f"wrote {out}")


if __name__ == "__main__":
    main()
