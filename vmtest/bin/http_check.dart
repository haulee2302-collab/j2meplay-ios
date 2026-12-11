import 'dart:convert';
import 'dart:io';

import 'package:socks5_proxy/socks_server.dart';

import '../../lib/emu/net.dart';
import '../../lib/emu/proxy.dart';
import '../../lib/jvm/jar.dart';
import '../../lib/jvm/midp.dart';

void check(bool condition, String message) {
  if (!condition) throw StateError(message);
}

Future<void> main(List<String> args) async {
  final payload = utf8.encode('Máy chủ 1:localhost:1234');
  final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
  server.listen((request) async {
    final response = request.response;
    if (request.uri.path == '/redirect') {
      response.statusCode = 302;
      response.headers.set('location', '/fixed');
    } else if (request.headers.value('content-type') != 'text/plain') {
      response.statusCode = 400;
    } else {
      response.headers.contentType = ContentType.text;
      if (request.uri.path == '/fixed') response.contentLength = payload.length;
      response.add(payload.sublist(0, 5));
      await response.flush();
      response.add(payload.sublist(5));
    }
    await response.close();
  });
  final base = 'http://127.0.0.1:${server.port}';
  try {
    for (final path in ['/fixed', '/chunked', '/redirect']) {
      final conn = NetConn('$base$path')..isHttp = true;
      conn.reqHeaders['Content-Type'] = '//text plain';
      conn.reqHeaders['Connection'] = 'close';
      await conn.runHttp(null);
      check(!conn.failed, '${conn.err}');
      if (path == '/redirect') {
        check(conn.code == 302, 'Redirect status changed');
      } else {
        check(conn.code == 200, 'HTTP ${conn.code}');
        check(conn.length == payload.length, 'Invalid buffered length');
        check(utf8.decode(conn.input.b) == utf8.decode(payload), 'Body corrupted');
      }
      conn.close();
    }
    final proxy = SocksServer(authHandler: (user, pass) => user == 'test' && pass == 'test');
    var proxyConnections = 0;
    proxy.connections.listen((connection) async {
      proxyConnections++;
      await connection.forward();
    });
    await proxy.bind(InternetAddress.loopbackIPv4, 0);
    try {
      final conn = NetConn('$base/chunked')..isHttp = true;
      conn.reqHeaders['Content-Type'] = '//text plain';
      await conn.runHttp(LocalProxy('socks5', '127.0.0.1', proxy.proxies.keys.single, 'test', 'test'));
      check(!conn.failed && conn.code == 200, 'SOCKS5 HTTP failed: ${conn.err}');
      check(proxyConnections == 1, 'HTTP bypassed configured proxy');
      check(utf8.decode(conn.input.b) == utf8.decode(payload), 'SOCKS5 body corrupted');
      conn.close();
    } finally {
      await proxy.stop();
    }
    if (args.isNotEmpty) {
      final vm = createVm(onLog: print);
      vm.mainThread = vm.uiThread;
      final info = loadJar(vm, File(args.first).readAsBytesSync());
      final midp = Midp(vm, 240, 320, info.attrs)..install();
      final close = installNet(midp, null);
      final cls = vm.loadClass('game/GameMidlet');
      final method = vm.findMethod(cls, 'a(Ljava/lang/String;)Ljava/lang/String;')!;
      final scheduler = vm.runScheduler();
      try {
        for (final url in ['$base/fixed', '$base/chunked', ...args.skip(1)]) {
          final watch = Stopwatch()..start();
          final thread = vm.newThread(method, [vm.str(url)]);
          while (!thread.done && watch.elapsed.inSeconds < 45) {
            await Future<void>.delayed(const Duration(milliseconds: 5));
          }
          check(thread.done && thread.uncaught == null, 'KPAH HTTP thread failed');
          final result = vm.jstr(thread.retVal);
          if (url.startsWith(base)) {
            check(result == utf8.decode(payload), 'KPAH returned $result');
          } else {
            check(result != null && result.isNotEmpty, 'KPAH server list empty');
          }
          print('KPAH HTTP OK (${watch.elapsedMilliseconds} ms, ${result!.length} chars)');
        }
      } finally {
        close();
        midp.destroy();
        vm.stop();
        await scheduler;
      }
    }
    print('Legacy HTTP fixed length, chunked, redirect and SOCKS5 checks passed');
  } finally {
    await server.close(force: true);
  }
}
