import 'dart:io';

import 'package:flutter/services.dart';
import 'package:jp_pip/jp_pip.dart';

/// Hình trong hình (PiP) cho giả lập: đẩy khung hình của giả lập đang chọn vào cửa sổ PiP của iOS.
class Pip {
  static const _renderer = MethodChannel('jp_jpc');
  static String target = '';
  static int? _textureId;
  static void Function()? _onRelease;
  static int _last = 0;
  static bool _ready = false;
  static bool _sending = false;
  static Future<void> _operations = Future<void>.value();
  static bool get canSend => _ready && _textureId == null && !_sending &&
      DateTime.now().millisecondsSinceEpoch - _last >= 66;

  static bool wants(String id) => _ready && id == target;

  // Các thao tác setup/stop phải hoàn tất theo đúng thứ tự gọi.
  static Future<T> _enqueue<T>(Future<T> Function() operation) {
    final result = _operations.then((_) => operation());
    _operations = result.then<void>((_) {}, onError: (Object _, StackTrace __) {});
    return result;
  }

  static void init() {
    if (!Platform.isIOS) return;
    JpPip.onStopped(() {
      final id = target;
      _enqueue(() async {
        if (target == id && _ready && !await JpPip.isActive()) {
          await _release(id);
        }
      });
    });
  }

  /// Mở PiP từ nút bấm sau khi đã gửi khung hình của đúng phiên.
  static Future<bool> open(
    String id,
    Future<void> Function() prime, {
    void Function()? onRelease,
  }) => _enqueue(() async {
    if (!Platform.isIOS) return false;
    if (_ready && target == id && await JpPip.isActive()) return true;
    if (_ready) await _release(target);
    if (!await JpPip.setup()) return false;
    target = id;
    _onRelease = onRelease;
    _ready = true;
    _last = 0;
    try {
      await prime();
      if (await JpPip.start()) return true;
    } catch (_) {
      // Phiên có thể đóng trong lúc lấy khung hình.
    }
    await _release(id);
    return false;
  });

  static Future<void> release(String id) => _enqueue(() => _release(id));

  static Future<void> _release(String id) async {
    if (target != id) return;
    target = '';
    _ready = false;
    _textureId = null;
    final onRelease = _onRelease;
    _onRelease = null;
    onRelease?.call();
    await JpPip.dispose();
  }

  static Future<void> useTexture(String id, int? textureId) async {
    if (!wants(id) || _textureId == textureId) return;
    _textureId = textureId;
    try {
      await JpPip.selectTexture(textureId);
      if (textureId != null && wants(id) && _textureId == textureId) {
        await _renderer.invokeMethod<void>('primePipTexture', textureId);
      }
    } catch (_) {
      if (wants(id) && _textureId == textureId) _textureId = null;
      rethrow;
    }
  }

  static Future<void> send(String id, Uint8List pixels, int w, int h,
      {bool bgra = false}) async {
    if (!wants(id) || !canSend) return;
    _last = DateTime.now().millisecondsSinceEpoch;
    _sending = true;
    try {
      await JpPip.frame(pixels, w, h, bgra: bgra);
    } finally {
      _sending = false;
    }
  }
}
