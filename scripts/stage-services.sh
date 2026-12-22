#!/usr/bin/env bash
# Stage the appearance service from the same ARM64 image as the desktop.
set -euo pipefail
cd "$(dirname "$0")/.."
image=${CUTEFISH_ARM_IMAGE:-cutefish-fork-builder:arm64-validation}
container=$(docker create --platform linux/arm64 --network none --entrypoint /bin/true "$image")
trap 'docker rm "$container" >/dev/null' EXIT
out=build/debian/core-package/usr
mkdir -p "$out/bin" "$out/share/doc/cutefish-core" "$out/share/cutefish-services"
docker cp "$container:/usr/bin/cutefish-services" "$out/bin/"
docker cp "$container:/usr/share/cutefish-services/." "$out/share/cutefish-services/"
docker cp -L "$container:/usr/share/doc/cutefish-core/copyright" "$out/share/doc/cutefish-core/copyright"
readelf -h "$out/bin/cutefish-services" | grep -q AArch64
mkdir -p build/arm-desktop/licenses
cp "$out/share/doc/cutefish-core/copyright" build/arm-desktop/licenses/cutefish-core.txt
