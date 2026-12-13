# Adapt the pinned renderer's flush to publish BGRA directly from Core Graphics.
set(bridge "${jarbox_midp_SOURCE_DIR}/J2MEEmulator/NativeBridge")
set(renderer "${bridge}/j2me_render.m")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${renderer}")
file(READ "${renderer}" render_source)
set(original [=[    if (rc && g_flush_callback) {
        CGImageRef image = CGBitmapContextCreateImage(rc->ctx);
        g_flush_callback(image, rc->width, rc->height);
    }]=])
string(FIND "${render_source}" "${original}" flush_offset)
if(flush_offset LESS 0)
  message(FATAL_ERROR "Unsupported JarBox render flush")
endif()
set(replacement [=[    if (rc && atomic_load(&jp_ios_frame_enabled)) {
        jp_frame_publish(&jp_ios_frame_sink, CGBitmapContextGetData(rc->ctx),
                         (size_t)rc->width, (size_t)rc->height,
                         CGBitmapContextGetBytesPerRow(rc->ctx));
    }]=])
string(REPLACE "${original}" "${replacement}" render_source "${render_source}")
string(REPLACE "arr->arr_body" "jarray_body(arr)" render_source "${render_source}")
string(REPLACE "xArr->arr_body" "jarray_body(xArr)" render_source "${render_source}")
string(REPLACE "yArr->arr_body" "jarray_body(yArr)" render_source "${render_source}")
string(REPLACE "arr->arr_length" "jarray_length(arr)" render_source "${render_source}")
# Reuse the bitmap snapshot of a decoded immutable image between sprite blits.
string(REPLACE "typedef struct RenderImage {\n    CGContextRef ctx;"
  "typedef struct RenderImage {\n    CGContextRef ctx;\n    CGImageRef snapshot;"
  render_source "${render_source}")
string(REPLACE "CGImageRef cgImage = CGBitmapContextCreateImage(img->ctx);"
  "CGImageRef cgImage = snapshot_image(img);" render_source "${render_source}")
string(REPLACE "    CGContextRef ictx = img->ctx;\n" "" render_source "${render_source}")
string(REPLACE "CGImageRef fullImage = CGBitmapContextCreateImage(ictx);"
  "CGImageRef fullImage = snapshot_image(img);" render_source "${render_source}")
string(REPLACE "    CGContextDrawImage(img->ctx, CGRectMake(0, 0, img->width, img->height), cgImage);\n    CGImageRelease(cgImage);"
  "    CGContextDrawImage(img->ctx, CGRectMake(0, 0, img->width, img->height), cgImage);\n    CGImageRelease(cgImage);\n    img->snapshot = CGBitmapContextCreateImage(img->ctx);"
  render_source "${render_source}")
string(REPLACE "        CGContextRef ctx = img->ctx;"
  "        if (img->snapshot) CGImageRelease(img->snapshot);\n        CGContextRef ctx = img->ctx;"
  render_source "${render_source}")
string(REPLACE "        if (img->ctx) { CGContextRelease(img->ctx); img->ctx = NULL; }"
  "        if (img->snapshot) CGImageRelease(img->snapshot);\n        if (img->ctx) { CGContextRelease(img->ctx); img->ctx = NULL; }"
  render_source "${render_source}")
string(REPLACE "static s32 n_drawImage(Runtime *runtime, JClass *clazz)" [=[
static CGImageRef snapshot_image(RenderImage *img) {
    return img->snapshot ? CGImageRetain(img->snapshot) : CGBitmapContextCreateImage(img->ctx);
}

static s32 n_drawImage(Runtime *runtime, JClass *clazz)]=] render_source "${render_source}")

file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/JpIosRenderer.m" CONTENT [=[
#include <stdatomic.h>
#include "IosRenderer.h"
#include "j2me_render.h"

/* These hooks are changed only on the VM thread between sessions. */
extern atomic_int jp_ios_frame_enabled;
static JpFrameSink jp_ios_frame_sink;
static JpIosTexture jp_ios_texture;

static uint8_t *acquire_texture(void *context, size_t width, size_t height, size_t *stride) {
    JpIosTexture *texture = context;
    if (width != texture->width || height != texture->height) {
        return NULL;
    }
    uint8_t *pixels = texture->acquire(texture->handle, 0);
    if (pixels) {
        const intptr_t bytes_per_row = texture->stride(texture->handle);
        *stride = bytes_per_row > 0 ? (size_t)bytes_per_row : 0;
    }
    return pixels;
}

