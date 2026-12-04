[English](source-hardening-2026-11-29.md) | [简体中文](source-hardening-2026-11-29.zh-CN.md)

# Source hardening review — 2026-11-29

Baseline: `f7a78b0`. Branch: `codex/project-audit-hardening`. These are local source changes, not a published release. No remote push or release publication is part of this task.

## Scope and acceptance

Review Mac sender/receiver ownership, shared Apple media/protocol boundaries, iOS receiver, Android session/UI lifecycle, and repository build/documentation/distribution gates. Prioritize peer-input crashes, bounded asynchronous work, replacement callbacks, cipher-state reuse and resource retirement. Preserve role exclusivity, TCP recovery, preferences, wire formats, application/service identities, signing/update configuration, GPL and upstream attribution.

This is a risk-based source review with the complete repository regression gate, not exhaustive path coverage or proof of two-device performance. The unchanged baseline gate passed; additional boundary probes nevertheless found reproducible crashes.

## Implemented corrections

| ID | Finding and correction | Regression evidence |
| --- | --- | --- |
| H01 | Full/partial panel dimensions could trap at the floating-point integer boundary; extreme negative FPS could overflow before validation. Use exact integer conversion and validate FPS first. Reject unrepresentable iOS timestamps; clamp RTT before conversion. | Production boundary probes; device/video policy suites; UDP admission and iOS method fixtures. |
| H02 | Frame closures accumulated before reaching the bounded UDP pacer. Reserve capacity before dispatch: two frames, sixteen audio submissions and one latest cursor. Audio pressure drops instead of accumulating or duplicating onto TCP. | A suspended queue admits at most two of 100 frame offers; the rest drop without retiring UDP. |
| H03 | Unpacketizable frames were reported accepted, then silently lost. Check the packetizer-derived byte ceiling, retire UDP on size rejection or on a queue backlog that does not drain within 0.5 s, serialize one fallback callback, and request IDR recovery. A momentary backlog drops the frame, keeps UDP and requests an IDR. After any UDP discard or retirement the sender withholds predictive frames on every path until the next IDR. | Backlog-policy window tests; oversize and sustained queue-pressure tests verify rejection, retirement and one fallback. |
| H04 | Reassembled frames accumulated on receiver downstream queues. Limit Apple/Android to two pending deliveries. Momentary overflow drops the frame, requests one keyframe and discards predictive frames until it arrives; overflow sustained for 0.5 s retires UDP and invalidates queued work. | Blocked-destination tests. Existing feedback silence triggers TCP recovery; no recovery-time measurement is claimed. |
| H05 | Android duplicate config recreated the receiver and reset cipher/replay counters. Reuse active matching sessions and refuse same-config restart after closure. Compare both epoch and root key for Apple/Android replacement. | Android identity/rekey tests, actual Mac loopback rekey/audio continuity and iOS production-method fixture. |
| H06 | Retired sessions retained callbacks/resources and could mutate a replacement. Mark inactive synchronously, clear callbacks/buffers, use weak captures and check the actual active owner. | Callback release, stale frame/audio/keyframe delivery and concurrent lifecycle regressions. |
| H07 | A cursor accepted before rekey could draw afterward. Carry ownership through coalescing and recheck at UI delivery; discarding stale work must not stall newer updates. | Mac production-method before/after fixture; Android real lifecycle-slot replacement/retirement checks; iOS delayed UI checks. |
| H08 | Android claimed `uiMode` handling without rebuilding themed views. Restore system Activity recreation. Repair the runtime fixture's obsolete retirement injection anchor and fail early if it drifts again. | Disposable light/dark, mode-switching and retired-server callback runtime checks. Theme changes may recreate the Activity and reconnect. |

The Swift runner now counts actual executions: 75 standalone suites plus seven current-method fixtures. New Mac/iOS fixtures extract current production methods rather than maintaining a separate implementation.

## Before/after evidence

- Baseline full and partial panel values `9.223372036854776e18`, plus HEVC `fps = Int.min`, caused `SIGTRAP`. Corrected boundary suites pass.
- Baseline UDP admission tests failed independently for pending-frame growth, accepted-but-unpacketizable frames and stopped-session retention; the corrected suite passes.
- The iOS method fixture failed on baseline same-epoch rekey. It now covers duplicate configuration, replacement, stale callbacks, weak release and invalid timestamps.
- The Mac queued-cursor fixture failed against a saved pre-fix production snapshot and passes after repair, including subsequent current-cursor delivery.
- Initial Android runtime attempts exposed the theme lifecycle failure and then the obsolete test anchor. Failed attempts remain diagnostic evidence, not passing acceptance.

