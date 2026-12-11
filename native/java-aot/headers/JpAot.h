#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@protocol JpAotApi
- (int)runProbeAtPath:(NSString *)path;
- (NSString *)startSession:(NSString *)session path:(NSString *)path dataDirectory:(NSString *)dataDirectory width:(int)width height:(int)height proxyType:(NSString *)proxyType proxyHost:(NSString *)proxyHost proxyPort:(int)proxyPort proxyUser:(NSString *)proxyUser proxyPassword:(NSString *)proxyPassword;
- (NSString *)pollSession:(NSString *)session render:(BOOL)render force:(BOOL)force;
- (nullable NSData *)takeFrame:(NSString *)session;
- (NSString *)keySession:(NSString *)session code:(int)code down:(BOOL)down;
- (NSString *)pointerSession:(NSString *)session phase:(NSString *)phase x:(int)x y:(int)y;
- (NSString *)stopSession:(NSString *)session;
@end

FOUNDATION_EXPORT NSObject *rvmInstantiateFramework(const char *className);

static inline NSObject<JpAotApi> *JpAotRuntime(void) {
    return (NSObject<JpAotApi> *)rvmInstantiateFramework("com.j2meplay.aot.AotFacade");
}

NS_ASSUME_NONNULL_END
