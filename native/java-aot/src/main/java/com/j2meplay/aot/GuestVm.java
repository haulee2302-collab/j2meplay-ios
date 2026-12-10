package com.j2meplay.aot;

import java.io.*;
import java.util.*;

/**
 * Java AOT guest interpreter under development.
 * Each instance owns its guest archive and class cache.
 * Unsupported opcodes fail explicitly until their semantics are implemented.
 */
public final class GuestVm implements Closeable {
    private static final int MAX_STEPS = 1_000_000;
    private static final int MAX_ARRAY_LENGTH = 65536;
    private static final String MIDLET = "javax/microedition/midlet/MIDlet";
    private static final String CANVAS = "javax/microedition/lcdui/Canvas";
    private static final String DISPLAY = "javax/microedition/lcdui/Display";
    private static final String DISPLAYABLE = "javax/microedition/lcdui/Displayable";
    private static final String GRAPHICS = "javax/microedition/lcdui/Graphics";
    private final GuestJar jar;
    private final MidpGraphics graphics;
    private final Object display = new Object();
    private GuestObject canvas;
    private boolean repaint;
    private final Set<Integer> heldKeys = new HashSet<>();
    private final Map<String, ClassData> classes = new HashMap<>();
    private final Map<String, String> strings = new HashMap<>();
    private GuestObject midlet;
    private boolean destroyed;

    public GuestVm(File file) throws IOException { this(file, 240, 320); }
    public GuestVm(File file, int width, int height) throws IOException {
        graphics = new MidpGraphics(width, height);
        jar = new GuestJar(file);
    }

    public byte[] render(boolean force) throws IOException {
        if (destroyed || canvas == null || (!repaint && !force)) return null;
        repaint = false;
        graphics.reset();
        invokeCanvas("paint", "(Ljavax/microedition/lcdui/Graphics;)V", graphics);
        return graphics.bgra();
    }

    public void key(int code, boolean down) throws IOException {
        if (destroyed || canvas == null) return;
        String method = down ? (heldKeys.add(code) ? "keyPressed" : "keyRepeated") : "keyReleased";
        if (!down) heldKeys.remove(code);
        invokeCanvas(method, "(I)V", code);
        repaint = true;
    }

    public void pointer(String phase, int x, int y) throws IOException {
        if (destroyed || canvas == null) return;
        String method = "down".equals(phase) ? "pointerPressed" :
                ("up".equals(phase) ? "pointerReleased" : "pointerDragged");
        invokeCanvas(method, "(II)V", x, y);
        repaint = true;
    }

    private void invokeCanvas(String name, String descriptor, Object... args) throws IOException {
        ClassData owner = canvas.type;
        while (owner != null && !owner.methods.containsKey(name + descriptor)) owner = parent(owner);
        if (owner != null) execute(owner, name, descriptor, canvas, args, new int[]{MAX_STEPS}, 0);
        else if ("paint".equals(name)) throw new AbstractMethodError("Canvas.paint");
    }

    private boolean canvasHostMethod(Member ref) {
        switch (ref.name + ref.descriptor) {
            case "getWidth()I": case "getHeight()I": case "repaint()V":
            case "repaint(IIII)V": case "serviceRepaints()V":
            case "setFullScreenMode(Z)V": case "hasPointerEvents()Z":
            case "hasPointerMotionEvents()Z": case "hasRepeatEvents()Z":
            case "getGameAction(I)I": case "isShown()Z": return true;
            default: return false;
        }
    }

    private Object invokeCanvasHost(Member ref, Object[] args) {
        switch (ref.name + ref.descriptor) {
            case "<init>()V": case "setFullScreenMode(Z)V": return null;
            case "getWidth()I": return graphics.width;
            case "getHeight()I": return graphics.height;
            case "repaint()V": case "repaint(IIII)V": case "serviceRepaints()V":
                repaint = true; return null;
            case "hasPointerEvents()Z": case "hasPointerMotionEvents()Z":
            case "hasRepeatEvents()Z": case "isShown()Z": return 1;
            case "getGameAction(I)I":
                switch ((Integer) args[0]) {
                    case -1: case 50: return 1;
                    case -2: case 56: return 6;
                    case -3: case 52: return 2;
                    case -4: case 54: return 5;
                    case -5: case 53: return 8;
                    case 49: return 9;
                    case 51: return 10;
                    case 55: return 11;
                    case 57: return 12;
                    default: return 0;
                }
            default: throw new NoSuchMethodError(ref.owner + "." + ref.name + ref.descriptor);
        }
    }

    private Object invokeDisplay(Member ref, Object[] args) throws IOException {
        switch (ref.name + ref.descriptor) {
            case "setCurrent(Ljavax/microedition/lcdui/Displayable;)V":
                if (args[0] != null && !isInstance(args[0], CANVAS))
                    throw new UnsupportedOperationException("MIDP displayable is not implemented");
                canvas = (GuestObject) args[0];
                heldKeys.clear();
                repaint = true;
                return null;
            case "getCurrent()Ljavax/microedition/lcdui/Displayable;": return canvas;
            case "isColor()Z": return 1;
            case "numColors()I": return 16777216;
            default: throw new NoSuchMethodError(DISPLAY + "." + ref.name + ref.descriptor);
        }
    }
    public String entryClass() { return jar.entryClass(); }

