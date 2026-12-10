import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:crypto/crypto.dart';

import '../game/connection.dart';
import '../game/jpc.dart';
import '../jvm/jar.dart';
import '../jvm/midp.dart';
import '../jvm/vm.dart';
import 'core.dart';
import 'glyphs.dart';
import 'net.dart';
import 'keepalive.dart';
import 'pip.dart';
import 'store.dart';

/// Phím ảo gửi vào game local (nối với Canvas MIDP ở giai đoạn sau).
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

/// Một giả lập đang chạy: VM + MIDP + khung hình. Giữ trong [EmuRuntime] nên vẫn chạy khi thoát màn hình game ("chạy ẩn").
class EmuSession extends ChangeNotifier {
  final LocalInstance inst;
  Vm? vm;
  Midp? midp;
  Timer? _timer, _rmsT;
  VoidCallback? _closeNet;
  String status = 'Xin chờ';
  bool error = false, ready = false, foreground = true, _busy = false;
  final List<String> log = [];
  final ValueNotifier<ui.Image?> frame = ValueNotifier(null);
  int _viewers = 0;
  bool _stopped = false, _pendingFrame = false, _pendingPip = false;
  bool? _coreVisible;
  bool _coreVisibilitySupported = false;
  Uint8List? _pixelBuffer;
  bool get _showLocal => !_stopped && _viewers > 0 && BgKeep.active;
  bool get _showPip => !_stopped && Pip.wants(inst.id);

  void attachViewer() {
    if (_viewers++ == 0) scheduleMicrotask(resume);
  }

  void detachViewer() {
    if (_viewers == 0 || --_viewers != 0) return;
    scheduleMicrotask(() {
      if (_viewers == 0) {
        _replaceFrame(null);
        if (!_busy) _pixelBuffer = null;
      }
    });
  }

