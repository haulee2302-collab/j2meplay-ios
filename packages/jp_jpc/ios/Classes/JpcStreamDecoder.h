#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

// One decoder per WebSocket; compressed JPC1 packets share a deflate dictionary.
@interface JpcStreamDecoder : NSObject
- (nullable NSData *)decodeFrame:(NSData *)frame NS_SWIFT_NAME(decode(_:));
@end

NS_ASSUME_NONNULL_END
