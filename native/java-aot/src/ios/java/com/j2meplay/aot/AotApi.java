package com.j2meplay.aot;

import org.robovm.apple.foundation.NSString;
import org.robovm.apple.foundation.NSData;
import org.robovm.objc.ObjCProtocol;
import org.robovm.objc.annotation.Method;

public interface AotApi extends ObjCProtocol {
    @Method(selector = "runProbeAtPath:")
    int runProbe(NSString path);

    @Method(selector = "startSession:path:dataDirectory:width:height:proxyType:proxyHost:proxyPort:proxyUser:proxyPassword:")
    NSString startSession(NSString id, NSString path, NSString dataDirectory, int width, int height, NSString proxyType, NSString proxyHost, int proxyPort, NSString proxyUser, NSString proxyPassword);

    @Method(selector = "pollSession:render:force:")
    NSString pollSession(NSString id, boolean render, boolean force);

    @Method(selector = "takeFrame:")
    NSData takeFrame(NSString id);

    @Method(selector = "keySession:code:down:")
    NSString keySession(NSString id, int code, boolean down);

    @Method(selector = "pointerSession:phase:x:y:")
    NSString pointerSession(NSString id, NSString phase, int x, int y);

    @Method(selector = "stopSession:")
    NSString stopSession(NSString id);
}
