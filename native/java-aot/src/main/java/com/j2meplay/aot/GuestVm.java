package com.j2meplay.aot;

import java.io.*;
import java.util.*;

/**
 * Java AOT guest interpreter under development.
 * Each instance owns its guest archive and class cache.
 * Unsupported opcodes fail explicitly until their semantics are implemented.
 */
public final class GuestVm implements Closeable {
    private static final int MAX_STEPS = 20_000_000;
    private static final int MAX_ARRAY_LENGTH = 65536;
    private static final String MIDLET = "javax/microedition/midlet/MIDlet";
    private static final String CANVAS = "javax/microedition/lcdui/Canvas";
    private static final String DISPLAY = "javax/microedition/lcdui/Display";
    private static final String DISPLAYABLE = "javax/microedition/lcdui/Displayable";
    private static final String GRAPHICS = "javax/microedition/lcdui/Graphics";
    private final GuestJar jar;
    private final RmsHost rms;
    private final UtilityHost utilities = new UtilityHost();
    private final NetworkHost network;
    private final LcduiHost ui = new LcduiHost(this::callback);
    private final MidpGraphics graphics;
    private final Object display = new Object();
    private volatile GuestObject canvas;
    private volatile Object current;
    private volatile boolean repaint;
    private final Set<Integer> heldKeys = new HashSet<>();
    private final Map<String, ClassData> classes = Collections.synchronizedMap(new HashMap<String, ClassData>());
    private final Map<String, String> strings = Collections.synchronizedMap(new HashMap<String, String>());
    private final Map<String, CoreHost.ClassRef> classReferences = new HashMap<>();
    private final CoreHost.Ref guestLoader = new CoreHost.Ref("java/lang/ClassLoader");
    private final ThreadLocal<ExecutionContext> streamContext = new ThreadLocal<>();
    private final CoreHost.Ref defaultOutput = new CoreHost.Ref("java/io/PrintStream",
            new PrintStream(new OutputStream() { @Override public void write(int value) {} }));
    private Object guestOut = defaultOutput, guestErr = defaultOutput;
    private GuestObject midlet;
    private volatile boolean destroyed;
    private final GuestThreads threads = new GuestThreads(this::runThread);

    public GuestVm(File file) throws IOException { this(file, 240, 320); }
    public GuestVm(File file, int width, int height) throws IOException {
        this(file, width, height, new File(file.getParentFile(), "rms-" + file.getName()));
    }
    public GuestVm(File file, int width, int height, File dataDirectory) throws IOException {
        this(file, width, height, dataDirectory, null);
    }
    GuestVm(File file, int width, int height, File dataDirectory, ProxyRoute route) throws IOException {
        network = new NetworkHost(route);
        graphics = new MidpGraphics(width, height);
        jar = new GuestJar(file);
        rms = new RmsHost(new File(dataDirectory, "rms"));
    }

    public byte[] render(boolean force) throws IOException {
        if (destroyed || current == null || (!repaint && !force && canvas != null)) return null;
        repaint = false;
        graphics.reset();
        if (canvas != null) invokeCanvas("paint", "(Ljavax/microedition/lcdui/Graphics;)V", graphics);
        else ui.render(uiRef(current), graphics);
        return graphics.bgra();
    }

    public void key(int code, boolean down) throws IOException {
        if (destroyed || current == null) return;
        if (canvas == null) { if (down) ui.key(uiRef(current), current, code); repaint = true; return; }
        String method = down ? (heldKeys.add(code) ? "keyPressed" : "keyRepeated") : "keyReleased";
        if (!down) heldKeys.remove(code);
        invokeCanvas(method, "(I)V", code);
        repaint = true;
    }

