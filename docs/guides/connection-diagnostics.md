[English](connection-diagnostics.md) | [简体中文](connection-diagnostics.zh-CN.md)

# Connection diagnostics

Implemented on the source branch. This guide does not claim availability in an existing release download.

## Find the failing stage

In the Mac sender's device card, expand **连接阶段** (connection stage). The timeline distinguishes transport dialing, pairing authentication, receiver protocol confirmation, video configuration, decoder readiness and the receiver's first-frame acknowledgement. TCP connection or successful TLS alone never means that video is rendering. Legacy receivers without first-frame acknowledgement show that this evidence is unavailable.

The security label changes from pending to authenticated only after transport admission. The timeline also records the selected USB/LAN route and actual TCP/UDP media activation or fallback. It is not a measurement of physical display refresh or end-to-end latency.

Failures include a recovery action: reopen the receiver, inspect the cable/network, import a new pairing invitation, grant screen recording access, or lower resolution/frame rate as appropriate. The existing Retry, Disconnect, Permissions and Security controls keep their ownership and consent rules.

## Export a report

Open **Settings → 权限与诊断 → 导出连接诊断…**. Choose a writable local location in the system save dialog. Failed or disconnected sessions remain available in memory until the app exits. Settings also shows the most recently ended connection, including pairing failures before a pipeline starts.

The JSON report contains the current discovery state and at most 16 recent/active connection timelines, each capped at 128 events. Excess events are counted. Times are monotonic milliseconds relative to each attempt. Random report IDs correlate events only within this process; they are not device identities.

Export uses a typed field allowlist. It excludes device names, addresses, installation/USB identifiers, invitations, certificates, raw errors, raw logs, screenshots and input content. No report is uploaded automatically. Existing detailed logs and benchmark files are separate and may contain additional metadata; this export does not copy them.

## Verification and limits

- **Implementation:** sender lifecycle events, session-owned timelines, bounded retirement history, native JSON export and stage-specific recovery guidance.
- **Automated verification:** `ConnectionDiagnosticsSelfTest` covers privacy/schema, bounded histories, monotonic timestamps, duplicate coalescing, terminal-state isolation and concurrent snapshots. Both Apple target builds and the existing Swift regression gate remain required.
- **Local evidence:** the new test and all 76 Swift suites plus 7 production-method fixtures passed; unsigned macOS arm64/x86_64 and iOS Simulator SDK builds passed. The collapsed diagnostics/export controls were rendered and inspected at 480 points in light/dark using synthetic events. The native save dialog and VoiceOver were not exercised.
- **Physical verification:** USB permissions/hotplug, real network recovery, two-device first-frame behaviour and accessibility require hardware acceptance. Synthetic events or successful compilation do not prove these outcomes.
- **Deferred:** receiver-side standalone export and cross-device merging of diagnostic timelines. The sender report deliberately makes no unsupported stage/latency inference.

See [secure pairing](secure-transport.md), [latency definitions](../verification/latency-measurement.md), and [the development workflow](../development/workflow.md).
