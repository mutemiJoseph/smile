#!/usr/bin/env bash
# A/B capture rig: shoots the same scene with smile and the stock Tecno camera,
# back to back, pulls both, and writes a comparison sheet plus a metrics table.
#
#   tools/abshoot.sh <scene> [iphone.jpg]
#
# Output: probe/ab/<scene>/{smile.jpg,stock.jpg,iphone.jpg?,sheet.jpg,metrics.txt}
# Keep the phone still between the two shots (a tripod or a book against a wall).
set -euo pipefail

scene=${1:?usage: abshoot.sh <scene> [iphone.jpg]}
iphone=${2:-}
root=$(cd "$(dirname "$0")/.." && pwd)
out="$root/probe/ab/$scene"
mkdir -p "$out"

# Shutter positions on the KM5 (720x1600). Override for other devices.
SMILE_SHUTTER=${SMILE_SHUTTER:-"360 1456"}
STOCK_SHUTTER=${STOCK_SHUTTER:-"360 1374"}

newest() { adb shell "ls -t $1 2>/dev/null | head -1" | tr -d '\r'; }

# Taps the shutter, then waits (up to 20 s) for a new file to appear in $1.
shoot() {
    local dir=$1 tap=$2 before after
    before=$(newest "$dir")
    adb shell input tap $tap
    for _ in $(seq 40); do
        sleep 0.5
        after=$(newest "$dir")
        if [[ -n "$after" && "$after" != "$before" ]]; then
            # A file that is still being written has a changing size.
            sleep 1.5; echo "$after"; return
        fi
    done
    echo "timed out waiting for a photo in $dir" >&2; return 1
}

echo "smile..."
adb shell am start -n io.giktek.smile/.MainActivity >/dev/null
sleep 5   # let AE, AWB and our scene estimate settle
f=$(shoot /sdcard/DCIM/smile "$SMILE_SHUTTER")
adb pull "/sdcard/DCIM/smile/$f" "$out/smile.jpg" >/dev/null

echo "stock..."
adb shell am start -n com.transsion.camera/.app.CameraActivity >/dev/null
sleep 4
f=$(shoot /sdcard/DCIM/Camera "$STOCK_SHUTTER")
adb pull "/sdcard/DCIM/Camera/$f" "$out/stock.jpg" >/dev/null

adb shell am start -n io.giktek.smile/.MainActivity >/dev/null

shots=("$out/smile.jpg" "$out/stock.jpg")
if [[ -n "$iphone" ]]; then cp "$iphone" "$out/iphone.jpg"; shots+=("$out/iphone.jpg"); fi

python3 "$root/tools/sim/sheet.py" "$out/sheet.jpg" "${shots[@]}"
python3 "$root/tools/sim/metrics.py" "${shots[@]}" | tee "$out/metrics.txt"
echo "sheet: $out/sheet.jpg"
