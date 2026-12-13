# The collector does not run all guest finalizers when its VM stops.
foreach(type RenderContext RenderImage)
  string(REPLACE "    struct ${type} *next_dead;"
    "    JpPlayScreen *owner;\n    struct ${type} *prev_live;\n    struct ${type} *next_live;\n    struct ${type} *next_dead;"
    render_source "${render_source}")
endforeach()

set(tracking "static spinlock_t g_track_lock = {0};\n")
foreach(kind rc img)
  if(kind STREQUAL "rc")
    set(type RenderContext)
  else()
    set(type RenderImage)
  endif()
  string(CONFIGURE [=[
static @type@ *g_live_@kind@;

static void track_@kind@(@type@ *resource) {
    spin_lock(&g_track_lock);
    resource->next_live = g_live_@kind@;
    if (g_live_@kind@) g_live_@kind@->prev_live = resource;
    g_live_@kind@ = resource;
    spin_unlock(&g_track_lock);
}

static void untrack_@kind@(@type@ *resource) {
    spin_lock(&g_track_lock);
    if (resource->prev_live) resource->prev_live->next_live = resource->next_live;
    else g_live_@kind@ = resource->next_live;
    if (resource->next_live) resource->next_live->prev_live = resource->prev_live;
    spin_unlock(&g_track_lock);
}
]=] list_code @ONLY)
  string(APPEND tracking "${list_code}\n")
endforeach()

function(jp_replace_renderer_range begin end replacement)
  string(FIND "${render_source}" "${begin}" start)
  string(FIND "${render_source}" "${end}" stop)
  if(start LESS 0 OR stop LESS start)
    message(FATAL_ERROR "Unsupported JarBox renderer near ${begin}")
  endif()
  math(EXPR length "${stop} - ${start}")
  string(SUBSTRING "${render_source}" ${start} ${length} original)
  string(REPLACE "${original}" "${replacement}" render_source "${render_source}")
  set(render_source "${render_source}" PARENT_SCOPE)
endfunction()

jp_replace_renderer_range("// Global tracking arrays for forced cleanup between game sessions."
  "// Native memory counter" "${tracking}")