    public void startMidlet() throws IOException {
        if (destroyed) throw new IllegalStateException("MIDlet was destroyed");
        int[] budget = {MAX_STEPS};
        if (midlet == null) {
            ClassData cls = load(entryClass());
            initialize(cls, budget, 0);
            GuestObject instance = allocate(cls, 0);
            if (!isInstance(instance, MIDLET)) throw new VerifyError("Entry is not a MIDlet");
            execute(cls, "<init>", "()V", instance, new Object[0], budget, 0);
            midlet = instance;
        }
        invokeLifecycle("startApp", "()V", new Object[0], budget);
    }

    public void pauseMidlet() throws IOException {
        if (midlet != null && !destroyed) {
            invokeLifecycle("pauseApp", "()V", new Object[0], new int[]{MAX_STEPS});
        }
    }

    public void destroyMidlet() throws IOException {
        if (midlet == null || destroyed) return;
        try {
            invokeLifecycle("destroyApp", "(Z)V", new Object[]{1}, new int[]{MAX_STEPS});
        } finally {
            destroyed = true;
            midlet = null;
        }
    }

    public boolean isDestroyed() { return destroyed; }

    private void invokeLifecycle(String name, String descriptor, Object[] args, int[] budget)
            throws IOException {
        ClassData owner = methodOwner(midlet.type, name + descriptor);
        execute(owner, name, descriptor, midlet, args, budget, 0);
    }

    public Object invokeStatic(String owner, String name, String descriptor, Object... args)
            throws IOException {
        int[] budget = {MAX_STEPS};
        ClassData cls = load(owner);
        initialize(cls, budget, 0);
        return execute(cls, name, descriptor, null, args, budget, 0);
    }

    private ClassData load(String name) throws IOException {
        ClassData data = classes.get(name);
        if (data == null) {
            if (classes.size() >= 256) throw new IllegalStateException("Guest class limit exceeded");
            byte[] bytes = jar.classBytes(name);
            if (bytes == null) throw new NoClassDefFoundError(name);
            data = new ClassData(bytes);
            if (!name.equals(data.name)) throw new ClassFormatError("Wrong class: " + name);
            classes.put(name, data);
        }
        return data;
    }

    private void initialize(ClassData cls, int[] budget, int depth) throws IOException {
        if (cls.initialization == 2 || cls.initialization == 1) return;
        if (cls.initialization == 3) throw new NoClassDefFoundError(cls.name);
        if (depth >= 128) throw new StackOverflowError();
        cls.initialization = 1;
        try {
            for (FieldData field : cls.fields.values()) {
                if (field.isStatic()) {
                    Object value = field.constant == 0 ? defaultValue(field.descriptor)
                            : constant(cls, field.constant);
                    cls.staticValues.put(field, value);
                }
            }
            if (!hostRoot(cls.parent) && cls.parent != null) {
                initialize(load(cls.parent), budget, depth + 1);
            }
            if (cls.methods.containsKey("<clinit>()V")) {
                execute(cls, "<clinit>", "()V", null, new Object[0], budget, depth + 1);
            }
            cls.initialization = 2;
        } catch (IOException | RuntimeException | Error failure) {
            cls.initialization = 3;
            throw failure;
        }
    }

    private static Object defaultValue(String descriptor) {
        switch (descriptor.charAt(0)) {
            case 'L': case '[': return null;
            case 'J': return 0L;
            case 'D': return 0.0;
            case 'F': return 0.0f;
            default: return 0;
        }
    }

    private GuestObject allocate(ClassData cls, int depth) throws IOException {
        GuestObject object = new GuestObject(cls);
        ClassData current = cls;
        while (current != null) {
            if (++depth >= 128) throw new ClassCircularityError(cls.name);
            for (FieldData field : current.fields.values()) {
                if (!field.isStatic()) object.values.put(field, defaultValue(field.descriptor));
            }
            current = parent(current);
        }
        return object;
    }

    private ClassData parent(ClassData cls) throws IOException {
        return cls.parent == null || hostRoot(cls.parent) ? null : load(cls.parent);
    }

    private static boolean hostRoot(String name) {
        return "java/lang/Object".equals(name) || MIDLET.equals(name) || CANVAS.equals(name);
    }

    private ClassData methodOwner(ClassData cls, String key) throws IOException {
        for (int depth = 0; cls != null && depth < 128; depth++, cls = parent(cls)) {
            if (cls.methods.containsKey(key)) return cls;
        }
        throw new NoSuchMethodError(key);
    }

    private FieldData resolveField(ClassData cls, Member ref) throws IOException {
        for (int depth = 0; cls != null && depth < 128; depth++, cls = parent(cls)) {
            FieldData field = cls.fields.get(ref.name + ref.descriptor);
            if (field != null) return field;
        }
        throw new NoSuchFieldError(ref.owner + "." + ref.name);
    }

    private boolean isInstance(Object value, String type) throws IOException {
        if (value == null) return false;
        if ("java/lang/Object".equals(type)) return true;
        if (value instanceof ReferenceArray) {
            return assignable(((ReferenceArray) value).descriptor, type);
        }
        if (value.getClass().isArray()) {
            return assignable(value.getClass().getName().replace('.', '/'), type);
        }
        if (value instanceof String) return assignable("java/lang/String", type);
        if (value == display) return DISPLAY.equals(type);
        if (value instanceof MidpGraphics) return GRAPHICS.equals(type);
        if (value instanceof AtomicHost.Reference) return assignable(AtomicHost.OWNER, type);
        if (value instanceof RandomHost.Reference) return assignable(RandomHost.OWNER, type);
        if (value instanceof GuestObject) {
            return assignable(((GuestObject) value).type.name, type);
        }
        return false;
    }

