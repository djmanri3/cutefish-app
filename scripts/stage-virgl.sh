#!/usr/bin/env bash
# The Termux Android mode opens the system EGL/GLES implementation.
set -euo pipefail
cd "$(dirname "$0")/.."
deb=build/virgl.deb
hash=d181b1f318fa23fa7826b476a6a11ca7892f345643f4de1df9b66f1f55face5b
if ! echo "$hash  $deb" | sha256sum --status -c; then
    curl -fsSL https://packages.termux.dev/apt/termux-main/pool/main/v/virglrenderer-bin/virglrenderer-bin_1.3.0-3_aarch64.deb -o "$deb"
fi
echo "$hash  $deb" | sha256sum -c
dpkg-deb -x "$deb" build/virgl
prefix=build/virgl/data/data/com.termux/files/usr
jni=build/desktop/jniLibs/arm64-v8a
cp "$prefix/libexec/virglrenderer/libvirglrenderer.so" "$jni/"
mkdir -p build/desktop/assets/licenses
cp "$prefix"/share/doc/virglrenderer/COPYING-* build/desktop/assets/licenses/
angle=build/angle.deb
angle_hash=3e421cecefc8cb5ca9c57ffe1eb38f77dc315d88d99f1018ef0fdd2add6ca330
if ! echo "$angle_hash  $angle" | sha256sum --status -c; then
    curl -fsSL https://packages.termux.dev/apt/termux-main/pool/main/a/angle-android/angle-android_2.1.24923-f09a19ce-2_aarch64.deb -o "$angle"
fi
echo "$angle_hash  $angle" | sha256sum -c
dpkg-deb -x "$angle" build/angle
angle_prefix=build/angle/data/data/com.termux/files/usr
cp "$angle_prefix"/opt/angle-android/vulkan/lib{EGL,GLESv1_CM,GLESv2}_angle.so "$jni/"
cp "$angle_prefix/share/doc/angle-android/copyright" build/desktop/assets/licenses/ANGLE.txt
cp /usr/share/common-licenses/Apache-2.0 build/desktop/assets/licenses/ANGLE-third-party.txt
# Resolve the packaged EGL libraries from nativeLibraryDir instead of Termux's prefix.
python3 - "$prefix/libexec/virglrenderer/virgl_test_server" "$jni/libvirgl_server.so" <<'PY'
from pathlib import Path
import shutil
import sys
source, server = map(Path, sys.argv[1:])
data = source.read_bytes()
for lib in [b'libEGL_angle.so', b'libGLESv2_angle.so', b'libGLESv1_CM_angle.so']:
    old = b'/data/data/com.termux/files/usr/opt/angle-android/%s/' + lib
    if data.count(old) != 1:
        raise ValueError('Unknown virgl server layout')
    data = data.replace(old, lib.ljust(len(old), b'\0'))
server.write_bytes(data)
shutil.copymode(source, server)
PY
