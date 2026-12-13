#include "PlayScreen.h"
#include "FrameSink.h"
#include "RuntimeSecurity.h"
#include "jvm_util.h"
#include "spinlock.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define EVENT_CAPACITY 256

typedef struct {
    int32_t type, x, y, code;
} InputEvent;

struct JpPlayScreen {
    MiniJVM *vm;
    struct JpPlayScreen *next;
    char *snapshot;
    char *failure;
    char *events[EVENT_CAPACITY];
    unsigned int head;
    unsigned int count;
    InputEvent input[EVENT_CAPACITY];
    unsigned int input_head;
    unsigned int input_count;
    int stopping;
    int sound;
    int visible;
    int publishing;
    int presented;
    JpIosTexture texture;
    JpProxy proxy;
};

static spinlock_t lock = {0};
static JpPlayScreen *screens;

static JpPlayScreen *find_screen(MiniJVM *vm) {
    for (JpPlayScreen *screen = screens; screen; screen = screen->next) {
        if (screen->vm == vm) return screen;
    }
    return NULL;
}

int jp_play_screen_set_proxy(JpPlayScreen *screen, int32_t kind, const char *host, int32_t port,
                             const char *user, const char *password) {
    if (!screen || (kind != 1 && kind != 2) || !host || !host[0] ||
        port < 1 || port > 65535 || !user || !password ||
        strlen(host) >= sizeof screen->proxy.host || strlen(user) >= sizeof screen->proxy.user ||
        strlen(password) >= sizeof screen->proxy.password) return 0;
    spin_lock(&lock);
    int configured = !screen->vm && !screen->stopping;
    if (configured) {
        screen->proxy.kind = kind;
        strcpy(screen->proxy.host, host);
        snprintf(screen->proxy.port, sizeof screen->proxy.port, "%d", port);
        strcpy(screen->proxy.user, user);
        strcpy(screen->proxy.password, password);
    }
    spin_unlock(&lock);
    return configured;
}

int jp_play_screen_proxy_for_vm(MiniJVM *vm, JpProxy *proxy) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(vm);
    int configured = screen && screen->proxy.kind;
    if (configured) *proxy = screen->proxy;
    spin_unlock(&lock);
    return configured;
}

int jp_play_screen_is_stopped(JpPlayScreen *screen) {
    spin_lock(&lock);
    int stopped = !screen || screen->stopping;
    spin_unlock(&lock);
    return stopped;
}

void jp_play_screen_audio(JpPlayScreen *screen, int enabled) {
    spin_lock(&lock);
    screen->sound = enabled != 0;
    spin_unlock(&lock);
}

JpPlayScreen *jp_play_screen_for_vm(MiniJVM *vm) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(vm);
    spin_unlock(&lock);
    return screen;
}

MiniJVM *jp_play_screen_active_vm(JpPlayScreen *screen) {
    spin_lock(&lock);
    MiniJVM *vm = screen->stopping ? NULL : screen->vm;
    spin_unlock(&lock);
    return vm;
}

int jp_play_screen_audio_enabled(MiniJVM *vm) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(vm);
    int enabled = screen && !screen->stopping && screen->sound;
    spin_unlock(&lock);
    return enabled;
}

static uint8_t *acquire_texture(void *context, size_t width, size_t height, size_t *stride) {
    JpIosTexture *texture = context;
    if (width != texture->width || height != texture->height) return NULL;
    uint8_t *pixels = texture->acquire(texture->handle, 0);
    if (pixels) {
        intptr_t bytes = texture->stride(texture->handle);
        *stride = bytes > 0 ? (size_t)bytes : 0;
    }
    return pixels;
}

static void finish_texture(void *context, int publish) {
    JpIosTexture *texture = context;
    texture->finish(texture->handle, publish ? 1 : 0);
}

int jp_play_screen_attach_texture(JpPlayScreen *screen, JpIosTexture texture) {
    if (!screen || !texture.handle || !texture.width || !texture.height ||
            !texture.acquire || !texture.stride || !texture.finish) return 0;
    spin_lock(&lock);
    int attached = !screen->stopping && !screen->texture.handle;
    if (attached) screen->texture = texture;
    spin_unlock(&lock);
    return attached;
}