  void _replaceFrame(ui.Image? image) {
    final old = frame.value;
    frame.value = image;
    // RawImage giữ handle clone riêng trong render object.
    old?.dispose();
  }
  // Lõi C (thử nghiệm): khung hình JPC1 do native/jvmcore phát, vẽ bằng JpcRenderer của phiên thuê.
  JvmCore? _core;
  JpcRenderer? _rend;
  bool _coreMode = false, _pumping = false, _dirtyC = false, _coreEnded = false;
  bool get coreMode => _coreMode;
  late final EmuKeys keys = EmuKeys((k, ph) {
    if (_coreMode) {
      _coreKey(k, ph);
    } else {
      midp?.key(k, ph);
    }
  });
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
        await (await _rmsFile()).writeAsString(data);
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
      if (JvmCore.enabled && await _startCore(jar.first.id, bytes)) return;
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
      m.onExit = () => scheduleMicrotask(() => _finish('Game đã thoát'));
      m.onScreen = notifyListeners;
      _closeNet = installNet(m, inst.proxy);
      m.onFrame = _publish;
      try {
        await _rmsWrites[_rmsKey];
        final f = await _rmsFile();
        if (await f.exists()) m.rmsImport(jsonDecode(await f.readAsString()) as Map<String, dynamic>);
      } catch (_) {}
      if (_stopped) {
        m.destroy();
        v.stop();
        return;
      }
      m.onRmsChanged = () {
        _rmsT?.cancel();
        _rmsT = Timer(const Duration(milliseconds: 800), () => _saveRms(m));
      };
      midp = m;
      _set('Đang khởi động ${info.midletName ?? 'game'}…');
      try {
        final mid = v.newInstance(info.midletClass!);
        unawaited(v.runScheduler());
        m.start(mid);
      } on JavaThrow catch (e) {
        _finish('Không khởi động được game: ${v.jtoString(e.obj)}', err: true);
        return;
      }
      final ms = inst.fps <= 0 ? 16 : (1000 ~/ inst.fps).clamp(8, 100);
      _timer = Timer.periodic(Duration(milliseconds: ms), (_) {
        m.tick();
        if (_pendingFrame && !_busy) {
          _publish();
        } else if (_pendingPip && !_busy && Pip.canSend) {
          _publish(pipOnly: true);
        }
      });
      ready = true;
      _set('Đang chạy');
    } catch (e) {
      if (!_stopped) _finish('Không mở được game: $e', err: true);
    }
  }

  // ---------------- lõi C ----------------
  Future<bool> _startCore(String jarId, Uint8List bytes) async {
    final core = JvmCore.get();
    if (core == null) {
      _log('Lõi C không có trong bản này, dùng bộ thông dịch Dart');
      return false;
    }
    try {
      _set('Đang giải nén JAR…');
      final base = (await EmuStore.instanceDir(inst.id)).path;
      if (_stopped) return false;
      final prep = await prepareJar(bytes, '$base/core_$jarId', sha256.convert(bytes).toString());
      if (_stopped) return false;
      if (prep == null) {
        _log('JAR cần mạng hoặc thiếu MIDlet-1, dùng bộ thông dịch Dart');
        return false;
      }
      final rms = '$base/rms_core_$jarId';
      final rc = core.start(prep.dir, prep.midlet, rms, inst.width, inst.height);
      if (rc != 0) {
        _log('Lõi C đang bận với giả lập khác, dùng bộ thông dịch Dart');
        return false;
      }
      _core = core;
      _rend = JpcRenderer();
      _coreMode = true;
      _coreVisible = null;
      _coreEnded = false;
      final ms = inst.fps <= 0 ? 16 : (1000 ~/ inst.fps).clamp(8, 100);
      _timer = Timer.periodic(Duration(milliseconds: ms), (_) => _pumpCore());
      ready = true;
      _set('Đang chạy (lõi C)');
      return true;
    } catch (e) {
      _log('Lõi C lỗi: $e');
      _timer?.cancel();
      _releaseCore();
      _coreMode = false;
      return false;
    }
  }

  Future<void> _pumpCore() async {
    final core = _core, r = _rend;
    if (core == null || r == null || _pumping) return;
    _pumping = true;
    try {
      if (_stopped) return;
      final show = _showLocal || _showPip;
      if (_coreVisible != show) {
        _coreVisibilitySupported = core.setVisible(show);
        if (show && !_coreVisibilitySupported) core.refresh();
        _coreVisible = show;
      }
      var any = false;
      for (var i = 0; i < 48 && (show || !_coreVisibilitySupported); i++) {
        final d = core.poll();
        if (d == null) break;
        if (!show) continue; // khi mở lại sẽ yêu cầu keyframe
        try {
          await r.renderFrame(d, false);
          if (_stopped) return;
          any = true;
        } catch (e) {
          _log('JPC lỗi: $e');
          core.refresh();
        }
      }
      if (any) {
        _pendingPip = _showPip;
        _presentCore();
      } else if (!_busy && (_dirtyC || (_showPip && _pendingPip && Pip.canSend))) {
        _presentCore(pipOnly: !_dirtyC);
      }
      final st = core.status;
      if (st == -1 && !_coreEnded) {
        _coreEnded = true;
        _finish('Lõi C dừng: ${core.error}', err: true);
      } else if (st == 2 && !_coreEnded) {
        _coreEnded = true;
        _finish('Game đã thoát');
      }
    } finally {
      _pumping = false;
      if (_stopped) _releaseCore();
    }
  }

  Future<void> _presentCore({bool pipOnly = false}) async {
    final r = _rend;
    if (r == null) return;
    if (_busy) {
      if (!pipOnly) _dirtyC = true;
      return;
    }
    _busy = true;
    try {
      final fb = r.fb;
      if (fb != null && _showPip && Pip.canSend) {
        _pendingPip = false;
        Pip.send(Uint8List.fromList(fb.buffer.asUint8List()), r.width, r.height);
      }
      _dirtyC = false;
      if (pipOnly || !_showLocal) return;
      final img = await r.snapshot();
      if (img == null) return;
      if (_showLocal) {
        _replaceFrame(img);
      } else {
        img.dispose();
      }
    } finally {
      _busy = false;
      if (_dirtyC && _coreMode && _showLocal) {
        _dirtyC = false;
        _presentCore();
      }
    }
  }

  void _coreKey(String k, String phase) {
    final code = Midp.keyCodeOf(k);
    if (code == 0) return;
    if (phase == 'press') {
      _core?.key(0, code);
      _core?.key(1, code);
    } else {
      _core?.key(phase == 'down' ? 0 : 1, code);
    }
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
    if (!local && !pip) {
      return;
    }
    if (!pipOnly) _pendingFrame = false;
    final w = m.width, h = m.height, px = m.screen.px;
    // Bộ đệm riêng cho decode; không ghi lại trong lúc decode đang chạy.
    final out = _pixelBuffer ??= Uint8List(w * h * 4);
    // Màn MIDP luôn đục (nền trắng, các phép vẽ giữ alpha 255).
    // ARGB 32-bit trên iOS little-endian có sẵn thứ tự byte BGRA.
    out.setRange(0, out.length, px.buffer.asUint8List(px.offsetInBytes, px.lengthInBytes));
    if (pip) Pip.send(Uint8List.fromList(out), w, h, bgra: true);
    if (!local) return;
    _busy = true;
    ui.decodeImageFromPixels(out, w, h, ui.PixelFormat.bgra8888, (img) {
      _busy = false;
      if (_showLocal) {
        _replaceFrame(img);
      } else {
        img.dispose();
        _pixelBuffer = null;
      }
    });
  }

  void resume() {
    if (!_showLocal && !_showPip) return;
    if (_coreMode) {
      _pendingPip = _showPip;
      if (!_pumping) _core?.refresh();
      return;
    }
    _publish();
  }

  void suspendView() {
    if (_stopped) return;
    _replaceFrame(null);
    if (!_busy && !_showPip) _pixelBuffer = null;
  }

  void pointer(String phase, int x, int y) {
    if (_coreMode) {
      _core?.pointer(phase == 'down' ? 0 : (phase == 'up' ? 1 : 2), x, y);
      return;
    }
    midp?.pointer(phase, x, y);
  }

  void typeChar(String ch) {
    if (_coreMode) {
      if (ch.isEmpty) return;
      final c = ch.codeUnitAt(0);
      _core?.key(0, c);
      _core?.key(1, c);
      return;
    }
    midp?.typeChar(ch);
  }

  Future<void> saveShot() async {
    final img = frame.value?.clone();
    if (img == null) return;
    try {
      final bd = await img.toByteData(format: ui.ImageByteFormat.png);
      if (bd != null) { await (await EmuStore.shot(inst.id)).writeAsBytes(bd.buffer.asUint8List()); EmuRuntime.changed.value++; }
    } catch (_) {
    } finally {
      img.dispose();
    }
  }

  void stop() => _finish('Đã dừng');

  void _releaseCore() {
    _core?.stop();
    _core = null;
    _rend?.close();
    _rend = null;
  }

  void _finish(String message, {bool err = false}) {
    if (_stopped) return;
    _stopped = true;
    _timer?.cancel();
    _timer = null;
    _closeNet?.call();
    _closeNet = null;
    if (_rmsT != null && midp != null) _saveRms(midp!);
    if (_coreMode) {
      _coreMode = false;
      if (!_pumping) _releaseCore();
    }
    midp?.destroy();
    vm?.stop();
    vm = null;
    midp = null;
    ready = false;
    _pendingFrame = false;
    _pendingPip = false;
    _pixelBuffer = null;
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
