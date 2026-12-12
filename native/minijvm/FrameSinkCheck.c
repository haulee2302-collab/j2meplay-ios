#include "FrameSink.h"

#include <string.h>

typedef struct {
    uint8_t bytes[24];
    size_t stride;
    int releases;
    int published;
    int busy;
} Buffer;

static uint8_t *acquire(void *context, size_t width, size_t height, size_t *stride) {
    Buffer *buffer = context;
    if (width != 2 || height != 2 || buffer->busy) {
        return NULL;
    }
    *stride = buffer->stride;
    return buffer->bytes;
}

static void finish(void *context, int publish) {
    Buffer *buffer = context;
    ++buffer->releases;
    buffer->published = publish;
}

int main(void) {
    const uint8_t source[] = {1, 2, 3, 4, 5, 6, 7, 8, 0, 0,
                              9, 10, 11, 12, 13, 14, 15, 16, 0, 0};
    Buffer buffer = {{0}, 12, 0, 0, 0};
    JpFrameSink sink = {&buffer, acquire, finish};
    if (!jp_frame_publish(&sink, source, 2, 2, 10) || buffer.releases != 1 ||
        !buffer.published || memcmp(buffer.bytes, source, 8) ||
        memcmp(buffer.bytes + 12, source + 10, 8) || buffer.bytes[8] != 0) {
        return 1;
    }

    buffer.stride = 7;
    if (jp_frame_publish(&sink, source, 2, 2, 10) || buffer.releases != 2 ||
        buffer.published) {
        return 2;
    }

    buffer.busy = 1;
    if (jp_frame_publish(&sink, source, 2, 2, 10) || buffer.releases != 2) {
        return 3;
    }
    return 0;
}
