#import "JpcStreamDecoder.h"
#import <zlib.h>
#import <stdint.h>
#import <limits.h>
#import <stdlib.h>
#import <string.h>

BOOL JpcSameDrawing(NSData *first, NSData *second) {
    if (first.length != second.length || first.length < 10) {
        return NO;
    }
    const uint8_t *a = first.bytes, *b = second.bytes;
    if (memcmp(a, b, 10) != 0) {
        return NO;
    }
    const NSUInteger header = a[4] == 4 ? 26 : (a[4] == 3 ? 10 : 0);
    if (header == 0 || first.length < header) {
        return NO;
    }
    return memcmp(a + header, b + header, first.length - header) == 0;
}

@implementation JpcStreamDecoder {
    z_stream _stream;
    BOOL _initialized;
    uint8_t *_scratch;
    NSUInteger _scratchCapacity;
}

- (nullable NSData *)decodeFrame:(NSData *)frame {
    return [self decodeFrame:frame borrowStorage:NO];
}

- (nullable NSData *)decodeBorrowedFrame:(NSData *)frame {
    return [self decodeFrame:frame borrowStorage:YES];
}

- (nullable NSData *)decodeFrame:(NSData *)frame borrowStorage:(BOOL)borrowStorage {
    const uint8_t *bytes = frame.bytes;
    if (frame.length < 10 || bytes[0] != 'J' || bytes[1] != 'P' ||
        bytes[2] != 'C' || bytes[3] != '1') {
        return nil;
    }
    if ((bytes[5] & 4) == 0) {
        return frame;
    }
    if (frame.length < 14 || frame.length - 14 > UINT_MAX) {
        return nil;
    }
    const uint32_t size = ((uint32_t)bytes[10] << 24) |
                          ((uint32_t)bytes[11] << 16) |
                          ((uint32_t)bytes[12] << 8) | bytes[13];
    // A compressed packet declares a signed 32-bit uncompressed length.
    if (size > INT32_MAX) {
        return nil;
    }
    if (!_initialized) {
        if (inflateInit2(&_stream, -MAX_WBITS) != Z_OK) {
            return nil;
        }
        _initialized = YES;
    }

    // Keep small frames off the per-packet allocation path. Large frames
    // still release their storage when rendering finishes.
    const NSUInteger outputLength = (NSUInteger)size + 10;
    const BOOL useScratch = borrowStorage && outputLength <= 256 * 1024;
    uint8_t *destination;
    if (useScratch) {
        if (_scratchCapacity < outputLength) {
            NSUInteger capacity = _scratchCapacity == 0 ? 4096 : _scratchCapacity;
            while (capacity < outputLength) capacity *= 2;
            uint8_t *grown = realloc(_scratch, capacity);
            if (grown == NULL) return nil;
            _scratch = grown;
            _scratchCapacity = capacity;
        }
        destination = _scratch;
    } else {
        destination = malloc(outputLength);
        if (destination == NULL) return nil;
    }
    memcpy(destination, bytes, 10);
    destination[5] &= ~4;
    _stream.next_in = (Bytef *)(bytes + 14);
    _stream.avail_in = (uInt)(frame.length - 14);
    _stream.next_out = destination + 10;
    _stream.avail_out = size;

    // Consume the sync-flush marker even when the declared output is exactly full.
    // An extra output byte means the packet length is invalid.
    uint8_t overflow = 0;
    BOOL checkingOverflow = NO;
    for (;;) {
        if (_stream.avail_out == 0) {
            _stream.next_out = &overflow;
            _stream.avail_out = 1;
            checkingOverflow = YES;
        }
        const uInt previousIn = _stream.avail_in;
        const uInt previousOut = _stream.avail_out;
        const int status = inflate(&_stream, Z_SYNC_FLUSH);
        if (status != Z_OK && status != Z_BUF_ERROR) {
            if (!useScratch) free(destination);
            return nil;
        }
        if (checkingOverflow && _stream.avail_out == 0) {
            if (!useScratch) free(destination);
            return nil;
        }
        if (_stream.avail_in == 0 && _stream.avail_out != 0) {
            break;
        }
        if (_stream.avail_in == previousIn && _stream.avail_out == previousOut) {
            if (!useScratch) free(destination);
            return nil;
        }
    }
    if (!checkingOverflow) {
        if (!useScratch) free(destination);
        return nil;
    }
    return [NSData dataWithBytesNoCopy:destination length:outputLength freeWhenDone:!useScratch];
}

- (void)dealloc {
    free(_scratch);
    if (_initialized) {
        inflateEnd(&_stream);
    }
}
@end
