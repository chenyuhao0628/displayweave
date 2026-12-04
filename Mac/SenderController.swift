import SwiftUI
import Network
import Combine
import Sparkle

@MainActor
final class SenderController: ObservableObject {
    static let shared = SenderController()
    private let displayCoordinator = DisplayUnitCoordinator()

    @Published var presentation = AppPresentation(
        rawValue: UserDefaults.standard.string(forKey: "presentation") ?? "") ?? .dock {
        didSet {
            UserDefaults.standard.set(presentation.rawValue, forKey: "presentation")
            NSApp.setActivationPolicy(presentation == .dock ? .regular : .accessory)
            // Never strand the user without UI: leaving menu-bar mode opens
            // the window immediately.
            if presentation != .menuBar { MainWindow.show() }
        }
    }

    @Published var autoConnectDirectMac = UserDefaults.standard.bool(forKey: "autoConnectDirectMac") {
        didSet {
            UserDefaults.standard.set(autoConnectDirectMac, forKey: "autoConnectDirectMac")
            autoConnect()
        }
    }
    private var directCablePolicy = DirectCableAutoConnectPolicy()
    private var wiredPathMonitor: NWPathMonitor?
    @Published var autoSwitchMacLAN = UserDefaults.standard.bool(forKey: "autoSwitchMacLAN") {
        didSet {
            UserDefaults.standard.set(autoSwitchMacLAN, forKey: "autoSwitchMacLAN")
            if !autoSwitchMacLAN { cancelMacLANRecovery() }
            evaluateMacLANHandover()
        }
    }
    @Published private(set) var macLANStatus: String?
    private var macLANPolicy = MacLANHandoverPolicy()
    private var macLANTokens: [String: UUID] = [:]
    private var macLANRecoveryTasks: [String: Task<Void, Never>] = [:]
    private var macLANMonitorTask: Task<Void, Never>?
    var macLANRecoveryActive: Bool { !macLANTokens.isEmpty }
    private var permitsMacLANHandover: Bool {
        roleEnabled && autoConnectEnabled && autoSwitchMacLAN && settings.transportMode == .auto
    }

    @Published var sessions: [DeviceSession] = []
    @Published private(set) var diagnosticArchive = ConnectionDiagnosticArchive()

    func diagnosticReport() -> ConnectionDiagnosticReport {
        let hasDevices = !discovered.isEmpty || !usbDevices.isEmpty || !androidUsbDevices.isEmpty || !sessions.isEmpty
        let discovery: ConnectionDiscoveryState = !roleEnabled ? .stopped
            : localNetworkDenied ? .permissionDenied : hasDevices ? .devicesFound : .searching
        return ConnectionDiagnosticReport(
            sessions: diagnosticArchive.sessions + sessions.map { $0.sender.diagnostics.snapshot() },
            discovery: discovery)
    }
    @Published private(set) var securityStatus: String?
    @Published private(set) var discoveryStatus: String?
    @Published private(set) var localNetworkDenied = false
    @Published private(set) var wifiAdvisoryStatus: String?
    private var securityObserver: NSObjectProtocol?
    private var browserRetryAttempt = 0
    private var browserRetryTask: Task<Void, Never>?
    private var browserReady = false
    private var emptyWiFiDiscoverySince: Date?
    private var emptyDiscoveryGraceTask: Task<Void, Never>?
    private var cachedVPNOwnsRoute: (value: Bool, sampledAt: Date)?
    @Published var discovered: [NWBrowser.Result] = []
    @Published var usbDevices: [UsbmuxDevice] = []
    @Published var accessoryDevices: [UsbmuxDevice] = []
    @Published var accessoryBusyDevices: [UsbmuxDevice] = []
    @Published var androidDevices: [AndroidAdbDevice] = []
    @Published var androidAdbStatus = "正在查找 ADB…"
    @Published var androidAdbPath = UserDefaults.standard.string(forKey: "androidAdbPath") ?? "" {
        didSet {
            UserDefaults.standard.set(androidAdbPath, forKey: "androidAdbPath")
            Task { await refreshAndroidAdb() }
        }
    }
    // `-host x.x.x.x` / `-port n` bypass usbmuxd with a manual TCP endpoint
    // (debugging escape hatch, e.g. an iproxy or SSH tunnel).
    @Published var host = UserDefaults.standard.string(forKey: "host") ?? "127.0.0.1"
    @Published var port = UserDefaults.standard.string(forKey: "port") ?? "9000"
    // `-mode mirror` / `-mode extend` launch argument also works.
    @Published var mode = CaptureMode(rawValue: UserDefaults.standard.string(forKey: "mode") ?? "") ?? .extend
    @Published var settings = StreamSettings.load() {
        didSet {
            settings.save()
            if settings.transportMode != oldValue.transportMode {
                cancelMacLANRecovery()
                // An in-flight USB recovery must not survive a mode change.
                for serial in Array(androidRecoveryGeneration.keys) {
                    androidRecoveryGeneration[serial, default: 0] += 1
                }
                androidRecoveryAttempt.removeAll()
                emptyWiFiDiscoverySince = nil
                refreshWiFiAdvisory()
            }
        }
    }
    var quality: StreamQuality { settings.quality }

    var running: Bool { sessions.contains { !$0.failed } }
    var androidUsbDevices: [AndroidAdbDevice] {
        AndroidAdbDeviceSelection.usbDevices(from: androidDevices)
    }

    private var browser: NWBrowser?
    private var usbWatcher: UsbmuxDeviceWatcher?
    private var accessoryWatcher: AccessoryDeviceWatcher?
    private var androidAdbClient: AndroidAdbClient?
    private var androidForwardManager: AndroidAdbForwardManager?
    private var androidConnectPending = Set<String>()
    private var androidRecoveryAttempt: [String: Int] = [:]
    private var androidRecoveryGeneration: [String: Int] = [:]
    private var accessoryFallbackSuppressedSerials = Set<String>() {
        didSet(oldValue) {
            let bounded = PersistedDeviceCollectionPolicy.boundedSet(
                accessoryFallbackSuppressedSerials,
                previous: oldValue,
                maxEntries: Self.maxPersistedEntries)
            if bounded != accessoryFallbackSuppressedSerials {
                accessoryFallbackSuppressedSerials = bounded
            }
        }
    }
    private let benchmarkLaunch = BenchmarkLaunchOptions.parse(ProcessInfo.processInfo.arguments)
    private var didAutoStartBenchmark = false

    // Connection policy keeps one session per physical device. iOS
    // transports retain explicit handover; Mac LAN handover is opt-in.
    // Android Auto supports bounded USB recovery which
    // may fall back only to the same install ID over App WiFi, and a later
    // wired attach upgrades that same WiFi session back to USB. The old
    // session must end before dialing the replacement because the Android
    // Receiver accepts one client.
    //
    //  - USB devices connect on attach ("plug in and go") unless the user
    //    explicitly disconnected them once (usbDisabled).
    //  - WiFi devices the user connected before (wifiRemembered) reconnect
    //    in a short window at LAUNCH only — never mid-session.
    // `-autostart NO` disables all auto-connecting.
    private static let maxPersistedEntries = PersistedDeviceCollectionPolicy.defaultMaxEntries

    private var usbDisabled = PersistedDeviceCollectionPolicy.boundedSet(
        Set(UserDefaults.standard.stringArray(forKey: "usbDisabled") ?? [])
    ) {
        didSet(oldValue) {
            let bounded = PersistedDeviceCollectionPolicy.boundedSet(
                usbDisabled, previous: oldValue, maxEntries: Self.maxPersistedEntries)
            if bounded != usbDisabled {
                usbDisabled = bounded
            }
            UserDefaults.standard.set(bounded.sorted(), forKey: "usbDisabled")
        }
    }
    private var wifiRemembered = PersistedDeviceCollectionPolicy.boundedSet(
        Set(UserDefaults.standard.stringArray(forKey: "wifiRemembered") ?? [])
    ) {
        didSet(oldValue) {
            let bounded = PersistedDeviceCollectionPolicy.boundedSet(
                wifiRemembered, previous: oldValue, maxEntries: Self.maxPersistedEntries)
            if bounded != wifiRemembered {
                wifiRemembered = bounded
            }
            UserDefaults.standard.set(bounded.sorted(), forKey: "wifiRemembered")
        }
    }
    // Install id learned from each USB device's hello, persisted, so the
    // same hardware is recognized across transports even when the user
    // renamed the advertised service. @Published so the device list regroups
    // the moment an identity is learned.
    @Published private var installIDByUDID: [String: String] =
        PersistedDeviceCollectionPolicy.boundedDictionary(
            UserDefaults.standard.dictionary(forKey: "installIDByUDID") as? [String: String] ?? [:]
        ) {
        didSet(oldValue) {
            let bounded = PersistedDeviceCollectionPolicy.boundedDictionary(
                installIDByUDID, previous: oldValue, maxEntries: Self.maxPersistedEntries)
            if bounded != installIDByUDID {
                installIDByUDID = bounded
            }
            UserDefaults.standard.set(bounded, forKey: "installIDByUDID")
        }
    }
    @Published private var installIDByAndroidSerial: [String: String] =
        PersistedDeviceCollectionPolicy.boundedDictionary(
            UserDefaults.standard.dictionary(forKey: "installIDByAndroidSerial") as? [String: String] ?? [:]
        ) {
        didSet(oldValue) {
            let bounded = PersistedDeviceCollectionPolicy.boundedDictionary(
                installIDByAndroidSerial, previous: oldValue, maxEntries: Self.maxPersistedEntries)
            if bounded != installIDByAndroidSerial {
                installIDByAndroidSerial = bounded
            }
            UserDefaults.standard.set(bounded, forKey: "installIDByAndroidSerial")
        }
    }
    private let autoConnectEnabled = UserDefaults.standard.object(forKey: "autostart") == nil
        || UserDefaults.standard.bool(forKey: "autostart")

