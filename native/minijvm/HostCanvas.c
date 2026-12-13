#include "jvm.h"

static s32 create_context(Runtime *runtime, JClass *clazz) {
    runtime->jnienv->push_long(runtime->stack, 1);
    return RUNTIME_STATUS_NORMAL;
}

static s32 font_metric(Runtime *runtime, JClass *clazz) {
    runtime->jnienv->push_int(runtime->stack, 12);
    return RUNTIME_STATUS_NORMAL;
}

static s32 ignore(Runtime *runtime, JClass *clazz) {
    return RUNTIME_STATUS_NORMAL;
}

void jp_host_canvas_register(MiniJVM *vm) {
    static java_native_method methods[] = {
        {"javax/microedition/lcdui/NativeBridge", "createContext", "(II)J", create_context},
        {"javax/microedition/lcdui/NativeBridge", "setFont", "(JIII)V", ignore},
        {"javax/microedition/lcdui/NativeBridge", "getFontHeight", "(J)I", font_metric},
        {"javax/microedition/lcdui/NativeBridge", "getFontAscent", "(J)I", font_metric},
        {"javax/microedition/lcdui/NativeBridge", "setClip", "(JIIII)V", ignore},
        {"javax/microedition/lcdui/NativeBridge", "setColor", "(JI)V", ignore},
        {"javax/microedition/lcdui/NativeBridge", "setStrokeStyle", "(JI)V", ignore},
        {"javax/microedition/lcdui/NativeBridge", "flushToScreen", "(J)V", ignore},
    };
    native_reg_lib(vm, methods, sizeof methods / sizeof methods[0]);
}
