import 'dart:convert';

import 'package:archive/archive.dart';

/// Metadata của kho JAR, độc lập với bộ máy thực thi bytecode.
class JarInfo {
  final String? midletClass, midletName, vendor, version;
  final Map<String, String> attrs;

  JarInfo(this.midletClass, this.midletName, this.vendor, this.version, this.attrs);

  static JarInfo fromArchive(Archive archive) {
    var manifest = '';
    for (final file in archive.files) {
      if (file.isFile && file.name.toUpperCase() == 'META-INF/MANIFEST.MF') {
        if (file.size > 256 * 1024) {
          throw StateError('MANIFEST quá lớn');
        }
        manifest = utf8.decode(file.content as List<int>, allowMalformed: true);
        break;
      }
    }
    final attrs = <String, String>{};
    String? last;
    for (final line in manifest.replaceAll('\r\n', '\n').replaceAll('\r', '\n').split('\n')) {
      if (line.isEmpty) break; // Chỉ đọc phần main attributes.
      if (line.startsWith(' ') && last != null) {
        attrs[last] = attrs[last]! + line.substring(1);
        continue;
      }
      final colon = line.indexOf(':');
      if (colon > 0) {
        last = line.substring(0, colon).trim();
        attrs[last] = line.substring(colon + 1).trim();
      }
    }
    String? midletClass, midletName;
    final midlet = attrs['MIDlet-1']?.split(',').map((e) => e.trim()).toList();
    if (midlet != null && midlet.length >= 3) {
      midletName = midlet[0];
      midletClass = midlet[2].replaceAll('.', '/');
    }
    return JarInfo(midletClass, midletName, attrs['MIDlet-Vendor'], attrs['MIDlet-Version'], attrs);
  }
}
