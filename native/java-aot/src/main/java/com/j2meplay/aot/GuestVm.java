package com.j2meplay.aot;

import java.io.*;
import java.util.*;
import com.j2meplay.aot.ClassFileParser.*;

/**
 * Java AOT guest interpreter under development.
 * Each instance owns its guest archive and class cache.
 * Unsupported opcodes fail explicitly until their semantics are implemented.
 */
public final class GuestVm implements Closeable {
    static final int MAX_STEPS = 20_000_000;
    static final int MAX_ARRAY_LENGTH = 65536; // Host collections and strings.
    static final long MAX_ARRAY_BYTES = 8L * 1024 * 1024;
    static final String MIDLET = "javax/microedition/midlet/MIDlet";
    static final String GAME_CANVAS = "javax/microedition/lcdui/game/GameCanvas";
    static final String CANVAS = "javax/microedition/lcdui/Canvas";
    static final String DISPLAY = "javax/microedition/lcdui/Display";
    private static final String DISPLAYABLE = "javax/microedition/lcdui/Displayable";
    static final String GRAPHICS = "javax/microedition/lcdui/Graphics";
    private final GuestJar jar;
    private final RmsHost rms;
    private final UtilityHost utilities = new UtilityHost();
    private final NetworkHost network;
    private final LcduiHost ui = new LcduiHost(this::callback);
    private final MidpGraphics graphics;
    final Object display = new Object();
    private volatile GuestObject canvas;
    private volatile Object current;
    private final java.util.concurrent.atomic.AtomicBoolean repaint = new java.util.concurrent.atomic.AtomicBoolean();
    private final Set<Integer> heldKeys = Collections.synchronizedSet(new HashSet<Integer>());
    private final java.util.concurrent.ArrayBlockingQueue<Object> serialEvents =
            new java.util.concurrent.ArrayBlockingQueue<>(128);
    private volatile Runnable serialWakeup;
    void setSerialWakeup(Runnable wakeup) { serialWakeup = wakeup; }
    boolean hasSerialEvents() { return !serialEvents.isEmpty(); }
    void runSerialEvent() throws IOException {
        Object event = serialEvents.poll();
        if (event != null && !destroyed) runRunnable(event);
    }
    final Map<ClassData, ClassState> classStates = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, ClassData> classes = Collections.synchronizedMap(new HashMap<String, ClassData>());
    private final Map<String, String> strings = Collections.synchronizedMap(new HashMap<String, String>());
    private final Map<String, CoreHost.ClassRef> classReferences = new HashMap<>();
    private final CoreHost.Ref guestLoader = new CoreHost.Ref("java/lang/ClassLoader");
    final ThreadLocal<ExecutionContext> streamContext = new ThreadLocal<>();
    private final BytecodeInterpreter interpreter = new BytecodeInterpreter(this);
    private final CoreHost.Ref defaultOutput = new CoreHost.Ref("java/io/PrintStream",
            new PrintStream(new OutputStream() { @Override public void write(int value) {} }));
    Object guestOut = defaultOutput, guestErr = defaultOutput;
    private GuestObject midlet;
    private volatile boolean destroyed;
    final GuestThreads threads = new GuestThreads(this::runThread);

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

    boolean hasCurrentDisplay() { return current != null; }
    String drainNetworkDiagnostics() { return network.drainDiagnostics(); }

    public byte[] render(boolean force) throws IOException {
        Object shown = current;
        if (destroyed || shown == null) return null;
        GuestObject target = isInstance(shown, CANVAS) ? (GuestObject) shown : null;
        boolean dirty = repaint.getAndSet(false);
        if (target != null && target.gameCanvas != null && target.gameCanvas.present(graphics))
            return current == shown ? graphics.bgra() : null;
        if (!dirty && !force && target != null) return null;
        graphics.reset();
        if (target != null) invokeCanvas(target, "paint", "(Ljavax/microedition/lcdui/Graphics;)V", graphics);
        else ui.render(uiRef(shown), graphics);
        if (current != shown) { repaint.set(true); return null; }
        return graphics.bgra();
    }

