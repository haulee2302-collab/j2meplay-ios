# Adapt the pinned runtime in the build directory, preserving upstream notices.
function(j2meplay_runtime_compatibility runtime_sources runtime_root)
  set(generated "${CMAKE_CURRENT_BINARY_DIR}/compat")
  set(pattern "${runtime_root}/java/java/util/regex/Pattern.java")
  set(locale "${runtime_root}/java/java/util/Locale.java")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${pattern}" "${locale}")
  file(READ "${pattern}" pattern_source)
  set(signature "    public String[] split(CharSequence inputcs, int limit) {")
  string(FIND "${pattern_source}" "${signature}" start)
  string(FIND "${pattern_source}" "    protected void compileImpl" end)
  if(start LESS 0 OR end LESS_EQUAL start)
    message(FATAL_ERROR "Unsupported miniJVM Pattern source")
  endif()
  string(SUBSTRING "${pattern_source}" 0 ${start} before)
  string(SUBSTRING "${pattern_source}" ${end} -1 after)
  file(CONFIGURE OUTPUT "${generated}/Pattern.java" CONTENT [=[
@before@    public String[] split(CharSequence input, int limit) {
        Matcher matcher = matcher(input);
        List<String> result = new ArrayList<>();
        int offset = 0;
        while ((limit <= 0 || result.size() < limit - 1) && matcher.find()) {
            if (matcher.start() == 0 && matcher.end() == 0) {
                continue;
            }
            result.add(input.subSequence(offset, matcher.start()).toString());
            offset = matcher.end();
        }
        if (result.isEmpty()) {
            return new String[] {input.toString()};
        }
        result.add(input.subSequence(offset, input.length()).toString());
        if (limit == 0) {
            while (!result.isEmpty() && result.get(result.size() - 1).isEmpty()) {
                result.remove(result.size() - 1);
            }
        }
        return result.toArray(new String[result.size()]);
    }

@after@
]=] @ONLY)
  file(READ "${locale}" locale_source)
  set(field [=[public static final Locale ENGLISH = new Locale("en", "");]=])
  string(FIND "${locale_source}" "${field}" english)
  if(english LESS 0)
    message(FATAL_ERROR "Unsupported miniJVM Locale source")
  endif()
  string(REPLACE "${field}" "${field}\n  public static final Locale US = new Locale(\"en\", \"US\");" locale_source "${locale_source}")
  file(CONFIGURE OUTPUT "${generated}/Locale.java" CONTENT "@locale_source@" @ONLY)
  set(sources "${${runtime_sources}}")
  list(REMOVE_ITEM sources "${pattern}" "${locale}")
  list(APPEND sources "${generated}/Pattern.java" "${generated}/Locale.java")
  set(${runtime_sources} "${sources}" PARENT_SCOPE)
endfunction()
