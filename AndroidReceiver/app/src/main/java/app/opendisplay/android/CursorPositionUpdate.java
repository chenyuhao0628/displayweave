package app.opendisplay.android;

import java.util.function.BooleanSupplier;

/** Carries transport ownership through coalescing to the final UI delivery. */
public final class CursorPositionUpdate {
    interface Target {
        void move(double x, double y, boolean visible);
    }

    private final double x, y;
    private final boolean visible;
    private final BooleanSupplier isCurrent;

    CursorPositionUpdate(double x, double y, boolean visible, BooleanSupplier isCurrent) {
        this.x = x;
        this.y = y;
        this.visible = visible;
        this.isCurrent = isCurrent;
    }

    void applyIfCurrent(Target target) {
        if (Double.isFinite(x) && Double.isFinite(y) && isCurrent.getAsBoolean()) {
            target.move(x, y, visible);
        }
    }
}
