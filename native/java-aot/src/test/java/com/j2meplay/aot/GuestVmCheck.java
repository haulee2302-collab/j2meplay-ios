package com.j2meplay.aot;

import java.io.File;
import java.util.Random;

public final class GuestVmCheck {
    public static void main(String[] args) throws Exception {
        checkImageAtlas();
        RuntimeHostCheck.run();
        File fixture = new File(args[0]);
        try (GuestVm first = new GuestVm(fixture); GuestVm second = new GuestVm(fixture)) {
            if (!"AtomicProbe".equals(first.entryClass())) throw new AssertionError("Manifest");
            Object result = first.invokeStatic(first.entryClass(), "run", "()I");
            if (!Integer.valueOf(42).equals(result)) throw new AssertionError("Atomic result: " + result);
            Object other = second.invokeStatic(second.entryClass(), "run", "()I");
            if (!result.equals(other)) throw new AssertionError("Second session");
            for (String method : new String[]{"loaderProbe", "streamProbe", "outputProbe", "classResolutionProbe", "hostBridgeProbe", "objectDispatchProbe", "compatibilityProbe"}) {
                checkNumber(first, method, "()I", 42);
                checkNumber(second, method, "()I", 42);
            }
            Object firstLoader = first.invokeStatic(first.entryClass(), "loaderIdentity", "()Ljava/lang/ClassLoader;");
            Object secondLoader = second.invokeStatic(second.entryClass(), "loaderIdentity", "()Ljava/lang/ClassLoader;");
            if (firstLoader == null || firstLoader == secondLoader) throw new AssertionError("Class loader isolation");
            checkNumber(first, "localeReaderProbe", "()I", 42);
            checkNumber(first, "numeric", "(JDIF)J", 228L, 9L, 3.5d, 3, 2.25f);
            checkNumber(first, "primitiveArrays", "(I)I", 60099, 200);
            checkNumber(first, "referenceArrays", "()I", 42);
            Random expectedRandom = new Random(123456789L);
            int firstRandom = expectedRandom.nextInt();
            checkNumber(first, "randomInt", "()I", firstRandom);
            checkNumber(first, "randomInt", "()I", expectedRandom.nextInt());
            checkNumber(second, "randomInt", "()I", firstRandom);
            checkNumber(first, "randomMethods", "(J)J", randomMethods(987654321L), 987654321L);
            checkFailure(first, "invalidRandomBound", "()I", IllegalArgumentException.class);
            checkFailure(first, "invalidStore", "()V", ArrayStoreException.class);
            checkFailure(first, "invalidCast", "()V", ClassCastException.class);
            checkFailure(first, "invalidBounds", "()V", ArrayIndexOutOfBoundsException.class);
            checkFailure(first, "invalidDimensions", "(I)V", NegativeArraySizeException.class, -1);
            checkFailure(first, "excessiveDimensions", "()V", GuestVm.VmLimit.class);
            checkFailure(first, "excessiveArray", "()V", GuestVm.VmLimit.class);
            checkNumber(first, "largeArrayProbe", "()I", 42);
            checkNumber(first, "largeStreamProbe", "()I", 42);
            checkFailure(first, "excessiveStream", "()V", GuestVm.VmLimit.class);
            checkNumber(first, "switches", "(I)I", 13, 0);
            checkNumber(first, "switches", "(I)I", 23, 1);
            checkNumber(first, "switches", "(I)I", 41, -200);
            checkNumber(first, "switches", "(I)I", 42, 1000);
            checkNumber(first, "switches", "(I)I", 43, 3);
            checkState(first, 42);
            checkState(first, 43);
            checkState(second, 42);
            first.startMidlet();
            checkPixel(first.render(false), 0x123456);
            if (first.render(false) != null) throw new AssertionError("Idle redraw");
            first.key(53, true);
            checkPixel(first.render(false), 0xabcdef);
            first.pointer("down", 1, 2);
            checkPixel(first.render(false), 0x010203);
            checkNumber(first, "serialProbe", "()I", 1);
            if (!first.hasSerialEvents()) throw new AssertionError("Missing serial callback");
            first.runSerialEvent();
            checkNumber(first, "serialValue", "()I", 42);
            first.invokeStatic(first.entryClass(), "showGameCanvas", "()V");
            checkPixel(first.render(false), 0x225588);
            first.key(53, true);
            first.key(53, false);
            checkNumber(first, "gameKeys", "()I", 256);
            checkNumber(first, "gameKeys", "()I", 0);
            first.pauseMidlet();
            first.startMidlet();
            first.destroyMidlet();
            if (!first.isDestroyed()) throw new AssertionError("Destroy");
            if (!Integer.valueOf(112).equals(first.invokeStatic(first.entryClass(), "lifecycle", "()I"))) {
                throw new AssertionError("Lifecycle");
            }
            second.startMidlet();
            checkPixel(second.render(false), 0x123456);
            if (!Integer.valueOf(1).equals(second.invokeStatic(second.entryClass(), "lifecycle", "()I"))) {
                throw new AssertionError("Lifecycle isolation");
            }
        }
        checkWorkers(fixture);
        System.out.println("PASS: JAR bytecode, numeric types, primitive and typed reference arrays, multidimensional arrays, array exceptions, large arrays, hidden repaint, switches, atomic array, Random, inheritance, isolated static fields, MIDlet lifecycle, Canvas pixels, input and asynchronous sessions");
    }

