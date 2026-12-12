import 'package:flutter/material.dart';

import '../theme.dart';

import 'session.dart';

/// Chỉ cập nhật vùng ảnh; đếm cả cửa sổ nổi và các ô đồng bộ.
class EmuFrameView extends StatefulWidget {
  final EmuSession session;
  final WidgetBuilder builder;
  const EmuFrameView({super.key, required this.session, required this.builder});

  @override
  State<EmuFrameView> createState() => _EmuFrameViewState();
}

class _EmuFrameViewState extends State<EmuFrameView> {
  bool _attached = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final visible = TickerMode.of(context);
    if (visible == _attached) return;
    _attached = visible;
    if (visible) {
      widget.session.attachViewer();
    } else {
      widget.session.detachViewer();
    }
  }

  @override
  void didUpdateWidget(EmuFrameView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (_attached && oldWidget.session != widget.session) {
      oldWidget.session.detachViewer();
      widget.session.attachViewer();
    }
  }

  @override
  void dispose() {
    if (_attached) widget.session.detachViewer();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => RepaintBoundary(
        child: ValueListenableBuilder(
          valueListenable: widget.session.frame,
          builder: (context, _, __) => widget.builder(context),
        ),
      );
}

/// Paint the published buffer in each local viewer. Native texture updates
/// repaint directly, so widgets rebuild only when the surface changes.
class EmuFramePixels extends StatelessWidget {
  final EmuSession session;
  const EmuFramePixels(this.session, {super.key});

  @override
  Widget build(BuildContext context) {
    final id = session.frame.value;
    return id == null ? const SizedBox.shrink() : Texture(textureId: id, filterQuality: Jp.fq);
  }
}
