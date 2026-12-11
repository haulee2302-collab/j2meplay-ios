#import "JpAotPlugin.h"
#import <JpAot/JpAot.h>
#import <CoreVideo/CoreVideo.h>
#import <UIKit/UIKit.h>
#import <os/log.h>
#include <string.h>

@interface JpAotTexture : NSObject <FlutterTexture>
@property(nonatomic, copy) NSString *session;
@property(nonatomic) int width;
@property(nonatomic) int height;
@property(nonatomic, strong) NSData *lastFrame;
@property(nonatomic) BOOL needsPublish;
@property(nonatomic, copy) NSString *lastStartupState;
- (BOOL)publish:(NSData *)data;
@end

@implementation JpAotTexture {
    CVPixelBufferRef _buffer;
}

- (BOOL)publish:(NSData *)data {
    if (data.length != (NSUInteger)self.width * self.height * 4) return NO;
    CVPixelBufferRef next = NULL;
    NSDictionary *attributes = @{(id)kCVPixelBufferIOSurfacePropertiesKey: @{}};
    if (CVPixelBufferCreate(kCFAllocatorDefault, self.width, self.height,
                            kCVPixelFormatType_32BGRA, (__bridge CFDictionaryRef)attributes,
                            &next) != kCVReturnSuccess) return NO;
    if (CVPixelBufferLockBaseAddress(next, 0) != kCVReturnSuccess) {
        CVPixelBufferRelease(next);
        return NO;
    }
    size_t rowBytes = (size_t)self.width * 4;
    size_t stride = CVPixelBufferGetBytesPerRow(next);
    uint8_t *dst = CVPixelBufferGetBaseAddress(next);
    const uint8_t *src = data.bytes;
    for (int y = 0; y < self.height; y++) {
        memcpy(dst + y * stride, src + y * rowBytes, rowBytes);
    }
    CVPixelBufferUnlockBaseAddress(next, 0);
    @synchronized (self) {
        if (_buffer) CVPixelBufferRelease(_buffer);
        _buffer = next;
    }
    self.lastFrame = data;
    return YES;
}

- (CVPixelBufferRef)copyPixelBuffer {
    @synchronized (self) {
        return _buffer ? CVPixelBufferRetain(_buffer) : NULL;
    }
}

- (void)dealloc {
    if (_buffer) CVPixelBufferRelease(_buffer);
}
@end

@implementation JpAotPlugin {
    NSObject<JpAotApi> *_runtime;
    NSObject<FlutterTextureRegistry> *_registry;
    NSMutableDictionary<NSNumber *, JpAotTexture *> *_sessions;
}

+ (void)registerWithRegistrar:(NSObject<FlutterPluginRegistrar> *)registrar {
    JpAotPlugin *plugin = [[JpAotPlugin alloc] init];
    plugin->_registry = registrar.textures;
    plugin->_sessions = [NSMutableDictionary dictionary];
    FlutterMethodChannel *channel = [FlutterMethodChannel methodChannelWithName:@"jp_aot"
                                                               binaryMessenger:registrar.messenger];
    [registrar addMethodCallDelegate:plugin channel:channel];
}

- (FlutterError *)failure:(NSString *)message {
    return [FlutterError errorWithCode:@"J2ME_AOT" message:message details:nil];
}

- (BOOL)check:(NSString *)response result:(FlutterResult)result {
    if (!response) {
        result([self failure:@"Java AOT returned no response"]);
        return NO;
    }
    if ([response hasPrefix:@"error:"]) {
        result([self failure:[response substringFromIndex:6]]);
        return NO;
    }
    return YES;
}

