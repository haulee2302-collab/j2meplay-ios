#ifndef J2MEPLAY_NATIVE_PROXY_H
#define J2MEPLAY_NATIVE_PROXY_H

#include "PlayScreen.h"
#include "mbedtls/net_sockets.h"

int jp_mini_proxy_connect(void *vm, mbedtls_net_context *socket,
                          const char *host, const char *port, int protocol);
#endif
