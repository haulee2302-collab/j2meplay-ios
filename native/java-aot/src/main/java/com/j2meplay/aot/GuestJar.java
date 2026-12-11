package com.j2meplay.aot;

import java.io.*;
import java.util.*;
import java.util.jar.*;
import java.util.zip.ZipEntry;

/** A read-only, lazy class and resource index belonging to one guest session. */
public final class GuestJar implements Closeable {
    private static final int MAX_ENTRY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 32768;
    private static final long MAX_ARCHIVE_BYTES = 256L * 1024 * 1024;
    private final JarFile jar;
    private final String entryClass;
    private final Manifest manifest;
    private final Map<String, ZipEntry> entries = new HashMap<>();

    public GuestJar(File file) throws IOException {
        jar = new JarFile(file, false);
        try {
            Enumeration<JarEntry> all = jar.entries();
            int count = 0;
            long total = 0;
            while (all.hasMoreElements()) {
                JarEntry entry = all.nextElement();
                if (++count > MAX_ENTRIES) throw new IOException("Too many JAR entries");
                if (entry.isDirectory()) continue;
                long size = entry.getSize();
                if (size < 0 || size > MAX_ENTRY_BYTES || (total += size) > MAX_ARCHIVE_BYTES) {
                    throw new IOException("JAR size limit exceeded: " + entry.getName());
                }
                if (entries.put(entry.getName(), entry) != null) {
                    throw new IOException("Duplicate JAR entry: " + entry.getName());
                }
            }
            byte[] manifestBytes = read("META-INF/MANIFEST.MF");
            if (manifestBytes == null) throw new IOException("Missing MANIFEST.MF");
            if (manifestBytes.length > 256 * 1024) throw new IOException("Manifest too large");
            manifest = new Manifest(new ByteArrayInputStream(manifestBytes));
            String midlet = manifest.getMainAttributes().getValue("MIDlet-1");
            if (midlet == null) throw new IOException("Missing MIDlet-1");
            String[] fields = midlet.split(",", 3);
            if (fields.length != 3) throw new IOException("Invalid MIDlet-1");
            entryClass = fields[2].trim().replace('.', '/');
            if (entryClass.isEmpty() || !entries.containsKey(entryClass + ".class")) {
                throw new IOException("MIDlet class not found: " + entryClass);
            }
        } catch (IOException | RuntimeException error) {
            jar.close();
            throw error;
        }
    }

    public String entryClass() { return entryClass; }
    public String property(String name) { return manifest.getMainAttributes().getValue(name); }

    public byte[] classBytes(String internalName) throws IOException {
        return read(internalName + ".class");
    }

    boolean hasClass(String internalName) { return entries.containsKey(internalName + ".class"); }

    public byte[] resource(String name) throws IOException {
        String normalized = name.replace('\\', '/').replaceAll("/+", "/"); return read(normalized.startsWith("/") ? normalized.substring(1) : normalized);
    }

    private byte[] read(String name) throws IOException {
        ZipEntry entry = entries.get(name);
        if (entry == null) return null;
        if (entry.getSize() > MAX_ENTRY_BYTES) throw new IOException("Entry too large: " + name);
        try (InputStream in = jar.getInputStream(entry);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] block = new byte[8192];
            int n;
            while ((n = in.read(block)) != -1) {
                if (out.size() > MAX_ENTRY_BYTES - n) throw new IOException("Entry too large: " + name);
                out.write(block, 0, n);
            }
            return out.toByteArray();
        }
    }

    @Override public void close() throws IOException {
        jar.close();
        entries.clear();
    }
}
