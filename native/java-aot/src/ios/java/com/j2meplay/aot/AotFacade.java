package com.j2meplay.aot;

import java.io.File;
import com.android.okhttp.internal.tls.OkHostnameVerifier;
import java.util.HashMap;
import java.util.Map;
import org.robovm.apple.foundation.NSObject;
import org.robovm.apple.foundation.NSString;
import org.robovm.apple.foundation.NSData;

public final class AotFacade extends NSObject implements AotApi {
    private static final AotFacade INSTANCE = new AotFacade();
    private final Map<String, GuestSession> sessions = new HashMap<>();

    public static NSObject instantiate() { return INSTANCE; }

    @Override public int runProbe(NSString path) {
        try (GuestVm vm = new GuestVm(new File(path.toString()))) {
            Object result = vm.invokeStatic(vm.entryClass(), "run", "()I");
            return result instanceof Integer ? (Integer) result : -100;
        } catch (Exception | LinkageError error) {
            return -101;
        }
    }

    @Override public NSString startSession(NSString id, NSString path, NSString dataDirectory, int width, int height, NSString proxyType, NSString proxyHost, int proxyPort, NSString proxyUser, NSString proxyPassword) {
        String key = id.toString();
        if (sessions.containsKey(key)) return error(new IllegalStateException("Session already exists"));
        try {
            ProxyRoute route = proxyType.toString().isEmpty() ? null : new ProxyRoute(proxyType.toString(),
                    proxyHost.toString(), proxyPort, proxyUser.toString(), proxyPassword.toString(), OkHostnameVerifier.INSTANCE);
            sessions.put(key, new GuestSession(new File(path.toString()), width, height,
                    new File(dataDirectory.toString()), route));
            return new NSString("");
        } catch (Exception | LinkageError failure) {
            return error(failure);
        }
    }

    @Override public NSString pollSession(NSString id, boolean render, boolean force) {
        GuestSession session = sessions.get(id.toString());
        if (session == null) return new NSString("closed");
        String status = session.pollStatus(render, force);
        String diagnostics = session.drainNetworkDiagnostics();
        return new NSString(status.startsWith("error:") ? status : status + diagnostics);
    }

    @Override public NSData takeFrame(NSString id) {
        GuestSession session = sessions.get(id.toString());
        if (session == null) return null;
        byte[] pixels = session.takeFrame();
        return pixels == null ? null : new NSData(pixels);
    }

    @Override public NSString keySession(NSString id, int code, boolean down) {
        GuestSession session = sessions.get(id.toString());
        if (session == null) return new NSString("closed");
        try {
            session.key(code, down);
            return new NSString("");
        } catch (Exception | LinkageError failure) {
            return error(failure);
        }
    }

    @Override public NSString pointerSession(NSString id, NSString phase, int x, int y) {
        GuestSession session = sessions.get(id.toString());
        if (session == null) return new NSString("closed");
        try {
            session.pointer(phase.toString(), x, y);
            return new NSString("");
        } catch (Exception | LinkageError failure) {
            return error(failure);
        }
    }

    @Override public NSString stopSession(NSString id) {
        GuestSession session = sessions.remove(id.toString());
        if (session != null) session.stop();
        return new NSString("");
    }

    private static NSString error(Throwable failure) {
        return new NSString("error:" + failure.toString());
    }

}
