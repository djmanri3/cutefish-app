#!/usr/bin/env bash
# Cold-start the installed debug APK. Unlike test-device.sh, use the real Debian compositor.
set -euo pipefail
package=org.cutefish.android
adb shell am start -S -W -n "$package/.MainActivity"
pid=$(adb shell pidof "$package" | tr -d '\r')
deadline=$((SECONDS + 180))
while true; do
    logs=$(adb logcat -d --pid="$pid" -s Cutefish:I CutefishSession:I Desktop:I AndroidRuntime:E)
    if [[ "$logs" == *"Cutefish: FAILED"* || "$logs" == *"FATAL EXCEPTION"* ||
          "$logs" == *"cutefish-compositor exited"* || $SECONDS -ge $deadline ]] ||
          ! adb shell "test -d /proc/$pid"; then
        echo "$logs" >&2
        exit 1
    fi
    if [[ "$logs" == *"16/16 Cierre limpio preparado: OK"* ]]; then
        grep '/16 ' <<<"$logs"
        [[ "$logs" == *"Listening on Wayland socket cutefish-0"* &&
           "$logs" == *"Desktop PRESENTED"* && "$logs" == *"11/16 Estabilización: OK"* ]]
        adb shell run-as "$package" test -S files/desktop/run/cutefish-0
        break
    fi
    sleep 1
done
