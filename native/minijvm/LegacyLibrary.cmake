# Java compatibility methods referenced by local MIDlet builds.
function(j2meplay_legacy_library runtime_sources runtime_root)
  set(sources "${${runtime_sources}}")
  foreach(relative java/lang/System java/lang/String java/io/FileOutputStream
      java/io/ByteArrayOutputStream java/net/InetAddress)
    set(path "${runtime_root}/java/${relative}.java")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${path}")
    file(READ "${path}" java)
    if(relative STREQUAL "java/lang/System")
      set(marker "    public static native long nanoTime();")
      set(addition [=[    public static String getenv(String name) {
        if (name == null) throw new NullPointerException("name");
        // MIDlets use their own app properties. Host environment variables
        // are outside the emulated device.
        return null;
    }]=])
    elseif(relative STREQUAL "java/lang/String")
      set(marker "    public static String format(String fmt, Object... args) {")
      set(addition [=[    public static String format(java.util.Locale locale, String format, Object... args) {
        java.util.Formatter formatter = new java.util.Formatter(locale);
        try {
            return formatter.format(locale, format, args).toString();
        } finally {
            formatter.close();
        }
    }]=])
    elseif(relative STREQUAL "java/io/FileOutputStream")
      set(marker "    public FileOutputStream(File file) throws IOException {")
      set(addition [=[    public FileOutputStream(File file, boolean append) throws IOException {
        this(file.getPath(), append);
    }]=])
    elseif(relative STREQUAL "java/io/ByteArrayOutputStream")
      set(marker "    public String toString() {")
      set(addition [=[    public String toString(String charsetName) throws UnsupportedEncodingException {
        return new String(buf, 0, count, charsetName);
    }]=])
    elseif(relative STREQUAL "java/net/InetAddress")
      set(marker "    public static InetAddress getByName(String name) throws UnknownHostException {")
      set(addition [=[    public static InetAddress getLocalHost() throws UnknownHostException {
        return getByName("127.0.0.1");
    }]=])
    endif()

    string(FIND "${java}" "${marker}" index)
    if(index LESS 0)
      message(FATAL_ERROR "Unsupported miniJVM source ${relative}")
    endif()
    string(REPLACE "${marker}" "${addition}\n\n${marker}" java "${java}")
    get_filename_component(name "${relative}" NAME)
    set(output "${CMAKE_CURRENT_BINARY_DIR}/compat/${name}.java")
    file(CONFIGURE OUTPUT "${output}" CONTENT "@java@" @ONLY)
    list(REMOVE_ITEM sources "${path}")
    list(APPEND sources "${output}")
  endforeach()
  list(APPEND sources "${CMAKE_CURRENT_SOURCE_DIR}/Base64.java")
  set(${runtime_sources} "${sources}" PARENT_SCOPE)
endfunction()
