import Foundation
import CoreFoundation

/// Only a recognized, well-formed heartbeat from an admitted peer proves
/// liveness. Hello/protocol progress are counted after their own validation.
enum ReceiverControlLivenessPolicy {
    static func isHeartbeat(type: String, object: [String: Any], peerReady: Bool) -> Bool {
        guard peerReady, type == "ping" || type == "pong",
              let timestamp = object["t"] as? NSNumber,
              CFGetTypeID(timestamp) != CFBooleanGetTypeID() else { return false }
        let value = timestamp.doubleValue
        return value.isFinite && value >= 0
    }
}
