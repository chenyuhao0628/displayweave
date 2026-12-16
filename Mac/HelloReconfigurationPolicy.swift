import Foundation

/// When a follow-up `hello` should rebuild capture.
///
/// Extend mode and Apple receivers rebuild for any display-configuration
/// change, including rotation. Android mirror keeps capturing the Mac's main
/// display, so a rotation (swapped pixels or panel) must not restart that
/// capture. Encoder inputs — negotiated FPS, codecs, and Display P3 — still
/// rebuild, and only when the mirror raster limits are unchanged.
enum HelloReconfigurationMode: Equatable {
    case mirror
    case extend
}

enum HelloReconfigurationPolicy {
    static func shouldSchedule(
        mode: HelloReconfigurationMode,
        streamActive: Bool,
        previous: PhoneInfo,
        next: PhoneInfo
    ) -> Bool {
        guard streamActive, !previous.sameDisplayConfiguration(as: next) else { return false }
        if mode == .extend || next.usesAppleVideoCapabilities { return true }
        return previous.pixelsWide == next.pixelsWide
            && previous.pixelsHigh == next.pixelsHigh
            && previous.panel == next.panel
    }
}