    public void pointer(String phase, int x, int y) throws IOException {
        if (destroyed || current == null) return;
        if (canvas == null) { if ("up".equals(phase)) ui.pointer(uiRef(current), current, x, y, graphics); repaint = true; return; }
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
            case "getGameAction(I)I": case "getKeyCode(I)I":
            case "getKeyName(I)Ljava/lang/String;": case "isShown()Z": return true;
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
            case "getKeyCode(I)I":
                switch ((Integer) args[0]) {
                    case 1: return -1;
                    case 6: return -2;
                    case 2: return -3;
                    case 5: return -4;
                    case 8: return -5;
                    case 9: return 49;
                    case 10: return 51;
                    case 11: return 55;
                    case 12: return 57;
                    default: throw new IllegalArgumentException("Invalid game action");
                }
            case "getKeyName(I)Ljava/lang/String;":
                int key = (Integer)args[0];
                switch (key) {
                    case -1: return "UP";
                    case -2: return "DOWN";
                    case -3: return "LEFT";
                    case -4: return "RIGHT";
                    case -5: return "FIRE";
                    default: return Character.toString((char)key);
                }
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
                if (args[0] != null && !isInstance(args[0], DISPLAYABLE)) throw new IllegalArgumentException("Not a Displayable");
                current = args[0];
                canvas = isInstance(current, CANVAS) ? (GuestObject) current : null;
                heldKeys.clear();
                repaint = true;
                return null;
            case "getCurrent()Ljavax/microedition/lcdui/Displayable;": return current;
            case "isColor()Z": return 1;
            case "numColors()I": return 16777216;
            case "numAlphaLevels()I": return 256;
            case "callSerially(Ljava/lang/Runnable;)V": runRunnable(args[0]); return null;
            case "setCurrent(Ljavax/microedition/lcdui/Alert;Ljavax/microedition/lcdui/Displayable;)V":
                uiRef(args[0]).next = args[1];
                current = args[0]; canvas = null; repaint = true; return null;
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

    private synchronized ClassData load(String name) throws IOException {
        ClassData data = classes.get(name);
        if (data == null) {
            if (classes.size() >= 2048) throw new VmLimit("Guest class limit exceeded");
            byte[] bytes = jar.classBytes(name);
            if (bytes == null) throw new NoClassDefFoundError(name);
            data = new ClassData(bytes);
            if (!name.equals(data.name)) throw new ClassFormatError("Wrong class: " + name);
            classes.put(name, data);
        }
        return data;
    }

    private void initialize(ClassData cls, int[] budget, int depth) throws IOException {
        synchronized (cls) {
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
        return CoreHost.supports(name) || MIDLET.equals(name) || CANVAS.equals(name);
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
        if (value instanceof MidpImage) return MidpImage.OWNER.equals(type);
        if (value instanceof AtomicHost.Reference) return assignable(AtomicHost.OWNER, type);
        if (value instanceof RandomHost.Reference) return assignable(RandomHost.OWNER, type);
        if (value instanceof CoreHost.Ref) return assignable(((CoreHost.Ref) value).owner, type);
        if (value instanceof CoreHost.ClassRef) return "java/lang/Class".equals(type);
        if (value instanceof Throwable) {
            for (Class<?> c = value.getClass(); c != null; c = c.getSuperclass())
                if (c.getName().replace('.', '/').equals(type)) return true;
            return false;
        }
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
        if (CoreHost.supports(source)) return CoreHost.assignable(source, target);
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
        GuestThreads.Monitor implicit = null;
        ArrayList<GuestThreads.Monitor> acquired = new ArrayList<>();
        if ((method.access & 32) != 0) {
            implicit = threads.monitor(isStatic ? classReference(cls.name) : receiver);
            threads.acquire(implicit);
        }
        ExecutionContext previous = streamContext.get();
        streamContext.set(new ExecutionContext(budget, depth));
        try {
        while (pc < code.length) {
            if (--budget[0] < 0) {
                if (threads.stopped() || !threads.isWorker()) throw new VmLimit("Guest instruction budget exceeded");
                budget[0] = MAX_STEPS;
                Thread.yield();
            }
            if ((budget[0] & 1023) == 0 && threads.stopped())
                throw new VmLimit("Guest thread stopped");
            int start = pc;
            int op = code[pc++] & 255;
            try {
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
                case 168: stack.add(pc + 2); pc = start + (short) u2(code, pc); break;
                case 169: pc = integer(locals[code[pc] & 255]); break;
                case 170: case 171:
                    pc = switchTarget(code, start, pc, op, integer(pop(stack))); break;
                case 172: case 173: case 174: case 175: case 176: return pop(stack);
                case 177: return null;
                case 178: case 179: case 180: case 181: {
                    Member ref = cls.member(u2(code, pc)); pc += 2;
                    if (ref.owner.equals("java/lang/System") && ref.descriptor.equals("Ljava/io/PrintStream;")) {
                        if (op == 178 && ref.name.equals("out")) { stack.add(guestOut); break; }
                        if (op == 178 && ref.name.equals("err")) { stack.add(guestErr); break; }
                    }
                    if (op == 178 && CoreHost.supports(ref.owner)) {
                        stack.add(CoreHost.field(ref.owner, ref.name, ref.descriptor));
                        break;
                    }
                    FieldData field = resolveField(load(ref.owner), ref);
                    boolean staticOp = op == 178 || op == 179;
                    if (staticOp != field.isStatic()) throw new IncompatibleClassChangeError(ref.name);
                    if (staticOp) {
                        initialize(field.owner, budget, depth + 1);
                        if (op == 178) stack.add(field.owner.staticValues.get(field));
                        else field.owner.staticValues.put(field, pop(stack));
                    } else if (op == 180) {
                        GuestObject object = (GuestObject) pop(stack);
                        if (object == null) throw new NullPointerException("Guest field " + ref.owner + "." + ref.name + " in " + cls.name + "." + name + ":" + start);
                        if (!object.values.containsKey(field)) throw new VerifyError("Wrong field receiver");
                        stack.add(object.values.get(field));
                    } else {
                        Object value = pop(stack);
                        GuestObject object = (GuestObject) pop(stack);
                        if (object == null) throw new NullPointerException("Guest field " + ref.owner + "." + ref.name + " in " + cls.name + "." + name + ":" + start);
                        if (!object.values.containsKey(field)) throw new VerifyError("Wrong field receiver");
                        object.values.put(field, value);
                    }
                    break;
                }
                case 182: case 183: case 184: case 185: {
                    Member ref = cls.member(u2(code, pc)); pc += 2;
                    if (op == 185) pc += 2;
                    Object[] call = new Object[argumentCount(ref.descriptor)];
                    for (int i = call.length - 1; i >= 0; i--) call[i] = pop(stack);
                    Object result;
                    if (op == 184) {
                        if (DISPLAY.equals(ref.owner) && "getDisplay(Ljavax/microedition/midlet/MIDlet;)Ljavax/microedition/lcdui/Display;".equals(ref.name + ref.descriptor)) {
                            result = display;
                        } else if (MidpImage.OWNER.equals(ref.owner)) {
                            result = createImage(ref.name + ref.descriptor, call);
                        } else if (CoreHost.supports(ref.owner)) {
                            result = invokeCore(ref, null, call);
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
                        } else if (instance instanceof MidpImage && MidpImage.OWNER.equals(ref.owner)) {
                            result = ((MidpImage) instance).invoke(ref.name + ref.descriptor, call);
                        } else if (instance instanceof GuestObject && isInstance(instance, CANVAS) &&
                                (CANVAS.equals(ref.owner) ||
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
                        } else if (instance instanceof GuestObject && isInstance(instance, ref.owner) &&
                                (op != 183 || !CoreHost.supports(ref.owner))) {
                            ClassData target = op == 183 ? load(ref.owner) : ((GuestObject) instance).type;
                            if (!"<init>".equals(ref.name)) {
                                while (target != null && !target.methods.containsKey(ref.name + ref.descriptor)) {
                                    if (target.parent != null && CoreHost.supports(target.parent)) {
                                        ref = new Member(target.parent, ref.name, ref.descriptor);
                                        target = null;
                                        break;
                                    }
                                    target = parent(target);
                                }
                            }
                            result = target == null ? invokeCore(ref, instance, call) :
                                    execute(target, ref.name, ref.descriptor, instance, call, budget, depth + 1);
                        } else if (CoreHost.supports(ref.owner) || instance instanceof CoreHost.Ref) {
                            result = invokeCore(ref, instance, call);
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
                    else if (CoreHost.supports(type)) stack.add(new CoreHost.Ref(type));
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
                case 191: {
                    Object thrown = pop(stack);
                    if (thrown == null) throw new NullPointerException();
                    if (!isInstance(thrown, "java/lang/Throwable")) throw new VerifyError("Invalid athrow");
                    throw new GuestThrown(thrown);
                }
                case 194: {
                    GuestThreads.Monitor monitor = threads.monitor(pop(stack));
                    threads.acquire(monitor);
                    acquired.add(monitor);
                    break;
                }
                case 195: {
                    GuestThreads.Monitor monitor = threads.monitor(pop(stack));
                    int index = acquired.lastIndexOf(monitor);
                    if (index < 0) throw new IllegalMonitorStateException();
                    acquired.remove(index);
                    monitor.lock.unlock();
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
                        if (slots > MAX_ARRAY_LENGTH + 1L) throw new VmLimit("Guest multidimensional array limit exceeded");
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
                    } else if (wideOp == 169) pc = integer(locals[index]);
                    else throw new UnsupportedOperationException("Guest wide opcode " + wideOp);
                    break;
                }
                case 200: pc = start + s4(code, pc); break;
                case 201: stack.add(pc + 4); pc = start + s4(code, pc); break;
                default: throw new UnsupportedOperationException("Guest opcode " + op + " at " + owner + "." + name + ":" + start);
            }
            } catch (GuestThrown failure) {
                pc = handleException(method, start, stack, failure.value);
                if (pc < 0) throw failure;
            } catch (GuestStreamException failure) {
                pc = handleException(method, start, stack, failure.guest.value);
                if (pc < 0) throw failure.guest;
            } catch (IOException | RuntimeException failure) {
                if (Boolean.getBoolean("jp.trace") && depth < 8) System.err.println(cls.name + "." + name + ":" + start + ": " + failure);
                if (!CoreHost.catchable(failure)) throw failure;
                pc = handleException(method, start, stack, failure);
                if (pc < 0) throw failure;
            } catch (InterruptedException failure) {
                pc = handleException(method, start, stack, failure);
                if (pc < 0) throw new GuestThrown(failure);
            }
            if (pc < 0 || pc >= code.length) throw new VerifyError("Invalid guest program counter");
            if (stack.size() > method.stack) throw new VerifyError("Guest stack overflow");
        }
        throw new VerifyError("Missing return");
        } finally {
            if (previous == null) streamContext.remove();
            else streamContext.set(previous);
            for (int i = acquired.size() - 1; i >= 0; i--) acquired.get(i).lock.unlock();
            if (implicit != null) implicit.lock.unlock();
        }
    }

    static int arrayLength(int length) {
        if (length < 0) throw new NegativeArraySizeException();
        if (length > MAX_ARRAY_LENGTH) throw new VmLimit("Guest array limit exceeded");
        return length;
    }

    private Object invokeMidletHost(Member ref, Object[] args) {
        switch (ref.name + ref.descriptor) {
            case "<init>()V": return null;
            case "getAppProperty(Ljava/lang/String;)Ljava/lang/String;":
                return jar.property(CoreHost.string(args[0]));
            case "platformRequest(Ljava/lang/String;)Z": return 0;
            case "notifyPaused()V": case "resumeRequest()V": return null;
            case "notifyDestroyed()V":
                destroyed = true;
                return null;
            default: throw new NoSuchMethodError(MIDLET + "." + ref.name + ref.descriptor);
        }
    }

    private Object constant(ClassData cls, int index) {
        if (cls.tags[index] == 7) return classReference(cls.className(index));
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

    private synchronized CoreHost.ClassRef classReference(String name) {
        CoreHost.ClassRef ref = classReferences.get(name);
        if (ref == null) {
            ref = new CoreHost.ClassRef(name);
            classReferences.put(name, ref);
        }
        return ref;
    }

    private Object createImage(String key, Object[] args) throws IOException {
        switch (key) {
            case "createImage(Ljava/lang/String;)Ljavax/microedition/lcdui/Image;":
                { String path = CoreHost.string(args[0]); byte[] bytes = jar.resource(path); if (bytes == null) throw new IOException("Missing image: " + path); return MidpImage.decode(bytes); }
            case "createImage(II)Ljavax/microedition/lcdui/Image;":
                return new MidpImage(integer(args[0]), integer(args[1]), true);
            case "createImage([BII)Ljavax/microedition/lcdui/Image;": {
                byte[] data = (byte[]) args[0];
                int offset = integer(args[1]), len = integer(args[2]);
                if (offset < 0 || len < 0 || offset > data.length - len) throw new ArrayIndexOutOfBoundsException();
                try { return MidpImage.decode(Arrays.copyOfRange(data, offset, offset + len)); } catch (IOException failure) { throw new IllegalArgumentException("Cannot decode image", failure); }
            }
            case "createImage(Ljavax/microedition/lcdui/Image;)Ljavax/microedition/lcdui/Image;": {
                MidpImage source = (MidpImage) args[0];
                if (!source.mutable) return source;
                MidpImage image = new MidpImage(source.width, source.height, false);
                System.arraycopy(source.pixels, 0, image.pixels, 0, image.pixels.length);
                return image;
            }
            case "createRGBImage([IIIZ)Ljavax/microedition/lcdui/Image;": {
                int[] data = (int[]) args[0];
                MidpImage image = new MidpImage(integer(args[1]), integer(args[2]), false);
                System.arraycopy(data, 0, image.pixels, 0, image.pixels.length);
                if (integer(args[3]) == 0)
                    for (int i = 0; i < image.pixels.length; i++) image.pixels[i] |= 0xff000000;
                return image;
            }
            case "createImage(Ljavax/microedition/lcdui/Image;IIIII)Ljavax/microedition/lcdui/Image;":
                return MidpImage.region((MidpImage)args[0],integer(args[1]),integer(args[2]),integer(args[3]),integer(args[4]),integer(args[5]));
            case "createImage(Ljava/io/InputStream;)Ljavax/microedition/lcdui/Image;": {
                InputStream in=inputStream(args[0]); ByteArrayOutputStream out=new ByteArrayOutputStream();
                byte[] buf=new byte[8192];int n;
                while((n=in.read(buf))!=-1){if(out.size()+n>16*1024*1024)throw new IOException("Image exceeds limit");out.write(buf,0,n);}
                return MidpImage.decode(out.toByteArray());
            }
            default: throw new NoSuchMethodError(MidpImage.OWNER + "." + key);
        }
    }

    private String guestType(Object value) {
        if (value instanceof GuestObject) return ((GuestObject) value).type.name;
        if (value instanceof ReferenceArray) return ((ReferenceArray) value).descriptor;
        if (value instanceof CoreHost.Ref) return ((CoreHost.Ref) value).owner;
        if (value instanceof CoreHost.ClassRef) return "java/lang/Class";
        if (value instanceof RandomHost.Reference) return RandomHost.OWNER;
        if (value instanceof AtomicHost.Reference) return AtomicHost.OWNER;
        if (value == display) return DISPLAY;
        if (value instanceof MidpGraphics) return GRAPHICS;
        if (value instanceof MidpImage) return MidpImage.OWNER;
        return value.getClass().getName().replace('.', '/');
    }

    private Object invokeCore(Member ref, Object instance, Object[] args) throws IOException, InterruptedException {
        String key = ref.name + ref.descriptor;
        if (ref.owner.equals(RmsHost.STORE) || ref.owner.equals(RmsHost.ENUM))
            return rms.invoke(ref.owner, key, instance, args);
        if (UtilityHost.supports(ref.owner)) return utilities.invoke(ref.owner, key, instance, args);
        if (NetworkHost.supports(ref.owner)) return network.invoke(ref.owner, key, instance, args);
        if (LcduiHost.supports(ref.owner)) {
            CoreHost.Ref host = null;
            if (instance instanceof GuestObject) {
                GuestObject guest = (GuestObject)instance;
                if (guest.host == null) guest.host = new CoreHost.Ref(ref.owner);
                host = guest.host;
            } else if (instance instanceof CoreHost.Ref) host = (CoreHost.Ref)instance;
            if ("isShown()Z".equals(key)) return current == instance ? 1 : 0;
            if ("getWidth()I".equals(key)) return graphics.width;
            if ("getHeight()I".equals(key)) return graphics.height;
            repaint = true;
            return ui.invoke(ref.owner, key, host, args);
        }
        if (ref.owner.equals("java/util/Arrays")) return arrayUtility(key, args);
        if (ref.owner.equals("java/lang/Thread")) return invokeThread(key, instance, args);
        if (ref.owner.equals("java/lang/Object") && (key.startsWith("wait(") ||
                key.equals("notify()V") || key.equals("notifyAll()V"))) {
            GuestThreads.Monitor monitor = threads.monitor(instance);
            if (!monitor.lock.isHeldByCurrentThread()) throw new IllegalMonitorStateException();
            switch (key) {
                case "notify()V": monitor.condition.signal(); return null;
                case "notifyAll()V": monitor.condition.signalAll(); return null;
                case "wait()V": monitor.condition.await(); return null;
                case "wait(J)V": {
                    long ms = (Long) args[0];
                    if (ms < 0) throw new IllegalArgumentException();
                    if (ms == 0) monitor.condition.await();
                    else monitor.condition.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
                    return null;
                }
            }
        }
        if (key.equals("getClass()Ljava/lang/Class;") && instance != null)
            return classReference(guestType(instance));
        if (ref.owner.equals("java/lang/String") && key.equals("intern()Ljava/lang/String;")) {
            String value = CoreHost.string(instance);
            String existing = strings.get(value);
            if (existing == null) { strings.put(value, value); return value; }
            return existing;
        }
        if (ref.owner.equals("java/lang/Class")) {
            if (key.equals("forName(Ljava/lang/String;)Ljava/lang/Class;")) {
                String name = CoreHost.string(args[0]).replace('.', '/');
                if (!jar.hasClass(name) && !CoreHost.supports(name))
                    throw new NoClassDefFoundError(name);
                return classReference(name);
            }
            CoreHost.ClassRef type = (CoreHost.ClassRef) instance;
            switch (key) {
                case "getClassLoader()Ljava/lang/ClassLoader;": {
                    String name = type.name;
                    while (name.startsWith("[")) name = componentType(name);
                    return jar.hasClass(name) && !hostRoot(name) ? guestLoader : null;
                }
                case "getName()Ljava/lang/String;": return type.name.replace('/', '.');
                case "getSimpleName()Ljava/lang/String;": return type.name.substring(Math.max(type.name.lastIndexOf('/'), type.name.lastIndexOf('$')) + 1);
                case "isInstance(Ljava/lang/Object;)Z": return isInstance(args[0], type.name) ? 1 : 0;
                case "isAssignableFrom(Ljava/lang/Class;)Z":
                    return assignable(((CoreHost.ClassRef) args[0]).name, type.name) ? 1 : 0;
                case "getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;": {
                    String path = CoreHost.string(args[0]);
                    if (!path.startsWith("/")) {
                        int slash = type.name.lastIndexOf('/');
                        if (slash >= 0) path = type.name.substring(0, slash + 1) + path;
                    }
                    byte[] bytes = jar.resource(path);
                    return bytes == null ? null : new CoreHost.Ref("java/io/ByteArrayInputStream", new ByteArrayInputStream(bytes));
                }
            }
        }
        if (ref.owner.equals("java/lang/ClassLoader") && instance == guestLoader) {
            switch (key) {
                case "getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;": {
                    String path = CoreHost.string(args[0]);
                    byte[] bytes = path.startsWith("/") ? null : jar.resource(path);
                    return bytes == null ? null : new CoreHost.Ref("java/io/ByteArrayInputStream", new ByteArrayInputStream(bytes));
                }
                case "loadClass(Ljava/lang/String;)Ljava/lang/Class;": {
                    String name = CoreHost.string(args[0]).replace('.', '/');
                    if (!jar.hasClass(name) && !hostRoot(name) &&
                            !AtomicHost.OWNER.equals(name) && !RandomHost.OWNER.equals(name))
                        throw new GuestThrown(new CoreHost.Ref("java/lang/ClassNotFoundException", name));
                    return classReference(name);
                }
            }
        }
        if (ref.owner.equals("java/lang/System")) {
            switch (key) {
                case "currentTimeMillis()J": return System.currentTimeMillis();
                case "nanoTime()J": return System.nanoTime();
                case "identityHashCode(Ljava/lang/Object;)I": return System.identityHashCode(args[0]);
                case "gc()V": return null;
                case "setOut(Ljava/io/PrintStream;)V": guestOut = args[0]; return null;
                case "setErr(Ljava/io/PrintStream;)V": guestErr = args[0]; return null;
                case "getProperty(Ljava/lang/String;)Ljava/lang/String;":
                    switch (CoreHost.string(args[0])) {
                        case "microedition.platform": return "J2MEPlay";
                        case "microedition.configuration": return "CLDC-1.1";
                        case "microedition.profiles": return "MIDP-2.0";
                        case "microedition.encoding": case "file.encoding": return "UTF-8";
                        case "microedition.locale": return "en-US";
                        case "line.separator": return "\n";
                        default: return null;
                    }
                case "arraycopy(Ljava/lang/Object;ILjava/lang/Object;II)V":
                    copyArray(args[0], integer(args[1]), args[2], integer(args[3]), integer(args[4]));
                    return null;
                case "exit(I)V": destroyed = true; throw new VmLimit("Guest requested exit");
            }
        }
        if (instance instanceof GuestObject && !ref.owner.equals("java/lang/Object")) {
            GuestObject guest = (GuestObject) instance;
            if (guest.host == null) {
                if (!ref.name.equals("<init>")) throw new NoSuchMethodError(ref.owner + "." + key);
                guest.host = new CoreHost.Ref(ref.owner);
            }
            if (guest.host.value == null && ref.owner.equals("java/io/InputStream") &&
                    !ref.name.equals("<init>")) return new GuestInput(guest).base(key, args);
            if (guest.host.value == null && ref.owner.equals("java/io/OutputStream") &&
                    !ref.name.equals("<init>")) return new GuestOutput(guest).base(key, args);
            instance = guest.host;
        }
        if (key.equals("<init>(Ljava/io/InputStream;)V") && ref.owner.equals("java/io/DataInputStream"))
            args[0] = new CoreHost.Ref("java/io/InputStream", inputStream(args[0]));
        if (key.equals("<init>(Ljava/io/OutputStream;)V") &&
                (ref.owner.equals("java/io/PrintStream") || ref.owner.equals("java/io/DataOutputStream")))
            args[0] = new CoreHost.Ref("java/io/OutputStream", outputStream(args[0]));
        return CoreHost.invoke(ref.owner, key, instance, args);
    }

    private static final class ExecutionContext {
        final int[] budget;
        final int depth;
        ExecutionContext(int[] budget, int depth) { this.budget = budget; this.depth = depth; }
    }

    private ClassData streamOverride(GuestObject object, String key) throws IOException {
        for (ClassData cls = object.type; cls != null; cls = parent(cls)) {
            MethodData method = cls.methods.get(key);
            if (method != null && method.code != null && (method.access & 8) == 0) return cls;
        }
        return null;
    }

    private Object streamCallback(GuestObject object, ClassData cls, String name, String descriptor,
                                  Object... args) throws IOException {
        ExecutionContext context = streamContext.get();
        if (context == null) throw new IllegalStateException("Guest stream outside execution");
        try {
            return execute(cls, name, descriptor, object, args, context.budget, context.depth + 1);
        } catch (GuestThrown error) {
            if (isInstance(error.value, "java/io/IOException")) {
                if (error.value instanceof IOException) throw (IOException) error.value;
                throw new GuestStreamException(error);
            }
            throw error;
        }
    }

    private static final class GuestStreamException extends IOException {
        final GuestThrown guest;
        GuestStreamException(GuestThrown guest) { this.guest = guest; }
    }

    private InputStream inputStream(Object value) {
        if (value instanceof GuestObject) return new GuestInput((GuestObject) value);
        return (InputStream) CoreHost.value(value);
    }

    private OutputStream outputStream(Object value) {
        if (value instanceof GuestObject) return new GuestOutput((GuestObject) value);
        return (OutputStream) CoreHost.value(value);
    }

    private final class GuestInput extends InputStream {
        private final GuestObject object;
        GuestInput(GuestObject object) { this.object = object; }
        private InputStream backing() {
            return object.host != null && object.host.value instanceof InputStream ?
                    (InputStream) object.host.value : null;
        }
        @Override public int read() throws IOException {
            ClassData cls = streamOverride(object, "read()I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "()I"));
            if (backing() != null) return backing().read();
            throw new AbstractMethodError("InputStream.read()I");
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            ClassData cls = streamOverride(object, "read([BII)I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "([BII)I", bytes, offset, length));
            return backing() != null ? backing().read(bytes, offset, length) : super.read(bytes, offset, length);
        }
        @Override public int read(byte[] bytes) throws IOException {
            ClassData cls = streamOverride(object, "read([B)I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "([B)I", bytes));
            return super.read(bytes);
        }
        @Override public int available() throws IOException {
            ClassData cls = streamOverride(object, "available()I");
            if (cls != null) return integer(streamCallback(object, cls, "available", "()I"));
            return backing() != null ? backing().available() : 0;
        }
        @Override public long skip(long count) throws IOException {
            ClassData cls = streamOverride(object, "skip(J)J");
            if (cls != null) return (Long) streamCallback(object, cls, "skip", "(J)J", count);
            return super.skip(count);
        }
        @Override public void close() throws IOException {
            ClassData cls = streamOverride(object, "close()V");
            if (cls != null) streamCallback(object, cls, "close", "()V");
            else if (backing() != null) backing().close();
        }
        @Override public void reset() throws IOException {
            ClassData cls = streamOverride(object, "reset()V");
            if (cls != null) streamCallback(object, cls, "reset", "()V");
            else if (backing() != null) backing().reset();
            else super.reset();
        }
        @Override public void mark(int limit) {
            try {
                ClassData cls = streamOverride(object, "mark(I)V");
                if (cls != null) streamCallback(object, cls, "mark", "(I)V", limit);
                else if (backing() != null) backing().mark(limit);
            } catch (IOException e) { throw new GuestThrown(e); }
        }
        @Override public boolean markSupported() {
            try {
                ClassData cls = streamOverride(object, "markSupported()Z");
                if (cls != null) return integer(streamCallback(object, cls, "markSupported", "()Z")) != 0;
                return backing() != null && backing().markSupported();
            } catch (IOException e) { throw new GuestThrown(e); }
        }
        Object base(String key, Object[] args) throws IOException {
            switch (key) {
                case "read([B)I": return super.read((byte[]) args[0]);
                case "read([BII)I": return super.read((byte[]) args[0], integer(args[1]), integer(args[2]));
                case "skip(J)J": return super.skip((Long) args[0]);
                case "available()I": return super.available();
                case "close()V": super.close(); return null;
                case "mark(I)V": super.mark(integer(args[0])); return null;
                case "reset()V": super.reset(); return null;
                case "markSupported()Z": return super.markSupported() ? 1 : 0;
                default: throw new AbstractMethodError("InputStream." + key);
            }
        }
    }

    private final class GuestOutput extends OutputStream {
        private final GuestObject object;
        GuestOutput(GuestObject object) { this.object = object; }
        private OutputStream backing() {
            return object.host != null && object.host.value instanceof OutputStream ?
                    (OutputStream) object.host.value : null;
        }
        @Override public void write(int value) throws IOException {
            ClassData cls = streamOverride(object, "write(I)V");
            if (cls != null) streamCallback(object, cls, "write", "(I)V", value);
            else if (backing() != null) backing().write(value);
            else throw new AbstractMethodError("OutputStream.write(I)V");
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            ClassData cls = streamOverride(object, "write([BII)V");
            if (cls != null) streamCallback(object, cls, "write", "([BII)V", bytes, offset, length);
            else if (backing() != null) backing().write(bytes, offset, length);
            else super.write(bytes, offset, length);
        }
        @Override public void write(byte[] bytes) throws IOException {
            ClassData cls = streamOverride(object, "write([B)V");
            if (cls != null) streamCallback(object, cls, "write", "([B)V", bytes);
            else super.write(bytes);
        }
        @Override public void flush() throws IOException {
            ClassData cls = streamOverride(object, "flush()V");
            if (cls != null) streamCallback(object, cls, "flush", "()V");
            else if (backing() != null) backing().flush();
        }
        @Override public void close() throws IOException {
            ClassData cls = streamOverride(object, "close()V");
            if (cls != null) streamCallback(object, cls, "close", "()V");
            else if (backing() != null) backing().close();
        }
        Object base(String key, Object[] args) throws IOException {
            switch (key) {
                case "write([B)V": super.write((byte[]) args[0]); return null;
                case "write([BII)V": super.write((byte[]) args[0], integer(args[1]), integer(args[2])); return null;
                case "flush()V": super.flush(); return null;
                case "close()V": super.close(); return null;
                default: throw new AbstractMethodError("OutputStream." + key);
            }
        }
    }

    private LcduiHost.State uiRef(Object instance) {
        CoreHost.Ref ref = instance instanceof GuestObject ? ((GuestObject) instance).host : (CoreHost.Ref) instance;
        if (ref == null || !(ref.value instanceof LcduiHost.State)) throw new IllegalStateException("Uninitialized displayable");
        return (LcduiHost.State) ref.value;
    }

    private void callback(Object listener, String name, String descriptor, Object... args) throws IOException {
        if (!(listener instanceof GuestObject)) throw new IllegalArgumentException("Invalid listener");
        ClassData owner = methodOwner(((GuestObject)listener).type, name + descriptor);
        execute(owner, name, descriptor, listener, args, new int[]{MAX_STEPS}, 0);
    }

    private Object arrayUtility(String key, Object[] a) {
        switch (key) {
            case "fill([II)V": Arrays.fill((int[])a[0], integer(a[1])); return null;
            case "fill([IIII)V": Arrays.fill((int[])a[0], integer(a[1]), integer(a[2]), integer(a[3])); return null;
            case "fill([BB)V": Arrays.fill((byte[])a[0], (byte)integer(a[1])); return null;
            case "fill([ZZ)V": Arrays.fill((boolean[])a[0], integer(a[1]) != 0); return null;
            case "fill([CC)V": Arrays.fill((char[])a[0], (char)integer(a[1])); return null;
            case "fill([Ljava/lang/Object;Ljava/lang/Object;)V": Arrays.fill(referenceValues(a[0]), a[1]); return null;
            case "sort([I)V": Arrays.sort((int[])a[0]); return null;
            case "equals([B[B)Z": return Arrays.equals((byte[])a[0], (byte[])a[1]) ? 1 : 0;
            case "equals([I[I)Z": return Arrays.equals((int[])a[0], (int[])a[1]) ? 1 : 0;
            case "binarySearch([II)I": return Arrays.binarySearch((int[])a[0], integer(a[1]));
            default: throw new NoSuchMethodError("java/util/Arrays." + key);
        }
    }

    private GuestThreads.State threadState(Object reference) {
        CoreHost.Ref host;
        if (reference instanceof GuestObject) {
            GuestObject object = (GuestObject) reference;
            if (object.host == null) object.host = new CoreHost.Ref("java/lang/Thread");
            host = object.host;
        } else host = (CoreHost.Ref) reference;
        if (host.value == null) host.value = new GuestThreads.State(reference);
        return (GuestThreads.State) host.value;
    }

    private Object invokeThread(String key, Object reference, Object[] args) throws IOException, InterruptedException {
        switch (key) {
            case "currentThread()Ljava/lang/Thread;": return threads.current().reference;
            case "sleep(J)V": {
                long ms = (Long) args[0];
                if (ms < 0) throw new IllegalArgumentException();
                while (ms > 0 && !threads.stopped()) {
                    long part = Math.min(ms, 250L);
                    Thread.sleep(part);
                    ms -= part;
                }
                if (threads.stopped()) throw new VmLimit("Guest thread stopped");
                return null;
            }
            case "yield()V": Thread.yield(); return null;
            case "interrupted()Z": return Thread.interrupted() ? 1 : 0;
        }
        GuestThreads.State state = threadState(reference);
        switch (key) {
            case "<init>()V": return null;
            case "<init>(Ljava/lang/String;)V": state.name = CoreHost.string(args[0]); return null;
            case "<init>(Ljava/lang/Runnable;)V":
            case "<init>(Ljava/lang/Runnable;Ljava/lang/String;)V": state.target = args[0]; if (args.length > 1) state.name = CoreHost.string(args[1]); return null;
            case "start()V": threads.start(state); return null;
            case "run()V": if (state.target != null) runRunnable(state.target); return null;
            case "interrupt()V": if (state.thread != null) state.thread.interrupt(); return null;
            case "isInterrupted()Z": return state.thread != null && state.thread.isInterrupted() ? 1 : 0;
            case "isAlive()Z": return state.thread != null && state.thread.isAlive() ? 1 : 0;
            case "join()V": if (state.thread != null) state.thread.join(); return null;
            case "join(J)V": if (state.thread != null) state.thread.join((Long) args[0]); return null;
            case "getName()Ljava/lang/String;": return state.name;
            case "setName(Ljava/lang/String;)V": state.name = CoreHost.string(args[0]); return null;
            case "setDaemon(Z)V": if (state.started) throw new IllegalThreadStateException(); state.daemon = integer(args[0]) != 0; return null;
            case "isDaemon()Z": return state.daemon ? 1 : 0;
            case "getPriority()I": return state.priority;
            case "setPriority(I)V": int priority = integer(args[0]); if (priority < 1 || priority > 10) throw new IllegalArgumentException(); state.priority = priority; return null;
            default: throw new NoSuchMethodError("Thread." + key);
        }
    }

    private void runThread(Object reference) throws IOException {
        if (reference instanceof GuestObject) {
            ClassData owner = ((GuestObject) reference).type;
            while (owner != null && !owner.methods.containsKey("run()V")) owner = parent(owner);
            if (owner != null) {
                execute(owner, "run", "()V", reference, new Object[0], new int[]{MAX_STEPS}, 0);
                return;
            }
        }
        Object target = threadState(reference).target;
        if (target != null) runRunnable(target);
    }

    private void runRunnable(Object receiver) throws IOException {
        if (!(receiver instanceof GuestObject)) throw new IllegalArgumentException("Invalid Runnable");
        ClassData owner = methodOwner(((GuestObject) receiver).type, "run()V");
        execute(owner, "run", "()V", receiver, new Object[0], new int[]{MAX_STEPS}, 0);
    }

    Throwable workerFailure() { return threads.failure; }

    private void copyArray(Object source, int from, Object target, int to, int length) throws IOException {
        if (source == null || target == null) throw new NullPointerException();
        if ((source instanceof ReferenceArray || source instanceof Object[]) &&
                (target instanceof ReferenceArray || target instanceof Object[])) {
            Object[] src = referenceValues(source), dst = referenceValues(target);
            if (from < 0 || to < 0 || length < 0 || from > src.length - length || to > dst.length - length)
                throw new ArrayIndexOutOfBoundsException();
            Object[] values = Arrays.copyOfRange(src, from, from + length);
            for (int i = 0; i < length; i++) arraySet(83, target, to + i, values[i]);
        } else if (source instanceof ReferenceArray || target instanceof ReferenceArray) {
            throw new ArrayStoreException();
        } else System.arraycopy(source, from, target, to, length);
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
        threads.stop();
        network.close();
        threads.awaitStop();
        midlet = null;
        canvas = null;
        current = null;
        heldKeys.clear();
        classes.clear();
        strings.clear();
        classReferences.clear();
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
        final List<ExceptionHandler> handlers = new ArrayList<>();
    }

    private static final class ExceptionHandler {
        final int start, end, target;
        final String type;
        ExceptionHandler(int start, int end, int target, String type) {
            this.start = start; this.end = end; this.target = target; this.type = type;
        }
    }

    static final class VmLimit extends IllegalArgumentException {
        VmLimit(String message) { super(message); }
    }

    static final class GuestThrown extends RuntimeException {
        final Object value;
        GuestThrown(Object value) { this.value = value; }
        @Override public String toString() {
            if (value instanceof CoreHost.Ref) {
                CoreHost.Ref ref = (CoreHost.Ref)value;
                return ref.owner.replace('/', '.') + ": " + ref.value;
            }
            return String.valueOf(value);
        }
    }

    private int handleException(MethodData method, int pc, ArrayList<Object> stack, Object value)
            throws IOException {
        for (ExceptionHandler handler : method.handlers) {
            if (pc >= handler.start && pc < handler.end &&
                    (handler.type == null || isInstance(value, handler.type))) {
                stack.clear();
                stack.add(value);
                return handler.target;
            }
        }
        return -1;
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
        final Map<FieldData, Object> values = Collections.synchronizedMap(new HashMap<FieldData, Object>());
        CoreHost.Ref host;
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
        final Map<FieldData, Object> staticValues = Collections.synchronizedMap(new HashMap<FieldData, Object>());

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
                    int handlers = c.readUnsignedShort();
                    for (int h = 0; h < handlers; h++) {
                        int start = c.readUnsignedShort(), end = c.readUnsignedShort();
                        int target = c.readUnsignedShort(), type = c.readUnsignedShort();
                        if (start >= end || end > len || target >= len)
                            throw new ClassFormatError("Invalid exception handler");
                        m.handlers.add(new ExceptionHandler(start, end, target,
                                type == 0 ? null : className(type)));
                    }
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
