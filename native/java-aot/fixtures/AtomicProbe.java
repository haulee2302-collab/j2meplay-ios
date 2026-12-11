import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.Random;
import javax.microedition.midlet.MIDlet;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Graphics;

public final class AtomicProbe extends MIDlet {
    private static int counter = 40;
    private static int lifecycle;
    private static Display probeDisplay;
    private static int serialValue;
    private static ProbeGameCanvas gameCanvas;
    public static int serialProbe() {
        serialValue = 1;
        probeDisplay.callSerially(new Runnable() {
            public void run() { serialValue = 42; }
        });
        return serialValue;
    }
    public static int serialValue() { return serialValue; }
    public static void showGameCanvas() {
        gameCanvas = new ProbeGameCanvas();
        probeDisplay.setCurrent(gameCanvas);
        gameCanvas.draw();
    }
    public static int gameKeys() { return gameCanvas.getKeyStates(); }
    static final class ProbeGameCanvas extends javax.microedition.lcdui.game.GameCanvas {
        ProbeGameCanvas() { super(true); }
        void draw() {
            Graphics g = getGraphics();
            g.setColor(0x225588);
            g.fillRect(0, 0, getWidth(), getHeight());
            flushGraphics();
        }
        protected void keyPressed(int key) { throw new AssertionError("Suppressed game key"); }
    }
    private static final Random random = new Random(123456789L);

    @Override protected void startApp() {
        if (Character.digit('F', 16) != 15 ||
                Math.abs(Math.toDegrees(Math.toRadians(180.0)) - 180.0) > 0.000001) {
            throw new IllegalStateException("Java math and character conversion");
        }
        if (getAppProperty("MIDlet-1") != null) lifecycle++;
        probeDisplay = Display.getDisplay(this);
        probeDisplay.setCurrent(new ProbeCanvas());
    }
    @Override protected void pauseApp() { lifecycle += 10; }
    @Override protected void destroyApp(boolean unconditional) {
        if (unconditional) lifecycle += 100;
        notifyDestroyed();
    }
    public static int compatibilityProbe() throws Exception {
        final ThreadLocal<String> local = new ThreadLocal<String>() {
            @Override protected String initialValue() { return "initial"; }
        };
        if (!"initial".equals(local.get())) return -1;
        local.set("main");
        final int[] result = new int[1];
        Thread worker = new Thread(new Runnable() {
            public void run() {
                if ("initial".equals(local.get())) {
                    local.set("worker");
                    if ("worker".equals(local.get())) result[0] = 1;
                }
            }
        });
        worker.start();
        worker.join();
        if (result[0] != 1 || !"main".equals(local.get())) return -2;
        local.remove();
        if (!"initial".equals(local.get())) return -3;
        byte[] bytes = { 1, 2 };
        byte[] copy = bytes.clone();
        copy[0] = 9;
        if (bytes[0] != 1 || copy[1] != 2) return -4;
        String[] strings = { "a" };
        String[] stringsCopy = strings.clone();
        stringsCopy[0] = "b";
        if (!"a".equals(strings[0])) return -5;
        try { new java.io.File("optional"); return -6; }
        catch (NoClassDefFoundError expected) {}
        return 42;
    }

