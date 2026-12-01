import Foundation

@main
enum UDPMediaAdmissionSelfTest {
    static func main() {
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
        precondition(receiver.dispatchFrame(on: destination) { delivered += 1 })
        precondition(receiver.dispatchFrame(on: destination) { delivered += 1 })
        precondition(!receiver.dispatchFrame(on: destination) { delivered += 1 })
        precondition(!receiver.isActive, "overflow stops feedback so the sender falls back to TCP")
        destination.resume()
        destination.sync {}
        precondition(delivered == 0, "retired pending frames cannot reach the decoder")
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
            var accepted = 0
            for _ in 0..<100 {
                if sender.sendFrame(annexB: Data(repeating: 1, count: 4096), isKeyframe: true,
                    captureTimestampMs: 1, configVersion: 1) { accepted += 1 }
            }
            sender.stop()
            sender.queue.resume()
            sender.queue.sync {}
            precondition(accepted <= 2, "unprocessed frame closures must have a two-frame ceiling")
            precondition(fallbackCount == 1, "queue overflow emits one fallback despite repeated submissions")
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
