# clock.tui

A TUI-styled clock and dashboard for an old Android tablet, plus a GTK4 desktop
app that configures it over adb.

Built for an **Echo Show 5 (2nd gen)** running LineageOS — a 960×480 screen with
no Google services and no battery-backed clock — but it works on any Android
10+ device where a kiosk display makes sense.

![CLOCK page](docs/clock.png)

```
┌ clock.tui ────────────────────────────────────── tty1  12h pm ┐
│                    ██████  ██  ██████                          │
│                    ██      ██      ██                          │
│                    ██████  ██  ██████                          │
│                                                                │
│                    Monday, 30 November 2026                    │
└ FMT 12H · LOCAL                    1/7 CLOCK          18:13:27 ┘
```

![Pages, volume keys and the agent monitor in motion](docs/demo.gif)

**The device only goes online for the weather.** A small Python agent on your
computer pushes music, lyrics, load averages and agent status over USB with
`adb`, while the clock fetches its own Open-Meteo forecast over Wi-Fi and caches
it — so weather keeps working with the PC off. There are no accounts, no API
keys on the device, and nothing to leak.

## Features

- **Nine built-in pages** (clock, timers, weather, now playing, agents, macros,
  host stats, calendar, system info) plus custom pages of your own
- **Music**: now playing, cover art, progress bar, synced lyrics, and
  prev/play-pause/next + volume controls for the PC's PipeWire sink. The
  hardware volume buttons work from any page.
- **AI agent monitor**: sees `opencode`, `claude`, `codex`, `freebuff`, … as
  sessions, with BUSY/DONE/IDLE state and a plaque when one finishes
- **Night dimming** from the ambient light sensor, with tap-to-wake
- **Macro buttons**: run scripts, apps or window-manager commands on the PC
  from the touch screen
- **Timers and a wake-up alarm**: countdown presets with a chime, a badge on
  every page, and a full-screen alarm with snooze — all on the device, so they
  work with the PC off
- **Screen saver** after a few idle minutes — a minimal dim clock (or a blank
  screen), back on any touch
- **Host stats**: CPU/MEM/GPU area charts with 5 minutes of history, plus load,
  disk, temperature, battery and network
- **Custom pages** from the configurator: text, live metrics, or both
- **Kiosk mode**: registers as `HOME`, survives reboots, ignores Back
- **No Gradle**: a 40-line `build.sh` using `javac` + `d8` + `aapt2`

## Screenshots

| Weather | Now playing |
|---|---|
| ![WEATHER](docs/weather.png) | ![MUSIC](docs/music.png) |

| Host stats | AI agents |
|---|---|
| ![HOST](docs/host.png) | ![AGENTS](docs/agents.png) |

![Configurator](docs/configurator.png)

## How it works

```
                    USB / adb (files only, one direction each)
┌──────────────────────────┐                      ┌───────────────────────────┐
│ Echo Show (LineageOS)    │                      │ Your computer             │
│                          │  host.json  ◀──────  │ hoststats.py              │
│  ClockView ─ renders     │  art.jpg    ◀──────  │  ├─ /proc, nvidia-smi     │
│  every second from       │  lyrics.json◀──────  │  ├─ MPRIS (Spotify)       │
│  local files             │                      │  ├─ lrclib.net            │
│                          │                      │  └─ /proc agent scan      │
│  weather ──▶ Open-Meteo  │                      │                           │
│  (Wi-Fi, 10-min cache)   │                      │ clock-config.py (GTK4)    │
│                          │                      │  └─ config.json via adb   │
│  cmds  ────────────────▶ │                      │                           │
│   (taps, volume keys)    │                      │                           │
└──────────────────────────┘                      └───────────────────────────┘
```

The clock fetches weather from Open-Meteo itself and falls back to the host's
last push; everything else is delivered as a file. Commands travel the other way
through an append-only spool file that the agent polls four times a second.

