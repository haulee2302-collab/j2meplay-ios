#include "PlayScreen.h"
#include "garbage.h"
#include "jvm_util.h"
#include "tinycthread.h"

#include <stdio.h>
#include <string.h>

enum { session_count = 8 };
typedef struct {
    MiniJVM *vm;
    JpPlayScreen *screen;
    thrd_t thread;
    char token[16];
    int started;
    uint8_t pixel[4];
    int frames;
} Session;

static uint8_t *acquire(const void *context, int32_t access) {
    Session *session = (Session *)context;
    return session->pixel;
}

static intptr_t stride(const void *context) {
    return 4;
}

static void finish(const void *context, int32_t publish) {
    Session *session = (Session *)context;
    session->frames += publish != 0;
}

static int run(void *context) {
    Session *session = context;
    ArrayList *args = arraylist_create(1);
    if (!args) return 1;
    arraylist_push_back(args, session->token);
    int result = call_main(session->vm, "javax.microedition.lcdui.VmIsolationCheck", args);
    arraylist_destroy(args);
    char expected[64];
    snprintf(expected, sizeof expected, "\"text\":\"session-%s\"", session->token);
    char *snapshot = jp_play_screen_copy(session->screen);
    if (!snapshot || !strstr(snapshot, expected)) result = 1;
    jp_play_screen_free(snapshot);
    uint8_t pixels[4] = {(uint8_t)session->token[0], 0, 0, 255};
    jp_play_screen_publish(session->vm, pixels, 1, 1, 4);
    pixels[1] = 42;
    jp_play_screen_publish(session->vm, pixels, 1, 1, 4);
    if (session->frames != 1 || session->pixel[0] != pixels[0] || session->pixel[1] != 0) result = 1;
    jp_play_screen_visible(session->screen, 1);
    jp_play_screen_publish(session->vm, pixels, 1, 1, 4);
    if (session->frames != 2 || memcmp(session->pixel, pixels, sizeof pixels)) result = 1;
    jp_play_screen_stop(session->screen);
    jp_play_screen_publish(session->vm, pixels, 1, 1, 4);
    if (session->frames != 2) result = 1;
    return result;
}

int main(int argc, char **argv) {
    if (argc != 3) return 1;
    jvm_init_mem_alloc();
    Session sessions[session_count] = {0};
    int result = 0;

    // Serialize bootstrap because upstream installs process-level hooks.
    for (int i = 0; i < session_count; ++i) {
        Session *session = &sessions[i];
        session->vm = jvm_create();
        if (!session->vm) { result = 1; break; }
        session->vm->max_heap_size = 32 * 1024 * 1024;
        if (jvm_init(session->vm, argv[1], argv[2]) != 0) { result = 1; break; }
        if (session->vm->collector->_garbage_thread_status != GARBAGE_THREAD_PAUSE) {
            fprintf(stderr, "GC started before the first guest thread was registered\n");
            result = 1;
            break;
        }
        snprintf(session->token, sizeof session->token, "%d", i + 1);
        sys_properties_set_c(session->vm, "j2meplay.test.session", session->token);
        session->screen = jp_play_screen_create();
        char edit[64];
        snprintf(edit, sizeof edit, "1\ntext\n0\nsession-%s", session->token);
        JpIosTexture texture = {session, 1, 1, acquire, stride, finish};
        if (!jp_play_screen_register(session->vm, session->screen) ||
                !jp_play_screen_attach_texture(session->screen, texture) ||
                !jp_play_screen_post(session->screen, edit)) {
            result = 1;
            break;
        }
        jp_play_input_post(session->screen, 3, 0, 0, 49 + i);
        jp_play_input_post(session->screen, 0, i + 20, i + 40, 0);
    }

    // Start the guest threads together after all eight VMs are initialized.
    for (int i = 0; result == 0 && i < session_count; ++i) {
        Session *session = &sessions[i];
        if (thrd_create(&session->thread, run, session) != thrd_success) {
            result = 1;
            break;
        }
        session->started = 1;
    }

    for (int i = 0; i < session_count; ++i) {
        Session *session = &sessions[i];
        if (session->started) {
            int session_result = 1;
            if (thrd_join(session->thread, &session_result) != thrd_success || session_result != 0) {
                result = 1;
            }
        }
        if (session->vm) jvm_destroy(session->vm);
        jp_play_screen_destroy(session->screen);
    }
    jvm_destroy_mem_alloc();
    return result;
}
