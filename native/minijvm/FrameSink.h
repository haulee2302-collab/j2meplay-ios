#ifndef J2MEPLAY_FRAME_SINK_H
#define J2MEPLAY_FRAME_SINK_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    void *context;
    uint8_t *(*acquire)(void *context, size_t width, size_t height, size_t *stride);
    void (*finish)(void *context, int publish);
} JpFrameSink;

/* Called synchronously while the renderer owns the source pixels. */
int jp_frame_publish(const JpFrameSink *sink, const uint8_t *pixels,
                     size_t width, size_t height, size_t stride);

#endif
