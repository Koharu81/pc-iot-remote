package live.koharu.pcremote.net

/**
 * Pure coordinate mapping for remote-screen direct touch.
 *
 * A tap is normalized to the captured frame (0..1). The frame belongs to one
 * monitor that may start at any virtual-desktop origin (e.g. a secondary
 * display at 1920,0 or a left display at -1920,0). The server's `mouse.move`
 * expects coordinates normalized over the whole virtual desktop
 * (`SendInput` + `MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK`), so the tap
 * must be converted through the monitor's origin/size and the virtual desktop
 * bounds instead of being sent as-is (which assumed origin 0,0).
 *
 * Pure Kotlin so it is unit-testable on the JVM.
 */
object ScreenTouch {
    /**
     * @param nx tap X normalized to the frame (0..1)
     * @param ny tap Y normalized to the frame (0..1)
     * @param originX captured monitor's virtual-desktop X origin (pixels)
     * @param originY captured monitor's virtual-desktop Y origin (pixels)
     * @param monitorWidth full (unscaled) monitor width in pixels; <= 0 falls back to (nx, ny)
     * @param monitorHeight full (unscaled) monitor height in pixels; <= 0 falls back to (nx, ny)
     * @param desktop virtual desktop bounds from `screen.start` / `screen.monitors` (nullable)
     * @param legacy true for a legacy v2 frame (no origin metadata) → pass (nx, ny) through
     * @return normalized virtual-desktop (x, y) in 0..1
     */
    fun toVirtualDesktop(
        nx: Float,
        ny: Float,
        originX: Int,
        originY: Int,
        monitorWidth: Int,
        monitorHeight: Int,
        desktop: VirtualDesktop?,
        legacy: Boolean = false,
    ): Pair<Double, Double> {
        val cx = nx.coerceIn(0f, 1f).toDouble()
        val cy = ny.coerceIn(0f, 1f).toDouble()
        if (legacy || monitorWidth <= 0 || monitorHeight <= 0) return cx to cy
        val px = originX.toDouble() + cx * monitorWidth
        val py = originY.toDouble() + cy * monitorHeight
        if (desktop != null && desktop.usable) {
            val vx = ((px - desktop.x) / desktop.width).coerceIn(0.0, 1.0)
            val vy = ((py - desktop.y) / desktop.height).coerceIn(0.0, 1.0)
            return vx to vy
        }
        // No virtual-desktop bounds: only an origin-0 monitor maps 1:1 to normalized desktop coords.
        if (originX == 0 && originY == 0) return cx to cy
        return cx to cy
    }
}
