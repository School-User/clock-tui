#!/usr/bin/env bash
# Build clock.tui, install it on the USB-connected device, and wire up the
# desktop side (host agent service + configurator menu entry).
set -euo pipefail

cd "$(dirname "$0")"
PROJECT=$(pwd)

KIOSK=0
SERVICE=1
DESKTOP=1

usage() {
    cat <<EOF
usage: $0 [options]

  --kiosk        make clock.tui the HOME app (boots straight into the clock)
  --no-service   skip installing the systemd --user agent
  --no-desktop   skip installing the .desktop entry
  -h, --help     this text

env:
  CLOCK_SERIAL   adb serial to use when several devices are attached
  ANDROID_HOME   Android SDK location (default: ~/Android/Sdk)
EOF
}

for arg in "$@"; do
    case "$arg" in
        --kiosk)      KIOSK=1 ;;
        --no-service) SERVICE=0 ;;
        --no-desktop) DESKTOP=0 ;;
        -h|--help)    usage; exit 0 ;;
        *) echo "unknown option: $arg" >&2; usage; exit 1 ;;
    esac
done

for cmd in adb javac keytool; do
    command -v "$cmd" >/dev/null || { echo "missing dependency: $cmd" >&2; exit 1; }
done

SERIAL="${CLOCK_SERIAL:-$(adb devices | awk '$2 == "device" {print $1; exit}')}"
if [ -z "${SERIAL:-}" ]; then
    echo "no adb device found — plug the clock in and authorize USB debugging" >&2
    exit 1
fi

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
if [ ! -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
    echo "Android build-tools 34.0.0 not found in $ANDROID_HOME" >&2
    echo "install platform-tools + build-tools;34.0.0, or set ANDROID_HOME" >&2
    exit 1
fi

echo "==> building"
./build.sh

echo "==> installing on $SERIAL"
adb -s "$SERIAL" install -r build/clock-tui.apk
adb -s "$SERIAL" shell am start -n tui.clock/.MainActivity >/dev/null 2>&1 || true

if [ "$KIOSK" = 1 ]; then
    echo "==> setting clock.tui as the HOME app"
    adb -s "$SERIAL" shell cmd package set-home-activity tui.clock/.MainActivity
fi

if [ "$SERVICE" = 1 ] && systemctl --user show-environment >/dev/null 2>&1; then
    echo "==> installing the host agent service"
    mkdir -p "$HOME/.config/systemd/user"
    sed "s|@PROJECT@|$PROJECT|g" contrib/clock-tui-hoststats.service \
        > "$HOME/.config/systemd/user/clock-tui-hoststats.service"
    systemctl --user daemon-reload
    systemctl --user enable --now clock-tui-hoststats.service
else
    echo "==> skipping the user service (no systemd --user, or --no-service)"
fi

if [ "$DESKTOP" = 1 ]; then
    echo "==> installing the desktop entry"
    mkdir -p "$HOME/.local/share/applications"
    sed "s|@PROJECT@|$PROJECT|g" contrib/clock-tui-config.desktop \
        > "$HOME/.local/share/applications/clock-tui-config.desktop"
    if command -v update-desktop-database >/dev/null; then
        update-desktop-database "$HOME/.local/share/applications" >/dev/null 2>&1 || true
    fi
fi

cat <<EOF

Installed.

  start     adb -s $SERIAL shell am start -n tui.clock/.MainActivity
  configure python3 $PROJECT/configurator/clock-config.py
  agent     systemctl --user status clock-tui-hoststats
  backup    $PROJECT/backup.sh
EOF

if [ "$KIOSK" = 1 ]; then
    echo "  kiosk     on — reboot the device to land on the clock"
else
    echo "  kiosk     off — rerun with --kiosk to boot straight into the clock"
fi
