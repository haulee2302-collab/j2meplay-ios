#ifdef __APPLE__
#ifndef _DARWIN_C_SOURCE
#define _DARWIN_C_SOURCE
#endif
#endif

#include "NativeProxy.h"
#include "mbedtls/base64.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef __APPLE__
#include <sys/socket.h>
#endif

static int send_bytes(mbedtls_net_context *socket, const unsigned char *bytes, size_t count) {
    while (count > 0) {
        int sent = mbedtls_net_send(socket, bytes, count);
        if (sent <= 0) return 0;
        bytes += sent;
        count -= (size_t)sent;
    }
    return 1;
}

static int read_bytes(mbedtls_net_context *socket, unsigned char *bytes, size_t count) {
    while (count > 0) {
        int received = mbedtls_net_recv_timeout(socket, bytes, count, 20000);
        if (received <= 0) return 0;
        bytes += received;
        count -= (size_t)received;
    }
    return 1;
}

static int socks_connect(mbedtls_net_context *socket, const JpProxy *proxy, const char *host, int port) {
    unsigned char packet[520], reply[260];
    size_t host_len = strlen(host);
    if (!host_len || host_len > 255) return 0;
    const unsigned char welcome[] = {5, proxy->user[0] ? 2 : 1, 0, 2};
    if (!send_bytes(socket, welcome, proxy->user[0] ? 4 : 3) ||
            !read_bytes(socket, reply, 2) || reply[0] != 5) return 0;
    if (reply[1] == 2 && proxy->user[0]) {
        size_t user = strlen(proxy->user), password = strlen(proxy->password);
        packet[0] = 1;
        packet[1] = (unsigned char)user;
        memcpy(packet + 2, proxy->user, user);
        packet[2 + user] = (unsigned char)password;
        memcpy(packet + 3 + user, proxy->password, password);
        if (!send_bytes(socket, packet, 3 + user + password) ||
                !read_bytes(socket, reply, 2) || reply[0] != 1 || reply[1] != 0) return 0;
    } else if (reply[1] != 0) {
        return 0;
    }

    const unsigned char prefix[] = {5, 1, 0, 3};
    memcpy(packet, prefix, sizeof prefix);
    packet[4] = (unsigned char)host_len;
    memcpy(packet + 5, host, host_len);
    packet[5 + host_len] = (unsigned char)(port >> 8);
    packet[6 + host_len] = (unsigned char)port;
    if (!send_bytes(socket, packet, 7 + host_len) || !read_bytes(socket, reply, 4) ||
            reply[0] != 5 || reply[1] != 0 || reply[2] != 0) return 0;

    switch (reply[3]) {
        case 1: return read_bytes(socket, reply, 6);
        case 4: return read_bytes(socket, reply, 18);
        case 3:
            if (!read_bytes(socket, reply, 1)) return 0;
            return read_bytes(socket, reply, (size_t)reply[0] + 2);
        default: return 0;
    }
}

static int http_connect(mbedtls_net_context *socket, const JpProxy *proxy, const char *host, int port) {
    char request[1536], authority[272], auth[768] = "";
    if (strlen(host) > 255 || strpbrk(host, "\r\n \t/")) return 0;
    const char *format = strchr(host, ':') && host[0] != '[' ? "[%s]:%d" : "%s:%d";
    int size = snprintf(authority, sizeof authority, format, host, port);
    if (size < 0 || (size_t)size >= sizeof authority) return 0;
    if (proxy->user[0]) {
        unsigned char credentials[512], encoded[692];
        size_t encoded_size;
        int count = snprintf((char *)credentials, sizeof credentials, "%s:%s", proxy->user, proxy->password);
        if (count < 0 || (size_t)count >= sizeof credentials ||
            mbedtls_base64_encode(encoded, sizeof encoded, &encoded_size, credentials, (size_t)count) != 0) return 0;
        snprintf(auth, sizeof auth, "Proxy-Authorization: Basic %s\r\n", (const char *)encoded);
    }
    size = snprintf(request, sizeof request, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n%s\r\n",
                    authority, authority, auth);
    if (size < 0 || (size_t)size >= sizeof request ||
        !send_bytes(socket, (const unsigned char *)request, (size_t)size)) return 0;

    unsigned char line[256] = {0};
    size_t line_size = 0;
    unsigned int terminator = 0;
    int first = 1;
    for (int i = 0; i < 8192; i++) {
        unsigned char ch;
        if (!read_bytes(socket, &ch, 1)) return 0;
        if (first) {
            if (line_size >= sizeof line - 1) return 0;
            line[line_size++] = ch;
            if (ch == '\n') {
                int status;
                if (sscanf((const char *)line, "HTTP/%*u.%*u %d", &status) != 1 || status != 200) return 0;
                first = 0;
            }
        }
        terminator = (terminator << 8) | ch;
        if (terminator == 0x0d0a0d0a) return !first;
    }
    return 0;
}

int jp_mini_proxy_connect(void *vm, mbedtls_net_context *socket,
                          const char *host, const char *port, int protocol) {
    JpProxy proxy;
    int proxied = jp_play_screen_proxy_for_vm(vm, &proxy);
    if (proxied && protocol != MBEDTLS_NET_PROTO_TCP) return MBEDTLS_ERR_NET_CONNECT_FAILED;
    char *end;
    long target_port = strtol(port, &end, 10);
    if (end == port || *end || target_port < 1 || target_port > 65535) return MBEDTLS_ERR_NET_CONNECT_FAILED;

    int result = mbedtls_net_connect(socket, proxied ? proxy.host : host, proxied ? proxy.port : port, protocol);
    if (result != 0) return result;
#ifdef SO_NOSIGPIPE
    int no_sigpipe = 1;
    (void)setsockopt(socket->fd, SOL_SOCKET, SO_NOSIGPIPE, &no_sigpipe, sizeof no_sigpipe);
#endif
    if (!proxied) return 0;
    int ok = proxy.kind == 1 ? socks_connect(socket, &proxy, host, (int)target_port)
                             : http_connect(socket, &proxy, host, (int)target_port);
    if (ok) return 0;
    mbedtls_net_free(socket);
    return MBEDTLS_ERR_NET_CONNECT_FAILED;
}
