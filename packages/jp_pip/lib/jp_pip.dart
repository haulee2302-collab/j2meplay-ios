import 'dart:typed_data';

import 'package:flutter/services.dart';

/// Cầu nối tới AVPictureInPictureController (iOS 15+).
class JpPip {
  static const MethodChannel _ch = MethodChannel('jp_pip');

  static Future<String?> appVersion() async {
    try {
      return await _ch.invokeMethod<String>('appVersion');
    } catch (_) {
      return null;
    }
  }

  static Future<bool> supported() async {
    try {
      return (await _ch.invokeMethod<bool>('supported')) ?? false;
    } catch (_) {
      return false;
    }
  }

  /// [auto]: tự vào hình-trong-hình khi người dùng rời app.
  static Future<bool> setup({bool auto = true}) async {
    try {
      return (await _ch.invokeMethod<bool>('setup', {'auto': auto})) ?? false;
    } catch (_) {
      return false;
    }
  }

  static Future<void> frame(Uint8List pixels, int w, int h, {bool bgra = false}) async {
    try {
      await _ch.invokeMethod('frame', {'data': pixels, 'w': w, 'h': h, 'bgra': bgra});
    } catch (_) {}
  }

  static void onStopped(void Function() callback) {
    _ch.setMethodCallHandler((call) async {
      if (call.method == 'didStop') callback();
    });
  }

  static Future<bool> isActive() async {
    try {
      return await _ch.invokeMethod<bool>('isActive') ?? false;
    } catch (_) {
      return false;
    }
  }

  static Future<bool> start() async {
    try {
      return (await _ch.invokeMethod<bool>('start')) ?? false;
    } catch (_) {
      return false;
    }
  }

  static Future<void> stop() async {
    try {
      await _ch.invokeMethod('stop');
    } catch (_) {}
  }

  static Future<void> dispose() async {
    try {
      await _ch.invokeMethod('dispose');
    } catch (_) {}
  }

  /// Giữ app chạy nền bằng định vị độ chính xác thấp (hiện biểu tượng định vị ở thanh trạng thái).
  static Future<void> locStart() async {
    try {
      await _ch.invokeMethod('locStart');
    } catch (_) {}
  }

  static Future<void> locStop() async {
    try {
      await _ch.invokeMethod('locStop');
    } catch (_) {}
  }

  /// Thông báo cục bộ (thay thế thông báo cũ). Chỉ hiện khi app ở nền.
  static Future<void> notify(String title, String body) async {
    try {
      await _ch.invokeMethod('notify', {'title': title, 'body': body});
    } catch (_) {}
  }

  static Future<void> notifyClear() async {
    try {
      await _ch.invokeMethod('notifyClear');
    } catch (_) {}
  }
}
