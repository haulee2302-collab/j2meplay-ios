import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.microedition.midlet.MIDlet;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Graphics;

public final class AtomicProbe extends MIDlet {
    private static int counter = 40;
    private static int lifecycle;

    @Override protected void startApp() {
        if (getAppProperty("MIDlet-1") != null) lifecycle++;
        Display.getDisplay(this).setCurrent(new ProbeCanvas());
    }
    @Override protected void pauseApp() { lifecycle += 10; }
    @Override protected void destroyApp(boolean unconditional) {
        if (unconditional) lifecycle += 100;
        notifyDestroyed();
    }
    public static int lifecycle() { return lifecycle; }

    static final class ProbeCanvas extends Canvas {
        private int color = 0x123456;
        @Override protected void paint(Graphics graphics) {
            graphics.setColor(color);
            graphics.fillRect(0, 0, getWidth(), getHeight());
        }
        @Override protected void keyPressed(int code) {
            if (code == 53) color = 0xabcdef;
            repaint();
        }
        @Override protected void pointerPressed(int x, int y) {
            if (x == 1 && y == 2) color = 0x010203;
            repaint();
        }
    }

    static class Base {
        int value;
        Base(int value) { this.value = value; }
        int result() { return value; }
    }

    static class Derived extends Base {
        Derived(int value) { super(value); }
        @Override int result() { return super.result() + 1; }
    }

    public static int state() {
        Base object = new Derived(++counter);
        if (!(object instanceof Derived)) return -1;
        return ((Derived) object).result();
    }

    public static int run() {
        AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(2);
        Object first = "first";
        Object second = "second";
        array.set(0, first);
        if (!array.compareAndSet(0, first, second)) return -1;
        if (array.compareAndSet(0, first, null)) return -2;
        if (array.getAndSet(0, first) != second) return -3;
        if (array.get(0) != first || array.get(1) != null) return -4;
        array.lazySet(1, second);
        if (array.get(1) != second) return -5;
        AtomicReferenceArray<Object> copy = new AtomicReferenceArray<>(new Object[]{first, second});
        if (copy.get(1) != second) return -6;
        return array.length() * 20 + copy.length();
    }

    private static long wideField;

    public static long numeric(long x, double y, int n, float f) {
        long[] values = new long[2];
        values[1] = x << n;
        values[1]++;
        wideField = values[1] * 3;
        wideField++;
        return wideField + (long) (y * n - f) + (x > wideField ? 100 : 0);
    }

    public static int primitiveArrays(int n) {
        byte[] bytes = new byte[2];
        char[] chars = new char[2];
        short[] shorts = new short[2];
        int[] ints = new int[2];
        boolean[] flags = new boolean[2];
        float[] floats = new float[2];
        double[] doubles = new double[2];
        bytes[0] = (byte) n;
        chars[0] = (char) -n;
        shorts[0] = (short) (n * 300);
        ints[0] = n;
        ints[0]++;
        flags[0] = true;
        floats[0] = n / 2.0f;
        doubles[0] = n / 4.0;
        Object value = ints;
        return bytes[0] + chars[0] + shorts[0] + ints[0] +
                (flags[0] ? 1 : 0) + (int) floats[0] + (int) doubles[0] +
                ints.length + (value instanceof int[] ? 1 : 0);
    }

    public static int switches(int key) {
        int value;
        switch (key) {
            case 0: value = 10; break;
            case 1: value = 20; break;
            case 2: value = 30; break;
            default: value = 40;
        }
        switch (key) {
            case -200: return value + 1;
            case 1000: return value + 2;
            default: return value + 3;
        }
    }
}
