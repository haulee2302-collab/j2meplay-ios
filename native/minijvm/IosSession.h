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
typedef struct JpPlayScreen JpPlayScreen;
JpPlayScreen *jp_play_screen_create(void);
void jp_play_screen_destroy(JpPlayScreen *screen);
char *jp_play_screen_copy(JpPlayScreen *screen);
char *jp_play_screen_copy_failure(JpPlayScreen *screen);
void jp_play_screen_free(char *text);
int jp_play_screen_post(JpPlayScreen *screen, const char *event);
void jp_play_screen_stop(JpPlayScreen *screen);
int jp_play_screen_set_proxy(JpPlayScreen *screen, int32_t kind, const char *host, int32_t port,
                             const char *user, const char *password);
void jp_play_input_post(JpPlayScreen *screen, int32_t type, int32_t x, int32_t y, int32_t code);

int32_t jp_ios_session_run(const char *resources, const char *jar, const char *save_root,
                           int32_t fps, int32_t sound, JpIosTexture texture, JpPlayScreen *screen);
void jp_play_screen_visible(JpPlayScreen *screen, int32_t visible);
void jp_ios_request_memory_reclaim(JpPlayScreen *screen);

#endif
