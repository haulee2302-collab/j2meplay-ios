import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

/// Restore the previous local runtime's RMS snapshots before starting a game.
class RmsMigration {
  static const quota = 8 * 1024 * 1024;

  static Future<void> save(File file, String data) async {
    final tmp = File('${file.path}.tmp');
    await tmp.writeAsString(data, flush: true);
    await tmp.rename(file.path);
  }

  static Future<void> clear(File jsonFile) async {
    for (final file in [jsonFile, File('${jsonFile.path}.tmp')]) {
      if (await file.exists()) await file.delete();
    }
    final legacy = Directory('${jsonFile.parent.path}/rms');
    if (await legacy.exists()) await legacy.delete(recursive: true);
  }

  static Future<Map<String, dynamic>> load(File jsonFile) async {
    final directory = Directory('${jsonFile.parent.path}/rms');
    final files = <File>[];
    DateTime? binaryModified;
    if (await directory.exists()) {
      binaryModified = (await directory.stat()).modified;
      await for (final entity in directory.list(followLinks: false)) {
        if (entity is File && entity.path.endsWith('.rms')) {
          files.add(entity);
          final modified = await entity.lastModified();
          if (modified.isAfter(binaryModified!)) binaryModified = modified;
        }
      }
    }
    final hasJson = await jsonFile.exists();
    if (hasJson &&
        (binaryModified == null ||
            !(binaryModified.isAfter(await jsonFile.lastModified())))) {
      return _readJson(await jsonFile.readAsString());
    }
    if (binaryModified == null) return {};
    final result = <String, dynamic>{};
    var total = 0;
    for (final file in files) {
      total += await file.length();
      if (total > quota) throw const FormatException('RMS quota exceeded');
      final entry = decode(await file.readAsBytes());
      final expected = entry.key.codeUnits
          .map((unit) => unit.toRadixString(16).padLeft(4, '0'))
          .join();
      if (file.uri.pathSegments.last != '$expected.rms' ||
          result.containsKey(entry.key)) {
        throw const FormatException('Invalid RMS store name');
      }
      result[entry.key] = entry.value;
    }
    await save(jsonFile, jsonEncode(result));
    return result;
  }

  static Map<String, dynamic> _readJson(String source) {
    final result = jsonDecode(source) as Map<String, dynamic>;
    for (final store in result.values) {
      final next = store['next'];
      final records = store['recs'] as Map;
      if (next is! int || next < 1) {
        throw const FormatException('Invalid RMS next record ID');
      }
      for (final record in records.entries) {
        final id = int.parse(record.key as String);
        if (id < 1 || id >= next) {
          throw const FormatException('Invalid RMS record ID');
        }
        base64Decode(record.value as String);
      }
    }
    return result;
  }

  static MapEntry<String, Map<String, dynamic>> decode(Uint8List bytes) {
    if (bytes.length > quota) {
      throw const FormatException('RMS file too large');
    }
    final data = ByteData.sublistView(bytes);
    var offset = 0;
    void require(int n) {
      if (n < 0 || n > bytes.length - offset) {
        throw const FormatException('Truncated RMS');
      }
    }

    int readInt() {
      require(4);
      final value = data.getInt32(offset);
      offset += 4;
      return value;
    }

    if (readInt() != 0x4a505231) {
      throw const FormatException('Invalid RMS magic');
    }
    require(2);
    final length = data.getUint16(offset);
    offset += 2;
    require(length);
    final end = offset + length;
    final units = <int>[];
    while (offset < end) {
      final first = bytes[offset++];
      int continuation() {
        if (offset >= end || (bytes[offset] & 0xc0) != 0x80) {
          throw const FormatException('Invalid modified UTF-8');
        }
        return bytes[offset++] & 0x3f;
      }

      if (first >= 1 && first <= 0x7f) {
        units.add(first);
      } else if ((first & 0xe0) == 0xc0) {
        final unit = ((first & 0x1f) << 6) | continuation();
        if (unit != 0 && unit < 0x80) {
          throw const FormatException('Invalid modified UTF-8');
        }
        units.add(unit);
      } else if ((first & 0xf0) == 0xe0) {
        final unit =
            ((first & 0x0f) << 12) | (continuation() << 6) | continuation();
        if (unit < 0x800) {
          throw const FormatException('Invalid modified UTF-8');
        }
        units.add(unit);
      } else {
        throw const FormatException('Invalid modified UTF-8');
      }
    }
    if (units.isEmpty || units.length > 32) {
      throw const FormatException('Invalid RMS store name');
    }
    final next = readInt();
    require(12);
    offset += 12; // Version and timestamp.
    final count = readInt();
    if (next < 1 || count < 0 || count > 65536) {
      throw const FormatException('Invalid RMS record count');
    }
    final records = <String, String>{};
    for (var i = 0; i < count; i++) {
      final id = readInt();
      final size = readInt();
      require(size);
      if (id < 1 || id >= next || records.containsKey('$id')) {
        throw const FormatException('Invalid RMS record ID');
      }
      records['$id'] = base64Encode(bytes.sublist(offset, offset + size));
      offset += size;
    }
    if (offset != bytes.length) {
      throw const FormatException('Trailing RMS data');
    }
    return MapEntry(String.fromCharCodes(units), {
      'next': next,
      'recs': records,
    });
  }
}
