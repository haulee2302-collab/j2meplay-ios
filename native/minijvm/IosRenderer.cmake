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
set(replacement [=[    if (rc) {
        jp_play_screen_publish(runtime->jvm, CGBitmapContextGetData(rc->ctx),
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

# Paint threads in different VMs share reclamation, but never share a bitmap.
string(REPLACE "static void process_dead_shells(void) {"
  "static spinlock_t reclaim_lock = {0};\n\nstatic void process_dead_shells(void) {\n    spin_lock(&reclaim_lock);"
  render_source "${render_source}")
string(REPLACE "    g_dead_img_gen1 = atomic_exchange_explicit(&g_dead_img_gen0, NULL, memory_order_acquire);"
  "    g_dead_img_gen1 = atomic_exchange_explicit(&g_dead_img_gen0, NULL, memory_order_acquire);\n    spin_unlock(&reclaim_lock);"
  render_source "${render_source}")
string(REPLACE "static CGColorSpaceRef getColorSpace(void) {"
  "static CGColorSpaceRef getColorSpace(void) {\n    spin_lock(&g_track_lock);"
  render_source "${render_source}")
string(REPLACE "    return g_colorSpace;"
  "    CGColorSpaceRef result = g_colorSpace;\n    spin_unlock(&g_track_lock);\n    return result;"
  render_source "${render_source}")

include("${CMAKE_CURRENT_LIST_DIR}/IosRenderResources.cmake")

file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/JpIosRenderer.m" CONTENT [=[
#include "IosRenderer.h"
#include "PlayScreen.h"
#include "j2me_render.h"
#include <limits.h>

s64 g_native_extra_heap;

int jp_ios_render_attach(MiniJVM *vm, JpPlayScreen *screen, JpIosTexture texture) {
    if (!vm || !jp_play_screen_attach_texture(screen, texture)) return 0;
    j2me_render_reg_natives(vm);
    return 1;
}

void jp_ios_render_detach(void) {
    j2me_render_stop();
    j2me_render_cleanup();
}

@render_source@
]=] @ONLY)

enable_language(OBJC)
include("${CMAKE_CURRENT_LIST_DIR}/IosAudio.cmake")
foreach(part j2me_audio.m j2me_ui.m)
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${bridge}/${part}")
  file(READ "${bridge}/${part}" native_source)
  string(REPLACE "arr->arr_body" "jarray_body(arr)" native_source "${native_source}")
  string(REPLACE "arr->arr_length" "jarray_length(arr)" native_source "${native_source}")
  if(part STREQUAL "j2me_audio.m")
    j2meplay_audio_source(native_source)
  else()
    string(REPLACE "const char *urlStr = utf8_cstr(u);" "NSString *urlString = [NSString stringWithUTF8String:utf8_cstr(u)];"
      native_source "${native_source}")
    string(REPLACE "[NSString stringWithUTF8String:urlStr]" "urlString" native_source "${native_source}")
  endif()
  file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${part}" CONTENT "@native_source@" @ONLY)
  list(APPEND native_parts "${CMAKE_CURRENT_BINARY_DIR}/${part}")
endforeach()

add_library(j2meplay_minijvm_renderer STATIC IosSession.c
  "${CMAKE_CURRENT_BINARY_DIR}/JpIosRenderer.m" ${native_parts})
target_compile_options(j2meplay_minijvm_renderer PRIVATE $<$<COMPILE_LANGUAGE:OBJC>:-fobjc-arc>)
target_include_directories(j2meplay_minijvm_renderer PRIVATE "${bridge}")
target_link_libraries(j2meplay_minijvm_renderer PUBLIC j2meplay_minijvm
  "-framework CoreGraphics" "-framework CoreText" "-framework ImageIO"
  "-framework Foundation" "-framework UIKit" "-framework CoreHaptics" "-framework AVFoundation")
