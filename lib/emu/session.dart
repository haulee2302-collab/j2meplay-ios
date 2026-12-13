import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:math' as math;
import 'dart:ui' as ui show Offset, Size;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:image/image.dart' as im;

import '../game/connection.dart';
import '../jvm/gfx.dart';
import '../jvm/jar.dart';
import '../jvm/midp.dart';
import '../jvm/vm.dart';
import 'glyphs.dart';
import 'net.dart';
import 'keepalive.dart';
import 'pip.dart';
import 'rms_migration.dart';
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

typedef _AcquireBuffer = Pointer<Uint8> Function(Pointer<Void>, int);
typedef _BufferStride = int Function(Pointer<Void>);
typedef _FinishBuffer = void Function(Pointer<Void>, int);

class _LocalTexture {
  final int id;
  final Pointer<Void> _handle;
  final _AcquireBuffer _acquire;
  final _BufferStride _stride;
  final _FinishBuffer _finish;

  _LocalTexture(List<int> info)
      : id = info[0],
        _handle = Pointer<Void>.fromAddress(info[1]),
        _acquire = Pointer<NativeFunction<Pointer<Uint8> Function(Pointer<Void>, Int32)>>
            .fromAddress(info[2]).asFunction<_AcquireBuffer>(),
        _stride = Pointer<NativeFunction<IntPtr Function(Pointer<Void>)>>
            .fromAddress(info[3]).asFunction<_BufferStride>(),
        _finish = Pointer<NativeFunction<Void Function(Pointer<Void>, Int32)>>
            .fromAddress(info[4]).asFunction<_FinishBuffer>();

  bool? paint(Midp midp, void Function(Surface) draw) {
    final pixel = _acquire(_handle, 0);
    if (pixel == nullptr) return null;
    DirectPaintSurface? surface;
    var publish = false;
    try {
      final stride = _stride(_handle);
      if (stride % 4 != 0 || stride ~/ 4 < midp.width) return null;
      final words = stride ~/ 4;
      surface = DirectPaintSurface(midp.width, midp.height,
          pixel.cast<Uint32>().asTypedList(words * midp.height), words, () => midp.screen);
      draw(surface);
      publish = surface.drewDirectly;
      return publish;
    } finally {
      surface?.release();
      _finish(_handle, publish ? 1 : 0);
    }
  }

  void readInto(Surface target) {
    final pixel = _acquire(_handle, 1);
    if (pixel == nullptr) throw StateError('Không đọc được texture iOS');
    try {
      final stride = _stride(_handle);
      if (stride % 4 != 0 || stride ~/ 4 < target.w) {
        throw StateError('Kích thước bộ đệm texture không hợp lệ');
      }
      final words = stride ~/ 4;
      final source = pixel.cast<Uint32>().asTypedList(words * target.h);
      final dest = target.px;
      if (words == target.w) {
        dest.setAll(0, source);
      } else {
        for (var y = 0; y < target.h; y++) {
          final start = y * target.w;
          dest.setRange(start, start + target.w, source, y * words);
        }
      }
    } finally {
      _finish(_handle, -1);
    }
  }

  bool upload(Uint8List bytes, int rowBytes, int height) {
    final pixel = _acquire(_handle, 0);
    final stride = _stride(_handle);
    if (pixel == nullptr) {
      if (stride == 0) return false; // GPU still owns all buffers in the pool.
      throw StateError('Không lấy được bộ đệm texture iOS');
    }
    var publish = false;
    try {
      if (stride < rowBytes || bytes.length != rowBytes * height) {
        throw StateError('Kích thước bộ đệm texture không hợp lệ');
      }
      final dest = pixel.asTypedList(stride * height);
      if (stride == rowBytes) {
        dest.setAll(0, bytes);
      } else {
        for (var y = 0; y < height; y++) {
          dest.setRange(y * stride, y * stride + rowBytes, bytes, y * rowBytes);
        }
      }
      publish = true;
      return true;
    } finally {
      _finish(_handle, publish ? 1 : 0);
    }
  }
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
  Vm? vm;
  Midp? midp;
  Timer? _timer, _rmsT;
  final Stopwatch _frameClock = Stopwatch()..start();
  int _nextTick = 0;
  int? _lastPresented;
  int _presentRetryAt = 0;
  int get _presentDue {
    final last = _lastPresented;
    final due = last == null ? 0 : last + _frameInterval - 500;
    return math.max(due, _presentRetryAt);
  }

