import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'proxy.dart';

/// Kết nối TCP dùng riêng cho chức năng kiểm tra proxy.
class _ProxyConnection {
  final _ProxyInput input = _ProxyInput(Uint8List(0));
  final _ProxyOutput output = _ProxyOutput();
  Socket? sock;

  bool connected = false, failed = false, closed = false;
  String? err;

  // ---- bộ đệm bắt tay proxy ----
  final BytesBuilder _hs = BytesBuilder();
  Completer<void>? _wait;
  bool _handshaking = true;

  void _onData(Uint8List d) {
    if (closed) return;
    if (_handshaking) {
      _hs.add(d);
      final w = _wait;
      if (w != null && !w.isCompleted) w.complete();
    } else {
      input.add(d);
    }
  }

  Future<Uint8List> _take(int n) async {
    while (_hs.length < n) {
      if (closed) throw StateError('Kết nối đã đóng');
      _wait = Completer<void>();
      await _wait!.future.timeout(const Duration(seconds: 20));
    }
    final all = _hs.takeBytes();
    if (all.length > n) _hs.add(all.sublist(n));
    return Uint8List.sublistView(all, 0, n);
  }

  Future<void> connect(String host, int port, LocalProxy? px) async {
    try {
      final s = await Socket.connect(px?.host ?? host, px?.port ?? port, timeout: const Duration(seconds: 20));
      if (closed) {
        s.destroy();
        return;
      }
      s.setOption(SocketOption.tcpNoDelay, true);
      sock = s;
      s.listen(_onData, onDone: () {
        close();
      }, onError: (e) {
        input.error = '$e';
        close();
      }, cancelOnError: true);
      if (px != null) {
        if (px.type == 'socks5') {
          final hasAuth = px.user.isNotEmpty;
          s.add(hasAuth ? [5, 2, 0, 2] : [5, 1, 0]);
          final r = await _take(2);
          if (r[1] == 2) {
            final u = utf8.encode(px.user), p = utf8.encode(px.pass);
            s.add([1, u.length, ...u, p.length, ...p]);
            final a = await _take(2);
            if (a[1] != 0) throw 'Proxy từ chối tài khoản';
          } else if (r[1] != 0) {
            throw 'Proxy không hỗ trợ xác thực';
          }
          final h = utf8.encode(host);
          s.add([5, 1, 0, 3, h.length, ...h, port >> 8, port & 255]);
          final hd = await _take(4);
          if (hd[1] != 0) throw 'Proxy không kết nối được (mã ${hd[1]})';
          if (hd[3] == 1) {
            await _take(6);
          } else if (hd[3] == 3) {
            final l = (await _take(1))[0];
            await _take(l + 2);
          } else {
            await _take(18);
          }
        } else {
          final auth = px.user.isEmpty ? '' : 'Proxy-Authorization: Basic ${base64Encode(utf8.encode('${px.user}:${px.pass}'))}\r\n';
          s.add(utf8.encode('CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n$auth\r\n'));
          final buf = <int>[];
          while (true) {
            buf.addAll(await _take(1));
            if (buf.length >= 4 && buf[buf.length - 1] == 10 && buf[buf.length - 2] == 13 && buf[buf.length - 3] == 10 && buf[buf.length - 4] == 13) break;
            if (buf.length > 8192) throw 'Phản hồi proxy không hợp lệ';
          }
          final line = String.fromCharCodes(buf).split('\r\n').first;
          if (!line.contains(' 200')) throw 'Proxy HTTP: $line';
        }
      }
      if (closed) return;
      _handshaking = false;
      final rest = _hs.takeBytes();
      if (rest.isNotEmpty) input.add(rest);
      connected = true;
      output.sink = (d) {
        if (!closed) s.add(d);
      };
    } catch (e) {
      failed = true;
      err = '$e';
      close();
    }
  }

  void close() {
    if (closed) return;
    closed = true;
    input.closed = true;
    if (!connected) {
      failed = true;
      err ??= 'Kết nối đã đóng';
    }
    final wait = _wait;
    if (wait != null && !wait.isCompleted) wait.complete();
    _hs.clear();
    output.sink = (_) {};
    try { sock?.destroy(); } catch (_) {}
    sock = null;
  }
}

/// Kiểm tra proxy thật: mở kết nối TCP tới api.ipify.org:80 qua proxy rồi đọc địa chỉ IP trả về.
Future<String> testProxy(LocalProxy px) async {
  final sw = Stopwatch()..start();
  final c = _ProxyConnection();
  await c.connect('api.ipify.org', 80, px);
  if (c.failed) return 'Lỗi: ${c.err}';
  c.output.sink?.call(utf8.encode('GET / HTTP/1.0\r\nHost: api.ipify.org\r\nConnection: close\r\n\r\n'));
  final end = DateTime.now().add(const Duration(seconds: 15));
  while (DateTime.now().isBefore(end) && !c.input.closed) {
    await Future.delayed(const Duration(milliseconds: 100));
  }
  final text = String.fromCharCodes(c.input.b.sublist(c.input.p));
  c.close();
  final i = text.indexOf('\r\n\r\n');
  final body = (i >= 0 ? text.substring(i + 4) : text).trim();
  if (!text.startsWith('HTTP/')) return 'Không nhận được phản hồi từ máy chủ kiểm tra';
  return 'Proxy hoạt động (${sw.elapsedMilliseconds} ms). IP ra ngoài: $body';
}

class _ProxyInput {
  Uint8List b;
  int p = 0;
  bool closed = false;
  String? error;
  _ProxyInput(this.b);
  void add(Uint8List data) {
    b = Uint8List.fromList([...b, ...data]);
  }
}

class _ProxyOutput {
  void Function(List<int>)? sink;
}
