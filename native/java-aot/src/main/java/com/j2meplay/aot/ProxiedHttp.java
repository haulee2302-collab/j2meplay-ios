package com.j2meplay.aot;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.*;

/** HTTP transport over a direct or explicitly routed socket, without process-wide proxy/auth state. */
final class ProxiedHttp extends HttpURLConnection {
    private final ProxyRoute route;
    private final Map<String, String> requestHeaders = new LinkedHashMap<>();
    private final List<String> headerNames = new ArrayList<>();
    private final List<String> headerValues = new ArrayList<>();
    private final ByteArrayOutputStream requestBody = new ByteArrayOutputStream();
    private volatile Socket socket;
    private volatile boolean closed;
    private InputStream body;
    private boolean sent;

    ProxiedHttp(URL url, ProxyRoute route) { super(url); this.route = route; }

    @Override public void connect() throws IOException { ensureResponse(); }

    @Override public void disconnect() {
        closed = true;
        Socket current = socket;
        if (current != null) try { current.close(); } catch (IOException ignored) {}
    }

    @Override public boolean usingProxy() { return route != null; }

    @Override public void setRequestProperty(String key, String value) {
        if (sent) throw new IllegalStateException("Request already sent");
        if (key == null || !key.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+") ||
                value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)
            throw new IllegalArgumentException("Invalid HTTP header");
        requestHeaders.put(key.toLowerCase(Locale.ROOT), value);
    }

    @Override public String getRequestProperty(String key) {
        return key == null ? null : requestHeaders.get(key.toLowerCase(Locale.ROOT));
    }

