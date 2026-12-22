#!/system/bin/sh
set -eu

export LD_LIBRARY_PATH="$CUTEFISH_NATIVE_DIR"
export PROOT_LOADER="$CUTEFISH_NATIVE_DIR/libcutefish_proot_loader.so"
export PROOT_TMP_DIR="$XDG_RUNTIME_DIR"

export GALLIUM_DRIVER="${CUTEFISH_GUEST_GALLIUM_DRIVER:-${GALLIUM_DRIVER:-llvmpipe}}"
if [ "${GALLIUM_DRIVER:-}" = virpipe ]; then
    export VTEST_SOCKET_NAME=/run/cutefish/virgl
fi

shared_memory="$CUTEFISH_DEBIAN_ROOT/dev/shm"
if [ ! -d "$shared_memory" ]; then
    /system/bin/mkdir -m 700 -p "$shared_memory"
fi

guest_identity=--change-id=1000:1000
guest_user=cutefish
guest_home=/home/cutefish
if [ "${1:-}" = --root ]; then
    guest_identity=--root-id
    guest_user=root
    guest_home=/root
    shift
fi
if [ "$#" -eq 0 ]; then set -- /bin/bash -l; fi

working_dir=$guest_home
case "$1" in
    --cwd=*) working_dir=${1#--cwd=}; shift ;;
esac

if [ "$1" = /usr/bin/chromium ]; then
    shift
    # Chromium does not use Cutefish's appearance service directly. Follow
    # the current desktop choice when starting a new browser process.
    if /system/bin/grep -q '^DarkMode=true$' "$HOME/.config/cutefish/services.conf" 2>/dev/null; then
        set -- --force-dark-mode "$@"
    fi
    # Switches used for the desktop launcher only. Keep Chromium's default
    # sandbox when the Android kernel exposes both namespaces to this process.
    if [ ! -e /proc/self/ns/user ] || [ ! -e /proc/self/ns/pid ]; then
        set -- --no-sandbox "$@"
    fi
    set -- /usr/bin/chromium --ozone-platform=wayland "$@"
fi

storage_bind=
if [ -n "${CUTEFISH_ANDROID_STORAGE:-}" ] && [ -r "$CUTEFISH_ANDROID_STORAGE" ]; then
    storage_bind="--bind=$CUTEFISH_ANDROID_STORAGE"
fi

exec "$CUTEFISH_NATIVE_DIR/libcutefish_proot.so" \
    --rootfs="$CUTEFISH_DEBIAN_ROOT" "$guest_identity" \
    --kill-on-exit --link2symlink --cwd="$working_dir" \
    --bind=/dev --bind="$shared_memory:/dev/shm" \
    --bind=/proc --bind=/sys --bind="$HOME:/root" \
    --bind="$HOME:/home/cutefish" \
    --bind="$CUTEFISH_DEBIAN_DNS:/etc/resolv.conf" \
    --bind="$XDG_RUNTIME_DIR:/run/cutefish" ${storage_bind:+"$storage_bind"} \
    /usr/bin/env -u LD_LIBRARY_PATH -u FONTCONFIG_FILE -u XKB_CONFIG_ROOT \
    -u LIBGL_DRIVERS_PATH -u __EGL_VENDOR_LIBRARY_FILENAMES \
    -u DBUS_SYSTEM_BUS_ADDRESS \
    HOME="$guest_home" USER="$guest_user" LOGNAME="$guest_user" SHELL=/bin/bash \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    TMPDIR=/tmp XDG_DATA_DIRS=/usr/local/share:/usr/share XDG_RUNTIME_DIR=/run/cutefish \
    DBUS_SESSION_BUS_ADDRESS=unix:path=/run/cutefish/bus \
    GSETTINGS_BACKEND=keyfile \
    PULSE_SERVER=unix:/run/cutefish/pulse/native "$@"