    private boolean assignable(String source, String target) throws IOException {
        if (source.equals(target) || "java/lang/Object".equals(target)) return true;
        if (source.startsWith("[")) {
            if ("java/lang/Cloneable".equals(target) || "java/io/Serializable".equals(target)) return true;
            if (!target.startsWith("[")) return false;
            String from = source.substring(1), to = target.substring(1);
            if (from.length() == 1 || to.length() == 1) return from.equals(to);
            return assignable(componentType(source), componentType(target));
        }
        if (target.startsWith("[")) return false;
        return classAssignable(source, target, new HashSet<String>(), 0);
    }

    private boolean classAssignable(String source, String target, Set<String> visited, int depth) throws IOException {
        if (source == null) return false;
        if (source.equals(target) || "java/lang/Object".equals(target)) return true;
        if (depth >= 128 || !visited.add(source)) return false;
        if (CANVAS.equals(source)) return DISPLAYABLE.equals(target);
        if ("java/lang/String".equals(source)) {
            return "java/io/Serializable".equals(target) || "java/lang/Comparable".equals(target) ||
                    "java/lang/CharSequence".equals(target);
        }
        if (AtomicHost.OWNER.equals(source) || RandomHost.OWNER.equals(source))
            return "java/io/Serializable".equals(target);
        if (!jar.hasClass(source)) return false;
        ClassData cls = load(source);
        for (String iface : cls.interfaces) {
            if (classAssignable(iface, target, visited, depth + 1)) return true;
        }
        return classAssignable(cls.parent, target, visited, depth + 1);
    }

    private static String componentType(String descriptor) {
        String component = descriptor.substring(1);
        return component.startsWith("L") ? component.substring(1, component.length() - 1) : component;
    }

