package com.j2meplay.aot;

import java.io.IOException;
import java.util.ArrayList;
import com.j2meplay.aot.ClassFileParser.*;
import com.j2meplay.aot.GuestVm.*;
import static com.j2meplay.aot.GuestVm.*;

/** Executes guest bytecode; class state, host services and display belong to the runtime. */
final class BytecodeInterpreter {
    private final GuestVm vm;
    private final ThreadLocal<VmFramePool> framePools = new ThreadLocal<>();

    BytecodeInterpreter(GuestVm vm) { this.vm = vm; }

    Object execute(ClassData cls, String name, String descriptor, Object receiver, Object[] args,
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
        VmFramePool pool = framePools.get();
        if (pool == null) { pool = new VmFramePool(); framePools.set(pool); }
        VmFramePool.Frame frame = pool.acquire(method.locals, method.stack);
        Object[] locals = frame.locals;
        if (!isStatic) locals[0] = receiver;
        for (Object arg : args) {
            int slots = slots(arg);
            if (localOffset + slots > locals.length) {
                pool.release(frame);
                throw new VerifyError("Guest argument slots");
            }
            locals[localOffset] = arg;
            localOffset += slots;
        }
        ArrayList<Object> stack = frame.stack;
        byte[] code = method.code;
        int pc = 0;
        GuestThreads.Monitor implicit = null;
        ArrayList<GuestThreads.Monitor> acquired = frame.monitors;
        ExecutionContext previous = vm.streamContext.get();
        try {
            if ((method.access & 32) != 0) {
                GuestThreads.Monitor monitor = vm.threads.monitor(isStatic ? vm.classReference(cls.name) : receiver);
                vm.threads.acquire(monitor);
                implicit = monitor;
            }
            vm.streamContext.set(new ExecutionContext(budget, depth));
        while (pc < code.length) {
            if (--budget[0] < 0) {
                if (vm.threads.stopped() || !vm.threads.isWorker()) throw new VmLimit("Guest instruction budget exceeded");
                budget[0] = MAX_STEPS;
                Thread.yield();
            }
            if ((budget[0] & 1023) == 0 && vm.threads.stopped())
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
                case 18: stack.add(vm.constant(cls, code[pc++] & 255)); break;
                case 19: case 20: stack.add(vm.constant(cls, u2(code, pc))); pc += 2; break;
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
                    vm.arraySet(op, pop(stack), index, value);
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
                        if (op == 178 && ref.name.equals("out")) { stack.add(vm.guestOut); break; }
                        if (op == 178 && ref.name.equals("err")) { stack.add(vm.guestErr); break; }
                    }
                    if (op == 178 && CoreHost.supports(ref.owner)) {
                        stack.add(CoreHost.field(ref.owner, ref.name, ref.descriptor));
                        break;
                    }
                    FieldData field = vm.resolveField(vm.load(ref.owner), ref);
                    boolean staticOp = op == 178 || op == 179;
                    if (staticOp != field.isStatic()) throw new IncompatibleClassChangeError(ref.name);
                    if (staticOp) {
                        vm.initialize(field.owner, budget, depth + 1);
                        if (op == 178) stack.add(vm.classStates.get(field.owner).staticValues.get(field));
                        else vm.classStates.get(field.owner).staticValues.put(field, pop(stack));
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
                            result = vm.display;
                        } else if (MidpImage.OWNER.equals(ref.owner)) {
                            result = vm.createImage(ref.name + ref.descriptor, call);
                        } else if (CoreHost.supports(ref.owner)) {
                            result = vm.invokeCore(ref, null, call);
                        } else {
                            ClassData target = vm.methodOwner(vm.load(ref.owner), ref.name + ref.descriptor);
                            vm.initialize(target, budget, depth + 1);
                            result = execute(target, ref.name, ref.descriptor, null, call, budget, depth + 1);
                        }
                    } else {
                        Object instance = pop(stack);
                        if (instance == null) throw new NullPointerException();
                        ClassData override = null;
                        if (op != 183 && instance instanceof GuestObject && vm.isInstance(instance, ref.owner))
                            override = vm.virtualOverride((GuestObject) instance, ref.name + ref.descriptor);
                        if (override != null) {
                            result = execute(override, ref.name, ref.descriptor, instance, call, budget, depth + 1);
                        } else if (op != 183 && ref.owner.equals("java/lang/Object") && objectMethod(ref.name + ref.descriptor)) {
                            result = vm.virtualObjectMethod(ref.name + ref.descriptor, instance, call);
                        } else if (ref.owner.startsWith("[") && "clone".equals(ref.name) &&
                                "()Ljava/lang/Object;".equals(ref.descriptor)) {
                            if (!vm.isInstance(instance, ref.owner)) throw new ClassCastException(ref.owner);
                            result = cloneArray(instance);
                        } else if (instance == vm.display && DISPLAY.equals(ref.owner)) {
                            result = vm.invokeDisplay(ref, call);
                        } else if (instance instanceof MidpGraphics && GRAPHICS.equals(ref.owner)) {
                            result = ((MidpGraphics) instance).invoke(ref.name + ref.descriptor, call);
                        } else if (instance instanceof MidpImage && MidpImage.OWNER.equals(ref.owner)) {
                            result = ((MidpImage) instance).invoke(ref.name + ref.descriptor, call);
                        } else if (instance instanceof GuestObject && vm.isInstance(instance, CANVAS) &&
                                vm.isInstance(instance, ref.owner) && vm.displayableHostMethod(ref)) {
                            result = vm.invokeCore(new Member("javax/microedition/lcdui/Displayable", ref.name, ref.descriptor), instance, call);
                        } else if (instance instanceof GuestObject && vm.isInstance(instance, CANVAS) &&
                                (CANVAS.equals(ref.owner) || GAME_CANVAS.equals(ref.owner) ||
                                 (vm.canvasHostMethod(ref) && vm.isInstance(instance, ref.owner)))) {
                            result = vm.invokeCanvasHost(ref, instance, call);
                        } else if (AtomicHost.OWNER.equals(ref.owner)) {
                            result = AtomicHost.invoke((AtomicHost.Reference) instance, ref.name, ref.descriptor, call);
                        } else if (RandomHost.OWNER.equals(ref.owner)) {
                            result = RandomHost.invoke((RandomHost.Reference) instance, ref.name, ref.descriptor, call);
                        } else if (vm.isInstance(instance, MIDLET) && vm.isInstance(instance, ref.owner) &&
                                (MIDLET.equals(ref.owner) ||
                                 "getAppProperty(Ljava/lang/String;)Ljava/lang/String;".equals(ref.name + ref.descriptor) ||
                                 "notifyDestroyed()V".equals(ref.name + ref.descriptor))) {
                            result = vm.invokeMidletHost(ref, call);
                        } else if (op == 183 && "java/lang/Object".equals(ref.owner) &&
                                "<init>".equals(ref.name) && "()V".equals(ref.descriptor) &&
                                instance instanceof GuestObject) {
                            result = null;
                        } else if (instance instanceof GuestObject && vm.isInstance(instance, ref.owner) &&
                                (op != 183 || !CoreHost.supports(ref.owner))) {
                            ClassData target = op == 183 ? vm.load(ref.owner) : ((GuestObject) instance).type;
                            if (!"<init>".equals(ref.name)) {
                                while (target != null && !target.methods.containsKey(ref.name + ref.descriptor)) {
                                    if (target.parent != null && CoreHost.supports(target.parent)) {
                                        ref = new Member(target.parent, ref.name, ref.descriptor);
                                        target = null;
                                        break;
                                    }
                                    target = vm.parent(target);
                                }
                            }
                            result = target == null ? vm.invokeCore(ref, instance, call) :
                                    execute(target, ref.name, ref.descriptor, instance, call, budget, depth + 1);
                        } else if (CoreHost.supports(ref.owner) || instance instanceof CoreHost.Ref) {
                            result = vm.invokeCore(ref, instance, call);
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
                        ClassData target = vm.load(type);
                        vm.initialize(target, budget, depth + 1);
                        stack.add(vm.allocate(target, 0));
                    }
                    break;
                }
                case 188: {
                    int type = code[pc++] & 255;
                    stack.add(primitiveArray(type, checkedArrayLength(integer(pop(stack)), primitiveElementBytes(type)))); break;
                }
                case 189: {
                    String type = cls.className(u2(code, pc)); pc += 2;
                    String arrayDescriptor = type.startsWith("[") ? "[" + type : "[L" + type + ";";
                    stack.add(new ReferenceArray(arrayDescriptor, checkedArrayLength(integer(pop(stack)), 8))); break;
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
                    if (!vm.isInstance(thrown, "java/lang/Throwable")) throw new VerifyError("Invalid athrow");
                    throw new GuestThrown(thrown);
                }
                case 194: {
                    GuestThreads.Monitor monitor = vm.threads.monitor(pop(stack));
                    vm.threads.acquire(monitor);
                    acquired.add(monitor);
                    break;
                }
                case 195: {
                    GuestThreads.Monitor monitor = vm.threads.monitor(pop(stack));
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
                    long arrays = 1, bytes = 0;
                    for (int length : lengths) if (length < 0) throw new NegativeArraySizeException();
                    for (int i = 0; i < lengths.length; i++) {
                        int elementBytes = arrayElementBytes(arrayDescriptor.substring(i));
                        checkedArrayLength(lengths[i], elementBytes);
                        long perArray = 32L + (long) lengths[i] * elementBytes;
                        if (arrays > (MAX_ARRAY_BYTES - bytes) / perArray)
                            throw new VmLimit("Guest multidimensional array limit exceeded: maxBytes=" + MAX_ARRAY_BYTES);
                        bytes += arrays * perArray;
                        arrays *= lengths[i];
                    }
                    stack.add(multiArray(arrayDescriptor, lengths, 0));
                    break;
                }
                case 192: case 193: {
                    String type = cls.className(u2(code, pc)); pc += 2;
                    Object value = pop(stack);
                    boolean matches = vm.isInstance(value, type);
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
                pc = vm.handleException(method, start, stack, failure.value);
                if (pc < 0) throw failure;
            } catch (GuestStreamException failure) {
                pc = vm.handleException(method, start, stack, failure.guest.value);
                if (pc < 0) throw failure.guest;
            } catch (IOException | RuntimeException failure) {
                if (Boolean.getBoolean("jp.trace") && depth < 8) System.err.println(cls.name + "." + name + ":" + start + ": " + failure);
                if (!CoreHost.catchable(failure)) throw failure;
                pc = vm.handleException(method, start, stack, failure);
                if (pc < 0) throw failure;
            } catch (InterruptedException failure) {
                pc = vm.handleException(method, start, stack, failure);
                if (pc < 0) throw new GuestThrown(failure);
            } catch (NoClassDefFoundError | IncompatibleClassChangeError failure) {
                pc = vm.handleException(method, start, stack, failure);
                if (pc < 0) throw failure;
            }
            if (pc < 0 || pc >= code.length) throw new VerifyError("Invalid guest program counter");
            if (stack.size() > method.stack) throw new VerifyError("Guest stack overflow");
        }
        throw new VerifyError("Missing return");
        } finally {
            if (previous == null) vm.streamContext.remove();
            else vm.streamContext.set(previous);
            for (int i = acquired.size() - 1; i >= 0; i--) acquired.get(i).lock.unlock();
            if (implicit != null) implicit.lock.unlock();
            pool.release(frame);
        }
    }

}
