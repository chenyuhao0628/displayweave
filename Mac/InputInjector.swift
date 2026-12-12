// Tablet fields adapted from peetzweg/opendisplay da9f369 (GPL-3.0).
import CoreGraphics
import AppKit

/// Turns normalized touch coordinates from the phone into mouse events on a
/// target display. Touch semantics: finger down = left button down, finger
/// move = drag, finger up = button up — i.e. the phone acts as a touchscreen.
final class InputInjector {

    private let displayID: CGDirectDisplayID
    private var isDown = false
    private var penDown = false
    private var inRange = false
    private var tabletTool = PencilTool.pen
    private var tabletRoll = 0.0
    private let boundsProvider: () -> CGRect
    private let eventSink: ((CGEvent) -> Void)?
    private let permission: () -> Bool
    private let tabletDeviceID: Int64 = 424242
    private var lastPoint = CGPoint.zero
    // A real event source (vs nil) plus clickState=1 below: menu tracking
    // treats sourceless/zero-click synthetic clicks as malformed — menus
    // open but their tracking session breaks, leaving zombie menu windows
    // composited on the display (visible in the stream, unclickable).
    private let source = CGEventSource(stateID: .hidSystemState)

    init(displayID: CGDirectDisplayID, boundsProvider: (() -> CGRect)? = nil,
         eventSink: ((CGEvent) -> Void)? = nil, permission: (() -> Bool)? = nil) {
        self.displayID = displayID
        self.boundsProvider = boundsProvider ?? { CGDisplayBounds(displayID) }
        self.eventSink = eventSink
        self.permission = permission ?? { eventSink != nil || AXIsProcessTrusted() }
    }

    private var canPost: Bool { permission() }
    private func post(_ event: CGEvent) {
        guard canPost else { return }
        if let eventSink { eventSink(event) }
        else if AXIsProcessTrusted() { event.post(tap: .cghidEventTap) }
    }

    static func ensureAccessibilityPermission() -> Bool {
        let options = [kAXTrustedCheckOptionPrompt.takeUnretainedValue(): true] as CFDictionary
        let trusted = AXIsProcessTrustedWithOptions(options)
        if !trusted {
            Log.info("Accessibility permission missing — prompt requested")
        }
        return trusted
    }

    /// Maps normalized [0,1] video coordinates to a global point inside `bounds`.
    /// CGRect is half-open, so normalized 1 must land on the last pixel
    /// (`width - 1`), not on `maxX`, which belongs to the neighbouring display.
    /// Same convention as `DesktopInputInjector`.
    static func point(in bounds: CGRect, x: Double, y: Double) -> CGPoint {
        CGPoint(x: bounds.minX + x * max(0, bounds.width - 1),
                y: bounds.minY + y * max(0, bounds.height - 1))
    }

    /// x/y are normalized [0,1] in video space (origin top-left).
    func handleTouch(phase: String, x: Double, y: Double) {
        guard canPost, !penDown, let x = InputValidationPolicy.coordinate(x),
              let y = InputValidationPolicy.coordinate(y) else { return }
        let bounds = boundsProvider()   // global CG coords, y-down
        let point = Self.point(in: bounds, x: x, y: y)

        lastPoint = point
        let type: CGEventType
        switch phase {
        case "began":
            cancelFingerPress()
            setProximity(false, at: point)
            type = .leftMouseDown
            isDown = true
        case "moved":
            type = isDown ? .leftMouseDragged : .mouseMoved
        case "ended", "cancelled":
            guard isDown else { return }   // spurious up without a down
            type = .leftMouseUp
            isDown = false
        default:
            return
        }

        guard let event = CGEvent(mouseEventSource: source, mouseType: type,
                                  mouseCursorPosition: point, mouseButton: .left) else { return }
        event.setIntegerValueField(.mouseEventClickState, value: phase == "cancelled" ? 0 : 1)
        post(event)
    }

    /// Release an interrupted drag before changing capture targets or stopping.
    func cancelPress() {
        cancelFingerPress()
        if penDown { postTablet(.leftMouseUp, at: lastPoint, pressure: 0, tilt: (0, 0), cancelled: true) }
        penDown = false
        setProximity(false, at: lastPoint)
    }

    private func cancelFingerPress() {
        guard isDown else { return }
        isDown = false
        guard let event = CGEvent(mouseEventSource: source, mouseType: .leftMouseUp,
                                  mouseCursorPosition: lastPoint, mouseButton: .left) else { return }
        event.setIntegerValueField(.mouseEventClickState, value: 0)
        post(event)
    }

    /// dx/dy in display pixels, natural-scrolling sign from the phone.
    /// Scroll events take points, so convert via the display's pixel scale.
    func handleScroll(dx: Double, dy: Double) {
        guard canPost, !penDown else { return }
        let bounds = boundsProvider()
        let scale = bounds.width > 0 ? Double(CGDisplayPixelsWide(displayID)) / bounds.width : 2
        guard let wheelY = InputValidationPolicy.scroll(dy, scale: scale),
              let wheelX = InputValidationPolicy.scroll(dx, scale: scale) else { return }
        guard let event = CGEvent(scrollWheelEvent2Source: source, units: .pixel,
                                  wheelCount: 2,
                                  wheel1: wheelY,
                                  wheel2: wheelX,
                                  wheel3: 0) else { return }
        post(event)
    }