    private Object execute(ClassData cls, String name, String descriptor, Object receiver, Object[] args,
                           int[] budget, int depth) throws IOException {
        if (depth >= 128) throw new StackOverflowError();
        String owner = cls.name;
        MethodData method = cls.methods.get(name + descriptor);
        if (method == null || method.code == null) throw new NoSuchMethodError(owner + "." + name);
        boolean isStatic = (method.access & 8) != 0;
        if (isStatic != (receiver == null)) throw new IncompatibleClassChangeError(name);
        int localOffset = isStatic ? 0 : 1;
        if (args.length != argumentCount(descriptor) || args.length + localOffset > method.locals) {
            throw new IllegalArgumentException("Invalid arguments");
        }
        Object[] locals = new Object[method.locals];
        if (!isStatic) locals[0] = receiver;
        for (Object arg : args) {
            int slots = slots(arg);
            if (localOffset + slots > locals.length) throw new VerifyError("Guest argument slots");
            locals[localOffset] = arg;
            localOffset += slots;
        }
        ArrayList<Object> stack = new ArrayList<>(method.stack);
        byte[] code = method.code;
        int pc = 0;
        while (pc < code.length) {
            if (--budget[0] < 0) throw new IllegalStateException("Guest instruction budget exceeded");
            int start = pc;
            int op = code[pc++] & 255;
            switch (op) {
                case 0: break;
                case 1: stack.add(null); break;
                case 2: case 3: case 4: case 5: case 6: case 7: case 8:
                    stack.add(op - 3); break;
                case 9: case 10: stack.add((long) (op - 9)); break;
                case 11: case 12: case 13: stack.add((float) (op - 11)); break;
                case 14: case 15: stack.add((double) (op - 14)); break;
                case 16: stack.add((int) code[pc++]); break;
                case 17: stack.add((int) (short) u2(code, pc)); pc += 2; break;
                case 18: stack.add(constant(cls, code[pc++] & 255)); break;
                case 19: case 20: stack.add(constant(cls, u2(code, pc))); pc += 2; break;
                case 21: case 22: case 23: case 24: case 25: stack.add(locals[code[pc++] & 255]); break;
                case 26: case 27: case 28: case 29: stack.add(locals[op - 26]); break;
                case 30: case 31: case 32: case 33: stack.add(locals[op - 30]); break;
                case 34: case 35: case 36: case 37: stack.add(locals[op - 34]); break;
                case 38: case 39: case 40: case 41: stack.add(locals[op - 38]); break;
                case 42: case 43: case 44: case 45: stack.add(locals[op - 42]); break;
                case 54: case 55: case 56: case 57: case 58: locals[code[pc++] & 255] = pop(stack); break;
                case 59: case 60: case 61: case 62: locals[op - 59] = pop(stack); break;
                case 63: case 64: case 65: case 66: locals[op - 63] = pop(stack); break;
                case 67: case 68: case 69: case 70: locals[op - 67] = pop(stack); break;
                case 71: case 72: case 73: case 74: locals[op - 71] = pop(stack); break;
                case 75: case 76: case 77: case 78: locals[op - 75] = pop(stack); break;
                case 46: case 47: case 48: case 49: case 50: case 51: case 52: case 53: {
                    int index = integer(pop(stack));
                    stack.add(arrayGet(op, pop(stack), index));
                    break;
                }
                case 79: case 80: case 81: case 82: case 83: case 84: case 85: case 86: {
                    Object value = pop(stack);
                    int index = integer(pop(stack));
                    arraySet(op, pop(stack), index, value);
                    break;
                }
                case 87: case 88: case 89: case 90: case 91: case 92: case 93: case 94: case 95:
                    stackOperation(op, stack); break;
                case 96: case 100: case 104: case 108: case 112:
                case 120: case 122: case 124: case 126: case 128: case 130: {
                    int b = integer(pop(stack)), a = integer(pop(stack));
                    stack.add(binary(op, a, b)); break;
                }
                case 116: stack.add(-integer(pop(stack))); break;
                case 97: case 101: case 105: case 109: case 113:
                case 121: case 123: case 125: case 127: case 129: case 131: {
                    Number b = (Number) pop(stack);
                    long a = (Long) pop(stack);
                    stack.add(longBinary(op, a, b.longValue())); break;
                }
                case 98: case 102: case 106: case 110: case 114: {
                    float b = (Float) pop(stack), a = (Float) pop(stack);
                    stack.add(floatBinary(op, a, b)); break;
                }
                case 99: case 103: case 107: case 111: case 115: {
                    double b = (Double) pop(stack), a = (Double) pop(stack);
                    stack.add(doubleBinary(op, a, b)); break;
                }
                case 117: stack.add(-(Long) pop(stack)); break;
                case 118: stack.add(-(Float) pop(stack)); break;
                case 119: stack.add(-(Double) pop(stack)); break;
                case 132: {
                    int index = code[pc++] & 255;
                    locals[index] = integer(locals[index]) + code[pc++]; break;
                }
                case 133: case 134: case 135: case 136: case 137: case 138:
                case 139: case 140: case 141: case 142: case 143: case 144:
                case 145: case 146: case 147:
                    stack.add(convert(op, (Number) pop(stack))); break;
                case 148: {
                    long b = (Long) pop(stack), a = (Long) pop(stack);
                    stack.add(Long.compare(a, b)); break;
                }
                case 149: case 150: case 151: case 152: {
                    double b = ((Number) pop(stack)).doubleValue();
                    double a = ((Number) pop(stack)).doubleValue();
                    stack.add(Double.isNaN(a) || Double.isNaN(b) ?
                            (op == 149 || op == 151 ? -1 : 1) : (a < b ? -1 : a > b ? 1 : 0));
                    break;
                }
                case 153: case 154: case 155: case 156: case 157: case 158: {
                    int value = integer(pop(stack));
                    int offset = (short) u2(code, pc); pc += 2;
                    if (compare(op - 153, value, 0)) pc = start + offset;
                    break;
                }
                case 159: case 160: case 161: case 162: case 163: case 164: {
                    int b = integer(pop(stack)), a = integer(pop(stack));
                    int offset = (short) u2(code, pc); pc += 2;
                    if (compare(op - 159, a, b)) pc = start + offset;
                    break;
                }
                case 165: case 166: {
                    Object b = pop(stack), a = pop(stack);
                    int offset = (short) u2(code, pc); pc += 2;
                    if ((a == b) == (op == 165)) pc = start + offset;
                    break;
                }
                case 167: pc = start + (short) u2(code, pc); break;
                case 170: case 171:
                    pc = switchTarget(code, start, pc, op, integer(pop(stack))); break;
                case 172: case 173: case 174: case 175: case 176: return pop(stack);
                case 177: return null;
                case 178: case 179: case 180: case 181: {
                    Member ref = cls.member(u2(code, pc)); pc += 2;
                    FieldData field = resolveField(load(ref.owner), ref);
                    boolean staticOp = op == 178 || op == 179;
                    if (staticOp != field.isStatic()) throw new IncompatibleClassChangeError(ref.name);
                    if (staticOp) {
                        initialize(field.owner, budget, depth + 1);
                        if (op == 178) stack.add(field.owner.staticValues.get(field));
                        else field.owner.staticValues.put(field, pop(stack));
                    } else if (op == 180) {
                        GuestObject object = (GuestObject) pop(stack);
                        if (!object.values.containsKey(field)) throw new VerifyError("Wrong field receiver");
                        stack.add(object.values.get(field));
                    } else {
                        Object value = pop(stack);
                        GuestObject object = (GuestObject) pop(stack);
                        if (!object.values.containsKey(field)) throw new VerifyError("Wrong field receiver");
                        object.values.put(field, value);
                    }
                    break;
                }
                case 182: case 183: case 184: {
                    Member ref = cls.member(u2(code, pc)); pc += 2;
                    Object[] call = new Object[argumentCount(ref.descriptor)];
                    for (int i = call.length - 1; i >= 0; i--) call[i] = pop(stack);
                    Object result;
                    if (op == 184) {
                        if (DISPLAY.equals(ref.owner) && "getDisplay(Ljavax/microedition/midlet/MIDlet;)Ljavax/microedition/lcdui/Display;".equals(ref.name + ref.descriptor)) {
                            result = display;
                        } else {
                            ClassData target = methodOwner(load(ref.owner), ref.name + ref.descriptor);
                            initialize(target, budget, depth + 1);
                            result = execute(target, ref.name, ref.descriptor, null, call, budget, depth + 1);
                        }
                    } else {
                        Object instance = pop(stack);
                        if (instance == null) throw new NullPointerException();
                        if (instance == display && DISPLAY.equals(ref.owner)) {
                            result = invokeDisplay(ref, call);
                        } else if (instance instanceof MidpGraphics && GRAPHICS.equals(ref.owner)) {
                            result = ((MidpGraphics) instance).invoke(ref.name + ref.descriptor, call);
                        } else if (instance instanceof GuestObject && isInstance(instance, CANVAS) &&
                                (CANVAS.equals(ref.owner) || DISPLAYABLE.equals(ref.owner) ||
                                 (canvasHostMethod(ref) && isInstance(instance, ref.owner)))) {
                            result = invokeCanvasHost(ref, call);
                        } else if (AtomicHost.OWNER.equals(ref.owner)) {
                            result = AtomicHost.invoke((AtomicHost.Reference) instance, ref.name, ref.descriptor, call);
                        } else if (RandomHost.OWNER.equals(ref.owner)) {
                            result = RandomHost.invoke((RandomHost.Reference) instance, ref.name, ref.descriptor, call);
                        } else if (isInstance(instance, MIDLET) && isInstance(instance, ref.owner) &&
                                (MIDLET.equals(ref.owner) ||
                                 "getAppProperty(Ljava/lang/String;)Ljava/lang/String;".equals(ref.name + ref.descriptor) ||
                                 "notifyDestroyed()V".equals(ref.name + ref.descriptor))) {
                            result = invokeMidletHost(ref, call);
                        } else if (op == 183 && "java/lang/Object".equals(ref.owner) &&
                                "<init>".equals(ref.name) && "()V".equals(ref.descriptor) &&
                                instance instanceof GuestObject) {
                            result = null;
                        } else if (instance instanceof GuestObject && isInstance(instance, ref.owner)) {
                            ClassData target = op == 183 ? load(ref.owner) : ((GuestObject) instance).type;
                            if (!"<init>".equals(ref.name)) target = methodOwner(target, ref.name + ref.descriptor);
                            result = execute(target, ref.name, ref.descriptor, instance, call, budget, depth + 1);
                        } else {
                            throw new UnsupportedOperationException("Guest invocation: " + ref.owner + "." + ref.name);
                        }
                    }
                    if (!ref.descriptor.endsWith(")V")) stack.add(result);
                    break;
                }
                case 187: {
                    String type = cls.className(u2(code, pc)); pc += 2;
                    if (AtomicHost.OWNER.equals(type)) stack.add(new AtomicHost.Reference());
                    else if (RandomHost.OWNER.equals(type)) stack.add(new RandomHost.Reference());
                    else {
                        ClassData target = load(type);
                        initialize(target, budget, depth + 1);
                        stack.add(allocate(target, 0));
                    }
                    break;
                }
                case 188: {
                    int type = code[pc++] & 255;
                    stack.add(primitiveArray(type, arrayLength(integer(pop(stack))))); break;
                }
                case 189: {
                    String type = cls.className(u2(code, pc)); pc += 2;
                    String arrayDescriptor = type.startsWith("[") ? "[" + type : "[L" + type + ";";
                    stack.add(new ReferenceArray(arrayDescriptor, arrayLength(integer(pop(stack))))); break;
                }
                case 190: {
                    Object array = pop(stack);
                    stack.add(array instanceof ReferenceArray ? ((ReferenceArray) array).values.length
                            : java.lang.reflect.Array.getLength(array));
                    break;
                }
                case 197: {
                    String arrayDescriptor = cls.className(u2(code, pc)); pc += 2;
                    int dimensions = code[pc++] & 255;
                    int rank = 0;
                    while (rank < arrayDescriptor.length() && arrayDescriptor.charAt(rank) == '[') rank++;
                    if (dimensions == 0 || dimensions > rank) throw new VerifyError("Invalid array dimensions");
                    int[] lengths = new int[dimensions];
                    for (int i = dimensions - 1; i >= 0; i--) lengths[i] = integer(pop(stack));
                    long arrays = 1, slots = 0;
                    for (int length : lengths) arrayLength(length);
                    for (int length : lengths) {
                        slots += arrays * (1L + length);
                        if (slots > MAX_ARRAY_LENGTH + 1L) throw new IllegalArgumentException("Guest multidimensional array limit exceeded");
                        arrays *= length;
                    }
                    stack.add(multiArray(arrayDescriptor, lengths, 0));
                    break;
                }
                case 192: case 193: {
                    String type = cls.className(u2(code, pc)); pc += 2;
                    Object value = pop(stack);
                    boolean matches = isInstance(value, type);
                    if (op == 193) stack.add(matches ? 1 : 0);
                    else {
                        if (value != null && !matches) throw new ClassCastException(type);
                        stack.add(value);
                    }
                    break;
                }
                case 198: case 199: {
                    Object value = pop(stack);
                    int offset = (short) u2(code, pc); pc += 2;
                    if ((value == null) == (op == 198)) pc = start + offset;
                    break;
                }
                case 196: {
                    int wideOp = code[pc++] & 255;
                    int index = u2(code, pc); pc += 2;
                    if (wideOp >= 21 && wideOp <= 25) stack.add(locals[index]);
                    else if (wideOp >= 54 && wideOp <= 58) locals[index] = pop(stack);
                    else if (wideOp == 132) {
                        locals[index] = integer(locals[index]) + (short) u2(code, pc);
                        pc += 2;
                    } else throw new UnsupportedOperationException("Guest wide opcode " + wideOp);
                    break;
                }
                case 200: pc = start + s4(code, pc); break;
                default: throw new UnsupportedOperationException("Guest opcode " + op + " at " + owner + "." + name + ":" + start);
            }
            if (pc < 0 || pc >= code.length) throw new VerifyError("Invalid guest program counter");
            if (stack.size() > method.stack) throw new VerifyError("Guest stack overflow");
        }
        throw new VerifyError("Missing return");
    }

