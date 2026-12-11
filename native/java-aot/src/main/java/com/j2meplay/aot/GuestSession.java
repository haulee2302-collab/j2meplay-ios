package com.j2meplay.aot;

import java.io.File;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Serial guest work on an isolated Java worker, with a single pending frame. */
final class GuestSession {
    private static final ScheduledThreadPoolExecutor HIDDEN_CLOCK = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "J2ME-hidden-clock");
        thread.setDaemon(true);
        return thread;
    });
    static { HIDDEN_CLOCK.setRemoveOnCancelPolicy(true); }
    private ScheduledFuture<?> hiddenTick;
    private long lastRenderPoll;
    private final ThreadPoolExecutor worker;
    private final AtomicReference<byte[]> frame = new AtomicReference<>();
    private volatile String status = "starting";
    private volatile boolean stopped;
    private volatile String firstFrameState = "pending";
    private boolean rendering, forceNext, serialScheduled;
    private volatile GuestVm vm;

    GuestSession(File path, int width, int height) {
        this(path, width, height, new File(path.getParentFile(), "rms-" + path.getName()));
    }
    GuestSession(File path, int width, int height, File dataDirectory) {
        this(path, width, height, dataDirectory, null);
    }
    GuestSession(File path, int width, int height, File dataDirectory, ProxyRoute route) {
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(128), task -> {
                    Thread thread = new Thread(task, "J2ME-guest");
                    thread.setDaemon(true);
                    return thread;
                });
        submit(() -> {
            vm = new GuestVm(path, width, height, dataDirectory, route);
            vm.setSerialWakeup(this::scheduleSerialEvent);
            vm.startMidlet();
            updateStatus();
        });
        synchronized (this) {
            if (!status.startsWith("error:") && !"ended".equals(status)) {
                hiddenTick = HIDDEN_CLOCK.scheduleWithFixedDelay(this::tickWithoutViewer,
                        33, 33, TimeUnit.MILLISECONDS);
            }
        }
    }

    synchronized String status() {
        GuestVm current = vm;
        Throwable failure = current == null ? null : current.workerFailure();
        if (failure != null) fail(failure);
        return status;
    }
    byte[] takeFrame() { return frame.getAndSet(null); }

    String drainNetworkDiagnostics() {
        GuestVm guest = vm;
        return guest == null ? "" : guest.drainNetworkDiagnostics();
    }

    synchronized String pollStatus(boolean render, boolean force) {
        String currentStatus = status();
        lastRenderPoll = render ? System.nanoTime() : 0;
        if ("starting".equals(currentStatus)) {
            GuestVm guest = vm;
            if (guest == null) return "starting:open-jar";
            return guest.hasCurrentDisplay() ? "starting:display-selected" : "starting:before-display";
        }
        if (!"running".equals(currentStatus)) return currentStatus;
        boolean waitingForFrame = !"produced".equals(firstFrameState);
        if (render || waitingForFrame) requestFrame(force || waitingForFrame);
        return waitingForFrame ? "running:" + firstFrameState : currentStatus;
    }

    // Continue guest painting even if Flutter stops polling during a lifecycle transition.
    private synchronized void tickWithoutViewer() {
        if (lastRenderPoll == 0 || System.nanoTime() - lastRenderPoll > TimeUnit.MILLISECONDS.toNanos(250))
            requestFrame(false);
    }

    private void cancelHiddenClock() {
        if (hiddenTick != null) {
            hiddenTick.cancel(false);
            hiddenTick = null;
        }
    }

    private void captureFrame(boolean force) throws java.io.IOException {
        byte[] pixels = vm.render(force);
        if (stopped) return;
        if (pixels != null) {
            frame.set(pixels);
            firstFrameState = "produced";
        } else if (!"produced".equals(firstFrameState)) {
            firstFrameState = vm.hasCurrentDisplay() ? "no-pixels" : "no-display";
        }
    }

    synchronized void requestFrame(boolean force) {
        if (stopped || "ended".equals(status) || status.startsWith("error:")) return;
        forceNext |= force;
        if (rendering || !"running".equals(status)) return;
        rendering = true;
        boolean redraw = forceNext;
        forceNext = false;
        if (!submit(() -> {
            try {
                captureFrame(redraw);
            } finally {
                synchronized (GuestSession.this) { rendering = false; }
            }
        })) rendering = false;
    }

    private synchronized void scheduleSerialEvent() {
        if (serialScheduled || stopped || vm == null || !vm.hasSerialEvents()) return;
        serialScheduled = true;
        if (!submit(() -> {
            try {
                captureFrame(false);
                vm.runSerialEvent();
            } finally {
                synchronized (GuestSession.this) { serialScheduled = false; }
            }
            scheduleSerialEvent();
        })) serialScheduled = false;
    }

    void key(int code, boolean down) {
        submit(() -> vm.key(code, down));
    }

    void pointer(String phase, int x, int y) {
        submit(() -> vm.pointer(phase, x, y));
    }

    private synchronized boolean submit(GuestWork work) {
        if (stopped || status.startsWith("error:") || "ended".equals(status)) return false;
        try {
            worker.execute(() -> {
                if (stopped || status.startsWith("error:") || "ended".equals(status)) return;
                try {
                    work.run();
                    updateStatus();
                } catch (Exception | LinkageError | StackOverflowError failure) {
                    fail(failure);
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException failure) {
            fail(new IllegalStateException("Guest input queue is full"));
            return false;
        }
    }

    private synchronized void fail(Throwable failure) {
        if (stopped || status.startsWith("error:") || "ended".equals(status)) return;
        status = "error:" + failure;
        cancelHiddenClock();
        failure.printStackTrace();
    }

    private synchronized void updateStatus() {
        if (vm != null && !status.startsWith("error:")) {
            status = vm.isDestroyed() ? "ended" : "running";
            if ("ended".equals(status)) cancelHiddenClock();
        }
    }

    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        cancelHiddenClock();
        frame.set(null);
        worker.getQueue().clear();
        worker.execute(() -> {
            if (vm == null) return;
            try { vm.destroyMidlet(); }
            catch (Exception | LinkageError | StackOverflowError ignored) {}
            finally {
                try { vm.close(); } catch (Exception ignored) {}
                vm = null;
            }
        });
        worker.shutdown();
    }

    private interface GuestWork { void run() throws Exception; }
}
