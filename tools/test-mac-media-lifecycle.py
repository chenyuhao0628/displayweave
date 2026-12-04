#!/usr/bin/env python3
"""Exercise current Mac UDP/cursor methods with a blocked UI, without a display."""
import argparse
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--source-path', type=pathlib.Path, help='Compare a saved production source snapshot')
args = parser.parse_args()
source = (args.source_path or ROOT / 'Mac/Receiver/StreamReceiver.swift').read_text()

def method(name):
    start = source.index('    private func ' + name + '(')
    end = source.index('\n    private func ', start + 10)
    return source[start:end]

cursor_state = '\n'.join(line for line in source.splitlines()
                         if 'private typealias CursorUpdate =' in line
                         or 'private let cursorDelivery =' in line)
fixture = r'''
import Foundation
import Network

final class AudioProbe {
    func updateVideoPipelineDelay(udpJitterActive: Bool, explicitDelayMs: Double?) {}
}
final class VideoProbe { var isReadyForMoreMediaData = true }
final class MacMediaProbe {
    let queue = DispatchQueue(label: "mac-media-probe")
    var connection: NWConnection? = NWConnection(host: "127.0.0.1", port: 9, using: .tcp)
    var udpMediaSession: UDPMediaReceiverSession?
    var lastUdpMediaEpoch: Int64 = 0
    let audioPlayer = AudioProbe()
    let videoRenderer = VideoProbe()
    var running = true
    var configuredSize: Int? = 1
    var activeConfigVersion: Int64 = 1
    var pendingKeyframeAfterStreamConfig = false
    var waitingForKeyframe = false
    var lastReceived = Date()
    var lastRttMs: Double = 1
    var queueRenderedFps = 60
    var lastCursorSequence: UInt64 = 0
    var onCursor: ((Double, Double, Bool) -> Void)?
    var controls = 0
    func monotonicTime() -> TimeInterval { ProcessInfo.processInfo.systemUptime }
    func send(_ object: [String: Any], on connection: NWConnection) { controls += 1 }
    func handleAnnexB(_ data: Data, on: NWConnection, receivedAtUptime: TimeInterval,
                     isUDP: Bool, captureTimestampMs: Int64) {}
    func handleIncomingAudio(_ audio: UDPMediaAudioPayload, isUDP: Bool) {}
    func requestKeyframe() {}
    func apply(_ config: UDPMediaConfigMessage) {
        queue.sync {
            let object = try! JSONSerialization.jsonObject(with: Data(config.jsonString.utf8)) as! [String: Any]
            configureUDPMedia(object, on: connection!)
        }
    }
    func offerCursor(_ sequence: UInt64) {
        udpMediaSession?.onCursor?(cursorDelivery.generation,
            UDPMediaCursorPayload(sequence: sequence, normalizedX: 0.5, normalizedY: 0.5, visible: true))
        queue.sync {}
    }
__CURSOR_STATE__
__CONFIGURE__
__DELIVER__
}
@main struct MacMediaTest {
    static func main() {
        let probe = MacMediaProbe()
        let first = UDPMediaConfigMessage(sessionEpoch: 10, udpPort: 9, rootSecret: Data(repeating: 1, count: 32))
        let rekey = UDPMediaConfigMessage(sessionEpoch: 10, udpPort: 9, rootSecret: Data(repeating: 2, count: 32))
        probe.apply(first)
        var old = probe.udpMediaSession
        weak var retired: UDPMediaReceiverSession?
        retired = old
        probe.apply(first)
        precondition(probe.udpMediaSession === old && probe.controls == 2)
        var cursors = 0
        probe.onCursor = { _, _, _ in cursors += 1 }
        probe.offerCursor(1) // UI work stays queued while main performs the rekey.
        probe.apply(rekey)
        precondition(probe.udpMediaSession !== old)
        RunLoop.main.run(until: Date().addingTimeInterval(0.03))
        precondition(cursors == 0, "retired UDP cursor must not draw after same-epoch rekey")
        old?.queue.sync {}
        old = nil
        precondition(retired == nil, "pending cursor ownership must not retain the retired session")
        probe.offerCursor(2)
        RunLoop.main.run(until: Date().addingTimeInterval(0.03))
        precondition(cursors == 1, "discarding a stale update must not stall the relay")
        probe.offerCursor(3)
        probe.udpMediaSession?.stop()
        RunLoop.main.run(until: Date().addingTimeInterval(0.03))
        precondition(cursors == 1, "stopped UDP cannot deliver queued UI work")
        probe.udpMediaSession?.queue.sync {}
        print("Mac production UDP methods: queued cursor rekey, replacement delivery, stop and release PASS")
    }
}
'''.replace('__CURSOR_STATE__', cursor_state).replace('__CONFIGURE__', method('configureUDPMedia')).replace('__DELIVER__', method('deliverCursor'))
with tempfile.TemporaryDirectory(prefix='displayweave-mac-media-') as folder:
    folder = pathlib.Path(folder)
    fixture_path = folder / 'Fixture.swift'
    fixture_path.write_text(fixture)
    sources = ['Shared/UDPMediaProtocol.swift', 'Shared/UDPMediaFEC.swift', 'Shared/UDPMediaEngine.swift',
               'Shared/UDPDelayGradientBWE.swift', 'Shared/UDPMediaTransport.swift', 'Mac/LatestValueRelay.swift']
    subprocess.run(['swiftc', *sources, str(fixture_path), '-o', str(folder / 'probe')], cwd=ROOT, check=True)
    subprocess.run([str(folder / 'probe')], check=True)
