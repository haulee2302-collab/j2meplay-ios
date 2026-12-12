import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';

import '../game/connection.dart';
import '../jvm/jar.dart';
import '../jvm/midp.dart';
import '../jvm/vm.dart';
import 'glyphs.dart';
import 'net.dart';
import 'keepalive.dart';
import 'pip.dart';
import 'rms_migration.dart';
import 'store.dart';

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
  int get _frameInterval => inst.fps <= 0 ? 16000 : (1000000 ~/ inst.fps).clamp(8000, 100000);
  static final Map<String, Future<void>> _rmsLoads = {};
  static final Map<String, Future<void>> _shotWrites = {};
  VoidCallback? _closeNet;
  String status = 'Xin chờ';
  bool error = false, ready = false, foreground = true, _busy = false;
  final List<String> log = [];
  final ValueNotifier<ui.Image?> frame = ValueNotifier(null);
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
        _replaceFrame(null);
      }
    });
  }

  void _replaceFrame(ui.Image? image) {
    final old = frame.value;
    frame.value = image;
    // RawImage giữ handle clone riêng trong render object.
    old?.dispose();
  }
  bool get stopped => _stopped;
  late final EmuKeys keys = EmuKeys((k, ph) => midp?.key(k, ph), typeChar);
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

  Future<void> start() async {
    try {
      await EmuRuntime._clears[inst.id];
      if (_stopped) return;
      _set('Đang chuẩn bị game…');
      final jars = await EmuStore.listJars();
      if (_stopped) return;
      final jar = jars.where((j) => j.id == inst.jarId).toList();
      if (jar.isEmpty) {
        _finish('Chưa chọn file JAR. Hãy mở Kho JAR để chọn game.', err: true);
        return;
      }
      final Uint8List bytes = await (await EmuStore.jarFile(jar.first.id)).readAsBytes();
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
    final localPending = _pendingFrame && !_busy && (_showLocal || _showPip);
    final pipPending = _pendingPip && !_busy && _showPip;
    if (!m.needsTick && !localPending && !pipPending) return;
    final remaining = _nextTick - _frameClock.elapsedMicroseconds;
    _timer = Timer(Duration(microseconds: remaining > 0 ? remaining : 0), () {
      final now = _frameClock.elapsedMicroseconds;
      final interval = _frameInterval;
      // Keep the active cadence even if a callback runs a little late.
      _nextTick = now - _nextTick >= interval ? now + interval : _nextTick + interval;
      try {
        if (m.needsTick) m.tick();
        if (_pendingFrame && !_busy) {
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
    if (m == null || (!_showLocal && !_showPip)) {
      _pendingFrame = false;
      _pendingPip = false;
      return;
    }
    if (_busy) {
      _pendingFrame = true;
      return;
    }
    final local = _showLocal && !pipOnly;
    final pip = _showPip && Pip.canSend;
    _pendingPip = _showPip && !pip;
    if (_pendingPip) _scheduleTick();
    if (!local && !pip) {
      return;
    }
    if (!pipOnly) _pendingFrame = false;
    final w = m.width, h = m.height, px = m.screen.px;
    // Flutter snapshots these BGRA bytes into its immutable buffer.
    final bytes = px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes);
    if (pip) unawaited(Pip.send(inst.id, Uint8List.fromList(bytes), w, h, bgra: true));
    if (!local) return;
    _busy = true;
    ui.decodeImageFromPixels(bytes, w, h, ui.PixelFormat.bgra8888, (img) {
      _busy = false;
      if (_showLocal) {
        _replaceFrame(img);
      } else {
        img.dispose();
      }
      _scheduleTick();
    });
  }

  Future<void> primePip() async {
    final m = midp;
    if (m == null || _stopped) return;
    final pixels = m.screen.px;
    await Pip.send(inst.id, Uint8List.fromList(
      pixels.buffer.asUint8List(pixels.offsetInBytes, pixels.lengthInBytes),
    ), m.width, m.height, bgra: true);
  }

  void resume() {
    if (!_showLocal && !_showPip) return;
    if (_showLocal) notifyListeners();
    _publish();
  }

  void suspendView() {
    if (_stopped) return;
    _replaceFrame(null);
  }

  void pointer(String phase, int x, int y) {
    midp?.pointer(phase, x, y);
  }

  void typeChar(String ch) {
    midp?.typeChar(ch);
  }

  Future<void> saveShot() async {
    final img = frame.value?.clone();
    if (img == null) return;
    try {
      final bd = await img.toByteData(format: ui.ImageByteFormat.png);
      if (bd == null || _stopped || EmuRuntime._clears.containsKey(inst.id)) return;
      final id = inst.id;
      final previous = _shotWrites[id];
      final write = (previous ?? Future<void>.value()).then((_) async {
        await (await EmuStore.shot(id)).writeAsBytes(bd.buffer.asUint8List());
      }).catchError((Object e) => _log('Ảnh chụp: $e'));
      _shotWrites[id] = write;
      await write;
      if (identical(_shotWrites[id], write)) _shotWrites.remove(id);
      EmuRuntime.changed.value++;
    } catch (_) {
    } finally {
      img.dispose();
    }
  }

  void stop() => _finish('Đã dừng');

  void _finish(String message, {bool err = false}) {
    if (_stopped) return;
    _stopped = true;
    unawaited(Pip.release(inst.id));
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
    _replaceFrame(null);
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

  static Future<void> clearData(LocalInstance inst) => _clears.putIfAbsent(inst.id, () {
    return Future<void>.microtask(() async {
      close(inst.id);
      try {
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