    // Bonjour usually reports devices before usbmuxd does — WiFi reconnects
    // wait out this window so a cabled device is dialed over USB first. The
    // deadline closes the window for good: a remembered WiFi device that
    // appears later was brought near the Mac mid-session, which is a user
    // action to confirm, not auto-grab.
    private var wifiAutoConnectArmed = false
    private var wifiAutoConnectDeadline = Date().addingTimeInterval(12)

    private(set) var roleEnabled = false
    private var roleGeneration = 0
    private var androidPollTask: Task<Void, Never>?
    private var autoConnectTask: Task<Void, Never>?
    private var cleanupTasks: [UUID: Task<Void, Never>] = [:]
    private var replacementTask: Task<Void, Never>?
    private var replacementTargets: [ConnectionTarget] = []
    private var replacementGeneration = 0
    @Published private(set) var replacingSessions = false

    init() {
        securityObserver = NotificationCenter.default.addObserver(forName: TransportSecurityChange.notification,
            object: nil, queue: .main) { [weak self] notification in
            let kind = notification.userInfo?["kind"] as? String, peer = notification.userInfo?["peer"] as? String
            Task { @MainActor [weak self] in
                guard let self else { return }
                if kind == "identityReset" || kind == "senderMode" { self.disconnectAll() }
                if kind == "revoked" {
                    for session in self.sessions where session.deviceID == peer || session.sender.secureReceiverID == peer {
                        self.disconnect(session)
                    }
                }
            }
        }
        setRoleEnabled(UserDefaults.standard.string(forKey: "macRole") != "receiver")
    }

    deinit {
        if let securityObserver {
            NotificationCenter.default.removeObserver(securityObserver)
        }
    }

