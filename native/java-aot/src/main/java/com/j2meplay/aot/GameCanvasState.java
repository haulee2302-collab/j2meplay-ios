package com.j2meplay.aot;

/** MIDP GameCanvas offscreen buffer, flushed frame and latched key states. */
final class GameCanvasState {
    final MidpGraphics buffer;
    final boolean suppressKeys;
    private final MidpGraphics flushed;
    private boolean pending;
    private int pressed;

    GameCanvasState(int width, int height, boolean suppressKeys) {
        this.suppressKeys = suppressKeys;
        buffer = new MidpGraphics(width, height);
        flushed = new MidpGraphics(width, height);
    }
    synchronized void pressed(int mask) { pressed |= mask; }
    synchronized int consumeKeys(int held) {
        int result = pressed | held;
        pressed = 0;
        return result;
    }
    synchronized void flush(int x, int y, int w, int h) {
        flushed.copyRegion(buffer, x, y, w, h);
        pending = true;
    }
    synchronized boolean present(MidpGraphics screen) {
        if (!pending) return false;
        screen.copyRegion(flushed, 0, 0, screen.width, screen.height);
        pending = false;
        return true;
    }
}
