import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:j2meplay/emu/rms_migration.dart';

Uint8List snapshot({bool duplicate = false}) {
  final bytes = BytesBuilder();
  void i32(int value) {
    bytes.add((ByteData(4)..setInt32(0, value)).buffer.asUint8List());
  }

  i32(0x4a505231);
  // Java modified UTF-8: A, NUL, and a supplementary character.
  const name = [0x41, 0xc0, 0x80, 0xed, 0xa0, 0xbd, 0xed, 0xb8, 0x80];
  bytes.add([0, name.length, ...name]);
  i32(8);
  i32(1);
  i32(0);
  i32(0);
  i32(2);
  i32(2);
  i32(3);
  bytes.add([0, 128, 255]);
  i32(duplicate ? 2 : 7);
  i32(0);
  return bytes.toBytes();
}

void main() {
  test('binary RMS preserves modified UTF-8, sparse IDs and next ID', () {
    final result = RmsMigration.decode(snapshot());
    expect(result.key.codeUnits, [65, 0, 0xd83d, 0xde00]);
    expect(result.value, {
      'next': 8,
      'recs': {'2': 'AID/', '7': ''}
    });
    expect(() => RmsMigration.decode(snapshot(duplicate: true)),
        throwsFormatException);
    expect(() => RmsMigration.decode(snapshot().sublist(0, 12)),
        throwsFormatException);
  });

  test('migration survives restart and keeps independent instances', () async {
    final root = await Directory.systemTemp.createTemp('dart-rms-test');
    addTearDown(() => root.delete(recursive: true));
    final first = await Directory('${root.path}/a/rms').create(recursive: true);
    final binary = File('${first.path}/00410000d83dde00.rms');
    await binary.writeAsBytes(snapshot());
    // Ensure the migrated JSON is strictly newer than the original snapshot.
    await binary.setLastModified(DateTime(2020));
    final jsonFile = File('${first.parent.path}/rms_game.json');
    final migrated = await RmsMigration.load(jsonFile);
    expect(migrated.values.single['next'], 8);
    expect(await binary.exists(), isTrue);
    final revised = {
      migrated.keys.single: {
        'next': 9,
        'recs': {'8': 'AQ=='}
      }
    };
    await RmsMigration.save(jsonFile, jsonEncode(revised));
    expect(await RmsMigration.load(jsonFile), revised);
    final second = await Directory('${root.path}/b').create();
    expect(await RmsMigration.load(File('${second.path}/rms_game.json')), {});
    expect(await binary.exists(), isTrue);
  });

  test('clear removes both RMS formats and preserves other JAR data', () async {
    final root = await Directory.systemTemp.createTemp('dart-rms-clear');
    addTearDown(() => root.delete(recursive: true));
    final file = File('${root.path}/rms_game.json');
    await file.writeAsString('{}');
    await File('${file.path}.tmp').writeAsString('{}');
    final other = await File('${root.path}/rms_other.json').writeAsString('{}');
    final legacy = await Directory('${root.path}/rms').create();
    await File('${legacy.path}/0041.rms').writeAsBytes(snapshot());

    await RmsMigration.clear(file);
    await RmsMigration.clear(file);

    expect(await RmsMigration.load(file), isEmpty);
    expect(await file.exists(), isFalse);
    expect(await File('${file.path}.tmp').exists(), isFalse);
    expect(await legacy.exists(), isFalse);
    expect(await other.exists(), isTrue);
  });
}
