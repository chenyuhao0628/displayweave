import Foundation

@main struct ConnectionRecoveryFaultSelfTest {
    static func main() {
        let invalidValues: [Any] = [true, false, "1234", NSNull(), Double.nan, Double.infinity, -1.0]
        for value in invalidValues {
            precondition(!ReceiverControlLivenessPolicy.isHeartbeat(type: "ping", object: ["t": value], peerReady: true))
        }
        for type in ["ping", "pong"] {
            precondition(ReceiverControlLivenessPolicy.isHeartbeat(type: type, object: ["t": 1234.5], peerReady: true))
            precondition(!ReceiverControlLivenessPolicy.isHeartbeat(type: type, object: ["t": 1234.5], peerReady: false))
            precondition(!ReceiverControlLivenessPolicy.isHeartbeat(type: type, object: [:], peerReady: true))
        }
        precondition(!ReceiverControlLivenessPolicy.isHeartbeat(type: "unknown", object: ["t": 1234.5], peerReady: true))

        // Advance a fake monotonic clock through a storm of failure callbacks.
        // Wall time is deliberately absent from the production deadline API.
        for grace in [10.0, 20.0, 30.0] {
            var anchor: TimeInterval?
            for tick in 0...400 {
                let now = 100 + Double(tick) / 10
                anchor = DisconnectGracePolicy.startedAt(existing: anchor, failureObservedAt: now)
                precondition(anchor == 100)
                precondition(DisconnectGracePolicy.hasExpired(startedAt: anchor!, now: now, graceSeconds: grace) == (now >= 100 + grace))
                let remaining = DisconnectGracePolicy.remainingSeconds(startedAt: anchor!, now: now, graceSeconds: grace)
                precondition(remaining >= 0 && remaining <= Int(grace))
            }
        }
        for invalid in [Double.nan, .infinity, -.infinity, 99] {
            precondition(DisconnectGracePolicy.hasExpired(startedAt: 100, now: invalid, graceSeconds: 10))
            precondition(DisconnectGracePolicy.remainingSeconds(startedAt: 100, now: invalid, graceSeconds: 10) == 0)
        }
        for generation in UInt64(0)..<100 {
            for callback in UInt64(0)..<100 {
                precondition(ConnectionGenerationPolicy.accepts(callbackGeneration: callback, currentGeneration: generation,
                    isCurrentObject: true, stopped: false) == (callback == generation))
                precondition(!ConnectionGenerationPolicy.accepts(callbackGeneration: callback, currentGeneration: generation,
                    isCurrentObject: false, stopped: false))
                precondition(!ConnectionGenerationPolicy.acceptsReconnectTask(taskGeneration: callback, currentGeneration: generation, stopped: true))
            }
        }
        print("Connection recovery faults: heartbeat validation, fixed deadlines, invalid clocks and generation isolation PASS")
    }
}
