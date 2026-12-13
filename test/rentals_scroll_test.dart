import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:j2meplay/api.dart';
import 'package:j2meplay/icons.dart';
import 'package:j2meplay/screens/rentals.dart';

void main() {
  testWidgets('Phiên thuê có checkbox nhỏ và nút đồng bộ ở cuối danh sách', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(430, 680);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final previousUser = Api.instance.user;
    addTearDown(() => Api.instance.user = previousUser);
    final endsAt = DateTime.now().add(const Duration(days: 1)).millisecondsSinceEpoch;
    final rentals = List.generate(18, (i) => {
      'id': 'rental-$i', 'deviceName': 'Máy $i', 'status': 'active', 'endsAt': endsAt,
    });
    final client = MockClient((req) async {
      final body = switch (req.url.path) {
        '/api/site/me' => {'user': {'name': 'Người dùng'}},
        '/api/site/rentals' => {'rentals': rentals},
        '/api/site/products' => {'products': []},
        _ => null,
      };
      return http.Response(jsonEncode(body), body == null ? 404 : 200,
          headers: {'content-type': 'application/json; charset=utf-8'});
    });

    await http.runWithClient(() async {
      await tester.pumpWidget(MaterialApp(home: Scaffold(
        body: RentalsScreen(onLogout: () => fail('Unexpected logout')),
      )));
      await tester.pumpAndSettle();
      expect(find.text('Xem tất cả (18)'), findsOneWidget);
      final sync = find.byKey(const ValueKey('rental-floating-sync'));
      final checkbox = find.byWidgetPredicate((widget) =>
          widget is Semantics && widget.properties.label == 'Chọn Máy 0 để đồng bộ');
      final icon = find.descendant(of: checkbox, matching: find.byType(JpIcon));
      final tapTarget = find.descendant(of: checkbox, matching: find.byType(InkWell));
      expect(tester.getSize(icon), const Size(14, 14));
      expect(tester.getSize(tapTarget), const Size(42, 42));
      await tester.tap(tapTarget);
      await tester.pump();
      expect(find.text('Xem đã chọn (1)'), findsOneWidget);
      expect(sync, findsNothing);

      final scroll = tester.widget<ListView>(find.byType(ListView)).controller!;
      final bottom = tester.getBottomLeft(find.text('Xem tất cả (18)')).dy;
      scroll.jumpTo(bottom - 8);
      await tester.pumpAndSettle();
      expect(sync, findsNothing);
      scroll.jumpTo(scroll.position.maxScrollExtent);
      await tester.pumpAndSettle();
      expect(sync, findsOneWidget);
      expect(find.text('Đồng bộ đã chọn (1)'), findsOneWidget);
      expect(find.text('Đồng bộ tất cả (18)'), findsOneWidget);

      scroll.jumpTo(0);
      await tester.pumpAndSettle();
      expect(sync, findsNothing);
      await tester.pumpWidget(const SizedBox.shrink());
    }, () => client);
  });
}
