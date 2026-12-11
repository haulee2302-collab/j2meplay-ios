package com.j2meplay.aot;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** MIDP RMS files are scoped to an emulator instance, with atomic snapshots. */
final class RmsHost {
    static final String PREFIX = "javax/microedition/rms/";
    static final String STORE = PREFIX + "RecordStore";
    static final String ENUM = PREFIX + "RecordEnumeration";
    static final int QUOTA = 8 * 1024 * 1024;
    private final File directory;
    private final Map<String, Store> stores = new HashMap<>();

    RmsHost(File directory) { this.directory = directory; }
    static boolean supports(String name) {
        return name.equals(STORE) || name.equals(ENUM) ||
                name.equals(PREFIX + "RecordFilter") || name.equals(PREFIX + "RecordComparator") ||
                name.equals(PREFIX + "RecordListener") || (name.startsWith(PREFIX) &&
                Arrays.asList("RecordStoreException", "RecordStoreNotFoundException",
                        "RecordStoreNotOpenException", "RecordStoreFullException",
                        "InvalidRecordIDException").contains(name.substring(PREFIX.length())));
    }
    static GuestVm.GuestThrown error(String name, String message) {
        return new GuestVm.GuestThrown(new CoreHost.Ref(PREFIX + name, message));
    }

    private static final class Store {
        final String name;
        final TreeMap<Integer, byte[]> records = new TreeMap<>();
        int next = 1, version, opens;
        long changed = System.currentTimeMillis();
        Store(String name) { this.name = name; }
        int size() {
            int size = 32;
            for (byte[] b : records.values()) size += b.length + 8;
            return size;
        }
    }
    private static final class EnumerationState {
        final Store store;
        List<Integer> ids;
        int position;
        boolean keepUpdated, destroyed;
        int version;
        EnumerationState(Store store, boolean keep) {
            this.store = store; keepUpdated = keep; rebuild();
        }
        void rebuild() {
            ids = new ArrayList<>(store.records.keySet());
            version = store.version;
            position = 0;
        }
        void check() {
            if (destroyed) throw new IllegalStateException("RecordEnumeration destroyed");
            if (store.opens == 0) throw error("RecordStoreNotOpenException", store.name);
            if (keepUpdated && version != store.version) {
                int next = position < ids.size() ? ids.get(position) : store.next;
                rebuild();
                while (position < ids.size() && ids.get(position) < next) position++;
            }
        }
    }
    private File path(String name) {
        if (name == null || name.isEmpty() || name.length() > 32)
            throw new IllegalArgumentException("Invalid record store name");
        StringBuilder encoded = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            String h = Integer.toHexString(name.charAt(i));
            for (int n = h.length(); n < 4; n++) encoded.append('0');
            encoded.append(h);
        }
        return new File(directory, encoded + ".rms");
    }
    private Store load(String name) throws IOException {
        Store cached = stores.get(name);
        if (cached != null) return cached;
        File file = path(name);
        if (!file.isFile()) return null;
        if (file.length() > QUOTA) throw new IOException("RMS file too large");
        Store store = new Store(name);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            if (in.readInt() != 0x4a505231 || !name.equals(in.readUTF()))
                throw new IOException("Invalid RMS file");
            store.next = in.readInt(); store.version = in.readInt(); store.changed = in.readLong();
            int count = in.readInt();
            if (count < 0 || count > 65536 || store.next < 1) throw new IOException("Invalid RMS records");
            int remaining = QUOTA;
            for (int i = 0; i < count; i++) {
                int id = in.readInt(), size = in.readInt();
                if (id < 1 || id >= store.next || size < 0 || size > remaining)
                    throw new IOException("Invalid RMS record");
                byte[] data = new byte[size]; in.readFully(data); remaining -= size + 8;
                if (store.records.put(id, data) != null) throw new IOException("Duplicate RMS record");
            }
            if (in.read() != -1) throw new IOException("Invalid RMS trailing data");
        }
        stores.put(name, store);
        return store;
    }
    private int used(File except) {
        long total = 0;
        File[] files = directory.listFiles();
        if (files != null) for (File f : files)
            if (f.getName().endsWith(".rms") && !f.equals(except)) total += f.length();
        return (int)Math.min(QUOTA, total);
    }
    private void save(Store store) throws IOException {
        File file = path(store.name);
        if (store.size() + 100 > QUOTA - used(file))
            throw error("RecordStoreFullException", store.name);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create RMS directory");
        File tmp = File.createTempFile("rms-", ".tmp", directory);
        try {
            try (FileOutputStream raw = new FileOutputStream(tmp);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(raw))) {
                out.writeInt(0x4a505231); out.writeUTF(store.name); out.writeInt(store.next);
                out.writeInt(store.version); out.writeLong(store.changed);
                out.writeInt(store.records.size());
                for (Map.Entry<Integer, byte[]> e : store.records.entrySet()) {
                    out.writeInt(e.getKey()); out.writeInt(e.getValue().length); out.write(e.getValue());
                }
                out.flush(); raw.getFD().sync();
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { if (tmp.exists()) tmp.delete(); }
    }
    private String[] names() throws IOException {
        File[] files = directory.listFiles();
        List<String> names = new ArrayList<>();
        if (files != null) for (File file : files) {
            if (!file.getName().endsWith(".rms")) continue;
            try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                if (in.readInt() == 0x4a505231) names.add(in.readUTF());
            }
        }
        Collections.sort(names);
        return names.toArray(new String[0]);
    }
    private static int n(Object v) { return ((Number)v).intValue(); }
    private static byte[] data(Object[] a, int at) {
        byte[] b = (byte[]) a[at]; int offset = n(a[at+1]), len = n(a[at+2]);
        if (b == null && offset == 0 && len == 0) return new byte[0];
        if (b == null || offset < 0 || len < 0 || offset > b.length - len)
            throw new ArrayIndexOutOfBoundsException();
        return Arrays.copyOfRange(b, offset, offset + len);
    }
    private static byte[] get(Store store, int id) {
        byte[] data = store.records.get(id);
        if (data == null) throw error("InvalidRecordIDException", String.valueOf(id));
        return data;
    }
    private void change(Store store, int id, byte[] value, boolean add) throws IOException {
        int oldNext = store.next, oldVersion = store.version;
        long oldChanged = store.changed;
        byte[] previous = store.records.get(id);
        if (add) {
            if (store.records.size() >= 65536 || store.next == Integer.MAX_VALUE)
                throw error("RecordStoreFullException", store.name);
            store.next++;
        }
        if (value == null) store.records.remove(id); else store.records.put(id, value);
        store.version++; store.changed = System.currentTimeMillis();
        try { save(store); }
        catch (IOException | RuntimeException e) {
            if (previous == null) store.records.remove(id); else store.records.put(id, previous);
            store.next = oldNext; store.version = oldVersion; store.changed = oldChanged;
            throw e;
        }
    }
    synchronized Object invoke(String owner, String key, Object receiver, Object[] a) {
        try { return call(owner, key, receiver, a); }
        catch (IOException e) { throw error("RecordStoreException", e.getMessage()); }
    }
    private Object call(String owner, String key, Object receiver, Object[] a) throws IOException {
        if (owner.equals(ENUM)) {
            EnumerationState e = (EnumerationState)CoreHost.value(receiver);
            if (key.equals("destroy()V")) { e.destroyed = true; return null; }
            e.check();
            switch (key) {
                case "numRecords()I": return e.ids.size();
                case "hasNextElement()Z": return e.position < e.ids.size() ? 1 : 0;
                case "hasPreviousElement()Z": return e.position > 0 ? 1 : 0;
                case "nextRecordId()I": case "nextRecord()[B":
                    if (e.position >= e.ids.size()) throw error("InvalidRecordIDException", "End of enumeration");
                    int next = e.ids.get(e.position++);
                    return key.endsWith("I") ? next : get(e.store, next).clone();
                case "previousRecordId()I": case "previousRecord()[B":
                    if (e.position == 0) throw error("InvalidRecordIDException", "Start of enumeration");
                    int prev = e.ids.get(--e.position);
                    return key.endsWith("I") ? prev : get(e.store, prev).clone();
                case "reset()V": e.position = 0; return null;
                case "rebuild()V": e.rebuild(); return null;
                case "keepUpdated(Z)V": e.keepUpdated = n(a[0]) != 0; if (e.keepUpdated) e.rebuild(); return null;
                case "isKeptUpdated()Z": return e.keepUpdated ? 1 : 0;
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        if (receiver == null) {
            switch (key) {
                case "openRecordStore(Ljava/lang/String;Z)Ljavax/microedition/rms/RecordStore;": {
                    String name = CoreHost.string(a[0]);
                    Store store = load(name);
                    if (store == null) {
                        if (n(a[1]) == 0) throw error("RecordStoreNotFoundException", name);
                        if (names().length >= 128) throw error("RecordStoreFullException", name);
                        store = new Store(name); save(store); stores.put(name, store);
                    }
                    store.opens++;
                    return new CoreHost.Ref(STORE, store);
                }
                case "deleteRecordStore(Ljava/lang/String;)V": {
                    String name = CoreHost.string(a[0]); Store store = load(name);
                    if (store == null) throw error("RecordStoreNotFoundException", name);
                    if (store.opens > 0) throw error("RecordStoreException", "Store open");
                    if (!path(name).delete()) throw new IOException("Cannot delete RMS");
                    stores.remove(name); return null;
                }
                case "listRecordStores()[Ljava/lang/String;": return names();
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        Store store = (Store)CoreHost.value(receiver);
        if (store.opens == 0) throw error("RecordStoreNotOpenException", store.name);
        switch (key) {
            case "closeRecordStore()V": store.opens--; return null;
            case "getName()Ljava/lang/String;": return store.name;
            case "getNumRecords()I": return store.records.size();
            case "getNextRecordID()I": return store.next;
            case "getVersion()I": return store.version;
            case "getLastModified()J": return store.changed;
            case "getSize()I": return store.size();
            case "getSizeAvailable()I": return Math.max(0, QUOTA - used(path(store.name)) - store.size() - 100);
            case "getRecord(I)[B": return get(store,n(a[0])).clone();
            case "getRecordSize(I)I": return get(store,n(a[0])).length;
            case "getRecord(I[BI)I": {
                byte[] bytes = get(store,n(a[0]));
                System.arraycopy(bytes,0,(byte[])a[1],n(a[2]),bytes.length);
                return bytes.length;
            }
            case "addRecord([BII)I": {
                int id = store.next; change(store,id,data(a,0),true); return id;
            }
            case "setRecord(I[BII)V": get(store,n(a[0])); change(store,n(a[0]),data(a,1),false); return null;
            case "deleteRecord(I)V": get(store,n(a[0])); change(store,n(a[0]),null,false); return null;
            case "enumerateRecords(Ljavax/microedition/rms/RecordFilter;Ljavax/microedition/rms/RecordComparator;Z)Ljavax/microedition/rms/RecordEnumeration;":
                if (a[0] != null || a[1] != null) throw new UnsupportedOperationException("RMS enumeration callbacks");
                return new CoreHost.Ref(ENUM, new EnumerationState(store,n(a[2]) != 0));
            default: throw new NoSuchMethodError(owner + "." + key);
        }
    }
}
