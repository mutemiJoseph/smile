#!/usr/bin/env bash
# Prepare this Linux host so adb can see an Android device as a non-root user.
#
# Kali ships no Android udev rules by default, so a freshly plugged-in phone
# usually shows up as "no permissions" or not at all. This reads the device's
# real USB vendor ID rather than guessing it.
set -euo pipefail

RULES=/etc/udev/rules.d/51-android.rules

echo "== USB devices currently attached =="
lsusb
echo

read -rp "Vendor ID of the phone (4 hex chars, from the ID xxxx:yyyy above): " VID
VID=$(echo "$VID" | tr 'A-Z' 'a-z')
[[ "$VID" =~ ^[0-9a-f]{4}$ ]] || { echo "Not a 4-hex-digit vendor id: $VID" >&2; exit 1; }

echo "Writing udev rule for vendor $VID (needs sudo)…"
sudo install -d -m 755 /etc/udev/rules.d
if sudo grep -qs "idVendor==\"$VID\"" "$RULES" 2>/dev/null; then
    echo "  rule already present"
else
    echo "SUBSYSTEM==\"usb\", ATTR{idVendor}==\"$VID\", MODE=\"0664\", GROUP=\"plugdev\"" \
        | sudo tee -a "$RULES" >/dev/null
    echo "  added"
fi

sudo udevadm control --reload-rules
sudo udevadm trigger
echo

id -nG | tr ' ' '\n' | grep -qx plugdev \
    && echo "user is in plugdev: ok" \
    || echo "WARNING: add yourself to plugdev:  sudo usermod -aG plugdev $USER   (then log out/in)"

adb kill-server >/dev/null 2>&1 || true
adb start-server >/dev/null 2>&1 || true
echo
echo "== adb devices =="
adb devices -l
echo
echo "Expect '<serial>  device'."
echo "  'unauthorized'      -> accept the USB-debugging prompt on the phone"
echo "  'no permissions'    -> unplug/replug, or re-run this script"
echo "  nothing listed      -> enable Developer options > USB debugging, and set"
echo "                         the USB mode to File transfer (MTP) rather than Charging"