void jp_play_screen_visible(JpPlayScreen *screen, int32_t visible) {
    if (!screen) return;
    spin_lock(&lock);
    screen->visible = visible != 0;
    spin_unlock(&lock);
}

void jp_play_screen_publish(MiniJVM *vm, const uint8_t *pixels,
                           size_t width, size_t height, size_t stride) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(vm);
    if (!screen || screen->stopping || screen->publishing || !screen->texture.handle ||
            (!screen->visible && screen->presented)) {
        spin_unlock(&lock);
        return;
    }
    screen->publishing = 1;
    JpIosTexture texture = screen->texture;
    spin_unlock(&lock);

    // The VM worker retains the screen and Flutter texture until its threads stop.
    JpFrameSink sink = {&texture, acquire_texture, finish_texture};
    int presented = jp_frame_publish(&sink, pixels, width, height, stride);

    spin_lock(&lock);
    if (presented) screen->presented = 1;
    screen->publishing = 0;
    spin_unlock(&lock);
}

static char *copy_string(const char *text) {
    size_t length = strlen(text) + 1;
    char *copy = malloc(length);
    return copy ? memcpy(copy, text, length) : NULL;
}

JpPlayScreen *jp_play_screen_create(void) {
    return calloc(1, sizeof(JpPlayScreen));
}

void jp_play_screen_free(char *text) {
    free(text);
}

char *jp_play_screen_copy(JpPlayScreen *screen) {
    if (!screen) return NULL;
    spin_lock(&lock);
    char *copy = screen->snapshot ? copy_string(screen->snapshot) : NULL;
    spin_unlock(&lock);
    return copy;
}

int jp_play_screen_post(JpPlayScreen *screen, const char *event) {
    if (!screen || !event) return 0;
    char *copy = copy_string(event);
    if (!copy) return 0;
    spin_lock(&lock);
    int accepted = screen->count < EVENT_CAPACITY;
    if (accepted) {
        unsigned int tail = (screen->head + screen->count) % EVENT_CAPACITY;
        screen->events[tail] = copy;
        ++screen->count;
    }
    spin_unlock(&lock);
    if (!accepted) free(copy);
    return accepted;
}

void jp_play_screen_unbind(JpPlayScreen *screen) {
    if (!screen) return;
    spin_lock(&lock);
    for (JpPlayScreen **cursor = &screens; *cursor; cursor = &(*cursor)->next) {
        if (*cursor == screen) {
            *cursor = screen->next;
            screen->vm = NULL;
            screen->next = NULL;
            break;
        }
    }
    spin_unlock(&lock);
}

void jp_play_screen_destroy(JpPlayScreen *screen) {
    if (!screen) return;
    jp_play_screen_unbind(screen);
    free(screen->snapshot);
    free(screen->failure);
    for (unsigned int i = 0; i < screen->count; ++i) {
        free(screen->events[(screen->head + i) % EVENT_CAPACITY]);
    }
    free(screen);
}

void jp_play_screen_stop(JpPlayScreen *screen) {
    if (!screen) return;
    spin_lock(&lock);
    screen->stopping = 1;
    screen->input_count = 0;
    spin_unlock(&lock);
}

void jp_play_input_post(JpPlayScreen *screen, int32_t type, int32_t x, int32_t y, int32_t code) {
    if (!screen) return;
    spin_lock(&lock);
    if (!screen->stopping && screen->input_count < EVENT_CAPACITY) {
        unsigned int tail = (screen->input_head + screen->input_count++) % EVENT_CAPACITY;
        screen->input[tail] = (InputEvent){type, x, y, code};
    }
    spin_unlock(&lock);
}