    static int arrayLength(int length) {
        if (length < 0) throw new NegativeArraySizeException();
        if (length > MAX_ARRAY_LENGTH) throw new IllegalArgumentException("Guest array limit exceeded");
        return length;
    }

    private Object invokeMidletHost(Member ref, Object[] args) {
        switch (ref.name + ref.descriptor) {
            case "<init>()V": return null;
            case "getAppProperty(Ljava/lang/String;)Ljava/lang/String;":
                return jar.property((String) args[0]);
            case "notifyDestroyed()V":
                destroyed = true;
                return null;
            default: throw new NoSuchMethodError(MIDLET + "." + ref.name + ref.descriptor);
        }
    }

    private Object constant(ClassData cls, int index) {
        Object value = cls.constant(index);
        if (!(value instanceof String)) return value;
        String text = (String) value;
        String existing = strings.get(text);
        if (existing == null) {
            strings.put(text, text);
            return text;
        }
        return existing;
    }

    private static Object pop(ArrayList<Object> stack) {
        if (stack.isEmpty()) throw new VerifyError("Guest stack underflow");
        return stack.remove(stack.size() - 1);
    }

    private static int integer(Object value) { return (Integer) value; }

    private static int slots(Object value) {
        return value instanceof Long || value instanceof Double ? 2 : 1;
    }

