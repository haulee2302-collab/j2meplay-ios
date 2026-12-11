package com.j2meplay.aot;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

/** AOT host-library bindings. Guest names can only select pre-registered methods. */
final class HostBridge {
    private static final Map<String, Method> METHODS = new HashMap<>();
    static {
        register(String.class, "contains", "contentEquals", "split", "replace", "replaceAll",
                "replaceFirst", "matches", "subSequence", "isEmpty", "lastIndexOf", "compareToIgnoreCase",
                "codePointAt", "codePointBefore", "codePointCount", "offsetByCodePoints");
        register(Character.class, "isDigit", "isLetter", "isLetterOrDigit", "isWhitespace",
                "isSpaceChar", "isUpperCase", "isLowerCase", "toUpperCase", "toLowerCase",
                "toTitleCase", "digit", "forDigit", "getNumericValue", "getType", "toString");
        register(CharSequence.class, "length", "charAt", "subSequence", "toString");
    }

    private static void register(Class<?> owner, String... names) {
        for (Method method : owner.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) continue;
            boolean allowed = false;
            for (String name : names) if (name.equals(method.getName())) allowed = true;
            if (!allowed || !safeType(method.getReturnType())) continue;
            StringBuilder key = new StringBuilder(owner.getName().replace('.', '/'));
            key.append('.').append(method.getName()).append('(');
            for (Class<?> type : method.getParameterTypes()) {
                if (!safeType(type)) { allowed = false; break; }
                key.append(descriptor(type));
            }
            if (allowed) METHODS.put(key.append(')').append(descriptor(method.getReturnType())).toString(), method);
        }
    }

    private static boolean safeType(Class<?> type) {
        return type.isPrimitive() || type == String.class || type == CharSequence.class ||
                type == String[].class || type == StringBuffer.class;
    }

    private static String descriptor(Class<?> type) {
        if (type == void.class) return "V";
        if (type == boolean.class) return "Z";
        if (type == char.class) return "C";
        if (type == byte.class) return "B";
        if (type == short.class) return "S";
        if (type == int.class) return "I";
        if (type == long.class) return "J";
        if (type == float.class) return "F";
        if (type == double.class) return "D";
        String name = type.getName().replace('.', '/');
        return type.isArray() ? name : "L" + name + ";";
    }

    static boolean supports(String owner, String signature) {
        return METHODS.containsKey(owner + "." + signature);
    }

    static Object invoke(String owner, String signature, Object receiver, Object[] args) throws IOException {
        Method method = METHODS.get(owner + "." + signature);
        Class<?>[] parameters = method.getParameterTypes();
        Object[] values = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object value = CoreHost.value(args[i]);
            if (parameters[i] == boolean.class) value = ((Number)value).intValue() != 0;
            else if (parameters[i] == char.class) value = (char)((Number)value).intValue();
            else if (parameters[i] == byte.class) value = ((Number)value).byteValue();
            else if (parameters[i] == short.class) value = ((Number)value).shortValue();
            values[i] = value;
        }
        try {
            Object value = method.invoke(CoreHost.value(receiver), values);
            if (value instanceof Boolean) return (Boolean)value ? 1 : 0;
            if (value instanceof Character) return (int)(Character)value;
            if (value instanceof Byte || value instanceof Short) return ((Number)value).intValue();
            if (value instanceof String[]) return GuestVm.stringArray((String[])value);
            return value;
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException) throw (IOException)cause;
            if (cause instanceof RuntimeException) throw (RuntimeException)cause;
            if (cause instanceof Error) throw (Error)cause;
            throw new IllegalStateException("Host library invocation failed", cause);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Host library binding unavailable", failure);
        }
    }
}
