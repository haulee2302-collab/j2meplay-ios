package com.j2meplay.aot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;

/** Bounded thread-confined pool for frequently invoked guest methods. */
final class VmFramePool {
    private static final int MAX_FRAMES = 24;
    private static final int MAX_SLOTS = 512;
    private final ArrayList<Frame> idle = new ArrayList<>();

    static final class Frame {
        final Object[] locals;
        final ArrayList<Object> stack;
        final ArrayList<GuestThreads.Monitor> monitors = new ArrayList<>();
        final int stackCapacity;

        Frame(int localCount, int stackCapacity) {
            locals = new Object[localCount];
            stack = new ArrayList<>(stackCapacity);
            this.stackCapacity = stackCapacity;
        }
    }

    Frame acquire(int locals, int stack) {
        Iterator<Frame> iter = idle.iterator();
        while (iter.hasNext()) {
            Frame frame = iter.next();
            if (frame.locals.length == locals && frame.stackCapacity >= stack) {
                iter.remove();
                return frame;
            }
        }
        return new Frame(locals, stack);
    }

    void release(Frame frame) {
        Arrays.fill(frame.locals, null);
        frame.stack.clear();
        frame.monitors.clear();
        if (idle.size() < MAX_FRAMES && frame.locals.length + frame.stackCapacity <= MAX_SLOTS)
            idle.add(frame);
    }
}
