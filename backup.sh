#!/usr/bin/env bash
# Back up the running clock config (device + desktop side) into backups/<stamp>/
# and a matching .tar.gz. Everything needed to restore is included.
set -euo pipefail
cd "$(dirname "$0")"

SERIAL=$(adb devices | awk '$2 == "device" { print $1; exit }')
if [ -z "${SERIAL:-}" ]; then
    echo "error: no authorized adb device" >&2
    exit 1
fi

STAMP=$(date +%Y%m%d-%H%M%S)
DIR="backups/$STAMP"
mkdir -p "$DIR"

# --- device app settings
adb -s "$SERIAL" exec-out cat /sdcard/Android/data/tui.clock/files/config.json \
    > "$DIR/device-config.json"
adb -s "$SERIAL" exec-out cat /sdcard/Android/data/tui.clock/files/pages.json \
    > "$DIR/pages.json" 2>/dev/null || echo '{"pages": []}' > "$DIR/pages.json"
adb -s "$SERIAL" shell "settings get system screen_brightness"      > "$DIR/brightness.txt" || true
adb -s "$SERIAL" shell "settings get system screen_brightness_mode" >> "$DIR/brightness.txt" || true
adb -s "$SERIAL" shell "settings get global zen_mode"               > "$DIR/zen_mode.txt" || true
adb -s "$SERIAL" shell "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1" \
    > "$DIR/home_activity.txt" || true

# --- desktop side
cp -f "$HOME/.config/clock-tui/weather.json" "$DIR/weather.json" 2>/dev/null || true
cp -f "$HOME/.config/systemd/user/clock-tui-hoststats.service" "$DIR/" 2>/dev/null || true
cp -f build/clock-tui.apk "$DIR/" 2>/dev/null || true

{
    echo "created: $(date -Is)"
    echo "device:  $SERIAL"
    printf "model:   %s\n" "$(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')"
    printf "android: %s (api %s)\n" \
        "$(adb -s "$SERIAL" shell getprop ro.build.version.release | tr -d '\r')" \
        "$(adb -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')"
} > "$DIR/info.txt"

cat > "$DIR/restore.sh" <<'EOS'
#!/usr/bin/env bash
# Restore this clock.tui backup. Run from this directory with a device attached.
set -euo pipefail
cd "$(dirname "$0")"
SERIAL=${1:-$(adb devices | awk '$2 == "device" { print $1; exit }')}
[ -n "${SERIAL:-}" ] || { echo "no adb device"; exit 1; }

echo "== app"
adb -s "$SERIAL" install -r clock-tui.apk
adb -s "$SERIAL" shell "mkdir -p /sdcard/Android/data/tui.clock/files"
adb -s "$SERIAL" push device-config.json /sdcard/Android/data/tui.clock/files/config.json
if [ -f pages.json ]; then
    adb -s "$SERIAL" push pages.json /sdcard/Android/data/tui.clock/files/pages.json
fi
adb -s "$SERIAL" shell am force-stop tui.clock
adb -s "$SERIAL" shell am start -n tui.clock/.MainActivity

echo "== kiosk + screen"
adb -s "$SERIAL" shell cmd package set-home-activity tui.clock/.MainActivity
adb -s "$SERIAL" shell settings put system screen_brightness_mode 0
adb -s "$SERIAL" shell settings put system screen_brightness 255
adb -s "$SERIAL" shell cmd notification set_dnd none

if [ -f weather.json ]; then
    echo "== desktop agent"
    mkdir -p "$HOME/.config/clock-tui" "$HOME/.config/systemd/user"
    cp weather.json "$HOME/.config/clock-tui/weather.json"
    if [ -f clock-tui-hoststats.service ]; then
        cp clock-tui-hoststats.service "$HOME/.config/systemd/user/"
        systemctl --user daemon-reload
        systemctl --user enable --now clock-tui-hoststats.service
    fi
fi
echo "done"
EOS
chmod +x "$DIR/restore.sh"

tar -czf "backups/clock-tui-$STAMP.tar.gz" -C backups "$STAMP"

echo "backup: $(pwd)/$DIR"
echo "archive: $(pwd)/backups/clock-tui-$STAMP.tar.gz"
ls -la "$DIR"
