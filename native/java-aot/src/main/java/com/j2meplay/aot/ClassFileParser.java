package com.j2meplay.aot;

import java.io.*;
import java.util.*;

/** Parses a guest class file without loading it into the host JVM. */
final class ClassFileParser {
    private ClassFileParser() {}

    static ClassData parse(byte[] bytes) throws IOException {
        return new ClassData(bytes);
    }

    static final class Member {
        final String owner, name, descriptor;
        Member(String owner, String name, String descriptor) {
            this.owner = owner; this.name = name; this.descriptor = descriptor;
        }
    }

    static final class MethodData {
        int access, stack, locals;
        byte[] code;
        final List<ExceptionHandler> handlers = new ArrayList<>();
    }

    static final class ExceptionHandler {
        final int start, end, target;
        final String type;
        ExceptionHandler(int start, int end, int target, String type) {
            this.start = start; this.end = end; this.target = target; this.type = type;
        }
    }

    static final class FieldData {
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

    static final class ClassData {
        final Object[] pool;
        final byte[] tags;
        final Member[] members;
        final String name, parent;
        final String[] interfaces;
        final Map<String, MethodData> methods = new HashMap<>();
        final Map<String, FieldData> fields = new HashMap<>();

        ClassData(byte[] bytes) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xcafebabe) throw new ClassFormatError("Invalid magic");
            in.readUnsignedShort(); in.readUnsignedShort();
            int count = in.readUnsignedShort();
            pool = new Object[count]; tags = new byte[count]; members = new Member[count];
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
            for (int i = 1; i < tags.length; i++) {
                if (tags[i] == 9 || tags[i] == 10 || tags[i] == 11) member(i);
            }
        }

        String utf(int index) { return (String) pool[index]; }
        String className(int index) { return utf((Integer) pool[index]); }
        Object constant(int index) { return tags[index] == 8 ? utf((Integer) pool[index]) : pool[index]; }

        Member member(int index) {
            Member member = members[index];
            if (member == null) {
                int[] ref = (int[]) pool[index];
                int[] nt = (int[]) pool[ref[1]];
                member = new Member(className(ref[0]), utf(nt[0]), utf(nt[1]));
                members[index] = member;
            }
            return member;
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
