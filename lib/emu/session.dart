import 'dart:async';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:jp_aot/jp_aot.dart';

import '../game/connection.dart';
import 'keepalive.dart';
import 'pip.dart';
import 'store.dart';

class EmuKeys implements KeyTarget {
  final void Function(String key, String phase)? onKey;
  EmuKeys([this.onKey]);

  @override
  bool key(String key, String phase) {
    onKey?.call(key, phase);
    return true;
  }

  @override
  bool sendInputNow(Map<String, dynamic> payload) => true;
}

/// A local guest session owns a separate Java VM and native Flutter texture.
class EmuSession extends ChangeNotifier {
  final LocalInstance inst;
  final ValueNotifier<int?> texture = ValueNotifier(null);
  final List<String> log = [];
  String status = 'Xin chờ';
  bool error = false, ready = false, foreground = true;
  int? _handle;
  Timer? _timer;
  int _viewers = 0;
  int _lastHiddenPoll = 0;
  bool _stopped = false, _polling = false, _force = true;
  bool _pollAgain = false;
  bool get stopped => _stopped;
  bool get _showLocal => _viewers > 0 && BgKeep.active;
  bool get _showPip => Pip.wants(inst.id);

  EmuSession(this.inst);
  late final EmuKeys keys = EmuKeys(_key);

  void attachViewer() {
    if (_viewers++ == 0) scheduleMicrotask(resume);
  }

  void detachViewer() {
    if (_viewers > 0 && --_viewers == 0) scheduleMicrotask(suspendView);
  }

  void _set(String message, {bool err = false}) {
    status = message;
    error = err;
    notifyListeners();
  }

  void _log(String message) {
    log.add(message);
    if (log.length > 300) log.removeAt(0);
    if (kDebugMode) debugPrint('[emu] $message');
  }

  Future<void> start() async {
    try {
      _set('Đang chuẩn bị Java AOT…');
      final jars = await EmuStore.listJars();
      if (_stopped) return;
      if (!jars.any((j) => j.id == inst.jarId)) {
        _finish('Chưa chọn file JAR. Hãy mở Kho JAR để chọn game.', err: true);
        return;
      }
      final file = await EmuStore.jarFile(inst.jarId);
      if (_stopped) return;
      final id = await JpAot.channel.invokeMethod<int>('start', {
        'path': file.path,
        'dataDirectory': (await EmuStore.instanceDir(inst.id)).path,
        'proxy': inst.proxy?.toJson(),
        'width': inst.width,
        'height': inst.height,
      });
      if (id == null) throw StateError('Không tạo được phiên Java AOT');
      if (_stopped) {
        await _closeNative(id);
        return;
      }
      _handle = id;
      _set('Đang chờ khung hình Java AOT…');
      final ms = inst.fps <= 0 ? 16 : (1000 ~/ inst.fps).clamp(8, 100).toInt();
      _timer = Timer.periodic(Duration(milliseconds: ms), (_) => _poll());
      await _poll();
    } catch (e) {
      if (!_stopped) _finish('Không khởi động được game: $e', err: true);
    }
  }

  Future<void> _poll() async {
    final id = _handle;
    if (id == null || _stopped || _polling) return;
    final local = _showLocal;
    final pip = _showPip && Pip.canSend;
    // Prepare the first frame even if the foreground view has not attached yet.
    final render = local || _showPip || (!ready && foreground && BgKeep.active);
    // Hidden sessions do not need repeated frame copies.
    if (!render) {
      final now = DateTime.now().millisecondsSinceEpoch;
      if (now - _lastHiddenPoll < 1000) return;
      _lastHiddenPoll = now;
    }
    _polling = true;
    final force = render && _force;
    if (render) _force = false;
    try {
      final state = await JpAot.channel.invokeMapMethod<String, dynamic>('poll', {
        'id': id,
        'render': render,
        'force': force,
        'pixels': pip,
      });
      if (_stopped || _handle != id) return;
      if (state?['closed'] == true) {
        _finish('Phiên game đã đóng. Hãy mở lại game.', err: true);
        return;
      }
      if (state?['ended'] == true) {
        _finish('Game đã thoát');
        return;
      }
      if (state?['hasFrame'] == true) {
        if (texture.value == null) texture.value = id;
        if (!ready) {
          ready = true;
          _set('Đang chạy');
        }
      } else if (state?['running'] == true && status != 'MIDlet đã khởi động, đang chờ màn hình…') {
        _set('MIDlet đã khởi động, đang chờ màn hình…');
      }
      final pixels = state?['pixels'];
      if (pip && pixels is Uint8List) {
        Pip.send(pixels, inst.width, inst.height, bgra: true);
      }
    } catch (e) {
      if (!_stopped) _finish('Lỗi Java AOT: $e', err: true);
    } finally {
      _polling = false;
      if (_pollAgain) {
        _pollAgain = false;
        _lastHiddenPoll = 0;
        unawaited(_poll());
      }
    }
  }

