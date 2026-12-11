package com.j2meplay.aot;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.HostnameVerifier;

/** Immutable proxy credentials and routing owned by a single guest. */
final class ProxyRoute {
    final String type, host, user, password;
    final int port;
    final HostnameVerifier hostnameVerifier;

    ProxyRoute(String type, String host, int port, String user, String password) {
        this(type, host, port, user, password, null);
    }

    ProxyRoute(String type, String host, int port, String user, String password,
               HostnameVerifier hostnameVerifier) {
        this.hostnameVerifier = hostnameVerifier;
        if (!"http".equals(type) && !"socks5".equals(type))
            throw new IllegalArgumentException("Unsupported proxy type");
        if (host == null || host.isEmpty() || port < 1 || port > 65535 ||
                host.indexOf('\r') >= 0 || host.indexOf('\n') >= 0)
            throw new IllegalArgumentException("Invalid proxy address");
        this.type = type;
        this.host = host;
        this.port = port;
        this.user = user == null ? "" : user;
        this.password = password == null ? "" : password;
        if ("socks5".equals(type) && (this.user.getBytes(StandardCharsets.UTF_8).length > 255 ||
                this.password.getBytes(StandardCharsets.UTF_8).length > 255))
            throw new IllegalArgumentException("SOCKS5 credentials too long");
    }

    boolean authenticated() { return !user.isEmpty() || !password.isEmpty(); }
    String authorization() {
        byte[] bytes = (user + ":" + password).getBytes(StandardCharsets.UTF_8);
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder encoded = new StringBuilder("Basic ");
        for (int i = 0; i < bytes.length; i += 3) {
            int a = bytes[i] & 255;
            int b = i + 1 < bytes.length ? bytes[i + 1] & 255 : 0;
            int c = i + 2 < bytes.length ? bytes[i + 2] & 255 : 0;
            encoded.append(alphabet.charAt(a >>> 2));
            encoded.append(alphabet.charAt(((a & 3) << 4) | (b >>> 4)));
            encoded.append(i + 1 < bytes.length ? alphabet.charAt(((b & 15) << 2) | (c >>> 6)) : '=');
            encoded.append(i + 2 < bytes.length ? alphabet.charAt(c & 63) : '=');
        }
        return encoded.toString();
    }

    void connectProxy(Socket socket, int connectTimeout, int readTimeout) throws IOException {
        socket.connect(new InetSocketAddress(host, port), connectTimeout);
        socket.setSoTimeout(readTimeout);
    }

    void tunnel(Socket socket, String target, int targetPort, int connectTimeout, int readTimeout) throws IOException {
        connectProxy(socket, connectTimeout, readTimeout);
        if ("http".equals(type)) httpConnect(socket, target, targetPort);
        else socksConnect(socket, target, targetPort);
    }

    static String authority(String host, int port) {
        return (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
    }

    private void httpConnect(Socket socket, String target, int targetPort) throws IOException {
        String address = authority(target, targetPort);
        String request = "CONNECT " + address + " HTTP/1.1\r\nHost: " + address + "\r\n" +
                (authenticated() ? "Proxy-Authorization: " + authorization() + "\r\n" : "") + "\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(request.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        InputStream in = socket.getInputStream();
        String status = line(in);
        String[] parts = status.split(" ", 3);
        int code;
        try { code = Integer.parseInt(parts[1]); }
        catch (RuntimeException invalid) { throw new IOException("Invalid HTTP proxy response"); }
        readHeaders(in);
        if (code < 200 || code >= 300) throw new IOException("HTTP proxy CONNECT failed: " + code);
    }

    private void socksConnect(Socket socket, String target, int targetPort) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.write(new byte[]{5, 1, (byte) (authenticated() ? 2 : 0)});
        out.flush();
        if (in.readUnsignedByte() != 5) throw new IOException("Invalid SOCKS5 greeting");
        int method = in.readUnsignedByte();
        if (method != (authenticated() ? 2 : 0)) throw new IOException("SOCKS5 authentication method rejected");
        if (method == 2) {
            byte[] username = user.getBytes(StandardCharsets.UTF_8);
            byte[] secret = password.getBytes(StandardCharsets.UTF_8);
            out.writeByte(1); out.writeByte(username.length); out.write(username);
            out.writeByte(secret.length); out.write(secret); out.flush();
            if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0)
                throw new IOException("SOCKS5 authentication failed");
        }
        // Send the domain to the proxy. Never resolve the game host locally.
        byte[] name = target.getBytes(StandardCharsets.UTF_8);
        if (name.length == 0 || name.length > 255) throw new IOException("Invalid SOCKS5 target");
        out.write(new byte[]{5, 1, 0, 3});
        out.writeByte(name.length); out.write(name); out.writeShort(targetPort); out.flush();
        if (in.readUnsignedByte() != 5) throw new IOException("Invalid SOCKS5 response");
        int status = in.readUnsignedByte();
        if (status != 0) throw new IOException("SOCKS5 connection failed: " + status);
        if (in.readUnsignedByte() != 0) throw new IOException("Invalid SOCKS5 reserved byte");
        int addressType = in.readUnsignedByte();
        int length;
        switch (addressType) {
            case 1: length = 4; break;
            case 3: length = in.readUnsignedByte(); break;
            case 4: length = 16; break;
            default: throw new IOException("Invalid SOCKS5 address type");
        }
        in.readFully(new byte[length + 2]);
    }

    static String line(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        while (buffer.size() < 8192) {
            int b = in.read();
            if (b < 0) throw new EOFException("Incomplete HTTP response");
            if (b == '\n') return new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
            if (b != '\r') buffer.write(b);
        }
        throw new IOException("HTTP header line too large");
    }

    static void readHeaders(InputStream in) throws IOException {
        for (int i = 0; i < 128; i++) if (line(in).isEmpty()) return;
        throw new IOException("Too many HTTP headers");
    }
}
