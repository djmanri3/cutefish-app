#!/usr/bin/env bash
# Extract the original Cutefish desktop from the same Debian image as build-arm64.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
image=${CUTEFISH_ARM_IMAGE:-cutefish-fork-builder:arm64-validation}
out=build/arm-desktop
# Reuse the staged desktop while the recorded image still matches. If the image
# is gone, keep the staged artifacts instead of failing the whole staging.
if [[ -f $out/.image && $out/.image -nt $0 ]]; then
    id=$(docker image inspect --format '{{.Id}}' "$image" 2>/dev/null || true)
    if [[ -z $id || $(cat "$out/.image") == "$id" ]]; then
        [[ -z $id ]] && echo "stage-shell: $image unavailable; reusing staged desktop" >&2
        if [[ -f $out/settings/images/sidebar/dark/dock.svg ]]; then
            exit 0
        fi
    fi
fi
id=$(docker image inspect --format '{{.Id}}' "$image" 2>/dev/null || true)
if [[ -z $id && -f $out/.image ]]; then
    # SVG assets are architecture independent; retain the staged ARM binaries.
    fallback=cutefish-fork-builder:validation
    container=$(docker create --network none --entrypoint /bin/true "$fallback")
    trap 'docker rm "$container" >/dev/null' EXIT
    mkdir -p "$out/settings"
    docker cp "$container:/usr/share/cutefish-settings/images" "$out/settings/"
    exit 0
fi
container=$(docker create --platform linux/arm64 --network none --entrypoint /bin/true "$image")
trap 'docker rm "$container" >/dev/null' EXIT
mkdir -p "$out"/{bin,applications,icons,licenses}
docker cp "$container:/usr/share/backgrounds/cutefishos/default.jpg" "$out/default.jpg"
docker cp "$container:/usr/share/icons/Cutefish" "$out/icons/"
mkdir -p "$out/settings"
docker cp "$container:/usr/share/cutefish-settings/images" "$out/settings/"
apps=(calculator filemanager terminal settings text-editor system-monitor)
for package in "${apps[@]}" icon-theme wallpapers toolkit; do
    docker cp -L "$container:/usr/share/doc/cutefish-$package/copyright" "$out/licenses/cutefish-$package.txt"
done
for app in "${apps[@]}"; do
    docker cp "$container:/usr/bin/cutefish-$app" "$out/bin/"
    docker cp "$container:/usr/share/applications/cutefish-$app.desktop" "$out/applications/"
done
mkdir -p "$out/audio"
for command in pipewire wireplumber pipewire-pulse pw-cat pw-dump; do
    docker cp -L "$container:/usr/bin/$command" "$out/bin/$command"
done
for component in pipewire wireplumber; do
    docker cp "$container:/usr/share/$component" "$out/audio/"
done
echo "$id" > "$out/.image"
