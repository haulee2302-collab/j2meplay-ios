#include "PlayScreen.h"
#include "IosSession.h"
#include "jvm_util.h"

#include "spinlock.h"
#include <stdlib.h>
#include <string.h>

#define EVENT_CAPACITY 256

static spinlock_t lock = {0};
static char *screen;
static char *events[EVENT_CAPACITY];
static unsigned int head;
static unsigned int count;

static char *copy_string(const char *text) {
    size_t length = strlen(text) + 1;
    char *copy = malloc(length);
    return copy ? memcpy(copy, text, length) : NULL;
}

void jp_play_screen_free(char *text) {
    free(text);
}

char *jp_play_screen_copy(void) {
    spin_lock(&lock);
    char *copy = screen ? copy_string(screen) : NULL;
    spin_unlock(&lock);
    return copy;
}

int jp_play_screen_post(const char *event) {
    if (!event) return 0;
    char *copy = copy_string(event);
    if (!copy) return 0;
    spin_lock(&lock);
    if (count == EVENT_CAPACITY) {
        spin_unlock(&lock);
        free(copy);
        return 0;
    }
    events[(head + count++) % EVENT_CAPACITY] = copy;
    spin_unlock(&lock);
    return 1;
}

void jp_play_screen_reset(void) {
    spin_lock(&lock);
    free(screen);
    screen = NULL;
    while (count > 0) {
        free(events[head]);
        head = (head + 1) % EVENT_CAPACITY;
        --count;
    }
    spin_unlock(&lock);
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
    free(screen);
    screen = copy;
    spin_unlock(&lock);
    return RUNTIME_STATUS_NORMAL;
}

static s32 poll(Runtime *runtime, JClass *clazz) {
    spin_lock(&lock);
    char *event = NULL;
    if (count > 0) {
        event = events[head];
        head = (head + 1) % EVENT_CAPACITY;
        --count;
    }
    spin_unlock(&lock);
    JniEnv *env = runtime->jnienv;
    env->push_ref(runtime->stack, event ? env->jstring_create_cstr(event, runtime) : NULL);
    free(event);
    return RUNTIME_STATUS_NORMAL;
}

void jp_play_screen_register(MiniJVM *vm) {
    static java_native_method methods[] = {
        {"javax/microedition/lcdui/PlayScreen", "present", "(Ljava/lang/String;)V", present},
        {"javax/microedition/lcdui/PlayScreen", "poll", "()Ljava/lang/String;", poll}
    };
    native_reg_lib(vm, methods, sizeof(methods) / sizeof(methods[0]));
}