  bool get _canPresent => _frameClock.elapsedMicroseconds >= _presentDue;
  int get _frameInterval => inst.fps <= 0 ? 16000 : (1000000 ~/ inst.fps).clamp(8000, 100000);
  static final Map<String, Future<void>> _rmsLoads = {};
  static final Map<String, Future<void>> _shotWrites = {};
  VoidCallback? _closeNet;
  String status = 'Xin chờ';
  bool error = false, ready = false, foreground = true, _busy = false;
  final List<String> log = [];
  final ValueNotifier<int?> frame = ValueNotifier(null);
  static const _textureChannel = MethodChannel('jp_jpc');
  _LocalTexture? _texture;
  int _textureEpoch = 0;
  bool _textureFailed = false;
  int _viewers = 0;
  bool _stopped = false, _pendingFrame = false, _pendingPip = false;
  bool get _showLocal => !_stopped && _viewers > 0 && BgKeep.active;
  bool get _showPip => !_stopped && Pip.wants(inst.id);

  void attachViewer() {
    if (_viewers++ == 0) scheduleMicrotask(resume);
  }

  void detachViewer() {
    if (_viewers == 0 || --_viewers != 0) return;
    scheduleMicrotask(() {
      if (!_stopped && _viewers == 0) {
        _releaseFrame();
      }
    });
  }

  Future<void> _closeTexture(int id) async {
    try {
      await _textureChannel.invokeMethod<void>('closeLocal', id);
    } catch (error) {
      _log('Texture iOS: $error');
    }
  }

  void _releaseFrame() {
    if (_nativeId != null) {
      _syncNativeView();
      return;
    }
    _textureEpoch++;
    final id = _texture?.id;
    if (id != null && !_stopped) {
      try {
        midp?.preserveNativeScreen();
      } catch (error) {
        _log('Texture iOS: $error');
      }
    }
    _texture = null;
    frame.value = null;
    _lastPresented = null;
    _presentRetryAt = 0;
    if (id != null) unawaited(_closeTexture(id));
  }
  bool get stopped => _stopped;
  late final EmuKeys keys = EmuKeys((key, phase) {
    if (_nativeId != null) {
      if (nativeScreen != null) {
        if (nativeScreenKeyTargets.isNotEmpty) nativeScreenKeyTargets.last(key, phase, null);
      } else {
        _nativeKey(Midp.keyCodeOf(key), phase);
      }
    } else {
      midp?.key(key, phase);
    }
  }, typeChar);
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
  static final Map<String, Future<void>> _rmsWrites = {};
  String get _rmsKey => '${inst.id}/${inst.jarId}';

  void _saveRms(Midp m) {
    _rmsT?.cancel();
    _rmsT = null;
    final data = jsonEncode(m.rmsExport());
    final key = _rmsKey;
    final write = (_rmsWrites[key] ?? Future<void>.value()).then((_) async {
      try {
        await RmsMigration.save(await _rmsFile(), data);
      } catch (e) {
        _log('RMS: $e');
      }
    });
    _rmsWrites[key] = write;
    unawaited(write.whenComplete(() {
      if (identical(_rmsWrites[key], write)) _rmsWrites.remove(key);
    }));
  }

  static const _nativeEnabled = bool.fromEnvironment('J2MEPLAY_MINIJVM');
  static final Map<String, Future<void>> _nativeDrain = {};
  int? _nativeId;
  Timer? _nativeTimer;
  bool _nativePolling = false;
  bool? _nativeVisible;
  final Set<int> _nativeHeld = {};
  final Set<void Function(String?, String, String?)> nativeScreenKeyTargets = {};
  Map<String, Object?>? nativeScreen;
  bool get hasMidpScreen => nativeScreen != null || midp?.form != null;

