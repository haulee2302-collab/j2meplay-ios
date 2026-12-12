# miniJVM for J2ME Play

This CMake target builds the pinned miniJVM C sources as a static library.
The optional host check builds the Java boot library from source and runs a
JAR through the linked VM. It also builds the Java MIDP classes from the pinned JarBox source and checks manifest loading, startApp and destroyApp with a MIDlet fixture.

```sh
cmake -S native/minijvm -B build/minijvm -DJ2MEPLAY_MINIJVM_HOST_CHECK=ON
cmake --build build/minijvm --config Release
ctest --test-dir build/minijvm -C Release --output-on-failure
```

The host check needs a JDK with Java 8 target support. The initial CMake
configure downloads a SHA-256-verified archive from GitHub.

The iOS workflow can package the engine for arm64 with `J2MEPLAY_MINIJVM`.
It uses one worker and owns one native MIDlet at a time. Local sessions
with a proxy and additional simultaneous sessions use the Dart engine.
Native MIDlet data is scoped to its JAR and instance in a dedicated
directory. Existing Dart RMS data is stored in a different format.
The bridge handles Canvas rendering, keys, touch and audio. The complete
MIDP forms UI and optional 3D APIs need further platform integration.

The pinned archive contains the upstream LICENSE, Java runtime notices and
third-party component notices. The boot library includes OpenJDK-derived
code under GPL-2.0-only WITH Classpath-exception-2.0. Distributions must
account for the boot-library source and compatibility changes as well as
notices for the native dependencies.
