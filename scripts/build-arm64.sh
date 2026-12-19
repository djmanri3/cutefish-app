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
    for part in usr/include usr/lib/aarch64-linux-gnu usr/lib/gcc usr/lib/linux usr/share/pkgconfig usr/share/wayland-protocols usr/share/wayland; do
        mkdir -p "$sysroot/$part"
        docker cp "$container:/$part/." "$sysroot/$part/"
    done
    ln -sfn usr/lib "$sysroot/lib"
    touch "$sysroot/.ready"
fi
ln -sfn aarch64-linux-gnu/ld-linux-aarch64.so.1 "$sysroot/usr/lib/ld-linux-aarch64.so.1"
mkdir -p "$sysroot/usr/bin"
ln -sfn "$(command -v wayland-scanner)" "$sysroot/usr/bin/wayland-scanner"
export PKG_CONFIG_SYSROOT_DIR="$sysroot"
export PKG_CONFIG_LIBDIR="$sysroot/usr/lib/aarch64-linux-gnu/pkgconfig:$sysroot/usr/share/pkgconfig"
unset PKG_CONFIG_PATH
export CUTEFISH_BUILD_DIR=build/compositor-arm64
scripts/build-compositor.sh -DCMAKE_TOOLCHAIN_FILE="$PWD/scripts/debian-arm64.cmake" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_FLAGS_RELEASE="-O1 -DNDEBUG" "$@"