## Requirements

**Device**

- Android 10+ (developed on Android 11 / LineageOS 18.1, arm64)
- USB debugging enabled, `adb` authorized
- Optional Wi-Fi with internet for the on-device weather forecast
- Ideally something you can leave plugged in — the app keeps the screen awake

**Computer**

- Linux (developed on Arch + Hyprland) with `adb`
- Python 3.10+ — the agent is stdlib only
- For the configurator: GTK4 + PyGObject (`python-gobject`) — `install.sh` can
  install it, plus adb and the JDK, with your distro's package manager
- For the APK: JDK 17 and Android SDK `platforms;android-34`,
  `build-tools;34.0.0`
- For music: a running MPRIS player (Spotify desktop, VLC, a browser tab…)
- For volume: PipeWire (`wpctl`)

## Install

```bash
git clone https://github.com/<you>/clock-tui.git
cd clock-tui
./install.sh --check      # distro, package manager, missing dependencies
./install.sh              # build, install, start the agent, add the menu entry
./install.sh --kiosk      # same, plus make it the HOME app (boots to the clock)
```

It detects the distro and package manager (**pacman**, **apt**, **dnf**,
**zypper**, **apk**, or **xbps**) and offers to install whatever is missing:
adb, a JDK, Python 3, GTK4 and PyGObject. Answer `y`, or pass `--yes` to skip
the prompt; `--no-deps` never touches the package manager.

`install.sh` needs exactly one authorized device; set `CLOCK_SERIAL` if you have
several. It skips the service or desktop entry with `--no-service` /
`--no-desktop`.

Manual equivalent:

```bash
export ANDROID_HOME=~/Android/Sdk
./build.sh
adb install -r build/clock-tui.apk
adb shell cmd package set-home-activity tui.clock/.MainActivity   # optional kiosk

mkdir -p ~/.config/systemd/user
sed "s|@PROJECT@|$PWD|g" contrib/clock-tui-hoststats.service \
    > ~/.config/systemd/user/clock-tui-hoststats.service
systemctl --user daemon-reload
systemctl --user enable --now clock-tui-hoststats.service
```

Optional, per device:

```bash
# pin the panel to its ceiling and silence notifications
adb shell settings put system screen_brightness_mode 0
adb shell settings put system screen_brightness 255
adb shell cmd notification set_dnd none
```

Undo kiosk mode by pointing `set-home-activity` back at your launcher (find it
with `adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME`).

## Pages

| Page | Content |
|------|---------|
| CLOCK | big 5×7 block-digit time, full date line |
| TIMERS | 1/5/10/15/25/45-minute presets, running countdowns, tap to cancel |
| WEATHER | temperature, condition, feels-like, humidity, wind, 4-day forecast |
| MUSIC | cover art, title/artist/album, progress, synced lyrics, transport + volume |
| AGENTS | AI coding sessions on the PC, with BUSY / DONE / IDLE state |
| MACROS | up to eight buttons that run commands on the PC (only when defined) |
| HOST | CPU/MEM/GPU NV/GPU AMD charts, load, disk, temp, battery, network |
| CALENDAR | month grid, today inverted |
| SYSTEM | the device's own model, OS, kernel, uptime, memory, storage |

Swipe left/right to change pages; optional auto-rotate (15/30/60 s). Every page
can be disabled in the configurator, and custom pages are appended after the
built-ins. The status bar carries the 12/24 h format, `RTC LOST` and `NIGHT`
indicators, `page/total name`, live seconds and a block cursor.

## The PC agent

`host-agent/hoststats.py` runs every 2 seconds and writes `host.json` into the
app's external files dir (`/sdcard/Android/data/tui.clock/files/`). It samples:

- **CPU** from `/proc/stat`, **memory** from `/proc/meminfo`, **load** from
  `/proc/loadavg`, **disk** via `statvfs`, **uptime**, **battery/temp**
