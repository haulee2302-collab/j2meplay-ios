#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
binary="$(find "$root/build" -type f -path '*/JpAot.framework/JpAot' -print -quit)"
if [[ -z "$binary" ]]; then
  echo "::error::RoboVM did not produce JpAot.framework/JpAot"
  find "$root/build" -maxdepth 4 -print
  exit 1
fi
framework="$(dirname "$binary")"
echo "RoboVM framework: $framework"
file "$binary"
lipo "$binary" -archs
if ! lipo "$binary" -verify_arch arm64; then
  echo "::error::JpAot.framework binary does not contain arm64"
  exit 1
fi

# Install the public Objective-C interface explicitly into the framework.
# RoboVM resource copying is not relied on for the CocoaPods header layout.
mkdir -p "$framework/Headers" "$framework/Modules"
install -m 0644 "$root/headers/JpAot.h" "$framework/Headers/JpAot.h"
install -m 0644 "$root/modules/module.modulemap" "$framework/Modules/module.modulemap"
ls -l "$framework/Headers/JpAot.h" "$framework/Modules/module.modulemap"

if [[ $# -gt 0 ]]; then
  mkdir -p "$1"
  cp -R "$framework" "$1/"
  echo "Packaged $1/JpAot.framework"
fi
