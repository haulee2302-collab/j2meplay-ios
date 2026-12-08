import 'package:flutter/material.dart';

import '../theme.dart';
import 'connection.dart';

/// Flutter tự repaint texture khi native có ảnh mới. Đường dự phòng
/// chỉ rebuild RawImage, không rebuild bàn phím, thanh công cụ hay form.
class GameFrameView extends StatelessWidget {
  final GameConnection connection;
  const GameFrameView({super.key, required this.connection});

  @override
  Widget build(BuildContext context) => RepaintBoundary(
        child: ValueListenableBuilder<bool>(
          valueListenable: Jp.smooth,
          builder: (_, __, ___) {
            final textureId = connection.textureId;
            if (textureId != null) {
              return Texture(textureId: textureId, filterQuality: Jp.fq);
            }
            return ValueListenableBuilder(
              valueListenable: connection.frameImage,
              builder: (_, image, __) =>
                  RawImage(image: image, fit: BoxFit.fill, filterQuality: Jp.fq),
            );
          },
        ),
      );
}