    public static int localeReaderProbe() throws java.io.IOException {
        java.io.ByteArrayInputStream input = new java.io.ByteArrayInputStream(new byte[]{65, 66, 10});
        java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(input, "UTF-8"));
        String line = reader.readLine();
        reader.close();
        java.util.Locale locale = java.util.Locale.getDefault();
        return locale.equals(java.util.Locale.getDefault()) &&
                "ab".equals(line.toLowerCase(java.util.Locale.ROOT)) ? 42 : -1;
    }

    public static int loaderProbe() throws Exception {
        ClassLoader loader = AtomicProbe.class.getClassLoader();
        if (loader == null || loader != ProbeInput.class.getClassLoader()) return -1;
        if (String.class.getClassLoader() != null) return -2;
        if (loader.loadClass("AtomicProbe") != AtomicProbe.class) return -3;
        if (loader.getResourceAsStream("missing-resource") != null) return -4;
        if (loader.getResourceAsStream("java/lang/System.class") != null) return -5;
        java.io.InputStream in = loader.getResourceAsStream("AtomicProbe.class");
        if (in == null || in.read() != 202) return -6;
        in.close();
        try { loader.loadClass("missing.Class"); return -7; }
        catch (ClassNotFoundException expected) {}
        return 42;
    }

    private static int initialized;
    static class LazyClass { static { initialized++; } }
    static class EagerClass { static { initialized += 10; } }

    public static int classResolutionProbe() throws Exception {
        ClassLoader loader = AtomicProbe.class.getClassLoader();
        if (Class.forName("AtomicProbe$LazyClass", false, loader) != LazyClass.class || initialized != 0) return -1;
        if (loader.loadClass("AtomicProbe$LazyClass") != LazyClass.class || initialized != 0) return -2;
        if (Class.forName("[LAtomicProbe$LazyClass;", true, loader) != LazyClass[].class || initialized != 0) return -3;
        if (Class.forName("AtomicProbe$LazyClass", true, loader) != LazyClass.class || initialized != 1) return -4;
        if (Class.forName("AtomicProbe$LazyClass") != LazyClass.class || initialized != 1) return -5;
        if (Class.forName("AtomicProbe$EagerClass") != EagerClass.class || initialized != 11) return -6;
        if (Class.forName("java.util.Random", true, null) != Random.class) return -7;
        if (Class.forName("[[I", false, null) != int[][].class) return -8;
        if (Class.forName("[Ljava.lang.String;", true, null) != String[].class) return -9;
        try { Class.forName("AtomicProbe", true, null); return -10; } catch (ClassNotFoundException expected) {}
        try { Class.forName("java.io.File", false, loader); return -11; } catch (ClassNotFoundException expected) {}
        try { Class.forName("[Lmissing.Class;", false, loader); return -12; } catch (ClassNotFoundException expected) {}
        return 42;
    }

    public static int hostBridgeProbe() {
        String text = "Java:42";
        if (!text.contains("42") || !Character.isDigit('4') || Character.toUpperCase('a') != 'A') return -1;
        String[] parts = text.split(":");
        if (parts.length != 2 || !parts[1].equals("42")) return -2;
        parts[0] = new String("J2ME");
        if (!parts[0].equals("J2ME")) return -3;
        CharSequence sequence = text;
        if (sequence.charAt(0) != 'J' || sequence.length() != 7) return -4;
        if (!text.replace("Java", "J2ME").equals("J2ME:42")) return -5;
        return 42;
    }

    static class ObjectProbe {
        public String toString() { return "guest text"; }
        public int hashCode() { return 42; }
        public boolean equals(Object other) { return other instanceof ObjectProbe; }
    }

    public static int objectDispatchProbe() {
        Object a = new ObjectProbe();
        Object b = new ObjectProbe();
        if (!a.toString().equals("guest text") || !String.valueOf(a).equals("guest text")) return -1;
        if (!new StringBuffer().append(a).toString().equals("guest text")) return -2;
        if (a.hashCode() != 42 || !a.equals(b)) return -3;
        Object text = new String("hello");
        if (!text.toString().equals("hello") || !text.equals("hello")) return -4;
        return 42;
    }

    static class ProbeInput extends java.io.InputStream {
        int pos;
        public int read() { return pos < 3 ? 250 + pos++ : -1; }
    }

    static class BulkInput extends ProbeInput {
        public int read(byte[] bytes, int offset, int length) throws java.io.IOException {
            int n = super.read(bytes, offset, length);
            if (n > 0) bytes[offset] = 42;
            return n;
        }
    }

    static class FailingInput extends java.io.InputStream {
        public int read() throws java.io.IOException { throw new java.io.EOFException("guest EOF"); }
    }

    static class ProbeOutput extends java.io.OutputStream {
        int count;
        public void write(int value) { count += value & 255; }
        public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            super.write(bytes, offset, length);
            count += 10;
        }
    }

    public static int outputProbe() throws Exception {
        ProbeOutput out = new ProbeOutput();
        java.io.OutputStream stream = out;
        stream.write(new byte[]{1, 2, 3});
        if (out.count != 16) return -1;
        java.io.DataOutputStream wrapped = new java.io.DataOutputStream(out);
        wrapped.write(new byte[]{4, 5}, 0, 2);
        if (out.count != 35) return -2;
        wrapped.close();
        return 42;
    }

    public static ClassLoader loaderIdentity() {
        return AtomicProbe.class.getClassLoader();
    }

    public static int streamProbe() throws Exception {
        java.io.InputStream in = new ProbeInput();
        byte[] data = new byte[4];
        if (in.read(data) != 3 || (data[0] & 255) != 250 || (data[2] & 255) != 252) return -1;
        if (in.read(data) != -1 || in.read(data, 1, 0) != 0) return -2;
        try { in.read(data, -1, 1); return -3; } catch (IndexOutOfBoundsException expected) {}
        try { in.read((byte[]) null); return -4; } catch (NullPointerException expected) {}
        in = new BulkInput();
        if (in.read(data) != 3 || data[0] != 42) return -5;
        java.io.DataInputStream wrapped = new java.io.DataInputStream(new BulkInput());
        wrapped.readFully(data, 1, 3);
        if (data[1] != 42 || (data[3] & 255) != 252) return -6;
        if (wrapped.read() != -1) return -7;
        in = new ProbeInput();
        if (in.skip(2) != 2 || in.read() != 252 || in.available() != 0 || in.markSupported()) return -8;
        try { new FailingInput().read(data); return -9; }
        catch (java.io.EOFException expected) {}
        try { new java.io.DataInputStream(new FailingInput()).readByte(); return -10; }
        catch (java.io.EOFException expected) {}
        return 42;
    }

    public static int lifecycle() { return lifecycle; }

    static final class ProbeCanvas extends Canvas {
        private int color;
        @Override protected void sizeChanged(int w, int h) { if (w == 240 && h == 320) color = 0x123400; }
        @Override protected void showNotify() { color += 0x56; }
        @Override protected void paint(Graphics graphics) {
            graphics.setColor(color);
            graphics.fillRect(0, 0, getWidth(), getHeight());
            if (color >= 0x100000 && color < 0x100005) { color++; repaint(); }
        }
        @Override protected void keyPressed(int code) {
            if (code == 53) color = 0xabcdef;
            if (code == 54) color = 0x100000;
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
        long[][] values = new long[1100][1100];
    }

    public static void excessiveArray() {
        long[] values = new long[1048577];
    }

    public static int largeStreamProbe() throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(76800);
        byte[] data = new byte[100000];
        data[99999] = 42;
        out.write(data);
        return out.toByteArray()[99999];
    }

    public static void excessiveStream() throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] data = new byte[2000000];
        for (int i = 0; i < 5; i++) out.write(data);
    }

    public static int largeArrayProbe() {
        byte[] data = new byte[2000000];
        int[] pixels = new int[240 * 320];
        int[][] rows = new int[320][240];
        String[] refs = new String[70000];
        data[1999999] = 42;
        byte[] copy = data.clone();
        pixels[76799] = 42;
        rows[319][239] = 42;
        refs[69999] = "ok";
        return copy[1999999] == 42 && pixels[76799] == 42 &&
            rows[319][239] == 42 && "ok".equals(refs[69999]) ? 42 : -1;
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
