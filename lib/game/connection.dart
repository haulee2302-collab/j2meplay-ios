import 'dart:async';
import 'dart:collection';
import 'dart:convert';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'package:web_socket_channel/io.dart';

import '../api.dart';
import '../emu/pip.dart';
import 'jpc.dart';
import 'metal.dart';

/// Thông tin truy cập máy chủ J2ME của phiên (dùng cho chọn / tải JAR).
class Access {
  final String origin, sessionId, ticket, viewKey;
  Access(this.origin, this.sessionId, this.ticket, this.viewKey);
}

class _Frame {
  final IOWebSocketChannel ws;
  final Uint8List data;
  final int seq;
  final int arrivedAt;
  final bool discard;
  _Frame(this.ws, this.data, this.seq, this.arrivedAt, {this.discard = false});
}

int _now() => DateTime.now().millisecondsSinceEpoch;

/// Một phiên xem màn hình J2ME (bản Dart của GameConnection.kt):
/// vé VIEW (web) → thông tin xem (máy chủ J2ME) → websocket JPC1 → giải nén → hàng đợi → vẽ → ack.
/// Nơi nhận phím / chữ: một phiên (GameConnection) hoặc nhiều phiên cùng lúc (trang Xem tất cả).
abstract class KeyTarget {
  bool key(String key, String phase);
  bool sendInputNow(Map<String, dynamic> payload);
}

class MultiKeyTarget implements KeyTarget {
  final List<KeyTarget> Function() targets;
  MultiKeyTarget(this.targets);
  final Map<String, List<KeyTarget>> _heldTargets = {};
  @override
  bool key(String key, String phase) {
    var sent = false;
    final recipients = phase == 'down'
        ? _heldTargets.putIfAbsent(key, () => List.of(targets()))
        : phase == 'up'
            ? _heldTargets.remove(key) ?? <KeyTarget>[]
            : _heldTargets[key] ?? targets();
    for (final target in recipients) {
      if (target.key(key, phase)) sent = true;
    }
    return sent;
  }

  @override
  bool sendInputNow(Map<String, dynamic> payload) {
    var sent = false;
    for (final target in targets()) {
      if (target.sendInputNow(Map<String, dynamic>.from(payload))) sent = true;
    }
    return sent;
  }
}

class GameConnection extends ChangeNotifier implements KeyTarget {
  final String rentalId;
  GameConnection(this.rentalId);

  // ---- trạng thái cho giao diện ----
  String statusText = 'Xin chờ';
  bool statusError = false;
  bool loading = true;
  bool ready = false; // máy chủ cho phép gửi thao tác
  bool noGame = false;
  bool jarBlocked = false;
  bool firstFrame = false;
  int frameW = 0, frameH = 0;
  Map<String, dynamic>? runtime;
  final frameImage = ValueNotifier<ui.Image?>(null);
  int? get textureId => _metalReady ? _metal?.id : null;
  bool get hasFrame => textureId != null || frameImage.value != null;
  bool get hasLiveFrame => firstFrame && hasFrame;

