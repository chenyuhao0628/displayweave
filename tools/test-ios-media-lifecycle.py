#!/usr/bin/env python3
"""Run current PhoneReceiver UDP ownership and timestamp methods without UIKit or capture."""
import argparse
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--source-ref', help='Reproduce a previous PhoneReceiver implementation')
args = parser.parse_args()
source = (subprocess.check_output(['git', 'show', f'{args.source_ref}:iOS/PhoneReceiver.swift'], cwd=ROOT).decode()
          if args.source_ref else (ROOT / 'iOS/PhoneReceiver.swift').read_text())
start = source.index('    private func configureUDPMedia(')
end = source.index('\n    private func ', start + 10)
configure = source[start:end]
start = source.index('        audioPlayer?.updateVideoPipelineDelay?(udpJitterActive: isUDP, explicitDelayMs: -1)')
end = source.index('        enqueueFrame(', start)
timestamp = source[start:end]
fixture = r'''
import Foundation
import Network

@objc protocol AudioRecording {
    @objc optional func updateVideoPipelineDelay(udpJitterActive: Bool, explicitDelayMs: Double)
    @objc optional func recordVideoRender(captureTimestampMs: Int64, renderMonoMs: Double)
}
final class Recorder: NSObject, AudioRecording {
    var timestamps: [Int64] = []
    func recordVideoRender(captureTimestampMs: Int64, renderMonoMs: Double) {
        timestamps.append(captureTimestampMs)
    }
}
final class PhoneMediaProbe {
    let queue = DispatchQueue(label: "phone-media-probe")
    var connection: NWConnection? = NWConnection(host: "127.0.0.1", port: 9, using: .tcp)
    var udpMediaSession: UDPMediaReceiverSession?
    var lastUdpMediaEpoch: Int64 = 0
    var inputSendBudget = InputSendBudget()
    var audioPlayer: (any AudioRecording)? = Recorder()
    var running = true
    var configuredVideo: Int? = 1
    var activeConfigVersion: Int64 = 1
    var pendingKeyframeAfterStreamConfig = false
    var waitingForKeyframe = false
    var lastDataReceived = Date()
    var bytesThisWindow = 0
    var decodeWindow: [Double] = []
    var latestDecodeMs: Double = 0
    var lastRttMs: Double = 1
    var queueRenderedFps = 60
    var lastCursorSequence: UInt64 = 0
    var onCursor: ((Double, Double, Bool) -> Void)?
    var frames = 0
    var audios = 0
    var keyframes = 0
    var controls = 0
    func sendControl(_ object: [String: Any], on connection: NWConnection) { controls += 1 }
    func handleAnnexB(_ data: Data, receivedAtUptime: TimeInterval, isUDP: Bool) { frames += 1 }
    func handleIncomingAudio(_ audio: UDPMediaAudioPayload, isUDP: Bool) { audios += 1 }
    func requestKeyframeIfNeeded() { keyframes += 1 }
    func apply(_ config: UDPMediaConfigMessage) {
        queue.sync {
            let object = try! JSONSerialization.jsonObject(with: Data(config.jsonString.utf8)) as! [String: Any]
            configureUDPMedia(object)
        }
    }
    func record(_ captureMs: Double?) {
        let isUDP = true
        let nowUptime = ProcessInfo.processInfo.systemUptime
__TIMESTAMP__
    }
__CONFIGURE__
}
@main struct PhoneMediaTest {
    static func main() {
        let probe = PhoneMediaProbe()
        let first = UDPMediaConfigMessage(sessionEpoch: 10, udpPort: 9, rootSecret: Data(repeating: 1, count: 32))
        let rekey = UDPMediaConfigMessage(sessionEpoch: 10, udpPort: 9, rootSecret: Data(repeating: 2, count: 32))
        probe.apply(first)
        var old = probe.udpMediaSession
        weak var retired: UDPMediaReceiverSession?
        retired = old
        precondition(old != nil)
        probe.apply(first)
        precondition(probe.udpMediaSession === old && probe.controls == 2, "duplicate config must reuse its session")
        var staleFrame = old?.onFrameReady
        var staleAudio = old?.onAudio
        var staleKeyframe = old?.onKeyframeNeeded
        var cursors = 0
        probe.onCursor = { _, _, _ in cursors += 1 }
        let gen = probe.inputSendBudget.generation
        old?.onCursor?(gen, UDPMediaCursorPayload(sequence: 1, normalizedX: 0.5, normalizedY: 0.5, visible: true))
        probe.queue.sync {} // leave a UI callback pending on main while replacing UDP
        probe.apply(rekey)
        precondition(probe.udpMediaSession !== old, "new root secret in the same TCP epoch must replace UDP")
        let frame = UDPMediaFrameEnvelope(frameId: 1, isKeyframe: true, captureTimestampMs: 1,
            sendTimestampUs: 1, configVersion: 1, annexB: Data([1]), firstArrivalMonoNs: 1)
        staleFrame?(gen, frame)
        staleAudio?(gen, UDPMediaAudioPayload(audioSeq: 1, captureTimestampMs: 1, pcmBytes: Data(repeating: 0, count: 960)))
        staleKeyframe?(gen, "late")
        probe.queue.sync {}
        RunLoop.main.run(until: Date().addingTimeInterval(0.02))
        precondition(probe.frames == 0 && probe.audios == 0 && probe.keyframes == 0 && cursors == 0,
                     "retired callbacks cannot mutate replacement media or UI")
        old?.queue.sync {}
        staleFrame = nil; staleAudio = nil; staleKeyframe = nil; old = nil
        precondition(retired == nil, "production configure closure must not retain the old session")
        for value in [Double.greatestFiniteMagnitude, Double(Int64.max), Double.infinity, Double.nan] { probe.record(value) }
        probe.record(1_700_000_000_123.4)
        precondition((probe.audioPlayer as? Recorder)?.timestamps == [1_700_000_000_123],
                     "audio timestamp conversion ignores unrepresentable peer values")
        probe.udpMediaSession?.stop()
        probe.udpMediaSession?.queue.sync {}
        print("iOS production UDP methods: duplicate config, rekey, stale callbacks, release and timestamp bounds PASS")
    }
}
'''.replace('__CONFIGURE__', configure).replace('__TIMESTAMP__', timestamp)
with tempfile.TemporaryDirectory(prefix='displayweave-phone-media-') as folder:
    folder = pathlib.Path(folder)
    fixture_path = folder / 'Fixture.swift'
    fixture_path.write_text(fixture)
    sources = ['Shared/UDPMediaProtocol.swift', 'Shared/UDPMediaFEC.swift', 'Shared/UDPMediaEngine.swift',
               'Shared/UDPDelayGradientBWE.swift', 'Shared/UDPMediaTransport.swift', 'Shared/InputSendBudget.swift']
    subprocess.run(['swiftc', *sources, str(fixture_path), '-o', str(folder / 'probe')], cwd=ROOT, check=True)
    subprocess.run([str(folder / 'probe')], check=True)
