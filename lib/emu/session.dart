import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui show Offset, Size;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:image/image.dart' as im;

import '../game/connection.dart';
import 'keepalive.dart';
import 'pip.dart';
import 'native_rms.dart';
import 'store.dart';

Uint8List _encodeShot(({Uint8List bytes, int width, int height}) frame) {
  return im.encodePng(im.Image.fromBytes(
    width: frame.width,
    height: frame.height,
    bytes: frame.bytes.buffer,
    bytesOffset: frame.bytes.offsetInBytes,
    numChannels: 4,
    order: im.ChannelOrder.bgra,
  ), level: 3);
}

/// Phím ảo gửi vào game local (nối với Canvas MIDP ở giai đoạn sau).
class EmuKeys implements KeyTarget {
  final void Function(String key, String phase)? onKey;
  final void Function(String text)? onText;
  EmuKeys([this.onKey, this.onText]);
  @override
  bool key(String key, String phase) {
    onKey?.call(key, phase);
    return true;
  }

  @override
  bool sendInputNow(Map<String, dynamic> payload) {
    final text = payload['text'];
    if (payload['type'] != 'text' || text is! String || onText == null) return false;
    onText!(text);
    return true;
  }
}

/// Một giả lập đang chạy: VM + MIDP + khung hình. Giữ trong [EmuRuntime] nên vẫn chạy khi thoát màn hình game ("chạy ẩn").
class EmuSession extends ChangeNotifier {
  final LocalInstance inst;
  static final Map<String, Future<void>> _shotWrites = {};
  String status = 'Xin chờ';
  bool error = false, ready = false, foreground = true;
  final List<String> log = [];
  final ValueNotifier<int?> frame = ValueNotifier(null);
  static const _textureChannel = MethodChannel('jp_jpc');
  int _viewers = 0;
  bool _stopped = false;
  bool get _showLocal => !_stopped && _viewers > 0 && BgKeep.active;
  bool get _showPip => !_stopped && Pip.wants(inst.id);

  void attachViewer() {
    if (_viewers++ == 0) scheduleMicrotask(resume);
  }

  void detachViewer() {
    if (_viewers == 0 || --_viewers != 0) return;
    scheduleMicrotask(() {
      if (!_stopped && _viewers == 0) {
        _syncNativeView();
      }
    });
  }

  bool get stopped => _stopped;
  late final EmuKeys keys = EmuKeys((key, phase) {
    if (nativeScreen != null) {
      if (nativeScreenKeyTargets.isNotEmpty) nativeScreenKeyTargets.last(key, phase, null);
    } else {
      _nativeKey(_keyCode(key), phase);
    }
  }, typeChar);

  static int _keyCode(String key) {
    if (key.length == 1) return key.codeUnitAt(0);
    return switch (key) {
      'STAR' => 42, 'HASH' => 35,
      'UP' => -1, 'DOWN' => -2, 'LEFT' => -3, 'RIGHT' => -4,
      'OK' => -5, 'SOFT1' => -6, 'SOFT2' => -7, 'BACK' || 'BACKSPACE' => -8,
      _ => 0,
    };
  }

  EmuSession(this.inst);

  void _set(String s, {bool err = false}) {
    status = s;
    error = err;
    notifyListeners();
  }

  void _log(String s) {
    log.add(s);
    if (log.length > 300) log.removeAt(0);
    if (kDebugMode) debugPrint('[emu] $s');
  }

  Future<File> _rmsFile() async => File('${(await EmuStore.instanceDir(inst.id)).path}/rms_${inst.jarId}.json');
  static final Map<String, Future<void>> _nativeDrain = {};
  int? _nativeId;
  Timer? _nativeTimer;
  bool _nativePolling = false;
  bool? _nativeVisible;
  final Set<int> _nativeHeld = {};
  final Set<void Function(String?, String, String?)> nativeScreenKeyTargets = {};
  Map<String, Object?>? nativeScreen;
  bool get hasMidpScreen => nativeScreen != null;

  void nativeScreenInput(int revision, String kind, int index, [String value = '']) {
    final id = _nativeId;
    if (id == null || _stopped || nativeScreen?['id'] != revision) return;
    final wire = '$revision\n$kind\n$index\n${value.replaceAll('\u0000', '')}';
    unawaited(_textureChannel.invokeMethod<bool>('nativeScreenInput', [id, wire])
        .then<void>((sent) {
      if (sent != true && !_stopped) _log('miniJVM: Không gửi được thao tác MIDP');
    }).catchError((Object error) => _log('miniJVM: $error')));
  }

