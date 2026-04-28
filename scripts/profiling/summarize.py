#!/usr/bin/env python3
"""Voice Agent profiling summarizer.

Ingests one or more `adb logcat -d -s PROFILE` dumps and emits per-scenario
CSVs + a markdown comparison report under `out/`. Stdlib only — no pip
install needed.

Usage:
    python3 summarize.py runs/cold-text-e2b-2026XXXX.log [more.log ...]

Each input file's basename (minus extension and trailing `-<timestamp>`)
becomes the scenario id. Multiple files for the same scenario id stack
into one bucket — useful when you record three reps and want them
aggregated.

Line shapes recognized (emitted by engine/profiling/Profiler.kt):
  PROFILE.LATENCY phase=<phase> mode=<csv> turn=<id> ms=<n>
  PROFILE.EVENT name=<name> mode=<csv> turn=<id> [<kv pairs>]
  PROFILE.MEM label=<label> mode=<csv> turn=<id> pssKb=<n> ...

Output:
  out/latency.csv   — one row per LATENCY line
  out/memory.csv    — one row per MEM line
  out/events.csv    — one row per EVENT line
  out/summary.md    — per-scenario tables (p50/p90/p99/max for the
                      load-bearing phases) + a cross-scenario p50
                      comparison table at the top.

The load-bearing-phase list is centralized in `LOAD_BEARING_PHASES`
below. Edit it to surface different phases without changing the parser.
"""

from __future__ import annotations

import csv
import os
import re
import statistics
import sys
from collections import defaultdict
from pathlib import Path

# --- Configuration -----------------------------------------------------------

# Phases to call out in summary.md per-scenario tables. Add or remove freely.
LOAD_BEARING_PHASES = [
    "llm.initialize",
    "llm.ttft.text",
    "llm.ttft.audio",
    "llm.ttft.imageText",
    "agent.pass1.transcribe",
    "agent.pass2.reply",
    "agent.pass2.replyImage",
    "agent.run.text",
    "agent.composeSystemInstruction",
    "mem.buildContext",
    "mem.recallFacts",
    "mem.encode.write",
    "encoder.load",
    "encoder.encode",
    "tool.calculate",
    "tool.rememberFact",
    "tool.recallFact",
    "tts.system.initialize",
    "audio.routing.acquire",
    "camera.bind",
    "camera.captureBest",
]

# Memory anchor labels (in display order) for the memory-progression table.
MEMORY_ANCHORS = [
    "app.onCreate",
    "model.loaded",
    "model.firstInferenceComplete",
    "voice.entered",
    "camera.bound",
    "turn.5.complete",
    "idle.return",
]

# Events worth aggregating in summary.md (count + median ms when ms= is set).
INTERESTING_EVENTS = [
    "llm.ttft.text",
    "llm.ttft.audio",
    "llm.ttft.imageText",
    "llm.stream.done",
    "chat.firstSpeakMs",
    "tts.system.utterance",
    "tts.router.init",
    "vad.speechStart",
    "vad.speechEnd",
    "mem.backfill.encode",
    "camera.captureBest.done",
    "llm.cancel",
]

OUT_DIR = Path(__file__).resolve().parent / "out"

# --- Parsing -----------------------------------------------------------------

# A logcat line looks like:
#   06-23 10:11:12.345  1234  5678 D PROFILE: PROFILE.LATENCY phase=... mode=... turn=... ms=...
# We only care about the trailing "PROFILE.<TYPE> ..." substring.
LINE_RE = re.compile(r"PROFILE\.(LATENCY|EVENT|MEM)\s+(.*)$")
KV_RE = re.compile(r"(\w[\w.]*)=([^\s]+)")


def parse_file(path: Path) -> tuple[list[dict], list[dict], list[dict]]:
    """Return (latencies, events, mems) parsed from a single logcat dump."""
    latencies: list[dict] = []
    events: list[dict] = []
    mems: list[dict] = []
    with path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw in fh:
            m = LINE_RE.search(raw)
            if not m:
                continue
            kind = m.group(1)
            kvs = dict(KV_RE.findall(m.group(2)))
            if kind == "LATENCY":
                if "phase" not in kvs or "ms" not in kvs:
                    continue
                latencies.append(kvs)
            elif kind == "EVENT":
                if "name" not in kvs:
                    continue
                events.append(kvs)
            elif kind == "MEM":
                if "label" not in kvs:
                    continue
                mems.append(kvs)
    return latencies, events, mems


def scenario_from_path(path: Path) -> str:
    """Strip a trailing -<digits> timestamp from the basename for grouping."""
    stem = path.stem
    return re.sub(r"-\d{6,}$", "", stem)


def explode_mode(csv_str: str) -> dict[str, str]:
    """`input=voice,vision=off,model=e4b` -> {'input':'voice', ...}."""
    out: dict[str, str] = {}
    if not csv_str or csv_str == "-":
        return out
    for chunk in csv_str.split(","):
        if "=" in chunk:
            k, v = chunk.split("=", 1)
            out[k] = v
    return out


