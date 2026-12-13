# Route both plain TCP and TLS through the same per-VM dialer.
set(tls_signature "sslc_connect(SSLC_Entry *entry, char *hostname, char *port)")
set(tls_with_vm "sslc_connect(SSLC_Entry *entry, char *hostname, char *port, void *vm)")
set(header "${vm}/utils/https/ssl_client.h")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${header}")
file(READ "${header}" tls_header)
string(REPLACE "${tls_signature}" "${tls_with_vm}" tls_header "${tls_header}")
file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/ssl_client.h" CONTENT "@tls_header@" @ONLY)
foreach(relative jvm/jni_io.c utils/https/ssl_client.c)
  set(original "${vm}/${relative}")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${original}")
  file(READ "${original}" code)
  get_filename_component(name "${relative}" NAME)
  string(REPLACE "#include \"ssl_client.h\"" "#include \"${CMAKE_CURRENT_BINARY_DIR}/ssl_client.h\"" code "${code}")
  if(name STREQUAL "jni_io.c")
    string(REPLACE "mbedtls_net_connect(ctx, jarray_body(host), jarray_body(port), proto)"
      "jp_mini_proxy_connect(runtime->jvm, ctx, jarray_body(host), jarray_body(port), proto)" code "${code}")
    string(REPLACE "sslc_connect((SSLC_Entry *) jarray_body(jbyte_arr), jarray_body(host_arr), jarray_body(port_arr))"
      "sslc_connect((SSLC_Entry *) jarray_body(jbyte_arr), jarray_body(host_arr), jarray_body(port_arr), runtime->jvm)" code "${code}")
  else()
    string(REPLACE "${tls_signature}" "${tls_with_vm}" code "${code}")
    string(REPLACE "if ((ret = mbedtls_net_connect(&entry->server_fd, hostname,"
      "if ((ret = jp_mini_proxy_connect(vm, &entry->server_fd, hostname," code "${code}")
  endif()
  file(CONFIGURE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${name}"
    CONTENT "#include \"NativeProxy.h\"\n@code@" @ONLY)
  list(REMOVE_ITEM sources "${original}")
  list(APPEND sources "${CMAKE_CURRENT_BINARY_DIR}/${name}")
endforeach()
