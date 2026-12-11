import 'dart:typed_data';

import 'package:archive/archive.dart';

import '../../lib/jvm/jar.dart';
import '../../lib/jvm/lazymap.dart';

class CountingFile extends ArchiveFile {
  int reads = 0;
  CountingFile(String name) : super(name, 3, Uint8List.fromList([1, 2, 3]));

  @override
  dynamic get content {
    reads++;
    return super.content;
  }
}

void main() {
  final map = LazyJarMap();
  final a = CountingFile('a'), b = CountingFile('b');
  map.addLazy('a', a);
  map.addLazy('b', b);
  if (!map.containsKey('a') || map.length != 2 || a.reads != 0 || b.reads != 0) {
    throw StateError('Listing caused decompression');
  }
  final data = map['a'];
  if (data == null || data[2] != 3 || !identical(data, map['a']) || a.reads != 1 || b.reads != 0) {
    throw StateError('Lazy access or reuse failed');
  }
  map['b'] = Uint8List.fromList([7]);
  if (b.reads != 0 || map.remove('a') != data || map.containsKey('a')) {
    throw StateError('Replacement/removal failed');
  }
  final archive = Archive()
    ..addFile(ArchiveFile.string('META-INF/MANIFEST.MF', 'MIDlet-1: Demo, , pkg.Game\r\n'))
    ..addFile(ArchiveFile('pkg/Game.class', 3, Uint8List.fromList([1, 2, 3])))
    ..addFile(ArchiveFile('data.bin', 3, Uint8List.fromList([4, 5, 6])));
  final vm = createVm();
  final info = loadJar(vm, Uint8List.fromList(ZipEncoder().encode(archive)!));
  if (info.midletClass != 'pkg/Game' || !vm.jarClasses.containsKey('pkg/Game') || vm.jarResources['data.bin']![2] != 6) {
    throw StateError('JAR loading failed');
  }
  print('Lazy JAR lookup, cache and manifest passed');
}
