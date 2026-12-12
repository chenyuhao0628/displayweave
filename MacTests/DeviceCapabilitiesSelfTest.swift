import Foundation

func assertEqual<T: Equatable>(_ expected: T, _ actual: T, _ message: String) {
    if expected != actual {
        fatalError("\(message): expected \(expected), got \(actual)")
    }
}

@main
struct DeviceCapabilitiesSelfTest {
    static func main() throws {
        let oldHello = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":1920,"pixelsHigh":1080,"scale":2.0,"device":"Android"}
        """.utf8))
        assertEqual(60, oldHello.negotiatedRefreshRate,
                    "old hello defaults display refresh to 60Hz")
        assertEqual(60, oldHello.negotiatedMaxFps,
                    "old hello defaults max fps to 60")
        assertEqual(["h264"], oldHello.negotiatedSupportedCodecs,
                    "old hello defaults codec support to H.264")
        assertEqual("h264", oldHello.negotiatedPreferredCodec,
                    "old hello defaults preferred codec to H.264")

        let legacyIOSHello = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":1320,"pixelsHigh":2868,"scale":3.0,"device":"iPhone"}
        """.utf8))
        assertEqual("iPhone", legacyIOSHello.kind,
                    "legacy iOS device kind is retained")
        assertEqual(60, legacyIOSHello.negotiatedMaxFps,
                    "legacy iOS defaults to 60 fps")
        assertEqual(["h264"], legacyIOSHello.negotiatedSupportedCodecs,
                    "legacy iOS remains H.264")
        assertEqual(false, legacyIOSHello.supportsProtocolV2,
                    "legacy iOS must stay on the legacy wire path")
        assertEqual(false, legacyIOSHello.supportsBinaryFrameHeaderV2,
                    "legacy iOS must never receive the Android binary frame header")
        assertEqual(nil, legacyIOSHello.negotiatedMaxFrameBytes,
                    "legacy iOS keeps the existing unnegotiated frame path")
        assertEqual("unknown", legacyIOSHello.negotiatedTransport,
                    "legacy iOS needs no transport field")

        let modernHello = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":2560,"pixelsHigh":1600,"scale":2.0,
         "refreshRate":120,"maxFps":120,"supportedCodecs":["HEVC","H264"],
         "preferredCodec":"HEVC","deviceModel":"Android Tablet","androidSdk":35,
         "transport":"wifi","protocolVersion":2,
         "capabilities":["streamConfigAck","decoderReady","firstFrameRendered",
                         "sessionEpoch","configVersion","frameSequence","maxFrameBytes",
                         "binaryFrameHeaderV2"],
         "maxFrameBytes":8388608}
        """.utf8))
        assertEqual(120, modernHello.negotiatedRefreshRate,
                    "modern hello preserves 120Hz display capability")
        assertEqual(120, modernHello.negotiatedMaxFps,
                    "modern hello preserves 120fps capability")
        assertEqual(["hevc", "h264"], modernHello.negotiatedSupportedCodecs,
                    "codec names are normalized")
        assertEqual("hevc", modernHello.negotiatedPreferredCodec,
                    "supported HEVC preference is preserved")
        assertEqual("wifi", modernHello.negotiatedTransport,
                    "transport metadata is preserved")
        assertEqual(true, modernHello.supportsProtocolV2,
                    "complete Android capability advertisement enables protocol v2")
        assertEqual(true, modernHello.supportsBinaryFrameHeaderV2,
                    "the independent capability enables the binary frame header")
        assertEqual(8 * 1_024 * 1_024, modernHello.negotiatedMaxFrameBytes,
                    "negotiated Android v2 frame limit is retained")

        let partialV2 = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"pixelsWide":2560,"pixelsHigh":1600,"scale":2.0,"device":"Android",
         "protocolVersion":2,"capabilities":["streamConfigAck","decoderReady"]}
        """.utf8))
        assertEqual(false, partialV2.supportsProtocolV2,
                    "partial capability sets must fall back to the legacy wire path")
        assertEqual(false, partialV2.supportsBinaryFrameHeaderV2,
                    "partial capability sets cannot enable binary framing")
        assertEqual(nil, partialV2.negotiatedMaxFrameBytes,
                    "partial capability sets cannot enable large frames")

        let coreOnlyV2 = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"pixelsWide":2560,"pixelsHigh":1600,"scale":2.0,"device":"Android",
         "protocolVersion":2,"capabilities":["streamConfigAck","decoderReady",
         "firstFrameRendered","sessionEpoch","configVersion","frameSequence"]}
        """.utf8))
        assertEqual(true, coreOnlyV2.supportsProtocolV2,
                    "core protocol v2 remains usable without binary framing")
        assertEqual(false, coreOnlyV2.supportsBinaryFrameHeaderV2,
                    "missing independent capability preserves JSON telemetry framing")

        let excessiveFrameLimit = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"pixelsWide":2560,"pixelsHigh":1600,"scale":2.0,"device":"Android",
         "protocolVersion":2,"capabilities":["streamConfigAck","decoderReady",
         "firstFrameRendered","sessionEpoch","configVersion","frameSequence","maxFrameBytes"],
         "maxFrameBytes":33554432}
        """.utf8))
        assertEqual(16 * 1_024 * 1_024, excessiveFrameLimit.negotiatedMaxFrameBytes,
                    "advertised limits are clamped to the absolute safety ceiling")

        let unsupportedPreference = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"pixelsWide":1280,"pixelsHigh":720,"scale":1.0,
         "maxFps":144,"supportedCodecs":["h264"],"preferredCodec":"vp9"}
        """.utf8))
        assertEqual(120, unsupportedPreference.negotiatedMaxFps,
                    "reported refresh values are bucketed to supported fps")
        assertEqual("h264", unsupportedPreference.negotiatedPreferredCodec,
                    "unsupported codec preference falls back to H.264")

        for dimensions in [(0, 1080), (-1, 1080), (Int.max, 2), (16384, 16384)] {
            let data = Data("{\"pixelsWide\":\(dimensions.0),\"pixelsHigh\":\(dimensions.1),\"scale\":2}".utf8)
            let invalid = try JSONDecoder().decode(PhoneInfo.self, from: data)
            precondition(!invalid.hasValidGeometry, "invalid geometry reached capture sizing")
        }
        precondition(oldHello.hasValidGeometry && modernHello.hasValidGeometry)

        // Double(Int.max) rounds up to 2^63: comparison against that value
        // must not allow a trapping conversion during peer hello decoding.
        for dimensions in ["9.223372036854776e18", "1e100", "-1e100"] {
            for prefix in ["", "\"pixelsWide\":1920,\"pixelsHigh\":1080,\"scale\":2,"] {
                let data = Data("{\"pixelsWide\":1920,\"pixelsHigh\":1080,\"scale\":2,\"panel\":{\(prefix)\"millimetersWide\":\(dimensions),\"millimetersHigh\":300}}".utf8)
                let info = try JSONDecoder().decode(PhoneInfo.self, from: data)
                precondition(info.hasValidGeometry && info.panel?.millimetersWide == nil,
                             "unrepresentable millimeters must be ignored without crashing")
                precondition(info.panel?.millimetersHigh == 300, "valid physical dimensions survive")
            }
        }

        let upgradedHello = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":2732,"pixelsHigh":2048,"scale":2.0,"device":"iPad",
         "panel":{"millimetersWide":280.6,"millimetersHigh":214.9},
         "capabilities":["udpMediaV1","udpCursorV1","udpAudioV1","tcpAudioV1","audioOpusV1","hevc5kV1","displayP3"],
         "inputCaps":["pencil-v2","mac-input-v1"]}
        """.utf8))
        assertEqual(281, upgradedHello.panel?.millimetersWide,
                    "partial panel physical width decodes fractional mm safely")
        assertEqual(215, upgradedHello.panel?.millimetersHigh,
                    "partial panel physical height decodes fractional mm safely")
        assertEqual(true, upgradedHello.supportsUDPMediaV1, "udpMediaV1 detected")
        assertEqual(true, upgradedHello.supportsUDPCursorV1, "udpCursorV1 detected")
        assertEqual(true, upgradedHello.supportsUDPAudioV1, "udpAudioV1 detected")
        assertEqual(true, upgradedHello.supportsTCPAudioV1, "tcpAudioV1 detected")
        assertEqual(true, upgradedHello.supportsAudioOpusV1, "audioOpusV1 detected")
        assertEqual(true, upgradedHello.supportsAnyAudioV1, "supportsAnyAudioV1 true when UDP/TCP audio present")
        assertEqual(true, upgradedHello.supportsHEVC5KV1, "hevc5kV1 detected")
        assertEqual(true, upgradedHello.supportsDisplayP3, "displayP3 detected")
        precondition(upgradedHello.hasValidGeometry)

        let wiredUsbHello = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":2560,"pixelsHigh":1600,"scale":2.0,"device":"Android",
         "transport":"usb","capabilities":["tcpAudioV1","audioOpusV1","displayP3"]}
        """.utf8))
        assertEqual(false, wiredUsbHello.supportsUDPAudioV1, "USB hello omits udpAudioV1")
        assertEqual(true, wiredUsbHello.supportsTCPAudioV1, "USB hello advertises tcpAudioV1")
        assertEqual(true, wiredUsbHello.supportsAnyAudioV1, "USB hello enables audio capture via tcpAudioV1")
        assertEqual(true, wiredUsbHello.supportsAudioOpusV1, "USB hello advertises audioOpusV1")
        assertEqual(true, wiredUsbHello.supportsDisplayP3, "USB hello advertises displayP3")

        // Android re-sends hello when negotiated max FPS, codec support, or
        // displayP3 capability changes; the Mac must treat encoder-affecting
        // changes as a display configuration change without rebuilding on
        // jitter that leaves negotiated output unchanged.
        func androidHello(refresh: Int, maxFps: Int?, codecs: String, preferred: String,
                          capabilities: String? = nil) throws -> PhoneInfo {
            let maxFpsField = maxFps.map { ",\"maxFps\":\($0)" } ?? ""
            let capsField = capabilities.map { ",\"capabilities\":\($0)" } ?? ""
            return try JSONDecoder().decode(PhoneInfo.self, from: Data("""
            {"type":"hello","pixelsWide":3040,"pixelsHigh":1904,"scale":2.5,"device":"android","androidSdk":35,
             "refreshRate":\(refresh)\(maxFpsField),"supportedCodecs":\(codecs),"preferredCodec":"\(preferred)"\(capsField)}
            """.utf8))
        }
        let hevcH264 = "[\"hevc\",\"h264\"]"
        let android120 = try androidHello(refresh: 120, maxFps: 120, codecs: hevcH264, preferred: "hevc")
        let android60 = try androidHello(refresh: 60, maxFps: 60, codecs: hevcH264, preferred: "hevc")
        let android144 = try androidHello(refresh: 144, maxFps: 144, codecs: hevcH264, preferred: "hevc")
        let androidRefreshOnly60 = try androidHello(refresh: 60, maxFps: 120, codecs: hevcH264, preferred: "hevc")
        let androidNoMaxFps120 = try androidHello(refresh: 120, maxFps: nil, codecs: hevcH264, preferred: "hevc")
        let androidNoMaxFps60 = try androidHello(refresh: 60, maxFps: nil, codecs: hevcH264, preferred: "hevc")
        let androidUpperCase = try androidHello(refresh: 120, maxFps: 120, codecs: "[\"HEVC\",\"H264\"]", preferred: "HEVC")
        let androidReorderedCodecs = try androidHello(refresh: 120, maxFps: 120, codecs: "[\"h264\",\"hevc\"]", preferred: "hevc")
        let androidMaxFps60 = try androidHello(refresh: 120, maxFps: 60, codecs: hevcH264, preferred: "hevc")
        let androidH264Only = try androidHello(refresh: 120, maxFps: 120, codecs: "[\"h264\"]", preferred: "h264")
        let androidPreferH264 = try androidHello(refresh: 120, maxFps: 120, codecs: hevcH264, preferred: "h264")
        let androidP3 = try androidHello(refresh: 120, maxFps: 120, codecs: hevcH264, preferred: "hevc",
                                         capabilities: "[\"displayP3\"]")
        let appleSameDims = try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":3040,"pixelsHigh":1904,"scale":2.5,"device":"Mac"}
        """.utf8))
        precondition(android120.sameDisplayConfiguration(as: android120),
                     "identical Android hello is the same configuration")
        precondition(android120.sameDisplayConfiguration(as: androidUpperCase),
                     "codec name case does not change the configuration")
        precondition(android120.sameDisplayConfiguration(as: androidReorderedCodecs),
                     "codec list order does not change the configuration")
        precondition(android120.sameDisplayConfiguration(as: android144),
                     "refresh values in the same fps bucket are the same configuration")
        precondition(android120.sameDisplayConfiguration(as: androidRefreshOnly60),
                     "refreshRate jitter with unchanged maxFps must not trigger a pointless rebuild")
        precondition(!androidNoMaxFps120.sameDisplayConfiguration(as: androidNoMaxFps60),
                     "refreshRate change when maxFps is omitted must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: android60),
                     "120 -> 60 Hz must be a configuration change")
        precondition(!android60.sameDisplayConfiguration(as: android120),
                     "60 -> 120 Hz must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: androidMaxFps60),
                     "max FPS change alone must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: androidH264Only),
                     "losing HEVC must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: androidPreferH264),
                     "changing the preferred codec must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: androidP3),
                     "displayP3 capability change must be a configuration change")
        precondition(!android120.sameDisplayConfiguration(as: appleSameDims)
                     && !appleSameDims.sameDisplayConfiguration(as: android120),
                     "sameDisplayConfiguration must be symmetric across capability modes")

        print("DeviceCapabilitiesSelfTest PASS")
    }
}
