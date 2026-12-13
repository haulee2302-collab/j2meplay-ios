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

The iOS app uses miniJVM for local JARs, with independent screen, input, sound
and texture destinations per instance. The native socket and TLS paths share
a dialer for direct, SOCKS5 and HTTP CONNECT connections. A session imports its
legacy RMS snapshot on its first native start if it has no native store yet.
Host tests exercise six VMs in parallel with per-instance input and texture sinks.

The pinned archive contains the upstream LICENSE, Java runtime notices and
third-party component notices. The boot library includes OpenJDK-derived
code under GPL-2.0-only WITH Classpath-exception-2.0. Distributions must
account for the boot-library source and compatibility changes as well as
notices for the native dependencies.
