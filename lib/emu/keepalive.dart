import 'dart:io';

import 'package:audioplayers/audioplayers.dart';
import 'package:flutter/widgets.dart';
import 'package:jp_pip/jp_pip.dart';

import 'session.dart';

/// Giữ app chạy khi chuyển sang app khác (iOS): phát âm thanh im lặng ở chế độ nền "audio"
/// trong lúc còn game chạy. Dừng ngay khi không còn game nào.
class BgKeep with WidgetsBindingObserver {
  static final BgKeep _i = BgKeep._();
  BgKeep._();

  /// App đang ở foreground? Khi false, giả lập không vẽ khung hình (iOS cấm dùng GPU nền).
  static bool active = true;

  AudioPlayer? _p;
  bool _on = false;
  bool _syncing = false, _syncAgain = false;

  static void init() {
    WidgetsBinding.instance.addObserver(_i);
    EmuRuntime.changed.addListener(_i._sync);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) {
    active = s == AppLifecycleState.resumed;
    _notice();
    for (final e in EmuRuntime.sessions.values) {
      if (active) {
        e.resume();
      } else {
        e.suspendView();
      }
    }
    _sync();
  }

  /// Thông báo "J2ME Play đang chạy" ở màn hình khoá / Trung tâm thông báo khi app ở nền.
  void _notice() {
    if (!Platform.isIOS) return;
    final list = EmuRuntime.sessions.values.toList();
    if (active || list.isEmpty) {
      JpPip.notifyClear();
      return;
    }
    final names = [for (final e in list) e.inst.name].join(', ');
    JpPip.notify('J2ME Play đang chạy', '${list.length} giả lập chạy ẩn: $names');
  }

  Future<void> _sync() async {
    _notice();
    if (!Platform.isIOS) return;
    if (_syncing) {
      _syncAgain = true;
      return;
    }
    _syncing = true;
    try {
      do {
        _syncAgain = false;
        await _syncAudio();
      } while (_syncAgain);
    } finally {
      _syncing = false;
    }
  }

  Future<void> _syncAudio() async {
    final need = EmuRuntime.sessions.isNotEmpty;
    try {
      if (need && !_on) {
        _on = true;
        final p = _p ??= AudioPlayer();
        await p.setAudioContext(AudioContext(
          iOS: AudioContextIOS(category: AVAudioSessionCategory.playback, options: {AVAudioSessionOptions.mixWithOthers}),
        ));
        await p.setReleaseMode(ReleaseMode.loop);
        await p.setVolume(0.01);
        await p.play(AssetSource('silence.wav'));
      } else if (!need && _on) {
        _on = false;
        await _p?.stop();
      } else if (need && _on && _p?.state != PlayerState.playing && active == false) {
        await _p?.resume();
      }
    } catch (_) {
      _on = false;
    }
  }
}
