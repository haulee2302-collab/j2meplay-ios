package com.j2meplay.aot;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;

/** MIDP generic connection framework. Connections belong to a single guest. */
final class NetworkHost implements Closeable {
    private static final String P = "javax/microedition/io/";
    private static final String JAVA_SOCKET = "java/net/Socket";
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList("Connector", "Connection",
            "InputConnection", "OutputConnection", "StreamConnection", "ContentConnection",
            "SocketConnection", "HttpConnection", "HttpsConnection", "ConnectionNotFoundException"));
    private final Set<Closeable> connections = new HashSet<>();
    private final ArrayBlockingQueue<String> diagnostics = new ArrayBlockingQueue<>(32);

    String drainDiagnostics() {
        StringBuilder result = new StringBuilder();
        for (String event; (event = diagnostics.poll()) != null;) result.append('\n').append(event);
        return result.toString();
    }
    private boolean closed;
    private final ProxyRoute route;
    NetworkHost() { this(null); }
    NetworkHost(ProxyRoute route) { this.route = route; }
    static boolean supports(String type) { return JAVA_SOCKET.equals(type) || (type != null && type.startsWith(P) && TYPES.contains(type.substring(P.length()))); }
    static boolean assignable(String source, String target) {
        if (source.equals(target)) return true;
        if (JAVA_SOCKET.equals(source) || JAVA_SOCKET.equals(target)) return false;
        if (source.equals(P + "ConnectionNotFoundException"))
            return target.equals("java/io/IOException") || target.equals("java/lang/Exception") || target.equals("java/lang/Throwable");
        if (!supports(target)) return false;
        String s = source.substring(P.length()), t = target.substring(P.length());
        if (t.equals("Connection")) return !s.equals("Connector");
        if (s.equals("HttpsConnection")) return assignable(P + "HttpConnection", target);
        if (s.equals("HttpConnection")) return assignable(P + "ContentConnection", target);
        if (s.equals("SocketConnection") || s.equals("ContentConnection"))
            return assignable(P + "StreamConnection", target);
        return s.equals("StreamConnection") && (t.equals("InputConnection") || t.equals("OutputConnection"));
    }
    static Object field(String owner, String name) {
        if (owner.equals(P + "Connector")) {
            switch (name) { case "READ": return 1; case "WRITE": return 2; case "READ_WRITE": return 3; }
        }
        if (owner.equals(P + "HttpConnection")) {
            switch (name) { case "GET": return "GET"; case "POST": return "POST"; case "HEAD": return "HEAD";
                case "HTTP_OK": return 200; case "HTTP_NOT_FOUND": return 404; case "HTTP_MOVED_TEMP": return 302; }
        }
        throw new NoSuchFieldError(owner + "." + name);
    }
    private synchronized void track(Closeable c) throws IOException {
        if (closed || connections.size() >= 64) { c.close(); throw new IOException("Connection limit or session closed"); }
        connections.add(c);
    }
    private synchronized void release(Closeable c) throws IOException {
        connections.remove(c); c.close();
    }
    private static final class Link implements Closeable {
        final Socket socket;
        final HttpURLConnection http; String targetHost; int targetPort;
        Link(Socket s, HttpURLConnection h) { socket = s; http = h; }
        private InputStream httpInput;

        synchronized InputStream input() throws IOException {
            if (socket != null) return socket.getInputStream();
            if (httpInput != null) return httpInput;

            InputStream response = http.getInputStream();
            int length = http.getContentLength();
            String encoding = http.getContentEncoding();
            // Legacy MIDlets often read a small fixed-length HTTP response with one read.
            if (length >= 0 && length <= 64 * 1024 &&
                    (encoding == null || "identity".equalsIgnoreCase(encoding))) {
                byte[] body = new byte[length];
                try (DataInputStream source = new DataInputStream(response)) {
                    source.readFully(body);
                }
                httpInput = new ByteArrayInputStream(body);
            } else {
                httpInput = response;
            }
            return httpInput;
        }
        OutputStream output() throws IOException {
            if (socket != null) return socket.getOutputStream();
            http.setDoOutput(true); return http.getOutputStream();
        }
        public void close() throws IOException { if (socket != null) socket.close(); else http.disconnect(); }
    }
    private CoreHost.Ref open(String address) throws IOException {
        URI uri;
        try { uri = URI.create(address); } catch (IllegalArgumentException e) { throw new IOException("Invalid connection URL", e); }
        String scheme = uri.getScheme();
        if ("socket".equalsIgnoreCase(scheme)) {
            if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535) throw new IOException("Invalid socket address");
            return new CoreHost.Ref(P + "SocketConnection", connectSocket(uri.getHost(), uri.getPort()));
        }
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            boolean plainHttp = "http".equalsIgnoreCase(scheme);
            diagnostics.offer((plainHttp ? "HTTP" : "HTTPS") + (route == null ? " open direct" : " open via proxy"));
            HttpURLConnection http;
            try {
                URL url = uri.toURL();
                http = route == null ? (HttpURLConnection) url.openConnection(Proxy.NO_PROXY)
                        : new ProxiedHttp(url, route);
                http.setConnectTimeout(10000); http.setReadTimeout(15000);
                http.setRequestProperty("Accept-Encoding", "identity");
                http.setInstanceFollowRedirects(false);
            } catch (IOException | RuntimeException | LinkageError e) {
                diagnostics.offer("HTTP open failed: " + e.getClass().getSimpleName());
                throw e;
            }
            Link link = new Link(null, http); track(link);
            return new CoreHost.Ref(P + ("https".equalsIgnoreCase(scheme) ? "HttpsConnection" : "HttpConnection"), link);
        }
        throw new GuestVm.GuestThrown(new CoreHost.Ref(P + "ConnectionNotFoundException", address));
    }
    private Link connectSocket(String host, int port) throws IOException {
        diagnostics.offer("TCP connect started");
        Socket socket = new Socket(Proxy.NO_PROXY);
        Link link = new Link(socket, null);
        link.targetHost = host;
        link.targetPort = port;
        track(link);
        try {
            if (route == null) socket.connect(new InetSocketAddress(host, port), 10000);
            else route.tunnel(socket, host, port, 10000, 15000);
            socket.setSoTimeout(15000);
            diagnostics.offer("TCP connected");
            return link;
        } catch (IOException | RuntimeException failure) {
            diagnostics.offer("TCP failed: " + failure.getClass().getSimpleName());
            release(link);
            throw failure;
        }
    }
    Object invoke(String owner, String key, Object receiver, Object[] a) throws IOException {
        if (JAVA_SOCKET.equals(owner)) {
            if ("<init>(Ljava/lang/String;I)V".equals(key)) {
                ((CoreHost.Ref)receiver).value = connectSocket(CoreHost.string(a[0]), (Integer)a[1]);
                return null;
            }
            Link link = (Link)CoreHost.value(receiver);
            switch (key) {
                case "getInputStream()Ljava/io/InputStream;": return new CoreHost.Ref("java/io/InputStream", link.input());
                case "getOutputStream()Ljava/io/OutputStream;": return new CoreHost.Ref("java/io/OutputStream", link.output());
                case "close()V": release(link); return null;
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        if (owner.equals(P + "ConnectionNotFoundException")) {
            if (key.startsWith("<init>")) { ((CoreHost.Ref)receiver).value = a.length == 0 ? null : CoreHost.string(a[0]); return null; }
        }
        if (owner.equals(P + "Connector")) {
            switch (key) {
                case "open(Ljava/lang/String;)Ljavax/microedition/io/Connection;":
                case "open(Ljava/lang/String;I)Ljavax/microedition/io/Connection;":
                case "open(Ljava/lang/String;IZ)Ljavax/microedition/io/Connection;": return open(CoreHost.string(a[0]));
                default: throw new NoSuchMethodError(owner + "." + key);
            }
        }
        Link link = (Link) CoreHost.value(receiver);
        switch (key) {
            case "close()V": release(link); return null;
            case "openInputStream()Ljava/io/InputStream;":
                if (link.http == null) return new CoreHost.Ref("java/io/InputStream", link.input());
                diagnostics.offer("HTTP body start");
                try {
                    InputStream stream = link.input();
                    diagnostics.offer("HTTP body stream ready");
                    return new CoreHost.Ref("java/io/InputStream", stream);
                } catch (IOException | RuntimeException | LinkageError e) {
                    diagnostics.offer("HTTP body failed: " + e.getClass().getSimpleName());
                    throw e;
                }
            case "openOutputStream()Ljava/io/OutputStream;": return new CoreHost.Ref("java/io/OutputStream", link.output());
            case "openDataInputStream()Ljava/io/DataInputStream;": return new CoreHost.Ref("java/io/DataInputStream", new DataInputStream(link.input()));
            case "openDataOutputStream()Ljava/io/DataOutputStream;": return new CoreHost.Ref("java/io/DataOutputStream", new DataOutputStream(link.output()));
        }
        if (link.http != null) {
            HttpURLConnection h = link.http;
            switch (key) {
                case "getResponseCode()I":
                    diagnostics.offer("HTTP response start");
                    try {
                        int status = h.getResponseCode();
                        diagnostics.offer("HTTP status " + status);
                        return status;
                    } catch (IOException | RuntimeException | LinkageError e) {
                        diagnostics.offer("HTTP response failed: " + e.getClass().getSimpleName());
                        throw e;
                    }
                case "getResponseMessage()Ljava/lang/String;": return h.getResponseMessage();
                case "getHeaderField(Ljava/lang/String;)Ljava/lang/String;": return h.getHeaderField(CoreHost.string(a[0]));
                case "getHeaderField(I)Ljava/lang/String;": return h.getHeaderField((Integer)a[0]);
                case "getHeaderFieldKey(I)Ljava/lang/String;": return h.getHeaderFieldKey((Integer)a[0]);
                case "setRequestMethod(Ljava/lang/String;)V": h.setRequestMethod(CoreHost.string(a[0])); return null;
                case "getRequestMethod()Ljava/lang/String;": return h.getRequestMethod();
                case "setRequestProperty(Ljava/lang/String;Ljava/lang/String;)V": h.setRequestProperty(CoreHost.string(a[0]), CoreHost.string(a[1])); return null;
                case "getRequestProperty(Ljava/lang/String;)Ljava/lang/String;": return h.getRequestProperty(CoreHost.string(a[0]));
                case "getLength()J": return (long)h.getContentLength();
                case "getType()Ljava/lang/String;": return h.getContentType();
                case "getEncoding()Ljava/lang/String;": return h.getContentEncoding();
                case "getURL()Ljava/lang/String;": return h.getURL().toString();
                case "getHost()Ljava/lang/String;": return h.getURL().getHost();
                case "getPort()I": return h.getURL().getPort();
            }
        } else {
            Socket s = link.socket;
            switch (key) {
                case "getAddress()Ljava/lang/String;": return route == null ? s.getInetAddress().getHostAddress() : link.targetHost;
                case "getPort()I": return link.targetPort;
                case "getLocalAddress()Ljava/lang/String;": return s.getLocalAddress().getHostAddress();
                case "getLocalPort()I": return s.getLocalPort();
            }
        }
        throw new NoSuchMethodError(owner + "." + key);
    }
    public void close() {
        List<Closeable> copy;
        synchronized (this) { closed = true; copy = new ArrayList<>(connections); connections.clear(); }
        for (Closeable c : copy) try { c.close(); } catch (IOException ignored) {}
    }
}