- (void)handleMethodCall:(FlutterMethodCall *)call result:(FlutterResult)result {
    if (![call.arguments isKindOfClass:NSDictionary.class]) {
        result([self failure:@"Invalid arguments"]);
        return;
    }
    NSDictionary *args = call.arguments;
    NSString *method = call.method;
    if ([method isEqualToString:@"start"]) {
        NSString *path = args[@"path"];
        NSString *dataDirectory = args[@"dataDirectory"];
        int width = [args[@"width"] intValue], height = [args[@"height"] intValue];
        if (![path isKindOfClass:NSString.class] || ![dataDirectory isKindOfClass:NSString.class] || width < 1 || height < 1 ||
            width > 2048 || height > 2048) {
            result([self failure:@"Invalid JAR or screen dimensions"]);
            return;
        }
        if (!_runtime) _runtime = JpAotRuntime();
        if (!_runtime) {
            result([self failure:@"Java AOT framework unavailable"]);
            return;
        }
        JpAotTexture *texture = [[JpAotTexture alloc] init];
        texture.session = NSUUID.UUID.UUIDString;
        texture.width = width;
        texture.height = height;
        NSDictionary *proxy = [args[@"proxy"] isKindOfClass:NSDictionary.class] ? args[@"proxy"] : nil;
        id proxyArgument = args[@"proxy"];
        if (proxyArgument && proxyArgument != NSNull.null &&
            (!proxy || ![proxy[@"type"] isKindOfClass:NSString.class] ||
             ![@[@"http", @"socks5"] containsObject:proxy[@"type"]] ||
             ![proxy[@"host"] isKindOfClass:NSString.class] ||
             [proxy[@"host"] length] == 0 || ![proxy[@"port"] isKindOfClass:NSNumber.class] ||
             [proxy[@"port"] intValue] < 1 || [proxy[@"port"] intValue] > 65535)) {
            result([self failure:@"Invalid proxy configuration"]);
            return;
        }
        NSString *proxyType = proxy ? proxy[@"type"] : @"";
        NSString *proxyHost = [proxy[@"host"] isKindOfClass:NSString.class] ? proxy[@"host"] : @"";
        NSString *proxyUser = [proxy[@"user"] isKindOfClass:NSString.class] ? proxy[@"user"] : @"";
        NSString *proxyPassword = [proxy[@"pass"] isKindOfClass:NSString.class] ? proxy[@"pass"] : @"";
        NSString *response = [_runtime startSession:texture.session path:path dataDirectory:dataDirectory width:width height:height proxyType:proxyType proxyHost:proxyHost proxyPort:[proxy[@"port"] intValue] proxyUser:proxyUser proxyPassword:proxyPassword];
        if (![self check:response result:result]) return;
        int64_t textureId = [_registry registerTexture:texture];
        _sessions[@(textureId)] = texture;
        result(@(textureId));
        return;
    }
    NSNumber *textureId = args[@"id"];
    if (![textureId isKindOfClass:NSNumber.class]) {
        result([self failure:@"Invalid session"]);
        return;
    }
    JpAotTexture *texture = _sessions[textureId];
    if ([method isEqualToString:@"stop"]) {
        if (!texture) { result(nil); return; }
        [_sessions removeObjectForKey:textureId];
        [_registry unregisterTexture:textureId.longLongValue];
        NSString *response = [_runtime stopSession:texture.session];
        if ([self check:response result:result]) result(nil);
        return;
    }
    if (!texture) {
        if ([method isEqualToString:@"poll"]) result(@{@"closed": @YES});
        else if ([method isEqualToString:@"key"] || [method isEqualToString:@"pointer"] ||
                 [method isEqualToString:@"snapshot"]) result(nil);
        else result(FlutterMethodNotImplemented);
        return;
    }
    if ([method isEqualToString:@"poll"]) {
        NSString *response = [_runtime pollSession:texture.session
                                            render:[args[@"render"] boolValue]
                                             force:[args[@"force"] boolValue]];
        if (![response hasPrefix:@"error:"] && [response containsString:@"\n"]) {
            NSArray<NSString *> *parts = [response componentsSeparatedByString:@"\n"];
            response = parts.firstObject;
            for (NSUInteger i = 1; i < parts.count; i++) {
                os_log(OS_LOG_DEFAULT, "J2ME AOT network: %{public}@", parts[i]);
            }
        }
        if (!texture.lastFrame && response && ![response isEqualToString:texture.lastStartupState]) {
            texture.lastStartupState = response;
            if (![response hasPrefix:@"error:"]) os_log(OS_LOG_DEFAULT, "J2ME AOT startup: %{public}@", response);
        }
        if (![self check:response result:result]) return;
        if ([response isEqualToString:@"closed"]) {
            result(@{@"closed": @YES});
            return;
        }
        if ([response isEqualToString:@"ended"]) {
            result(@{@"ended": @YES});
            return;
        }
        BOOL firstFrame = texture.lastFrame == nil;
        BOOL render = [args[@"render"] boolValue];
        NSData *data = (firstFrame || render) ? [_runtime takeFrame:texture.session] : nil;
        if (data) {
            texture.lastFrame = data;
            texture.needsPublish = YES;
            if (firstFrame) NSLog(@"J2ME AOT first frame received (%lu bytes)", (unsigned long)data.length);
        }
        if (render && texture.needsPublish &&
                UIApplication.sharedApplication.applicationState == UIApplicationStateActive) {
            if (![texture publish:texture.lastFrame]) {
                result([self failure:@"Unable to publish Java framebuffer"]);
                return;
            }
            texture.needsPublish = NO;
            [_registry textureFrameAvailable:textureId.longLongValue];
        }
        NSMutableDictionary *state = [@{@"hasFrame": (texture.lastFrame ? @YES : @NO),
                                        @"running": @([response hasPrefix:@"running"])} mutableCopy];
        if ([args[@"pixels"] boolValue] && texture.lastFrame) {
            state[@"pixels"] = [FlutterStandardTypedData typedDataWithBytes:texture.lastFrame];
        }
        result(state);
    } else if ([method isEqualToString:@"snapshot"]) {
        NSData *data = texture.lastFrame;
        result(data ? [FlutterStandardTypedData typedDataWithBytes:data] : nil);
    } else if ([method isEqualToString:@"key"]) {
        NSString *response = [_runtime keySession:texture.session code:[args[@"code"] intValue]
                                            down:[args[@"down"] boolValue]];
        if ([self check:response result:result]) result(nil);
    } else if ([method isEqualToString:@"pointer"]) {
        NSString *response = [_runtime pointerSession:texture.session phase:args[@"phase"]
                                                    x:[args[@"x"] intValue] y:[args[@"y"] intValue]];
        if ([self check:response result:result]) result(nil);
    } else {
        result(FlutterMethodNotImplemented);
    }
}
@end