# --- Aggregation -------------------------------------------------------------


def percentiles(values: list[float]) -> dict[str, float]:
    if not values:
        return {"n": 0, "p50": 0.0, "p90": 0.0, "p99": 0.0, "max": 0.0}
    sv = sorted(values)
    n = len(sv)

    def pct(p: float) -> float:
        if n == 1:
            return sv[0]
        idx = max(0, min(n - 1, int(round((p / 100.0) * (n - 1)))))
        return sv[idx]

    return {
        "n": n,
        "p50": pct(50),
        "p90": pct(90),
        "p99": pct(99),
        "max": sv[-1],
    }


# --- CSV writers -------------------------------------------------------------


MODE_KEYS = ["input", "vision", "model", "mem", "enc"]


def write_latency_csv(rows: list[tuple[str, dict]], out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    fields = ["scenario", "turn_id", "phase", "ms"] + [f"mode_{k}" for k in MODE_KEYS]
    with out.open("w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(fields)
        for scenario, kv in rows:
            mode = explode_mode(kv.get("mode", ""))
            w.writerow([
                scenario,
                kv.get("turn", "-"),
                kv.get("phase", ""),
                kv.get("ms", ""),
                *[mode.get(k, "") for k in MODE_KEYS],
            ])


def write_memory_csv(rows: list[tuple[str, dict]], out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    fields = [
        "scenario", "label", "turn_id",
        "pssKb", "privateDirtyKb", "javaHeapKb", "nativeHeapKb",
        "availMb", "totalMb", "uptimeMs",
    ] + [f"mode_{k}" for k in MODE_KEYS]
    with out.open("w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(fields)
        for scenario, kv in rows:
            mode = explode_mode(kv.get("mode", ""))
            w.writerow([
                scenario,
                kv.get("label", ""),
                kv.get("turn", "-"),
                kv.get("pssKb", ""),
                kv.get("privateDirtyKb", ""),
                kv.get("javaHeapKb", ""),
                kv.get("nativeHeapKb", ""),
                kv.get("availMb", ""),
                kv.get("totalMb", ""),
                kv.get("uptimeMs", ""),
                *[mode.get(k, "") for k in MODE_KEYS],
            ])


def write_events_csv(rows: list[tuple[str, dict]], out: Path) -> None:
    out.parent.mkdir(parents=True, exist_ok=True)
    fields = ["scenario", "turn_id", "name", "mode_csv", "kv"]
    with out.open("w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(fields)
        for scenario, kv in rows:
            extras = " ".join(
                f"{k}={v}" for k, v in kv.items()
                if k not in {"name", "mode", "turn"}
            )
            w.writerow([
                scenario,
                kv.get("turn", "-"),
                kv.get("name", ""),
                kv.get("mode", ""),
                extras,
            ])


# --- Markdown summary --------------------------------------------------------


def fmt_ms(v: float) -> str:
    if v >= 1000:
        return f"{v / 1000:.2f}s"
    return f"{v:.0f}"


def render_summary(
    scenarios: list[str],
    latencies_by_scenario: dict[str, list[dict]],
    events_by_scenario: dict[str, list[dict]],
    mems_by_scenario: dict[str, list[dict]],
    out: Path,
) -> None:
    lines: list[str] = []
    lines.append("# Voice Agent profiling summary")
    lines.append("")
    lines.append("Generated by `scripts/profiling/summarize.py`.")
    lines.append("")

    # --- cross-scenario p50 comparison ---
    lines.append("## Cross-scenario p50 (ms)")
    lines.append("")
    header = ["phase"] + scenarios
    lines.append("| " + " | ".join(header) + " |")
    lines.append("| " + " | ".join("---" for _ in header) + " |")
    for phase in LOAD_BEARING_PHASES:
        row: list[str] = [phase]
        for sc in scenarios:
            ms_values = [
                float(kv["ms"]) for kv in latencies_by_scenario.get(sc, [])
                if kv.get("phase") == phase and kv.get("ms")
            ]
            row.append(fmt_ms(percentiles(ms_values)["p50"]) if ms_values else "—")
        lines.append("| " + " | ".join(row) + " |")
    lines.append("")

    # --- per-scenario detail ---
    for sc in scenarios:
        lines.append(f"## Scenario: `{sc}`")
        lines.append("")

        # latency table for this scenario
        lat_rows = latencies_by_scenario.get(sc, [])
        by_phase: dict[str, list[float]] = defaultdict(list)
        for kv in lat_rows:
            try:
                by_phase[kv["phase"]].append(float(kv["ms"]))
            except (KeyError, ValueError):
                continue

        lines.append("### Latency phases (ms)")
        lines.append("")
        lines.append("| phase | n | p50 | p90 | p99 | max |")
        lines.append("| --- | --- | --- | --- | --- | --- |")
        for phase in LOAD_BEARING_PHASES:
            vals = by_phase.get(phase, [])
            if not vals:
                continue
            p = percentiles(vals)
            lines.append(
                f"| {phase} | {p['n']} | {fmt_ms(p['p50'])} | "
                f"{fmt_ms(p['p90'])} | {fmt_ms(p['p99'])} | {fmt_ms(p['max'])} |"
            )
        # Surface any other phases we saw but didn't list
        extras = sorted(set(by_phase) - set(LOAD_BEARING_PHASES))
        if extras:
            lines.append("")
            lines.append("**Other phases observed:** " + ", ".join(f"`{p}`" for p in extras))
        lines.append("")

        # event aggregation
        evt_rows = events_by_scenario.get(sc, [])
        by_event_count: dict[str, int] = defaultdict(int)
        by_event_ms: dict[str, list[float]] = defaultdict(list)
        for kv in evt_rows:
            name = kv.get("name", "")
            by_event_count[name] += 1
            if "ms" in kv:
                try:
                    by_event_ms[name].append(float(kv["ms"]))
                except ValueError:
                    pass
        if evt_rows:
            lines.append("### Events")
            lines.append("")
            lines.append("| name | count | p50 ms | max ms |")
            lines.append("| --- | --- | --- | --- |")
            seen = set()
            for name in INTERESTING_EVENTS:
                if name not in by_event_count:
                    continue
                seen.add(name)
                count = by_event_count[name]
                ms_vals = by_event_ms.get(name, [])
                p50 = fmt_ms(percentiles(ms_vals)["p50"]) if ms_vals else "—"
                mx = fmt_ms(percentiles(ms_vals)["max"]) if ms_vals else "—"
                lines.append(f"| {name} | {count} | {p50} | {mx} |")
            extras = sorted(set(by_event_count) - seen)
            if extras:
                lines.append("")
                lines.append("**Other events observed:** " + ", ".join(f"`{n}`" for n in extras))
            lines.append("")

        # memory progression
        mem_rows = mems_by_scenario.get(sc, [])
        if mem_rows:
            lines.append("### Memory progression")
            lines.append("")
            lines.append("| label | pssKb | privateDirtyKb | javaHeapKb | nativeHeapKb | availMb | uptimeMs |")
            lines.append("| --- | --- | --- | --- | --- | --- | --- |")
            # Order rows by anchor list, then by uptimeMs for repeated anchors.
            ordered = sorted(
                mem_rows,
                key=lambda r: (
                    MEMORY_ANCHORS.index(r["label"]) if r.get("label") in MEMORY_ANCHORS else 999,
                    int(r.get("uptimeMs", 0)),
                ),
            )
            for r in ordered:
                lines.append(
                    "| {label} | {pssKb} | {privateDirtyKb} | {javaHeapKb} | "
                    "{nativeHeapKb} | {availMb} | {uptimeMs} |".format(
                        **{k: r.get(k, "") for k in (
                            "label", "pssKb", "privateDirtyKb", "javaHeapKb",
                            "nativeHeapKb", "availMb", "uptimeMs",
                        )}
                    )
                )
            lines.append("")

    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines), encoding="utf-8")


# --- Entry point -------------------------------------------------------------


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2

    paths = [Path(p) for p in argv[1:]]
    missing = [p for p in paths if not p.exists()]
    if missing:
        for p in missing:
            print(f"missing: {p}", file=sys.stderr)
        return 1

    latencies_all: list[tuple[str, dict]] = []
    events_all: list[tuple[str, dict]] = []
    mems_all: list[tuple[str, dict]] = []
    latencies_by_scenario: dict[str, list[dict]] = defaultdict(list)
    events_by_scenario: dict[str, list[dict]] = defaultdict(list)
    mems_by_scenario: dict[str, list[dict]] = defaultdict(list)

    scenario_order: list[str] = []
    seen_scenarios: set[str] = set()
    for path in paths:
        scenario = scenario_from_path(path)
        if scenario not in seen_scenarios:
            scenario_order.append(scenario)
            seen_scenarios.add(scenario)
        lats, evts, mems = parse_file(path)
        latencies_all.extend((scenario, kv) for kv in lats)
        events_all.extend((scenario, kv) for kv in evts)
        mems_all.extend((scenario, kv) for kv in mems)
        latencies_by_scenario[scenario].extend(lats)
        events_by_scenario[scenario].extend(evts)
        mems_by_scenario[scenario].extend(mems)

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    write_latency_csv(latencies_all, OUT_DIR / "latency.csv")
    write_memory_csv(mems_all, OUT_DIR / "memory.csv")
    write_events_csv(events_all, OUT_DIR / "events.csv")
    render_summary(
        scenario_order,
        latencies_by_scenario,
        events_by_scenario,
        mems_by_scenario,
        OUT_DIR / "summary.md",
    )

    print(f"wrote {OUT_DIR}/latency.csv, memory.csv, events.csv, summary.md")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
