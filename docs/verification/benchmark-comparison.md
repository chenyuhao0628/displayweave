[English](benchmark-comparison.md) | [简体中文](benchmark-comparison.zh-CN.md)

# Controlled benchmark comparison and physical acceptance

Source implementation only; this guide does not claim changes to existing downloads. The tool processes actual recorder JSONL. Unit-test fixtures are synthetic and never hardware evidence.

## Record one changed variable

Use the [benchmark recorder](benchmark-guide.md) with exactly one receiver, fixed manual target bitrate, codec, encoded raster, requested FPS and repeatable scene. Keep hardware, OS, source commit, display scale, power and starting thermal condition identical. Each run includes 30 seconds of warm-up followed by 180/300/600 seconds, or an explicitly selected 1800/7200-second endurance run.

The recorder now adds `mediaPath` (`tcp` or `udp`) from the active sender media session to every JSONL sample and appends it to CSV. It is independent of USB/LAN transport. A fallback changes this field; a legacy file without it remains unavailable and is not silently inferred to use TCP.

For a controlled TCP baseline, launch the signed **Debug** app with `-benchmark-tcp-only`. This is a process-only development override, ignored in Release and never saved as a preference. Relaunch without the flag for normal UDP negotiation. Optional existing flags are `-benchmark-auto -benchmark-scene textScroll -benchmark-duration 180`; confirm the actual `mediaPath`, codec, raster and bitrate in recorded samples. Use TCP on both sides of a USB-versus-Wi-Fi comparison. For UDP-versus-TCP, keep the same LAN route and change only the media override.

Do not start capture or virtual displays before confirming an independent online display and a usable desktop session. Use the repository's signed development launcher; this tool never launches an app or changes network routes.

## Generate auditable reports

Copy each run's `benchmark.jsonl` into separate local evidence folders. Generate and fill one operator context per run:

```sh
python3 tools/benchmark-report.py context-template --output build/bench/A-context.json
python3 tools/benchmark-report.py context-template --output build/bench/B-context.json
python3 tools/benchmark-report.py summarize build/bench/A/benchmark.jsonl --output build/bench/A-summary
python3 tools/benchmark-report.py compare build/bench/A/benchmark.jsonl build/bench/B/benchmark.jsonl \
  --axis transport --baseline-context build/bench/A-context.json \
  --candidate-context build/bench/B-context.json --output build/bench/AB-comparison
```

For a media comparison use `--axis mediaPath`. Context fields require the full `git rev-parse HEAD` source revision, sender/receiver models and OS versions, exact scene procedure, display scale, power, starting thermal condition, run duration, and `evidenceKind` of `physical` or `synthetic`. The generated template starts **unverified**, with unknown fields left null. Context is an operator declaration, not hardware certification. Reports retain only the declared context fields; review model/context text before sharing.

Each new output directory contains `report.json` and `report.md`; existing evidence is never overwritten. Input is limited to 128 MiB, 64 KiB per line and 16384 samples. Malformed JSON, duplicate fields, non-finite/negative/boolean metrics, backwards/duplicate time, mixed session IDs and restarted warm-up fail validation.

Comparison exits **0** only for matched conditions; **2** saves an incomparable report with reasons and no deltas; **1** indicates an input/output error. Required checks include one distinct comparison variable, otherwise fixed source/context/configuration, at least 120 run samples, duration within 5% of the declared 180–7200 seconds (accounting for one sampling interval), no gap above the larger of 3 seconds or 3 median intervals, and at least 90% measured rendered-FPS/frame-age-P95 coverage. A mid-run fallback or resolution/bitrate change remains visible and prevents pooling that run as a fixed condition. Retain aborted runs as failed evidence.

## Interpret measurements correctly

Warm-up is excluded. Counts, missing values, means and nearest-rank P50/P95/P99 describe **sampled windows**. Receiver frame-age P95/P99 fields already summarize windows; a percentile of those fields is not a global per-frame percentile. Window FPS cannot establish frame-time 1%-low FPS. Missing values stay unavailable, not zero. E2E samples require stable clock state and still do not establish photon-to-photon latency. Optional metric deltas require 90% coverage in both runs. Cross-clock E2E estimates never receive an automatic delta; review their clock uncertainty and path asymmetry separately. Offset-confidence samples remain visible in the report.

The report preserves sample cadence, media-path changes, queue peaks through metric maxima, CPU/memory and observed memory change. It does not infer leaks, audio drift or visual fidelity from these numbers. Static-scene FPS can fall naturally. Run at least two matched pairs and inspect all results before drawing a performance conclusion.

## Physical acceptance matrix

Record each case as **PASS / FAIL / SKIP**, with reason, source revision, operator context, duration and evidence paths. Start with 1080p60 before testing higher supported modes. Capture [connection diagnostics](../guides/connection-diagnostics.md) before and after each recovery case.

| Case | Observe and retain | Acceptance boundary |
| --- | --- | --- |
| AOA first permission, denial, replug, ADB arbitration | Actual route and recovery guidance; repeat 3 cycles | One owner, bounded retries, no USB/Wi-Fi oscillation |
| LAN loss and TCP/UDP fallback | Path transition, peer-ready and first-frame times separately | Old callbacks cannot change the replacement session; input is released |
| Lock/sleep/wake, rotation, receiver background/foreground | Layout, first-frame recovery, diagnostics and resource snapshots | No orphan capture/decoder/transport; clear recovery action on failure |
| Matched USB/Wi-Fi and UDP/TCP | Two or more controlled 3-minute pairs | Tool accepts metadata/coverage; no changed second variable |
| 30-minute and 2-hour endurance | Continuous recorded samples, queue maxima, memory trend, reconnects | Investigate sustained growth and failed video; retain aborted evidence |
| Audio, high refresh, 5K/P3, stylus and accessibility | Actual supported devices, visible/audio checks and separate measurements | Unmeasured A/V drift, color accuracy or glass latency stays unavailable |
| Two simultaneous receivers | Per-session lifecycle/input isolation | Separate physical case; do not pool it into the single-receiver recorder |

Never restart WindowServer or remote-access services to clean up a test. Stop this app's own test session and retain the failure.

## Evidence for this source change

- **Implemented:** measured media-path export, Debug TCP baseline, bounded 30-minute/2-hour recorder options, report/validation CLI and CI parser/comparison regressions.
- **Automated:** synthetic tests cover valid comparison, mismatched settings, fallback, missing context/metrics, short or discontinuous runs, unavailable values, malformed/oversized input, CLI exit status and output preservation. Swift recorder tests cover actual CSV/JSONL schema and duration boundaries.
- **Local automated evidence:** all 77 Swift suites plus 8 production-method fixtures and all 11 report regression tests passed. Unsigned macOS Debug/Release arm64/x86_64 and iOS Simulator SDK builds passed; 127 bilingual document pairs and release integrity checks passed.
- **Physical:** **SKIP**. The local inventory found zero ADB physical receivers, zero available iOS Simulator devices and only one built-in online display; no independent external display was online. No virtual display or two-device benchmark was started.
- **Deferred:** actual performance numbers, A/V drift, broad hardware/cable compatibility, endurance, color and accessibility acceptance. These remain separate from successful builds or synthetic test results.
