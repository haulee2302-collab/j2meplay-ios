#include "FrameSink.h"

#include <string.h>

int jp_frame_publish(const JpFrameSink *sink, const uint8_t *pixels,
                     size_t width, size_t height, size_t stride) {
    if (!sink || !sink->acquire || !sink->finish || !pixels ||
        !width || !height || width > SIZE_MAX / 4) {
        return 0;
    }
    const size_t row_bytes = width * 4;
    if (stride < row_bytes || height > SIZE_MAX / stride) {
        return 0;
    }

    size_t target_stride = 0;
    uint8_t *target = sink->acquire(sink->context, width, height, &target_stride);
    if (!target) {
        return 0;
    }
    const int publish = target_stride >= row_bytes && height <= SIZE_MAX / target_stride;
    if (publish) {
        if (stride == row_bytes && target_stride == row_bytes) {
            memcpy(target, pixels, row_bytes * height);
        } else {
            for (size_t row = 0; row < height; ++row) {
                memcpy(target + row * target_stride, pixels + row * stride, row_bytes);
            }
        }
    }
    sink->finish(sink->context, publish);
    return publish;
}