    private static List<Object> popSlots(ArrayList<Object> stack, int count) {
        ArrayList<Object> values = new ArrayList<>(2);
        while (count > 0) {
            Object value = pop(stack);
            count -= slots(value);
            values.add(0, value);
        }
        if (count != 0) throw new VerifyError("Invalid operand stack category");
        return values;
    }

    private static void stackOperation(int op, ArrayList<Object> stack) {
        if (op == 87) {
            if (slots(pop(stack)) != 1) throw new VerifyError("Invalid pop");
            return;
        }
        if (op == 88) {
            if (slots(pop(stack)) == 1 && slots(pop(stack)) != 1)
                throw new VerifyError("Invalid pop2");
            return;
        }
        if (op == 89) {
            Object value = stack.get(stack.size() - 1);
            if (slots(value) != 1) throw new VerifyError("Invalid dup");
            stack.add(value);
            return;
        }
        if (op == 95) {
            List<Object> top = popSlots(stack, 1), below = popSlots(stack, 1);
            stack.addAll(top);
            stack.addAll(below);
            return;
        }
        int topCount = op <= 91 ? 1 : 2;
        int belowCount = op <= 91 ? op - 89 : op - 92;
        List<Object> top = popSlots(stack, topCount);
        List<Object> below = popSlots(stack, belowCount);
        stack.addAll(top);
        stack.addAll(below);
        stack.addAll(top);
    }

    private static Object primitiveArray(int type, int size) {
        switch (type) {
            case 4: return new boolean[size];
            case 5: return new char[size];
            case 6: return new float[size];
            case 7: return new double[size];
            case 8: return new byte[size];
            case 9: return new short[size];
            case 10: return new int[size];
            case 11: return new long[size];
            default: throw new VerifyError("Invalid primitive array type " + type);
        }
    }

    private static Object arrayGet(int op, Object array, int index) {
        if (array == null) throw new NullPointerException();
        switch (op) {
            case 46: return ((int[]) array)[index];
            case 47: return ((long[]) array)[index];
            case 48: return ((float[]) array)[index];
            case 49: return ((double[]) array)[index];
            case 50: return referenceValues(array)[index];
            case 51: return array instanceof boolean[] ? (((boolean[]) array)[index] ? 1 : 0)
                    : (int) ((byte[]) array)[index];
            case 52: return (int) ((char[]) array)[index];
            case 53: return (int) ((short[]) array)[index];
            default: throw new AssertionError(op);
        }
    }

    private void arraySet(int op, Object array, int index, Object value) throws IOException {
        if (array == null) throw new NullPointerException();
        switch (op) {
            case 79: ((int[]) array)[index] = (Integer) value; break;
            case 80: ((long[]) array)[index] = (Long) value; break;
            case 81: ((float[]) array)[index] = (Float) value; break;
            case 82: ((double[]) array)[index] = (Double) value; break;
            case 83: {
                Object[] values = referenceValues(array);
                if (index < 0 || index >= values.length) throw new ArrayIndexOutOfBoundsException(index);
                if (array instanceof ReferenceArray && value != null &&
                        !isInstance(value, ((ReferenceArray) array).component)) {
                    throw new ArrayStoreException(((ReferenceArray) array).component);
                }
                values[index] = value;
                break;
            }
            case 84:
                if (array instanceof boolean[]) ((boolean[]) array)[index] = ((Integer) value & 1) != 0;
                else ((byte[]) array)[index] = (byte) integer(value);
                break;
            case 85: ((char[]) array)[index] = (char) integer(value); break;
            case 86: ((short[]) array)[index] = (short) integer(value); break;
            default: throw new AssertionError(op);
        }
    }

