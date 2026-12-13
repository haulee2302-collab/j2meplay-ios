import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:j2meplay/emu/game_screen.dart';
import 'package:j2meplay/emu/kbd.dart';
import 'package:j2meplay/emu/native_screen.dart';
import 'package:j2meplay/emu/session.dart';
import 'package:j2meplay/emu/store.dart';
import 'package:j2meplay/screens/emulator.dart';
import 'package:j2meplay/screens/sync_local.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _Documents extends PathProviderPlatform {
  _Documents(this.directory);
  final String directory;

  @override
  Future<String> getApplicationDocumentsPath() async => directory;
}

Future<void> _waitFor(WidgetTester tester, Finder finder) async {
  for (var attempt = 0; attempt < 100 && finder.evaluate().isEmpty; attempt++) {
    await tester
        .runAsync(() => Future<void>.delayed(const Duration(milliseconds: 10)));
    await tester.pump(const Duration(milliseconds: 10));
  }
  expect(finder, findsWidgets);
}

Future<void> _tapVisible(WidgetTester tester, Finder finder) async {
  await Scrollable.ensureVisible(tester.element(finder), alignment: .5);
  await tester.pump();
  await tester.tap(finder);
}

void main() {
  testWidgets('Khởi động ở danh sách, Play tại thẻ và Đồng bộ khi cuộn',
      (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 680);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    SharedPreferences.setMockInitialValues({});
    final instances = List.generate(
        16,
        (i) => LocalInstance(
              'game$i',
              'Game $i',
              'game.jar',
              240,
              320,
              30,
              false,
              false,
              i,
              jarId: 'jar',
            ));
    final realProvider = PathProviderPlatform.instance;
    final directory = await tester.runAsync(() async {
      final root = await Directory.systemTemp.createTemp('jp-emulator-screen');
      PathProviderPlatform.instance = _Documents(root.path);
      await EmuStore.saveInstances(instances);
      await EmuStore.saveJars([const DeviceJar('jar', 'game.jar', 1, 0)]);
      return root;
    });
    addTearDown(() async {
      PathProviderPlatform.instance = realProvider;
      await directory!.delete(recursive: true);
    });
    final running = EmuSession(instances.first)
      ..foreground = false
      ..ready = true
      ..status = 'Đang chạy';
    running.frame.value = 0;
    EmuRuntime.sessions[running.inst.id] = running;
    bool? startedInForeground;
    void observe() {
      final session = EmuRuntime.sessions['game1'];
      if (session != null) startedInForeground = session.foreground;
    }

    EmuRuntime.changed.addListener(observe);
    addTearDown(() {
      EmuRuntime.changed.removeListener(observe);
      EmuRuntime.sessions.clear();
      running.dispose();
    });

    await tester
        .pumpWidget(const MaterialApp(home: Scaffold(body: EmulatorScreen())));
    await _waitFor(tester, find.text('Game 0'));
    final card = find.byKey(const ValueKey('game0'));
    final stoppedCard = find.byKey(const ValueKey('game1'));
    final floating = find.byKey(const ValueKey('local-floating-sync'));
    expect(floating, findsNothing);

    final start =
        find.descendant(of: stoppedCard, matching: find.text('Khởi động'));
    expect(
      find.descendant(
          of: stoppedCard, matching: find.byTooltip('Phát hình live tại thẻ')),
      findsOneWidget,
    );
    await _tapVisible(tester, start);
    await _waitFor(tester, find.textContaining('miniJVM yêu cầu iOS'));
    expect(startedInForeground, isFalse);
    expect(find.byType(LocalGameScreen), findsNothing);

    await _tapVisible(
        tester,
        find.descendant(
            of: card, matching: find.byTooltip('Phát hình live tại thẻ')));
    await tester.pump();
    expect(find.descendant(of: card, matching: find.byType(Texture)),
        findsOneWidget);
    await _tapVisible(
        tester,
        find.descendant(
            of: card, matching: find.byTooltip('Tạm dừng xem live')));
    await tester.pump();
    expect(find.descendant(of: card, matching: find.byType(Texture)),
        findsNothing);

    await _tapVisible(
        tester, find.descendant(of: card, matching: find.text('Xem')));
    await tester.pumpAndSettle();
    expect(tester.widget<LocalGameScreen>(find.byType(LocalGameScreen)).inst.id,
        'game0');
    tester.state<NavigatorState>(find.byType(Navigator)).pop();
    await tester.pumpAndSettle();

    final checkbox = find.descendant(of: card, matching: find.byType(Checkbox));
    await _tapVisible(tester, checkbox);
    await tester.pump();
    final scroll = tester
        .widget<CustomScrollView>(find.byType(CustomScrollView))
        .controller!;
    scroll.jumpTo(0);
    await tester.pumpAndSettle();
    final actions = find.text('Xem tất cả (1)');
    final rowEnd = tester.getBottomLeft(actions).dy;
    scroll.jumpTo(rowEnd - 8);
    await tester.pumpAndSettle();
    expect(floating, findsNothing);
    scroll.jumpTo(rowEnd + 90);
    await tester.pumpAndSettle();
    expect(floating, findsOneWidget);
    await tester.tap(find.text('Đồng bộ đã chọn (1)'));
    await tester.pumpAndSettle();
    expect(tester.widget<LocalSyncScreen>(find.byType(LocalSyncScreen)).ids,
        ['game0']);
    await tester.tap(find.byTooltip('Bàn phím iOS'));
    await tester.pump();
    expect(tester.state<HiddenKeyboardState>(find.byType(HiddenKeyboard))
        .focus.hasFocus, isTrue);
    await tester.tap(find.byTooltip('Bàn phím iOS'));
    await tester.pump();
    expect(tester.state<HiddenKeyboardState>(find.byType(HiddenKeyboard))
        .focus.hasFocus, isFalse);
    tester.state<NavigatorState>(find.byType(Navigator)).pop();
    await tester.pumpAndSettle();
    scroll.jumpTo(0);
    await tester.pumpAndSettle();
    expect(floating, findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
  });

  testWidgets('Bàn phím iOS tập trung ô nhập MIDP và thay ô khi đổi form', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final session = EmuSession(LocalInstance(
        'login', 'Login', 'game.jar', 240, 320, 30, false, false, 0));
    Map<String, Object?> textBox(int id, String text) => {
      'id': id, 'kind': 'textbox', 'title': 'Tài khoản',
      'items': [{'text': text, 'constraints': 0, 'max': 40}],
    };
    session.nativeScreen = textBox(1, 'Tài khoản cũ');
    EmuRuntime.sessions[session.inst.id] = session;
    addTearDown(() {
      EmuRuntime.sessions.remove(session.inst.id);
      session.dispose();
    });

    await tester.pumpWidget(const MaterialApp(home: LocalSyncScreen(ids: ['login'])));
    await tester.pumpAndSettle();
    final field = find.descendant(
        of: find.byType(NativeMidpScreenView), matching: find.byType(TextField));
    await tester.tap(find.byTooltip('Bàn phím iOS'));
    await tester.pump();
    expect(tester.widget<TextField>(field).focusNode!.hasFocus, isTrue);
    await tester.enterText(field, 'Thử nhập');
    expect(tester.widget<TextField>(field).controller!.text, 'Thử nhập');

    session.nativeScreen = textBox(2, 'Tài khoản mới');
    EmuRuntime.changed.value++;
    await tester.pumpAndSettle();
    expect(find.widgetWithText(TextField, 'Tài khoản mới'), findsOneWidget);
    expect(find.text('Thử nhập'), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });
}
