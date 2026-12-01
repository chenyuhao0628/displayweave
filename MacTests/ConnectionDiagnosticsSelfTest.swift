import Foundation

@main struct ConnectionDiagnosticsSelfTest {
    static func main() throws {
        let recorder = ConnectionDiagnosticRecorder(route: .androidAccessory, startedAt: 100)
        recorder.record(.connecting, at: 101)
        recorder.record(.awaitingHello, security: .pairedTLS, media: .tcp, at: 102)
        precondition(recorder.snapshot().latest.stage != .streaming, "TCP/TLS readiness must not imply rendered video")
        recorder.record(.awaitingFirstFrame, at: 103)
        recorder.record(.streaming, at: 104)
        recorder.record(media: .udp, at: 105)
        let beforeDuplicate = recorder.snapshot().events.count
        recorder.record(media: .udp, at: 106)
        precondition(recorder.snapshot().events.count == beforeDuplicate, "duplicate events consume bounded history")
        recorder.record(media: .tcp, issue: .udpFallback, at: 107)
        precondition(recorder.snapshot().latest.stage == .streaming)
        precondition(recorder.snapshot().latest.media == .tcp)
        recorder.record(.recovering, issue: .transportLost, at: 108)
        recorder.record(.failed, issue: .peerTimeout, at: 109)
        let failed = recorder.snapshot()
        recorder.record(.streaming, at: 110)
        recorder.record(.stopped, issue: .userDisconnected, at: 111)
        precondition(recorder.snapshot() == failed, "late callbacks must not replace a terminal failure")
        precondition(!failed.latest.recoveryAction.isEmpty)

        let bounded = ConnectionDiagnosticRecorder(route: .lan, startedAt: 100)
        for index in 0..<1_000 {
            bounded.record(index.isMultiple(of: 2) ? .connecting : .recovering, at: Double(index + 100))
        }
        let snapshot = bounded.snapshot()
        precondition(snapshot.events.count == ConnectionDiagnosticRecorder.eventLimit)
        precondition(snapshot.discardedEventCount > 0)
        bounded.record(.awaitingHello, at: .nan)
        bounded.record(.configuring, at: -1)
        let times = bounded.snapshot().events.map(\.elapsedMilliseconds)
        precondition(times == times.sorted(), "relative timestamps must be finite and monotonic")

        var archive = ConnectionDiagnosticArchive()
        for _ in 0..<40 {
            archive.append(ConnectionDiagnosticRecorder(route: .lan).snapshot())
        }
        precondition(archive.sessions.count == ConnectionDiagnosticArchive.sessionLimit)
        archive.append(failed)
        archive.append(failed)
        precondition(archive.sessions.filter { $0.id == failed.id }.count == 1)
        let report = ConnectionDiagnosticReport(sessions: archive.sessions, discovery: .permissionDenied)
        let data = try report.jsonData()
        let object = try JSONSerialization.jsonObject(with: data) as! [String: Any]
        precondition(Set(object.keys) == ["schemaVersion", "discovery", "sessions"])
        let text = String(decoding: data, as: UTF8.self)
        for forbidden in ["deviceName", "deviceID", "hostname", "fingerprint", "invitation", "serial", "192.168"] {
            precondition(!text.contains(forbidden), "export must use an allowlist without identifiers or raw logs")
        }
        _ = try JSONDecoder().decode(ConnectionDiagnosticReport.self, from: data)

        let concurrent = ConnectionDiagnosticRecorder(route: .appleUSB)
        DispatchQueue.concurrentPerform(iterations: 1_000) { index in
            concurrent.record(index.isMultiple(of: 2) ? .connecting : .recovering)
            _ = concurrent.snapshot()
        }
        concurrent.record(.stopped, issue: .userDisconnected)
        precondition(concurrent.snapshot().latest.stage == .stopped)
        precondition(concurrent.snapshot().events.count <= ConnectionDiagnosticRecorder.eventLimit)
        print("Connection diagnostics: stage evidence, privacy, bounds, terminal ownership and concurrent snapshots PASS")
    }
}
