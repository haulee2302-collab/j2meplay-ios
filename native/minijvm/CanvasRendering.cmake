# Adapt Canvas frame scheduling without changing the app's virtual display size.
function(j2meplay_canvas_rendering source)
  set(java "${${source}}")
  set(start_marker "    private long nativeContext;")
  set(end_marker "    // --- Capabilities ---")
  string(FIND "${java}" "${start_marker}" start)
  string(FIND "${java}" "${end_marker}" end)
  if(start LESS 0 OR end LESS_EQUAL start)
    message(FATAL_ERROR "Unsupported JarBox Canvas rendering implementation")
  endif()
  string(SUBSTRING "${java}" 0 ${start} before)
  string(SUBSTRING "${java}" ${end} -1 after)
  set(body [=[    private long nativeContext;
    private int contextWidth, contextHeight;
    private Graphics graphics;
    private volatile boolean repaintPending = true;
    private boolean fullRepaint = true;
    private boolean fullScreen;
    private int clipX, clipY, clipRight, clipBottom;
    private final Object paintLock = new Object();
    private final Object dirtyLock = new Object();
    private final PlayFrameClock frameClock = new PlayFrameClock();

    private static volatile int fpsLimit;

    public static void setLimitFps(int fps) { fpsLimit = Math.max(0, fps); }
    public static int getLimitFps() { return fpsLimit; }

    protected abstract void paint(Graphics g);

    public void repaint() {
        synchronized (dirtyLock) {
            repaintPending = true;
            fullRepaint = true;
        }
    }

    public void repaint(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        int left = Math.max(0, x);
        int top = Math.max(0, y);
        int right = (int) Math.min(width, (long) x + w);
        int bottom = (int) Math.min(height, (long) y + h);
        if (left >= right || top >= bottom) return;
        synchronized (dirtyLock) {
            if (!repaintPending) {
                clipX = left;
                clipY = top;
                clipRight = right;
                clipBottom = bottom;
                fullRepaint = false;
            } else if (!fullRepaint) {
                clipX = Math.min(clipX, left);
                clipY = Math.min(clipY, top);
                clipRight = Math.max(clipRight, right);
                clipBottom = Math.max(clipBottom, bottom);
            }
            repaintPending = true;
        }
    }

    public void serviceRepaints() { paintPending(true); }
    public void doPaint() { paintPending(false); }

    long nextPollMillis() {
        synchronized (paintLock) {
            if (!repaintPending) return 16;
            long remaining = frameClock.remaining(System.nanoTime(), fpsLimit);
            return Math.max(1, Math.min(16, (remaining + 999999L) / 1000000L));
        }
    }

    public void setFullScreenMode(boolean mode) { fullScreen = mode; }

    void initContext() {
        synchronized (paintLock) {
            if (nativeContext != 0 && contextWidth == width && contextHeight == height) return;
            destroyContext();
            nativeContext = NativeBridge.createContext(width, height);
            contextWidth = width;
            contextHeight = height;
            graphics = new Graphics(nativeContext, width, height);
            repaint();
        }
    }

    private void paintPending(boolean wait) {
        while (true) {
            long remaining;
            synchronized (paintLock) {
                if (!repaintPending) return;
                remaining = frameClock.remaining(System.nanoTime(), fpsLimit);
                if (remaining <= 0) {
                    initContext();
                    int x, y, w, h;
                    synchronized (dirtyLock) {
                        x = fullRepaint ? 0 : clipX;
                        y = fullRepaint ? 0 : clipY;
                        w = fullRepaint ? width : clipRight - clipX;
                        h = fullRepaint ? height : clipBottom - clipY;
                        repaintPending = false;
                        fullRepaint = false;
                    }
                    frameClock.begin(System.nanoTime(), fpsLimit);
                    graphics.reset(x, y, w, h);
                    try {
                        paint(graphics);
                        NativeBridge.flushToScreen(nativeContext);
                    } catch (RuntimeException error) {
                        repaint();
                        throw error;
                    }
                    return;
                }
            }
            if (!wait || !PlayFrameClock.sleep(remaining)) return;
        }
    }

    public void flushBuffer(Image image, int x, int y, int w, int h) {
        if (image == null || w <= 0 || h <= 0 || (long) x + w <= 0 ||
                (long) y + h <= 0 || x >= width || y >= height) return;
        // Preserve the GameCanvas back buffer as the source of the whole frame.
        flushBuffer(image, 0, 0);
    }

    public void flushBuffer(Image image, int x, int y) {
        if (image == null) return;
        while (true) {
            long remaining;
            synchronized (paintLock) {
                remaining = frameClock.remaining(System.nanoTime(), fpsLimit);
                if (remaining <= 0) {
                    initContext();
                    frameClock.begin(System.nanoTime(), fpsLimit);
                    graphics.reset(0, 0, width, height);
                    graphics.drawImage(image, x, y, Graphics.LEFT | Graphics.TOP);
                    NativeBridge.flushToScreen(nativeContext);
                    return;
                }
            }
            if (!PlayFrameClock.sleep(remaining)) return;
        }
    }

    void destroyContext() {
        synchronized (paintLock) {
            if (nativeContext != 0) {
                NativeBridge.destroyContext(nativeContext);
                nativeContext = 0;
                graphics = null;
            }
        }
    }

]=])
  set(${source} "${before}${body}${after}" PARENT_SCOPE)
endfunction()