    private static long longBinary(int op, long a, long b) {
        switch (op) {
            case 97: return a + b;
            case 101: return a - b;
            case 105: return a * b;
            case 109: return a / b;
            case 113: return a % b;
            case 121: return a << b;
            case 123: return a >> b;
            case 125: return a >>> b;
            case 127: return a & b;
            case 129: return a | b;
            case 131: return a ^ b;
            default: throw new AssertionError(op);
        }
    }

    private static float floatBinary(int op, float a, float b) {
        switch (op) {
            case 98: return a + b;
            case 102: return a - b;
            case 106: return a * b;
            case 110: return a / b;
            case 114: return a % b;
            default: throw new AssertionError(op);
        }
    }

    private static double doubleBinary(int op, double a, double b) {
        switch (op) {
            case 99: return a + b;
            case 103: return a - b;
            case 107: return a * b;
            case 111: return a / b;
            case 115: return a % b;
            default: throw new AssertionError(op);
        }
    }

    private static Object convert(int op, Number value) {
        switch (op) {
            case 133: case 140: case 143: return value.longValue();
            case 134: case 137: case 144: return value.floatValue();
            case 135: case 138: case 141: return value.doubleValue();
            case 136: case 139: case 142: return value.intValue();
            case 145: return (int) value.byteValue();
            case 146: return value.intValue() & 0xffff;
            case 147: return (int) value.shortValue();
            default: throw new AssertionError(op);
        }
    }

    private static int switchTarget(byte[] code, int start, int pc, int op, int key) {
        pc = (pc + 3) & ~3;
        int fallback = s4(code, pc);
        if (op == 170) {
            int low = s4(code, pc + 4), high = s4(code, pc + 8);
            long count = (long) high - low + 1;
            if (count <= 0 || count * 4 > code.length - pc - 12)
                throw new VerifyError("Invalid tableswitch");
            return start + (key >= low && key <= high ? s4(code, pc + 12 + 4 * (key - low)) : fallback);
        }
        int count = s4(code, pc + 4);
        if (count < 0 || (long) count * 8 > code.length - pc - 8)
            throw new VerifyError("Invalid lookupswitch");
        for (int i = 0; i < count; i++) {
            int entry = pc + 8 + 8 * i;
            if (s4(code, entry) == key) return start + s4(code, entry + 4);
        }
        return start + fallback;
    }

    private static int s4(byte[] bytes, int offset) {
        return (u2(bytes, offset) << 16) | u2(bytes, offset + 2);
    }


    private static int binary(int op, int a, int b) {
        switch (op) {
            case 96: return a + b;
            case 100: return a - b;
            case 104: return a * b;
            case 108: return a / b;
            case 112: return a % b;
            case 120: return a << b;
            case 122: return a >> b;
            case 124: return a >>> b;
            case 126: return a & b;
            case 128: return a | b;
            case 130: return a ^ b;
            default: throw new AssertionError(op);
        }
    }

    private static boolean compare(int op, int a, int b) {
        switch (op) {
            case 0: return a == b;
            case 1: return a != b;
            case 2: return a < b;
            case 3: return a >= b;
            case 4: return a > b;
            case 5: return a <= b;
            default: throw new AssertionError(op);
        }
    }

    private static int argumentCount(String descriptor) {
        int count = 0;
        for (int i = 1; descriptor.charAt(i) != ')'; i++) {
            char ch = descriptor.charAt(i);
            while (ch == '[') ch = descriptor.charAt(++i);
            if (ch == 'L') i = descriptor.indexOf(';', i);
            if (i < 0) throw new ClassFormatError("Invalid descriptor");
            count++;
        }
        return count;
    }

