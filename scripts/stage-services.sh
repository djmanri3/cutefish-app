#!/usr/bin/env bash
# Stage the upstream appearance service for ARM64.
set -euo pipefail
cd "$(dirname "$0")/.."
binary=build/debian/core-package/usr/bin/cutefish-services
version='1.0~git20261220144025.49346bf-1+ci20261220211427'
package="build/debian/debs/cutefish-core_${version}_arm64.deb"
hash=a9a8e810faafb2f09a7af010e1d233091cb37cc3015da282a264be452eaf286a
if [[ ! -x $binary ]]; then
    mkdir -p build/debian/debs
    if ! echo "$hash  $package" | sha256sum --status -c; then
      docker run --rm --platform linux/arm64 \
        -v "$PWD/build/debian/debs:/out" \
        -v "$PWD/.refs/cutefish-compositor-fork/docker/cutefish.asc:/etc/apt/keyrings/cutefish.asc:ro" \
        --entrypoint /bin/sh debian:trixie-slim -c '
          set -e
          echo "deb [signed-by=/etc/apt/keyrings/cutefish.asc] https://download.cutefish.org/debian trixie-nightly main" > /etc/apt/sources.list.d/cutefish.list
          apt-get -o Acquire::https::Verify-Peer=false -o Acquire::https::Verify-Host=false update -qq
          cd /out
          apt-get -o Acquire::https::Verify-Peer=false -o Acquire::https::Verify-Host=false download cutefish-core=1.0~git20261220144025.49346bf-1+ci20261220211427 >/dev/null
        '
    fi
    echo "$hash  $package" | sha256sum --status -c
    dpkg-deb -x "$package" build/debian/core-package
fi
readelf -h "$binary" | grep -q AArch64
mkdir -p build/arm-desktop/licenses
cp build/debian/core-package/usr/share/doc/cutefish-core/copyright \
   build/arm-desktop/licenses/cutefish-core.txt