    public void key(int code, boolean down) throws IOException {
        if (destroyed || current == null) return;
        GuestObject target = canvas;
        if (target == null) { if (down) ui.key(uiRef(current), current, code); repaint.set(true); return; }
        if (target.host != null && target.host.value instanceof LcduiHost.State &&
                ui.canvasCommand(uiRef(target), target, code, down)) { repaint.set(true); return; }
        String method = down ? (heldKeys.add(code) ? "keyPressed" : "keyRepeated") : "keyReleased";
        if (!down) heldKeys.remove(code);
        if (target.gameCanvas != null) {
            if (down) target.gameCanvas.pressed(keyMask(code));
            if (target.gameCanvas.suppressKeys && keyMask(code) != 0) return;
        }
        invokeCanvas(target, method, "(I)V", code);
        repaint.set(true);
    }

    public void pointer(String phase, int x, int y) throws IOException {
        if (destroyed || current == null) return;
        if (canvas == null) { if ("up".equals(phase)) ui.pointer(uiRef(current), current, x, y, graphics); repaint.set(true); return; }
        String method = "down".equals(phase) ? "pointerPressed" :
                ("up".equals(phase) ? "pointerReleased" : "pointerDragged");
        invokeCanvas(method, "(II)V", x, y);
        repaint.set(true);
    }

    private void invokeCanvas(String name, String descriptor, Object... args) throws IOException {
        GuestObject target = canvas;
        if (target != null) invokeCanvas(target, name, descriptor, args);
    }

    private void invokeCanvas(GuestObject target, String name, String descriptor, Object... args) throws IOException {
        ClassData owner = target.type;
        while (owner != null && !owner.methods.containsKey(name + descriptor)) owner = parent(owner);
        ExecutionContext context = streamContext.get();
        if (owner != null) execute(owner, name, descriptor, target, args,
                context == null ? new int[]{MAX_STEPS} : context.budget,
                context == null ? 0 : context.depth + 1);
        else if ("paint".equals(name)) {
            if (target.gameCanvas == null) throw new AbstractMethodError("Canvas.paint");
            graphics.copyRegion(target.gameCanvas.buffer, 0, 0, graphics.width, graphics.height);
        }
    }

    boolean displayableHostMethod(Member ref) {
        switch (ref.name + ref.descriptor) {
            case "addCommand(Ljavax/microedition/lcdui/Command;)V":
            case "removeCommand(Ljavax/microedition/lcdui/Command;)V":
            case "setCommandListener(Ljavax/microedition/lcdui/CommandListener;)V":
            case "setTitle(Ljava/lang/String;)V":
            case "getTitle()Ljava/lang/String;":
            case "setTicker(Ljavax/microedition/lcdui/Ticker;)V":
            case "getTicker()Ljavax/microedition/lcdui/Ticker;":
                return true;
            default: return false;
        }
    }

    boolean canvasHostMethod(Member ref) {
        switch (ref.name + ref.descriptor) {
            case "getWidth()I": case "getHeight()I": case "repaint()V":
            case "repaint(IIII)V": case "serviceRepaints()V":
            case "setFullScreenMode(Z)V": case "hasPointerEvents()Z":
            case "hasPointerMotionEvents()Z": case "hasRepeatEvents()Z":
            case "getGameAction(I)I": case "getKeyCode(I)I":
            case "getKeyName(I)Ljava/lang/String;": case "isShown()Z":
            case "getGraphics()Ljavax/microedition/lcdui/Graphics;":
            case "getKeyStates()I": case "flushGraphics()V": case "flushGraphics(IIII)V": return true;
            default: return false;
        }
    }

