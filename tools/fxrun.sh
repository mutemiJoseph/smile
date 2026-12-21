#!/bin/bash
# Effects rig: tools/fxrun.sh <flame|lightning> [open|fist|/device/path.jpg] [outdir]
# Runs an effect on the attached phone, leaves it on, prints the pipeline's stats.
fx=${1:-flame}; pose=${2:-fist}; out=${3:-/tmp/fx}; mkdir -p "$out"
F=/sdcard/Android/data/io.giktek.smile/files
adb shell "echo $pose > $F/fxfake"
adb shell am force-stop io.giktek.smile
adb shell am start -n io.giktek.smile/.MainActivity >/dev/null; sleep 4
ui() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml | tr '>' '\n' | grep -E "text=\"$1\"" | head -1 | sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/'; }
tap() { read a b c d <<<"$(ui "$1")"; [ -z "$a" ] && { echo "no $1"; return 1; }; adb shell input tap $(((a+c)/2)) $(((b+d)/2)); sleep 0.8; }
adb shell input tap 360 128; sleep 1
tap EFFECTS || adb shell input tap 658 1200; sleep 1
if [ "$fx" = lightning ]; then tap Lightning; else tap Flame; fi
sleep 1; tap Done; sleep ${4:-6}
adb exec-out screencap -p > "$out/$fx-$(basename "$pose").png"
adb shell tail -4 $F/gl-events.txt
