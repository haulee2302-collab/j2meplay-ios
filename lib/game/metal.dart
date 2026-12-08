import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/services.dart';

/// Native texture của một viewer. Mỗi frame được áp theo thứ tự trên
/// hàng đợi render riêng, ngoài UI isolate.
class JpcMetal {
  static const _channel = MethodChannel('jp_jpc');
  static const enabled = bool.fromEnvironment('JPC_METAL', defaultValue: true);
  final int id;

  JpcMetal._(this.id);

  static Future<JpcMetal?> create() async {
    if (!Platform.isIOS || !enabled) return null;
    final id = await _channel.invokeMethod<int>('create');
    // Flutter iOS có thể cấp ID 0 cho texture đầu tiên.
    return id == null ? null : JpcMetal._(id);
  }

  Future<({int width, int height, bool presented})> render(
      Uint8List data, bool discard, bool present) async {
    final r = await _channel.invokeMapMethod<String, dynamic>('render', {
      'id': id, 'data': data, 'discard': discard, 'present': present,
    });
    if (r == null) throw StateError('JPC1 Metal render failed');
    return (
      width: r['width'] as int,
      height: r['height'] as int,
      presented: r['presented'] == true,
    );
  }

  Future<void> close() async {
    try {
      await _channel.invokeMethod<void>('close', id);
    } catch (_) {}
  }
}