    private static int u2(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 8) | (bytes[offset + 1] & 255);
    }

    @Override public void close() throws IOException {
        destroyed = true;
        midlet = null;
        canvas = null;
        heldKeys.clear();
        classes.clear();
        strings.clear();
        jar.close();
    }

    private static final class Member {
        final String owner, name, descriptor;
        Member(String owner, String name, String descriptor) {
            this.owner = owner; this.name = name; this.descriptor = descriptor;
        }
    }

    private static final class MethodData {
        int access, stack, locals;
        byte[] code;
    }

    private static Object multiArray(String descriptor, int[] lengths, int depth) {
        int size = lengths[depth];
        if (descriptor.length() == 2) {
            int type = "ZCFDBSIJ".indexOf(descriptor.charAt(1));
            if (type < 0) throw new VerifyError("Invalid primitive array descriptor");
            return primitiveArray(type + 4, size);
        }
        ReferenceArray array = new ReferenceArray(descriptor, size);
        if (depth + 1 < lengths.length) {
            for (int i = 0; i < size; i++) array.values[i] = multiArray(descriptor.substring(1), lengths, depth + 1);
        }
        return array;
    }

    static Object[] referenceValues(Object array) {
        return array instanceof ReferenceArray ? ((ReferenceArray) array).values : (Object[]) array;
    }

    private static final class ReferenceArray {
        final String descriptor, component;
        final Object[] values;

        ReferenceArray(String descriptor, int length) {
            this.descriptor = descriptor;
            this.component = componentType(descriptor);
            values = new Object[length];
        }
    }

    private static final class GuestObject {
        final ClassData type;
        final Map<FieldData, Object> values = new HashMap<>();
        GuestObject(ClassData type) { this.type = type; }
    }

    private static final class FieldData {
        final ClassData owner;
        final int access, constant;
        final String descriptor;
        FieldData(ClassData owner, int access, String descriptor, int constant) {
            this.owner = owner;
            this.access = access;
            this.descriptor = descriptor;
            this.constant = constant;
        }
        boolean isStatic() { return (access & 8) != 0; }
    }

    private static final class ClassData {
        final Object[] pool;
        final byte[] tags;
        final String name, parent;
        final String[] interfaces;
        int initialization;
        final Map<String, MethodData> methods = new HashMap<>();
        final Map<String, FieldData> fields = new HashMap<>();
        final Map<FieldData, Object> staticValues = new HashMap<>();

        ClassData(byte[] bytes) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xcafebabe) throw new ClassFormatError("Invalid magic");
            in.readUnsignedShort(); in.readUnsignedShort();
            int count = in.readUnsignedShort();
            pool = new Object[count]; tags = new byte[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte(); tags[i] = (byte) tag;
                switch (tag) {
                    case 1: pool[i] = in.readUTF(); break;
                    case 3: pool[i] = in.readInt(); break;
                    case 4: pool[i] = in.readFloat(); break;
                    case 5: pool[i] = in.readLong(); i++; break;
                    case 6: pool[i] = in.readDouble(); i++; break;
                    case 7: case 8: case 16: case 19: case 20:
                        pool[i] = in.readUnsignedShort(); break;
                    case 9: case 10: case 11: case 12: case 17: case 18:
                        pool[i] = new int[]{in.readUnsignedShort(), in.readUnsignedShort()}; break;
                    case 15: pool[i] = new int[]{in.readUnsignedByte(), in.readUnsignedShort()}; break;
                    default: throw new ClassFormatError("Constant tag " + tag);
                }
            }
            in.readUnsignedShort(); name = className(in.readUnsignedShort());
            int superIndex = in.readUnsignedShort();
            parent = superIndex == 0 ? null : className(superIndex);
            interfaces = new String[in.readUnsignedShort()];
            for (int i = 0; i < interfaces.length; i++) interfaces[i] = className(in.readUnsignedShort());
            int fieldCount = in.readUnsignedShort();
            for (int i = 0; i < fieldCount; i++) {
                int access = in.readUnsignedShort();
                String fieldName = utf(in.readUnsignedShort());
                String descriptor = utf(in.readUnsignedShort());
                int attrs = in.readUnsignedShort();
                int constant = 0;
                for (int j = 0; j < attrs; j++) {
                    String attribute = utf(in.readUnsignedShort());
                    int size = in.readInt();
                    if ("ConstantValue".equals(attribute) && size == 2) constant = in.readUnsignedShort();
                    else skip(in, size);
                }
                fields.put(fieldName + descriptor, new FieldData(this, access, descriptor, constant));
            }
            int methodCount = in.readUnsignedShort();
            for (int i = 0; i < methodCount; i++) {
                MethodData m = new MethodData();
                m.access = in.readUnsignedShort();
                String key = utf(in.readUnsignedShort()) + utf(in.readUnsignedShort());
                int attrs = in.readUnsignedShort();
                for (int j = 0; j < attrs; j++) {
                    String attribute = utf(in.readUnsignedShort());
                    int size = in.readInt();
                    if (size < 0 || size > in.available()) throw new ClassFormatError("Invalid attribute size");
                    if (!"Code".equals(attribute)) { skip(in, size); continue; }
                    byte[] raw = new byte[size]; in.readFully(raw);
                    DataInputStream c = new DataInputStream(new ByteArrayInputStream(raw));
                    m.stack = c.readUnsignedShort(); m.locals = c.readUnsignedShort();
                    int len = c.readInt();
                    if (len <= 0 || len > 65535 || len > c.available()) throw new ClassFormatError("Invalid code length");
                    m.code = new byte[len]; c.readFully(m.code);
                    if (c.readUnsignedShort() != 0) m.code = null; // exception handlers are not yet implemented
                }
                methods.put(key, m);
            }
        }

        String utf(int index) { return (String) pool[index]; }
        String className(int index) { return utf((Integer) pool[index]); }
        Object constant(int index) { return tags[index] == 8 ? utf((Integer) pool[index]) : pool[index]; }

        Member member(int index) {
            int[] ref = (int[]) pool[index];
            int[] nt = (int[]) pool[ref[1]];
            return new Member(className(ref[0]), utf(nt[0]), utf(nt[1]));
        }

        private static void skipAttributes(DataInputStream in) throws IOException {
            int n = in.readUnsignedShort();
            for (int i = 0; i < n; i++) { in.readUnsignedShort(); skip(in, in.readInt()); }
        }

        private static void skip(DataInputStream in, int size) throws IOException {
            if (size < 0 || size > in.available()) throw new EOFException("Invalid class attribute");
            while (size > 0) size -= in.skipBytes(size);
        }
    }
}
