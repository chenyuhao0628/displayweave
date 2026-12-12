import Foundation

private func expect(_ condition: @autoclosure () -> Bool, _ message: String) {
    if !condition() { fatalError(message) }
}

@main
struct BenchmarkIntegrationPolicySelfTest {
    static func main() throws {
        let launch = BenchmarkLaunchOptions.parse([
            "DisplayWeave", "-benchmark-auto", "-benchmark-scene", "testPattern120",
            "-benchmark-duration", "300"
        ])
        expect(launch == BenchmarkLaunchOptions(
            autoStart: true, scene: .testPattern120, duration: .extended),
            "benchmark launch arguments parse deterministically")
        expect(!BenchmarkLaunchOptions.parse(["DisplayWeave"]).autoStart,
               "benchmark does not auto-start without explicit flag")
        expect(!launch.tcpOnly, "normal launches preserve UDP negotiation")
        expect(BenchmarkLaunchOptions.parse(["DisplayWeave", "-benchmark-tcp-only"]).tcpOnly,
               "an explicit development launch can select a TCP comparison baseline")
        expect(BenchmarkDuration(rawValue: 1800) != nil, "30-minute endurance recording must be selectable")
        expect(BenchmarkDuration(rawValue: 7200) != nil, "two-hour endurance recording must be selectable")
        expect(BenchmarkDuration(rawValue: 7201) == nil, "endurance options remain bounded")
        let soak = BenchmarkPhasePolicy(runSeconds: 7200)
        expect(soak.phase(elapsedSeconds: 7229.999) == .run, "soak includes the full two-hour run after warmup")
        expect(soak.phase(elapsedSeconds: 7230) == .finished, "soak ends at its fixed deadline")
        let statsData = Data(#"{"type":"stats","receivedFps":117.5,"actualBitrateMbps":42.25,"androidQueueDepth":2}"#.utf8)
        let decoded = try BenchmarkControlPolicy.receiverStats(from: statsData)
        expect(decoded?.receivedFps == 117.5, "stats controls decode as ReceiverStats")
        expect(decoded?.actualBitrateMbps == 42.25, "receiver wire bitrate remains distinct")
        // Peer-controlled counters must never reach a trapping Int(Double) conversion.
        for hostile in ["1e300", "-1e300", "9.223372036854776e18", "1e19"] {
            let hostileData = Data("{\"type\":\"stats\",\"androidDroppedFrames\":\(hostile),\"androidCongestionDrops\":\(hostile),\"androidQueueDepth\":\(hostile)}".utf8)
            let hostileStats = try BenchmarkControlPolicy.receiverStats(from: hostileData)
            let expected = hostile.hasPrefix("-") ? 0 : Int(BenchmarkControlPolicy.maxReceiverCounter)
            expect(BenchmarkControlPolicy.counter(hostileStats?.androidDroppedFrames) == expected,
                   "out-of-range dropped frames are clamped (\(hostile))")
            expect(BenchmarkControlPolicy.counter(hostileStats?.androidCongestionDrops) == expected,
                   "out-of-range congestion drops are clamped (\(hostile))")
            expect(BenchmarkControlPolicy.counter(hostileStats?.androidQueueDepth) == expected,
                   "out-of-range queue depth is clamped (\(hostile))")
        }
        expect(BenchmarkControlPolicy.counter(.nan) == 0, "NaN counter reads as zero")
        expect(BenchmarkControlPolicy.counter(.infinity) == 0, "infinite counter reads as zero")
        expect(BenchmarkControlPolicy.counter(-.infinity) == 0, "negative infinite counter reads as zero")
        expect(BenchmarkControlPolicy.counter(nil) == 0, "missing counter reads as zero")
        expect(BenchmarkControlPolicy.counter(-3) == 0, "negative counter reads as zero")
        expect(BenchmarkControlPolicy.counter(7.9) == 7, "normal counter keeps its truncated value")
        expect(BenchmarkControlPolicy.sanitizedCounter(.nan) == nil, "decode boundary drops non-finite counters")
        expect(decoded?.androidQueueDepth == 2, "normal queue depth survives the decode boundary")
        let nonStats = try BenchmarkControlPolicy.receiverStats(
            from: Data(#"{"type":"hello"}"#.utf8))
        expect(nonStats == nil,
               "non-stats controls are ignored")

        let pong = try BenchmarkControlPolicy.pongData(
            pingTimestamp: 1000, macReceivedTimestamp: 1010, macSentTimestamp: 1011)
        let object = try JSONSerialization.jsonObject(with: pong) as! [String: Any]
        expect(object["type"] as? String == "pong", "pong type")
        expect(object["t"] as? Double == 1000, "pong echoes Android timestamp")
        expect(object["mt"] as? Double == 1011, "legacy mt remains the Mac send timestamp")
        expect(object["mr"] as? Double == 1010, "pong includes Mac receive timestamp")
        expect(object["ms"] as? Double == 1011, "pong includes Mac send timestamp")

        expect(!BenchmarkRecordingGate.shouldAppend(isRecorderActive: false, hasReceiverStats: true),
               "inactive recorder never appends")
        expect(BenchmarkRecordingGate.shouldAppend(isRecorderActive: true, hasReceiverStats: true),
               "active recorder appends receiver samples")
        expect(!BenchmarkRecordingGate.shouldAppend(isRecorderActive: true, hasReceiverStats: false),
               "a sample requires receiver stats")

        let policy = BenchmarkPhasePolicy(warmupSeconds: 30, runSeconds: 180)
        expect(policy.phase(elapsedSeconds: 0) == .warmup, "starts in warmup")
        expect(policy.phase(elapsedSeconds: 29.999) == .warmup, "warmup lasts 30 seconds")
        expect(policy.phase(elapsedSeconds: 30) == .run, "run follows warmup")
        expect(policy.phase(elapsedSeconds: 210) == .finished, "finishes after selected duration")
        let fractional = BenchmarkControlPolicy.seconds(from: .seconds(29.999))
        expect(abs(fractional - 29.999) < 0.000_001, "duration conversion preserves attoseconds")
        expect(policy.phase(elapsedSeconds: fractional) == .warmup,
               "fractional warmup boundary stays precise")
        print("BenchmarkIntegrationPolicySelfTest PASS")
    }
}
