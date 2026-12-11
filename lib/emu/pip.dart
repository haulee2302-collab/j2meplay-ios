import 'dart:io';
import 'dart:typed_data';

import 'package:jp_pip/jp_pip.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Hình trong hình (PiP) cho giả lập: đẩy khung hình của giả lập đang chọn vào cửa sổ PiP của iOS.
class Pip {
  static bool enabled = false;
  static String target = '';
  static int _last = 0;
  static bool _ready = false;
  static bool _automatic = false;
  static bool _sending = false;
  static Future<void> _operations = Future<void>.value();
  static bool get canSend => _ready && !_sending &&
      DateTime.now().millisecondsSinceEpoch - _last >= 66;

  static bool wants(String id) => _ready && id == target;

  // Các thao tác setup/stop/focus phải hoàn tất theo đúng thứ tự gọi.
  static Future<T> _enqueue<T>(Future<T> Function() operation) {
    final result = _operations.then((_) => operation());
    _operations = result.then<void>((_) {}, onError: (Object _, StackTrace __) {});
    return result;
  }

  static Future<void> load() async {
    if (!Platform.isIOS) return;
    JpPip.onStopped(() {
      final id = target;
      _enqueue(() async {
        if (target == id && !_automatic && !await JpPip.isActive()) {
          await _release(id);
        }
      });
    });
    final p = await SharedPreferences.getInstance();
    enabled = p.getBool('pip') ?? false;
  }

  /// Mở PiP từ nút bấm sau khi đã gửi khung hình của đúng phiên.
  static Future<bool> open(
    String id,
    Future<void> Function() prime, {
    bool auto = false,
  }) => _enqueue(() async {
    if (!Platform.isIOS || !await JpPip.setup(auto: auto)) return false;
    target = id;
    _ready = true;
    _automatic = auto;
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
    _automatic = false;
    await JpPip.dispose();
  }

  /// Đặt giả lập mà PiP sẽ hiển thị khi đã bật chế độ tự động.
  static Future<void> focus(String id) => _enqueue(() async {
    if (!Platform.isIOS || !enabled || (_ready && !_automatic)) return;
    if (target != id) _last = 0;
    target = id;
    if (!_ready) _ready = await JpPip.setup(auto: true);
    _automatic = _ready;
  });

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
