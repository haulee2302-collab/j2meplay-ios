cmake_minimum_required(VERSION 3.24)
project(j2meplay_minijvm LANGUAGES C)

include(FetchContent)
FetchContent_Declare(minijvm
  URL https://codeload.github.com/digitalgust/miniJVM/zip/31833808907c52860dd9d6ce65e6e73f791940c4
  URL_HASH SHA256=5e9e50d71d1d2515dc075faf6da848ff6dd3c2dae742a82bfd0510eee2499a9f
  DOWNLOAD_EXTRACT_TIMESTAMP FALSE
  SOURCE_SUBDIR unused
)
FetchContent_MakeAvailable(minijvm)

set(vm "${minijvm_SOURCE_DIR}/minijvm/c")
file(GLOB sources CONFIGURE_DEPENDS
  "${vm}/jvm/*.c" "${vm}/utils/*.c"
  "${vm}/utils/https/*.c" "${vm}/utils/https/mbedtls/library/*.c"
)
set(vm_init "${vm}/jvm/jvm.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${vm_init}")
file(READ "${vm_init}" vm_init_source)
if(CMAKE_SYSTEM_NAME STREQUAL "iOS")
  string(REPLACE "    os_setup_crash_handler();" "" vm_init_source "${vm_init_source}")
  string(REGEX REPLACE "    signal\\(SIG(ABRT|FPE|SEGV|TERM|PIPE),[^\n]*\n" "" vm_init_source "${vm_init_source}")
endif()
# The bootstrap Thread is invisible to the collector until jthread_init adds
# its runtime to the thread list. Keep the initial collector idle until then.
set(gc_start "    //启动垃圾回收\n    gc_resume(jvm->collector);")
set(thread_ready "    runtime->thrd_info->thread_status = THREAD_STATUS_RUNNING;\n}")
string(FIND "${vm_init_source}" "${gc_start}" gc_start_offset)
string(FIND "${vm_init_source}" "${thread_ready}" thread_ready_offset)
if(gc_start_offset LESS 0 OR thread_ready_offset LESS 0)
  message(FATAL_ERROR "Unsupported miniJVM thread bootstrap")