static s32 poll_input(Runtime *runtime, JClass *clazz) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(runtime->jvm);
    int available = screen && screen->input_count > 0;
    InputEvent event = {0};
    if (available) {
        event = screen->input[screen->input_head];
        screen->input_head = (screen->input_head + 1) % EVENT_CAPACITY;
        --screen->input_count;
    }
    spin_unlock(&lock);

    Instance *array = available ? jarray_create_by_type_index(runtime, 4, DATATYPE_INT) : NULL;
    if (array) {
        s32 *data = (s32 *)jarray_body(array);
        data[0] = event.type;
        data[1] = event.x;
        data[2] = event.y;
        data[3] = event.code;
    }
    runtime->jnienv->push_ref(runtime->stack, array);
    return RUNTIME_STATUS_NORMAL;
}

static s32 is_stopping(Runtime *runtime, JClass *clazz) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(runtime->jvm);
    int stopped = !screen || screen->stopping;
    spin_unlock(&lock);
    runtime->jnienv->push_int(runtime->stack, stopped);
    return RUNTIME_STATUS_NORMAL;
}

static s32 present(Runtime *runtime, JClass *clazz) {
    JniEnv *env = runtime->jnienv;
    Instance *value = env->localvar_getRefer(runtime->localvar, 0);
    char *copy = NULL;
    if (value) {
        Utf8String *utf8 = utf8_create();
        env->jstring_2_utf8(value, utf8, runtime);
        copy = copy_string(utf8_cstr(utf8));
        utf8_destroy(utf8);
    }

    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(runtime->jvm);
    if (screen) {
        free(screen->snapshot);
        screen->snapshot = copy;
    } else {
        free(copy);
    }
    spin_unlock(&lock);
    return RUNTIME_STATUS_NORMAL;
}

static s32 poll(Runtime *runtime, JClass *clazz) {
    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(runtime->jvm);
    char *event = NULL;
    if (screen && screen->count > 0) {
        event = screen->events[screen->head];
        screen->head = (screen->head + 1) % EVENT_CAPACITY;
        --screen->count;
    }
    spin_unlock(&lock);
    JniEnv *env = runtime->jnienv;
    env->push_ref(runtime->stack, event ? env->jstring_create_cstr(event, runtime) : NULL);
    free(event);
    return RUNTIME_STATUS_NORMAL;
}

char *jp_play_screen_copy_failure(JpPlayScreen *screen) {
    if (!screen) return NULL;
    spin_lock(&lock);
    char *copy = screen->failure ? copy_string(screen->failure) : NULL;
    spin_unlock(&lock);
    return copy;
}

static s32 report_failure(Runtime *runtime, JClass *clazz) {
    JniEnv *env = runtime->jnienv;
    Instance *message = env->localvar_getRefer(runtime->localvar, 0);
    if (!message) return RUNTIME_STATUS_NORMAL;
    Utf8String *utf8 = utf8_create();
    env->jstring_2_utf8(message, utf8, runtime);
    char *copy = copy_string(utf8_cstr(utf8));
    utf8_destroy(utf8);

    spin_lock(&lock);
    JpPlayScreen *screen = find_screen(runtime->jvm);
    if (screen && !screen->failure) screen->failure = copy;
    else free(copy);
    spin_unlock(&lock);
    return RUNTIME_STATUS_NORMAL;
}

int jp_play_screen_register(MiniJVM *vm, JpPlayScreen *screen) {
    static java_native_method methods[] = {
        {"javax/microedition/shell/MIDletRunner", "reportFailure", "(Ljava/lang/String;)V", report_failure},
        {"javax/microedition/lcdui/PlayScreen", "present", "(Ljava/lang/String;)V", present},
        {"javax/microedition/lcdui/PlayScreen", "poll", "()Ljava/lang/String;", poll},
        {"javax/microedition/lcdui/NativeBridge", "pollInputEvent", "()[I", poll_input},
        {"javax/microedition/lcdui/NativeBridge", "isStopRequested", "()Z", is_stopping}
    };
    if (!vm || !screen) return 0;
    spin_lock(&lock);
    if (screen->vm || find_screen(vm)) {
        spin_unlock(&lock);
        return 0;
    }
    screen->vm = vm;
    screen->next = screens;
    screens = screen;
    spin_unlock(&lock);
    native_reg_lib(vm, methods, sizeof(methods) / sizeof(methods[0]));
    jp_runtime_security_register(vm);
    return 1;
}
