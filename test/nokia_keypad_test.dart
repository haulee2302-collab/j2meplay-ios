import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:j2meplay/emu/frame_view.dart';
import 'package:j2meplay/emu/screens_ui.dart';
import 'package:j2meplay/emu/session.dart';
import 'package:j2meplay/emu/store.dart';
import 'package:j2meplay/game/connection.dart';
import 'package:j2meplay/game/keypad.dart';
import 'package:j2meplay/jvm/jar.dart';
import 'package:j2meplay/jvm/midp.dart';
import 'package:j2meplay/jvm/vm.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _Keys implements KeyTarget {
  final events = <String>[];

  @override
  bool key(String key, String phase) {
    events.add('$key:$phase');
    return true;
  }

  @override
  bool sendInputNow(Map<String, dynamic> payload) {
    events.add(payload['text'] as String);
    return true;
  }
}

void main() {
  testWidgets(
      'Nokia keypad cycles letters, commits after 500 ms and holds digits',
      (tester) async {
    SharedPreferences.setMockInitialValues({'keys': 'num'});
    final keys = _Keys();
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: Keypad(keys))));
    await tester.pumpAndSettle();
    final two = find.text('2');
    await tester.tap(two);
    await tester.pump(const Duration(milliseconds: 100));
    await tester.tap(two);
    await tester.pump(const Duration(milliseconds: 499));
    expect(keys.events, isEmpty);
    await tester.pump(const Duration(milliseconds: 1));
    expect(keys.events, ['b']);

    await tester.tap(find.text('9'));
    await tester.tap(find.text('0'));
    expect(keys.events, ['b', 'w']);
    await tester.pump(const Duration(milliseconds: 500));
    expect(keys.events, ['b', 'w', ' ']);

    await tester.longPress(two);
    await tester.pump(const Duration(milliseconds: 500));
    expect(keys.events, ['b', 'w', ' ', '2:down', '2:up']);
  });

  testWidgets('MIDP keypad edits a password TextBox and honors its length',
      (tester) async {
    final vm = createVm();
    final midp = Midp(vm, 120, 160, {})..install();
    final form = JObject(vm.loadClass('javax/microedition/lcdui/TextBox'));
    form.f['\$cons'] = 0x10000;
    form.f['\$max'] = 2;
    form.f['\$text'] = vm.str('');
    midp.setCurrent(form);
    final screen = GlobalKey<MidpScreenViewState>();
    await tester.pumpWidget(MaterialApp(
        home: Scaffold(
      body: MidpScreenView(key: screen, midp: midp),
    )));
    expect(tester.takeException(), isNull);
    final state = screen.currentState!;
    expect(state.editFromKeypad('a'), isTrue);
    expect(state.editFromKeypad('2'), isTrue);
    expect(state.editFromKeypad('z'), isTrue);
    expect(vm.jstr(form.f['\$text']), 'a2');
    expect(state.editFromKeypad(null), isTrue);
    expect(vm.jstr(form.f['\$text']), 'a');
    await tester.pumpWidget(const SizedBox.shrink());
    midp.destroy();
    vm.stop();
  });

  testWidgets('A local viewer displays native texture ID zero', (tester) async {
    final session = EmuSession(
      const LocalInstance('a', 'Game', 'a.jar', 120, 160, 30, false, false, 0),
    );
    await tester.pumpWidget(MaterialApp(home: EmuFrameView(
      session: session,
      builder: (_) => EmuFramePixels(session),
    )));
    expect(find.byType(Texture), findsNothing);
    session.frame.value = 0;
    await tester.pump();
    expect(tester.widget<Texture>(find.byType(Texture)).textureId, 0);
    session.frame.value = null;
    await tester.pump();
    expect(find.byType(Texture), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
    session.stop();
  });
}
