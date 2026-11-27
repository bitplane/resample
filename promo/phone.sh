#!/bin/sh
# Sets the phone up for filming the promo, and puts it back.
#
#   promo/phone.sh setup     9:16 portrait display, screen kept on, Do Not Disturb, a tidy status bar
#   promo/phone.sh restore   everything as it was (saved by setup in promo/out/phone-saved)
#
# Uses $ADB_DEVICE (adb -s) if set.
set -eu
adb() { command adb ${ADB_DEVICE:+-s "$ADB_DEVICE"} "$@"; }
saved="$(dirname "$0")/out/phone-saved"
demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" >/dev/null; }

case "${1:-}" in
setup)
    mkdir -p "$(dirname "$saved")"
    if [ ! -f "$saved" ]; then
        {
            echo "stay=$(adb shell settings get global stay_on_while_plugged_in)"
            echo "zen=$(adb shell settings get global zen_mode)"
            echo "demo=$(adb shell settings get global sysui_demo_allowed)"
            echo "autorotate=$(adb shell settings get system accelerometer_rotation)"
            echo "rotation=$(adb shell settings get system user_rotation)"
        } > "$saved"
    fi
    adb shell svc power stayon true
    adb shell settings put system accelerometer_rotation 0
    adb shell settings put system user_rotation 0
    adb shell wm size 1080x1920
    adb shell cmd notification set_dnd priority
    adb shell settings put global sysui_demo_allowed 1
    demo enter
    demo clock -e hhmm 1200
    demo battery -e level 100 -e plugged false
    demo network -e wifi show -e level 4 -e mobile hide
    demo notifications -e visible false
    adb shell pm grant net.bitplane.android.resample android.permission.RECORD_AUDIO
    ;;
restore)
    . "$saved"
    demo exit
    adb shell settings put global sysui_demo_allowed "$demo"
    adb shell wm size reset
    adb shell settings put system user_rotation "${rotation:-0}"
    adb shell settings put system accelerometer_rotation "${autorotate:-1}"
    [ "$zen" = 0 ] && adb shell cmd notification set_dnd off || true
    adb shell settings put global stay_on_while_plugged_in "$stay"
    rm -f "$saved"
    ;;
*) echo "usage: $0 setup|restore" >&2; exit 2 ;;
esac
