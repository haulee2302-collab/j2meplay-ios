package com.j2meplay.aot;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.io.IOException;

/** Guest-owned threads and identity-based monitors. */
final class GuestThreads {
    interface Task { void run(Object receiver) throws IOException; }
    static final class State {
        final Object reference;
        final Map<Object, Object> localValues = new WeakHashMap<>();
        Object target;
        volatile Thread thread;
        boolean started, daemon;
        String name = "J2ME-guest-thread";
        int priority = Thread.NORM_PRIORITY;
        State(Object reference) { this.reference = reference; }
    }
    static final class Monitor {
        final ReentrantLock lock = new ReentrantLock();
        final Condition condition = lock.newCondition();
    }
    private final Task runner;
    private final Map<Object, Monitor> monitors = new IdentityHashMap<>();
    private final Set<State> workers = new HashSet<>();
    private final ThreadLocal<State> current = new ThreadLocal<>();
    private volatile boolean stopped;
    volatile Throwable failure;

    GuestThreads(Task runner) { this.runner = runner; }

    synchronized Monitor monitor(Object reference) {
        if (reference == null) throw new NullPointerException();
        Monitor monitor = monitors.get(reference);
        if (monitor == null) {
            if (monitors.size() >= 65536) throw new GuestVm.VmLimit("Guest monitor limit exceeded");
            monitor = new Monitor();
            monitors.put(reference, monitor);
        }
        return monitor;
    }

    void acquire(Monitor monitor) {
        boolean interrupted = false;
        try {
            while (!stopped) {
                try {
                    if (monitor.lock.tryLock(100, TimeUnit.MILLISECONDS)) return;
                } catch (InterruptedException error) { interrupted = true; }
            }
            throw new GuestVm.VmLimit("Guest thread stopped");
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    State current() {
        State state = current.get();
        if (state == null) {
            CoreHost.Ref ref = new CoreHost.Ref("java/lang/Thread");
            state = new State(ref);
            ref.value = state;
            state.thread = Thread.currentThread();
            state.started = true;
            current.set(state);
        }
        return state;
    }

    boolean isWorker() {
        State state = current.get();
        synchronized (this) { return state != null && workers.contains(state); }
    }

    synchronized void start(State state) {
        if (state.started) throw new IllegalThreadStateException();
        if (stopped) throw new GuestVm.VmLimit("Guest thread stopped");
        if (workers.size() >= 16) throw new GuestVm.VmLimit("Guest thread limit exceeded");
        state.started = true;
        state.thread = new Thread(() -> {
            current.set(state);
            try {
                runner.run(state.reference);
            } catch (Exception | LinkageError | StackOverflowError error) {
                synchronized (GuestThreads.this) {
                    if (!stopped && failure == null) failure = error;
                }
            } finally {
                synchronized (GuestThreads.this) { workers.remove(state); }
                state.localValues.clear();
                current.remove();
            }
        }, state.name);
        state.thread.setDaemon(true);
        workers.add(state);
        state.thread.start();
    }

    boolean stopped() { return stopped; }

    void stop() {
        State[] active;
        synchronized (this) {
            stopped = true;
            active = workers.toArray(new State[0]);
        }
        for (State state : active) state.thread.interrupt();
    }

    void awaitStop() {
        State[] active;
        synchronized (this) { active = workers.toArray(new State[0]); }
        for (State state : active) {
            if (state.thread == Thread.currentThread()) continue;
            try { state.thread.join(250); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }
}
