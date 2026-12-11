package com.j2meplay.aot;

import java.io.*;
import java.util.*;

/** Restricted Java library bindings for interpreted classes. */
final class CoreHost {
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList(
            "java/lang/Object", "java/lang/Class", "java/lang/ClassLoader", "java/lang/System",
            "java/lang/String", "java/lang/StringBuilder", "java/lang/StringBuffer", "java/lang/CharSequence",
            "java/lang/Math", "java/lang/Integer", "java/lang/Long", "java/lang/Boolean",
            "java/lang/Byte", "java/lang/Short", "java/lang/Character", "java/lang/Float",
            "java/lang/Double", "java/lang/Number", "java/lang/Throwable",
            "java/lang/Exception", "java/lang/RuntimeException", "java/lang/Error",
            "java/lang/NullPointerException", "java/lang/IllegalArgumentException",
            "java/lang/IllegalStateException", "java/lang/ArithmeticException",
            "java/lang/IndexOutOfBoundsException", "java/lang/ArrayIndexOutOfBoundsException",
            "java/lang/StringIndexOutOfBoundsException", "java/lang/NumberFormatException",
            "java/lang/ClassCastException", "java/lang/ClassNotFoundException", "java/lang/NegativeArraySizeException",
            "java/lang/ArrayStoreException", "java/lang/InterruptedException",
            "java/lang/IllegalMonitorStateException", "java/lang/IllegalThreadStateException",
            "java/lang/Thread", "java/lang/Runnable", "java/lang/ThreadLocal",
            "java/io/IOException", "java/io/EOFException", "java/io/UnsupportedEncodingException",
            "java/util/Vector", "java/util/Hashtable", "java/util/HashMap", "java/util/LinkedHashMap", "java/util/Map$Entry",
            "java/util/ArrayList", "java/util/HashSet", "java/util/LinkedHashSet", "java/util/Arrays", "java/util/List", "java/util/Collection",
            "java/util/Iterator", "java/util/Map", "java/util/Set", "java/lang/Iterable",
            "java/util/Enumeration", "java/util/NoSuchElementException", "java/util/Locale",
            "java/io/InputStream", "java/io/OutputStream", "java/io/ByteArrayInputStream",
            "java/io/Reader", "java/io/InputStreamReader", "java/io/BufferedReader",
            "java/io/ByteArrayOutputStream", "java/io/DataInputStream", "java/io/DataOutputStream",
            "java/io/PrintStream", "java/io/DataInput", "java/io/DataOutput"));

    static final class Ref {
        final String owner;
        Object value;
        Ref(String owner) { this.owner = owner; }
        Ref(String owner, Object value) { this.owner = owner; this.value = value; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Ref)) return false;
            Ref ref = (Ref) other;
            return owner.equals(ref.owner) && (value instanceof String || value instanceof Number) &&
                    value.equals(ref.value);
        }
        @Override public int hashCode() {
            return value instanceof String || value instanceof Number ? value.hashCode() : System.identityHashCode(this);
        }
    }

    private static final class LimitedByteArrayOutputStream extends ByteArrayOutputStream {
        LimitedByteArrayOutputStream(int capacity) {
            super(capacity < 0 ? capacity : GuestVm.checkedArrayLength(capacity, 1));
        }
        private void checkGrowth(int additional) {
            if ((long) count + additional > GuestVm.MAX_ARRAY_BYTES)
                throw new GuestVm.VmLimit("Guest byte stream limit exceeded: maxBytes=" + GuestVm.MAX_ARRAY_BYTES);
        }
        @Override public synchronized void write(int value) {
            checkGrowth(1);
            super.write(value);
        }
        @Override public synchronized void write(byte[] bytes, int offset, int length) {
            if (offset < 0 || length < 0 || offset > bytes.length - length)
                throw new IndexOutOfBoundsException();
            checkGrowth(length);
            super.write(bytes, offset, length);
        }
    }

    static final class ClassRef {
        final String name;
        ClassRef(String name) { this.name = name; }
    }

    static boolean supports(String name) { return TYPES.contains(name) || RmsHost.supports(name) || UtilityHost.supports(name) || LcduiHost.supports(name) || NetworkHost.supports(name); }

    static boolean catchable(Throwable t) {
        return !(t instanceof GuestVm.VmLimit) &&
                (t instanceof IOException || t instanceof NullPointerException ||
                 t instanceof ArithmeticException || t instanceof IndexOutOfBoundsException ||
                 t instanceof IllegalArgumentException || t instanceof IllegalStateException || t instanceof ClassCastException ||
                 t instanceof InterruptedException || t instanceof IllegalMonitorStateException ||
                 t instanceof IllegalThreadStateException ||
                 t instanceof ArrayStoreException || t instanceof NegativeArraySizeException ||
                 t instanceof NoSuchElementException);
    }

    static boolean throwable(String name) {
        return name.equals("java/lang/Throwable") || name.equals("java/lang/Error") ||
                name.equals("java/lang/Exception") || (supports(name) && name.endsWith("Exception"));
    }

    static boolean assignable(String source, String target) {
        if (source.equals(target) || target.equals("java/lang/Object")) return true;
        if (LcduiHost.supports(source)) return LcduiHost.assignable(source, target);
        if (NetworkHost.supports(source)) return NetworkHost.assignable(source, target);
        if (source.equals("java/lang/Thread")) return target.equals("java/lang/Runnable");
        if (source.equals("java/util/ArrayList") || source.equals("java/util/Vector") ||
                source.equals("java/util/List")) {
            if (target.equals("java/util/List") || target.equals("java/util/Collection") ||
                    target.equals("java/lang/Iterable")) return true;
        }
        if (source.equals("java/util/HashSet") || source.equals("java/util/LinkedHashSet") || source.equals("java/util/Set"))
            return target.equals("java/util/Set") || target.equals("java/util/Collection") || target.equals("java/lang/Iterable");
        if (source.equals("java/util/LinkedHashMap") && target.equals("java/util/HashMap")) return true;
        if (source.equals("java/util/HashMap") || source.equals("java/util/LinkedHashMap") || source.equals("java/util/Hashtable"))
            return target.equals("java/util/Map");
        if (throwable(source)) {
            if (target.equals("java/lang/Throwable")) return true;
            if (source.endsWith("Exception") && target.equals("java/lang/Exception")) return true;
            if (source.startsWith(RmsHost.PREFIX))
                return target.equals(RmsHost.PREFIX + "RecordStoreException");
            if (source.startsWith("java/io/")) return target.equals("java/io/IOException");
            if (source.endsWith("Exception") && !source.equals("java/lang/Exception") &&
                    !source.equals("java/lang/InterruptedException") && !source.equals("java/lang/ClassNotFoundException"))
                return target.equals("java/lang/RuntimeException") ||
                    (source.equals("java/lang/NumberFormatException") && target.equals("java/lang/IllegalArgumentException")) ||
                    (source.endsWith("IndexOutOfBoundsException") && target.equals("java/lang/IndexOutOfBoundsException"));
        }
        if (target.equals("java/io/Reader") && (source.equals("java/io/InputStreamReader") || source.equals("java/io/BufferedReader"))) return true;
        if (source.endsWith("InputStream") && target.equals("java/io/InputStream")) return true;
        if (source.endsWith("OutputStream") && target.equals("java/io/OutputStream")) return true;
        if (source.equals("java/io/DataInputStream") && target.equals("java/io/DataInput")) return true;
        if (source.equals("java/io/DataOutputStream") && target.equals("java/io/DataOutput")) return true;
        if (source.equals("java/lang/StringBuilder") || source.equals("java/lang/StringBuffer"))
            return target.equals("java/lang/CharSequence");
        if (source.equals("java/lang/Integer") || source.equals("java/lang/Long") ||
                source.equals("java/lang/Byte") || source.equals("java/lang/Short") ||
                source.equals("java/lang/Float") || source.equals("java/lang/Double"))
            return target.equals("java/lang/Number") || target.equals("java/lang/Comparable");
        return false;
    }

    static Object value(Object o) { return o instanceof Ref ? ((Ref) o).value : o; }
    static String string(Object o) { return (String) value(o); }
    private static int i(Object o) { return ((Number) o).intValue(); }
    private static int b(boolean v) { return v ? 1 : 0; }

    static Object field(String owner, String name, String desc) {
        if (UtilityHost.supports(owner)) return UtilityHost.field(owner, name, desc);
        if (LcduiHost.supports(owner)) return LcduiHost.field(owner, name);
        if (NetworkHost.supports(owner)) return NetworkHost.field(owner, name);
        if (owner.equals("java/lang/Integer") && name.equals("MAX_VALUE")) return Integer.MAX_VALUE;
        if (owner.equals("java/lang/Integer") && name.equals("MIN_VALUE")) return Integer.MIN_VALUE;
        if (owner.equals("java/lang/Long") && name.equals("MAX_VALUE")) return Long.MAX_VALUE;
        if (owner.equals("java/lang/Long") && name.equals("MIN_VALUE")) return Long.MIN_VALUE;
        if (owner.equals("java/util/Locale") && name.equals("ROOT") && desc.equals("Ljava/util/Locale;"))
            return Locale.ROOT;
        if (owner.equals("java/lang/Math") && name.equals("PI")) return Math.PI;
        if (owner.equals("java/lang/Math") && name.equals("E")) return Math.E;
        throw new NoSuchFieldError(owner + "." + name + desc);
    }

    static Object invoke(String owner, String key, Object receiver, Object[] a) throws IOException {
        if (HostBridge.supports(owner, key)) return HostBridge.invoke(owner, key, receiver, a);
        Object v = value(receiver);
        if (owner.equals("java/lang/String")) return strings(key, receiver, a);
        if (owner.equals("java/lang/StringBuilder") || owner.equals("java/lang/StringBuffer"))
            return builder(owner, key, receiver, a);
        if (owner.equals("java/lang/Math")) return math(key, a);
        if (owner.equals("java/lang/Integer") || owner.equals("java/lang/Long") ||
                owner.equals("java/lang/Byte") || owner.equals("java/lang/Short") ||
                owner.equals("java/lang/Float") || owner.equals("java/lang/Double") ||
                owner.equals("java/lang/Number")) return numbers(owner, key, receiver, a);
        if (throwable(owner)) {
            if (key.equals("<init>()V") || key.equals("<init>(Ljava/lang/String;)V")) {
                ((Ref) receiver).value = a.length == 0 ? null : string(a[0]); return null;
            }
            if (key.equals("getMessage()Ljava/lang/String;"))
                return receiver instanceof Throwable ? ((Throwable) receiver).getMessage() : v;
            if (key.equals("toString()Ljava/lang/String;")) return owner.replace('/', '.') + ": " + v;
            if (key.equals("printStackTrace()V")) return null; // no host-global logging
        }
        if (owner.equals("java/util/Locale")) {
            switch (key) {
                case "getDefault()Ljava/util/Locale;": return Locale.getDefault();
                case "equals(Ljava/lang/Object;)Z": return b(v.equals(value(a[0])));
                case "hashCode()I": return v.hashCode();
                case "toString()Ljava/lang/String;": return v.toString();
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        if (owner.startsWith("java/util/") || owner.equals("java/lang/Iterable"))
            return collections(owner, key, receiver, a);
        if (owner.startsWith("java/io/")) return streams(owner, key, receiver, a);
        if (owner.equals("java/lang/Object")) {
            switch (key) {
                case "<init>()V": return null;
                case "equals(Ljava/lang/Object;)Z": return b(receiver == a[0]);
                case "hashCode()I": return System.identityHashCode(receiver);
                case "toString()Ljava/lang/String;": return "Object@" + Integer.toHexString(System.identityHashCode(receiver));
            }
        }
        throw new NoSuchMethodError(owner + "." + key);
    }

    private static Object strings(String key, Object receiver, Object[] a) throws IOException {
        if (key.startsWith("<init>")) {
            String result;
            switch (key) {
                case "<init>()V": result = ""; break;
                case "<init>(Ljava/lang/String;)V": result = string(a[0]); break;
                case "<init>([B)V": result = new String((byte[]) a[0], "UTF-8"); break;
                case "<init>([BII)V": result = new String((byte[]) a[0], i(a[1]), i(a[2]), "UTF-8"); break;
                case "<init>([BLjava/lang/String;)V": result = new String((byte[]) a[0], string(a[1])); break;
                case "<init>([BIILjava/lang/String;)V": result = new String((byte[]) a[0], i(a[1]), i(a[2]), string(a[3])); break;
                case "<init>([C)V": result = new String((char[]) a[0]); break;
                case "<init>([CII)V": result = new String((char[]) a[0], i(a[1]), i(a[2])); break;
                case "<init>(Ljava/lang/StringBuffer;)V": result = value(a[0]).toString(); break;
                default: throw new NoSuchMethodError("String." + key);
            }
            ((Ref) receiver).value = result;
            return null;
        }
        if (key.startsWith("valueOf(")) {
            switch (key) {
                case "valueOf(C)Ljava/lang/String;": return String.valueOf((char) i(a[0]));
                case "valueOf(Z)Ljava/lang/String;": return String.valueOf(i(a[0]) != 0);
                case "valueOf([C)Ljava/lang/String;": return new String((char[]) a[0]);
                case "valueOf([CII)Ljava/lang/String;": return new String((char[]) a[0], i(a[1]), i(a[2]));
                default: return String.valueOf(value(a[0]));
            }
        }
        String s = string(receiver);
        switch (key) {
            case "length()I": return s.length();
            case "charAt(I)C": return (int) s.charAt(i(a[0]));
            case "equals(Ljava/lang/Object;)Z": return b(s.equals(value(a[0])));
            case "equalsIgnoreCase(Ljava/lang/String;)Z": return b(s.equalsIgnoreCase(string(a[0])));
            case "compareTo(Ljava/lang/String;)I": return s.compareTo(string(a[0]));
            case "hashCode()I": return s.hashCode();
            case "toString()Ljava/lang/String;": return receiver;
            case "substring(I)Ljava/lang/String;": return s.substring(i(a[0]));
            case "substring(II)Ljava/lang/String;": return s.substring(i(a[0]), i(a[1]));
            case "concat(Ljava/lang/String;)Ljava/lang/String;": return s.concat(string(a[0]));
            case "trim()Ljava/lang/String;": return s.trim();
            case "toLowerCase()Ljava/lang/String;": return s.toLowerCase(Locale.ROOT);
            case "toLowerCase(Ljava/util/Locale;)Ljava/lang/String;": return s.toLowerCase((Locale) value(a[0]));
            case "toUpperCase()Ljava/lang/String;": return s.toUpperCase(Locale.ROOT);
            case "toUpperCase(Ljava/util/Locale;)Ljava/lang/String;": return s.toUpperCase((Locale) value(a[0]));
            case "startsWith(Ljava/lang/String;)Z": return b(s.startsWith(string(a[0])));
            case "startsWith(Ljava/lang/String;I)Z": return b(s.startsWith(string(a[0]), i(a[1])));
            case "endsWith(Ljava/lang/String;)Z": return b(s.endsWith(string(a[0])));
            case "indexOf(I)I": return s.indexOf(i(a[0]));
            case "indexOf(II)I": return s.indexOf(i(a[0]), i(a[1]));
            case "indexOf(Ljava/lang/String;)I": return s.indexOf(string(a[0]));
            case "indexOf(Ljava/lang/String;I)I": return s.indexOf(string(a[0]), i(a[1]));
            case "lastIndexOf(I)I": return s.lastIndexOf(i(a[0]));
            case "lastIndexOf(II)I": return s.lastIndexOf(i(a[0]), i(a[1]));
            case "lastIndexOf(Ljava/lang/String;)I": return s.lastIndexOf(string(a[0]));
            case "replace(CC)Ljava/lang/String;": return s.replace((char) i(a[0]), (char) i(a[1]));
            case "toCharArray()[C": return s.toCharArray();
            case "getBytes()[B": return s.getBytes("UTF-8");
            case "getBytes(Ljava/lang/String;)[B": return s.getBytes(string(a[0]));
            case "getChars(II[CI)V": s.getChars(i(a[0]), i(a[1]), (char[]) a[2], i(a[3])); return null;
            case "isEmpty()Z": return b(s.isEmpty());
            default: throw new NoSuchMethodError("String." + key);
        }
    }

    private static Object builder(String owner, String key, Object receiver, Object[] a) {
        Ref ref = (Ref) receiver;
        if (key.startsWith("<init>")) {
            switch (key) {
                case "<init>()V": ref.value = new StringBuilder(); return null;
                case "<init>(I)V": ref.value = new StringBuilder(GuestVm.arrayLength(i(a[0]))); return null;
                case "<init>(Ljava/lang/String;)V": ref.value = new StringBuilder(string(a[0])); return null;
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        StringBuilder s = (StringBuilder) ref.value;
        if (key.startsWith("append(")) {
            switch (key.substring(7, key.indexOf(')'))) {
                case "C": s.append((char) i(a[0])); break;
                case "Z": s.append(i(a[0]) != 0); break;
                case "[C": s.append((char[]) a[0]); break;
                case "[CII": s.append((char[]) a[0], i(a[1]), i(a[2])); break;
                default: s.append(value(a[0]));
            }
            GuestVm.arrayLength(s.length());
            return receiver;
        }
        switch (key) {
            case "toString()Ljava/lang/String;": return s.toString();
            case "length()I": return s.length();
            case "charAt(I)C": return (int) s.charAt(i(a[0]));
            case "setLength(I)V": s.setLength(GuestVm.arrayLength(i(a[0]))); return null;
            case "setCharAt(IC)V": s.setCharAt(i(a[0]), (char) i(a[1])); return null;
            case "substring(I)Ljava/lang/String;": return s.substring(i(a[0]));
            case "substring(II)Ljava/lang/String;": return s.substring(i(a[0]), i(a[1]));
            default: throw new NoSuchMethodError(owner + "." + key);
        }
    }

    private static Object math(String key, Object[] a) {
        switch (key) {
            case "abs(I)I": return Math.abs(i(a[0]));
            case "abs(J)J": return Math.abs((Long) a[0]);
            case "abs(F)F": return Math.abs((Float) a[0]);
            case "abs(D)D": return Math.abs((Double) a[0]);
            case "min(II)I": return Math.min(i(a[0]), i(a[1]));
            case "max(II)I": return Math.max(i(a[0]), i(a[1]));
            case "min(JJ)J": return Math.min((Long) a[0], (Long) a[1]);
            case "max(JJ)J": return Math.max((Long) a[0], (Long) a[1]);
            case "min(FF)F": return Math.min((Float) a[0], (Float) a[1]);
            case "max(FF)F": return Math.max((Float) a[0], (Float) a[1]);
            case "min(DD)D": return Math.min((Double) a[0], (Double) a[1]);
            case "max(DD)D": return Math.max((Double) a[0], (Double) a[1]);
            case "random()D": return Math.random();
            case "sqrt(D)D": return Math.sqrt((Double) a[0]);
            case "sin(D)D": return Math.sin((Double) a[0]);
            case "cos(D)D": return Math.cos((Double) a[0]);
            case "tan(D)D": return Math.tan((Double) a[0]);
            case "toRadians(D)D": return Math.toRadians((Double) a[0]);
            case "toDegrees(D)D": return Math.toDegrees((Double) a[0]);
            case "floor(D)D": return Math.floor((Double) a[0]);
            case "ceil(D)D": return Math.ceil((Double) a[0]);
            case "round(F)I": return Math.round((Float) a[0]);
            case "round(D)J": return Math.round((Double) a[0]);
            case "pow(DD)D": return Math.pow((Double) a[0], (Double) a[1]);
            default: throw new NoSuchMethodError("Math." + key);
        }
    }

    private static Object numbers(String owner, String key, Object receiver, Object[] a) {
        if (key.startsWith("<init>") || key.startsWith("valueOf(")) {
            Number n;
            Object x = value(a[0]);
            if (owner.equals("java/lang/Long")) n = x instanceof String ? Long.valueOf((String) x) : Long.valueOf(((Number) x).longValue());
            else if (owner.equals("java/lang/Float")) n = x instanceof String ? Float.valueOf((String) x) : Float.valueOf(((Number) x).floatValue());
            else if (owner.equals("java/lang/Double")) n = x instanceof String ? Double.valueOf((String) x) : Double.valueOf(((Number) x).doubleValue());
            else if (owner.equals("java/lang/Byte")) n = x instanceof String ? Byte.valueOf((String) x) : Byte.valueOf(((Number) x).byteValue());
            else if (owner.equals("java/lang/Short")) n = x instanceof String ? Short.valueOf((String) x) : Short.valueOf(((Number) x).shortValue());
            else n = x instanceof String ? Integer.valueOf((String) x) : Integer.valueOf(i(x));
            if (receiver == null) return new Ref(owner, n);
            ((Ref) receiver).value = n;
            return null;
        }
        switch (key) {
            case "parseInt(Ljava/lang/String;)I": return Integer.parseInt(string(a[0]));
            case "parseInt(Ljava/lang/String;I)I": return Integer.parseInt(string(a[0]), i(a[1]));
            case "parseLong(Ljava/lang/String;)J": return Long.parseLong(string(a[0]));
            case "parseLong(Ljava/lang/String;I)J": return Long.parseLong(string(a[0]), i(a[1]));
            case "parseByte(Ljava/lang/String;)B": return (int) Byte.parseByte(string(a[0]));
            case "parseShort(Ljava/lang/String;)S": return (int) Short.parseShort(string(a[0]));
            case "parseFloat(Ljava/lang/String;)F": return Float.parseFloat(string(a[0]));
            case "parseDouble(Ljava/lang/String;)D": return Double.parseDouble(string(a[0]));
            case "toHexString(I)Ljava/lang/String;": return Integer.toHexString(i(a[0]));
            case "toHexString(J)Ljava/lang/String;": return Long.toHexString((Long) a[0]);
            case "toString(I)Ljava/lang/String;": return Integer.toString(i(a[0]));
            case "toString(J)Ljava/lang/String;": return Long.toString((Long) a[0]);
            case "toString(II)Ljava/lang/String;": return Integer.toString(i(a[0]), i(a[1]));
        }
        Number n = (Number) value(receiver);
        switch (key) {
            case "intValue()I": return n.intValue();
            case "longValue()J": return n.longValue();
            case "byteValue()B": return (int) n.byteValue();
            case "shortValue()S": return (int) n.shortValue();
            case "floatValue()F": return n.floatValue();
            case "doubleValue()D": return n.doubleValue();
            case "toString()Ljava/lang/String;": return n.toString();
            case "hashCode()I": return n.hashCode();
            case "equals(Ljava/lang/Object;)Z": return b(n.equals(value(a[0])));
            default: throw new NoSuchMethodError(owner + "." + key);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object collections(String owner, String key, Object receiver, Object[] a) {
        Ref ref = (Ref) receiver;
        if (key.startsWith("<init>")) {
            int capacity = a.length == 0 ? 10 : GuestVm.arrayLength(i(a[0]));
            if (owner.equals("java/util/Vector")) ref.value = new Vector<Object>(capacity);
            else if (owner.equals("java/util/ArrayList")) ref.value = new ArrayList<Object>(capacity);
            else if (owner.equals("java/util/Hashtable")) ref.value = new Hashtable<Object, Object>(capacity);
            else if (owner.equals("java/util/HashMap")) ref.value = new HashMap<Object, Object>(capacity);
            else if (owner.equals("java/util/LinkedHashMap")) ref.value = new LinkedHashMap<Object, Object>(capacity);
            else if (owner.equals("java/util/HashSet")) ref.value = new HashSet<Object>(capacity);
            else if (owner.equals("java/util/LinkedHashSet")) ref.value = new LinkedHashSet<Object>(capacity);
            else throw new NoSuchMethodError(owner + "." + key);
            return null;
        }
        if (ref.value instanceof Vector) {
            Vector<Object> v = (Vector<Object>) ref.value;
            switch (key) {
                case "size()I": return v.size();
                case "isEmpty()Z": return b(v.isEmpty());
                case "elementAt(I)Ljava/lang/Object;": return v.elementAt(i(a[0]));
                case "firstElement()Ljava/lang/Object;": return v.firstElement();
                case "lastElement()Ljava/lang/Object;": return v.lastElement();
                case "addElement(Ljava/lang/Object;)V": GuestVm.arrayLength(v.size()+1); v.addElement(a[0]); return null;
                case "insertElementAt(Ljava/lang/Object;I)V": GuestVm.arrayLength(v.size()+1); v.insertElementAt(a[0], i(a[1])); return null;
                case "setElementAt(Ljava/lang/Object;I)V": v.setElementAt(a[0], i(a[1])); return null;
                case "removeElementAt(I)V": v.removeElementAt(i(a[0])); return null;
                case "removeElement(Ljava/lang/Object;)Z": return b(v.removeElement(a[0]));
                case "removeAllElements()V": v.removeAllElements(); return null;
                case "contains(Ljava/lang/Object;)Z": return b(v.contains(a[0]));
                case "indexOf(Ljava/lang/Object;)I": return v.indexOf(a[0]);
                case "elements()Ljava/util/Enumeration;": return new Ref("java/util/Enumeration", v.elements());
                case "copyInto([Ljava/lang/Object;)V": v.copyInto(GuestVm.referenceValues(a[0])); return null;
            }
        }
        if (ref.value instanceof List) {
            List<Object> list = (List<Object>)ref.value;
            switch (key) {
                case "size()I": return list.size();
                case "isEmpty()Z": return b(list.isEmpty());
                case "get(I)Ljava/lang/Object;": return list.get(i(a[0]));
                case "set(ILjava/lang/Object;)Ljava/lang/Object;": return list.set(i(a[0]),a[1]);
                case "add(Ljava/lang/Object;)Z":
                    GuestVm.arrayLength(list.size()+1); return b(list.add(a[0]));
                case "add(ILjava/lang/Object;)V":
                    GuestVm.arrayLength(list.size()+1); list.add(i(a[0]),a[1]); return null;
                case "remove(I)Ljava/lang/Object;": return list.remove(i(a[0]));
                case "remove(Ljava/lang/Object;)Z": return b(list.remove(a[0]));
                case "contains(Ljava/lang/Object;)Z": return b(list.contains(a[0]));
                case "indexOf(Ljava/lang/Object;)I": return list.indexOf(a[0]);
                case "lastIndexOf(Ljava/lang/Object;)I": return list.lastIndexOf(a[0]);
                case "clear()V": list.clear(); return null;
                case "iterator()Ljava/util/Iterator;": return new Ref("java/util/Iterator",list.iterator());
                case "toArray()[Ljava/lang/Object;": return list.toArray();
            }
        } else if (ref.value instanceof Map) {
            Map<Object,Object> m = (Map<Object,Object>) ref.value;
            switch (key) {
                case "size()I": return m.size();
                case "isEmpty()Z": return b(m.isEmpty());
                case "get(Ljava/lang/Object;)Ljava/lang/Object;": return m.get(a[0]);
                case "put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;":
                    if (!m.containsKey(a[0])) GuestVm.arrayLength(m.size()+1);
                    return m.put(a[0], a[1]);
                case "remove(Ljava/lang/Object;)Ljava/lang/Object;": return m.remove(a[0]);
                case "containsKey(Ljava/lang/Object;)Z": return b(m.containsKey(a[0]));
                case "keySet()Ljava/util/Set;": return new Ref("java/util/Set",m.keySet());
                case "values()Ljava/util/Collection;": return new Ref("java/util/Collection",m.values());
                case "entrySet()Ljava/util/Set;": return new Ref("java/util/Set",m.entrySet());
                case "contains(Ljava/lang/Object;)Z": case "containsValue(Ljava/lang/Object;)Z": return b(m.containsValue(a[0]));
                case "clear()V": m.clear(); return null;
                case "keys()Ljava/util/Enumeration;": return new Ref("java/util/Enumeration", Collections.enumeration(m.keySet()));
                case "elements()Ljava/util/Enumeration;": return new Ref("java/util/Enumeration", Collections.enumeration(m.values()));
            }
        } else if (ref.value instanceof Collection) {
            Collection<Object> c = (Collection<Object>)ref.value;
            switch (key) {
                case "size()I": return c.size();
                case "isEmpty()Z": return b(c.isEmpty());
                case "add(Ljava/lang/Object;)Z": GuestVm.arrayLength(c.size()+1); return b(c.add(a[0]));
                case "remove(Ljava/lang/Object;)Z": return b(c.remove(a[0]));
                case "contains(Ljava/lang/Object;)Z": return b(c.contains(a[0]));
                case "clear()V": c.clear(); return null;
                case "iterator()Ljava/util/Iterator;": return new Ref("java/util/Iterator",c.iterator());
                case "toArray()[Ljava/lang/Object;": return c.toArray();
            }
        } else if (ref.value instanceof Map.Entry) {
            Map.Entry<Object,Object> e = (Map.Entry<Object,Object>)ref.value;
            switch (key) {
                case "getKey()Ljava/lang/Object;": return e.getKey();
                case "getValue()Ljava/lang/Object;": return e.getValue();
                case "setValue(Ljava/lang/Object;)Ljava/lang/Object;": return e.setValue(a[0]);
            }
        } else if (ref.value instanceof Iterator) {
            Iterator<?> iter = (Iterator<?>)ref.value;
            if (key.equals("hasNext()Z")) return b(iter.hasNext());
            if (key.equals("next()Ljava/lang/Object;")) { Object next = iter.next(); return next instanceof Map.Entry ? new Ref("java/util/Map$Entry",next) : next; }
            if (key.equals("remove()V")) { iter.remove(); return null; }
        } else if (ref.value instanceof Enumeration) {
            Enumeration<?> e = (Enumeration<?>) ref.value;
            if (key.equals("hasMoreElements()Z")) return b(e.hasMoreElements());
            if (key.equals("nextElement()Ljava/lang/Object;")) return e.nextElement();
        }
        throw new NoSuchMethodError(owner + "." + key);
    }

    private static Object streams(String owner, String key, Object receiver, Object[] a) throws IOException {
        switch (owner + "." + key) {
            case "java/io/InputStreamReader.<init>(Ljava/io/InputStream;)V":
                ((Ref) receiver).value = new InputStreamReader((InputStream) value(a[0])); return null;
            case "java/io/InputStreamReader.<init>(Ljava/io/InputStream;Ljava/lang/String;)V":
                ((Ref) receiver).value = new InputStreamReader((InputStream) value(a[0]), string(a[1])); return null;
            case "java/io/BufferedReader.<init>(Ljava/io/Reader;)V":
                ((Ref) receiver).value = new BufferedReader((Reader) value(a[0])); return null;
            case "java/io/BufferedReader.<init>(Ljava/io/Reader;I)V":
                ((Ref) receiver).value = new BufferedReader((Reader) value(a[0]), i(a[1])); return null;
            case "java/io/BufferedReader.readLine()Ljava/lang/String;":
                return ((BufferedReader) value(receiver)).readLine();
            case "java/io/Reader.close()V": case "java/io/BufferedReader.close()V":
            case "java/io/InputStreamReader.close()V":
                ((Reader) value(receiver)).close(); return null;
        }

        Ref ref = (Ref) receiver;
        if (key.startsWith("<init>")) {
            switch (owner + "." + key) {
                case "java/io/OutputStream.<init>()V": case "java/io/InputStream.<init>()V": return null;
                case "java/io/ByteArrayInputStream.<init>([B)V": ref.value = new ByteArrayInputStream((byte[]) a[0]); return null;
                case "java/io/ByteArrayInputStream.<init>([BII)V": ref.value = new ByteArrayInputStream((byte[]) a[0], i(a[1]), i(a[2])); return null;
                case "java/io/ByteArrayOutputStream.<init>()V": ref.value = new LimitedByteArrayOutputStream(32); return null;
                case "java/io/ByteArrayOutputStream.<init>(I)V": ref.value = new LimitedByteArrayOutputStream(i(a[0])); return null;
                case "java/io/DataInputStream.<init>(Ljava/io/InputStream;)V": ref.value = new DataInputStream((InputStream) value(a[0])); return null;
                case "java/io/DataOutputStream.<init>(Ljava/io/OutputStream;)V": ref.value = new DataOutputStream((OutputStream) value(a[0])); return null;
                case "java/io/PrintStream.<init>(Ljava/io/OutputStream;)V": ref.value = new PrintStream((OutputStream) value(a[0])); return null;
            }
        }
        Object stream = ref.value;
        if (stream instanceof PrintStream) {
            PrintStream out = (PrintStream) stream;
            if (key.equals("println()V")) { out.println(); return null; }
            if (key.startsWith("print(") || key.startsWith("println(")) {
                String s = key.contains("(C)") ? String.valueOf((char) i(a[0])) :
                        key.contains("(Z)") ? String.valueOf(i(a[0]) != 0) : String.valueOf(value(a[0]));
                if (key.startsWith("println")) out.println(s); else out.print(s);
                return null;
            }
            if (key.equals("checkError()Z")) return b(out.checkError());
        }
        if (stream instanceof DataInputStream) {
            DataInputStream d = (DataInputStream) stream;
            switch (key) {
                case "readBoolean()Z": return b(d.readBoolean());
                case "readByte()B": return (int) d.readByte();
                case "readUnsignedByte()I": return d.readUnsignedByte();
                case "readShort()S": return (int) d.readShort();
                case "readUnsignedShort()I": return d.readUnsignedShort();
                case "readChar()C": return (int) d.readChar();
                case "readInt()I": return d.readInt();
                case "readLong()J": return d.readLong();
                case "readFloat()F": return d.readFloat();
                case "readDouble()D": return d.readDouble();
                case "readUTF()Ljava/lang/String;": return d.readUTF();
                case "readFully([B)V": d.readFully((byte[]) a[0]); return null;
                case "readFully([BII)V": d.readFully((byte[]) a[0], i(a[1]), i(a[2])); return null;
                case "skipBytes(I)I": return d.skipBytes(i(a[0]));
            }
        }
        if (stream instanceof InputStream) {
            InputStream in = (InputStream) stream;
            switch (key) {
                case "read()I": return in.read();
                case "read([B)I": return in.read((byte[]) a[0]);
                case "read([BII)I": return in.read((byte[]) a[0], i(a[1]), i(a[2]));
                case "available()I": return in.available();
                case "skip(J)J": return in.skip((Long) a[0]);
                case "close()V": in.close(); return null;
                case "mark(I)V": in.mark(i(a[0])); return null;
                case "reset()V": in.reset(); return null;
                case "markSupported()Z": return b(in.markSupported());
            }
        }
        if (stream instanceof DataOutputStream) {
            DataOutputStream d = (DataOutputStream) stream;
            switch (key) {
                case "writeBoolean(Z)V": d.writeBoolean(i(a[0]) != 0); return null;
                case "writeByte(I)V": d.writeByte(i(a[0])); return null;
                case "writeShort(I)V": d.writeShort(i(a[0])); return null;
                case "writeChar(I)V": d.writeChar(i(a[0])); return null;
                case "writeInt(I)V": d.writeInt(i(a[0])); return null;
                case "writeLong(J)V": d.writeLong((Long) a[0]); return null;
                case "writeFloat(F)V": d.writeFloat((Float) a[0]); return null;
                case "writeDouble(D)V": d.writeDouble((Double) a[0]); return null;
                case "writeUTF(Ljava/lang/String;)V": d.writeUTF(string(a[0])); return null;
                case "size()I": return d.size();
            }
        }
        if (stream instanceof ByteArrayOutputStream) {
            ByteArrayOutputStream out = (ByteArrayOutputStream) stream;
            switch (key) {
                case "toByteArray()[B": return out.toByteArray();
                case "size()I": return out.size();
                case "reset()V": out.reset(); return null;
            }
        }
        if (stream instanceof OutputStream) {
            OutputStream out = (OutputStream) stream;
            switch (key) {
                case "write(I)V": out.write(i(a[0])); return null;
                case "write([B)V": out.write((byte[]) a[0]); return null;
                case "write([BII)V": out.write((byte[]) a[0], i(a[1]), i(a[2])); return null;
                case "flush()V": out.flush(); return null;
                case "close()V": out.close(); return null;
            }
        }
        throw new NoSuchMethodError(owner + "." + key);
    }
}