## Automated and runtime results

| Check | Result |
| --- | --- |
| Swift standalone suites and current-method fixtures | PASS: 75 suites and seven fixtures, including both new media lifecycle fixtures. |
| Mac Debug build | PASS: unsigned arm64 and x86_64; rebuilt after final callback serialization. |
| iOS Simulator SDK build | PASS: unsigned; rebuilt after final callback serialization. Runtime remains SKIP. |
| Android | PASS: nine Java test groups, Debug APK and configured lint; the final lint XML reports no issues. Standard Gradle unit-test tasks marked NO-SOURCE are not extra tests. |
| Apple ↔ Java mutual TLS | PASS with ephemeral identities and certificate pinning. |
| Real Mac Keychain | PASS: persistence, reset and missing-key repair in isolated namespaces. |
| Isolated Android runtime | PASS: 20 foreground-service start/stop pairs, Keystore/TLS/pinning/revocation, three secure/legacy switching cycles, light/dark settings, synthetic aspect ratio, immediate metrics toggles, actual letterbox/center/hold input, background shutdown and retired-server callback isolation. |
| Website and dependency lock | PASS: frozen offline install and TypeScript/client/SSR/prerender production build. |
| Documentation and release integrity | PASS: 124 bilingual pairs and resolved links, including this report. Existing v0.3.5 tables cover eight assets; this does not publish the new source. |
| Distribution and maintenance tests | PASS: 13 Apple distribution, 20 signing, 15 workspace, nine documentation and six release-packaging tests; 36 brand assets validated. |

Light/dark Android security/settings and synthetic-video screenshots have been inspected for theme contrast, text wrapping, reachable controls and aspect ratio. One final-source runtime run timed out waiting for video while Apple builds/self-tests ran concurrently; the identical Android source passed its isolated rerun in 229 seconds. Both logs are retained (`android-runtime.log` and `android-runtime-isolated.log`); only the latter is passing runtime acceptance. This does not establish a physical-device performance result. Existing Xcode 27 deprecation warnings remain disclosed below.

Reproduce using the full commands in [development workflow](../development/workflow.md), including `./tools/run-swift-self-tests.sh`, both unsigned Apple builds, Android `test assembleDebug lintDebug`, website/docs/release checks, TLS interop and distribution/maintenance tests. Additional focused commands:

```bash
python3 tools/test-mac-media-lifecycle.py
python3 tools/test-ios-media-lifecycle.py
python3 tools/test-ios-media-lifecycle.py --source-ref f7a78b0 # expected baseline failure
python3 tools/test-apple-keychain.py
python3 tools/test-android-experience.py --screenshots build/diagnostics/audit-2026-11-29/android-ui
git diff --check
```

Android requires the documented JDK/SDK, Android 35 ARM64 image and ffmpeg. Its fixture owns and cleans up its AVD, test package and forward. Mac Keychain tests use random namespaces. Production apps and identities are untouched. Full logs, snapshots and synthetic screenshots remain in ignored `build/diagnostics/audit-2026-11-29/`; `final-complete/` contains the final gate and identified targeted reruns. Do not commit raw logs, device identifiers, invitations or captures.

## Skipped and deferred acceptance

- **iOS runtime — SKIP:** no Simulator runtimes are installed. SDK compilation and extracted-method tests do not replace secure iOS/Keychain runtime fixtures. Install a suitable runtime and run the documented isolated checks.
- **Physical devices/displays — SKIP:** no desktop capture, virtual-display, receiver-window, physical LAN/USB/AOA, 5K/high-refresh, Intel runtime, thermal, latency or endurance result is claimed. Verify an independent online display before creating virtual displays; never restart WindowServer or remote access to clean up tests.
- **Accessibility/endurance — deferred:** test VoiceOver/TalkBack, touch/Pencil, lock/sleep/rotation/replug and 30-minute/two-hour sessions. Record encoded/rendered FPS, frame age, queue peaks, recovery and resource growth separately.
- **API migration — deferred:** Xcode 27 reports existing media/audio deprecations. Migration requires supported-older-OS availability coverage and runtime evidence. Build success does not imply zero warnings.
- **Distribution — not performed:** no signed/notarized release or publication. A later stable release must follow the existing GitHub-only distribution process and complete release gate.