  Future<void> _startNative(File jar) async {
    if (!Platform.isIOS) throw UnsupportedError('miniJVM yêu cầu iOS');
    await _nativeDrain[inst.id];
    if (_stopped) return;
    if (_stopped) return;
    final data = await EmuStore.nativeJarData(inst);
    await importNativeRms(await _rmsFile(), data);
    if (_stopped) return;
    final id = await _textureChannel.invokeMethod<int>('startNative', {
      'jar': jar.path, 'save': data.path, 'width': inst.width,
      'height': inst.height, 'fps': inst.fps, 'sound': inst.sound,
      if (inst.proxy != null) 'proxy': inst.proxy!.toJson(),
    });
    if (id == null) throw StateError('Không mở được miniJVM');
    if (_stopped) {
      await _textureChannel.invokeMethod<void>('stopNative', id);
      return;
    }
    _nativeId = id;
    _set('Xin chờ');
    _syncNativeView();
    _scheduleNativePoll();
  }

  void _nativeCall(String method, Object argument) {
    unawaited(_textureChannel.invokeMethod<void>(method, argument)
        .catchError((Object error) => _log('miniJVM: $error')));
  }

  void _syncNativeView() {
    final id = _nativeId;
    if (id == null) return;
    final visible = _showLocal || _showPip;
    if (visible != _nativeVisible) {
      _nativeVisible = visible;
      _nativeCall('nativeVisible', [id, visible ? 1 : 0]);
      if (!visible) {
        for (final code in _nativeHeld) {
          _nativeCall('nativeInput', [id, 4, code, 0]);
        }
        _nativeHeld.clear();
      }
      _scheduleNativePoll();
    }
    frame.value = ready && _showLocal ? id : null;
  }

  void _scheduleNativePoll() {
    if (_stopped || _nativeId == null || _nativePolling) return;
    _nativeTimer?.cancel();
    final interval = _showPip ? 67 : (_showLocal ? 100 : 1000);
    _nativeTimer = Timer(Duration(milliseconds: interval), _pollNative);
  }

  Future<void> _pollNative() async {
    final id = _nativeId;
    if (id == null || _stopped) return;
    _nativePolling = true;
    try {
      final state = await _textureChannel.invokeMapMethod<String, Object?>('nativeStatus', id);
      if (_nativeId != id || _stopped) return;
      final exit = state?['exit'];
      if (exit != null || state == null) {
        final failure = state?['failure'] as String?;
        final normal = exit == 0 && ready && failure == null;
        _finish(normal ? 'Game đã thoát' : 'Không chạy được game bằng miniJVM (${failure ?? exit})', err: !normal);
        return;
      }
      var screenChanged = false;
      if (state.containsKey('screen')) {
        final encoded = state['screen'] as String?;
        nativeScreen = encoded == null ? null : (jsonDecode(encoded) as Map).cast<String, Object?>();
        screenChanged = true;
      }
      if (!ready && (state['frame'] == true || nativeScreen != null)) {
        ready = true;
        _set('Đang chạy');
      } else if (screenChanged) {
        notifyListeners();
      }
      _syncNativeView();
      if (_showPip && Pip.canSend) await primePip();
    } catch (error) {
      if (!_stopped) _finish('Lỗi miniJVM: $error', err: true);
    } finally {
      _nativePolling = false;
      _scheduleNativePoll();
    }
  }

  void _nativeKey(int code, String phase) {
    final id = _nativeId;
    if (id == null || code == 0 || _stopped) return;
    if (phase == 'press') {
      _nativeCall('nativeInput', [id, 3, code, 0]);
      _nativeCall('nativeInput', [id, 4, code, 0]);
    } else if (phase == 'down') {
      _nativeCall('nativeInput', [id, _nativeHeld.add(code) ? 3 : 5, code, 0]);
    } else if (phase == 'up') {
      _nativeHeld.remove(code);
      _nativeCall('nativeInput', [id, 4, code, 0]);
    }
  }

  void _closeNative() {
    _nativeTimer?.cancel();
    final id = _nativeId;
    _nativeId = null;
    nativeScreen = null;
    if (id == null) return;
    final close = _textureChannel.invokeMethod<void>('stopNative', id)
        .catchError((Object error) => _log('miniJVM: $error'));
    _nativeDrain[inst.id] = close;
    unawaited(close.whenComplete(() {
      if (identical(_nativeDrain[inst.id], close)) _nativeDrain.remove(inst.id);
    }));
  }

