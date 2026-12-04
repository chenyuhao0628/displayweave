import Foundation

@main
enum UDPMediaAdmissionSelfTest {
    static func main() {
        testBacklogPolicy()
        let modes = CommandLine.arguments.count > 1 ? [CommandLine.arguments[1]] : ["queue", "oversize", "retention", "receiver"]
        for mode in modes {
            if mode == "retention" {
                testStoppedCallbacksReleaseSession()
            } else if mode == "receiver" {
                testReceiverBounds()
            } else {
                testSenderAdmission(mode: mode)
            }
        }
        print("UDP media admission: bounded queued frames, oversized fallback and callback cleanup PASS")
    }

    private static func testBacklogPolicy() {
        var policy = UDPMediaBacklogPolicy(limit: 2)
        precondition(policy.evaluate(pending: 0, now: 10) == .admit)
        precondition(policy.evaluate(pending: 2, now: 10) == .drop)
        precondition(policy.evaluate(pending: 2, now: 10.4) == .drop)
        precondition(policy.evaluate(pending: 1, now: 10.45) == .admit, "partial drain admits but keeps the window")
        precondition(policy.evaluate(pending: 2, now: 10.5) == .retire, "backlog that never drains retires")
        var recovered = UDPMediaBacklogPolicy(limit: 2)
        precondition(recovered.evaluate(pending: 2, now: 10) == .drop)
        precondition(recovered.evaluate(pending: 0, now: 10.3) == .admit, "a full drain resets the window")
        precondition(recovered.evaluate(pending: 2, now: 10.6) == .drop)
        precondition(recovered.evaluate(pending: 2, now: .nan) == .retire)
    }

    private static func testReceiverBounds() {
        let config = UDPMediaConfigMessage(sessionEpoch: 789, udpPort: 9,
            rootSecret: Data(repeating: 1, count: 32))
        let receiver = UDPMediaReceiverSession(config: config, generation: 1, senderHost: "127.0.0.1")!
        receiver.updateReceiverTelemetry(rttMs: Double.greatestFiniteMagnitude, decodeQueueMs: Int.max, renderFps: Int.max)
        receiver.queue.sync {}
        precondition(receiver.matchesConfiguration(config))
        let changed = UDPMediaConfigMessage(sessionEpoch: 789, udpPort: 9, rootSecret: Data(repeating: 2, count: 32))
        precondition(!receiver.matchesConfiguration(changed), "same epoch with new keys is a replacement")
        let destination = DispatchQueue(label: "blocked-frame-delivery")
        destination.suspend()
        var delivered = 0
        var keyframeRequests = 0
        receiver.onKeyframeNeeded = { _, _ in keyframeRequests += 1 }
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: true) { delivered += 1 })
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        precondition(!receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        precondition(receiver.isActive, "a momentary decoder backlog drops the frame instead of closing UDP")
        precondition(keyframeRequests == 1, "the first dropped frame asks for one keyframe")
        precondition(!receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        precondition(keyframeRequests == 1, "repeated drops while waiting do not storm keyframe requests")
        destination.resume()
        destination.sync {}
        precondition(delivered == 2)
        precondition(!receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 },
                     "predictive frames after a drop wait for the requested keyframe")
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: true) { delivered += 1 })
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        destination.sync {}
        precondition(delivered == 4, "the keyframe restores normal delivery")

        destination.suspend()
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: true) { delivered += 1 })
        precondition(receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        precondition(!receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        Thread.sleep(forTimeInterval: UDPMediaBacklogPolicy.sustainedSeconds + 0.1)
        precondition(!receiver.dispatchFrame(on: destination, isKeyframe: false) { delivered += 1 })
        precondition(!receiver.isActive, "a sustained backlog stops feedback so the sender falls back to TCP")
        destination.resume()
        destination.sync {}
        precondition(delivered == 4, "retired pending frames cannot reach the decoder")
        receiver.queue.sync {}
    }

    private static func testSenderAdmission(mode: String) {
        let ready = DispatchSemaphore(value: 0)
        let sender = UDPMediaSenderSession(sessionEpoch: 123, wireGeneration: 1,
            initialBitrate: 50_000_000, bitrateBounds: 10_000_000...100_000_000,
            peerHost: "127.0.0.1", peerPort: nil)!
        defer { sender.stop() }
        sender.onReady = { _, _ in ready.signal() }
        let receiver = UDPMediaReceiverSession(config: sender.makeConfigMessage(), generation: 1,
            senderHost: "127.0.0.1")!
        defer { receiver.stop() }
        precondition(ready.wait(timeout: .now() + 2) == .success)
        precondition(sender.isReady)
        var fallbackCount = 0
        sender.onFallbackToTCP = { _, _, _ in fallbackCount += 1 }
        if mode == "oversize" {
            let tooLarge = Data(repeating: 1, count: Int(UDPMediaHeader.maxFragmentsPerFrame)
                * UDPMediaHeader.maxPayloadLength)
            precondition(!sender.sendFrame(annexB: tooLarge, isKeyframe: true,
                captureTimestampMs: 1, configVersion: 1),
                "an unpacketizable frame must return to TCP instead of being silently accepted")
            precondition(!sender.isReady, "oversized frames retire UDP before the TCP fallback")
            sender.queue.sync {}
            precondition(fallbackCount == 1, "oversize emits one serialized fallback notification")
        } else {
            // Block expensive packetization deterministically. Admission must be bounded
            // before DispatchQueue retains the frame, independently of the packet pacer.
            sender.queue.suspend()
            var accepted = 0, dropped = 0
            for _ in 0..<100 {
                switch sender.submitFrame(annexB: Data(repeating: 1, count: 4096), isKeyframe: true,
                    captureTimestampMs: 1, configVersion: 1) {
                case .accepted: accepted += 1
                case .dropped: dropped += 1
                case .unavailable: break
                }
            }
            precondition(accepted <= 2, "unprocessed frame closures must have a two-frame ceiling")
            precondition(dropped == 100 - accepted, "a momentary backlog drops frames")
            precondition(sender.isReady && fallbackCount == 0, "a momentary backlog keeps UDP")
            Thread.sleep(forTimeInterval: UDPMediaBacklogPolicy.sustainedSeconds + 0.1)
            precondition(sender.submitFrame(annexB: Data(repeating: 1, count: 4096), isKeyframe: true,
                captureTimestampMs: 1, configVersion: 1) == .unavailable)
            precondition(!sender.isReady, "a sustained backlog retires UDP")
            sender.queue.resume()
            sender.queue.sync {}
            precondition(fallbackCount == 1, "sustained overflow emits one serialized fallback")
        }
    }

    private static func testStoppedCallbacksReleaseSession() {
        weak var retired: UDPMediaReceiverSession?
        func makeReceiver() -> UDPMediaReceiverSession {
            let config = UDPMediaConfigMessage(sessionEpoch: 456, udpPort: 9,
                rootSecret: Data(repeating: 1, count: 32))
            let session = UDPMediaReceiverSession(config: config, generation: 1, senderHost: "127.0.0.1")!
            session.onFrameReady = { _, _ in
                session.updateReceiverTelemetry(rttMs: 1, decodeQueueMs: 0, renderFps: 60)
            }
            return session
        }
        var owner: UDPMediaReceiverSession? = makeReceiver()
        retired = owner
        owner?.stop()
        owner?.queue.sync {}
        owner = nil
        precondition(retired == nil, "stop must release callbacks that capture the retired session")
    }
}
