import 'package:flutter_test/flutter_test.dart';
import 'package:j2meplay/game/connection.dart';

class RecordingTarget implements KeyTarget {
  final List<String> events = [];

  @override
  bool key(String key, String phase) {
    events.add('$key:$phase');
    return true;
  }

  @override
  bool sendInputNow(Map<String, dynamic> payload) {
    events.add('${payload['text']}');
    return true;
  }
}

void main() {
  test('all targets receive input and held keys release on original targets', () {
    final first = RecordingTarget();
    final second = RecordingTarget();
    final third = RecordingTarget();
    var selected = <KeyTarget>[first, second];
    final group = MultiKeyTarget(() => selected);

    expect(group.key('OK', 'down'), isTrue);
    expect(group.sendInputNow({'type': 'text', 'text': 'abc'}), isTrue);
    selected = [third];
    expect(group.key('OK', 'up'), isTrue);
    expect(first.events, ['OK:down', 'abc', 'OK:up']);
    expect(second.events, first.events);
    expect(third.events, isEmpty);
  });
}
