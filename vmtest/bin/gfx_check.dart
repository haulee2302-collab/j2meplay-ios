import '../../lib/jvm/gfx.dart';

void main() {
  final src = Surface(5, 4, hasAlpha: true);
  for (var i = 0; i < src.px.length; i++) {
    src.px[i] = ([0, 128, 255][i % 3] << 24) | (i * 712381 & 0xffffff);
  }
  var cases = 0;
  for (var transform = 0; transform < 8; transform++) {
    for (var x = -3; x <= 4; x++) {
      for (var y = -2; y <= 4; y++) {
        final actual = Surface(6, 5, fill: 0xff123456);
        final expected = actual.copy();
        final gfx = Gfx(actual)..setClip(1, 1, 4, 3);
        gfx.blit(src, 1, 1, 3, 2, transform, x, y);
        const sw = 3, sh = 2;
        for (var py = 1; py < 4; py++) {
          for (var px = 1; px < 5; px++) {
            final i = px - x, j = py - y;
            if (i < 0 || j < 0 || i >= (transform >= 4 ? sh : sw) || j >= (transform >= 4 ? sw : sh)) continue;
            final (u, v) = switch (transform) {
              0 => (i, j),
              1 => (i, sh - 1 - j),
              2 => (sw - 1 - i, j),
              3 => (sw - 1 - i, sh - 1 - j),
              4 => (j, i),
              5 => (j, sh - 1 - i),
              6 => (sw - 1 - j, i),
              _ => (sw - 1 - j, sh - 1 - i),
            };
            final color = src.px[(1 + v) * src.w + 1 + u];
            final index = py * expected.w + px;
            expected.px[index] = Gfx.blend(expected.px[index], color);
          }
        }
        for (var i = 0; i < actual.px.length; i++) {
          if (actual.px[i] != expected.px[i]) {
            throw StateError('Transform $transform at ($x,$y), pixel $i');
          }
        }
        cases++;
      }
    }
  }
  final opaque = Surface(3, 2);
  opaque.px.setAll(0, [0xff000001, 0xff000002, 0xff000003, 0xff000004, 0xff000005, 0xff000006]);
  final clipped = Surface(3, 2, fill: 0xff000000);
  (Gfx(clipped)..setClip(1, 0, 2, 2)).blit(opaque, 0, 0, 3, 2, 0, 0, 0);
  if (clipped.px[0] != 0xff000000 || clipped.px[2] != 0xff000003 ||
      clipped.px[3] != 0xff000000 || clipped.px[4] != 0xff000005) {
    throw StateError('Opaque row copy ignored clipping or stride');
  }
  print('Gfx.blit: $cases cases passed');
  var polygons = 0;
  for (final alpha in [0, 128, 255]) {
    for (final clip in [(1, 1, 3, 2), (-1, -1, 4, 4), (2, 2, 3, 0), (0, 4, 6, 3)]) {
      final actual = Surface(6, 5, fill: 0xff123456);
      final color = (alpha << 24) | 0xabcdef;
      final (x, y, w, h) = clip;
      final gfx = Gfx(actual)..setClip(x, y, w, h)..color = color;
      gfx.fillTriangle(-20, -20, 30, -20, 0, 40);
      for (var py = 0; py < actual.h; py++) {
        for (var px = 0; px < actual.w; px++) {
          final inside = px >= x && px < x + w && py >= y && py < y + h;
          final expected = inside ? Gfx.blend(0xff123456, color) : 0xff123456;
          if (actual.px[py * actual.w + px] != expected) {
            throw StateError('Polygon clip $clip alpha $alpha at ($px,$py)');
          }
        }
      }
      polygons++;
    }
  }
  print('Gfx.fillTriangle: $polygons cases passed');
  var rgbCases = 0;
  final rgb = [for (final c in src.px) c.toSigned(32)];
  for (final scan in [5, -5, 0, 2, -2]) {
    const w = 3, h = 3;
    final offset = scan < 0 ? 1 - (h - 1) * scan : 1;
    for (final alpha in [true, false]) {
      final reference = Surface(w, h, fill: 0, hasAlpha: true);
      for (var row = 0; row < h; row++) {
        for (var col = 0; col < w; col++) {
          final c = rgb[offset + row * scan + col] & 0xffffffff;
          reference.px[row * w + col] = alpha ? c : c | 0xff000000;
        }
      }
      for (var x = -4; x <= 5; x++) {
        for (var y = -4; y <= 4; y++) {
          final actual = Surface(6, 5, fill: 0x80123456);
          final expected = actual.copy();
          final a = Gfx(actual)..tx = 1..ty = -1;
          final e = Gfx(expected)..tx = 1..ty = -1;
          a.setClip(0, 2, 4, 3);
          e.setClip(0, 2, 4, 3);
          a.drawRgb(rgb, offset, scan, x, y, w, h, alpha);
          e.blit(reference, 0, 0, w, h, 0, x, y);
          for (var i = 0; i < actual.px.length; i++) {
            if (actual.px[i] != expected.px[i]) {
              throw StateError('drawRGB scan $scan alpha $alpha at ($x,$y), pixel $i');
            }
          }
          rgbCases++;
        }
      }
    }
  }
  print('Gfx.drawRgb: $rgbCases cases passed');
}
