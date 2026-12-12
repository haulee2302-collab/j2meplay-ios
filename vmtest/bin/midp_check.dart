import 'dart:typed_data';

import 'package:image/image.dart' as im;

import '../../lib/emu/net.dart';
import '../../lib/jvm/gfx.dart';
import '../../lib/jvm/jar.dart';
import '../../lib/jvm/midp.dart';
import '../../lib/jvm/vm.dart';

Future<void> main() async {
  final vm = createVm()..mainThread = null;
  vm.mainThread = vm.uiThread;
  final midp = Midp(vm, 240, 320, {});
  midp.install();
  final closeNet = installNet(midp, null);
  try {
    final image = im.Image(width: 2, height: 2, numChannels: 4);
    image.setPixelRgba(0, 0, 20, 40, 60, 128);
    vm.jarResources['a.png'] = Uint8List.fromList(im.encodePng(image));
    final cls = vm.loadClass('javax/microedition/lcdui/Image');
    final create = vm.findMethod(cls, 'createImage(Ljava/lang/String;)Ljavax/microedition/lcdui/Image;')!;
    JObject load() => vm.callSync(create, [vm.str('/a.png')]) as JObject;
    final a = load(), b = load();
    final original = (a.native as Surface).px[0];
    final encoded = vm.jarResources['a.png']!;
    final padded = Uint8List(encoded.length + 4)..setRange(2, 2 + encoded.length, encoded);
    final byteImage = vm.findMethod(cls, 'createImage([BII)Ljavax/microedition/lcdui/Image;')!;
    final array = JArray('[B', [for (final c in padded) c.toSigned(8)]);
    final decoded = vm.callSync(byteImage, [array, 2, encoded.length]) as JObject;
    if ((decoded.native as Surface).px[0] != original) throw StateError('Byte-array image offset failed');
    final stream = StreamIn(Uint8List.sublistView(padded, 0, 2 + encoded.length))..p = 2;
    final streamImage = vm.findMethod(cls, 'createImage(Ljava/io/InputStream;)Ljavax/microedition/lcdui/Image;')!;
    final streamed = vm.callSync(streamImage, [vm.box('java/io/InputStream', stream)]) as JObject;
    if ((streamed.native as Surface).px[0] != original || stream.avail != 0) {
      throw StateError('Stream image offset or cursor failed');
    }
    if (!identical(a.native, b.native)) throw StateError('Image cache not shared');
    final graphics = vm.findMethod(cls, 'getGraphics()Ljavax/microedition/lcdui/Graphics;')!;
    vm.callSync(graphics, [a]);
    final writable = a.native as Surface;
    writable.px[0] = 0xff112233;
    if (identical(a.native, b.native) || (b.native as Surface).px[0] != original || (load().native as Surface).px[0] != original) {
      throw StateError('Cached image pixels changed');
    }
    vm.callSync(graphics, [a]);
    if (!identical(writable, a.native)) throw StateError('Repeated getGraphics copied again');
    final screen = midp.screen;
    final g = Gfx(screen)..color = 0x80123456;
    g.fillRect(0, 0, 3, 3);
    g.blit(b.native as Surface, 0, 0, 2, 2, 0, 1, 1);
    if (screen.px.any((c) => c >>> 24 != 255)) throw StateError('MIDP screen alpha is not opaque');
    if (Endian.host == Endian.little) {
      final bytes = screen.px.buffer.asUint8List();
      final pixel = screen.px[0];
      if (bytes[0] != (pixel & 255) || bytes[1] != ((pixel >> 8) & 255) ||
          bytes[2] != ((pixel >> 16) & 255) || bytes[3] != 255) {
        throw StateError('MIDP screen is not BGRA');
      }
    }
    final canvas = JObject(vm.loadClass('javax/microedition/lcdui/game/GameCanvas'));
    final flush = vm.findMethod(canvas.cls, 'flushGraphics()V')!;
    final flushRegion = vm.findMethod(canvas.cls, 'flushGraphics(IIII)V')!;
    canvas.native = Surface(midp.width, midp.height, fill: 0xff000001);
    final buffer = canvas.native as Surface;
    final beforeHidden = screen.px[0];
    var viewing = false;
    midp.hasFrameConsumer = () => viewing;
    midp.tick();
    var work = 0;
    midp.onWork = () => work++;
    vm.callSync(flush, [canvas]);
    if (work != 0 || midp.needsTick) throw StateError('Hidden flush woke the presentation loop');
    buffer.px[0] = 0xff000002;
    vm.callSync(flushRegion, [canvas, 0, 0, 1, 1]);
    if (screen.px[0] != beforeHidden) throw StateError('Hidden flush copied pixels');
    if (midp.screen.px[0] != 0xff000002) throw StateError('Resume lost latest hidden flush');
    buffer.px[0] = 0xff000003;
    if (midp.screen.px[0] != 0xff000002) throw StateError('Screen aliased the guest buffer');
    vm.callSync(flush, [canvas]);
    viewing = true;
    buffer.px[0] = 0xff000004;
    vm.callSync(flush, [canvas]);
    if (work != 1 || !midp.needsTick) throw StateError('Visible flush did not schedule presentation');
    midp.tick();
    if (midp.needsTick) throw StateError('Idle presentation kept requesting ticks');
    if (screen.px[0] != 0xff000004 || midp.screen.px[0] != 0xff000004) {
      throw StateError('Visible flush lost or overwritten by deferred pixels');
    }
    buffer.px[0] = 0xff000005;
    buffer.px[1] = 0xff000006;
    vm.callSync(flushRegion, [canvas, -1, -1, 2, 2]);
    if (screen.px[0] != 0xff000005 || screen.px[1] == 0xff000006) {
      throw StateError('Partial flush did not clip to the displayed region');
    }
    vm.callSync(flushRegion, [canvas, 0, 0, 0, 1]);
    if (screen.px[1] == 0xff000006) throw StateError('Empty flush changed the screen');
    late int presented;
    midp.presentGameCanvas = (source) {
      presented = source.px[0];
      midp.useNativeScreen((dest) => dest.px[0] = presented);
      return true;
    };
    buffer.px[0] = 0xff000007;
    final beforeDirect = screen.px[0];
    vm.callSync(flush, [canvas]);
    buffer.px[0] = 0xff000008;
    if (screen.px[0] != beforeDirect || midp.needsTick ||
        presented != 0xff000007 || midp.screen.px[0] != 0xff000007) {
      throw StateError('GameCanvas presentation lost its flush snapshot');
    }
    // A failed HUD draw must not present the already-cleared playfield.
    const probe = 'HudPaintProbe';
    vm.defClass(probe, 'javax/microedition/lcdui/Canvas');
    final gr = vm.loadClass('javax/microedition/lcdui/Graphics');
    final fill = vm.findMethod(gr, 'fillRect(IIII)V')!;
    var failing = true, paints = 0, aborted = 0, published = 0;
    vm.reg(probe, 'paint', '(Ljavax/microedition/lcdui/Graphics;)V', (v, t, args) {
      paints++;
      v.callSync(fill, [args[1], 0, 0, midp.width, midp.height]);
      if (failing) throw v.ex('java/lang/IllegalStateException', 'HUD interrupted');
      return null;
    });
    final hudCanvas = JObject(vm.loadClass(probe));
    final service = vm.findMethod(hudCanvas.cls, 'serviceRepaints()V')!;
    midp.onPaintFailed = () => aborted++;
    midp.onFrame = () => published++;
    midp.setCurrent(hudCanvas);
    midp.tick();
    if (aborted != 1 || published != 0 || midp.hasCompleteScreen) {
      throw StateError('Incomplete software HUD frame was published');
    }
    final pixels = Uint32List(midp.width * midp.height);
    midp.drawCanvasDirect = (draw) {
      final surface = DirectPaintSurface(midp.width, midp.height, pixels, midp.width, () => midp.screen);
      try {
        draw(surface);
        if (!surface.drewDirectly) throw StateError('Expected direct paint');
        published++;
        return true;
      } finally {
        surface.release();
      }
    };
    midp.repaintReq = true;
    vm.callSync(service, [hudCanvas]);
    if (aborted != 2 || published != 0 || midp.hasCompleteScreen) {
      throw StateError('Incomplete texture HUD frame was published');
    }
    failing = false;
    midp.repaintReq = true;
    vm.callSync(service, [hudCanvas]);
    vm.callSync(service, [hudCanvas]);
    if (!midp.hasCompleteScreen || paints != 3 || published != 1) {
      throw StateError('HUD paint did not recover or was serviced twice');
    }
    final conn = NetConn('http://localhost/')..isHttp = true;
    conn.close();
    await conn.runHttp(null);
    if (!conn.closed || !conn.httpDone) throw StateError('Closed HTTP restarted');
    print('MIDP image copy-on-write, GameCanvas flushes and HTTP cancellation passed');
  } finally {
    closeNet();
    midp.destroy();
    vm.stop();
  }
}
