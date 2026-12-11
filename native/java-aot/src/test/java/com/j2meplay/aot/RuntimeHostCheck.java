package com.j2meplay.aot;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.*;

final class RuntimeHostCheck {
    static void run() throws Exception {
        checkRms();
        checkHttp("first", "secret-one", false);
        checkHttp("second", "secret-two", true);
        checkSocks();
        System.out.println("PASS: RMS persistence/isolation, HTTP forwarding, CONNECT and SOCKS5 authentication");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void checkRms() throws Exception {
        File first = Files.createTempDirectory("rms-check-a").toFile();
        File second = Files.createTempDirectory("rms-check-b").toFile();
        try {
            RmsHost a = new RmsHost(first), b = new RmsHost(second);
            String open = "openRecordStore(Ljava/lang/String;Z)Ljavax/microedition/rms/RecordStore;";
            Object ar = a.invoke(RmsHost.STORE, open, null, new Object[]{"game",1});
            Object br = b.invoke(RmsHost.STORE, open, null, new Object[]{"game",1});
            require(a.invoke(RmsHost.STORE,"addRecord([BII)I",ar,new Object[]{new byte[]{1,2,3},0,3}).equals(1), "RMS record id");
            require(b.invoke(RmsHost.STORE,"getNumRecords()I",br,new Object[0]).equals(0), "RMS isolation");
            a.invoke(RmsHost.STORE,"closeRecordStore()V",ar,new Object[0]);
            RmsHost reopened = new RmsHost(first);
            Object rr = reopened.invoke(RmsHost.STORE,open,null,new Object[]{"game",0});
            require(Arrays.equals((byte[])reopened.invoke(RmsHost.STORE,"getRecord(I)[B",rr,new Object[]{1}),new byte[]{1,2,3}), "RMS persistence");
        } finally {
            for (File dir : new File[]{first,second}) {
                File[] files = dir.listFiles();
                if (files != null) for (File f : files) f.delete();
                dir.delete();
            }
        }
    }
    private static void send(Socket socket, String data) throws IOException {
        socket.getOutputStream().write(data.getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
    }
    private static void checkHttp(String user, String password, boolean tunnel) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            ProxyRoute route = new ProxyRoute("http", server.getInetAddress().getHostAddress(), server.getLocalPort(), user,password);
            FutureTask<Void> peer = new FutureTask<>(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    InputStream in = s.getInputStream();
                    String request = ProxyRoute.line(in);
                    require(request.equals(tunnel ? "CONNECT game.invalid:1234 HTTP/1.1" : "GET http://game.invalid:80/test HTTP/1.1"),"HTTP request target");
                    boolean auth = false;
                    for (String line; !(line = ProxyRoute.line(in)).isEmpty();) {
                        if (line.equals("Proxy-Authorization: " + route.authorization())) auth = true;
                    }
                    require(auth,"HTTP proxy credentials");
                    send(s,tunnel ? "HTTP/1.1 200 Connection established\r\n\r\nZ" : "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n");
                }
                return null;
            });
            Thread thread = new Thread(peer); thread.setDaemon(true); thread.start();
            if (tunnel) {
                try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                    route.tunnel(socket,"game.invalid",1234,5000,5000);
                    require(socket.getInputStream().read() == 'Z',"CONNECT payload");
                }
            } else {
                ProxiedHttp http = new ProxiedHttp(new URL("http://game.invalid/test"),route);
                try {
                    http.setConnectTimeout(5000); http.setReadTimeout(5000);
                    require(http.getResponseCode()==200,"HTTP status");
                    InputStream in = http.getInputStream();
                    require(in.read()=='a' && in.read()=='b' && in.read()=='c' && in.read()==-1,"Chunked HTTP response");
                } finally { http.disconnect(); }
            }
            peer.get(6,TimeUnit.SECONDS);
        }
    }
    private static void checkSocks() throws Exception {
        try (ServerSocket server = new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            ProxyRoute route = new ProxyRoute("socks5",server.getInetAddress().getHostAddress(),server.getLocalPort(),"abc","xyz");
            FutureTask<Void> peer = new FutureTask<>(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    require(in.readUnsignedByte()==5 && in.readUnsignedByte()==1 && in.readUnsignedByte()==2,"SOCKS5 greeting");
                    out.write(new byte[]{5,2}); out.flush();
                    require(in.readUnsignedByte()==1 && in.readUnsignedByte()==3,"SOCKS5 username length");
                    byte[] value = new byte[3]; in.readFully(value);
                    require(Arrays.equals(value,new byte[]{97,98,99}),"SOCKS5 username");
                    require(in.readUnsignedByte()==3,"SOCKS5 password length"); in.readFully(value);
                    require(Arrays.equals(value,new byte[]{120,121,122}),"SOCKS5 password");
                    out.write(new byte[]{1,0}); out.flush();
                    require(in.readUnsignedByte()==5 && in.readUnsignedByte()==1 && in.readUnsignedByte()==0 && in.readUnsignedByte()==3,"SOCKS5 target");
                    byte[] name = new byte[in.readUnsignedByte()]; in.readFully(name);
                    require(new String(name,StandardCharsets.UTF_8).equals("game.invalid") && in.readUnsignedShort()==1234,"SOCKS5 remote DNS");
                    out.write(new byte[]{5,0,0,1,127,0,0,1,0,0,42}); out.flush();
                }
                return null;
            });
            Thread thread = new Thread(peer); thread.setDaemon(true); thread.start();
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                route.tunnel(socket,"game.invalid",1234,5000,5000);
                require(socket.getInputStream().read()==42,"SOCKS5 payload");
            }
            peer.get(6,TimeUnit.SECONDS);
        }
    }
}
