import 'dart:typed_data';

import 'package:archive/archive.dart';

import '../emu/jar_metadata.dart';
import 'extra.dart';
import 'natives.dart';
import 'vm.dart';

export '../emu/jar_metadata.dart' show JarInfo;

/// Nạp tệp .jar vào VM: giải nén các lớp/tài nguyên và đọc MANIFEST (MIDlet-1 ...).
JarInfo loadJar(Vm vm, Uint8List bytes) {
  final z = ZipDecoder().decodeBytes(bytes);
  for (final f in z.files) {
    if (!f.isFile) continue;
    if (f.name.endsWith('.class')) {
      vm.jarClasses.addLazy(f.name.substring(0, f.name.length - 6), f);
    } else {
      final key = f.name.startsWith('/') ? f.name.substring(1) : f.name;
      vm.jarResources.addLazy(key, f);
    }
  }
  return JarInfo.fromArchive(z);
}

/// Tạo VM mới đã cài thư viện cơ bản.
Vm createVm({void Function(String)? onLog}) {
  final vm = Vm()..onLog = onLog;
  installCore(vm);
  installExtra(vm);
  return vm;
}
