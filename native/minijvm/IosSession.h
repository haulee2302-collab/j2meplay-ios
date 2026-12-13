#ifndef J2MEPLAY_IOS_SESSION_H
#define J2MEPLAY_IOS_SESSION_H

#include <stdint.h>
#include <stddef.h>

typedef struct {
    const void *handle;
    size_t width;
    size_t height;
    uint8_t *(*acquire)(const void *handle, int32_t access);
    intptr_t (*stride)(const void *handle);
    void (*finish)(const void *handle, int32_t publish);
} JpIosTexture;

/* Prepare and send controls on the platform thread. Run once on a worker. */
char *jp_play_screen_copy(void);
void jp_play_screen_free(char *text);
int jp_play_screen_post(const char *event);

void jp_ios_session_prepare(void);
int32_t jp_ios_session_run(const char *resources, const char *jar, const char *save_root,
                           int32_t fps, int32_t sound, JpIosTexture texture);
void jp_ios_session_stop(void);
void jp_ios_session_visible(int32_t visible);
void jp_ios_session_key(int32_t type, int32_t code);
void jp_ios_session_touch(int32_t type, int32_t x, int32_t y);

#endif
