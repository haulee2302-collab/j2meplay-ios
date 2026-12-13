package javax.microedition.lcdui;

/** A shared deadline for Canvas paint and GameCanvas flush. Owned by paintLock. */
final class PlayFrameClock {
    private int previousFps;
    private long deadline;
    private long previousStart;

    long remaining(long now, int fps) {
        return fps > 0 && fps == previousFps && now >= previousStart ? Math.max(0, deadline - now) : 0;
    }

    void begin(long now, int fps) {
        if (fps <= 0) {
            previousFps = 0;
            deadline = 0;
            return;
        }
        long period = Math.max(1L, 1000000000L / fps);
        long late = now - deadline;
        // Keep cadence when the host wakes slightly late. Discard missed intervals
        // across long stalls so the game never publishes a burst to catch up.
        if (previousFps != fps || now < previousStart || late >= period / 4) {
            deadline = now;
        }
        deadline += period;
        previousFps = fps;
        previousStart = now;
    }

    static boolean sleep(long remaining) {
        try {
            Thread.sleep((remaining + 999999L) / 1000000L);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
