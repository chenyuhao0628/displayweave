#!/usr/bin/env python3
"""Exercise current sender control admission with malformed and pre-hello traffic."""
import argparse
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--admission-only', action='store_true', help='Isolate the pre-fix admission regression')
parser.add_argument('--source-path', type=Path, help='Compare a saved pre-fix sender source')
args = parser.parse_args()
source = (args.source_path or ROOT / 'Mac/MacSender.swift').read_text()
start = source.index('    private func handleControl(')
end = source.index('\n        switch type {', start)
control = source[start:end] + '\n    }'
activity = ''
if '    private func recordValidatedPeerActivity(' in source:
    start = source.index('    private func recordValidatedPeerActivity(')
    end = source.index('\n    private func ', start + 10)
    activity = source[start:end]
def method(name):
    start = source.index('    private func ' + name + '(')
    index = source.index('{', start) + 1
    depth = 1
    while depth:
        if source[index] == '{':
            depth += 1
        elif source[index] == '}':
            depth -= 1
        index += 1
    return source[start:index]

recovery = r'''
final class ResetProbe { func reset() {}; func cancelPress() {} }
enum SenderDisconnectReason { case connectionLost }
final class ScheduledQueue {
    var items: [DispatchWorkItem] = []
    func asyncAfter(deadline: DispatchTime, execute item: DispatchWorkItem) { items.append(item) }
}
final class RecoveryProbe: @unchecked Sendable {
    let queue = ScheduledQueue()
    let desktopInput = ResetProbe(), pencilActions = ResetProbe()
    var inputInjector: ResetProbe? = ResetProbe()
    var stopped = false, connectionReady = true, everConnected = true
    var pencilExtendedNegotiated = false, pencilNegotiated = false
    var disconnectedSince: TimeInterval?
    var disconnectGraceSeconds: TimeInterval = 10
    var disconnectCallbackPending = false
    var helloContinuation: CheckedContinuation<Void, Error>?
    var reconnectWorkItem: DispatchWorkItem?
    var reconnectGeneration: UInt64 = 0
    var dialGeneration = 0, pendingSends = 2, pendingTCPAudioSends = 1
    var pendingSendStartedAt: [UInt64: TimeInterval] = [1: 100]
    var invalidations = 0, dials = 0
    let diagnostics = ConnectionDiagnosticRecorder(route: .androidADB)
    @MainActor var onDisconnected: ((SenderDisconnectReason) -> Void)?
    func status(_ text: String) async {}
    func invalidateConnection() { invalidations += 1 }
    func connect() { dials += 1 }
    func recordDiagnostic(_ stage: ConnectionStage? = nil, media: ConnectionMediaPath? = nil, issue: ConnectionIssue? = nil) {
        diagnostics.record(stage, media: media, issue: issue)
    }
    func fail() { scheduleReconnect() }
    func cancel() { stopped = true; cancelPendingReconnect() }
    func expire() { disconnectedSince = ProcessInfo.processInfo.systemUptime - 100; scheduleReconnect() }
__SCHEDULE__
__CANCEL__
}
'''
recovery_test = r'''
        let recovery = RecoveryProbe()
        recovery.fail()
        let anchor = recovery.disconnectedSince
        for _ in 0..<100 { recovery.fail() }
        precondition(recovery.queue.items.count == 1 && recovery.invalidations == 1, "duplicate failures stacked reconnects")
        precondition(recovery.disconnectedSince == anchor, "duplicate failures extended the deadline")
        precondition(recovery.pendingSends == 0 && recovery.pendingSendStartedAt.isEmpty)
        recovery.cancel()
        recovery.queue.items.forEach { $0.perform() }
        precondition(recovery.dials == 0, "cancelled recovery resurrected a stopped session")

        let expired = RecoveryProbe()
        var disconnects = 0
        expired.onDisconnected = { _ in disconnects += 1 }
        expired.fail()
        expired.expire()
        expired.queue.items.forEach { $0.perform() }
        for _ in 0..<10 { expired.expire(); await Task.yield() }
        for _ in 0..<200 where disconnects == 0 { await Task.yield() }
        precondition(disconnects == 1, "expiry must notify its owner once")
        precondition(expired.dials == 0 && expired.reconnectWorkItem == nil, "expired budget retained a delayed dial")
        precondition(expired.diagnostics.snapshot().latest.stage == .failed)
        print("Sender production reconnect: duplicate failures, cancellation, one-shot expiry and retired work PASS")
'''
if args.admission_only:
    recovery, recovery_test = '', ''
