#!/usr/bin/env bash
# Set ANDROID_SERIAL when multiple devices are connected.
set -euo pipefail
cd "$(dirname "$0")/.."
package=org.cutefish.android
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n "$package/.MainActivity" --ez diagnostics true
pid=$(adb shell pidof "$package" | tr -d '\r')
deadline=$((SECONDS + 20))
while true; do
    logs=$(adb logcat -d --pid="$pid" -s Cutefish:I AndroidRuntime:E)
    if [[ "$logs" == *FAILED* || "$logs" == *"FATAL EXCEPTION"* || $SECONDS -ge $deadline ]]; then
        echo "$logs" >&2
        exit 1
    fi
    if [[ "$logs" == *RUNNING* && "$logs" == *"Surface PixelCopy: true"* ]]; then
        echo "$logs"
        [[ "$logs" == *"Anland OK:"* && "$logs" == *"Transport OK:"* && "$logs" == *"Surface PRESENTED"* ]]
        break
    fi
    sleep 0.2
done
adb shell run-as "$package" test -S files/display_daemon.sock
adb shell dumpsys activity services "$package" | grep 'isForeground=true'
