#ifndef J2MEPLAY_PLAY_SCREEN_H
#define J2MEPLAY_PLAY_SCREEN_H

#include "jvm.h"
#include "IosSession.h"

typedef struct {
    int kind;
    char host[256];
    char port[6];
    char user[256];
    char password[256];
} JpProxy;

int jp_play_screen_proxy_for_vm(MiniJVM *vm, JpProxy *proxy);
int jp_play_screen_register(MiniJVM *vm, JpPlayScreen *screen);
void jp_play_screen_unbind(JpPlayScreen *screen);
int jp_play_screen_is_stopped(JpPlayScreen *screen);
void jp_play_screen_audio(JpPlayScreen *screen, int enabled);
JpPlayScreen *jp_play_screen_for_vm(MiniJVM *vm);
MiniJVM *jp_play_screen_active_vm(JpPlayScreen *screen);
int jp_play_screen_audio_enabled(MiniJVM *vm);
void jp_ios_audio_stop(JpPlayScreen *screen);
int jp_play_screen_attach_texture(JpPlayScreen *screen, JpIosTexture texture);
void jp_play_screen_publish(MiniJVM *vm, const uint8_t *pixels,
                           size_t width, size_t height, size_t stride);

#endif
