#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=build/host-check
rm -rf "$out"
mkdir -p "$out/classes" "$out/guest" "$out/stubs"
javac --release 8 -d "$out/classes" $(find src/main/java src/test/java -name '*.java')
javac --release 8 -d "$out/stubs" $(find fixtures/stubs -name '*.java')
javac --release 8 -cp "$out/stubs" -d "$out/guest" fixtures/AtomicProbe.java
printf 'Manifest-Version: 1.0\nMIDlet-1: AtomicProbe,,AtomicProbe\n\n' > "$out/manifest.mf"
jar cfm "$out/probe.jar" "$out/manifest.mf" -C "$out/guest" .
java -cp "$out/classes" com.j2meplay.aot.GuestVmCheck "$out/probe.jar"