static void finish_texture(void *context, int publish) {
    JpIosTexture *texture = context;
    texture->finish(texture->handle, publish ? 1 : 0);
}
s64 g_native_extra_heap;

int jp_ios_render_attach(MiniJVM *vm, JpIosTexture texture) {
    if (!vm || jp_ios_frame_sink.context || !texture.handle || !texture.acquire ||
        !texture.stride || !texture.finish || !texture.width || !texture.height) {
        return 0;
    }
    jp_ios_texture = texture;
    jp_ios_frame_sink = (JpFrameSink){&jp_ios_texture, acquire_texture, finish_texture};
    j2me_render_reg_natives(vm);
    return 1;
}

void jp_ios_render_detach(void) {
    if (!jp_ios_frame_sink.context) return;
    jp_ios_frame_sink = (JpFrameSink){0};
    jp_ios_texture = (JpIosTexture){0};
    j2me_render_stop();
    j2me_render_cleanup();
}

@render_source@
]=] @ONLY)

enable_language(OBJC)
foreach(part j2me_input.c j2me_audio.m j2me_ui.m)
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${bridge}/${part}")
  file(READ "${bridge}/${part}" native_source)
  string(REPLACE "arr->arr_body" "jarray_body(arr)" native_source "${native_source}")
  string(REPLACE "arr->arr_length" "jarray_length(arr)" native_source "${native_source}")
  if(part STREQUAL "j2me_audio.m")
    string(PREPEND native_source "#include \"j2me_input.h\"\n")
    foreach(method audioStart audioMidiStart audioPlayTone)
      set(signature "static s32 n_${method}(Runtime *runtime, JClass *clazz) {")
      string(REPLACE "${signature}" "${signature}\n    if (!jp_ios_session_audio_enabled()) return RUNTIME_STATUS_NORMAL;"
        native_source "${native_source}")
    endforeach()
    string(PREPEND native_source "int jp_ios_session_audio_enabled(void);\n")
  elseif(part STREQUAL "j2me_ui.m")
    string(REPLACE "const char *urlStr = utf8_cstr(u);" "NSString *urlString = [NSString stringWithUTF8String:utf8_cstr(u)];"
      native_source "${native_source}")
    string(REPLACE "[NSString stringWithUTF8String:urlStr]" "urlString" native_source "${native_source}")
  elseif(part STREQUAL "j2me_input.c")
    string(PREPEND native_source "#include <pthread.h>\nstatic pthread_mutex_t input_lock = PTHREAD_MUTEX_INITIALIZER;\n")
    string(REPLACE "    enqueue_event(type, x, y, 0);"
      "    pthread_mutex_lock(&input_lock);\n    enqueue_event(type, x, y, 0);\n    pthread_mutex_unlock(&input_lock);"
      native_source "${native_source}")
    string(REPLACE "    enqueue_event(type, 0, 0, keyCode);"
      "    pthread_mutex_lock(&input_lock);\n    enqueue_event(type, 0, 0, keyCode);\n    pthread_mutex_unlock(&input_lock);"
      native_source "${native_source}")
    string(REPLACE "void j2me_input_reset(void) {"
      "void j2me_input_reset(void) {\n    pthread_mutex_lock(&input_lock);" native_source "${native_source}")
    string(REPLACE "    printf(\"[J2ME Input] Ring buffer reset"
      "    pthread_mutex_unlock(&input_lock);\n    printf(\"[J2ME Input] Ring buffer reset" native_source "${native_source}")
  endif()
  file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${part}" CONTENT "@native_source@" @ONLY)
  list(APPEND native_parts "${CMAKE_CURRENT_BINARY_DIR}/${part}")
endforeach()

add_library(j2meplay_minijvm_renderer STATIC IosSession.c PlayScreen.c
  "${CMAKE_CURRENT_BINARY_DIR}/JpIosRenderer.m" ${native_parts})
target_compile_options(j2meplay_minijvm_renderer PRIVATE $<$<COMPILE_LANGUAGE:OBJC>:-fobjc-arc>)
target_include_directories(j2meplay_minijvm_renderer PRIVATE "${bridge}")
target_link_libraries(j2meplay_minijvm_renderer PUBLIC j2meplay_minijvm
  "-framework CoreGraphics" "-framework CoreText" "-framework ImageIO"
  "-framework Foundation" "-framework UIKit" "-framework CoreHaptics" "-framework AVFoundation")
