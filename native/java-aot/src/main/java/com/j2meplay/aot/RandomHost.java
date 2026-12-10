package com.j2meplay.aot;

import java.util.Random;

/** Explicit bridge for the Java random-number generator used by guest games. */
final class RandomHost {
    static final String OWNER = "java/util/Random";

    static final class Reference {
        private Random value;
    }

    static Object invoke(Reference receiver, String name, String descriptor, Object[] args) {
        String method = name + descriptor;
        switch (method) {
            case "<init>()V":
                receiver.value = new Random(); return null;
            case "<init>(J)V":
                receiver.value = new Random((Long) args[0]); return null;
        }
        Random random = receiver.value;
        if (random == null) throw new IllegalStateException("Uninitialized random generator");
        switch (method) {
            case "setSeed(J)V": random.setSeed((Long) args[0]); return null;
            case "nextInt()I": return random.nextInt();
            case "nextInt(I)I": return random.nextInt((Integer) args[0]);
            case "nextLong()J": return random.nextLong();
            case "nextBoolean()Z": return random.nextBoolean() ? 1 : 0;
            case "nextFloat()F": return random.nextFloat();
            case "nextDouble()D": return random.nextDouble();
            case "nextGaussian()D": return random.nextGaussian();
            case "nextBytes([B)V": random.nextBytes((byte[]) args[0]); return null;
            default: throw new NoSuchMethodError(OWNER + "." + method);
        }
    }
}
