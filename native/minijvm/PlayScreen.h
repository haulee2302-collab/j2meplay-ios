#ifndef J2MEPLAY_PLAY_SCREEN_H
#define J2MEPLAY_PLAY_SCREEN_H

#include "jvm.h"
#include "IosSession.h"

int jp_play_screen_register(MiniJVM *vm, JpPlayScreen *screen);
void jp_play_screen_unbind(JpPlayScreen *screen);
int jp_play_screen_is_stopped(JpPlayScreen *screen);
void jp_play_screen_audio(JpPlayScreen *screen, int enabled);
JpPlayScreen *jp_play_screen_for_vm(MiniJVM *vm);
int jp_play_screen_audio_enabled(MiniJVM *vm);
void jp_ios_audio_stop(JpPlayScreen *screen);
int jp_play_screen_attach_texture(JpPlayScreen *screen, JpIosTexture texture);
void jp_play_screen_publish(MiniJVM *vm, const uint8_t *pixels,
                           size_t width, size_t height, size_t stride);

#endif