endif()
string(REPLACE "${gc_start}" "" vm_init_source "${vm_init_source}")
string(REPLACE "${thread_ready}" [=[    runtime->thrd_info->thread_status = THREAD_STATUS_RUNNING;
    if (runtime->jvm->collector->_garbage_thread_status == GARBAGE_THREAD_PAUSE) {
        gc_resume(runtime->jvm->collector);
    }
}]=] vm_init_source "${vm_init_source}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/EmbeddedJvm.c" CONTENT "@vm_init_source@" @ONLY)
list(REMOVE_ITEM sources "${vm_init}")
list(APPEND sources "${CMAKE_CURRENT_BINARY_DIR}/EmbeddedJvm.c")
# Use the same interpreter on the test host and on iOS.
file(READ "${vm}/jvm/jit.h" jit_header)
string(REPLACE "#define JIT_ENABLE 01" "#define JIT_ENABLE 0" jit_header "${jit_header}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/jit.h" CONTENT "@jit_header@" @ONLY)
foreach(path jvm/jit jvm/class_load jvm/interpreter jvm/garbage utils/utf8_string)
  get_filename_component(module "${path}" NAME)
  set(original "${vm}/${path}.c")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${original}")
  file(READ "${original}" java_core)
  if(module STREQUAL "utf8_string")
    # Java Strings may contain U+0000. Decode the entire byte span.
    set(decoder [=[    while (*pInput) {
        //*Unic = 0x0; // 把 *Unic 初始化为全零
        s32 utfbytes = enc_get_utf8_size(pInput);
        if (utfbytes < 1) {]=])
    string(FIND "${java_core}" "${decoder}" decoder_offset)
    if(decoder_offset LESS 0)
      message(FATAL_ERROR "Unsupported miniJVM UTF-8 decoder")
    endif()
    string(REPLACE "${decoder}" [=[    const c8 *end = pInput + ustr->length;
    while (pInput < end) {
        s32 utfbytes = enc_get_utf8_size(pInput);
        if (utfbytes < 1 || utfbytes > end - pInput) {]=] java_core "${java_core}")
  elseif(module STREQUAL "garbage")
    # Immix already checks its own VM heap below. Aggregate native allocations
    # from other running games should not make every Immix collector run.
    string(REPLACE "s32 overload = pri_alloc_should_gc();"
      "s32 overload = !collector->immix_heap && pri_alloc_should_gc();"
      java_core "${java_core}")
    string(APPEND java_core [=[

void jp_vm_request_collection(MiniJVM *jvm) {
    _gc_request_collection_async(jvm, IMMIX_GC_EXPLICIT, 0);
}
]=])
  endif()
  file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${module}.c" CONTENT "@java_core@" @ONLY)
  list(REMOVE_ITEM sources "${original}")
  list(APPEND sources "${CMAKE_CURRENT_BINARY_DIR}/${module}.c")
endforeach()
include(EmbeddedNetwork.cmake)
add_library(j2meplay_minijvm STATIC
  FrameSink.c PlayScreen.c NativeProxy.c RuntimeSecurity.c ${sources} "${vm}/utils/mimalloc/src/static.c"
)
set_target_properties(j2meplay_minijvm PROPERTIES C_STANDARD 99 C_STANDARD_REQUIRED YES)
target_include_directories(j2meplay_minijvm PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}" "${vm}/jvm" "${vm}/utils"
  PRIVATE "${vm}/utils/sljit" "${vm}/utils/https"
    "${vm}/utils/https/mbedtls/include" "${vm}/utils/mimalloc/include"
)
if(MSVC)
  target_compile_options(j2meplay_minijvm PRIVATE /utf-8)
endif()
if(WIN32)
  target_link_libraries(j2meplay_minijvm PUBLIC ws2_32)
else()
  find_package(Threads REQUIRED)
  target_link_libraries(j2meplay_minijvm PUBLIC Threads::Threads m ${CMAKE_DL_LIBS})
endif()

option(J2MEPLAY_MINIJVM_HOST_CHECK "Build and run a Java JAR on the desktop host" OFF)
if(J2MEPLAY_MINIJVM_HOST_CHECK OR CMAKE_SYSTEM_NAME STREQUAL "iOS")
  FetchContent_Declare(jarbox_midp
    URL https://codeload.github.com/ccbkv/J2MEEmulator-iOS/zip/8afc8d808ca22160139333d1d58138c7dca91169
    URL_HASH SHA256=cddfd91c2c673d224f779b8ab1ac2a81c396e1c14fc5650eab1be1071db25917
    DOWNLOAD_EXTRACT_TIMESTAMP FALSE
    SOURCE_SUBDIR unused
  )
  FetchContent_MakeAvailable(jarbox_midp)
endif()
if(CMAKE_SYSTEM_NAME STREQUAL "iOS")
  include(IosRenderer.cmake)
  target_include_directories(j2meplay_minijvm_renderer PRIVATE "${vm}/utils/https/mbedtls/include")
endif()
if(J2MEPLAY_MINIJVM_HOST_CHECK)
  find_package(Java 9 REQUIRED COMPONENTS Development)
  enable_testing()
  add_executable(j2meplay_frame_sink_check FrameSinkCheck.c)
  target_link_libraries(j2meplay_frame_sink_check PRIVATE j2meplay_minijvm)
  add_test(NAME miniJVM.frame_sink COMMAND j2meplay_frame_sink_check)
  set(runtime "${minijvm_SOURCE_DIR}/minijvm/java/src/main")
  file(GLOB_RECURSE runtime_java CONFIGURE_DEPENDS "${runtime}/java/*.java")
  file(GLOB_RECURSE runtime_resources CONFIGURE_DEPENDS "${runtime}/resource/*")
  include(RuntimeCompatibility.cmake)
  j2meplay_runtime_compatibility(runtime_java "${runtime}")
  include(LegacyLibrary.cmake)
  j2meplay_legacy_library(runtime_java "${runtime}")
  file(GLOB_RECURSE runtime_security CONFIGURE_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/runtime/*.java")
  list(APPEND runtime_java ${runtime_security})
  set(javac_args "${CMAKE_CURRENT_BINARY_DIR}/runtime-sources.txt")
  string(REPLACE ";" "\"\n\"" runtime_java_quoted "${runtime_java}")
  file(GENERATE OUTPUT "${javac_args}" CONTENT "\"${runtime_java_quoted}\"\n")
  set(runtime_jar "${CMAKE_CURRENT_BINARY_DIR}/minijvm_rt.jar")
  set(check_jar "${CMAKE_CURRENT_BINARY_DIR}/host-check.jar")
  add_custom_command(OUTPUT "${runtime_jar}" "${check_jar}"
    COMMAND "${CMAKE_COMMAND}" -E make_directory runtime-classes check-classes
    COMMAND "${Java_JAVAC_EXECUTABLE}" --release 8 -encoding UTF-8 -d runtime-classes "@${javac_args}"
    COMMAND "${CMAKE_COMMAND}" -E copy_directory "${runtime}/resource" runtime-classes
    COMMAND "${Java_JAR_EXECUTABLE}" cf "${runtime_jar}" -C runtime-classes .
    COMMAND "${Java_JAVAC_EXECUTABLE}" --release 8 -d check-classes "${CMAKE_CURRENT_SOURCE_DIR}/HostCheck.java"
    COMMAND "${Java_JAR_EXECUTABLE}" cf "${check_jar}" -C check-classes .
    DEPENDS ${runtime_java} ${runtime_resources} HostCheck.java
    VERBATIM
  )
  add_custom_target(j2meplay_minijvm_jars DEPENDS "${runtime_jar}" "${check_jar}")
  file(READ "${vm}/main.c" launcher)
  string(REPLACE "ret = call_main(jvm, main_name, java_para);" [=[
            JpPlayScreen *play_screen = jp_play_screen_create();
            jp_play_screen_register(jvm, play_screen);
            int check = !strcmp(main_name, "javax.microedition.lcdui.PlayScreenCheck");
            if (check) {
                jp_host_canvas_register(jvm);
                jp_play_screen_post(play_screen, "1\ntext\n0\nMật khẩu\nDòng 2");
                jp_play_screen_post(play_screen, "2\ntext\n0\nemail");
                jp_play_screen_post(play_screen, "3\nselect\n1\n1");
                jp_play_screen_post(play_screen, "3\ncommand\n0\n");
            }
            ret = call_main(jvm, main_name, java_para);
            char *failure = jp_play_screen_copy_failure(play_screen);
            if (failure) {
                fprintf(stderr, "MIDlet failure: %s\n", failure);
                jp_play_screen_free(failure);
                ret = 1;
            }
            if (check) {
                char *screen = jp_play_screen_copy(play_screen);
                if (!screen || !strstr(screen, "MIDP input verified")) ret = 1;
                jp_play_screen_free(screen);
            }
            jp_play_screen_destroy(play_screen);]=] launcher "${launcher}")
  file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/HostLauncher.c"
       CONTENT "#include \"PlayScreen.h\"\n#include \"IosSession.h\"\nvoid jp_host_canvas_register(MiniJVM *vm);\n@launcher@" @ONLY)
  add_executable(j2meplay_minijvm_host "${CMAKE_CURRENT_BINARY_DIR}/HostLauncher.c" HostCanvas.c)
  target_include_directories(j2meplay_minijvm_host PRIVATE "${vm}")
  if(MSVC)
    target_compile_options(j2meplay_minijvm_host PRIVATE /utf-8)
  endif()
  target_link_libraries(j2meplay_minijvm_host PRIVATE j2meplay_minijvm)
  add_test(NAME miniJVM.jar COMMAND j2meplay_minijvm_host
    -bootclasspath "${runtime_jar}" -cp "${check_jar}" HostCheck)
  set_tests_properties(miniJVM.jar PROPERTIES TIMEOUT 30 PASS_REGULAR_EXPRESSION "J2ME Play miniJVM OK")
  file(GLOB_RECURSE midp_java CONFIGURE_DEPENDS "${jarbox_midp_SOURCE_DIR}/j2me_api/src/*.java")
  include(MidpCompatibility.cmake)
  j2meplay_midp_compatibility(midp_java "${jarbox_midp_SOURCE_DIR}/j2me_api/src")
  string(REPLACE ";" "\"\n\"" midp_java_quoted "${midp_java}")
  set(midp_args "${CMAKE_CURRENT_BINARY_DIR}/midp-sources.txt")
  file(GENERATE OUTPUT "${midp_args}" CONTENT "\"${midp_java_quoted}\"\n")
  set(midp_jar "${CMAKE_CURRENT_BINARY_DIR}/j2me_api.jar")
  set(midlet_jar "${CMAKE_CURRENT_BINARY_DIR}/lifecycle-check.jar")
  add_custom_command(OUTPUT "${midp_jar}" "${midlet_jar}"
    COMMAND "${CMAKE_COMMAND}" -E make_directory midp-classes midlet-classes
    COMMAND "${Java_JAVAC_EXECUTABLE}" --release 8 -encoding UTF-8 -cp "${runtime_jar}" -d midp-classes "@${midp_args}"
    COMMAND "${Java_JAR_EXECUTABLE}" cf "${midp_jar}" -C midp-classes .
    COMMAND "${Java_JAVAC_EXECUTABLE}" --release 8 -encoding UTF-8 -cp "${midp_jar}" -d midlet-classes "${CMAKE_CURRENT_SOURCE_DIR}/LifecycleCheck.java" "${CMAKE_CURRENT_SOURCE_DIR}/PlayScreenCheck.java" "${CMAKE_CURRENT_SOURCE_DIR}/VmIsolationCheck.java"
    COMMAND "${Java_JAR_EXECUTABLE}" cfm "${midlet_jar}" "${CMAKE_CURRENT_SOURCE_DIR}/LifecycleCheck.mf" -C midlet-classes .
    DEPENDS "${runtime_jar}" ${midp_java} LifecycleCheck.java LifecycleCheck.mf PlayScreenCheck.java VmIsolationCheck.java
    VERBATIM
  )
  add_custom_target(j2meplay_minijvm_midp DEPENDS "${midp_jar}" "${midlet_jar}")
  add_dependencies(j2meplay_minijvm_midp j2meplay_minijvm_jars)
  add_dependencies(j2meplay_minijvm_host j2meplay_minijvm_midp)
  if(WIN32)
    set(classpath_separator ";")
  else()
    set(classpath_separator ":")
  endif()
  add_test(NAME miniJVM.midlet COMMAND j2meplay_minijvm_host
    -bootclasspath "${runtime_jar}" -cp "${midp_jar}${classpath_separator}${midlet_jar}"
    javax.microedition.shell.MIDletRunner "${midlet_jar}")
  add_test(NAME miniJVM.midlet_failure COMMAND j2meplay_minijvm_host
    -bootclasspath "${runtime_jar}" -cp "${midp_jar}${classpath_separator}${midlet_jar}"
    javax.microedition.shell.MIDletRunner "${midlet_jar}" LifecycleCheck$Broken)
  set_tests_properties(miniJVM.midlet_failure PROPERTIES TIMEOUT 30
    PASS_REGULAR_EXPRESSION "MIDlet failure: java.lang.NoSuchMethodError: missing game API")
  set_tests_properties(miniJVM.midlet PROPERTIES TIMEOUT 30
    PASS_REGULAR_EXPRESSION "MIDlet lifecycle complete")
  add_test(NAME miniJVM.lcdui COMMAND j2meplay_minijvm_host
    -bootclasspath "${runtime_jar}" -cp "${midp_jar}${classpath_separator}${midlet_jar}"
    javax.microedition.lcdui.PlayScreenCheck)
  set_tests_properties(miniJVM.lcdui PROPERTIES TIMEOUT 30)
  add_executable(j2meplay_minijvm_multi_check HostMultiVm.c)
  target_link_libraries(j2meplay_minijvm_multi_check PRIVATE j2meplay_minijvm)
  add_dependencies(j2meplay_minijvm_multi_check j2meplay_minijvm_midp)
  add_test(NAME miniJVM.multiple_vms COMMAND j2meplay_minijvm_multi_check
    "${runtime_jar}" "${midp_jar}${classpath_separator}${midlet_jar}")
  set_tests_properties(miniJVM.multiple_vms PROPERTIES TIMEOUT 30)
endif()
