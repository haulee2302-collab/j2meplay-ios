package com.j2meplay.aot;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** Explicit guest-to-host bindings. Never load arbitrary guest names as host classes. */
final class AtomicHost {
    static final String OWNER = "java/util/concurrent/atomic/AtomicReferenceArray";

    static final class Reference {
        private AtomicReferenceArray<Object> value;
    }

    static Object invoke(Reference receiver, String name, String descriptor, Object[] args) {
        String method = name + descriptor;
        switch (method) {
            case "<init>(I)V":
                receiver.value = new AtomicReferenceArray<>(GuestVm.checkedArrayLength((Integer) args[0], 8));
                return null;
            case "<init>([Ljava/lang/Object;)V":
                receiver.value = new AtomicReferenceArray<>(GuestVm.referenceValues(args[0]));
                return null;
        }
        AtomicReferenceArray<Object> array = receiver.value;
        if (array == null) throw new IllegalStateException("Uninitialized atomic array");
        switch (method) {
            case "length()I": return array.length();
            case "get(I)Ljava/lang/Object;": return array.get((Integer) args[0]);
            case "set(ILjava/lang/Object;)V":
                array.set((Integer) args[0], args[1]); return null;
            case "lazySet(ILjava/lang/Object;)V":
                array.lazySet((Integer) args[0], args[1]); return null;
            case "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;":
                return array.getAndSet((Integer) args[0], args[1]);
            case "compareAndSet(ILjava/lang/Object;Ljava/lang/Object;)Z":
            case "weakCompareAndSet(ILjava/lang/Object;Ljava/lang/Object;)Z":
                // A strong CAS is also a valid implementation of weak CAS.
                return array.compareAndSet((Integer) args[0], args[1], args[2]) ? 1 : 0;
            case "toString()Ljava/lang/String;": return array.toString();
            default: throw new NoSuchMethodError(OWNER + "." + method);
        }
    }
}
