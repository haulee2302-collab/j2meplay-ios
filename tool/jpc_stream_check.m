#import <Foundation/Foundation.h>
#import <zlib.h>
#import <assert.h>
#import "../packages/jp_jpc/ios/Classes/JpcStreamDecoder.h"

static NSData *packet(z_stream *stream, NSData *body, BOOL key) {
    const uint32_t n = (uint32_t)body.length;
    const uint8_t header[] = {'J', 'P', 'C', '1', 4, (uint8_t)(4 | (key ? 1 : 0)),
                              1, 224, 2, 128, n >> 24, n >> 16, n >> 8, n};
    NSMutableData *wire = [NSMutableData dataWithBytes:header length:sizeof(header)];
    stream->next_in = (Bytef *)body.bytes;
    stream->avail_in = (uInt)body.length;
    do {
        uint8_t compressed[256];
        stream->next_out = compressed;
        stream->avail_out = sizeof(compressed);
        const int status = deflate(stream, Z_SYNC_FLUSH);
        assert(status == Z_OK || (status == Z_BUF_ERROR && stream->avail_in == 0));
        [wire appendBytes:compressed length:sizeof(compressed) - stream->avail_out];
    } while (stream->avail_out == 0);
    assert(stream->avail_in == 0);
    return wire;
}

static NSData *verify(JpcStreamDecoder *decoder, NSData *wire, NSData *body) {
    NSData *decoded = [decoder decodeFrame:wire];
    assert(decoded != nil && decoded.length == body.length + 10);
    const uint8_t *bytes = decoded.bytes;
    assert((bytes[5] & 4) == 0);
    assert((bytes[5] & 1) == (((const uint8_t *)wire.bytes)[5] & 1));
    assert([[decoded subdataWithRange:NSMakeRange(10, body.length)] isEqualToData:body]);
    return decoded;
}

int main(void) {
    @autoreleasepool {
        // v4 frames with different timing metadata can draw identical pixels.
        uint8_t draw[] = {'J', 'P', 'C', '1', 4, 0, 1, 224, 2, 128,
                          0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                          10, 0, 0, 0, 0, 1, 224, 2, 128};
        NSData *drawing = [NSData dataWithBytes:draw length:sizeof(draw)];
        draw[10] = 1;
        draw[25] = 2;
        assert(JpcSameDrawing(drawing, [NSData dataWithBytes:draw length:sizeof(draw)]));
        draw[34] ^= 1;
        assert(!JpcSameDrawing(drawing, [NSData dataWithBytes:draw length:sizeof(draw)]));
        draw[34] ^= 1;
        draw[7] ^= 1;
        assert(!JpcSameDrawing(drawing, [NSData dataWithBytes:draw length:sizeof(draw)]));
        draw[7] ^= 1;
        draw[5] = 1;
        assert(!JpcSameDrawing(drawing, [NSData dataWithBytes:draw length:sizeof(draw)]));
        assert(!JpcSameDrawing(drawing, [NSData dataWithBytes:draw length:26]));
        NSData *shortFrame = [NSData dataWithBytes:draw length:10];
        assert(!JpcSameDrawing(shortFrame, shortFrame));
        const uint8_t v3[] = {'J', 'P', 'C', '1', 3, 0, 1, 224, 2, 128,
                              10, 0, 0, 0, 0, 1, 224, 2, 128};
        NSData *v3Frame = [NSData dataWithBytes:v3 length:sizeof(v3)];
        assert(JpcSameDrawing(v3Frame, v3Frame));

        z_stream stream = {0};
        assert(deflateInit2(&stream, Z_DEFAULT_COMPRESSION, Z_DEFLATED,
                            -MAX_WBITS, 8, Z_DEFAULT_STRATEGY) == Z_OK);
        NSMutableData *body = [NSMutableData dataWithLength:8192];
        uint8_t *bytes = body.mutableBytes;
        uint32_t seed = 7;
        for (NSUInteger i = 0; i < body.length; i++) {
            seed = seed * 1664525u + 1013904223u;
            bytes[i] = seed >> 24;
        }
        JpcStreamDecoder *decoder = [JpcStreamDecoder new];
        NSData *first = packet(&stream, body, NO);
        NSData *retained = verify(decoder, first, body);
        NSData *plain = [NSData dataWithBytes:"JPC1\x04\x01\x01\xe0\x02\x80" length:10];
        assert([[decoder decodeFrame:plain] isEqualToData:plain]);
        // The following packet references the dictionary established by the first.
        NSData *second = packet(&stream, body, YES);
        assert(second.length < 256);
        verify(decoder, second, body);
        NSData *third = packet(&stream, [NSData data], NO);
        verify(decoder, third, [NSData data]);
        // The renderer may retain a decoded frame while the dictionary advances.
        assert([[retained subdataWithRange:NSMakeRange(10, body.length)] isEqualToData:body]);
        assert((((const uint8_t *)retained.bytes)[5] & 1) == 0);
        JpcStreamDecoder *reusing = [JpcStreamDecoder new];
        NSData *borrowed = [reusing decodeBorrowedFrame:first];
        NSData *snapshot = [NSData dataWithBytes:borrowed.bytes length:borrowed.length];
        assert([snapshot isEqualToData:retained]);
        const void *storage = borrowed.bytes;
        NSData *updated = [reusing decodeBorrowedFrame:second];
        assert(updated.bytes == storage);
        assert((((const uint8_t *)updated.bytes)[5] & 1) == 1);
        assert([snapshot isEqualToData:retained]);
        assert([reusing decodeBorrowedFrame:third].length == 10);
        deflateEnd(&stream);

        JpcStreamDecoder *fresh = [JpcStreamDecoder new];
        NSMutableData *bad = [first mutableCopy];
        uint8_t *badBytes = bad.mutableBytes;
        badBytes[13] = 1; // Declared output one byte larger than actual output.
        assert([fresh decodeFrame:bad] == nil);
        fresh = [JpcStreamDecoder new];
        bad = [first mutableCopy];
        badBytes = bad.mutableBytes;
        badBytes[12] = 31;
        badBytes[13] = 255; // Declared output one byte smaller.
        assert([fresh decodeFrame:bad] == nil);
        puts("JPC1 streaming decoder checks passed");
    }
    return 0;
}
