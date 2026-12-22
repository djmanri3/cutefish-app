#!/usr/bin/env bash
# Extract headers and libraries from an existing Debian ARM64 build image.
set -euo pipefail
cd "$(dirname "$0")/.."
sysroot=$PWD/build/arm-sysroot
image=${CUTEFISH_ARM_IMAGE:-cutefish-fork-builder:arm64-validation}
if [[ ! -f "$sysroot/.ready" ]]; then
    mkdir -p "$sysroot"
    container=$(docker create --platform linux/arm64 --network none --entrypoint /bin/true "$image")
    trap 'docker rm "$container" >/dev/null' EXIT
    docker export "$container" | tar -xf - -C "$sysroot" \
        usr/include usr/lib/aarch64-linux-gnu usr/lib/gcc usr/lib/linux \
        usr/share/pkgconfig usr/share/wayland-protocols usr/share/wayland
    ln -sfn usr/lib "$sysroot/lib"
    touch "$sysroot/.ready"
fi
# The upstream Cutefish audio target exports host-absolute PipeWire include
# paths. Point them into this sysroot for cross-compilation on a clean runner.
python3 - "$sysroot" <<'PY'
from pathlib import Path
import sys

target = Path(sys.argv[1]) / 'usr/lib/aarch64-linux-gnu/cmake/CutefishClients/CutefishClientaudioTargets.cmake'
source = target.read_text()
old = '/usr/include/pipewire-0.3;/usr/include/spa-0.2;/usr/include/spa-0.2'
new = '${_IMPORT_PREFIX}/include/pipewire-0.3;${_IMPORT_PREFIX}/include/spa-0.2;${_IMPORT_PREFIX}/include/spa-0.2'
if old in source:
    target.write_text(source.replace(old, new))
elif new not in source:
    raise SystemExit(f'Unexpected Cutefish audio target layout: {target}')
PY
ln -sfn aarch64-linux-gnu/ld-linux-aarch64.so.1 "$sysroot/usr/lib/ld-linux-aarch64.so.1"
mkdir -p "$sysroot/usr/bin"
ln -sfn "$(command -v wayland-scanner)" "$sysroot/usr/bin/wayland-scanner"
export PKG_CONFIG_SYSROOT_DIR="$sysroot"
export PKG_CONFIG_LIBDIR="$sysroot/usr/lib/aarch64-linux-gnu/pkgconfig:$sysroot/usr/share/pkgconfig"
unset PKG_CONFIG_PATH
export CUTEFISH_BUILD_DIR=build/compositor-arm64
scripts/build-compositor.sh -DCMAKE_TOOLCHAIN_FILE="$PWD/scripts/debian-arm64.cmake" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_FLAGS_RELEASE="-O1 -DNDEBUG" "$@"
