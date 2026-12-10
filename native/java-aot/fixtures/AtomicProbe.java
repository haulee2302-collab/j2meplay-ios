import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.Random;
import javax.microedition.midlet.MIDlet;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Graphics;

public final class AtomicProbe extends MIDlet {
    private static int counter = 40;
    private static int lifecycle;
    private static final Random random = new Random(123456789L);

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

    interface Marker {}

    static class Derived extends Base implements Marker {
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

    public static int randomInt() { return random.nextInt(); }

    public static long randomMethods(long seed) {
        Random r = new Random(seed);
        Object value = r;
        if (!(value instanceof Random) || !(value instanceof java.io.Serializable)) return -1;
        Random[] array = new Random[]{(Random) value};
        long result = array[0].nextInt(97);
        result = result * 31 + r.nextLong();
        result = result * 31 + (r.nextBoolean() ? 1 : 0);
        result = result * 31 + (int) (r.nextFloat() * 1000000);
        result = result * 31 + (long) (r.nextDouble() * 1000000);
        result = result * 31 + (long) (r.nextGaussian() * 1000000);
        result = result * 31 + (long) (r.nextGaussian() * 1000000);
        byte[] bytes = new byte[7];
        r.nextBytes(bytes);
        for (int i = 0; i < bytes.length; i++) result = result * 31 + bytes[i];
        Random other = new Random();
        other.setSeed(seed);
        r.setSeed(seed);
        if (other.nextInt() != r.nextInt()) return -2;
        return result;
    }

    public static int invalidRandomBound() { return new Random(1L).nextInt(0); }

    public static int referenceArrays() {
        String[] words = new String[]{"first", "second", null};
        Object value = words;
        if (!(value instanceof String[]) || !(value instanceof Object[]) ||
                words.length != 3 || words[2] != null) return -1;
        Object[] objects = (Object[]) value;
        objects[2] = "third";
        if (words[0] != "first" || words[2] != "third") return -2;
        AtomicReferenceArray<String> copy = new AtomicReferenceArray<>(words);
        words[1] = "changed";
        if (copy.get(1) != "second") return -3;
        Derived[] derived = new Derived[]{new Derived(41)};
        Object baseArray = derived;
        if (!(baseArray instanceof Base[]) || ((Base[]) baseArray)[0].result() != 42) return -4;
        String[][] nested = new String[1][];
        nested[0] = words;
        if (nested[0][2] != "third") return -5;
        Object primitives = new int[1][];
        if (!(primitives instanceof Object[]) || primitives instanceof String[]) return -6;
        Object interfaces = new Derived[0];
        if (!(interfaces instanceof Marker[]) || !(value instanceof CharSequence[])) return -7;
        String[][] matrix = new String[2][3];
        matrix[1][2] = "third";
        int[][] numbers = new int[2][3];
        numbers[1][2] = 42;
        Object numberArray = numbers;
        if (matrix[0][2] != null || matrix[1][2] != "third" || numbers[1][2] != 42 ||
                !(numberArray instanceof Object[]) || numberArray instanceof Object[][]) return -8;
        String[][][] partial = new String[2][1][];
        if (partial[0][0] != null || partial[1].length != 1) return -9;
        return 42;
    }

    public static void invalidStore() {
        Object[] values = new String[1];
        values[0] = new Derived(0);
    }

    public static void invalidCast() {
        Object value = new Object[1];
        String[] words = (String[]) value;
    }

    public static void invalidBounds() {
        Object[] values = new String[0];
        values[0] = null;
    }

    public static void invalidDimensions(int size) {
        int[][] values = new int[0][size];
    }

    public static void excessiveDimensions() {
        int[][] values = new int[300][300];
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
