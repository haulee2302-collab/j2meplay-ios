#include "IosSession.h"

#include "IosRenderer.h"
#include "PlayScreen.h"
#include "j2me_audio.h"
#include "j2me_ui.h"
#include "garbage.h"
#include "jvm_util.h"
#include <pthread.h>
#include <stdio.h>

static pthread_mutex_t lifecycle = PTHREAD_MUTEX_INITIALIZER;
static unsigned int active_vms;
static int allocator_ready;

void jp_vm_request_collection(MiniJVM *vm);

void jp_ios_request_memory_reclaim(JpPlayScreen *screen) {
    // Keep the VM alive until the asynchronous collection request is queued.
    pthread_mutex_lock(&lifecycle);
    jp_vm_request_collection(jp_play_screen_active_vm(screen));
    pthread_mutex_unlock(&lifecycle);
}

static MiniJVM *create_vm(char *boot, char *classpath, const char *save_root, int32_t *status) {
    pthread_mutex_lock(&lifecycle);
    if (!allocator_ready) {
        jvm_init_mem_alloc();
        allocator_ready = 1;
    }
    MiniJVM *vm = jvm_create();
    if (vm) {
        ++active_vms;
        vm->max_heap_size = 64 * 1024 * 1024;
        vm->startup_dir = utf8_create_c(save_root);
        *status = jvm_init(vm, boot, classpath);
    }
    pthread_mutex_unlock(&lifecycle);
    return vm;
}

int32_t jp_ios_session_run(const char *resources, const char *jar, const char *save_root,
                           int32_t fps, int32_t sound, JpIosTexture texture, JpPlayScreen *screen) {
    if (jp_play_screen_is_stopped(screen)) return 0;
    char boot[4096], classpath[8192];
    int boot_length = snprintf(boot, sizeof boot, "%s/minijvm_rt.jar", resources);
    int cp_length = snprintf(classpath, sizeof classpath, "%s/j2me_api.jar:%s", resources, jar);
    if (boot_length < 0 || (size_t)boot_length >= sizeof boot ||
        cp_length < 0 || (size_t)cp_length >= sizeof classpath) return -1;

    int32_t status = 0;
    MiniJVM *vm = create_vm(boot, classpath, save_root, &status);
    if (!vm) return -2;

    if (status == 0 && !jp_play_screen_is_stopped(screen)) {
        if (jp_ios_render_attach(vm, screen, texture) && jp_play_screen_register(vm, screen)) {
            jp_play_screen_audio(screen, sound);
            j2me_audio_reg_natives(vm);
            j2me_ui_reg_natives(vm);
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

            ArrayList *args = arraylist_create(1);
            if (args) {
                arraylist_push_back(args, (void *)jar);
                status = call_main(vm, "javax/microedition/shell/MIDletRunner", args);
                arraylist_destroy(args);
            } else {
                status = -4;
            }
        } else if (!jp_play_screen_is_stopped(screen)) {
            status = -3;
        }
    }

    jp_play_screen_stop(screen);
    if (vm->collector) {
        vm->collector->exit_flag = 1;
        thread_stop_all(vm);
    }
    pthread_mutex_lock(&lifecycle);
    jvm_destroy(vm);
    jp_ios_render_release_screen(screen);
    jp_play_screen_unbind(screen);
    if (--active_vms == 0) jp_ios_render_detach();
    pthread_mutex_unlock(&lifecycle);
    jp_ios_audio_stop(screen);
    return status;
}