    Object invokeCanvasHost(Member ref, Object instance, Object[] args) {
        GuestObject target = (GuestObject) instance;
        switch (ref.name + ref.descriptor) {
            case "<init>(Z)V":
                if (!GAME_CANVAS.equals(ref.owner)) throw new NoSuchMethodError(ref.owner + ".<init>(Z)V");
                target.gameCanvas = new GameCanvasState(graphics.width, graphics.height, integer(args[0]) != 0);
                return null;
            case "getGraphics()Ljavax/microedition/lcdui/Graphics;":
                return requireGameCanvas(target).buffer;
            case "getKeyStates()I":
                int mask = 0;
                synchronized (heldKeys) { if (canvas == target) for (int key : heldKeys) mask |= keyMask(key); }
                return requireGameCanvas(target).consumeKeys(mask);
            case "flushGraphics()V": case "flushGraphics(IIII)V":
                GameCanvasState state = requireGameCanvas(target);
                if (canvas == target) {
                    int x = args.length == 0 ? 0 : integer(args[0]);
                    int y = args.length == 0 ? 0 : integer(args[1]);
                    int w = args.length == 0 ? graphics.width : integer(args[2]);
                    int h = args.length == 0 ? graphics.height : integer(args[3]);
                    state.flush(x, y, w, h);
                }
                return null;
            case "paint(Ljavax/microedition/lcdui/Graphics;)V":
                ((MidpGraphics)args[0]).copyRegion(requireGameCanvas(target).buffer, 0, 0, graphics.width, graphics.height);
                return null;
            case "<init>()V": case "setFullScreenMode(Z)V":
            case "showNotify()V": case "hideNotify()V": case "sizeChanged(II)V": return null;
            case "getWidth()I": return graphics.width;
            case "getHeight()I": return graphics.height;
            case "repaint()V": case "repaint(IIII)V": case "serviceRepaints()V":
                repaint.set(true); return null;
            case "hasPointerEvents()Z": case "hasPointerMotionEvents()Z":
            case "hasRepeatEvents()Z": return 1;
            case "isShown()Z": return current == instance ? 1 : 0;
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

    private static GameCanvasState requireGameCanvas(GuestObject target) {
        if (target.gameCanvas == null) throw new NoSuchMethodError(GAME_CANVAS);
        return target.gameCanvas;
    }

    private static int keyMask(int code) {
        switch (code) {
            case -1: case 50: return 1 << 1;
            case -3: case 52: return 1 << 2;
            case -4: case 54: return 1 << 5;
            case -2: case 56: return 1 << 6;
            case -5: case 53: return 1 << 8;
            case 49: return 1 << 9;
            case 51: return 1 << 10;
            case 55: return 1 << 11;
            case 57: return 1 << 12;
            default: return 0;
        }
    }

    Object invokeDisplay(Member ref, Object[] args) throws IOException {
        switch (ref.name + ref.descriptor) {
            case "setCurrent(Ljavax/microedition/lcdui/Displayable;)V":
                if (args[0] != null && !isInstance(args[0], DISPLAYABLE)) throw new IllegalArgumentException("Not a Displayable");
                changeDisplay(args[0]);
                return null;
            case "getCurrent()Ljavax/microedition/lcdui/Displayable;": return current;
            case "isColor()Z": return 1;
            case "numColors()I": return 16777216;
            case "numAlphaLevels()I": return 256;
            case "callSerially(Ljava/lang/Runnable;)V":
                if (args[0] == null) throw new NullPointerException();
                if (!isInstance(args[0], "java/lang/Runnable")) throw new IllegalArgumentException("Invalid Runnable");
                if (!serialEvents.offer(args[0])) throw new VmLimit("MIDP event queue is full");
                Runnable wakeup = serialWakeup;
                if (wakeup != null) wakeup.run();
                return null;
            case "setCurrent(Ljavax/microedition/lcdui/Alert;Ljavax/microedition/lcdui/Displayable;)V":
                uiRef(args[0]).next = args[1];
                changeDisplay(args[0]); return null;
            default: throw new NoSuchMethodError(DISPLAY + "." + ref.name + ref.descriptor);
        }
    }
    private void changeDisplay(Object next) throws IOException {
        if (current == next) { repaint.set(true); return; }
        GuestObject previous = canvas;
        GuestObject target = isInstance(next, CANVAS) ? (GuestObject) next : null;
        canvas = target;
        current = next;
        heldKeys.clear();
        if (previous != null && previous.gameCanvas != null) previous.gameCanvas.consumeKeys(0);
        if (previous != null) invokeCanvas(previous, "hideNotify", "()V");
        if (target != null && current == next) {
            invokeCanvas(target, "sizeChanged", "(II)V", graphics.width, graphics.height);
            if (current == next) invokeCanvas(target, "showNotify", "()V");
        }
        repaint.set(true);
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

    synchronized ClassData load(String name) throws IOException {
        ClassData data = classes.get(name);
        if (data == null) {
            if (classes.size() >= 2048) throw new VmLimit("Guest class limit exceeded");
            byte[] bytes = jar.classBytes(name);
            if (bytes == null) throw new NoClassDefFoundError(name);
            data = ClassFileParser.parse(bytes);
            if (!name.equals(data.name)) throw new ClassFormatError("Wrong class: " + name);
            classStates.put(data, new ClassState());
            classes.put(name, data);
        }
        return data;
    }

    void initialize(ClassData cls, int[] budget, int depth) throws IOException {
        ClassState state = classStates.get(cls);
        synchronized (state) {
        if (state.initialization == 2 || state.initialization == 1) return;
        if (state.initialization == 3) throw new NoClassDefFoundError(cls.name);
        if (depth >= 128) throw new StackOverflowError();
        state.initialization = 1;
        try {
            for (FieldData field : cls.fields.values()) {
                if (field.isStatic()) {
                    Object value = field.constant == 0 ? defaultValue(field.descriptor)
                            : constant(cls, field.constant);
                    state.staticValues.put(field, value);
                }
            }
            if (!hostRoot(cls.parent) && cls.parent != null) {
                initialize(load(cls.parent), budget, depth + 1);
            }
            if (cls.methods.containsKey("<clinit>()V")) {
                execute(cls, "<clinit>", "()V", null, new Object[0], budget, depth + 1);
            }
            state.initialization = 2;
        } catch (IOException | RuntimeException | Error failure) {
            state.initialization = 3;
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

    GuestObject allocate(ClassData cls, int depth) throws IOException {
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

    ClassData parent(ClassData cls) throws IOException {
        return cls.parent == null || hostRoot(cls.parent) ? null : load(cls.parent);
    }

    private static boolean hostRoot(String name) {
        return CoreHost.supports(name) || MIDLET.equals(name) || CANVAS.equals(name) || GAME_CANVAS.equals(name);
    }

    ClassData methodOwner(ClassData cls, String key) throws IOException {
        for (int depth = 0; cls != null && depth < 128; depth++, cls = parent(cls)) {
            if (cls.methods.containsKey(key)) return cls;
        }
        throw new NoSuchMethodError(key);
    }

    FieldData resolveField(ClassData cls, Member ref) throws IOException {
        for (int depth = 0; cls != null && depth < 128; depth++, cls = parent(cls)) {
            FieldData field = cls.fields.get(ref.name + ref.descriptor);
            if (field != null) return field;
        }
        throw new NoSuchFieldError(ref.owner + "." + ref.name);
    }

    boolean isInstance(Object value, String type) throws IOException {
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
        if (GAME_CANVAS.equals(source)) return CANVAS.equals(target) || DISPLAYABLE.equals(target);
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
        return interpreter.execute(cls, name, descriptor, receiver, args, budget, depth);
    }

    static int arrayLength(int length) {
        if (length < 0) throw new NegativeArraySizeException();
        if (length > MAX_ARRAY_LENGTH) throw new VmLimit("Guest array limit exceeded: length=" + length + ", max=" + MAX_ARRAY_LENGTH);
        return length;
    }

    static int checkedArrayLength(int length, int elementBytes) {
        if (length < 0) throw new NegativeArraySizeException();
        if ((long) length * elementBytes > MAX_ARRAY_BYTES)
            throw new VmLimit("Guest array limit exceeded: length=" + length +
                    ", elementBytes=" + elementBytes + ", maxBytes=" + MAX_ARRAY_BYTES);
        return length;
    }

    static int primitiveElementBytes(int type) {
        switch (type) {
            case 4: case 8: return 1;
            case 5: case 9: return 2;
            case 6: case 10: return 4;
            case 7: case 11: return 8;
            default: throw new VerifyError("Invalid primitive array type " + type);
        }
    }

    static int arrayElementBytes(String descriptor) {
        if (descriptor.length() != 2) return 8;
        int type = "ZCFDBSIJ".indexOf(descriptor.charAt(1));
        if (type < 0) throw new VerifyError("Invalid primitive array descriptor");
        return primitiveElementBytes(type + 4);
    }

    Object invokeMidletHost(Member ref, Object[] args) {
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

    Object constant(ClassData cls, int index) {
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

    synchronized CoreHost.ClassRef classReference(String name) {
        CoreHost.ClassRef ref = classReferences.get(name);
        if (ref == null) {
            ref = new CoreHost.ClassRef(name);
            classReferences.put(name, ref);
        }
        return ref;
    }

    Object createImage(String key, Object[] args) throws IOException {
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

    Object invokeCore(Member ref, Object instance, Object[] args) throws IOException, InterruptedException {
        String key = ref.name + ref.descriptor;
        if (ref.owner.equals("java/lang/Object") && objectMethod(key))
            return baseObjectMethod(key, instance, args);
        if (key.equals("valueOf(Ljava/lang/Object;)Ljava/lang/String;") && ref.owner.equals("java/lang/String"))
            return guestString(args[0]);
        if ((ref.owner.equals("java/lang/StringBuilder") || ref.owner.equals("java/lang/StringBuffer")) &&
                key.startsWith("append(Ljava/lang/Object;)"))
            args[0] = guestString(args[0]);
        if (ref.owner.equals("java/io/PrintStream") &&
                (key.equals("print(Ljava/lang/Object;)V") || key.equals("println(Ljava/lang/Object;)V")))
            args[0] = guestString(args[0]);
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
            repaint.set(true);
            return ui.invoke(ref.owner, key, host, args);
        }
        if (ref.owner.equals("java/util/Arrays")) return arrayUtility(key, args);
        if (ref.owner.equals("java/lang/Thread")) return invokeThread(key, instance, args);
        if (ref.owner.equals("java/lang/ThreadLocal")) return invokeThreadLocal(key, instance, args);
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
            if (key.equals("forName(Ljava/lang/String;)Ljava/lang/Class;"))
                return resolveClass(CoreHost.string(args[0]), true, guestLoader);
            if (key.equals("forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;"))
                return resolveClass(CoreHost.string(args[0]), integer(args[1]) != 0, args[2]);
            CoreHost.ClassRef type = (CoreHost.ClassRef) instance;
            switch (key) {
                case "getClassLoader()Ljava/lang/ClassLoader;": {
                    String name = type.name;
                    while (name.startsWith("[")) name = componentType(name);
                    return jar.hasClass(name) && !bootstrapClass(name) ? guestLoader : null;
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
                case "loadClass(Ljava/lang/String;)Ljava/lang/Class;":
                    return resolveClass(CoreHost.string(args[0]), false, guestLoader);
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
        if ((key.equals("<init>(Ljava/io/InputStream;)V") && ref.owner.equals("java/io/DataInputStream")) ||
                (ref.owner.equals("java/io/InputStreamReader") &&
                 (key.equals("<init>(Ljava/io/InputStream;)V") || key.equals("<init>(Ljava/io/InputStream;Ljava/lang/String;)V"))))
            args[0] = new CoreHost.Ref("java/io/InputStream", inputStream(args[0]));
        if (key.equals("<init>(Ljava/io/OutputStream;)V") &&
                (ref.owner.equals("java/io/PrintStream") || ref.owner.equals("java/io/DataOutputStream")))
            args[0] = new CoreHost.Ref("java/io/OutputStream", outputStream(args[0]));
        return CoreHost.invoke(ref.owner, key, instance, args);
    }

    private static boolean bootstrapClass(String name) {
        return hostRoot(name) || DISPLAY.equals(name) || DISPLAYABLE.equals(name) ||
                GRAPHICS.equals(name) || MidpImage.OWNER.equals(name) || MidpFont.OWNER.equals(name) ||
                AtomicHost.OWNER.equals(name) || RandomHost.OWNER.equals(name);
    }

    private CoreHost.ClassRef resolveClass(String binaryName, boolean init, Object loader) throws IOException {
        if (binaryName == null) throw new NullPointerException();
        String name = binaryName.replace('.', '/');
        String component = name;
        boolean valid = loader == null || loader == guestLoader;
        int dimensions = 0;
        while (component.startsWith("[")) {
            dimensions++;
            component = component.substring(1);
        }
        boolean primitiveArray = dimensions > 0 && component.length() == 1 && "ZBCSIJFD".contains(component);
        if (dimensions > 0 && !primitiveArray) {
            if (component.startsWith("L") && component.endsWith(";") && component.length() > 2)
                component = component.substring(1, component.length() - 1);
            else valid = false;
        }
        valid &= dimensions <= 255 && !component.isEmpty() && component.indexOf(';') < 0 && component.indexOf('[') < 0;
        boolean host = primitiveArray || bootstrapClass(component);
        if (!valid || (!host && (loader != guestLoader || !jar.hasClass(component))))
            throw new GuestThrown(new CoreHost.Ref("java/lang/ClassNotFoundException", binaryName));
        if (!host) {
            ClassData cls = load(component);
            if (init && dimensions == 0) {
                ExecutionContext context = streamContext.get();
                initialize(cls, context.budget, context.depth + 1);
            }
        }
        return classReference(name);
    }

    static Object stringArray(String[] values) {
        ReferenceArray array = new ReferenceArray("[Ljava/lang/String;", arrayLength(values.length));
        System.arraycopy(values, 0, array.values, 0, values.length);
        return array;
    }

    static final class ExecutionContext {
        final int[] budget;
        final int depth;
        ExecutionContext(int[] budget, int depth) { this.budget = budget; this.depth = depth; }
    }

    ClassData virtualOverride(GuestObject object, String key) throws IOException {
        for (ClassData cls = object.type; cls != null; cls = parent(cls)) {
            MethodData method = cls.methods.get(key);
            if (method != null && method.code != null && (method.access & (8 | 2)) == 0) return cls;
        }
        return null;
    }

    static boolean objectMethod(String key) {
        return key.equals("toString()Ljava/lang/String;") || key.equals("hashCode()I") ||
                key.equals("equals(Ljava/lang/Object;)Z");
    }

    Object virtualObjectMethod(String key, Object instance, Object[] args) throws IOException {
        if (instance instanceof GuestObject) {
            GuestObject object = (GuestObject) instance;
            ClassData target = virtualOverride(object, key);
            ExecutionContext context = streamContext.get();
            if (target != null && context != null) {
                int split = key.indexOf('(');
                return execute(target, key.substring(0, split), key.substring(split), object,
                        args, context.budget, context.depth + 1);
            }
        }
        Object value = CoreHost.value(instance);
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            switch (key) {
                case "toString()Ljava/lang/String;": return value.toString();
                case "hashCode()I": return value.hashCode();
                case "equals(Ljava/lang/Object;)Z": return value.equals(CoreHost.value(args[0])) ? 1 : 0;
            }
        }
        return baseObjectMethod(key, instance, args);
    }

    private Object baseObjectMethod(String key, Object instance, Object[] args) {
        switch (key) {
            case "equals(Ljava/lang/Object;)Z": return instance == args[0] ? 1 : 0;
            case "hashCode()I": return System.identityHashCode(instance);
            case "toString()Ljava/lang/String;":
                return guestType(instance).replace('/', '.') + "@" +
                        Integer.toHexString(System.identityHashCode(instance));
            default: throw new NoSuchMethodError(key);
        }
    }

    private String guestString(Object value) throws IOException {
        if (value == null) return "null";
        return CoreHost.string(virtualObjectMethod("toString()Ljava/lang/String;", value, new Object[0]));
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

    static final class GuestStreamException extends IOException {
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
            ClassData cls = virtualOverride(object, "read()I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "()I"));
            if (backing() != null) return backing().read();
            throw new AbstractMethodError("InputStream.read()I");
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            ClassData cls = virtualOverride(object, "read([BII)I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "([BII)I", bytes, offset, length));
            return backing() != null ? backing().read(bytes, offset, length) : super.read(bytes, offset, length);
        }
        @Override public int read(byte[] bytes) throws IOException {
            ClassData cls = virtualOverride(object, "read([B)I");
            if (cls != null) return integer(streamCallback(object, cls, "read", "([B)I", bytes));
            return super.read(bytes);
        }
        @Override public int available() throws IOException {
            ClassData cls = virtualOverride(object, "available()I");
            if (cls != null) return integer(streamCallback(object, cls, "available", "()I"));
            return backing() != null ? backing().available() : 0;
        }
        @Override public long skip(long count) throws IOException {
            ClassData cls = virtualOverride(object, "skip(J)J");
            if (cls != null) return (Long) streamCallback(object, cls, "skip", "(J)J", count);
            return super.skip(count);
        }
        @Override public void close() throws IOException {
            ClassData cls = virtualOverride(object, "close()V");
            if (cls != null) streamCallback(object, cls, "close", "()V");
            else if (backing() != null) backing().close();
        }
        @Override public void reset() throws IOException {
            ClassData cls = virtualOverride(object, "reset()V");
            if (cls != null) streamCallback(object, cls, "reset", "()V");
            else if (backing() != null) backing().reset();
            else super.reset();
        }
        @Override public void mark(int limit) {
            try {
                ClassData cls = virtualOverride(object, "mark(I)V");
                if (cls != null) streamCallback(object, cls, "mark", "(I)V", limit);
                else if (backing() != null) backing().mark(limit);
            } catch (IOException e) { throw new GuestThrown(e); }
        }
        @Override public boolean markSupported() {
            try {
                ClassData cls = virtualOverride(object, "markSupported()Z");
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
            ClassData cls = virtualOverride(object, "write(I)V");
            if (cls != null) streamCallback(object, cls, "write", "(I)V", value);
            else if (backing() != null) backing().write(value);
            else throw new AbstractMethodError("OutputStream.write(I)V");
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            ClassData cls = virtualOverride(object, "write([BII)V");
            if (cls != null) streamCallback(object, cls, "write", "([BII)V", bytes, offset, length);
            else if (backing() != null) backing().write(bytes, offset, length);
            else super.write(bytes, offset, length);
        }
        @Override public void write(byte[] bytes) throws IOException {
            ClassData cls = virtualOverride(object, "write([B)V");
            if (cls != null) streamCallback(object, cls, "write", "([B)V", bytes);
            else super.write(bytes);
        }
        @Override public void flush() throws IOException {
            ClassData cls = virtualOverride(object, "flush()V");
            if (cls != null) streamCallback(object, cls, "flush", "()V");
            else if (backing() != null) backing().flush();
        }
        @Override public void close() throws IOException {
            ClassData cls = virtualOverride(object, "close()V");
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

    private Object invokeThreadLocal(String key, Object reference, Object[] args) throws IOException {
        if (key.equals("<init>()V")) return null;
        if (key.equals("initialValue()Ljava/lang/Object;")) return null;
        Map<Object, Object> values = threads.current().localValues;
        switch (key) {
            case "get()Ljava/lang/Object;":
                if (!values.containsKey(reference)) {
                    Object value = null;
                    if (reference instanceof GuestObject) {
                        GuestObject guest = (GuestObject) reference;
                        ClassData override = virtualOverride(guest, "initialValue()Ljava/lang/Object;");
                        if (override != null) {
                            ExecutionContext context = streamContext.get();
                            value = execute(override, "initialValue", "()Ljava/lang/Object;", guest,
                                    new Object[0], context.budget, context.depth + 1);
                        }
                    }
                    values.put(reference, value);
                }
                return values.get(reference);
            case "set(Ljava/lang/Object;)V": values.put(reference, args[0]); return null;
            case "remove()V": values.remove(reference); return null;
            default: throw new NoSuchMethodError("ThreadLocal." + key);
        }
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
        ExecutionContext context = streamContext.get();
        execute(owner, "run", "()V", receiver, new Object[0],
                context == null ? new int[]{MAX_STEPS} : context.budget,
                context == null ? 0 : context.depth + 1);
    }

    Throwable workerFailure() { return threads.failure; }

    static Object cloneArray(Object source) {
        if (source instanceof ReferenceArray) {
            ReferenceArray array = (ReferenceArray) source;
            ReferenceArray clone = new ReferenceArray(array.descriptor, checkedArrayLength(array.values.length, 8));
            System.arraycopy(array.values, 0, clone.values, 0, array.values.length);
            return clone;
        }
        int length = checkedArrayLength(java.lang.reflect.Array.getLength(source),
                arrayElementBytes(source.getClass().getName().replace('.', '/')));
        Object clone = java.lang.reflect.Array.newInstance(source.getClass().getComponentType(), length);
        System.arraycopy(source, 0, clone, 0, length);
        return clone;
    }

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

    static Object pop(ArrayList<Object> stack) {
        if (stack.isEmpty()) throw new VerifyError("Guest stack underflow");
        return stack.remove(stack.size() - 1);
    }

    static int integer(Object value) { return (Integer) value; }

    static int slots(Object value) {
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

    static void stackOperation(int op, ArrayList<Object> stack) {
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

    static Object primitiveArray(int type, int size) {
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

    static Object arrayGet(int op, Object array, int index) {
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

    void arraySet(int op, Object array, int index, Object value) throws IOException {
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

    static long longBinary(int op, long a, long b) {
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

    static float floatBinary(int op, float a, float b) {
        switch (op) {
            case 98: return a + b;
            case 102: return a - b;
            case 106: return a * b;
            case 110: return a / b;
            case 114: return a % b;
            default: throw new AssertionError(op);
        }
    }

    static double doubleBinary(int op, double a, double b) {
        switch (op) {
            case 99: return a + b;
            case 103: return a - b;
            case 107: return a * b;
            case 111: return a / b;
            case 115: return a % b;
            default: throw new AssertionError(op);
        }
    }

    static Object convert(int op, Number value) {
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

    static int switchTarget(byte[] code, int start, int pc, int op, int key) {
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

    static int s4(byte[] bytes, int offset) {
        return (u2(bytes, offset) << 16) | u2(bytes, offset + 2);
    }


    static int binary(int op, int a, int b) {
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

    static boolean compare(int op, int a, int b) {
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

    static int argumentCount(String descriptor) {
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

    static int u2(byte[] bytes, int offset) {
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
        serialEvents.clear();
        serialWakeup = null;
        classes.clear();
        classStates.clear();
        strings.clear();
        classReferences.clear();
        jar.close();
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

    int handleException(MethodData method, int pc, ArrayList<Object> stack, Object value)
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

    static Object multiArray(String descriptor, int[] lengths, int depth) {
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

    static final class ReferenceArray {
        final String descriptor, component;
        final Object[] values;

        ReferenceArray(String descriptor, int length) {
            this.descriptor = descriptor;
            this.component = componentType(descriptor);
            values = new Object[length];
        }
    }

    static final class GuestObject {
        final ClassData type;
        final Map<FieldData, Object> values = Collections.synchronizedMap(new HashMap<FieldData, Object>());
        CoreHost.Ref host;
        GameCanvasState gameCanvas;
        GuestObject(ClassData type) { this.type = type; }
    }


}
