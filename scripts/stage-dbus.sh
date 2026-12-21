#!/usr/bin/env bash
# Supply the private ARM64 session bus used by the desktop and Settings.
set -euo pipefail
cd "$(dirname "$0")/.."
package=build/debian/debs/dbus-daemon_arm64.deb
binary=build/debian/dbus-package/usr/bin/dbus-daemon
library=build/debian/dbus-package/usr/lib/aarch64-linux-gnu/libdbus-1.so.3
if [[ ! -x $binary || ! -e $library ]]; then
    mkdir -p "$(dirname "$package")"
    docker run --rm --platform linux/arm64 -v "$PWD/build/debian/debs:/out" \
        --entrypoint /bin/sh debian:trixie-slim -c \
        'set -e; apt-get update -qq; cd /out; apt-get download dbus-daemon libdbus-1-3 >/dev/null'
    downloaded=(build/debian/debs/dbus-daemon_*_arm64.deb)
    dbus_library=(build/debian/debs/libdbus-1-3_*_arm64.deb)
    [[ -f ${downloaded[0]} && -f ${dbus_library[0]} ]]
    cp "${downloaded[0]}" "$package"
    dpkg-deb -x "$package" build/debian/dbus-package
    dpkg-deb -x "${dbus_library[0]}" build/debian/dbus-package
fi
readelf -h "$binary" | grep -q 'AArch64'
readelf --version-info "$library" > build/debian/dbus-version.txt
grep -q 'LIBDBUS_PRIVATE_' build/debian/dbus-version.txt
