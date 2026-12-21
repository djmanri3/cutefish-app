#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
revision=babb5fa85f7d0d5201eaaad47acfb6001f5abaa1
repo=${CUTEFISH_FORK:-.refs/cutefish-compositor-fork}
if [[ ! -d "$repo" ]]; then
    git clone --no-checkout https://github.com/djmanri3/cutefish-compositor.git "$repo"
fi
mkdir -p build
src=build/fork
key=$(sha256sum patches/cutefish-anland.patch patches/cutefish-android-status.patch | sha256sum | cut -d' ' -f1)
if [[ ! -f "$src/.cutefish-$revision-$key" ]]; then
    stage=$(mktemp -d build/fork.XXXXXXXX)
    trap 'rm -rf "$stage"' EXIT
    git -C "$repo" archive "$revision" | tar -xf - -C "$stage"
    patch --batch -d "$stage" -p1 < patches/cutefish-anland.patch
    patch --batch -d "$stage" -p1 < patches/cutefish-android-status.patch
    touch "$stage/.cutefish-$revision-$key"
    if [[ -d "$src" ]]; then
        mv "$src" "$stage.previous"
        echo "Previous generated sources saved at $stage.previous"
    fi
    mv "$stage" "$src"
    trap - EXIT
fi
if [[ -z "${PKG_CONFIG_SYSROOT_DIR:-}" && -d .tools/seat/usr/lib/x86_64-linux-gnu/pkgconfig ]]; then
    export PKG_CONFIG_PATH="$PWD/.tools/seat/usr/lib/x86_64-linux-gnu/pkgconfig:${PKG_CONFIG_PATH:-}"
fi
out=${CUTEFISH_BUILD_DIR:-build/compositor}
cmake -S "$src" -B "$out" -G Ninja -DCUTEFISH_ANLAND_ROOT="$PWD" \
    -DBUILD_TESTING=OFF -DCUTEFISH_ENABLE_XWAYLAND=OFF "$@"
cmake --build "$out" -j "${JOBS:-4}" --target cutefish-compositor display_consumer display_daemon