    func handlePencil(_ sample: PencilSample) {
        guard canPost else { cancelPress(); return }
        if sample.tool != tabletTool {
            cancelPress()
            guard sample.phase == .down || sample.phase == .hover else { return }
            tabletTool = sample.tool
        }
        tabletRoll = (sample.roll * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
        let bounds = boundsProvider()
        let point = Self.point(in: bounds, x: sample.x, y: sample.y)
        switch sample.phase {
        case .down:
            cancelFingerPress()
            if penDown { postTablet(.leftMouseUp, at: lastPoint, pressure: 0, tilt: (0, 0), cancelled: true) }
            setProximity(true, at: point)
            penDown = true
            postTablet(.leftMouseDown, at: point, pressure: sample.pressure, tilt: sample.tilt)
        case .move:
            guard penDown else { return }
            postTablet(.leftMouseDragged, at: point, pressure: sample.pressure, tilt: sample.tilt)
        case .up, .cancel:
            if penDown {
                postTablet(.leftMouseUp, at: point, pressure: 0, tilt: sample.tilt, cancelled: sample.phase == .cancel)
            }
            penDown = false
            setProximity(false, at: point)
        case .hover:
            guard !penDown, !isDown else { return }
            setProximity(true, at: point)
            postTablet(.mouseMoved, at: point, pressure: 0, tilt: sample.tilt)
        }
        lastPoint = point
    }

    func handleProximity(entering: Bool, x: Double, y: Double) {
        guard canPost, x.isFinite, y.isFinite, (0...1).contains(x), (0...1).contains(y) else { return }
        let bounds = boundsProvider()
        let point = Self.point(in: bounds, x: x, y: y)
        if !entering, penDown {
            postTablet(.leftMouseUp, at: point, pressure: 0, tilt: (0, 0), cancelled: true)
            penDown = false
        }
        setProximity(entering, at: point)
        lastPoint = point
    }

    /// Every chord is synchronous and balanced; no key remains owned after return.
    func handleShortcut(_ shortcut: PencilShortcut) {
        guard canPost else { return }
        cancelPress()
        let keySource = CGEventSource(stateID: .privateState)
        let modifierKeys: [CGKeyCode] = [56, 59, 58, 55]
        let flags: [CGEventFlags] = [.maskShift, .maskControl, .maskAlternate, .maskCommand]
        var current = CGEventFlags()
        for bit in 0..<4 where shortcut.modifiers & (1 << bit) != 0 {
            current.insert(flags[bit])
            if let e = CGEvent(keyboardEventSource: keySource, virtualKey: modifierKeys[bit], keyDown: true) {
                e.type = .flagsChanged; e.flags = current; post(e)
            }
        }
        for down in [true, false] {
            if let e = CGEvent(keyboardEventSource: keySource, virtualKey: shortcut.keyCode, keyDown: down) {
                e.flags = current; post(e)
            }
        }
        for bit in (0..<4).reversed() where shortcut.modifiers & (1 << bit) != 0 {
            current.remove(flags[bit])
            if let e = CGEvent(keyboardEventSource: keySource, virtualKey: modifierKeys[bit], keyDown: false) {
                e.type = .flagsChanged; e.flags = current; post(e)
            }
        }
    }

    private func setProximity(_ entering: Bool, at point: CGPoint) {
        guard entering != inRange else { return }
        inRange = entering
        guard let event = CGEvent(source: source) else { return }
        event.type = .tabletProximity
        event.location = point
        event.setIntegerValueField(.tabletProximityEventVendorID, value: 0x0D15)
        event.setIntegerValueField(.tabletProximityEventTabletID, value: 0x0101)
        event.setIntegerValueField(.tabletProximityEventPointerID, value: 0x0D02)
        event.setIntegerValueField(.tabletProximityEventDeviceID, value: tabletDeviceID)
        event.setIntegerValueField(.tabletProximityEventSystemTabletID, value: 0)
        event.setIntegerValueField(.tabletProximityEventPointerType, value: tabletTool == .eraser ? 3 : 1)
        event.setIntegerValueField(.tabletProximityEventVendorPointerType, value: tabletTool == .eraser ? 0x080A : 0x0802)
        // IOLLEvent.h: device ID, X/Y, buttons, tilt X/Y, pressure and rotation.
        event.setIntegerValueField(.tabletProximityEventCapabilityMask, value: 0x25C7)
        event.setIntegerValueField(.tabletProximityEventEnterProximity, value: entering ? 1 : 0)
        event.flags = .maskNonCoalesced
        post(event)
    }

    private func postTablet(_ type: CGEventType, at point: CGPoint, pressure: Double,
                            tilt: (x: Double, y: Double), cancelled: Bool = false) {
        guard let event = CGEvent(mouseEventSource: source, mouseType: type,
                                  mouseCursorPosition: point, mouseButton: .left) else { return }
        event.setIntegerValueField(.mouseEventSubtype, value: Int64(CGEventMouseSubtype.tabletPoint.rawValue))
        event.setIntegerValueField(.mouseEventClickState, value: cancelled ? 0 : 1)
        event.setIntegerValueField(.tabletEventDeviceID, value: tabletDeviceID)
        event.setIntegerValueField(.tabletEventPointButtons, value: type == .leftMouseDown || type == .leftMouseDragged ? 1 : 0)
        event.setDoubleValueField(.mouseEventPressure, value: pressure)
        event.setIntegerValueField(.tabletEventPointPressure, value: Int64((pressure * 65535).rounded()))
        event.setDoubleValueField(.tabletEventTiltX, value: tilt.x)
        event.setDoubleValueField(.tabletEventTiltY, value: tilt.y)
        event.setDoubleValueField(.tabletEventRotation, value: tabletRoll)
        event.flags = .maskNonCoalesced
        post(event)
    }

}
