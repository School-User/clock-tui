#!/usr/bin/env bash
# Build clock.tui, install it on the USB-connected device, and wire up the
# desktop side (host agent service + configurator menu entry).
set -euo pipefail

cd "$(dirname "$0")"
PROJECT=$(pwd)

KIOSK=0
SERVICE=1
DESKTOP=1
ASSUME_YES=0
NO_DEPS=0
CHECK=0

usage() {
    cat <<EOF
usage: $0 [options]

  --kiosk        make clock.tui the HOME app (boots straight into the clock)
  --no-service   skip installing the systemd --user agent
  --no-desktop   skip installing the .desktop entry
  --yes          install missing distro packages without prompting
  --no-deps      never touch the package manager; fail if deps are missing
  --check        show the detected distro, package manager and missing deps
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
        --yes|-y)     ASSUME_YES=1 ;;
        --no-deps)    NO_DEPS=1 ;;
        --check)      CHECK=1 ;;
        -h|--help)    usage; exit 0 ;;
        *) echo "unknown option: $arg" >&2; usage; exit 1 ;;
    esac
done

# ------------------------------------------------------------- dependencies

# Package that provides a missing command, per package manager.  A space in
# the value means several packages (GTK4 needs the GObject bindings too).
pkg_for() {
    local pm="$1" dep="$2"
    case "$dep" in
        adb)
            case "$pm" in
                apt-get) echo "adb" ;;
                pacman|dnf|zypper|apk|xbps-install) echo "android-tools" ;;
            esac ;;
        javac|keytool)
            case "$pm" in
                pacman) echo "jdk-openjdk" ;;
                apt-get) echo "default-jdk-headless" ;;
                dnf|zypper) echo "java-17-openjdk-devel" ;;
                apk|xbps-install) echo "openjdk17" ;;
            esac ;;
        python3)
            case "$pm" in
                pacman) echo "python" ;;
                apt-get|dnf|zypper|apk|xbps-install) echo "python3" ;;
            esac ;;
        gtk4)
            case "$pm" in
                pacman) echo "python-gobject gtk4" ;;
                apt-get) echo "python3-gi gir1.2-gtk-4.0" ;;
                dnf) echo "python3-gobject gtk4" ;;
                zypper) echo "python3-gobject typelib-1_0-Gtk-4_0" ;;
                apk) echo "py3-gobject3 gtk4.0" ;;
                xbps-install) echo "python3-gobject gtk4" ;;
            esac ;;
    esac
}

detect_pm() {
    local pm
    for pm in pacman apt-get dnf zypper apk xbps-install; do
        if command -v "$pm" >/dev/null 2>&1; then
            printf '%s' "$pm"
            return 0
        fi
    done
    return 1
}

distro_name() {
    if [ -r /etc/os-release ]; then
        # shellcheck disable=SC1091
        . /etc/os-release
        printf '%s' "${PRETTY_NAME:-${NAME:-Linux}}"
    else
        printf 'Linux'
    fi
}

gtk_ok() {
    python3 -c 'import gi; gi.require_version("Gtk", "4.0"); from gi.repository import Gtk' \
        >/dev/null 2>&1
}

# Newline-separated list of what is missing (empty when everything is there).
missing_deps() {
    local cmd
    for cmd in adb javac keytool python3; do
        command -v "$cmd" >/dev/null 2>&1 || printf '%s\n' "$cmd"
    done
    if [ "$DESKTOP" = 1 ]; then
        if ! command -v python3 >/dev/null 2>&1 || ! gtk_ok; then
            printf 'gtk4\n'
        fi
    fi
}

