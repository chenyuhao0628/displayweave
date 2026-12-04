import Foundation

enum ConnectionStage: String, Codable, Sendable {
    case discovered, connecting, authenticating, awaitingHello, configuring
    case awaitingDecoder, awaitingFirstFrame, streaming, legacyUnconfirmed, recovering, failed, stopped

    var label: String {
        switch self {
        case .discovered: return "已发现设备"
        case .connecting: return "正在建立传输连接"
        case .authenticating: return "正在验证配对"
        case .awaitingHello: return "等待接收端协议确认"
        case .configuring: return "正在配置画面"
        case .awaitingDecoder: return "等待解码器就绪"
        case .awaitingFirstFrame: return "等待接收端确认首帧"
        case .streaming: return "接收端已确认首帧"
        case .legacyUnconfirmed: return "兼容协议：首帧状态不可用"
        case .recovering: return "正在有限重试"
        case .failed: return "连接失败"
        case .stopped: return "连接已结束"
        }
    }
    var terminal: Bool { self == .failed || self == .stopped }
}

enum ConnectionRoute: String, Codable, Sendable {
    case appleUSB, androidADB, androidAccessory, lan, directCable
    var label: String {
        switch self {
        case .appleUSB: return "Apple USB"
        case .androidADB: return "Android ADB USB"
        case .androidAccessory: return "Android 免调试 USB"
        case .lan: return "局域网"
        case .directCable: return "指定有线接口"
        }
    }
}

enum ConnectionMediaPath: String, Codable, Sendable { case pending, tcp, udp }
enum ConnectionSecurity: String, Codable, Sendable {
    case pending, pairedTLS, legacyPlaintext
    var label: String {
        switch self {
        case .pending: return "安全状态待确认"
        case .pairedTLS: return "已验证加密配对"
        case .legacyPlaintext: return "兼容连接 · 未加密"
        }
    }
}

enum ConnectionIssue: String, Codable, Sendable {
    case pairingRequired, authenticationFailed, peerTimeout, transportLost, protocolTimeout
    case pipelineFailed, screenRecordingPermission, accessoryBusy, udpFallback, receiverExited, userDisconnected

    var recoveryAction: String {
        switch self {
        case .pairingRequired, .authenticationFailed:
            return "打开“安全与配对”，在接收端生成新邀请并在这台 Mac 导入，然后重新连接。"
        case .peerTimeout:
            return "保持接收端应用在前台，确认两端版本兼容，然后重试连接。"
        case .transportLost:
            return "检查数据线或两端网络，保持接收端应用打开；自动重试结束后可手动连接。"
        case .protocolTimeout:
            return "接收端未确认配置或首帧；重新打开接收端，降低分辨率或帧率后重试。"
        case .pipelineFailed:
            return "检查屏幕录制权限和可用显示器，降低分辨率或帧率后重试；仍失败时导出诊断。"
        case .screenRecordingPermission:
            return "在“权限与诊断”中授予屏幕录制权限；系统要求时退出并重新打开应用。"
        case .accessoryBusy:
            return "确认 USB 授权，关闭占用 USB 的调试或文件传输程序，然后重新插拔数据线。"
        case .udpFallback:
            return "已回退到 TCP；若持续卡顿，请检查局域网防火墙或切换有线连接。"
        case .receiverExited:
            return "重新打开接收端应用，再选择连接。"
        case .userDisconnected: return ""
        }
    }
}

struct ConnectionDiagnosticEvent: Codable, Equatable, Sendable {
    let elapsedMilliseconds: Double
    let stage: ConnectionStage
    let security: ConnectionSecurity
    let media: ConnectionMediaPath
    let issue: ConnectionIssue?
    var recoveryAction: String { issue?.recoveryAction ?? "" }
}

struct ConnectionDiagnosticSnapshot: Codable, Equatable, Identifiable, Sendable {
    // Random, process-local correlation only; never a peer/install/USB identity.
    let id: UUID
    let route: ConnectionRoute
    let events: [ConnectionDiagnosticEvent]
    let discardedEventCount: Int
    var latest: ConnectionDiagnosticEvent { events.last! }
}

/// An allowlisted, in-memory timeline. No raw error, host, name, key or log enters
/// this API. Snapshots are safe from capture, network and main-actor callbacks.
final class ConnectionDiagnosticRecorder: @unchecked Sendable {
    static let eventLimit = 128
    private let lock = NSLock()
    private let id = UUID()
    private let route: ConnectionRoute
    private let startedAt: TimeInterval
    private var events: [ConnectionDiagnosticEvent]
    private var discarded = 0

    init(route: ConnectionRoute, startedAt: TimeInterval = ProcessInfo.processInfo.systemUptime) {
        self.route = route
        self.startedAt = startedAt.isFinite ? startedAt : 0
        events = [.init(elapsedMilliseconds: 0, stage: .discovered, security: .pending, media: .pending, issue: nil)]
    }

    func record(_ stage: ConnectionStage? = nil, security: ConnectionSecurity? = nil,
                media: ConnectionMediaPath? = nil, issue: ConnectionIssue? = nil,
                at now: TimeInterval = ProcessInfo.processInfo.systemUptime) {
        lock.lock(); defer { lock.unlock() }
        let previous = events.last!
        guard !previous.stage.terminal else { return }
        let nextStage = stage ?? previous.stage
        let nextSecurity = security ?? previous.security
        let nextMedia = media ?? previous.media
        guard nextStage != previous.stage || nextSecurity != previous.security
                || nextMedia != previous.media || issue != previous.issue else { return }
        let elapsed = (now - startedAt) * 1_000
        let milliseconds = elapsed.isFinite
            ? max(previous.elapsedMilliseconds, min(elapsed, 1e12)) : previous.elapsedMilliseconds
        events.append(.init(elapsedMilliseconds: milliseconds, stage: nextStage,
                            security: nextSecurity, media: nextMedia, issue: issue))
        if events.count > Self.eventLimit {
            events.removeFirst(events.count - Self.eventLimit)
            discarded += 1
        }
    }

    func snapshot() -> ConnectionDiagnosticSnapshot {
        lock.lock(); defer { lock.unlock() }
        return .init(id: id, route: route, events: events, discardedEventCount: discarded)
    }
}

struct ConnectionDiagnosticArchive {
    static let sessionLimit = 16
    private(set) var sessions: [ConnectionDiagnosticSnapshot] = []
    mutating func append(_ session: ConnectionDiagnosticSnapshot) {
        sessions.removeAll { $0.id == session.id }
        sessions.append(session)
        if sessions.count > Self.sessionLimit { sessions.removeFirst(sessions.count - Self.sessionLimit) }
    }
}

enum ConnectionDiscoveryState: String, Codable { case stopped, searching, devicesFound, permissionDenied }
struct ConnectionDiagnosticReport: Codable {
    let schemaVersion: Int
    let discovery: ConnectionDiscoveryState
    let sessions: [ConnectionDiagnosticSnapshot]

    init(sessions: [ConnectionDiagnosticSnapshot], discovery: ConnectionDiscoveryState) {
        schemaVersion = 1
        self.discovery = discovery
        self.sessions = Array(sessions.suffix(ConnectionDiagnosticArchive.sessionLimit))
    }

    func jsonData() throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(self)
    }
}