jp_replace_renderer_range("void j2me_render_cleanup(void) {" "    // Stop haptic engine" [=[
void jp_ios_render_release_screen(JpPlayScreen *screen) {
    // The owning VM has stopped. Other VMs may still change their own entries.
    spin_lock(&g_track_lock);
    for (RenderContext *rc = g_live_rc; rc;) {
        RenderContext *next = rc->next_live;
        if (!screen || rc->owner == screen) rc_release(rc);
        rc = next;
    }
    for (RenderImage *img = g_live_img; img;) {
        RenderImage *next = img->next_live;
        if (!screen || img->owner == screen) img_release(img);
        img = next;
    }
    spin_unlock(&g_track_lock);
}

void j2me_render_cleanup(void) {
    jp_ios_render_release_screen(NULL);
    process_dead_shells();
    process_dead_shells();
    if (g_colorSpace) {
        CGColorSpaceRelease(g_colorSpace);
        g_colorSpace = NULL;
    }

]=])
string(REPLACE "    printf(\"[J2ME Render] Cleanup: %d contexts, %d images released\\n\", rc_count, img_count);\n"
  "" render_source "${render_source}")

# Fail a native allocation with a zero handle. Keep signed byte counts in range.
set(bitmap_helpers [=[
static CGContextRef create_bitmap(size_t width, size_t height) {
    if (!width || !height || width > INT_MAX / 4 / height) return NULL;
    CGColorSpaceRef space = getColorSpace();
    if (!space) return NULL;
    return CGBitmapContextCreate(NULL, width, height, 8, width * 4, space,
                                 kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
}

]=])
string(REPLACE "static RenderContext *createRenderContext(int width, int height) {"
  "${bitmap_helpers}static RenderContext *createRenderContext(JpPlayScreen *owner, int width, int height) {"
  render_source "${render_source}")
string(REPLACE "static RenderImage *createMutableImage(int width, int height) {"
  "static RenderImage *createMutableImage(JpPlayScreen *owner, int width, int height) {"
  render_source "${render_source}")
string(REPLACE "static RenderImage *createImageFromData(const uint8_t *data, int length) {"
  "static RenderImage *createImageFromData(JpPlayScreen *owner, const uint8_t *data, int length) {"
  render_source "${render_source}")
string(REPLACE "\n    atomic_init(&rc->refcount, 1);"
  "\n    if (!rc) return NULL;\n    rc->owner = owner;\n    atomic_init(&rc->refcount, 1);"
  render_source "${render_source}")
string(REPLACE "\n    atomic_init(&img->refcount, 1);"
  "\n    if (!img) return NULL;\n    img->owner = owner;\n    atomic_init(&img->refcount, 1);"
  render_source "${render_source}")

set(bitmap_end "cs, kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);")
string(REPLACE "    CGColorSpaceRef cs = getColorSpace();\n    rc->ctx = CGBitmapContextCreate(NULL, width, height, 8, width * 4,\n                                     ${bitmap_end}"
  [=[    rc->ctx = create_bitmap(width, height);
    if (!rc->ctx) {
        free(rc);
        return NULL;
    }]=] render_source "${render_source}")
string(REPLACE "    CGColorSpaceRef cs = getColorSpace();\n    img->ctx = CGBitmapContextCreate(NULL, width, height, 8, width * 4,\n                                      ${bitmap_end}"
  [=[    img->ctx = create_bitmap(width, height);
    if (!img->ctx) {
        free(img);
        return NULL;
    }]=] render_source "${render_source}")
string(REPLACE "    CGImageSourceRef source = CGImageSourceCreateWithData(cfData, NULL);"
  [=[    if (!cfData) {
        free(img);
        return NULL;
    }
    CGImageSourceRef source = CGImageSourceCreateWithData(cfData, NULL);]=] render_source "${render_source}")
string(REPLACE "    img->width = (int)CGImageGetWidth(cgImage);\n    img->height = (int)CGImageGetHeight(cgImage);\n\n    CGColorSpaceRef cs = getColorSpace();\n    img->ctx = CGBitmapContextCreate(NULL, img->width, img->height, 8, img->width * 4,\n                                      ${bitmap_end}"
  [=[    size_t width = CGImageGetWidth(cgImage);
    size_t height = CGImageGetHeight(cgImage);
    img->ctx = create_bitmap(width, height);
    if (!img->ctx) {
        CGImageRelease(cgImage);
        free(img);
        return NULL;
    }
    img->width = (int)width;
    img->height = (int)height;]=] render_source "${render_source}")
string(REPLACE "    rc->ownsPixels = 1;"
  [=[    if (!rc->font) {
        CGContextRelease(rc->ctx);
        free(rc);
        return NULL;
    }
    rc->ownsPixels = 1;]=] render_source "${render_source}")
string(REPLACE "        atomic_init(&rc->refcount, 1);"
  [=[        if (!rc) {
            img_release(img);
            env->push_long(runtime->stack, 0);
            return RUNTIME_STATUS_NORMAL;
        }
        rc->owner = img->owner;
        atomic_init(&rc->refcount, 1);]=] render_source "${render_source}")
string(REPLACE "        rc->ownsPixels = 0; // pixels owned by the RenderImage, not this wrapper"
  [=[        if (!rc->font) {
            CGContextRelease(rc->ctx);
            free(rc);
            img_release(img);
            env->push_long(runtime->stack, 0);
            return RUNTIME_STATUS_NORMAL;
        }
        rc->ownsPixels = 0; // pixels owned by the RenderImage, not this wrapper]=] render_source "${render_source}")
string(REPLACE "        CTFontRef oldFont = __atomic_exchange_n(&rc->font, newFont, __ATOMIC_ACQ_REL);"
  [=[        if (!newFont) {
            rc_release(rc);
            return RUNTIME_STATUS_NORMAL;
        }
        CTFontRef oldFont = __atomic_exchange_n(&rc->font, newFont, __ATOMIC_ACQ_REL);]=] render_source "${render_source}")

string(REPLACE "createRenderContext(w, h)" "createRenderContext(jp_play_screen_for_vm(runtime->jvm), w, h)"
  render_source "${render_source}")
string(REPLACE "createMutableImage(w, h)" "createMutableImage(jp_play_screen_for_vm(runtime->jvm), w, h)"
  render_source "${render_source}")
string(REPLACE "    if (!arr) { env->push_long(runtime->stack, 0); return RUNTIME_STATUS_NORMAL; }\n    c8 *arrBody = jarray_body(arr);\n    RenderImage *img = createImageFromData((uint8_t *)arrBody + offset, length);"
  [=[    if (!arr || offset < 0 || length <= 0 || offset > jarray_length(arr) ||
        length > jarray_length(arr) - offset) {
        env->push_long(runtime->stack, 0);
        return RUNTIME_STATUS_NORMAL;
    }
    const uint8_t *data = (const uint8_t *)jarray_body(arr);
    RenderImage *img = createImageFromData(jp_play_screen_for_vm(runtime->jvm), data + offset, length);]=]
  render_source "${render_source}")
