#!/usr/bin/env bash
# Stage the official Debian rootfs and the Android build of PRoot for the APK.
set -euo pipefail
cd "$(dirname "$0")/.."

out=build/debian
assets=build/desktop/assets
jni=build/desktop/jniLibs/arm64-v8a
mkdir -p "$out/debs" "$assets" "$jni"

fetch() {
    local relative=$1 hash=$2 file=$out/debs/${1##*/}
    if ! echo "$hash  $file" | sha256sum --status -c; then
        curl -fsSL --retry 2 "https://packages.termux.dev/apt/termux-main/$relative" -o "$file"
    fi
    echo "$hash  $file" | sha256sum -c
    dpkg-deb -x "$file" "$out/termux"
}
fetch pool/main/p/proot/proot_5.1.107.105_aarch64.deb da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439
fetch pool/main/libt/libtalloc/libtalloc_2.6.0_aarch64.deb 9e1a28ccd53d96cf3f45ee51275f006f642cada4ee551dc38a1a96d4978d753d
fetch pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb 0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6

prefix=$out/termux/data/data/com.termux/files/usr
python3 - "$prefix/bin/proot" "$jni/libcutefish_proot.so" <<'PY'
import sys
from pathlib import Path

binary = Path(sys.argv[1]).read_bytes()
old, new = b"libtalloc.so.2\0", b"libtalloc_p.so\0"
if len(old) != len(new) or binary.count(old) != 1:
    raise SystemExit("Unexpected PRoot dependency layout")
Path(sys.argv[2]).write_bytes(binary.replace(old, new))
PY
cp -L "$prefix/lib/libtalloc.so.2" "$jni/libtalloc_p.so"
cp "$prefix/lib/libandroid-shmem.so" "$jni/"
cp "$prefix/libexec/proot/loader" "$jni/libcutefish_proot_loader.so"
mkdir -p "$assets/licenses"
cp "$prefix/share/doc/libandroid-shmem/copyright" "$assets/licenses/libandroid-shmem.txt"
cp rootfs/start-debian.sh "$assets/debian-shell.sh"

image=$(sha256sum rootfs/debian.Dockerfile | cut -d' ' -f1)
if [[ ! -s "$assets/debian.tgz" || ! -f "$out/image" || $(cat "$out/image") != "$image" || $0 -nt "$assets/debian.tgz" ]]; then
    docker build --platform linux/arm64 -f rootfs/debian.Dockerfile -t cutefish-debian-rootfs:local rootfs
    container=$(docker create --platform linux/arm64 --network none cutefish-debian-rootfs:local)
    trap 'docker rm "$container" >/dev/null' EXIT
    docker export "$container" > "$out/debian.tar"
    python3 - "$out/debian.tar" "$out/debian.tar.gz" <<'PY'
import sys
import tarfile
from copy import copy

with tarfile.open(sys.argv[1]) as source, tarfile.open(sys.argv[2], "w:gz") as result:
    directory = tarfile.TarInfo("debian")
    directory.type, directory.mode = tarfile.DIRTYPE, 0o700
    result.addfile(directory)
    for original in source:
        member = copy(original)
        if member.name in {".dockerenv", "dev/console", "etc/hostname", "etc/hosts", "etc/resolv.conf"}:
            continue
        member.name = "debian/" + member.name
        if member.islnk():
            # Android app files cannot be hard-linked. Keep both paths as regular files.
            with source.extractfile(original) as contents:
                member.type = tarfile.REGTYPE
                member.size = source.getmember(original.linkname).size
                member.linkname = ""
                result.addfile(member, contents)
        else:
            result.addfile(member, source.extractfile(original) if member.isfile() else None)
    for name in ("hostname", "hosts", "resolv.conf"):
        result.addfile(tarfile.TarInfo("debian/etc/" + name))
PY
    rm "$out/debian.tar"
    mv "$out/debian.tar.gz" "$assets/debian.tgz"
    echo "$image" > "$out/image"
fi

# Keep sudo available offline when upgrading an existing Debian installation.
if ! compgen -G "$out/debs/sudo_*_arm64.deb" >/dev/null; then
    docker run --rm --platform linux/arm64 -v "$PWD/$out/debs:/out" \
        --entrypoint /bin/sh debian:trixie-slim -c \
        'set -e; apt-get update -qq; cd /out; apt-get download sudo >/dev/null'
fi
downloaded=("$out"/debs/sudo_*_arm64.deb)
[[ -f ${downloaded[0]} ]]
cp "${downloaded[0]}" "$assets/sudo.deb"