install_deps() {
    local missing_str="$1"
    local pm distro pkgs dep reply
    local missing=()
    while IFS= read -r dep; do
        [ -n "$dep" ] && missing+=("$dep")
    done <<< "$missing_str"

    pm=$(detect_pm) || pm=""
    distro=$(distro_name)
    echo "==> system: $distro${pm:+ · $pm}"

    if [ ${#missing[@]} -eq 0 ]; then
        return 0
    fi

    echo "missing dependencies: ${missing[*]}" >&2
    if [ -z "$pm" ]; then
        cat >&2 <<EOF
no supported package manager found (looked for pacman, apt-get, dnf,
zypper, apk, xbps-install). install these by hand, then rerun:
  ${missing[*]}
EOF
        exit 1
    fi

    pkgs=$(for dep in "${missing[@]}"; do pkg_for "$pm" "$dep"; done \
        | tr ' ' '\n' | awk 'NF && !seen[$0]++' | tr '\n' ' ')
    if [ -z "$pkgs" ]; then
        echo "no package mapping for $pm; install by hand: ${missing[*]}" >&2
        exit 1
    fi
    echo "packages:         ${pkgs% }"

    if [ "$NO_DEPS" = 1 ]; then
        echo "not installing (--no-deps); install them, then rerun." >&2
        exit 1
    fi
    if [ "$ASSUME_YES" != 1 ]; then
        if [ ! -t 0 ]; then
            echo "not prompting without a terminal — rerun with --yes to install." >&2
            exit 1
        fi
        read -r -p "Install with $pm now? [y/N] " reply
        case "$reply" in
            y|Y|yes|YES) ;;
            *) echo "aborted." >&2; exit 1 ;;
        esac
    fi

    if [ "$(id -u)" -eq 0 ]; then
        run_pm() { "$@"; }
    elif command -v sudo >/dev/null 2>&1; then
        run_pm() { sudo "$@"; }
    else
        echo "need root or sudo to install packages" >&2
        exit 1
    fi

    echo "==> installing packages"
    # Word splitting on $pkgs is intentional: it is a list.
    # shellcheck disable=SC2086
    case "$pm" in
        pacman)        run_pm pacman -S --needed --noconfirm $pkgs ;;
        apt-get)       run_pm apt-get update && run_pm apt-get install -y $pkgs ;;
        dnf)           run_pm dnf install -y $pkgs ;;
        zypper)        run_pm zypper --non-interactive install $pkgs ;;
        apk)           run_pm apk add $pkgs ;;
        xbps-install)  run_pm xbps-install -y $pkgs ;;
    esac

    for dep in "${missing[@]}"; do
        case "$dep" in
            gtk4) gtk_ok || { echo "GTK4/PyGObject still missing" >&2; exit 1; } ;;
            *) command -v "$dep" >/dev/null 2>&1 \
                   || { echo "still missing: $dep" >&2; exit 1; } ;;
        esac
    done
}

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
PATH="$ANDROID_HOME/platform-tools:$PATH"
export PATH

if [ "$CHECK" = 1 ]; then
    pm=$(detect_pm) || pm="(none found)"
    echo "distro:          $(distro_name)"
    echo "package manager: $pm"
    missing=$(missing_deps)
    if [ -z "$missing" ]; then
        echo "dependencies:    all present"
    else
        echo "missing:         ${missing//$'\n'/ }"
        if [ "$pm" != "(none found)" ]; then
            pkgs=$(while IFS= read -r dep; do pkg_for "$pm" "$dep"; done <<< "$missing" \
                | tr ' ' '\n' | awk 'NF && !seen[$0]++' | tr '\n' ' ')
            echo "packages:        ${pkgs% }"
        fi
    fi
    if [ -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
        echo "build-tools:     ok ($ANDROID_HOME/build-tools/34.0.0)"
    else
        echo "build-tools:     missing (set ANDROID_HOME or install build-tools;34.0.0)"
    fi
    exit 0
fi

install_deps "$(missing_deps)"

for cmd in adb javac keytool; do
    command -v "$cmd" >/dev/null || { echo "missing dependency: $cmd" >&2; exit 1; }
done

SERIAL="${CLOCK_SERIAL:-$(adb devices | awk '$2 == "device" {print $1; exit}')}"
if [ -z "${SERIAL:-}" ]; then
    echo "no adb device found — plug the clock in and authorize USB debugging" >&2
    exit 1
fi

if [ ! -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
    echo "Android build-tools 34.0.0 not found in $ANDROID_HOME" >&2
    echo "install it with Android Studio's SDK Manager or sdkmanager:" >&2
    echo '  sdkmanager "platform-tools" "build-tools;34.0.0"' >&2
    echo "or point ANDROID_HOME at an existing SDK." >&2
    exit 1
fi

echo "==> building"
./build.sh

echo "==> installing on $SERIAL"
adb -s "$SERIAL" install -r build/clock-tui.apk
# Let the clock lift Do Not Disturb while an alarm rings (and restore it after).
adb -s "$SERIAL" shell cmd notification allow_dnd tui.clock >/dev/null 2>&1 || true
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