- **GPU NV** via `nvidia-smi --query-gpu=utilization.gpu`
- **GPU AMD** via `gpu_busy_percent` (6 quick reads averaged — the sysfs counter
  is instantaneous and reads 0 between bursts)
- **Weather** from Open-Meteo every 10 minutes, location from the system
  timezone (overridable, see below)
- **Music** from MPRIS, cover art downloaded and pushed as `art.jpg`
- **Lyrics** from lrclib.net, parsed to timed lines and pushed as `lyrics.json`
- **Agents**: a `/proc` scan for known AI CLIs

Each push includes the last 150 samples, so charts are populated immediately
after a device reboot.

### Weather

The **Show fetches the forecast itself** from Open-Meteo over Wi-Fi and caches
it for 10 minutes, so the weather page keeps working when the computer is off.
The host agent still pushes its own copy; the clock shows whichever is newer,
and the host push is the fallback when the Show has no internet.

The location is inherited from the host agent's last push, so the PC's setting
is used and changes propagate automatically. If the Show has never seen the
host, it falls back to the device timezone's city, then IP geolocation.

On the computer, location resolution is:

1. `~/.config/clock-tui/weather.json` — optional override:
   ```json
   {"lat": 52.52, "lon": 13.405, "place": "Berlin", "units": "metric"}
   ```
   `units` defaults to `metric` (°C, km/h); `imperial` gives °F and mph.
2. The system timezone's city (cached for 7 days in `~/.cache/clock-tui/place.json`);
   IP geolocation is a last resort because NAT/cloud egress often reports the
   wrong city.

