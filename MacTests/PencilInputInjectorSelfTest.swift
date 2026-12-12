import Foundation
import CoreGraphics

@main struct PencilInputInjectorSelfTest {
    static func main() {
        var events: [CGEvent] = []
        let injector = InputInjector(displayID: 0, boundsProvider: { CGRect(x: -100, y: 20, width: 1000, height: 500) }, eventSink: { events.append($0) })
        func sample(_ phase: PencilSample.Phase) -> PencilSample {
            PencilSample(phase: phase, x: 0.2, y: 0.6, pressure: 0.5, azimuth: 0, altitude: .pi / 4)!
        }
        injector.handleTouch(phase: "began", x: 0.1, y: 0.1)
        injector.handlePencil(sample(.down))
        precondition(events.map(\.type) == [.leftMouseDown, .leftMouseUp, .tabletProximity, .leftMouseDown])
        let down = events.last!
        // Normalized coordinates map onto [0, width - 1] x [0, height - 1].
        precondition(abs(down.location.x - 99.8) < 1e-6 && abs(down.location.y - 319.4) < 1e-6)
        precondition(down.getIntegerValueField(.mouseEventSubtype) == Int64(CGEventMouseSubtype.tabletPoint.rawValue))
        // CoreGraphics stores mouse pressure at 8-bit precision.
        precondition(abs(down.getDoubleValueField(.mouseEventPressure) - 0.5) <= 1.0 / 255)
        precondition(abs(down.getDoubleValueField(.tabletEventTiltX) - 0.5) < 0.001)
        precondition(abs(down.getDoubleValueField(.tabletEventTiltY)) < 0.001)
        precondition(down.getIntegerValueField(.tabletEventPointPressure) == 32768)
        injector.handlePencil(sample(.move))
        precondition(events.last!.type == .leftMouseDragged)
        let count = events.count
        injector.handleTouch(phase: "began", x: 0.3, y: 0.3)
        injector.handleScroll(dx: 10, dy: 10)
        precondition(events.count == count, "palm changed active pen stroke")
        injector.cancelPress()
        precondition(events.suffix(2).map(\.type) == [.leftMouseUp, .tabletProximity])
        precondition(events[events.count-2].getDoubleValueField(.mouseEventPressure) == 0)
        precondition(events.last!.getIntegerValueField(.tabletProximityEventEnterProximity) == 0)
        let cancelled = events.count
        injector.cancelPress()
        injector.handlePencil(sample(.up))
        precondition(events.count == cancelled)
        injector.handlePencil(sample(.hover))
        precondition(events.last!.type == .mouseMoved && events.last!.getDoubleValueField(.mouseEventPressure) == 0)
        injector.handleProximity(entering: false, x: 0.2, y: 0.6)
        precondition(events.last!.type == .tabletProximity)
        injector.handlePencil(sample(.down))
        injector.handleProximity(entering: false, x: 0.2, y: 0.6)
        precondition(events.suffix(2).map(\.type) == [.leftMouseUp, .tabletProximity])
        // Touch and pencil at normalized 0/1 must stay on the target display (CGRect is
        // half-open: maxX/maxY belong to the neighbouring display).
        func assertAt(_ event: CGEvent?, _ x: Double, _ y: Double, _ message: String) {
            guard let event else { preconditionFailure("\(message): no event") }
            precondition(abs(event.location.x - x) < 1e-6 && abs(event.location.y - y) < 1e-6,
                         "\(message): got \(event.location)")
        }
        let target = CGRect(x: 1512, y: 0, width: 1520, height: 952)
        for (nx, ny, ex, ey) in [(0.0, 0.0, 1512.0, 0.0), (1.0, 0.0, 3031.0, 0.0),
                                 (0.0, 1.0, 1512.0, 951.0), (1.0, 1.0, 3031.0, 951.0)] {
            let point = InputInjector.point(in: target, x: nx, y: ny)
            precondition(point.x == ex && point.y == ey, "corner \(nx),\(ny) mapped to \(point)")
            precondition(target.contains(point), "corner \(nx),\(ny) left the target display")
        }
        precondition(InputInjector.point(in: CGRect(x: 5, y: 7, width: 0, height: 0), x: 1, y: 1) == CGPoint(x: 5, y: 7),
                     "degenerate bounds must not move the point")
        var edgeEvents: [CGEvent] = []
        let edge = InputInjector(displayID: 0, boundsProvider: { target }, eventSink: { edgeEvents.append($0) })
        edge.handleTouch(phase: "began", x: 1, y: 1)
        assertAt(edgeEvents.last, 3031, 951, "touch at bottom-right corner")
        edge.handleTouch(phase: "ended", x: 1, y: 1)
        assertAt(edgeEvents.last, 3031, 951, "touch release at bottom-right corner")
        edge.handleTouch(phase: "began", x: 0, y: 0)
        assertAt(edgeEvents.last, 1512, 0, "touch at top-left corner")
        edge.handleTouch(phase: "ended", x: 0, y: 0)
        let beforeInvalid = edgeEvents.count
        edge.handleTouch(phase: "began", x: .nan, y: 0.5)
        edge.handleTouch(phase: "began", x: .infinity, y: 0.5)
        precondition(edgeEvents.count == beforeInvalid, "non-finite touch coordinates must be dropped")
        edge.handlePencil(PencilSample(phase: .hover, x: 1, y: 1, pressure: 0, azimuth: 0, altitude: .pi / 4)!)
        precondition(edgeEvents.last!.type == .mouseMoved)
        assertAt(edgeEvents.last, 3031, 951, "pencil hover at bottom-right corner")
        edge.handlePencil(PencilSample(phase: .down, x: 1, y: 0.5, pressure: 0.5, azimuth: 0, altitude: .pi / 4)!)
        assertAt(edgeEvents.last, 3031, 475.5, "pencil down at right edge")
        edge.handlePencil(PencilSample(phase: .up, x: 1, y: 0.5, pressure: 0, azimuth: 0, altitude: .pi / 4)!)

        print("Pencil native events: pressure, tilt, coordinate mapping, palm isolation and idempotent cleanup PASS")
    }
}
