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
  static bool _sending = false;
  static Future<void> _operations = Future<void>.value();
  static bool get canSend => _ready && !_sending &&
      DateTime.now().millisecondsSinceEpoch - _last >= 66;

  static bool wants(String id) => enabled && Platform.isIOS && id == target;

  // Các thao tác setup/stop/focus phải hoàn tất theo đúng thứ tự gọi.
  static Future<T> _enqueue<T>(Future<T> Function() operation) {
    final result = _operations.then((_) => operation());
    _operations = result.then<void>((_) {}, onError: (Object _, StackTrace __) {});
    return result;
  }

  static Future<void> load() async {
    if (!Platform.isIOS) return;
    final p = await SharedPreferences.getInstance();
    enabled = p.getBool('pip') ?? false;
  }

  /// Bật/tắt. Trả về false nếu thiết bị không hỗ trợ.
  static Future<bool> set(bool v, String id) => _enqueue(() async {
    if (!Platform.isIOS) return false;
    if (v) {
      final ok = await JpPip.setup(auto: true);
      if (!ok) return false;
      _ready = true;
      target = id;
      _last = 0;
    } else {
      _ready = false;
      await JpPip.stop();
      await JpPip.dispose();
    }
    enabled = v;
    final p = await SharedPreferences.getInstance();
    await p.setBool('pip', v);
    return true;
  });

  /// Đặt giả lập mà PiP sẽ hiển thị (giả lập vừa mở).
  static Future<void> focus(String id) => _enqueue(() async {
    if (!Platform.isIOS) return;
    if (target != id) _last = 0;
    target = id;
    if (enabled && !_ready) _ready = await JpPip.setup(auto: true);
  });

  static void send(Uint8List pixels, int w, int h, {bool bgra = false}) async {
    if (!canSend) return;
    _last = DateTime.now().millisecondsSinceEpoch;
    _sending = true;
    try {
      await JpPip.frame(pixels, w, h, bgra: bgra);
    } catch (_) {
      // PiP có thể bị đóng từ iOS trong lúc gửi khung hình.
    } finally {
      _sending = false;
    }
  }

  static Future<bool> startNow() => _enqueue(() async {
    if (!enabled || !_ready) return false;
    return JpPip.start();
  });
}
