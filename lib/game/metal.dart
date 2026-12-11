import 'dart:io';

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
      List<({Uint8List data, bool discard})> frames, bool present) async {
    final r = await _channel.invokeListMethod<Object?>('render', [
      id,
      [
        for (final frame in frames) [frame.data, frame.discard]
      ],
      present,
    ]);
    if (r == null) throw StateError('JPC1 Metal render failed');
    return (
      width: r[0] as int,
      height: r[1] as int,
      presented: r[2] == true,
    );
  }

  Future<({int width, int height, Uint8List pixels})?> pipFrame() async {
    final frame = await _channel.invokeListMethod<Object?>('pipFrame', id);
    if (frame == null) return null;
    return (width: frame[0] as int, height: frame[1] as int,
        pixels: frame[2] as Uint8List);
  }

  Future<void> close() async {
    try {
      await _channel.invokeMethod<void>('close', id);
    } catch (_) {}
  }
}
