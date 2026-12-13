#ifndef J2MEPLAY_IOS_RENDERER_H
#define J2MEPLAY_IOS_RENDERER_H

#include "FrameSink.h"
#include "jvm.h"

#include "IosSession.h"

/* Detach only after the last native VM has stopped. */
int jp_ios_render_attach(MiniJVM *vm, JpPlayScreen *screen, JpIosTexture texture);
void jp_ios_render_release_screen(JpPlayScreen *screen);
void jp_ios_render_detach(void);

#endif
