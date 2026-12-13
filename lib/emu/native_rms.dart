import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'rms_migration.dart';

/// Lấy ảnh chụp RMS của lõi cũ làm dữ liệu ban đầu cho miniJVM.
Future<void> importNativeRms(File legacy, Directory nativeData) async {
  final destination = Directory('${nativeData.path}/rms');
  if (await destination.exists()) return;
  final stores = await RmsMigration.load(legacy);
  if (stores.isEmpty) return;

  final stage = await nativeData.createTemp('.rms-import-');
  final names = <String>{};
  var renamed = false;
  try {
    for (final entry in stores.entries) {
      final name = entry.key.replaceAll(RegExp(r'[\\/:*?"<>|]'), '');
      if (name.isEmpty || name.contains('\u0000') || !names.add(name)) {
        throw const FormatException('Tên kho RMS không hợp lệ hoặc trùng');
      }
      final store = entry.value as Map;
      final next = store['next'] as int;
      final records = (store['recs'] as Map).cast<String, String>();
      final nameBytes = _modifiedUtf8(name);
      if (nameBytes.length > 65535 || next > 0x7fffffff) {
        throw const FormatException('Kho RMS vượt quá giới hạn của miniJVM');
      }
      final header = BytesBuilder(copy: false)
        ..add(const [0x4d, 0x49, 0x44, 0x52, 0x4d, 0x53, 3, 0, 0])
        ..add((ByteData(2)..setUint16(0, nameBytes.length)).buffer.asUint8List())
        ..add(nameBytes);
      final fields = ByteData(25)
        ..setInt64(0, DateTime.now().millisecondsSinceEpoch)
        ..setInt32(8, 1)
        ..setInt32(17, records.length)
        ..setInt32(21, next - 1);
      header.add(fields.buffer.asUint8List());
      await File('${stage.path}/$name.rsh').writeAsBytes(header.takeBytes(), flush: true);
      for (final record in records.entries) {
        final id = int.parse(record.key);
        final bytes = base64Decode(record.value);
        final recordHeader = ByteData(12)..setInt32(0, id)..setInt32(8, bytes.length);
        final data = BytesBuilder(copy: false)
          ..add(recordHeader.buffer.asUint8List())
          ..add(bytes);
        await File('${stage.path}/$name.$id.rsr').writeAsBytes(data.takeBytes(), flush: true);
      }
    }
    if (!await destination.exists()) {
      await stage.rename(destination.path);
      renamed = true;
    }
  } finally {
    if (!renamed) await stage.delete(recursive: true);
  }
}

Uint8List _modifiedUtf8(String value) {
  final bytes = BytesBuilder(copy: false);
  for (final unit in value.codeUnits) {
    if (unit > 0 && unit < 0x80) {
      bytes.addByte(unit);
    } else if (unit < 0x800) {
      bytes.add([0xc0 | (unit >> 6), 0x80 | (unit & 0x3f)]);
    } else {
      bytes.add([0xe0 | (unit >> 12), 0x80 | ((unit >> 6) & 0x3f), 0x80 | (unit & 0x3f)]);
    }
  }
  return bytes.takeBytes();
}
