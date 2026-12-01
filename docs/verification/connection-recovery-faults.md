[English](connection-recovery-faults.md) | [简体中文](connection-recovery-faults.zh-CN.md)

# Connection recovery fault regression

## Implemented

Sender control admission previously refreshed its watchdog and cleared the reconnect deadline before parsing JSON or validating peer readiness. Malformed payloads and unknown control types could therefore count as proof of life. The production-method fixture reproduced this with `not JSON` before the fix.

The sender now counts a validated hello, accepted protocol progress, or a well-formed ping/pong from an already admitted peer. Boolean, missing, negative, non-finite and string heartbeat timestamps do not refresh activity. Both legacy ping and pong remain accepted; transport/TLS readiness alone does not clear recovery grace. No wire framing, identifiers, preferences or trust policy changes.

Watchdog/reconnect deadlines now use monotonic uptime rather than wall time. Existing 10-second established, 20-second accessory and at-least-30-second initial recovery budgets are preserved. Repeated failures retain the original anchor and one queued reconnect. Expiry invalidates the transport and cancels delayed work before notifying the owner once, so an expired timer cannot dial again while cleanup is pending.

## Automated verification

```sh
python3 tools/test-sender-recovery.py
./tools/run-swift-self-tests.sh
```

The Python fixture extracts current production control-admission, activity-update, reconnect and cancellation methods. Its scheduler holds real work items until the test explicitly runs them; it does not open a socket, capture a display or sleep through a timeout. Assertions cover malformed/unknown input, pre-hello rejection, valid ping/pong, duplicate failure bursts, cancellation, expiry and one-shot ownership callbacks. `--admission-only --source-path <saved-source>` can compare the admission regression with a pre-fix snapshot.

`ConnectionRecoveryFaultSelfTest` advances a fake monotonic clock across 10/20/30-second budgets, checks invalid clock inputs and heartbeat fields, and exercises stale-object/generation combinations. Existing `SessionLifetimeSelfTest` verifies cleanup completes before failure/replacement and is performed once; the complete gate includes Apple/Android transport and role policies.

Local verification passed: 77 standalone Swift suites and 8 production-method fixtures; unsigned macOS arm64/x86_64 build; bilingual documentation, release integrity and whitespace checks. The saved pre-fix admission source fails the same malformed-control assertion.

## Physical verification and deferred work

Physical network drops, cable removal, device sleep/wake, permissions and recovery latency are **SKIP** in this fixture. Follow [quick recovery](quick-recovery-checklist.md) and the [benchmark procedure](benchmark-guide.md) on actual devices. Record first-frame recovery and resource growth separately. Use [connection diagnostic export](../guides/connection-diagnostics.md) to retain stage evidence.

No public release is published by this change. Source/fixture success does not establish two-device reliability or performance.