else:
    recovery = recovery.replace('__SCHEDULE__', method('scheduleReconnect')).replace('__CANCEL__', method('cancelPendingReconnect'))

fixture = r'''
import Foundation
enum Log { static func info(_ message: String) {} }
final class AdmissionProbe {
    var connectionReady = false
    var lastReceived = Date(timeIntervalSince1970: 100) // old-source comparison
    var lastPeerActivity: TimeInterval = 100
    var disconnectedSince: TimeInterval? = 100
    var disconnectCallbackPending = true
    var receiverPeerKind = ReceiverPeerKind.android
    var closes = 0
    func handleConnectionClosure(_ action: ConnectionClosureAction) { closes += 1 }
    func offer(_ text: String) { handleControl(Data(text.utf8)) }
__CONTROL__
__ACTIVITY__
}
__RECOVERY__
@main struct SenderAdmissionTest {
    @MainActor static func main() async {
        let probe = AdmissionProbe()
        for ready in [false, true] {
            probe.connectionReady = ready
            for payload in ["not JSON", "{}", #"{"type":"futureUnknown"}"#, #"{"type":"ping","t":true}"#, #"{"type":"ping","t":"bad"}"#] {
                probe.disconnectedSince = 100
                probe.lastPeerActivity = 100
                probe.offer(payload)
                precondition(probe.disconnectedSince == 100, "malformed/unrecognized controls cleared recovery grace")
                precondition(probe.lastPeerActivity == 100, "invalid controls refreshed peer activity")
            }
        }
        probe.connectionReady = false
        probe.offer(#"{"type":"ping","t":1234}"#)
        precondition(probe.disconnectedSince == 100, "heartbeat before hello must not establish readiness")
        probe.connectionReady = true
        for kind in ["ping", "pong"] {
            probe.disconnectedSince = 100
            probe.offer("{\"type\":\"\(kind)\",\"t\":1234}")
            precondition(probe.disconnectedSince == nil && probe.lastPeerActivity > 100, "valid legacy heartbeat lost compatibility")
            precondition(!probe.disconnectCallbackPending)
        }
        __RECOVERY_TEST__
        print("Sender production admission: malformed/unknown traffic, pre-hello rejection and valid ping/pong PASS")
    }
}
'''.replace('__CONTROL__', control).replace('__ACTIVITY__', activity).replace('__RECOVERY__', recovery).replace('__RECOVERY_TEST__', recovery_test)
with tempfile.TemporaryDirectory(prefix='displayweave-sender-admission-') as folder:
    folder = Path(folder)
    path = folder / 'Fixture.swift'
    path.write_text(fixture)
    sources = ['Mac/DesktopResolution.swift', 'Mac/FrameSizePolicy.swift', 'Mac/RefreshRatePolicy.swift',
               'Mac/StreamEncodingPolicy.swift', 'Mac/StreamSettings.swift', 'Mac/TransportSelectionPolicy.swift',
               'Mac/ConnectionDiagnostics.swift']
    if (ROOT / 'Mac/ReceiverControlLivenessPolicy.swift').exists():
        sources.append('Mac/ReceiverControlLivenessPolicy.swift')
    subprocess.run(['swiftc', *sources, str(path), '-o', str(folder / 'probe')], cwd=ROOT, check=True, timeout=90)
    subprocess.run([str(folder / 'probe')], check=True, timeout=20)