    @Override public OutputStream getOutputStream() throws IOException {
        if (sent || closed) throw new IOException("Request closed");
        if ("GET".equals(method)) method = "POST";
        return new OutputStream() {
            @Override public void write(int b) throws IOException {
                if (sent || closed || requestBody.size() >= 16 * 1024 * 1024)
                    throw new IOException("HTTP request body limit or closed request");
                requestBody.write(b);
            }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (sent || closed || len > 16 * 1024 * 1024 - requestBody.size())
                    throw new IOException("HTTP request body limit or closed request");
                requestBody.write(b, off, len);
            }
        };
    }

    private synchronized void ensureResponse() throws IOException {
        if (body != null) return;
        if (sent || closed) throw new IOException("HTTP connection closed");
        sent = true;
        boolean tls = "https".equalsIgnoreCase(url.getProtocol());
        int port = url.getPort() < 0 ? (tls ? 443 : 80) : url.getPort();
        boolean forward = route != null && !tls && "http".equals(route.type);
        try {
            Socket raw = new Socket(Proxy.NO_PROXY);
            socket = raw;
            if (closed) throw new IOException("HTTP connection closed");
            if (route == null) {
                raw.connect(new InetSocketAddress(url.getHost(), port), getConnectTimeout());
                raw.setSoTimeout(getReadTimeout());
            } else if (forward) route.connectProxy(raw, getConnectTimeout(), getReadTimeout());
            else route.tunnel(raw, url.getHost(), port, getConnectTimeout(), getReadTimeout());
            if (tls) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(raw, url.getHost(), port, true);
                socket = ssl;
                if (closed) throw new IOException("HTTP connection closed");
                if (route == null || route.hostnameVerifier == null) {
                    // Desktop JSSE supports endpoint identification; RoboVM uses its
                    // platform verifier supplied by AotFacade instead.
                    SSLParameters parameters = ssl.getSSLParameters();
                    try {
                        SSLParameters.class.getMethod("setEndpointIdentificationAlgorithm", String.class)
                                .invoke(parameters, "HTTPS");
                    } catch (ReflectiveOperationException unavailable) {
                        throw new SSLException("HTTPS hostname verification unavailable", unavailable);
                    }
                    ssl.setSSLParameters(parameters);
                }
                ssl.startHandshake();
                if (route != null && route.hostnameVerifier != null && !route.hostnameVerifier.verify(url.getHost(), ssl.getSession()))
                    throw new SSLPeerUnverifiedException("HTTPS hostname verification failed");
            }
            String path = url.getFile();
            if (path == null || path.isEmpty()) path = "/";
            String host = ProxyRoute.authority(url.getHost(), port);
            String target = forward ? url.getProtocol() + "://" + host + path : path;
            if (target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0 || target.indexOf(' ') >= 0)
                throw new IOException("Invalid HTTP target");
            StringBuilder request = new StringBuilder(method).append(' ').append(target)
                    .append(" HTTP/1.1\r\nHost: ").append(host).append("\r\nConnection: close\r\n");
            for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
                String name = header.getKey();
                if (name.equals("host") || name.equals("connection") || name.equals("content-length") ||
                        name.equals("transfer-encoding") || name.equals("proxy-authorization")) continue;
                request.append(name).append(": ").append(header.getValue()).append("\r\n");
            }
            if (forward && route.authenticated())
                request.append("Proxy-Authorization: ").append(route.authorization()).append("\r\n");
            if (getDoOutput() || requestBody.size() > 0 || "POST".equals(method))
                request.append("Content-Length: ").append(requestBody.size()).append("\r\n");
            request.append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            requestBody.writeTo(out);
            out.flush();
            InputStream in = new BufferedInputStream(socket.getInputStream());
            for (int interim = 0; ; interim++) {
                if (interim > 8) throw new IOException("Too many interim HTTP responses");
                String status = ProxyRoute.line(in);
                String[] parts = status.split(" ", 3);
                if (parts.length < 2 || !parts[0].startsWith("HTTP/")) throw new IOException("Invalid HTTP response");
                try { responseCode = Integer.parseInt(parts[1]); }
                catch (NumberFormatException invalid) { throw new IOException("Invalid HTTP status"); }
                responseMessage = parts.length > 2 ? parts[2] : "";
                headerNames.clear(); headerValues.clear();
                headerNames.add(null); headerValues.add(status);
                for (int i = 0; ; i++) {
                    if (i >= 128) throw new IOException("Too many HTTP headers");
                    String line = ProxyRoute.line(in);
                    if (line.isEmpty()) break;
                    int colon = line.indexOf(':');
                    if (colon <= 0) throw new IOException("Invalid HTTP response header");
                    headerNames.add(line.substring(0, colon));
                    headerValues.add(line.substring(colon + 1).trim());
                }
                if (responseCode >= 200 || responseCode == 101) break;
            }
            if ("HEAD".equals(method) || responseCode == 204 || responseCode == 304)
                body = new ByteArrayInputStream(new byte[0]);
            else if ("chunked".equalsIgnoreCase(header("Transfer-Encoding"))) body = new Chunked(in);
            else {
                String length = header("Content-Length");
                if (length == null) body = in;
                else {
                    long size;
                    try { size = Long.parseLong(length); }
                    catch (NumberFormatException invalid) { throw new IOException("Invalid Content-Length"); }
                    if (size < 0) throw new IOException("Invalid Content-Length");
                    body = new Fixed(in, size);
                }
            }
            connected = true;
        } catch (IOException | RuntimeException error) {
            disconnect();
            throw error;
        }
    }

    private String header(String name) {
        for (int i = headerNames.size() - 1; i >= 1; i--)
            if (name.equalsIgnoreCase(headerNames.get(i))) return headerValues.get(i);
        return null;
    }
    @Override public String getHeaderField(String name) {
        try { ensureResponse(); return name == null ? headerValues.get(0) : header(name); }
        catch (IOException error) { return null; }
    }
    @Override public String getHeaderField(int index) {
        try { ensureResponse(); return index >= 0 && index < headerValues.size() ? headerValues.get(index) : null; }
        catch (IOException error) { return null; }
    }
    @Override public String getHeaderFieldKey(int index) {
        try { ensureResponse(); return index >= 0 && index < headerNames.size() ? headerNames.get(index) : null; }
        catch (IOException error) { return null; }
    }
    @Override public int getResponseCode() throws IOException { ensureResponse(); return responseCode; }
    @Override public String getResponseMessage() throws IOException { ensureResponse(); return responseMessage; }
    @Override public InputStream getInputStream() throws IOException {
        ensureResponse();
        if (responseCode >= 400) throw new IOException("HTTP " + responseCode);
        return body;
    }
    @Override public InputStream getErrorStream() {
        try { ensureResponse(); return responseCode >= 400 ? body : null; }
        catch (IOException error) { return null; }
    }

    private static class Fixed extends InputStream {
        final InputStream in;
        long remaining;
        Fixed(InputStream in, long remaining) { this.in = in; this.remaining = remaining; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining == 0) return -1;
            int n = in.read(b, off, (int) Math.min(remaining, len));
            if (n < 0) throw new EOFException("Incomplete HTTP body");
            remaining -= n;
            return n;
        }
        @Override public int available() throws IOException { return (int) Math.min(remaining, in.available()); }
        @Override public void close() throws IOException { in.close(); }
    }

    private static final class Chunked extends Fixed {
        boolean first = true, ended;
        Chunked(InputStream in) { super(in, 0); }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (ended) return -1;
            if (remaining == 0) {
                if (!first && !ProxyRoute.line(in).isEmpty()) throw new IOException("Invalid HTTP chunk delimiter");
                first = false;
                String size = ProxyRoute.line(in).split(";", 2)[0].trim();
                try { remaining = Long.parseLong(size, 16); }
                catch (NumberFormatException invalid) { throw new IOException("Invalid HTTP chunk size"); }
                if (remaining < 0) throw new IOException("Invalid HTTP chunk size");
                if (remaining == 0) { ProxyRoute.readHeaders(in); ended = true; return -1; }
            }
            return super.read(b, off, len);
        }
    }
}
