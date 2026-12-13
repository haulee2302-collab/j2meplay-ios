#include "IosSession.h"

#include "IosRenderer.h"
#include "PlayScreen.h"
#include "j2me_audio.h"
#include "j2me_input.h"
#include "j2me_ui.h"
#include "garbage.h"
#include "jvm_util.h"
#include <stdatomic.h>
#include <stdio.h>

static atomic_int stopping;
static atomic_int audio_enabled;
atomic_int jp_ios_frame_enabled;
static int allocator_ready;

int jp_ios_session_audio_enabled(void) { return atomic_load(&audio_enabled); }

void jp_ios_session_prepare(void) {
    atomic_store(&stopping, 0);
    atomic_store(&jp_ios_frame_enabled, 1);
    j2me_input_reset();
    jp_play_screen_reset();
}

void jp_ios_session_stop(void) {
    atomic_store(&stopping, 1);
    atomic_store(&jp_ios_frame_enabled, 0);
}

void jp_ios_session_visible(int32_t visible) {
    atomic_store(&jp_ios_frame_enabled, visible != 0 && !atomic_load(&stopping));
}

void jp_ios_session_key(int32_t type, int32_t code) {
    if (!atomic_load(&stopping)) j2me_input_post_key(type, code);
}

void jp_ios_session_touch(int32_t type, int32_t x, int32_t y) {
    if (!atomic_load(&stopping)) j2me_input_post_touch(type, x, y);
}

/* The Java event loop polls the stop flag through the MIDP input bridge. */
int jvm_bridge_is_stop_requested(void) {
    return atomic_load(&stopping);
}

int32_t jp_ios_session_run(const char *resources, const char *jar, const char *save_root,
                           int32_t fps, int32_t sound, JpIosTexture texture) {
    if (atomic_load(&stopping)) return 0;
    atomic_store(&audio_enabled, sound != 0);
    char boot[4096], classpath[8192];
    int boot_length = snprintf(boot, sizeof boot, "%s/minijvm_rt.jar", resources);
    int cp_length = snprintf(classpath, sizeof classpath, "%s/j2me_api.jar:%s", resources, jar);
    if (boot_length < 0 || (size_t)boot_length >= sizeof boot ||
        cp_length < 0 || (size_t)cp_length >= sizeof classpath) return -1;

    if (!allocator_ready) {
        jvm_init_mem_alloc();
        allocator_ready = 1;
    }
    MiniJVM *vm = jvm_create();
    if (!vm) return -2;
    vm->max_heap_size = 64 * 1024 * 1024;
    vm->startup_dir = utf8_create_c(save_root);
    int32_t status = jvm_init(vm, boot, classpath);
    int attached = 0;
    if (status == 0) {
        attached = jp_ios_render_attach(vm, texture);
        if (attached && !atomic_load(&stopping)) {
            j2me_input_set_canvas_size((int)texture.width, (int)texture.height);
            j2me_input_reg_natives(vm);
            j2me_audio_reg_natives(vm);
            j2me_ui_reg_natives(vm);
            jp_play_screen_register(vm);
            char value[32];
            snprintf(value, sizeof value, "%zu", texture.width);
            sys_properties_set_c(vm, "j2me.screen.width", value);
            snprintf(value, sizeof value, "%zu", texture.height);
            sys_properties_set_c(vm, "j2me.screen.height", value);
            snprintf(value, sizeof value, "%d", fps);
            sys_properties_set_c(vm, "j2me.fps.limit", value);
            sys_properties_set_c(vm, "j2meplay.sound", sound ? "true" : "false");
            sys_properties_set_c(vm, "app.save.root", save_root);
            sys_properties_set_c(vm, "microedition.platform", "J2ME Play");
            sys_properties_set_c(vm, "microedition.encoding", "UTF-8");
            sys_properties_set_c(vm, "microedition.locale", "en");
            sys_properties_set_c(vm, "microedition.profiles", "MIDP-2.0");
            sys_properties_set_c(vm, "microedition.configuration", "CLDC-1.1");

            ArrayList *args = arraylist_create(0);
            arraylist_push_back(args, (void *)jar);
            status = call_main(vm, "javax/microedition/shell/MIDletRunner", args);
            arraylist_destroy(args);
        } else if (!attached) {
            status = -3;
        }
        vm->collector->exit_flag = 1;
        thread_stop_all(vm);
    }
    jvm_destroy(vm);
    j2me_audio_stop_all();
    jp_play_screen_reset();
    if (attached) jp_ios_render_detach();
    return status;
}