  Future<void> sendPipFrame(String target) async {
    if (_stopped || !hasLiveFrame || !Pip.wants(target) || !Pip.canSend) return;
    final epoch = _renderEpoch;
    final metal = _metalReady ? _metal : null;
    if (metal != null) {
      final frame = await metal.pipFrame();
      if (frame != null && !_stopped && epoch == _renderEpoch && identical(metal, _metal)) {
        await Pip.send(target, frame.pixels, frame.width, frame.height, bgra: true);
      }
      return;
    }
    final image = frameImage.value?.clone();
    if (image == null) return;
    try {
      final data = await image.toByteData(format: ui.ImageByteFormat.rawStraightRgba);
      if (data != null && !_stopped && epoch == _renderEpoch) {
        await Pip.send(target, data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes),
            image.width, image.height);
      }
    } finally {
      image.dispose();
    }
  }
  Access? access;

  final Api _api = Api.instance;
  JpcRenderer _renderer = JpcRenderer();
  JpcMetal? _metal;
  bool _metalReady = false, _metalDisabled = false;
  final Stopwatch _presentClock = Stopwatch()..start();
  int _lastMetalPresent = -1000;
  static const _profile = bool.fromEnvironment('JPC_PROFILE');
  final Stopwatch? _profileClock = _profile ? (Stopwatch()..start()) : null;
  int _received = 0, _rendered = 0, _presented = 0, _skipped = 0;
  int _inflateUs = 0, _renderUs = 0, _queuePeak = 0, _bytesPeak = 0, _notifications = 0;

  void _reportProfile() {
    final clock = _profileClock;
    if (clock == null || clock.elapsedMilliseconds < 5000) return;
    final seconds = clock.elapsedMicroseconds / 1000000;
    String fps(int count) => (count / seconds).toStringAsFixed(1);
    String ms(int us, int count) => (count == 0 ? 0.0 : us / count / 1000).toStringAsFixed(2);
    debugPrint('JPC1 viewer=$hashCode backend=${_metal != null ? 'metal' : 'dart'} '
        'receive=${fps(_received)} render=${fps(_rendered)} present=${fps(_presented)} fps '
        'inflate=${ms(_inflateUs, _received)}ms render=${ms(_renderUs, _rendered)}ms '
        'skipped=$_skipped queuePeak=$_queuePeak bytesPeak=$_bytesPeak notifications=$_notifications');
    clock.reset();
    _received = _rendered = _presented = _skipped = 0;
    _inflateUs = _renderUs = _queuePeak = _bytesPeak = _notifications = 0;
  }

  int _gen = 0;
  IOWebSocketChannel? _socket;
  JpcStreamInflater? _inflater;
  StreamSubscription? _sub;
  bool _stopped = false;
  bool _paused = false;
  bool _needKeyFrame = true;
  bool _keyFrameRequested = false;
  int _attempt = 0;
  Timer? _retry;
  Timer? _startupTimer;
  final ListQueue<_Frame> _queue = ListQueue();
  static const _queueByteLimit = 8 * 1024 * 1024;
  int _queueBytes = 0, _renderEpoch = 0;
  bool _draining = false;
  bool _rendering = false;
  final Map<String, Completer<Map<String, dynamic>?>> _pending = {};
  int _reqSeq = 0;
  final _rnd = math.Random.secure();

  void _notify() {
    if (!_stopped) {
      if (_profile) _notifications++;
      notifyListeners();
    }
  }

  void _status(String text, {bool error = false, bool? isLoading}) {
    statusText = text;
    statusError = error;
    loading = isLoading ?? !error;
    if (error && RegExp('JAR ghép', caseSensitive: false).hasMatch(text)) jarBlocked = true;
    _notify();
  }

  void _setReady(bool v) {
    if (ready == v) return;
    ready = v;
    _notify();
  }

  // ---------------- vòng đời ----------------
  void start() {
    _stopped = false;
    _paused = false;
    _connect();
  }

  @override
  void dispose() {
    _stopped = true;
    _gen++;
    _retry?.cancel();
    _closeSocket();
    for (final c in _pending.values) {
      if (!c.isCompleted) c.complete(null);
    }
    _pending.clear();
    _renderer.close();
    _releaseMetal();
    frameImage.value?.dispose();
    frameImage.dispose();
    super.dispose();
  }

  void pause() {
    if (_stopped || _paused) return;
    _paused = true;
    _gen++;
    _retry?.cancel();
    _closeSocket();
    _releaseMetal();
    _renderer.close();
    _renderer = JpcRenderer();
    _replaceImage(null);
    firstFrame = false;
    _notify();
  }

  void _releaseMetal() {
    final metal = _metal;
    _metal = null;
    _metalReady = false;
    if (metal != null) unawaited(metal.close());
  }

  void _markFirstFrame() {
    if (firstFrame) return;
    firstFrame = true;
    _startupTimer?.cancel();
    _attempt = 0;
  }

  void _replaceImage(ui.Image? next) {
    final old = frameImage.value;
    frameImage.value = next;
    // RawImage giữ clone riêng trong RenderImage; không cần timer giữ ảnh cũ.
    old?.dispose();
  }

  void resume() {
    if (_stopped) return;
    if (_paused) {
      _paused = false;
      _attempt = 0;
      _connect();
    }
  }

  void reload() {
    if (_stopped) return;
    _attempt = 0;
    _paused = false;
    noGame = false;
    _closeSocket();
    _connect();
  }

  void _closeSocket() {
    _startupTimer?.cancel();
    final s = _socket;
    _socket = null;
    _sub?.cancel();
    _sub = null;
    _inflater?.close();
    _inflater = null;
    _discardFrames();
    _releaseMetal();
    _setReady(false);
    try { s?.sink.close(1000, 'Closed'); } catch (_) {}
  }

  void _scheduleReconnect([int? delayMs]) {
    if (_stopped || _paused) return;
    final a = ++_attempt;
    final wait = delayMs ?? math.min(20000, (500 * math.pow(1.7, math.min(a - 1, 8))).round());
    _status('Xin chờ');
    final myGen = _gen;
    _retry?.cancel();
    _retry = Timer(Duration(milliseconds: wait), () {
      if (_gen == myGen) _connect();
    });
  }

  // ---------------- vé + thông tin xem ----------------
  String _b64url(List<int> b) => base64Url.encode(b).replaceAll('=', '');

  String _newViewKey() => _b64url(List<int>.generate(32, (_) => _rnd.nextInt(256)));
  String _hash(String key) => _b64url(sha256.convert(utf8.encode(key)).bytes);

  void _connect() {
    if (_stopped || _paused) return;
    final myGen = ++_gen;
    _closeSocket();
    _retry?.cancel();
    _connectFlow(myGen).catchError((Object e) {
      if (_gen == myGen && !_stopped) {
        _status(e.toString(), isLoading: false);
        _scheduleReconnect();
      }
    });
  }

  Future<void> _connectFlow(int myGen) async {
    _status('Xin chờ');
    final viewKey = _newViewKey();
    final (code, json, _) = await _api.rawPost('/api/site/rentals/${Uri.encodeComponent(rentalId)}/ticket', {'viewKeyHash': _hash(viewKey)});
    if (_gen != myGen) return;
    if (code == 202 || json?['recovering'] == true) {
      final m = '${json?['message'] ?? ''}';
      _status(m.isEmpty ? 'Xin chờ' : m);
      _scheduleReconnect(1500);
      return;
    }
    final acc = json?['access'];
    if (code < 200 || code >= 300 || acc is! Map) {
      final m = '${json?['error'] ?? ''}';
      final msg = m.isEmpty ? 'Không kết nối được màn hình (mã $code)' : m;
      if (code == 401 || code == 403 || code == 404) {
        _status(msg, error: true, isLoading: false);
      } else if (code == 409) {
        _status(msg, isLoading: false);
        _scheduleReconnect(5000);
      } else {
        _status(msg, isLoading: false);
        _scheduleReconnect();
      }
      return;
    }
    final serverUrl = '${acc['serverUrl'] ?? ''}'.isNotEmpty ? '${acc['serverUrl']}' : '${acc['url'] ?? ''}';
    String origin = '';
    try {
      final u = Uri.parse(serverUrl);
      origin = '${u.scheme}://${u.host}${u.hasPort ? ':${u.port}' : ''}';
    } catch (_) {}
    if (origin.isEmpty || !origin.contains('://') || origin.startsWith('://')) {
      _status('Địa chỉ máy chủ không hợp lệ.', error: true, isLoading: false);
      return;
    }
    final a = Access(origin, '${acc['sessionId'] ?? ''}', '${acc['ticket'] ?? ''}', viewKey);
    access = a;

    final deadline = _now() + 45000;
    var pause = 300;
    Map<String, dynamic> meta;
    final notReady = RegExp('runner.*sẵn sàng|chưa sẵn sàng|đang được khôi phục', caseSensitive: false);
    while (true) {
      if (_gen != myGen) return;
      final (mc, mj) = await sessionRequest(a, 'GET', '/api/public-session?id=${Uri.encodeQueryComponent(a.sessionId)}');
      if (_gen != myGen) return;
      if (mc < 200 || mc >= 300 || mj == null) {
        final err = '${mj?['error'] ?? ''}';
        if (notReady.hasMatch(err) && _now() < deadline) {
          await Future.delayed(Duration(milliseconds: pause));
          pause = math.min(2000, pause * 3 ~/ 2);
          continue;
        }
        _status(err.isEmpty ? 'Không tải được thông tin màn hình.' : err, isLoading: false);
        _scheduleReconnect();
        return;
      }
      meta = mj;
      final rt = mj['runtime'];
      if (rt is Map<String, dynamic>) {
        final w = (rt['width'] as num?)?.toInt() ?? 0, h = (rt['height'] as num?)?.toInt() ?? 0;
        if (w > 0 && h > 0) {
          frameW = w;
          frameH = h;
        }
        _applyRuntime(rt);
      }
      final session = mj['session'];
      if (session is Map && session['jarBlocked'] == true) {
        jarBlocked = true;
        _status('JAR ghép đã bị chặn', error: true, isLoading: false);
        return;
      }
      if (session is Map && session['hasGame'] == false) {
        noGame = true;
        _status('Phiên chưa chạy game nào. Hãy chọn JAR để bắt đầu.', isLoading: false);
        return;
      }
      noGame = false;
      if ('${mj['workerSocketUrl'] ?? ''}'.isNotEmpty && '${mj['workerSocketProtocol'] ?? ''}'.isNotEmpty) break;
      if (_now() > deadline) {
        _status('Màn hình đang khởi động.');
        _scheduleReconnect(1000);
        return;
      }
      _status('Đang mở giao diện J2ME…');
      await Future.delayed(Duration(milliseconds: pause));
      pause = math.min(2000, pause * 3 ~/ 2);
    }
    await _openSocket(myGen, '${meta['workerSocketUrl']}', '${meta['workerSocketProtocol']}', a);
  }

  String get _webOrigin {
    try {
      final u = Uri.parse(_api.base);
      return '${u.scheme}://${u.host}${u.hasPort ? ':${u.port}' : ''}';
    } catch (_) {
      return _api.base;
    }
  }

  /// Gọi API máy chủ J2ME của phiên (kèm vé + khóa VIEW).
  Future<(int, Map<String, dynamic>?)> sessionRequest(Access a, String method, String pathAndQuery,
      {List<int>? body, String contentType = 'application/json', int timeoutMs = 15000}) async {
    try {
      final req = http.Request(method, Uri.parse(a.origin + pathAndQuery));
      req.headers['Authorization'] = 'Bearer ${a.ticket}';
      req.headers['X-View-Key'] = a.viewKey;
      req.headers['Origin'] = _webOrigin;
      req.headers['Accept'] = 'application/json';
      if (body != null) {
        req.headers['Content-Type'] = contentType;
        req.bodyBytes = body;
      }
      final res = await http.Response.fromStream(await req.send().timeout(Duration(milliseconds: timeoutMs)));
      Map<String, dynamic>? j;
      try {
        final d = jsonDecode(utf8.decode(res.bodyBytes));
        if (d is Map<String, dynamic>) j = d;
      } catch (_) {}
      return (res.statusCode, j);
    } catch (e) {
      return (0, <String, dynamic>{'error': 'Lỗi kết nối máy chủ J2ME'});
    }
  }

  void _applyRuntime(Map<String, dynamic> rt) {
    runtime = rt;
    _notify();
  }

  // ---------------- websocket ----------------
  Future<void> _openSocket(int myGen, String url, String protocol, Access a) async {
    String socketUrl = url;
    try {
      final t = Uri.parse(url), o = Uri.parse(a.origin);
      socketUrl = Uri(scheme: o.scheme == 'https' ? 'wss' : 'ws', host: o.host, port: o.hasPort ? o.port : null, path: t.path, query: t.hasQuery ? t.query : null).toString();
    } catch (_) {}
    // The native inflater belongs to this WebSocket's continuous deflate stream.
    JpcMetal? metal;
    if (!_metalDisabled) {
      try {
        metal = await JpcMetal.create();
      } catch (e) {
        debugPrint('JPC1 Metal unavailable: $e');
      }
      if (_stopped || _paused || myGen != _gen) {
        if (metal != null) unawaited(metal.close());
        return;
      }
      _metalDisabled = metal == null;
    }
    _metal = metal;
    final inflater = metal == null ? JpcStreamInflater() : null;
    var seq = 0;
    var helloSeen = false;
    var revoked = '';
    _needKeyFrame = true;
    _keyFrameRequested = false;
    firstFrame = false;
    _discardFrames();

    final IOWebSocketChannel ch;
    try {
      ch = IOWebSocketChannel.connect(Uri.parse(socketUrl), protocols: [protocol, 'jarplay-key.${a.viewKey}'], headers: {'Origin': _webOrigin});
    } catch (e) {
      _releaseMetal();
      inflater?.close();
      _status('Không mở được websocket', isLoading: false);
      _scheduleReconnect();
      return;
    }
    _socket = ch;
    _inflater = inflater;

    void armStartupTimeout(Duration delay) {
      _startupTimer?.cancel();
      _startupTimer = Timer(delay, () {
        if (_socket != ch) return;
        _closeSocket();
        _scheduleReconnect();
      });
    }

    armStartupTimeout(const Duration(seconds: 12));

    void ended(int? code) {
      inflater?.close();
      if (_socket != ch) return;
      _startupTimer?.cancel();
      _socket = null;
      _sub = null;
      _inflater = null;
      _discardFrames();
      _releaseMetal();
      _setReady(false);
      if (revoked.isNotEmpty || code == 4001) {
        _status(revoked.isEmpty ? 'Quyền xem màn hình đã bị thu hồi.' : revoked, error: true, isLoading: false);
        return;
      }
      if (_stopped || _paused) return;
      if (_gen == myGen) _scheduleReconnect(firstFrame ? 300 : null);
    }

    ch.ready.then((_) {
      if (_socket != ch) return;
      ch.sink.add(jsonEncode({
        'type': 'video-capabilities', 'protocol': 'jpc1', 'jpcVersion': 4,
        'frameAck': true, 'ackSeq': true, 'rendererReady': true, 'compression': 'deflate-stream',
      }));
    }).catchError((_) {});

    _sub = ch.stream.listen((msg) {
      if (_socket != ch) return;
      if (msg is String) {
        Map<String, dynamic> m;
        try {
          m = jsonDecode(msg) as Map<String, dynamic>;
        } catch (_) {
          return;
        }
        switch ('${m['type']}') {
          case 'hello':
            if (!helloSeen && !firstFrame) {
              armStartupTimeout(const Duration(seconds: 15));
            }
            helloSeen = true;
            _setReady(m['input'] == true);
            break;
          case 'runtime':
            final rt = m['runtime'];
            if (rt is Map<String, dynamic>) _applyRuntime(rt);
            break;
          case 'rental_state':
            revoked = '${m['message'] ?? ''}'.isEmpty ? 'Quyền VIEW đã bị thu hồi.' : '${m['message']}';
            _startupTimer?.cancel();
            _status(revoked, error: true, isLoading: false);
            try { ch.sink.close(4001, 'View revoked'); } catch (_) {}
            break;
          case 'status':
            final t = '${m['message'] ?? ''}';
            if ('${m['state']}' == 'ended') {
              _closeSocket();
              _status(t.isEmpty ? 'Màn hình J2ME đã dừng.' : t, error: true, isLoading: false);
            } else if (!firstFrame) {
              _status('${m['state']}' == 'waiting' ? 'Đang mở giao diện J2ME…' : 'Xin chờ');
            }
            break;
          case 'input-result':
            if (m.containsKey('browserEditor') || m.containsKey('browserForm') || m.containsKey('browserList')) _applyRuntime(m);
            final id = '${m['requestId'] ?? ''}';
            if (id.isNotEmpty) {
              final c = _pending.remove(id);
              if (c != null && !c.isCompleted) c.complete(m['ok'] == true ? m : null);
            }
            break;
        }
        return;
      }
      if (msg is List<int>) {
        final frameSeq = ++seq;
        final start = _profileClock?.elapsedMicroseconds ?? 0;
        Uint8List frame;
        try {
          final wire = msg is Uint8List ? msg : Uint8List.fromList(msg);
          frame = inflater?.inflate(wire) ?? wire;
        } catch (_) {
          _closeSocket();
          _scheduleReconnect(300);
          return;
        }
        if (_profile) {
          _received++;
          _inflateUs += _profileClock!.elapsedMicroseconds - start;
        }
        _queueFrame(ch, frame, frameSeq);
      }
    }, onDone: () => ended(ch.closeCode), onError: (_) => ended(0), cancelOnError: true);
  }

  void _send(IOWebSocketChannel ws, Map<String, dynamic> m) {
    try { ws.sink.add(jsonEncode(m)); } catch (_) {}
  }

  void _ack(IOWebSocketChannel ws, int clientMs, int seq) {
    if (ws != _socket) return;
    _send(ws, {'type': 'frame-presented', if (clientMs >= 0) 'clientMs': clientMs, if (seq > 0) 'seq': seq});
  }

  void _requestKeyFrame(IOWebSocketChannel ws) {
    if (ws != _socket || _keyFrameRequested) return;
    _keyFrameRequested = true;
    _send(ws, {'type': 'request-keyframe'});
  }

  void _discardFrames({bool acknowledge = false}) {
    if (acknowledge) {
      final now = _now();
      for (final f in _queue) {
        _ack(f.ws, now - f.arrivedAt, f.seq);
      }
    }
    _queue.clear();
    _queueBytes = 0;
    _renderEpoch++;
    _dirty = false;
  }

  void _queueFrame(IOWebSocketChannel ws, Uint8List data, int seq) {
    final native = _metal != null;
    final key = jpcIsKeyFrame(data);
    var discard = false;
    if (_needKeyFrame) {
      if (!key) {
        _requestKeyFrame(ws);
        if (!native) {
          _ack(ws, -1, seq);
          return;
        }
        // Even pre-keyframe packets must advance the native deflate dictionary.
        discard = true;
      } else {
        _needKeyFrame = false;
        _keyFrameRequested = false;
      }
    }
    if (_queue.length >= 300 ||
        (_queue.isNotEmpty && _queueBytes + data.length > _queueByteLimit)) {
      if (native) {
        // Compressed packets cannot be dropped without losing the dictionary.
        _closeSocket();
        _scheduleReconnect(300);
        return;
      }
      _discardFrames(acknowledge: true);
      if (!key) {
        _needKeyFrame = true;
        _ack(ws, -1, seq);
        _requestKeyFrame(ws);
        return;
      }
    }
    _queue.add(_Frame(ws, data, seq, _now(), discard: discard));
    _queueBytes += data.length;
    if (_profile) {
      _queuePeak = math.max(_queuePeak, _queue.length);
      _bytesPeak = math.max(_bytesPeak, _queueBytes);
    }
    _drain();
  }

  Future<void> _drain() async {
    if (_draining) return;
    _draining = true;
    try {
      while (_queue.isNotEmpty && !_stopped) {
        final item = _queue.removeFirst();
        _queueBytes -= item.data.length;
        if (item.ws != _socket) continue;
        final epoch = _renderEpoch;
        final metal = _metal;
        final items = [item];
        if (metal != null) {
          var bytes = item.data.length;
          // Batch only packets already queued, in deflate and drawing order.
          while (items.length < 4 && _queue.isNotEmpty &&
              _queue.first.ws == item.ws &&
              bytes + _queue.first.data.length <= 512 * 1024) {
            final next = _queue.removeFirst();
            items.add(next);
            bytes += next.data.length;
            _queueBytes -= next.data.length;
          }
        }
        final last = items.last;
        var skip = false;
        if (metal == null) {
          final later = _queue.map((f) => f.data);
          skip = later.isNotEmpty && jpcCoveredLater(item.data, later);
          if (!skip && later.isNotEmpty && _now() - item.arrivedAt > jpcLagLimitMs && jpcRedrawnLater(item.data, later)) skip = true;
        }
        try {
          _rendering = true;
          final FrameResult r;
          var nativePresented = false;
          final renderStart = _profileClock?.elapsedMicroseconds ?? 0;
          if (metal != null) {
            final present = !_metalReady || _queue.isEmpty ||
                _presentClock.elapsedMilliseconds - _lastMetalPresent >= 33;
            final native = await metal.render([
              for (final frame in items)
                (data: frame.data, discard: frame.discard),
            ], present);
            nativePresented = native.presented;
            r = FrameResult(native.width, native.height, jpcIsKeyFrame(last.data), last.discard);
          } else {
            r = await _renderer.renderFrame(item.data, skip);
          }
          if (_profile) {
            _rendered += items.length;
            _skipped += metal == null
                ? (r.skipped ? 1 : 0)
                : items.where((frame) => frame.discard).length;
            _renderUs += _profileClock!.elapsedMicroseconds - renderStart;
          }
          _rendering = false;
          if (_stopped) return;
          if (item.ws != _socket || epoch != _renderEpoch) {
            continue;
          }
          if (last.discard) continue;
          var changed = false;
          if ((metal == null || nativePresented) &&
              (r.width != frameW || r.height != frameH)) {
            frameW = r.width;
            frameH = r.height;
            changed = true;
          }
          if (metal != null) {
            if (nativePresented) {
              if (_profile) _presented++;
              _lastMetalPresent = _presentClock.elapsedMilliseconds;
              changed = changed || !_metalReady || !firstFrame;
              _metalReady = true;
              _markFirstFrame();
            }
          } else {
            if (!r.skipped) _dirty = true;
            _kickPresent();
          }
          if (changed) _notify();
        } catch (e) {
          _rendering = false;
          if (_stopped) return;
          if (item.ws == _socket && epoch == _renderEpoch) {
            if (_metal != null) {
              debugPrint('JPC1 Metal fallback: $e');
              _metalDisabled = true;
              firstFrame = false;
              // A new socket starts a new deflate dictionary for the Dart fallback.
              _closeSocket();
              _scheduleReconnect(300);
              continue;
            }
            _needKeyFrame = true;
            _keyFrameRequested = false;
            _discardFrames(acknowledge: true);
            _requestKeyFrame(item.ws);
          }
        } finally {
          _rendering = false;
          final now = _now();
          for (final frame in items) {
            _ack(frame.ws, now - frame.arrivedAt, frame.seq);
          }
          if (_profile) _reportProfile();
        }
      }
    } finally {
      _rendering = false;
      _draining = false;
    }
  }

  // Tách việc dựng ảnh khỏi vòng nhận khung: vẽ xong là ack ngay (server giữ nhịp đều),
  // còn ảnh hiển thị được gộp: luôn lấy khung mới nhất, không chờ từng khung.
  bool _dirty = false;
  bool _presenting = false;

  Future<void> _kickPresent() async {
    if (_presenting || _rendering) return;
    _presenting = true;
    try {
      while (_dirty && !_stopped && !_rendering) {
        _dirty = false;
        await _present();
      }
    } finally {
      _presenting = false;
    }
  }

  Future<void> _present() async {
    final epoch = _renderEpoch;
    final img = await _renderer.snapshot();
    if (img == null) return;
    if (_stopped || epoch != _renderEpoch) {
      img.dispose();
      return;
    }
    final changed = !firstFrame || !hasFrame;
    _replaceImage(img);
    if (_profile) _presented++;
    _markFirstFrame();
    if (changed) _notify();
  }

  // ---------------- thao tác ----------------
  String _newRequestId() => 'app-${_now().toRadixString(36)}-${(++_reqSeq).toRadixString(36)}';

  /// Gửi thao tác và chờ kết quả (form / danh sách / ô chữ). null = thất bại.
  Future<Map<String, dynamic>?> sendInput(Map<String, dynamic> payload) async {
    final ws = _socket;
    if (!ready || ws == null) return null;
    final id = _newRequestId();
    final c = Completer<Map<String, dynamic>?>();
    _pending[id] = c;
    _send(ws, {'type': 'input', 'requestId': id, 'payload': payload});
    final r = await c.future.timeout(const Duration(seconds: 7), onTimeout: () => null);
    _pending.remove(id);
    return r;
  }

  /// Gửi thao tác không chờ (phím giữ / chạm).
  @override
  bool sendInputNow(Map<String, dynamic> payload) {
    final ws = _socket;
    if (ws == null || !ready) return false;
    _send(ws, {'type': 'input', 'requestId': _newRequestId(), 'payload': payload});
    return true;
  }

  @override
  bool key(String key, String phase) => sendInputNow({'type': 'key', 'key': key, 'phase': phase});
  bool touch(String phase, double x, double y) => sendInputNow({'type': 'touch', 'phase': phase, 'x': x, 'y': y});
  Future<bool> keyTap(String key) async => (await sendInput({'type': 'key', 'key': key, 'phase': 'tap'})) != null;
  Future<bool> text(String text) async => (await sendInput({'type': 'text', 'text': text})) != null;

  /// Hỏi lại runtime (khi game báo đang ở form nhưng chưa gửi nội dung form).
  Future<void> probeRuntime() async {
    final a = access;
    if (a == null) return;
    for (final d in const [50, 140, 320, 700, 1400, 2500, 4000]) {
      await Future.delayed(Duration(milliseconds: d));
      if (_stopped) return;
      final (c, j) = await sessionRequest(a, 'GET', '/api/public-session?id=${Uri.encodeQueryComponent(a.sessionId)}');
      final rt = j?['runtime'];
      if (rt is Map<String, dynamic> && c >= 200 && c < 300 && (rt.containsKey('browserEditor') || rt.containsKey('browserForm') || rt.containsKey('browserList'))) {
        _applyRuntime(rt);
        return;
      }
    }
  }
}