  void resume() {
    if (_stopped) return;
    _force = true;
    if (_polling) _pollAgain = true;
    unawaited(_poll());
  }

  void suspendView() {
    _lastHiddenPoll = 0;
    if (_polling) _pollAgain = true;
    unawaited(_poll());
  }

  Future<void> _input(String method, Map<String, dynamic> args) async {
    final id = _handle;
    if (_stopped || id == null) return;
    try {
      await JpAot.channel.invokeMethod<void>(method, {'id': id, ...args});
    } catch (e) {
      if (!_stopped) _finish('Lỗi Java AOT: $e', err: true);
    }
  }

  static int _keyCode(String key) {
    if (key.length == 1) return key.codeUnitAt(0);
    return const {
      'STAR': 42, 'HASH': 35, 'UP': -1, 'DOWN': -2, 'LEFT': -3,
      'RIGHT': -4, 'OK': -5, 'SOFT1': -6, 'SOFT2': -7,
      'BACK': -8, 'BACKSPACE': -8,
    }[key] ?? 0;
  }

  void _key(String key, String phase) {
    final code = _keyCode(key);
    if (code == 0) return;
    if (phase == 'press') {
      unawaited(_press(code));
    } else {
      unawaited(_input('key', {'code': code, 'down': phase == 'down'}));
    }
  }

  Future<void> _press(int code) async {
    await _input('key', {'code': code, 'down': true});
    await _input('key', {'code': code, 'down': false});
  }

  void pointer(String phase, int x, int y) {
    unawaited(_input('pointer', {'phase': phase, 'x': x, 'y': y}));
  }

  void typeChar(String ch) {
    if (ch.isNotEmpty) unawaited(_press(ch.codeUnitAt(0)));
  }

  Future<void> saveShot() async {
    final id = _handle;
    if (id == null || _stopped) return;
    try {
      final pixels = await JpAot.channel.invokeMethod<Uint8List>('snapshot', {'id': id});
      if (pixels == null || _stopped) return;
      final image = Completer<ui.Image>();
      ui.decodeImageFromPixels(pixels, inst.width, inst.height,
          ui.PixelFormat.bgra8888, image.complete);
      final img = await image.future;
      try {
        final data = await img.toByteData(format: ui.ImageByteFormat.png);
        if (data != null && !_stopped) {
          await (await EmuStore.shot(inst.id)).writeAsBytes(data.buffer.asUint8List());
          EmuRuntime.changed.value++;
        }
      } finally {
        img.dispose();
      }
    } catch (e) {
      _log('Ảnh chụp: $e');
    }
  }

  Future<void> _closeNative(int id) async {
    try {
      await JpAot.channel.invokeMethod<void>('stop', {'id': id});
    } catch (e) {
      _log('Dừng Java AOT: $e');
    }
  }

  void stop() => _finish('Đã dừng');

  void _finish(String message, {bool err = false}) {
    if (_stopped) return;
    _stopped = true;
    _timer?.cancel();
    _timer = null;
    final id = _handle;
    _handle = null;
    texture.value = null;
    if (id != null) unawaited(_closeNative(id));
    ready = false;
    if (err) _log(message);
    _set(message, err: err);
    if (identical(EmuRuntime.sessions[inst.id], this)) {
      EmuRuntime.sessions.remove(inst.id);
      EmuRuntime.changed.value++;
    }
  }
}

class EmuRuntime {
  static final Map<String, EmuSession> sessions = {};
  static final ValueNotifier<int> changed = ValueNotifier(0);

  static EmuSession open(LocalInstance inst) {
    var s = sessions[inst.id];
    if (s == null) {
      s = EmuSession(inst);
      sessions[inst.id] = s;
      unawaited(s.start());
      changed.value++;
    }
    s.foreground = true;
    return s;
  }

  static void close(String id) {
    sessions.remove(id)?.stop();
    changed.value++;
  }

  static String modeOf(String id) {
    final s = sessions[id];
    if (s == null) return '';
    return s.foreground ? 'foreground' : 'hidden';
  }
}