    @discardableResult
    func setRoleEnabled(_ enabled: Bool) -> Task<Void, Never>? {
        guard enabled != roleEnabled else { return nil }
        roleEnabled = enabled
        roleGeneration += 1
        macLANMonitorTask?.cancel(); macLANMonitorTask = nil
        cancelMacLANRecovery()
        macLANPolicy.clearCandidates()
        androidPollTask?.cancel(); androidPollTask = nil
        autoConnectTask?.cancel(); autoConnectTask = nil
        browserRetryTask?.cancel(); browserRetryTask = nil
        browserRetryAttempt = 0
        browser?.stateUpdateHandler = nil
        browser?.browseResultsChangedHandler = nil
        browser?.cancel(); browser = nil
        discoveryStatus = nil
        localNetworkDenied = false
        browserReady = false
        emptyWiFiDiscoverySince = nil
        emptyDiscoveryGraceTask?.cancel(); emptyDiscoveryGraceTask = nil
        cachedVPNOwnsRoute = nil
        wifiAdvisoryStatus = nil
        wiredPathMonitor?.cancel(); wiredPathMonitor = nil
        _ = directCablePolicy.arrivals(present: [], active: [], enabled: false)
        usbWatcher?.stop(); usbWatcher = nil
        accessoryWatcher?.stop(); accessoryWatcher = nil
        wifiAutoConnectArmed = false
        if !enabled {
            for serial in Array(androidRecoveryGeneration.keys) { androidRecoveryGeneration[serial, default: 0] += 1 }
            replacementTask?.cancel()
            replacementTask = nil
            replacementTargets = []
            replacingSessions = false
            replacementGeneration += 1
            sessions.forEach { end($0) }
            let cleanups = Array(cleanupTasks.values)
            discovered = []; usbDevices = []; accessoryDevices = []; accessoryBusyDevices = []; androidDevices = []
            accessoryFallbackSuppressedSerials.removeAll()
            return Task { for cleanup in cleanups { await cleanup.value } }
        }
        let generation = roleGeneration
        wifiAutoConnectDeadline = Date().addingTimeInterval(12)
        startBrowsing()
        usbWatcher = UsbmuxDeviceWatcher { [weak self] devices in
            guard let self, self.roleEnabled, self.roleGeneration == generation else { return }
            self.usbDevices = devices
            self.refreshWiFiAdvisory()
            self.autoConnect()
        }
        accessoryWatcher = AccessoryDeviceWatcher(
            onChange: { [weak self] devices in
                guard let self, self.roleEnabled, self.roleGeneration == generation else { return }
                let attachedSerials = Set(devices.compactMap { AOA.serial(from: $0.udid) })
                self.accessoryFallbackSuppressedSerials.formIntersection(attachedSerials)
                self.accessoryDevices = devices
                self.refreshAndroidUsbStatus()
                self.refreshWiFiAdvisory()
                self.autoConnect()
            },
            onBusyChange: { [weak self] busy in
                guard let self, self.roleEnabled, self.roleGeneration == generation else { return }
                self.accessoryBusyDevices = busy
                self.refreshAndroidUsbStatus()
                self.refreshWiFiAdvisory()
            }
        )
        autoConnectTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(2))
            guard let self, !Task.isCancelled, self.roleEnabled, self.roleGeneration == generation else { return }
            self.wifiAutoConnectArmed = true
            self.autoConnect()
        }
        androidPollTask = Task { [weak self] in await self?.pollAndroidAdb() }
        macLANMonitorTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                guard let self, !Task.isCancelled, self.roleEnabled,
                      self.roleGeneration == generation else { return }
                self.evaluateMacLANHandover()
                self.refreshWiFiAdvisory()
            }
        }
        return nil
    }

    func retryDiscovery() {
        guard roleEnabled else { return }
        browserRetryTask?.cancel()
        browserRetryTask = nil
        browserRetryAttempt = 0
        discoveryStatus = nil
        localNetworkDenied = false
        restartBrowserOnly()
    }

    private var hasWiredDevicesOrActiveSessions: Bool {
        !sessions.filter({ !$0.failed }).isEmpty
            || !usbDevices.isEmpty
            || !accessoryDevices.isEmpty
            || !accessoryBusyDevices.isEmpty
            || !androidUsbDevices.isEmpty
            || discovered.contains(where: { DirectCable.interface(for: $0) != nil })
    }

    private func syncEmptyWiFiDiscoveryTimer(now: Date = Date()) {
        if roleEnabled,
           settings.transportMode != .usb,
           browserReady,
           !localNetworkDenied,
           discoveryStatus == nil,
           discovered.isEmpty,
           !hasWiredDevicesOrActiveSessions {
            if emptyWiFiDiscoverySince == nil {
                emptyWiFiDiscoverySince = now
                emptyDiscoveryGraceTask?.cancel()
                let generation = roleGeneration
                let graceMs = Int((WiFiEmptyDiscoveryIsolationPolicy.gracePeriodSeconds * 1000).rounded())
                emptyDiscoveryGraceTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(for: .milliseconds(graceMs))
                    guard let self, !Task.isCancelled, self.roleEnabled,
                          self.roleGeneration == generation else { return }
                    self.refreshWiFiAdvisory()
                }
            }
        } else {
            emptyWiFiDiscoverySince = nil
            emptyDiscoveryGraceTask?.cancel()
            emptyDiscoveryGraceTask = nil
            cachedVPNOwnsRoute = nil
        }
    }

    private func sampledVPNTunnelOwnsRouting(now: Date) -> Bool {
        if let cached = cachedVPNOwnsRoute, now.timeIntervalSince(cached.sampledAt) < 5.0 {
            return cached.value
        }
        let value = WiFiEmptyDiscoveryIsolationPolicy.currentVPNTunnelOwnsRouting()
        cachedVPNOwnsRoute = (value, now)
        return value
    }

    private func refreshWiFiAdvisory() {
        let now = Date()
        syncEmptyWiFiDiscoveryTimer(now: now)
        let wifiStreamingActive = sessions.contains { session in
            guard !session.failed, case .wifi(let result) = session.target else { return false }
            return DirectCable.interface(for: result) == nil
        }
        let nextAdvisory: String?
        if let awdlAdvisory = WiFiAWDLAdvisoryPolicy.advisory(
            wifiStreamingActive: wifiStreamingActive,
            discoverableMode: WiFiAWDLAdvisoryPolicy.currentDiscoverableMode()
        ) {
            nextAdvisory = awdlAdvisory
        } else {
            let emptyDuration = emptyWiFiDiscoverySince.map { max(0, now.timeIntervalSince($0)) } ?? 0
            let vpnOwnsRoute = emptyDuration >= WiFiEmptyDiscoveryIsolationPolicy.gracePeriodSeconds
                ? sampledVPNTunnelOwnsRouting(now: now)
                : false
            nextAdvisory = WiFiEmptyDiscoveryIsolationPolicy.advisory(
                roleEnabled: roleEnabled,
                permitsWiFi: settings.transportMode != .usb,
                browserReady: browserReady,
                localNetworkDenied: localNetworkDenied,
                hasDiscoveryError: discoveryStatus != nil,
                discoveredCount: discovered.count,
                hasWiredDevicesOrActiveSessions: hasWiredDevicesOrActiveSessions,
                vpnTunnelOwnsRouting: vpnOwnsRoute,
                emptyDurationSeconds: emptyDuration
            )
        }
        if wifiAdvisoryStatus != nextAdvisory {
            wifiAdvisoryStatus = nextAdvisory
        }
    }

    private func pollAndroidAdb() async {
        while !Task.isCancelled {
            await refreshAndroidAdb()
            try? await Task.sleep(for: .seconds(3))
        }
    }

    private func refreshAndroidAdb() async {
        guard roleEnabled, !Task.isCancelled else { return }
        let generation = roleGeneration
        let configured = androidAdbPath.isEmpty ? nil : androidAdbPath
        guard let executable = AndroidAdbExecutableResolver.resolve(configuredPath: configured) else {
            androidDevices = []
            accessoryWatcher?.updateAdbOnlineSerials([])
            refreshAndroidUsbStatus(
                adbFallbackMessage: AndroidAdbFailure.executableNotFound(
                    AndroidAdbExecutableResolver.searchedPaths(configuredPath: configured))
                    .localizedDescription)
            return
        }
        if androidAdbClient?.executable != executable {
            let client = AndroidAdbClient(executable: executable,
                                          runner: FoundationAdbProcessRunner())
            let manager = AndroidAdbForwardManager(client: client)
            let hasActiveAndroidSession = sessions.contains {
                if case .androidAdb = $0.target { return true }
                return false
            }
            if !hasActiveAndroidSession {
                await manager.cleanupPersistedMappings()
            }
            guard roleEnabled, roleGeneration == generation, !Task.isCancelled else { return }
            androidAdbClient = client
            androidForwardManager = manager
        }
        guard let androidAdbClient else { return }
        do {
            let devices = try await androidAdbClient.devices()
            guard roleEnabled, roleGeneration == generation, !Task.isCancelled else { return }
            androidDevices = devices
            let onlineUsbSerials = Set(
                AndroidAdbDeviceSelection.usbDevices(from: devices)
                    .filter { $0.state == .device }
                    .map(\.serial)
            )
            accessoryWatcher?.updateAdbOnlineSerials(onlineUsbSerials)
            refreshAndroidUsbStatus(
                adbFallbackMessage: AndroidAdbPresentation.make(
                    executableFound: true, devices: devices).message)
            autoConnect()
        } catch {
            guard roleEnabled, roleGeneration == generation, !Task.isCancelled else { return }
            androidDevices = []
            accessoryWatcher?.updateAdbOnlineSerials([])
            refreshAndroidUsbStatus(adbFallbackMessage: error.localizedDescription)
        }
    }

    private func refreshAndroidUsbStatus(adbFallbackMessage: String? = nil) {
        let decisions = arbitratedAndroidWired
        if let blocked = decisions.first(where: {
            if case .blockedByExclusiveOwner = $0 { return true }
            return false
        }), case .blockedByExclusiveOwner(let serial, let name, let adbState) = blocked {
            androidAdbStatus = AndroidWiredArbitrationPolicy.recoveryMessage(
                serial: serial, name: name, adbState: adbState)
            return
        }
        if decisions.contains(where: {
            if case .preferAdb = $0 { return true }
            return false
        }) {
            if let adbFallbackMessage {
                androidAdbStatus = adbFallbackMessage
            }
            return
        }
        if let aoa = decisions.first(where: {
            if case .useAccessory = $0 { return true }
            return false
        }), case .useAccessory(let serial, let name) = aoa {
            let shortSerial = serial.count > 12 ? "…" + serial.suffix(8) : serial
            let label = name ?? "Android（\(shortSerial)）"
            androidAdbStatus = "免调试 USB 已就绪：\(label)"
            return
        }
        if let adbFallbackMessage {
            androidAdbStatus = adbFallbackMessage
        }
    }

    private func startBrowsing() {
        restartBrowserOnly()
        let generation = roleGeneration
        wiredPathMonitor?.cancel()
        let monitor = NWPathMonitor(requiredInterfaceType: .wiredEthernet)
        monitor.pathUpdateHandler = { [weak self] _ in
            DispatchQueue.main.async {
                guard let self, self.roleEnabled, self.roleGeneration == generation else { return }
                self.objectWillChange.send()
                self.autoConnect()
            }
        }
        monitor.start(queue: DispatchQueue(label: "displayweave.wired-path"))
        wiredPathMonitor = monitor
    }

    private func restartBrowserOnly() {
        browser?.stateUpdateHandler = nil
        browser?.browseResultsChangedHandler = nil
        browser?.cancel()
        browserReady = false
        emptyWiFiDiscoverySince = nil
        refreshWiFiAdvisory()
        // TXT records carry the receiver's install id (new receivers).
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: "_opensidecar._tcp", domain: nil), using: .tcp)
        let generation = roleGeneration
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            DispatchQueue.main.async {
                guard let self, let browser, self.browser === browser,
                      self.roleEnabled, self.roleGeneration == generation else { return }
                switch state {
                case .ready:
                    self.browserRetryAttempt = 0
                    self.browserReady = true
                    self.refreshWiFiAdvisory()
                case .waiting(let error):
                    self.browserReady = false
                    self.emptyWiFiDiscoverySince = nil
                    if LocalNetworkDiscoveryPolicy.isPolicyDenied(error) {
                        self.localNetworkDenied = true
                        self.discoveryStatus = LocalNetworkDiscoveryPolicy.policyDeniedMessage
                    } else {
                        self.discoveryStatus = LocalNetworkDiscoveryPolicy.recoveryStatus(for: error)
                    }
                    self.refreshWiFiAdvisory()
                    Log.info("bonjour browser waiting: \(error)")
                case .failed(let error):
                    let denied = LocalNetworkDiscoveryPolicy.isPolicyDenied(error)
                    self.browserReady = false
                    self.emptyWiFiDiscoverySince = nil
                    self.localNetworkDenied = denied
                    self.discoveryStatus = LocalNetworkDiscoveryPolicy.recoveryStatus(for: error)
                    self.refreshWiFiAdvisory()
                    let delay = LocalNetworkDiscoveryPolicy.retryDelaySeconds(attempt: self.browserRetryAttempt)
                    self.browserRetryAttempt = min(self.browserRetryAttempt + 1, 8)
                    Log.info("bonjour browser failed: \(error) — retrying in \(delay)s")
                    browser.stateUpdateHandler = nil
                    browser.browseResultsChangedHandler = nil
                    browser.cancel()
                    if self.browser === browser { self.browser = nil }
                    self.browserRetryTask?.cancel()
                    self.browserRetryTask = Task { @MainActor [weak self] in
                        try? await Task.sleep(for: .milliseconds(Int((delay * 1000).rounded())))
                        guard let self, !Task.isCancelled, self.roleEnabled,
                              self.roleGeneration == generation else { return }
                        self.restartBrowserOnly()
                    }
                default:
                    break
                }
            }
        }
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            DispatchQueue.main.async {
                guard let self, let browser, self.browser === browser,
                      self.roleEnabled, self.roleGeneration == generation else { return }
                let filtered = Array(results.filter { self.txtID(of: $0) != StreamReceiver.installID }
                    .sorted { (self.serviceName(of: $0) ?? "") < (self.serviceName(of: $1) ?? "") }.prefix(256))
                self.discovered = filtered
                if !results.isEmpty {
                    self.localNetworkDenied = false
                    self.discoveryStatus = nil
                }
                self.refreshWiFiAdvisory()
                self.autoConnect()
            }
        }
        browser.start(queue: .main)
        self.browser = browser
    }

    // MARK: - Physical-device identity

    private func serviceName(of result: NWBrowser.Result) -> String? {
        if case .service(let name, _, _, _) = result.endpoint { return name }
        return nil
    }

    private func txtID(of result: NWBrowser.Result) -> String? {
        if case .bonjour(let txt) = result.metadata { return txt["id"] }
        return nil
    }

    /// Same hardware? Strong match: the service's install id equals the id
    /// this USB device announced in a (past or present) hello. Fallback for
    /// old receivers: lockdown device name equals the service name.
    private func sameDevice(_ result: NWBrowser.Result, _ device: UsbmuxDevice) -> Bool {
        if let id = txtID(of: result), installIDByUDID[device.udid] == id { return true }
        if let name = serviceName(of: result), let usbName = device.name,
           usbName == name { return true }
        return false
    }

    private func sameAndroidDevice(_ result: NWBrowser.Result,
                                   _ device: AndroidAdbDevice) -> Bool {
        sameAndroidSerial(result, serial: device.serial)
    }

    private func sameAndroidSerial(_ result: NWBrowser.Result, serial: String) -> Bool {
        guard let installID = installIDByAndroidSerial[serial] else { return false }
        return txtID(of: result) == installID
    }

    private var arbitratedAndroidWired: [AndroidWiredArbitrationDecision] {
        let adbCandidates = androidUsbDevices.map { device -> AndroidWiredAdbCandidate in
            let state: AndroidWiredAdbState
            switch device.state {
            case .device: state = .device
            case .unauthorized: state = .unauthorized
            case .offline: state = .offline
            case .unknown(let raw): state = .other(raw)
            }
            return AndroidWiredAdbCandidate(serial: device.serial, state: state, model: device.model)
        }
        var aoaCandidates: [AndroidWiredAccessoryCandidate] = accessoryDevices.compactMap { dev in
            guard let serial = AOA.serial(from: dev.udid) else { return nil }
            return AndroidWiredAccessoryCandidate(serial: serial, name: dev.name, busy: false)
        }
        aoaCandidates.append(contentsOf: accessoryBusyDevices.compactMap { dev in
            guard let serial = AOA.serial(from: dev.udid) else { return nil }
            return AndroidWiredAccessoryCandidate(serial: serial, name: dev.name, busy: true)
        })
        return AndroidWiredArbitrationPolicy.arbitrate(
            adbCandidates: adbCandidates,
            accessoryCandidates: aoaCandidates
        )
    }

    /// The session (over either transport) already serving this USB device.
    private func activeSession(coveringUSB device: UsbmuxDevice) -> DeviceSession? {
        if let direct = session(for: "usb:\(device.udid)") { return direct }
        return sessions.first { s in
            guard case .wifi(let result) = s.target else { return false }
            if let id = installIDByUDID[device.udid],
               s.deviceID == id || txtID(of: result) == id { return true }
            return serviceName(of: result) != nil && device.name == serviceName(of: result)
        }
    }

    /// The session (over either transport) already serving this WiFi service.
    private func activeSession(coveringWiFi result: NWBrowser.Result) -> DeviceSession? {
        if let name = serviceName(of: result), let direct = session(for: "wifi:\(name)") {
            return direct
        }
        return sessions.first { s in
            if let id = txtID(of: result) {
                if s.deviceID == id { return true }
                if case .wifi(let pending) = s.target, txtID(of: pending) == id { return true }
            }
            switch s.target {
            case .usb(let udid):
                guard let udid, let device = usbDevices.first(where: { $0.udid == udid })
                else { return false }
                return sameDevice(result, device)
            case .androidAdb(let mapping):
                return sameAndroidSerial(result, serial: mapping.serial)
            case .androidAccessory(let serial):
                return sameAndroidSerial(result, serial: serial)
            default:
                return false
            }
        }
    }

    /// Existing session for this physical Android, including its App WiFi
    /// twin learned from the Receiver install ID.
    private func activeSession(coveringAndroidUSB device: AndroidAdbDevice) -> DeviceSession? {
        activeSession(coveringAndroidSerial: device.serial)
    }

    private func activeSession(coveringAndroidSerial serial: String) -> DeviceSession? {
        if let direct = session(for: "android-adb:\(serial)") { return direct }
        if let aoa = session(for: ConnectionTarget.androidAccessory(serial: serial).sessionID) { return aoa }
        guard let installID = installIDByAndroidSerial[serial] else { return nil }
        return sessions.first { session in
            guard case .wifi(let result) = session.target else { return false }
            return session.deviceID == installID || txtID(of: result) == installID
        }
    }

    private func shouldAutoConnectAndroidAccessory(serial: String) -> Bool {
        let target = ConnectionTarget.androidAccessory(serial: serial)
        let trustedIDs = Set(AppleTransportSecurityModel.shared.peers.map(\.installID))
        return AndroidWiredArbitrationPolicy.shouldAutoConnectAccessory(
            mode: settings.transportMode,
            serial: serial,
            sessionID: target.sessionID,
            knownInstallID: installIDByAndroidSerial[serial],
            trustedPeerIDs: trustedIDs,
            importedInvitationID: AppleTransportSecurityModel.shared.importedID,
            allowLegacySender: AppleTransportSecurityModel.shared.legacySender,
            disabledSessionIDs: usbDisabled,
            fallbackSuppressedSerials: accessoryFallbackSuppressedSerials
        )
    }

    // MARK: - Connection policy

    private func autoConnect() {
        guard !replacingSessions else { return }
        guard roleEnabled, autoConnectEnabled else { return }
        evaluateMacLANHandover()
        dedupeSessions()
        let permitsUSB = settings.transportMode != .wifi
        let permitsWiFi = settings.transportMode != .usb
        // The -host/-port escape hatch is an explicit choice — dial it like
        // the wired devices (it joins them, not replaces them).
        if permitsUSB, UserDefaults.standard.object(forKey: "host") != nil,
           !usbDisabled.contains("usb:first"), session(for: "usb:first") == nil {
            connect(to: .usb(udid: nil))
        }
        for device in usbDevices
            where permitsUSB
            && !usbDisabled.contains("usb:\(device.udid)")
            && activeSession(coveringUSB: device) == nil {
            connect(to: .usb(udid: device.udid))
        }
        for decision in arbitratedAndroidWired where permitsUSB {
            switch decision {
            case .preferAdb(let serial, _):
                if !usbDisabled.contains("android-adb:\(serial)"),
                   session(for: "android-adb:\(serial)") == nil,
                   !androidConnectPending.contains(serial) {
                    connect(to: .androidAdbDevice(serial: serial))
                }
            case .useAccessory(let serial, _):
                let target = ConnectionTarget.androidAccessory(serial: serial)
                if session(for: target.sessionID) == nil,
                   shouldAutoConnectAndroidAccessory(serial: serial) {
                    connect(to: target)
                }
            case .blockedByExclusiveOwner:
                break
            }
        }
        var direct: [String: NWBrowser.Result] = [:]
        for result in discovered where DirectCable.interface(for: result) != nil {
            if let id = txtID(of: result) { direct[id] = result }
        }
        let active = Set(direct.compactMap { id, result in
            activeSession(coveringWiFi: result) != nil ? id : nil
        })
        for id in directCablePolicy.arrivals(present: Set(direct.keys), active: active,
                                             enabled: permitsWiFi && autoConnectDirectMac) {
            if let result = direct[id] { connect(to: .wifi(result)) }
        }
        guard permitsWiFi, wifiAutoConnectArmed, Date() < wifiAutoConnectDeadline else { return }
        for result in discovered {
            let target = ConnectionTarget.wifi(result)
            if wifiRemembered.contains(target.sessionID),
               activeSession(coveringWiFi: result) == nil,
               !cabled(result) {
                connect(to: target)
            }
        }
    }

    /// An attached, auto-connectable USB device is (about to be) dialed over
    /// the cable — its WiFi service must not be grabbed in the launch race.
    private func cabled(_ result: NWBrowser.Result) -> Bool {
        if usbDevices.contains(where: {
            sameDevice(result, $0) && !usbDisabled.contains("usb:\($0.udid)")
        }) {
            return true
        }
        return arbitratedAndroidWired.contains { decision in
            switch decision {
            case .preferAdb(let serial, _):
                return sameAndroidSerial(result, serial: serial)
                    && !usbDisabled.contains("android-adb:\(serial)")
            case .useAccessory(let serial, _):
                return sameAndroidSerial(result, serial: serial)
                    && shouldAutoConnectAndroidAccessory(serial: serial)
            case .blockedByExclusiveOwner:
                return false
            }
        }
    }

    /// Safety net, not a feature: if identity was learned too late (old
    /// receiver, renamed service) and one physical device ended up with two
    /// sessions, the transports steal the receiver's single connection from
    /// each other forever. Keep the cable, drop the WiFi twin.
    private func dedupeSessions() {
        let usbSessionIDs = Set(sessions.compactMap { s -> String? in
            switch s.target {
            case .usb, .androidAdb, .androidAccessory: return s.deviceID
            default: return nil
            }
        })
        let cabledNames = Set(usbDevices.compactMap { device in
            session(for: "usb:\(device.udid)") != nil ? device.name : nil
        })
        for s in sessions {
            guard case .wifi(let result) = s.target else { continue }
            let duplicate = (s.deviceID.map { usbSessionIDs.contains($0) } ?? false)
                || (txtID(of: result).map { usbSessionIDs.contains($0) } ?? false)
                || (serviceName(of: result).map { cabledNames.contains($0) } ?? false)
            if duplicate {
                Log.info("two sessions for one device — keeping the cable, dropping \(s.id)")
                end(s)
            }
        }
    }

    /// Human-readable device name for a target (no transport suffix — the
    /// UI shows transports separately).
    func label(for target: ConnectionTarget) -> String {
        switch target {
        case .usb(let udid):
            if let device = usbDevices.first(where: { $0.udid == udid }), let name = device.name {
                return name
            }
            return udid == nil ? "手动连接（\(host):\(port)）" : "iPhone / iPad"
        case .androidAdbDevice(let serial):
            return androidDevices.first(where: { $0.serial == serial })?.model ?? "Android"
        case .androidAdb(let mapping):
            return androidDevices.first(where: { $0.serial == mapping.serial })?.model ?? "Android"
        case .androidAccessory(let serial):
            let aoaUDID = AOA.prefix + serial
            return accessoryDevices.first(where: { $0.udid == aoaUDID })?.name
                ?? accessoryBusyDevices.first(where: { $0.udid == aoaUDID })?.name
                ?? androidDevices.first(where: { $0.serial == serial })?.model
                ?? "Android"
        case .wifi(let result):
            return serviceName(of: result) ?? "WiFi 设备"
        }
    }

    func session(for id: String) -> DeviceSession? {
        sessions.first { $0.id == id }
    }

    /// Derive a stable, per-device display serial from the session identity.
    /// FNV-1a over the id string; macOS keys saved display arrangement on
    /// vendor/product/serial, so each device keeps its screen position.
    private static func displaySerial(for id: String) -> UInt32 {
        var hash: UInt32 = 2_166_136_261
        for byte in id.utf8 { hash = (hash ^ UInt32(byte)) &* 16_777_619 }
        return hash == 0 ? 1 : hash
    }

    func connect(to target: ConnectionTarget, userInitiated: Bool = false,
                 macRoute: MacLANRoute? = nil, handoverToken: UUID? = nil) {
        guard roleEnabled, !replacingSessions else { return }
        if case .wifi(let result) = target, let peer = txtID(of: result) {
            if let pending = macLANTokens[peer], pending != handoverToken { return }
            if userInitiated {
                macLANPolicy.manualConnect(peer)
            } else if macLANPolicy.isSuppressed(peer) { return }
        }
        if userInitiated, !cleanupTasks.isEmpty {
            replace([], targets: [freshTarget(target)])
            return
        }
        guard permits(target) else {
            if case .androidAdb(let mapping) = target, let manager = androidForwardManager {
                Task { await manager.remove(sessionID: mapping.sessionID) }
            }
            return
        }
        if case .wifi(let result) = target, txtID(of: result) == StreamReceiver.installID { return }
        if case .androidAdbDevice(let serial) = target {
            connectAndroidAdb(serial: serial, userInitiated: userInitiated)
            return
        }
        if userInitiated, case .androidAccessory(let serial) = target {
            accessoryFallbackSuppressedSerials.remove(serial)
        }
        let id = target.sessionID
        guard session(for: id) == nil else { return }

        // Never create a second session for the same physical device — the
        // receiver holds one connection, so a twin would steal it. But an
        // explicit user click overrides: e.g. right after unplugging the
        // cable, the dying USB session sits in its 10s reconnect grace and
        // would otherwise swallow the tap on the WiFi row.
        let covering: DeviceSession?
        switch target {
        case .usb(let udid?):
            covering = usbDevices.first(where: { $0.udid == udid })
                .flatMap { activeSession(coveringUSB: $0) }
        case .androidAccessory(let serial):
            covering = activeSession(coveringAndroidSerial: serial)
        case .wifi(let result):
            covering = activeSession(coveringWiFi: result)
        default:
            covering = nil
        }
        if let covering {
            if case .androidAccessory(let serial) = target,
               case .wifi(let result) = covering.target {
                let existingInstallID = covering.deviceID ?? txtID(of: result)
                let decision = AndroidTransportHandoverPolicy.decision(
                    mode: settings.transportMode,
                    existing: .wifi(installID: existingInstallID),
                    arrivingUSBInstallID: installIDByAndroidSerial[serial])
                if decision == .replaceWiFiWithUSB || userInitiated {
                    Log.info("Android AOA USB available — upgrading session from \(covering.id)")
                    replace([covering], targets: [freshTarget(target)])
                    return
                }
            }
            guard userInitiated else { return }
            Log.info("user chose \(id) — taking over from \(covering.id)")
            replace([covering], targets: [freshTarget(target)])
            return
        }

        // Connecting a device clears its "don't auto-connect" state.
        switch target {
        case .usb: usbDisabled.remove(id)
        case .androidAdb: usbDisabled.remove(id)
        case .androidAccessory: usbDisabled.remove(id)
        case .androidAdbDevice: break
        case .wifi(let result):
            wifiRemembered.insert(id)
            if userInitiated, let installID = txtID(of: result) { directCablePolicy.manualConnect(installID) }
        }

        let transport: SenderTransport
        var selectedMacRoute: MacLANRoute?
        switch target {
        case .usb(let udid):
            guard let portNum = UInt16(port) else { return }
            if UserDefaults.standard.object(forKey: "host") != nil, udid == nil {
                // Manual override: dial a plain TCP endpoint instead of usbmuxd.
                transport = .tcp(.hostPort(host: NWEndpoint.Host(host),
                                           port: NWEndpoint.Port(rawValue: portNum)!))
            } else {
                transport = .usb(udid: udid, port: portNum)
            }
        case .androidAdb(let mapping):
            transport = .androidAdb(port: mapping.localPort)
        case .androidAccessory(let serial):
            transport = .androidAccessory(serial: serial)
        case .androidAdbDevice:
            return
        case .wifi(let result):
            var interface = DirectCable.interface(for: result)
            if let macRoute {
                guard let peer = txtID(of: result),
                      let candidate = macLANCandidates(peer: peer).first(where: { $0.route == macRoute }) else { return }
                interface = candidate.interface
                selectedMacRoute = macRoute
            } else if case .bonjour(let txt) = result.metadata, txt["device"]?.lowercased() == "mac" {
                selectedMacRoute = MacLANRoute(interfaceName: interface?.name ?? "", direct: interface != nil)
            }
            transport = .tcp(result.endpoint, interface: interface)
        }

        let name = label(for: target)
        let securityPlan: AppleSenderSecurityPlan
        var securityID: String?
        var advertisedTLS = false
        switch target {
        case .wifi(let result):
            securityID = txtID(of: result)
            if case .bonjour(let txt) = result.metadata { advertisedTLS = txt["security"] == "tls-v1" }
        case .usb(let udid): securityID = udid.flatMap { installIDByUDID[$0] }
        case .androidAdb(let mapping): securityID = installIDByAndroidSerial[mapping.serial]
        case .androidAccessory(let serial): securityID = installIDByAndroidSerial[serial]
        case .androidAdbDevice: return
        }
        do {
            securityPlan = try AppleTransportSecurityModel.shared.plan(receiverID: securityID,
                advertisedTLS: advertisedTLS, name: name)
            securityStatus = nil
        } catch {
            securityStatus = "\(name)：\(error.localizedDescription)"
            let diagnostic = ConnectionDiagnosticRecorder(route: transport.diagnosticRoute)
            diagnostic.record(.failed, issue: .pairingRequired)
            diagnosticArchive.append(diagnostic.snapshot())
            if case .androidAdb(let mapping) = target, let manager = androidForwardManager {
                Task { await manager.remove(sessionID: mapping.sessionID) }
            }
            return
        }
        let sender = MacSender(transport: transport, name: name, mode: mode,
                               securityPlan: securityPlan,
                               displayCoordinator: displayCoordinator,
                               settings: settings, displaySerial: Self.displaySerial(for: id))
        let session = DeviceSession(id: id, target: target, name: name, sender: sender)
        sender.onDiagnostics = { [weak self, weak session] in
            guard let self, let session, self.roleEnabled,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.diagnostic = session.sender.diagnostics.snapshot()
        }
        sender.onCaptureStoppedByUser = { [weak self, weak session] in
            guard let self, let session, self.sessions.contains(where: { $0 === session }) else { return }
            self.disconnect(session)
        }
        session.macLANRoute = selectedMacRoute
        sender.onSecurityError = { [weak self, weak session] message in
            guard let self, let session, self.sessions.contains(where: { $0 === session }) else { return }
            self.securityStatus = "\(session.name)：\(message)"
            self.disconnect(session)
        }
        sender.onAccessoryBusy = { [weak self] hint in
            self?.androidAdbStatus = hint
        }
        if case .androidAdb = target {
            session.androidForwardManager = androidForwardManager
        }
        sender.onStatus = { [weak self, weak session] text in
            guard let self, let session, !session.failed, self.sessions.contains(where: { $0 === session }) else { return }
            session.status = text
            Log.info("status[\(id)]: \(text)")
            if text.hasPrefix("已连接") {
                self.autoStartBenchmarkIfRequested()
            }
        }
        sender.onHello = { [weak self, weak session] info in
            guard let self, let session, self.roleEnabled, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            guard info.id != StreamReceiver.installID else { self.end(session); return }
            if let expected = self.macPeerID(session), info.device?.lowercased() != "mac" || info.id != expected {
                self.macLANPolicy.disconnect(expected)
                self.macLANStatus = "Mac 身份与发现记录不符，已停止连接；请检查接收端后手动重连。"
                self.end(session)
                return
            }
            session.deviceID = info.id
            session.receiverInfo = info
            if session.sender.encrypted {
                if AppleTransportSecurityModel.shared.importedID == info.id { AppleTransportSecurityModel.shared.clearImport() }
                AppleTransportSecurityModel.shared.refresh()
            }
            session.deviceKind = info.device
            if case .usb(let udid?) = session.target, let installID = info.id {
                self.installIDByUDID[udid] = installID
            }
            if case .androidAdb(let mapping) = session.target, let installID = info.id {
                self.installIDByAndroidSerial[mapping.serial] = installID
                self.androidRecoveryAttempt.removeValue(forKey: mapping.serial)
                self.androidRecoveryGeneration[mapping.serial, default: 0] += 1
            }
            if case .androidAccessory(let serial) = session.target, let installID = info.id {
                self.installIDByAndroidSerial[serial] = installID
            }
            self.dedupeSessions()
            self.refreshWiFiAdvisory()
        }
        sender.onStats = { [weak self, weak session] frames, mbps in
            guard let self, let session, self.roleEnabled, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.framesSent = frames
            session.mbps = mbps
        }
        sender.onTargetBitrate = { [weak self, weak session] mbps in
            guard let self, let session, self.roleEnabled, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.targetMbps = mbps
        }
        sender.onStreamDescription = { [weak self, weak session] description, explanation in
            guard let self, let session, self.roleEnabled, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.streamDescription = description
            session.streamLimitDescription = explanation
        }
        sender.onDesktopGeometry = { [weak self, weak session] geometry, note in
            guard let self, let session, self.roleEnabled, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.appliedDesktop = geometry
            session.desktopMatchNote = note
        }
        sender.onBenchmarkStatus = { [weak self, weak session] status in
            guard let self, let session, self.roleEnabled,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.benchmarkStatus = status
        }
        sender.onDisconnected = { [weak self, weak session] reason in
            guard let self, let session, self.roleEnabled, self.sessions.contains(where: { $0 === session }) else { return }
            session.sender.diagnostics.record(reason == .connectionLost ? .failed : .stopped,
                issue: reason == .connectionLost ? .transportLost : .receiverExited)
            if case .androidAdb(let mapping) = session.target {
                self.recoverAndroidAdb(session: session, mapping: mapping)
            } else if case .androidAccessory(let serial) = session.target {
                let installID = session.deviceID ?? self.installIDByAndroidSerial[serial]
                if reason == .connectionLost {
                    self.accessoryFallbackSuppressedSerials.insert(serial)
                }
                let cleanup = self.end(session)
                if reason == .connectionLost, self.settings.transportMode == .auto,
                   let installID,
                   let receiver = self.discovered.first(where: { self.txtID(of: $0) == installID }) {
                    self.androidAdbStatus = "免调试 USB 已断开，正在切换同一设备的 WiFi…"
                    Task { @MainActor [weak self] in
                        await cleanup.value
                        guard let self, self.roleEnabled, self.settings.transportMode == .auto else { return }
                        self.connect(to: .wifi(receiver))
                    }
                }
            } else if reason == .connectionLost, let peer = self.macPeerID(session),
                      session.deviceKind?.lowercased() == "mac", self.macLANTokens[peer] == nil,
                      self.macLANPolicy.recover(peer: peer, now: ProcessInfo.processInfo.systemUptime,
                                               enabled: self.permitsMacLANHandover) {
                self.beginMacLANTransition(session, peer: peer)
            } else {
                if reason == .connectionLost, self.permitsMacLANHandover,
                   let peer = self.macPeerID(session), self.macLANPolicy.isSuppressed(peer) {
                    self.macLANStatus = "Mac 连接反复失效，自动恢复已停止；请检查网络后手动连接。"
                }
                if reason == .receiverExit, let peer = self.macPeerID(session) {
                    self.macLANPolicy.disconnect(peer)
                    self.directCablePolicy.disconnect(peer)
                }
                Log.info("device disconnected — session \(session.id) stopped")
                self.end(session)
            }
        }
        for existing in sessions where existing.sender.isBenchmarkActive {
            existing.sender.stopBenchmark()
            existing.benchmarkStatus = "Benchmark stopped: another session connected"
        }
        // Adapted from upstream 87b000b / c27e538: retain the error row, free
        // a partially built pipeline and retry by creating a fresh sender.
        let forwardManager = session.androidForwardManager
        session.lifetime = SessionLifetime(start: { try await sender.start() }, stop: {
            let cleanup = sender.stop()
            return Task {
                await cleanup.value
                if case .androidAdb(let mapping) = target, let forwardManager {
                    await forwardManager.remove(sessionID: mapping.sessionID)
                }
            }
        }) { [weak self, weak session] error in
            guard let self, let session, self.sessions.contains(where: { $0 === session }) else { return }
            Log.info("sender pipeline failed: \(error)")
            session.sender.diagnostics.record(.failed, issue: .pipelineFailed)
            session.diagnostic = session.sender.diagnostics.snapshot()
            session.failed = true
            session.status = "失败：\(error.localizedDescription)"
            switch session.target {
            case .androidAdb:
                self.androidAdbStatus = session.status
            case .androidAccessory(let serial):
                self.accessoryFallbackSuppressedSerials.insert(serial)
                self.androidAdbStatus = session.status
            default: break
            }
        }
        sender.onPipelineFailure = { [weak self, weak session] error in
            guard let self, let session, !session.failed,
                  self.sessions.contains(where: { $0 === session }) else { return }
            session.lifetime.fail(error)
        }
        sessions.append(session)
        session.lifetime.start()
    }

    func startBenchmark(scene: BenchmarkScene, duration: BenchmarkDuration) {
        guard sessions.count == 1, let session = sessions.first else { return }
        do {
            try session.sender.startBenchmark(scene: scene, duration: duration)
        } catch {
            session.benchmarkStatus = "Benchmark failed: \(error.localizedDescription)"
        }
    }

    private func autoStartBenchmarkIfRequested() {
        guard benchmarkLaunch.autoStart, !didAutoStartBenchmark,
              sessions.count == 1 else { return }
        didAutoStartBenchmark = true
        startBenchmark(scene: benchmarkLaunch.scene, duration: benchmarkLaunch.duration)
        Log.info("benchmark auto-start scene=\(benchmarkLaunch.scene.rawValue) duration=\(benchmarkLaunch.duration.rawValue)s")
    }

    func stopBenchmark() {
        sessions.first?.sender.stopBenchmark()
    }

    private func connectAndroidAdb(serial: String, userInitiated: Bool) {
        guard settings.transportMode != .wifi,
              !androidConnectPending.contains(serial),
              session(for: "android-adb:\(serial)") == nil,
              let device = androidUsbDevices.first(where: { $0.serial == serial }) else { return }
        guard device.state == .device else {
            switch device.state {
            case .unauthorized: androidAdbStatus = AndroidAdbFailure.unauthorized(serial).localizedDescription
            case .offline: androidAdbStatus = AndroidAdbFailure.offline(serial).localizedDescription
            default: androidAdbStatus = "ADB 设备不可用：\(serial)"
            }
            return
        }
        if let covering = activeSession(coveringAndroidUSB: device) {
            let existingInstallID: String?
            if case .wifi(let result) = covering.target {
                existingInstallID = covering.deviceID ?? txtID(of: result)
            } else {
                existingInstallID = nil
            }
            let decision = AndroidTransportHandoverPolicy.decision(
                mode: settings.transportMode,
                existing: .wifi(installID: existingInstallID),
                arrivingUSBInstallID: installIDByAndroidSerial[serial])
            guard decision == .replaceWiFiWithUSB else { return }
            Log.info("Android USB available — upgrading same-install-ID session from \(covering.id)")
            replace([covering], targets: [.androidAdbDevice(serial: serial)])
            return
        }
        guard let androidForwardManager else {
            androidAdbStatus = "ADB 尚未就绪"
            return
        }
        guard roleEnabled else { return }
        let generation = roleGeneration
        androidConnectPending.insert(serial)
        Task {
            defer { androidConnectPending.remove(serial) }
            do {
                let mapping = try await androidForwardManager.create(serial: serial)
                guard roleEnabled, roleGeneration == generation, !replacingSessions, settings.transportMode != .wifi else {
                    await androidForwardManager.remove(sessionID: mapping.sessionID)
                    return
                }
                connect(to: .androidAdb(mapping), userInitiated: userInitiated)
            } catch {
                androidAdbStatus = "无法创建 USB 端口映射：\(error.localizedDescription)"
            }
        }
    }

    private func recoverAndroidAdb(session: DeviceSession, mapping: AndroidAdbForward) {
        let serial = mapping.serial
        let installID = session.deviceID ?? installIDByAndroidSerial[serial]
        let manager = session.androidForwardManager
        Log.info("Android USB disconnected — beginning bounded recovery for \(serial)")
        let cleanup = end(session)

        guard settings.transportMode != .wifi, let manager else { return }
        let startAttempt = androidRecoveryAttempt[serial, default: 0]
        androidRecoveryGeneration[serial, default: 0] += 1
        let generation = androidRecoveryGeneration[serial, default: 0]

        Task {
            await cleanup.value
            for attempt in startAttempt..<TransportSelectionPolicy.recoveryDelays.count {
                guard roleEnabled, androidRecoveryGeneration[serial] == generation else { return }
                let delay = TransportSelectionPolicy.recoveryDelays[attempt]
                androidAdbStatus = "USB 已断开，\(delay.formatted()) 秒后尝试恢复（\(attempt + 1)/5）"
                try? await Task.sleep(for: .seconds(delay))
                guard roleEnabled, androidRecoveryGeneration[serial] == generation else { return }

                do {
                    guard let client = androidAdbClient else { throw AndroidAdbFailure.noDevices }
                    let devices = try await client.devices()
                    guard roleEnabled, androidRecoveryGeneration[serial] == generation else { return }
                    androidDevices = devices
                    let usbDevices = AndroidAdbDeviceSelection.usbDevices(from: devices)
                    guard usbDevices.contains(where: {
                        $0.serial == serial && $0.state == .device
                    }) else {
                        androidRecoveryAttempt[serial] = attempt + 1
                        continue
                    }
                    let replacement = try await manager.create(serial: serial)
                    guard roleEnabled, androidRecoveryGeneration[serial] == generation else {
                        await manager.remove(sessionID: replacement.sessionID)
                        return
                    }
                    androidRecoveryAttempt[serial] = attempt + 1
                    androidAdbStatus = "USB 映射已恢复，正在重新连接 Android Receiver…"
                    connect(to: .androidAdb(replacement))
                    return
                } catch {
                    androidRecoveryAttempt[serial] = attempt + 1
                    androidAdbStatus = "USB 恢复失败：\(error.localizedDescription)"
                }
            }
            finishAndroidRecovery(serial: serial, installID: installID,
                                  generation: generation)
        }
    }

    private func finishAndroidRecovery(serial: String, installID: String?, generation: Int) {
        guard roleEnabled, androidRecoveryGeneration[serial] == generation else { return }
        androidRecoveryAttempt.removeValue(forKey: serial)
        guard settings.transportMode == .auto else {
            androidAdbStatus = "USB 恢复失败，请检查数据线、USB 调试授权和 Android Receiver"
            return
        }
        guard let installID,
              let receiver = discovered.first(where: { txtID(of: $0) == installID }) else {
            androidAdbStatus = "USB 恢复失败，且未发现同一设备的 WiFi Receiver"
            return
        }
        androidAdbStatus = "USB 恢复失败，正在切换同一设备的 WiFi…"
        connect(to: .wifi(receiver))
    }

    /// User-initiated disconnect: also opt the device out of auto-connect.
    func disconnect(_ session: DeviceSession) {
        session.sender.diagnostics.record(.stopped, issue: .userDisconnected)
        if let peer = macPeerID(session) {
            macLANPolicy.disconnect(peer)
            macLANRecoveryTasks[peer]?.cancel()
        }
        switch session.target {
        case .usb: usbDisabled.insert(session.id)
        case .androidAccessory: usbDisabled.insert(session.id)
        case .androidAdb(let mapping):
            usbDisabled.insert(session.id)
            androidRecoveryGeneration[mapping.serial, default: 0] += 1
            androidRecoveryAttempt.removeValue(forKey: mapping.serial)
        case .androidAdbDevice: break
        case .wifi(let result):
            wifiRemembered.remove(session.id)
            if let installID = session.deviceID ?? txtID(of: result) { directCablePolicy.disconnect(installID) }
        }
        end(session)
    }

    func disconnectAll() {
        cancelMacLANRecovery()
        sessions.forEach { disconnect($0) }
    }

    @discardableResult
    private func end(_ session: DeviceSession) -> Task<Void, Never> {
        session.sender.diagnostics.record(.stopped)
        diagnosticArchive.append(session.sender.diagnostics.snapshot())
        let captureCleanup = session.lifetime.stop()
        sessions.removeAll { $0 === session }
        refreshWiFiAdvisory()
        let token = UUID()
        let task = Task { [weak self] in
            await captureCleanup.value
            self?.cleanupTasks.removeValue(forKey: token)
        }
        cleanupTasks[token] = task
        return task
    }

    private func freshTarget(_ target: ConnectionTarget) -> ConnectionTarget {
        if case .androidAdb(let mapping) = target { return .androidAdbDevice(serial: mapping.serial) }
        if case .wifi(let old) = target {
            let latest = discovered.first { result in
                if let id = txtID(of: old) { return txtID(of: result) == id }
                return serviceName(of: result) == serviceName(of: old)
            }
            if let latest { return .wifi(latest) }
        }
        return target
    }

    private func permits(_ target: ConnectionTarget) -> Bool {
        let isLAN: Bool
        if case .wifi = target { isLAN = true } else { isLAN = false }
        return TransportSelectionPolicy.permits(mode: settings.transportMode, isLAN: isLAN)
    }

    func retry(_ session: DeviceSession) {
        guard session.failed, !replacingSessions, sessions.contains(where: { $0 === session }) else { return }
        replace([session], targets: [freshTarget(session.target)])
    }

    func desktopResolution(for session: DeviceSession) -> DesktopResolution {
        settings.desktopResolutions.resolution(for: session.deviceID)
    }

    func setDesktopResolution(_ resolution: DesktopResolution, for session: DeviceSession) {
        guard roleEnabled, mode == .extend, !replacingSessions,
              sessions.contains(where: { $0 === session }),
              let id = session.deviceID, DesktopResolutionPreferences.validIdentity(id),
              desktopResolution(for: session) != resolution else { return }
        settings.desktopResolutions.set(resolution, for: id)
        replace([session], targets: [freshTarget(session.target)])
    }

    /// Rebuild only after old capture, startup and ADB-forward cleanup finish.
    /// Rapid edits retain the latest target set and cannot resurrect a receive role.
    func restartAll() {
        guard roleEnabled else { return }
        cancelMacLANRecovery()
        let targets = replacementTargets + sessions.map { freshTarget($0.target) }
        guard !targets.isEmpty else { autoConnect(); return }
        replace(sessions, targets: targets.filter { permits($0) })
    }

    private func replace(_ old: [DeviceSession], targets: [ConnectionTarget]) {
        replacementTask?.cancel()
        replacementGeneration += 1
        let token = replacementGeneration, role = roleGeneration
        var seen = Set<String>()
        replacementTargets = targets.filter { seen.insert($0.sessionID).inserted }
        replacingSessions = true
        old.forEach { end($0) }
        let cleanup = Array(cleanupTasks.values)
        replacementTask = Task {
            for task in cleanup { await task.value }
            guard !Task.isCancelled, roleEnabled, roleGeneration == role,
                  replacementGeneration == token else { return }
            let next = replacementTargets
            replacementTargets = []
            replacingSessions = false
            replacementTask = nil
            next.forEach { connect(to: $0, userInitiated: true) }
            autoConnect()
        }
    }

    // MARK: - Opt-in Mac LAN handover

    private struct MacLANCandidate {
        let result: NWBrowser.Result
        let interface: NWInterface
        let route: MacLANRoute
    }

    private func macPeerID(_ session: DeviceSession) -> String? {
        guard case .wifi(let result) = session.target,
              case .bonjour(let txt) = result.metadata,
              txt["device"]?.lowercased() == "mac",
              let id = txt["id"], !id.isEmpty, id.utf8.count <= 256 else { return nil }
        return id
    }

    private func macLANCandidates(peer: String) -> [MacLANCandidate] {
        var seen = Set<MacLANRoute>()
        var candidates: [MacLANCandidate] = []
        for result in discovered {
            guard case .bonjour(let txt) = result.metadata, txt["id"] == peer,
                  txt["device"]?.lowercased() == "mac" else { continue }
            let direct = DirectCable.interface(for: result)
            for interface in result.interfaces where interface.type == .wifi || interface.type == .wiredEthernet {
                let route = MacLANRoute(interfaceName: interface.name, direct: interface == direct,
                                        wireless: interface.type == .wifi)
                if seen.insert(route).inserted {
                    candidates.append(MacLANCandidate(result: result, interface: interface, route: route))
                }
            }
        }
        return candidates
    }

    private func evaluateMacLANHandover() {
        guard permitsMacLANHandover, !replacingSessions else {
            macLANPolicy.clearCandidates()
            return
        }
        for session in sessions where !session.failed && session.deviceKind?.lowercased() == "mac" {
            guard let peer = macPeerID(session), session.deviceID == peer,
                  macLANTokens[peer] == nil, let current = session.macLANRoute else { continue }
            let direct = macLANCandidates(peer: peer).filter(\.route.direct)
                .sorted { $0.route.interfaceName < $1.route.interfaceName }.first?.route
            if macLANPolicy.upgrade(peer: peer, current: current, candidate: direct,
                                    now: ProcessInfo.processInfo.systemUptime, enabled: true) {
                beginMacLANTransition(session, peer: peer)
            }
        }
    }

    private func beginMacLANTransition(_ old: DeviceSession, peer: String) {
        guard permitsMacLANHandover, macLANTokens[peer] == nil, macLANTokens.count < 32 else { return }
        let token = UUID(), role = roleGeneration
        macLANTokens[peer] = token
        macLANStatus = "正在切换 \(old.name) 的连接，等待旧会话释放…"
        let cleanup = end(old)
        macLANRecoveryTasks[peer] = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.macLANTokens[peer] == token {
                    self.macLANTokens.removeValue(forKey: peer)
                    self.macLANRecoveryTasks.removeValue(forKey: peer)
                    self.objectWillChange.send()
                }
            }
            let current = {
                self.permitsMacLANHandover && self.roleGeneration == role
                    && self.macLANTokens[peer] == token && !self.macLANPolicy.isSuppressed(peer)
                    && !self.replacingSessions
            }
            var failedDirectRoutes = Set<MacLANRoute>()
            if let route = old.macLANRoute, route.direct { failedDirectRoutes.insert(route) }
            var attemptSession: DeviceSession?
            let outcome = await MacLANRecoveryRunner.run(cleanup: cleanup, current: current) { attempt in
                let candidates = self.macLANCandidates(peer: peer)
                let identities = candidates.map { MacLANCandidateIdentity(installID: peer, route: $0.route) }
                guard let route = MacLANHandoverPolicy.select(peer: peer, candidates: identities,
                                                             failed: failedDirectRoutes),
                      let candidate = candidates.first(where: { $0.route == route }) else {
                    self.macLANStatus = "等待发现 \(old.name) 的可用接口（\(attempt + 1)/5）；可取消后检查网络。"
                    return false
                }
                let target = ConnectionTarget.wifi(candidate.result)
                self.macLANStatus = "正在连接 \(old.name) · \(route.interfaceName)（\(attempt + 1)/5）"
                self.connect(to: target, macRoute: route, handoverToken: token)
                guard let session = self.session(for: target.sessionID), session.macLANRoute == route else { return false }
                attemptSession = session
                let deadline = ProcessInfo.processInfo.systemUptime + MacLANHandoverPolicy.helloTimeout
                while !Task.isCancelled, current(), ProcessInfo.processInfo.systemUptime < deadline,
                      self.sessions.contains(where: { $0 === session }), !session.failed {
                    if session.deviceID == peer && session.deviceKind?.lowercased() == "mac" {
                        self.macLANStatus = "\(old.name) 已通过 \(route.direct ? "有线" : "局域网") · \(route.interfaceName) 恢复连接。"
                        return true
                    }
                    try? await Task.sleep(for: .milliseconds(100))
                }
                await self.end(session).value
                attemptSession = nil
                if route.direct { failedDirectRoutes.insert(route) }
                return false
            }
            if outcome != .connected, let session = attemptSession {
                await self.end(session).value
            }
            if outcome == .exhausted, self.macLANTokens[peer] == token {
                self.macLANPolicy.disconnect(peer)
                self.directCablePolicy.disconnect(peer)
                self.macLANStatus = "\(old.name) 自动恢复已停止；请检查接收端、线缆或 Wi-Fi 后手动连接。"
            }
        }
    }

    func cancelMacLANRecovery() {
        let peers = Set(macLANTokens.keys)
        for peer in peers {
            macLANPolicy.disconnect(peer)
            directCablePolicy.disconnect(peer)
            macLANRecoveryTasks[peer]?.cancel()
        }
        for session in sessions where macPeerID(session).map(peers.contains) == true { end(session) }
        if !peers.isEmpty { macLANStatus = "已取消 Mac 自动恢复；需要时请手动连接。" }
    }

    // MARK: - Device list (one row per physical device)

    struct DeviceEntry: Identifiable {
        let id: String
        let name: String
        let detail: String?
        let usbTarget: ConnectionTarget?
        let wifiTarget: ConnectionTarget?

        var transportLabel: String {
            switch (usbTarget != nil, wifiTarget != nil) {
            case (true, true): return "USB · 局域网"
            case (true, false): return "USB"
            case (false, true): return "局域网"
            default: return ""
            }
        }
        func preferredTarget(for mode: StreamTransportMode) -> ConnectionTarget? {
            switch mode {
            case .auto: return usbTarget ?? wifiTarget
            case .usb: return usbTarget
            case .wifi: return wifiTarget
            }
        }
    }

    var deviceEntries: [DeviceEntry] {
        var entries: [DeviceEntry] = []
        var mergedServices = Set<String>()
        var coveredSessionIDs = Set<String>()

        for decision in arbitratedAndroidWired {
            let serial = decision.serial
            let twin = discovered.first { sameAndroidSerial($0, serial: serial) }
            if let twin, let name = serviceName(of: twin) { mergedServices.insert(name) }
            if let twin { coveredSessionIDs.insert(ConnectionTarget.wifi(twin).sessionID) }
            let shortSerial = serial.count > 12 ? "…" + serial.suffix(8) : serial
            switch decision {
            case .preferAdb(_, let model):
                let adbTarget = ConnectionTarget.androidAdbDevice(serial: serial)
                coveredSessionIDs.insert(adbTarget.sessionID)
                let device = androidUsbDevices.first { $0.serial == serial }
                entries.append(DeviceEntry(
                    id: "android-device:\(serial)",
                    name: model ?? device?.model ?? "Android（\(serial)）",
                    detail: device.map(androidDeviceDetail) ?? "USB 已授权 · \(shortSerial)",
                    usbTarget: adbTarget,
                    wifiTarget: twin.map { .wifi($0) }))
            case .useAccessory(_, let name):
                let aoaTarget = ConnectionTarget.androidAccessory(serial: serial)
                coveredSessionIDs.insert(aoaTarget.sessionID)
                entries.append(DeviceEntry(
                    id: "android-device:\(serial)",
                    name: name ?? "Android（\(serial)）",
                    detail: "免调试 USB 即插即用 · \(shortSerial)",
                    usbTarget: aoaTarget,
                    wifiTarget: twin.map { .wifi($0) }))
            case .blockedByExclusiveOwner(_, let name, let adbState):
                let aoaTarget = ConnectionTarget.androidAccessory(serial: serial)
                coveredSessionIDs.insert(ConnectionTarget.androidAdbDevice(serial: serial).sessionID)
                coveredSessionIDs.insert(aoaTarget.sessionID)
                entries.append(DeviceEntry(
                    id: "android-device:\(serial)",
                    name: name ?? "Android（\(serial)）",
                    detail: AndroidWiredArbitrationPolicy.recoveryMessage(
                        serial: serial, name: name, adbState: adbState),
                    usbTarget: adbState == nil ? aoaTarget : nil,
                    wifiTarget: twin.map { .wifi($0) }))
            }
        }

        for device in usbDevices {
            // A discovered WiFi service for the same hardware folds into
            // this row instead of appearing as a second device.
            let twin = discovered.first { sameDevice($0, device) }
            if let twin, let name = serviceName(of: twin) { mergedServices.insert(name) }
            let usbTarget = ConnectionTarget.usb(udid: device.udid)
            coveredSessionIDs.insert(usbTarget.sessionID)
            if let twin { coveredSessionIDs.insert(ConnectionTarget.wifi(twin).sessionID) }
            entries.append(DeviceEntry(
                id: "device:\(device.udid)",
                name: device.name
                    ?? twin.flatMap(serviceName)
                    ?? session(for: usbTarget.sessionID)?.deviceKind
                    ?? "iPhone / iPad",
                detail: nil,
                usbTarget: usbTarget,
                wifiTarget: twin.map { .wifi($0) }))
        }
        if UserDefaults.standard.object(forKey: "host") != nil {
            let target = ConnectionTarget.usb(udid: nil)
            coveredSessionIDs.insert(target.sessionID)
            entries.append(DeviceEntry(id: target.sessionID, name: label(for: target),
                                       detail: nil,
                                       usbTarget: target, wifiTarget: nil))
        }
        var listedInstallIDs = Set<String>()
        for result in discovered {
            if let id = txtID(of: result), !listedInstallIDs.insert(id).inserted { continue }
            guard let name = serviceName(of: result), !mergedServices.contains(name)
            else { continue }
            let target = ConnectionTarget.wifi(result)
            coveredSessionIDs.insert(target.sessionID)
            entries.append(DeviceEntry(id: "service:\(name)", name: name,
                                       detail: DirectCable.interface(for: result).map { "直连候选 · \($0.name)；连接将固定此接口" },
                                       usbTarget: nil, wifiTarget: target))
        }
        // Sessions whose device vanished from discovery (e.g. Bonjour record
        // gone while the stream is still alive) keep a row to disconnect.
        for session in sessions where !coveredSessionIDs.contains(session.id) {
            entries.append(DeviceEntry(id: session.id, name: session.name,
                                       detail: nil,
                                       usbTarget: nil, wifiTarget: nil))
        }
        return entries
    }

    private func androidDeviceDetail(_ device: AndroidAdbDevice) -> String {
        let shortSerial = device.serial.count > 12
            ? "…" + device.serial.suffix(8)
            : device.serial
        switch device.state {
        case .device: return "USB 已授权 · \(shortSerial)"
        case .unauthorized: return "尚未授权 USB 调试，请在设备上允许当前 Mac · \(shortSerial)"
        case .offline: return "ADB 设备离线 · \(shortSerial)"
        case .unknown(let state): return "ADB 状态：\(state) · \(shortSerial)"
        }
    }

    func session(for entry: DeviceEntry) -> DeviceSession? {
        if let target = entry.usbTarget, let s = session(for: target.sessionID) { return s }
        if case .wifi(let result)? = entry.wifiTarget, let s = activeSession(coveringWiFi: result) { return s }
        return session(for: entry.id)   // dangling-session rows
    }
}

/// Polls the permission states the app depends on so the UI can surface
/// exactly what's missing instead of failing silently.