  Future<void> start() async {
    try {
      await EmuRuntime._clears[inst.id];
      if (_stopped) return;
      _set('Xin chờ');
      final jars = await EmuStore.listJars();
      if (_stopped) return;
      final jar = jars.where((j) => j.id == inst.jarId).toList();
      if (jar.isEmpty) {
        _finish('Chưa chọn file JAR. Hãy mở Kho JAR để chọn game.', err: true);
        return;
      }
      final jarFile = await EmuStore.jarFile(jar.first.id);
      if (_stopped) return;
      final starting = _startNative(jarFile);
      final nativeStarted = starting.then<void>((_) {}, onError: (Object _, StackTrace __) {});
      EmuRuntime._nativeStarts[inst.id] = nativeStarted;
      try {
        await starting;
      } finally {
        if (identical(EmuRuntime._nativeStarts[inst.id], nativeStarted)) {
          EmuRuntime._nativeStarts.remove(inst.id);
        }
      }
    } catch (error) {
      if (!_stopped) _finish('Không mở được game: $error', err: true);
    }
  }

  Future<void> primePip() async {
    final id = _nativeId;
    if (id != null) {
      _syncNativeView();
      final pixels = await _textureChannel.invokeMethod<Uint8List>('nativePixels', id);
      if (pixels == null || _nativeId != id) throw StateError('Chưa có hình miniJVM');
      await Pip.send(inst.id, pixels, inst.width, inst.height, bgra: true);
      _scheduleNativePoll();
      return;
    }
  }

  void resume() => _syncNativeView();

  void suspendView() => _syncNativeView();

  void pointerInViewport(String phase, ui.Offset position, ui.Size viewport) {
    if (!(viewport.width > 0 && viewport.height > 0) ||
        !viewport.isFinite || !position.isFinite) {
      return;
    }
    final x = (position.dx / viewport.width * inst.width).clamp(0, inst.width - 1).toInt();
    final y = (position.dy / viewport.height * inst.height).clamp(0, inst.height - 1).toInt();
    pointer(phase, x, y);
  }

  void pointer(String phase, int x, int y) {
    final id = _nativeId;
    if (id != null) {
      _nativeCall('nativeInput', [id, phase == 'down' ? 0 : (phase == 'up' ? 2 : 1), x, y]);
      return;
    }
  }

  void typeChar(String ch) {
    if (_nativeId != null) {
      if (nativeScreen != null) {
        if (nativeScreenKeyTargets.isNotEmpty) nativeScreenKeyTargets.last(null, 'press', ch);
      } else if (ch.isNotEmpty) {
        _nativeKey(ch.codeUnitAt(0), 'press');
      }
      return;
    }
  }

  Future<void> saveShot() async {
    if (_stopped || frame.value == null || nativeScreen != null) return;
    try {
      final native = _nativeId;
      if (native == null) return;
      final pixels = await _textureChannel.invokeMethod<Uint8List>('nativePixels', native);
      if (pixels == null || _stopped || _nativeId != native) return;
      final png = await compute(_encodeShot, (bytes: pixels, width: inst.width, height: inst.height));
      if (_stopped || EmuRuntime._clears.containsKey(inst.id)) return;
      final id = inst.id;
      final previous = _shotWrites[id];
      final write = (previous ?? Future<void>.value()).then((_) async {
        await (await EmuStore.shot(id)).writeAsBytes(png);
      }).catchError((Object e) => _log('Ảnh chụp: $e'));
      _shotWrites[id] = write;
      await write;
      if (identical(_shotWrites[id], write)) _shotWrites.remove(id);
      EmuRuntime.changed.value++;
    } catch (error) {
      _log('Ảnh chụp: $error');
    }
  }

  void stop() => _finish('Đã dừng');

  void _finish(String message, {bool err = false}) {
    if (_stopped) return;
    _stopped = true;
    unawaited(Pip.release(inst.id));
    _closeNative();
    ready = false;
    frame.value = null;
    status = message;
    error = err;
    notifyListeners();
    if (identical(EmuRuntime.sessions[inst.id], this)) {
      EmuRuntime.sessions.remove(inst.id);
      EmuRuntime.changed.value++;
    }
  }
}

/// Danh sách giả lập đang chạy (theo id).
class EmuRuntime {
  static final Map<String, EmuSession> sessions = {};
  static final ValueNotifier<int> changed = ValueNotifier(0);
  static final Map<String, Future<void>> _clears = {};
  static final Map<String, Future<void>> _nativeStarts = {};

  static Future<void> clearData(LocalInstance inst) => _clears.putIfAbsent(inst.id, () {
    return Future<void>.microtask(() async {
      close(inst.id);
      try {
        await _nativeStarts[inst.id];
        await EmuSession._nativeDrain[inst.id];
        await EmuSession._shotWrites[inst.id];
        await EmuStore.clearJarData(inst);
      } finally {
        _clears.remove(inst.id);
        changed.value++;
      }
    });
  });

  static EmuSession open(LocalInstance inst) {
    var s = sessions[inst.id];
    if (s == null) {
      s = EmuSession(inst);
      sessions[inst.id] = s;
      s.start();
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
