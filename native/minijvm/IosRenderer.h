#ifndef J2MEPLAY_IOS_RENDERER_H
#define J2MEPLAY_IOS_RENDERER_H

#include "FrameSink.h"
#include "jvm.h"

#include "IosSession.h"

/* The current renderer owns process-wide state. Attach only one VM at a
   time, and detach after all of its rendering threads have stopped. */
int jp_ios_render_attach(MiniJVM *vm, JpIosTexture texture);
void jp_ios_render_detach(void);

#endif