    private static void checkImageAtlas() throws Exception {
        java.awt.image.BufferedImage source = new java.awt.image.BufferedImage(14, 3123, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        source.setRGB(13, 3122, 0xff123456);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(source, "png", bytes);
        MidpImage image = MidpImage.decode(bytes.toByteArray());
        if (image.width != 14 || image.height != 3123 || image.pixels[image.pixels.length - 1] != 0xff123456)
            throw new AssertionError("Tall PNG atlas");
        MidpImage region = MidpImage.region(image, 13, 3122, 1, 1, 0);
        if (region.pixels[0] != 0xff123456) throw new AssertionError("Atlas region");
        try {
            new MidpImage(16384, 16384, false);
            throw new AssertionError("Image allocation limit");
        } catch (IllegalArgumentException expected) {}
    }
    private static long randomMethods(long seed) {
        Random r = new Random(seed);
        long result = r.nextInt(97);
        result = result * 31 + r.nextLong();
        result = result * 31 + (r.nextBoolean() ? 1 : 0);
        result = result * 31 + (int) (r.nextFloat() * 1000000);
        result = result * 31 + (long) (r.nextDouble() * 1000000);
        result = result * 31 + (long) (r.nextGaussian() * 1000000);
        result = result * 31 + (long) (r.nextGaussian() * 1000000);
        byte[] bytes = new byte[7];
        r.nextBytes(bytes);
        for (byte b : bytes) result = result * 31 + b;
        return result;
    }

    private static void checkFailure(GuestVm vm, String method, String descriptor,
                                     Class<? extends RuntimeException> expected, Object... args) throws Exception {
        try {
            vm.invokeStatic(vm.entryClass(), method, descriptor, args);
        } catch (RuntimeException failure) {
            if (expected.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError(method + " did not throw " + expected.getSimpleName());
    }

    private static void checkNumber(GuestVm vm, String method, String descriptor,
                                    Object expected, Object... args) throws Exception {
        Object result = vm.invokeStatic(vm.entryClass(), method, descriptor, args);
        if (!expected.equals(result))
            throw new AssertionError(method + " expected " + expected + ", got " + result);
    }

    private static void checkWorkers(File fixture) throws Exception {
        GuestSession first = new GuestSession(fixture, 240, 320);
        GuestSession second = new GuestSession(fixture, 240, 320);
        try {
            checkPixel(waitFrame(first), 0x123456);
            checkPixel(waitFrame(second), 0x123456);
            first.key(53, true);
            checkPixel(waitFrame(first), 0xabcdef);
            second.requestFrame(true);
            checkPixel(waitFrame(second), 0x123456);
            first.pollStatus(false, false);
            first.key(54, true);
            long deadline = System.nanoTime() + 5_000_000_000L;
            boolean advanced = false;
            while (System.nanoTime() < deadline) {
                byte[] hiddenFrame = first.takeFrame();
                if (hiddenFrame != null && (hiddenFrame[0] & 255) == 5 &&
                        (hiddenFrame[1] & 255) == 0 && (hiddenFrame[2] & 255) == 16) {
                    advanced = true;
                    break;
                }
                Thread.sleep(10);
            }
            if (!advanced) throw new AssertionError("Hidden Canvas stopped repainting: " + first.status());
            first.pollStatus(true, true);
            checkPixel(waitFrame(first), 0x100005);
        } finally {
            first.stop();
            second.stop();
        }
    }

    private static byte[] waitFrame(GuestSession session) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (session.status().startsWith("error:")) throw new AssertionError(session.status());
            session.requestFrame(false);
            byte[] frame = session.takeFrame();
            if (frame != null) return frame;
            Thread.sleep(5);
        }
        throw new AssertionError("Guest worker frame timeout: " + session.status());
    }

    private static void checkPixel(byte[] frame, int rgb) {
        if (frame == null || frame.length != 240 * 320 * 4) throw new AssertionError("Frame size");
        int pixel = (frame[0] & 255) | ((frame[1] & 255) << 8) | ((frame[2] & 255) << 16);
        if (pixel != rgb || (frame[3] & 255) != 255) throw new AssertionError("Frame pixel: " + pixel);
    }

    private static void checkState(GuestVm vm, int expected) throws Exception {
        Object value = vm.invokeStatic(vm.entryClass(), "state", "()I");
        if (!Integer.valueOf(expected).equals(value)) throw new AssertionError("Guest state: " + value);
    }
}
