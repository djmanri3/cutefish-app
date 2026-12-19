#!/usr/bin/env bash
# Stage Debian ARM64 runtime files for a future PRoot rootfs, never into /usr on the host.
set -euo pipefail
cd "$(dirname "$0")/.."
out=build/compositor-arm64
stage=$(mktemp -d "$out/bundle.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
prefix=$stage/usr/local
mkdir -p "$prefix"/{bin,lib/cutefish,share/cutefish-compositor,share/doc/cutefish-anland}
install -m 755 audio-bridge/cutefish-audio "$prefix/bin/"
install -m 755 "$out/cutefish-compositor" "$prefix/bin/"
install -m 644 "$out/anland-adapter/anland/libdisplay_producer/libdisplay_producer.so" "$prefix/lib/cutefish/"
patchelf --set-rpath '$ORIGIN/../lib/cutefish' "$prefix/bin/cutefish-compositor"
cp -r build/fork/data/shell "$prefix/share/cutefish-compositor/"
cp build/fork/LICENSE* "$prefix/share/doc/cutefish-anland/"
cp anland/LICENSE "$prefix/share/doc/cutefish-anland/LICENSE.anland"
cp docs/fase-4.md "$prefix/share/doc/cutefish-anland/"
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$stage" -cf - usr |
    zstd -q -f -o "$out/cutefish-anland-arm64.tar.zst"
