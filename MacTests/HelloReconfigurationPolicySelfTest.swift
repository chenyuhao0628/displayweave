import Foundation

func assertEqual<T: Equatable>(_ expected: T, _ actual: T, _ message: String) {
    if expected != actual {
        fatalError("\(message): expected \(expected), got \(actual)")
    }
}

@main
struct HelloReconfigurationPolicySelfTest {
    static func main() throws {
        let android120 = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                    codecs: "[\"hevc\",\"h264\"]", preferred: "hevc")
        let android60 = try hello(device: "android", wide: 3040, high: 1904, refresh: 60, maxFps: 60,
                                   codecs: "[\"hevc\",\"h264\"]", preferred: "hevc")
        let android144 = try hello(device: "android", wide: 3040, high: 1904, refresh: 144, maxFps: 144,
                                    codecs: "[\"hevc\",\"h264\"]", preferred: "hevc")
        let androidH264 = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                     codecs: "[\"h264\"]", preferred: "h264")
        let androidPreferH264 = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                           codecs: "[\"hevc\",\"h264\"]", preferred: "h264")
        let androidP3 = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                   codecs: "[\"hevc\",\"h264\"]", preferred: "hevc",
                                   capabilities: "[\"displayP3\"]")
        let androidPortrait = try hello(device: "android", wide: 1904, high: 3040, refresh: 120, maxFps: 120,
                                         codecs: "[\"hevc\",\"h264\"]", preferred: "hevc")
        let androidPortrait60 = try hello(device: "android", wide: 1904, high: 3040, refresh: 60, maxFps: 60,
                                           codecs: "[\"hevc\",\"h264\"]", preferred: "hevc")
        let androidPanel = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                      codecs: "[\"hevc\",\"h264\"]", preferred: "hevc",
                                      panel: ",\"panel\":{\"pixelsWide\":3040,\"pixelsHigh\":1904,\"scale\":2.5,\"millimetersWide\":290,\"millimetersHigh\":180}")
        let androidPanelResized = try hello(device: "android", wide: 3040, high: 1904, refresh: 120, maxFps: 120,
                                             codecs: "[\"hevc\",\"h264\"]", preferred: "hevc",
                                             panel: ",\"panel\":{\"pixelsWide\":3040,\"pixelsHigh\":1904,\"scale\":2.5,\"millimetersWide\":280,\"millimetersHigh\":180}")
        let macLandscape = try hello(device: "Mac", wide: 3024, high: 1964, refresh: 120, maxFps: 120,
                                      codecs: "[\"h264\"]", preferred: "h264")
        let macPortrait = try hello(device: "Mac", wide: 1964, high: 3024, refresh: 120, maxFps: 120,
                                     codecs: "[\"h264\"]", preferred: "h264")

        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: android60),
                    "Android mirror must rebuild when negotiated max FPS changes")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android60, next: android120),
                    "Android mirror must rebuild when the receiver leaves a lower FPS cap")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: androidH264),
                    "Android mirror must rebuild when HEVC disappears")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: androidPreferH264),
                    "Android mirror must rebuild when the preferred codec changes")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: androidP3),
                    "Android mirror must rebuild when Display P3 support changes")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: android144),
                    "refresh values in the same FPS bucket must not rebuild a mirror")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: android120),
                    "an identical Android hello must not rebuild")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: false, previous: android120, next: android60),
                    "a hello that arrives before capture starts is handled by startup, not this gate")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: androidPortrait),
                    "Android mirror rotation must not restart capture of the Mac display")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: android120, next: androidPortrait60),
                    "a rotation that also changes FPS must not restart mirror geometry")
        assertEqual(false, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: androidPanel, next: androidPanelResized),
                    "Android mirror ignores panel-size corrections that do not change the raster limits")

        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .extend, streamActive: true, previous: android120, next: androidPortrait),
                    "Android extend still rebuilds the virtual display on rotation")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .extend, streamActive: true, previous: android120, next: android60),
                    "Android extend still rebuilds when negotiated max FPS changes")
        assertEqual(true, HelloReconfigurationPolicy.shouldSchedule(
            mode: .mirror, streamActive: true, previous: macLandscape, next: macPortrait),
                    "Apple receivers still rebuild in mirror mode when geometry changes")

        print("HelloReconfigurationPolicySelfTest PASS")
    }

    private static func hello(
        device: String, wide: Int, high: Int, refresh: Int, maxFps: Int,
        codecs: String, preferred: String, capabilities: String? = nil, panel: String = ""
    ) throws -> PhoneInfo {
        let caps = capabilities.map { ",\"capabilities\":\($0)" } ?? ""
        return try JSONDecoder().decode(PhoneInfo.self, from: Data("""
        {"type":"hello","pixelsWide":\(wide),"pixelsHigh":\(high),"scale":2.5,"device":"\(device)",
         "refreshRate":\(refresh),"maxFps":\(maxFps),"supportedCodecs":\(codecs),"preferredCodec":"\(preferred)"\(caps)\(panel)}
        """.utf8))
    }
}