Weather data by [Open-Meteo](https://open-meteo.com) (CC BY 4.0). No API key is
needed on either side.

### Macros

![Macro buttons](docs/macros.png)

Up to eight buttons that run **your** commands on the PC. Define them in
`~/.config/clock-tui/macros.json`:

```json
{"macros": [
  {"label": "TERMINAL", "cmd": "foot"},
  {"label": "BROWSER",  "cmd": "xdg-open https://news.ycombinator.com"},
  {"label": "LOCK",     "cmd": "loginctl lock-session"},
  {"label": "SHOT",     "cmd": "grim ~/Pictures/clock-$(date +%s).png"},
  {"label": "MUTE",     "cmd": "wpctl set-mute @DEFAULT_AUDIO_SINK@ toggle"}
]}
```

The page appears as soon as the list is non-empty. The agent pushes only the
labels; the device sends back an id, and the *PC* looks up the command — so the
clock can never dictate what runs. Commands start detached (own session, cwd
`$HOME`), survive the agent, and their output is discarded.

The configurator can edit this file for you: **MACRO BUTTONS → Edit macro
buttons…** opens a label/command list with add and remove. It rejects empty
commands and duplicate labels, saves atomically, and keeps an unparseable file
as `macros.json.bak` before replacing it.

![Macro editor](docs/macros-editor.png)

Handy for window managers too: `hyprctl dispatch workspace 3`,
`hyprctl dispatch fullscreen 1`, `systemctl suspend`, `playerctl next`, or a
`notify-send` test. Keep destructive commands out of the first eight.

### Music and lyrics

The agent reads the first `org.mpris.MediaPlayer2.*` player on the session bus,
preferring Spotify. No API keys, no account linking — anything that implements
MPRIS works. Synced lyrics come from [lrclib.net](https://lrclib.net).

The music page shows three lyric lines (previous dim, current bright with a
marker, next dim) and interpolates the playback position between pushes, so the
highlight moves smoothly. Instrumental tracks show `· instrumental ·`; gaps in
the LRC keep the last line; missing lyrics leave the block empty.

**Controls.** `<< PREV`, `PLAY`/`PAUSE`, `NEXT >>` and `- MUTE +` with a live
level bar. Taps append a word to `files/cmds`; the agent turns it into an MPRIS
call or `wpctl set-volume … 5%±` and pushes a fresh state immediately.

The **hardware volume buttons** do the same from any page. The activity consumes
`KEY_VOLUMEUP`/`KEY_VOLUMEDOWN` so the panel's own stream never changes, and
shows a `VOL ▮▮▮ 30%` toast for two seconds. Held buttons repeat at ~6 steps/s.

### Agents

![agents](docs/agents.png)

One row per session — `opencode`, `claude`, `codex`, `gemini`, `aider`, `goose`,
`crush`, `cursor-agent`, `amp`, `droid`, `qwen`, `freebuff`:

| STATE | Meaning |
|-------|---------|
| `BUSY 3.4%` | whole-process-tree CPU ≥ 3 % for two samples (builds and tool children count) |
| `DONE 2m` | was busy, then quiet for ~10 s — the turn finished |
| `IDLE` | running, but nothing done since the agent started |

When an agent finishes, a `CODEX DONE` plaque appears on the clock frame for
~10 s on any page, and the page keeps `LAST DONE CODEX 2m AGO` as a footer for
an hour. A session that **exits** after working shows `CODEX FINISHED`.
Thresholds are `BUSY_CPU`, `HOT_SAMPLES`, `COLD_SAMPLES` at the top of
`hoststats.py`; a long pause with no CPU can flash DONE mid-task.

Detection is deliberately dependency-free: `/proc` is scanned for processes
whose `argv[0]` basename matches a known CLI, child workers are folded into
their parent, and background roles (`app-server`, `serve`, `daemon`, `mcp`,
`lsp`, `--service`, `pid-update-loop`) are ignored — Codex, for example, runs
two `app-server` processes for one installation.

## Configurator

`configurator/clock-config.py` is a GTK4 window with a live device preview
(over adb, refreshed every 4 s):

- theme, 12/24 h, seconds, blinking colon, CRT scanlines, date format
- page toggles, auto-rotate, prev/next page buttons
- brightness, max-brightness boost, **night dimming** (lux threshold, level,
  and *Preview dark/bright* to test it)
- **screen saver**: idle minutes and style (dim clock / blank)
- **timers page** toggle, daily **alarm** time, and *Test alarm now*
- custom pages: title, monospace text, metric checkboxes
- **macro button editor**: add, remove and validate the buttons in
  `~/.config/clock-tui/macros.json`
- **Sync device clock** (root) and **Apply** / **Reload**

Run it with `python3 configurator/clock-config.py` or from the menu.

## Configuration

Everything lives in the app's external files dir and can be edited by hand:

```
/sdcard/Android/data/tui.clock/files/
├── config.json     settings
├── pages.json      custom pages
├── host.json       written by the agent
├── art.jpg         cover art
├── lyrics.json     timed lyrics
└── cmds            command spool (app → agent)
```

`config.json`:

```json
{"h24":false,"seconds":true,"blink":true,"scanlines":false,
 "weather":true,"music":true,"agents":true,"host":true,
 "calendar":true,"system":true,"rotate":0,"boost":false,
 "date":"long","theme":"green","brightness":100,
 "night":true,"nightLux":20,"nightLevel":18,
 "saver":true,"saverMin":5,"saverMode":"dim","macros":true,
 "timers":true,"alarmOn":false,"alarm":"06:30"}
```

`date`: `long|short|iso|off` · `theme`: `green|amber|cyan|mono` ·
`rotate`: seconds, 0 = off · `brightness`: `20..100` · `night`: dim in the dark ·
`nightLux`: threshold in lux · `nightLevel`: brightness % at night ·
`saver`: enable the screen saver · `saverMin`: idle minutes before it starts ·
`saverMode`: `dim` (minimal clock) or `off` (blank) · `timers`: show the timers
page · `alarmOn`: enable the daily alarm · `alarm`: `HH:MM` in 24-hour time.

Settings can also be pushed without the GUI — base64 JSON in an intent extra:

```bash
B64=$(printf '%s' '{"h24":true,"theme":"amber"}' | base64 -w0)
adb shell am start -n tui.clock/.MainActivity --es c64 "$B64"
adb shell am start -n tui.clock/.MainActivity --ei page_delta 1
```

### Custom pages

```json
{"pages": [
  {"title": "NOTES", "text": ["Buy milk", "Call the dentist"], "metrics": []},
  {"title": "SERVER", "text": ["Home box is up."],
   "metrics": ["cpu", "gpu_nv", "mem", "temp", "weather"]}
]}
```

Metrics: `cpu`, `mem`, `gpu_nv`, `gpu_amd`, `disk`, `temp`, `load`, `batt`,
`net`, `up`, `host`, `weather`, `date`, `time`, `agents`. Up to 10 pages; text
wraps to the frame and stops at the status bar. The clock re-reads the file
every second, so edits show up without reinstalling.

## Night dimming

The Echo Show's ambient light sensor drives the panel: below `nightLux` the
window brightness fades to `nightLevel` % over ~4 s, and back when the light
returns. Hysteresis (dark under `nightLux`, bright above 1.6×) stops a passing
shadow from strobing the screen. Touching the glass gives 20 s of full
brightness; the status bar shows `· NIGHT` while dimmed.

```bash
adb shell am start -n tui.clock/.MainActivity --ei lux 5      # fake dark, 60 s
adb shell am start -n tui.clock/.MainActivity --ei lux 600    # fake bright
adb shell cat /sys/class/leds/lcd-backlight/brightness         # watch it move
```

### Screen saver

After `saverMin` minutes without a touch, a page change from outside or a
volume-key press, the clock fades to 4 % brightness and shows only the time and
date — no frame, no status bar, no scanlines:

```
                    6:56 pm
              Monday, 30 November 2026
```

`saverMode: "off"` keeps the screen black instead (still lit at 4 %, since a
regular app cannot power the panel down). Any touch, volume key or
`--ei page_delta` wakes it, and the normal night/brightness logic takes over
again. Auto-rotate is paused while the saver runs.

## Timers and alarm

The TIMERS page has six one-tap presets (1, 5, 10, 15, 25, 45 minutes). Tap one
and it starts immediately; up to four run at once. While any timer is running,
every page shows the nearest one in the status bar (`T-04:12`, plus `+1` for
extra timers), and the countdown is based on `elapsedRealtime`, so it is immune
to wall-clock jumps and RTC fixes.

```
TIMERS                                    1 RUNNING
──────────────────────────────────────────────────
START                       RUNNING
┌──────────┐ ┌──────────┐   ┌──────────────────┐
│  1 MIN   │ │  5 MIN   │   │ 00:58       1 MIN│
└──────────┘ └──────────┘   └──────────────────┘
┌──────────┐ ┌──────────┐
│ 10 MIN   │ │ 15 MIN   │   tap a running timer
└──────────┘ └──────────┘   to cancel it
```

![timer page](docs/timers.png)

When a timer reaches zero the screen takes over with **TIMER DONE**, a chime,
and two buttons: `+5 MIN` and `STOP`. The chime repeats for five minutes (then
the screen stays until touched). Tap a running row to cancel it.

![timer done](docs/timer.png)

The alarm is a daily wake-up time, set in the configurator or with
`alarm`/`alarmOn`, with the armed time shown in the top border (`· AL 6:30am`).
At the set minute the clock wakes from the saver, goes to full brightness and
shows **ALARM** until you press `SNOOZE 9 MIN` or `STOP`. It rings for at most
10 minutes if nobody is home. The alarm raises the device's alarm-stream volume
to maximum while ringing and restores it afterwards, so a muted media stream
cannot silence it.

![alarm](docs/alarm.png)

Both features live entirely on the device — no host agent, no network.

The Show is often left in **total-silence Do Not Disturb**, which mutes even the
alarm stream. While a timer or alarm sounds, the clock switches the interruption
filter to *alarms only* and puts the previous filter back when it stops. That
needs one-time DND access, which `install.sh` grants automatically:

```bash
adb shell cmd notification allow_dnd tui.clock
```

Without it the alarm screen still appears, but the Show's DND setting keeps the
tone silent. You can verify the wiring with `settings get global zen_mode` (3
while ringing, back to 2 after `STOP`).

```bash
adb shell am start -n tui.clock/.MainActivity --ei alarm 1       # ring now
adb shell am start -n tui.clock/.MainActivity --ei timer 25      # show TIMER DONE
```

## Brightness

On the reference panel the backlight is already at its ceiling
(`/sys/class/leds/lcd-backlight` max 255), so the only lever left is pixel
brightness: the default palette tops out at mint `#B2FFCD`, and *Max brightness*
(`boost`) lifts the palette one step with pure white digits at
`BRIGHTNESS_OVERRIDE_FULL`.

## Backups

```bash
./backup.sh      # -> backups/<stamp>/ + backups/clock-tui-<stamp>.tar.gz
```

Captures the APK, device settings, custom pages, weather config, the agent
unit, brightness/DND/home-activity state and a `restore.sh` that pushes it all
back. Good before firmware updates or experiments.

## Notes and troubleshooting

**The RTC has no battery.** A power cut resets the device to a factory date.
The app keeps a *time floor* in `files/last_known` and shows `RTC LOST` until
the system clock is sane again. Fix it over adb (root):

```bash
adb root
adb shell "date $(date +%m%d%H%M%Y).$(date +%S) && hwclock -w -u"
```

The RTC must hold **UTC** — `hwclock -w -u`; writing local time makes the clock
boot offset by the timezone.

**`adb devices` shows nothing.** Replug, re-authorize the RSA prompt on the
device, or `adb kill-server && adb start-server`. Some USB hubs drop the
connection under load.

**The clock says STALE.** The agent is not pushing: check
`systemctl --user status clock-tui-hoststats`, and that exactly one device is
authorized.

**Another app covers the clock.** Volume keys fall back to the system when the
clock is not the focused window; that is Android's window brightness model, not
a bug.

**Notifications.** Run the device under Do Not Disturb so nothing covers the
clock: `adb shell cmd notification set_dnd none`.

## Development

No Gradle: `build.sh` compiles with `javac -source 11 -target 11`, converts
with `d8 --min-api 29`, links resources with `aapt2`, aligns with `zipalign`
and signs with `apksigner`. The keystore is generated on first build at
`~/.android/clock-tui.keystore`; override the path with `CLOCK_KEYSTORE`.

Adding a page means: a constant and a `draw*Page` method in
`ClockView.java`, an entry in `pages()`, a dispatch branch in `onDraw`, a name
in `drawStatus`, and a toggle in `Config.java` + the configurator.

Useful test hooks:

```bash
adb shell am start -n tui.clock/.MainActivity --ei page_delta 1   # next page
adb shell am start -n tui.clock/.MainActivity --ei lux 5          # fake sensor
adb shell am start -n tui.clock/.MainActivity --ei idle 1         # force the saver
adb shell am start -n tui.clock/.MainActivity --ei alarm 1        # ring the alarm
adb shell am start -n tui.clock/.MainActivity --ei timer 25       # timer-done screen
adb shell am start -n tui.clock/.MainActivity --es c64 "$B64"     # push config
adb logcat -s clock.tui                                           # lux readings
```

## Credits

- [Open-Meteo](https://open-meteo.com) — weather and geocoding, CC BY 4.0
- [lrclib.net](https://lrclib.net) — synced lyrics
- Cover art belongs to the respective artists, fetched at runtime from the
  player and never bundled

## License

MIT — see [LICENSE](LICENSE).