  void nativeScreenInput(int revision, String kind, int index, [String value = '']) {
    final id = _nativeId;
    if (id == null || _stopped || nativeScreen?['id'] != revision) return;
    final wire = '$revision\n$kind\n$index\n${value.replaceAll('\u0000', '')}';
    unawaited(_textureChannel.invokeMethod<bool>('nativeScreenInput', [id, wire])
        .then<void>((sent) {
      if (sent != true && !_stopped) _log('miniJVM: Không gửi được thao tác MIDP');
    }).catchError((Object error) => _log('miniJVM: $error')));
  }

  Future<bool> _startNative(File jar) async {
    if (!_nativeEnabled || !Platform.isIOS || inst.proxy != null) return false;
    await _nativeDrain[inst.id];
    if (_stopped) return true;
    await _rmsWrites[_rmsKey];
    if (_stopped) return true;
    final data = await EmuStore.nativeJarData(inst);
    await importNativeRms(await _rmsFile(), data);
    if (_stopped) return true;
    final id = await _textureChannel.invokeMethod<int>('startNative', {
      'jar': jar.path, 'save': data.path, 'width': inst.width,
      'height': inst.height, 'fps': inst.fps, 'sound': inst.sound,
    });
    if (id == null) return false;
    if (_stopped) {
      await _textureChannel.invokeMethod<void>('stopNative', id);
      return true;
    }
    _nativeId = id;
    _set('Xin chờ');
    _syncNativeView();
    _scheduleNativePoll();
    return true;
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
        final normal = exit == 0 && ready;
        _finish(normal ? 'Game đã thoát' : 'Không chạy được game bằng miniJVM ($exit)', err: !normal);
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
        if (await starting) return;
      } finally {
        if (identical(EmuRuntime._nativeStarts[inst.id], nativeStarted)) {
          EmuRuntime._nativeStarts.remove(inst.id);
        }
      }
      if (_stopped) return;
      final Uint8List bytes = await jarFile.readAsBytes();
      if (_stopped) return;
      await Glyphs.build();
      if (_stopped) return;
      final v = createVm(onLog: _log);
      v.props['microedition.platform'] = 'J2ME Play';
      v.props['microedition.encoding'] = 'UTF-8';
      v.props['microedition.configuration'] = 'CLDC-1.1';
      v.props['microedition.profiles'] = 'MIDP-2.0';
      v.mainThread = v.uiThread;
      vm = v;
      final info = loadJar(v, bytes);
      if (info.midletClass == null) {
        _finish('JAR không khai báo MIDlet-1 trong MANIFEST.', err: true);
        return;
      }
      final m = Midp(v, inst.width, inst.height, info.attrs);
      m.glyphProvider = Glyphs.get;
      m.install();
      midp = m;
      m.onExit = () => scheduleMicrotask(() => _finish('Game đã thoát'));
      m.onScreen = () { if (_showLocal) notifyListeners(); };
      _closeNet = installNet(m, inst.proxy);
      m.onFrame = _publish;
      m.onPaintFailed = () {
        _pendingFrame = false;
        _pendingPip = false;
        final texture = _texture;
        if (texture != null && frame.value == texture.id) {
          m.useNativeScreen(texture.readInto);
        }
      };
      m.drawCanvasDirect = (draw) {
        final texture = _texture;
        if (texture == null || !_showLocal || _showPip || _busy ||
            !_canPresent || m.form != null) {
          return null;
        }
        final direct = texture.paint(m, draw);
        if (direct == true) {
          m.useNativeScreen(texture.readInto);
          _pendingFrame = false;
          _didPresent(texture.id);
        }
        return direct;
      };
      m.presentGameCanvas = (surface) {
        final texture = _texture;
        if (texture == null || !_showLocal || _showPip || _busy ||
            !_canPresent || m.form != null) {
          return false;
        }
        final px = surface.px;
        try {
          if (!texture.upload(px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes),
              m.width * 4, m.height)) {
            return false;
          }
          m.useNativeScreen(texture.readInto);
          _pendingFrame = false;
          _didPresent(texture.id);
          return true;
        } catch (error) {
          _textureFailed = true;
          _releaseFrame();
          _log('Texture iOS: $error');
          _set('Không hiển thị được game qua texture', err: true);
          return false;
        }
      };
      m.hasFrameConsumer = () => _showLocal || _showPip;
      await _rmsWrites[_rmsKey];
      if (_stopped) return;
      final previousLoad = _rmsLoads[inst.id] ?? Future<void>.value();
      final loading = previousLoad.then((_) async {
        if (_stopped) return;
        final rms = await RmsMigration.load(await _rmsFile());
        if (!_stopped) m.rmsImport(rms);
      });
      final drained = loading.then<void>((_) {}, onError: (Object _, StackTrace __) {});
      _rmsLoads[inst.id] = drained;
      try {
        await loading;
      } finally {
        if (identical(_rmsLoads[inst.id], drained)) _rmsLoads.remove(inst.id);
      }
      if (_stopped) {
        m.destroy();
        v.stop();
        return;
      }
      m.onRmsChanged = () {
        _rmsT?.cancel();
        _rmsT = Timer(const Duration(milliseconds: 800), () => _saveRms(m));
      };
      _set('Đang khởi động ${info.midletName ?? 'game'}…');
      try {
        final mid = v.newInstance(info.midletClass!);
        unawaited(v.runScheduler());
        m.start(mid);
      } on JavaThrow catch (e) {
        _finish('Không khởi động được game: ${v.jtoString(e.obj)}', err: true);
        return;
      }
      m.onWork = _scheduleTick;
      _scheduleTick();
      ready = true;
      _set('Đang chạy');
    } catch (e) {
      if (!_stopped) _finish('Không mở được game: $e', err: true);
    }
  }

  void _scheduleTick() {
    final m = midp;
    if (_stopped || m == null || _timer != null) return;
    final localPending = _pendingFrame && !_busy && _showLocal && !_textureFailed;
    final pipPending = _pendingPip && !_busy && _showPip;
    final tickPending = m.needsTick || pipPending;
    if (!tickPending && !localPending) return;

    // A frame already composed must not wait for the next paint tick.
    final due = localPending
        ? (tickPending ? math.min(_presentDue, _nextTick) : _presentDue)
        : _nextTick;
    final remaining = due - _frameClock.elapsedMicroseconds;
    final delay = Duration(milliseconds: remaining > 0 ? (remaining + 999) ~/ 1000 : 0);
    _timer = Timer(delay, () {
      final now = _frameClock.elapsedMicroseconds;
      try {
        if (now >= _nextTick) {
          final interval = _frameInterval;
          _nextTick = now - _nextTick >= interval ? now + interval : _nextTick + interval;
          if (m.needsTick) m.tick();
        }
        if (_pendingFrame && !_busy && _showLocal && !_textureFailed && _canPresent) {
          _publish();
        } else if (_pendingPip && !_busy && _showPip && Pip.canSend) {
          _publish(pipOnly: true);
        }
      } finally {
        _timer = null;
        _scheduleTick();
      }
    });
  }

  void _publish({bool pipOnly = false}) {
    final m = midp;
    if (m == null || !m.hasCompleteScreen || (!_showLocal && !_showPip)) {
      _pendingFrame = false;
      _pendingPip = false;
      return;
    }
    if (_busy) {
      if (!pipOnly && _showLocal) _pendingFrame = true;
      if (_showPip) _pendingPip = true;
      return;
    }
    final needsLocal = _showLocal && !_textureFailed && !pipOnly;
    final local = needsLocal && _canPresent;
    final pip = _showPip && Pip.canSend;
    _pendingPip = _showPip && !pip;
    if (!pipOnly) _pendingFrame = needsLocal && !local;
    if (_pendingPip || _pendingFrame) _scheduleTick();
    if (!local && !pip) return;
    final w = m.width, h = m.height, px = m.screen.px;
    // MIDP pixels are already BGRA on iOS.
    final bytes = px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes);
    if (pip) unawaited(Pip.send(inst.id, Uint8List.fromList(bytes), w, h, bgra: true));
    if (!local) return;
    _busy = true;
    unawaited(_presentTexture(m, bytes));
  }

  Future<void> _presentTexture(Midp m, Uint8List bytes) async {
    final epoch = _textureEpoch;
    try {
      var texture = _texture;
      if (texture == null) {
        final info = await _textureChannel.invokeListMethod<int>('createLocal', [m.width, m.height]);
        if (info == null || info.length != 5 || info[0] < 0 ||
            info.skip(1).any((address) => address == 0)) {
          if (info != null && info.isNotEmpty && info.first >= 0) {
            await _closeTexture(info.first);
          }
          throw StateError('Không tạo được texture iOS');
        }
        if (!_showLocal || epoch != _textureEpoch) {
          await _closeTexture(info.first);
          return;
        }
        texture = _texture = _LocalTexture(info);
        if (!m.hasCompleteScreen) return;
        // Re-read the framebuffer after asynchronous texture creation.
        final px = m.screen.px;
        bytes = px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes);
      }
      if (texture.upload(bytes, m.width * 4, m.height)) {
        _didPresent(texture.id);
      } else {
        // A busy pixel-buffer pool must not turn a late frame into a polling loop.
        _presentRetryAt = _frameClock.elapsedMicroseconds + 4000;
        _pendingFrame = true;
      }
    } catch (error) {
      if (epoch == _textureEpoch) {
        _textureFailed = true;
        _releaseFrame();
        _pendingFrame = false;
        _log('Texture iOS: $error');
        _set('Không hiển thị được game qua texture', err: true);
      }
    } finally {
      _busy = false;
      _scheduleTick();
    }
  }

  void _didPresent(int id) {
    _lastPresented = _frameClock.elapsedMicroseconds;
    _presentRetryAt = 0;
    frame.value = id;
    if (error && ready) _set('Đang chạy');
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
    final m = midp;
    if (m == null || _stopped || !m.hasCompleteScreen) return;
    final pixels = m.screen.px;
    await Pip.send(inst.id, Uint8List.fromList(
      pixels.buffer.asUint8List(pixels.offsetInBytes, pixels.lengthInBytes),
    ), m.width, m.height, bgra: true);
  }

  void resume() {
    if (_nativeId != null) {
      _syncNativeView();
      return;
    }
    if (!_showLocal && !_showPip) return;
    if (_showLocal) {
      _textureFailed = false;
      notifyListeners();
    }
    _publish();
  }

  void suspendView() {
    if (_stopped) return;
    _releaseFrame();
  }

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
    midp?.pointer(phase, x, y);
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
    midp?.typeChar(ch);
  }

  Future<void> saveShot() async {
    if (_stopped || frame.value == null || nativeScreen != null) return;
    try {
      final native = _nativeId;
      final Uint8List bytes;
      final int width;
      final int height;
      if (native != null) {
        final pixels = await _textureChannel.invokeMethod<Uint8List>('nativePixels', native);
        if (pixels == null || _stopped || _nativeId != native) return;
        bytes = pixels;
        width = inst.width;
        height = inst.height;
      } else {
        final m = midp;
        if (m == null || !m.hasCompleteScreen) return;
        final px = m.screen.px;
        bytes = Uint8List.fromList(px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes));
        width = m.width;
        height = m.height;
      }
      final png = await compute(_encodeShot, (bytes: bytes, width: width, height: height));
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
    _timer?.cancel();
    _timer = null;
    _closeNet?.call();
    _closeNet = null;
    if (_rmsT != null && midp != null) _saveRms(midp!);
    midp?.destroy();
    vm?.stop();
    vm = null;
    midp = null;
    ready = false;
    _pendingFrame = false;
    _pendingPip = false;
    _releaseFrame();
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
        await EmuSession._rmsLoads[inst.id];
        await EmuSession._rmsWrites['${inst.id}/${inst.jarId}'];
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
