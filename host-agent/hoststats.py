#!/usr/bin/env python3
"""Push this machine's system stats to the clock on the Echo Show over adb.

Writes host.json into the clock app's external files dir, which the clock's
HOST page renders. Stdlib only; no network needed (adb is the transport).
"""

import collections
import glob
import json
import os
import re
import socket
import subprocess
import sys
import time
import urllib.parse
import urllib.request

REMOTE = "/sdcard/Android/data/tui.clock/files/host.json"
WEATHER_CONFIG = os.path.expanduser("~/.config/clock-tui/weather.json")
STATE_DIR = os.path.expanduser("~/.cache/clock-tui")
WEATHER_TTL = 600          # refresh Open-Meteo every 10 min
ART_REMOTE = "/sdcard/Android/data/tui.clock/files/art.jpg"
LYRICS_REMOTE = "/sdcard/Android/data/tui.clock/files/lyrics.json"
CMDS_REMOTE = "/sdcard/Android/data/tui.clock/files/cmds"
MACROS_CONFIG = os.path.expanduser("~/.config/clock-tui/macros.json")
CMD_MPRIS = {"toggle": "PlayPause", "play": "Play", "pause": "Pause",
             "next": "Next", "prev": "Previous"}
CMD_VOLUME = {"volup": "5%+", "voldown": "5%-"}
UA = {"User-Agent": "clock-tui/1.0"}
DEFAULT_INTERVAL = 2.0
HISTORY = 150          # samples kept for the graphs (5 s at 2 s interval)


def read(path):
    with open(path) as f:
        return f.read()


def adb_serial():
    try:
        out = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=10).stdout
    except Exception:
        return None
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            return parts[0]
    return None


def cpu_sample():
    vals = [int(x) for x in read("/proc/stat").splitlines()[0].split()[1:9]]
    return sum(vals), vals[3] + vals[4]  # total, idle


def cpu_percent(prev):
    total, idle = cpu_sample()
    if prev is None:
        return None, (total, idle)
    dt, di = total - prev[0], idle - prev[1]
    pct = 0.0 if dt <= 0 else 100.0 * (dt - di) / dt
    return max(0.0, min(100.0, pct)), (total, idle)


def memory():
    """-> (text, used percent)"""
    info = {}
    for line in read("/proc/meminfo").splitlines():
        key, _, val = line.partition(":")
        info[key] = int(val.split()[0])
    total = info["MemTotal"] / 1048576
    avail = info.get("MemAvailable", info.get("MemFree", 0)) / 1048576
    used = total - avail
    pct = 100.0 * used / total if total else 0.0
    return f"{used:.1f} / {total:.1f} GB", pct


def disk():
    s = os.statvfs("/")
    total = s.f_blocks * s.f_frsize / 1e9
    used = (s.f_blocks - s.f_bfree) * s.f_frsize / 1e9
    return f"{used:.0f} / {total:.0f} GB"


def temperature():
    best = None
    for base in ("/sys/class/thermal", "/sys/class/hwmon"):
        if not os.path.isdir(base):
            continue
        for dev in sorted(os.listdir(base)):
            d = os.path.join(base, dev)
            for fname in sorted(os.listdir(d)):
                if not fname.endswith("_input"):
                    continue
                try:
                    raw = float(read(os.path.join(d, fname)).strip())
                except Exception:
                    continue
                c = raw / 1000.0 if raw > 1000 else raw
                if 1 < c < 120:
                    best = c if best is None else max(best, c)
    return f"{best:.0f}°C" if best else ""


def battery():
    base = "/sys/class/power_supply"
    if not os.path.isdir(base):
        return ""
    for name in sorted(os.listdir(base)):
        d = os.path.join(base, name)
        try:
            if read(os.path.join(d, "type")).strip() != "Battery":
                continue
            cap = int(read(os.path.join(d, "capacity")).strip())
        except Exception:
            continue
        status = ""
        try:
            status = read(os.path.join(d, "status")).strip()
        except Exception:
            pass
        return f"{cap}% {status}".strip()
    return ""


WMO = {
    0: "Clear", 1: "Mainly clear", 2: "Partly cloudy", 3: "Overcast",
    45: "Fog", 48: "Rime fog", 51: "Light drizzle", 53: "Drizzle", 55: "Drizzle",
    56: "Freezing drizzle", 57: "Freezing drizzle", 61: "Light rain", 63: "Rain",
    65: "Heavy rain", 66: "Freezing rain", 67: "Freezing rain", 71: "Light snow",
    73: "Snow", 75: "Heavy snow", 77: "Snow grains", 80: "Showers", 81: "Showers",
    82: "Heavy showers", 85: "Snow showers", 86: "Snow showers",
    95: "Thunderstorm", 96: "Thunderstorm", 99: "Thunderstorm",
}


def http_json(url):
    req = urllib.request.Request(url, headers={"User-Agent": "clock-tui/1.0"})
    with urllib.request.urlopen(req, timeout=12) as r:
        return json.loads(r.read().decode())


def system_city():
    """City name from the system timezone, e.g. America/Denver -> Denver."""
    tz = ""
    try:
        out = subprocess.run(["timedatectl", "show", "-p", "Timezone", "--value"],
                             capture_output=True, text=True, timeout=5).stdout.strip()
        tz = out
    except Exception:
        pass
    if not tz:
        try:
            tz = read("/etc/timezone").strip()
        except Exception:
            pass
    if not tz and os.path.islink("/etc/localtime"):
        tz = os.path.realpath("/etc/localtime").split("zoneinfo/")[-1]
    city = tz.split("/")[-1].replace("_", " ").strip()
    return city if city and city != tz else ""


def resolve_place():
    """-> (lat, lon, label, units). Config file wins, then cached guess."""
    try:
        cfg = json.load(open(WEATHER_CONFIG))
        if "lat" in cfg and "lon" in cfg:
            return (cfg["lat"], cfg["lon"], cfg.get("place", ""),
                    cfg.get("units", "metric"))
    except Exception:
        pass

    cached = os.path.join(STATE_DIR, "place.json")
    try:
        c = json.load(open(cached))
        if time.time() - c.get("at", 0) < 7 * 86400:
            return c["lat"], c["lon"], c["place"], "metric"
    except Exception:
        pass

    lat = lon = None
    label = ""
    city = system_city()
    if city:
        try:
            g = http_json("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en"
                          "&format=json&name=" + urllib.parse.quote(city))
            res = g["results"][0]
            lat, lon = res["latitude"], res["longitude"]
            label = res["name"]
        except Exception:
            lat = None
    if lat is None:
        ip = http_json("https://ipwho.is/")
        lat, lon, label = ip["latitude"], ip["longitude"], ip.get("city", "")

    try:
        os.makedirs(STATE_DIR, exist_ok=True)
        json.dump({"lat": lat, "lon": lon, "place": label, "at": time.time()},
                  open(cached, "w"))
    except Exception:
        pass
    return lat, lon, label, "metric"


_weather = {"at": 0, "data": None}


def weather():
    """Current conditions + 4-day forecast, cached for WEATHER_TTL seconds."""
    if _weather["data"] and time.time() - _weather["at"] < WEATHER_TTL:
        return _weather["data"]
    try:
        lat, lon, place, units = resolve_place()
        url = ("https://api.open-meteo.com/v1/forecast"
               f"?latitude={lat}&longitude={lon}"
               "&current=temperature_2m,apparent_temperature,relative_humidity_2m,"
               "weather_code,wind_speed_10m"
               "&daily=weather_code,temperature_2m_max,temperature_2m_min"
               "&forecast_days=4&timezone=auto")
        imperial = units == "imperial"
        if imperial:
            url += "&temperature_unit=fahrenheit&wind_speed_unit=mph"
        j = http_json(url)
        cur = j["current"]
        unit = "\u00B0F" if imperial else "\u00B0C"
        days = []
        for i, day in enumerate(j["daily"]["time"][:4]):
            days.append({
                "d": time.strftime("%a", time.strptime(day, "%Y-%m-%d")).upper(),
                "hi": str(round(j["daily"]["temperature_2m_max"][i])),
                "lo": str(round(j["daily"]["temperature_2m_min"][i])),
                "c": WMO.get(j["daily"]["weather_code"][i], "?"),
            })
        data = {
            "place": place,
            "temp": str(round(cur["temperature_2m"])),
            "unit": unit,
            "feels": f"{round(cur['apparent_temperature'])}{unit}",
            "cond": WMO.get(cur["weather_code"], "?"),
            "hum": f"{round(cur['relative_humidity_2m'])}%",
            "wind": f"{round(cur['wind_speed_10m'])} " + ("mph" if imperial else "km/h"),
            "days": days,
            "at": int(time.time()),
            # The clock inherits these and can keep fetching weather with the
            # PC off, using the same place and units configured here.
            "lat": lat,
            "lon": lon,
            "units": units,
        }
        _weather["data"] = data
        _weather["at"] = time.time()
        return data
    except Exception:
        return _weather["data"]


_art = {"url": None}

def mpris_name():
    """First MPRIS player on the session bus, preferring Spotify."""
    try:
        out = subprocess.run(["busctl", "--user", "list", "--no-legend"],
                             capture_output=True, text=True, timeout=3).stdout
    except Exception:
        return None
    names = [line.split()[0] for line in out.splitlines()
             if line.startswith("org.mpris.MediaPlayer2.")]
    for name in names:
        if "spotify" in name.lower():
            return name
    return names[0] if names else None


def mpris_props(name):
    try:
        r = subprocess.run(
            ["busctl", "--user", "--json=short", "call", name, "/org/mpris/MediaPlayer2",
             "org.freedesktop.DBus.Properties", "GetAll", "s",
             "org.mpris.MediaPlayer2.Player"],
            capture_output=True, text=True, timeout=3)
        return {k: v.get("data") for k, v in json.loads(r.stdout)["data"][0].items()}
    except Exception:
        return None


def mpris_position(name):
    try:
        out = subprocess.run(
            ["busctl", "--user", "get-property", name, "/org/mpris/MediaPlayer2",
             "org.mpris.MediaPlayer2.Player", "Position"],
            capture_output=True, text=True, timeout=3).stdout.split()
        return int(out[1]) / 1e6
    except Exception:
        return 0.0


_lyrics = {"key": None, "at": 0.0}


def lrc_parse(text):
    """LRC -> [[seconds, line], ...] sorted."""
    out = []
    for raw in text.splitlines():
        line = raw.strip()
        stamps = []
        while line.startswith("["):
            end = line.find("]")
            if end < 0:
                break
            stamp = line[1:end]
            line = line[end + 1:].strip()
            try:
                mins, secs = stamp.split(":")
                stamps.append(int(mins) * 60 + float(secs))
            except Exception:
                continue
        for t in stamps:
            out.append([round(t, 2), line])
    out.sort(key=lambda x: x[0])
    return out


def fetch_lyrics(title, artist, album, duration):
    try:
        q = urllib.parse.urlencode({
            "artist_name": artist, "track_name": title,
            "album_name": album or "", "duration": int(round(duration or 0)),
        })
        req = urllib.request.Request("https://lrclib.net/api/get?" + q, headers=UA)
        return json.loads(urllib.request.urlopen(req, timeout=10).read())
    except Exception:
        pass
    try:
        q = urllib.parse.urlencode({"q": f"{title} {artist}"})
        req = urllib.request.Request("https://lrclib.net/api/search?" + q, headers=UA)
        found = json.loads(urllib.request.urlopen(req, timeout=10).read())
        return found[0] if found else None
    except Exception:
        return None


def push_lyrics(serial, now):
    """Fetch + push lyrics.json when the track changes (retry every 10 min)."""
    key = f"{now['title']}|{now['artist']}|{now['dur']}"
    if key == _lyrics["key"] and time.time() - _lyrics["at"] < 600:
        return
    data = fetch_lyrics(now["title"], now["artist"], now["album"], now["dur"])
    payload = {
        "track": now["title"],
        "artist": now["artist"],
        "instrumental": bool(data and data.get("instrumental")),
        "lines": lrc_parse(data["syncedLyrics"]) if data and data.get("syncedLyrics") else [],
    }
    if data and not payload["lines"] and data.get("plainLyrics"):
        payload["plain"] = data["plainLyrics"].splitlines()[:80]
    try:
        subprocess.run(["adb", "-s", serial, "shell", f"cat > {LYRICS_REMOTE}"],
                       input=json.dumps(payload).encode(), capture_output=True, timeout=15)
    except Exception:
        return
    _lyrics["key"] = key if data else None
    _lyrics["at"] = time.time()


AGENT_BINS = {"opencode", "opencode.exe", "claude", "codex", "gemini", "aider",
              "goose", "crush", "cursor-agent", "amp", "droid", "qwen",
              "freebuff", "freebuff.exe"}
_agent_cpu = {}
_agent_state = {}      # pid -> {hot, cold, worked, done_at}
_agent_meta = {}       # pid -> (name, dir)
_agent_event = {}      # last completion/exit, for the clock banner

BUSY_CPU = 3.0        # % of one core: above this the agent is working
HOT_SAMPLES = 2       # …for two consecutive samples
COLD_SAMPLES = 5      # then quiet for five samples (~10 s) means finished


def _stat_fields(pid):
    try:
        return read(f"/proc/{pid}/stat").rsplit(")", 1)[1].split()
    except Exception:
        return None


def agents():
    """Running AI coding CLIs, one row per session (worker children folded in)."""
    try:
        hz = os.sysconf("SC_CLK_TCK")
        uptime = float(read("/proc/uptime").split()[0])
        pids = [int(p) for p in os.listdir("/proc") if p.isdigit()]
    except Exception:
        return []

    kids = {}
    ticks = {}
    for pid in pids:
        f = _stat_fields(pid)
        if f is None:
            continue
        try:
            ticks[pid] = int(f[11]) + int(f[12])
            kids.setdefault(int(f[1]), []).append(pid)
        except Exception:
            pass

    def tree_ticks(root):
        """CPU ticks of the agent plus everything it spawned (builds, tools)."""
        total, stack, seen = 0, [root], set()
        while stack:
            pid = stack.pop()
            if pid in seen:
                continue
            seen.add(pid)
            total += ticks.get(pid, 0)
            stack.extend(kids.get(pid, ()))
        return total

    found = []
    for pid in pids:
        if pid == os.getpid():
            continue
        try:
            argv = read(f"/proc/{pid}/cmdline").split("\0")
        except Exception:
            continue
        if not argv or not argv[0]:
            continue
        exe = os.path.basename(argv[0]).lower()
        if exe not in AGENT_BINS:
            continue
        # helper roles: app servers, MCP/LSP bridges, pid bookkeeping — not sessions
        args = [a.lower() for a in argv[1:] if a]
        role = args[0] if args else ""
        if role in ("app-server", "serve", "daemon", "mcp", "lsp"):
            continue
        if "--service" in args or "pid-update-loop" in args or "daemon" in args[:3]:
            continue
        f = _stat_fields(pid)
        if f is None:
            continue
        try:
            ppid = int(f[1])
        except Exception:
            ppid = 0
        found.append({"pid": pid, "ppid": ppid, "name": exe, "f": f})

    agents_pids = {p["pid"] for p in found}
    now = time.time()
    out = []
    for p in found:
        if p["ppid"] in agents_pids:        # helper process of another agent
            continue
        name = p["name"].replace(".exe", "")
        key = name + ":" + str(p["pid"])

        used = tree_ticks(p["pid"])
        prev = _agent_cpu.get(key)
        cpu = None
        if prev is not None:
            dt = max(0.01, now - prev[1])
            cpu = max(0.0, min(100.0 * 8, 100.0 * (used - prev[0]) / (dt * hz)))
        _agent_cpu[key] = (used, now)

        try:
            cwd = os.readlink(f"/proc/{p['pid']}/cwd")
        except Exception:
            cwd = ""
        cwd = "~" if cwd == os.path.expanduser("~") else (os.path.basename(cwd) or cwd)
        try:
            started = int(p["f"][19]) / hz
        except Exception:
            started = uptime
        up = max(0, int(uptime - started))
        days, rem = divmod(up, 86400)
        hours, rem = divmod(rem, 3600)
        minutes = rem // 60

        st = _agent_state.setdefault(key, {"hot": 0, "cold": 0, "worked": False,
                                           "done_at": 0.0})
        state = "idle"
        if cpu is not None and cpu >= BUSY_CPU:
            st["hot"] += 1
            st["cold"] = 0
            st["done_at"] = 0.0
            if st["hot"] >= HOT_SAMPLES:
                st["worked"] = True
            state = "busy"
        elif st["worked"]:
            st["hot"] = 0
            st["cold"] += 1
            if st["cold"] >= COLD_SAMPLES:
                if not st["done_at"]:
                    st["done_at"] = now
                    _agent_event.clear()
                    _agent_event.update({"kind": "done", "name": name,
                                         "dir": cwd, "ts": now})
                state = "done"
            else:
                state = "busy"          # brief lull between tool calls

        out.append({
            "pid": p["pid"],
            "name": name,
            "dir": cwd,
            "up": f"{days}d {hours}h" if days else f"{hours}h {minutes:02d}m",
            "cpu": round(cpu, 1) if cpu is not None else None,
            "state": state,
            "done_s": int(now - st["done_at"]) if st["done_at"] else -1,
        })
        _agent_meta[key] = (name, cwd)

    # a session that exits after doing work is also "done"
    current = {p["pid"] for p in found}
    for key in list(_agent_state):
        pid = int(key.split(":")[1])
        if pid in current:
            continue
        st = _agent_state.pop(key)
        meta = _agent_meta.pop(key, None)
        if st["worked"] and meta:
            _agent_event.clear()
            _agent_event.update({"kind": "exit", "name": meta[0],
                                 "dir": meta[1], "ts": now})

    order = {"busy": 0, "done": 1, "idle": 2}
    out.sort(key=lambda a: (order[a["state"]], a["dir"], a["name"]))
    return out[:8]


def agent_event():
    """Most recent completion, for up to an hour."""
    if not _agent_event:
        return None
    age = int(time.time() - _agent_event["ts"])
    if age > 3600:
        return None
    return {"kind": _agent_event["kind"], "name": _agent_event["name"],
            "dir": _agent_event["dir"], "age": age}


_macros = {"at": -1.0, "data": []}


def macros():
    """Buttons defined locally in macros.json; the clock only gets labels+ids."""
    try:
        at = os.path.getmtime(MACROS_CONFIG)
    except OSError:
        _macros["data"] = []
        return []
    if at != _macros["at"]:
        _macros["at"] = at
        items = []
        try:
            raw = json.load(open(MACROS_CONFIG))
            for i, m in enumerate(raw.get("macros", [])[:8]):
                label = str(m.get("label") or f"MACRO {i + 1}")[:20]
                slug = re.sub(r"[^a-z0-9]+", "-", label.lower()).strip("-") or f"m{i}"
                cmd = str(m.get("cmd") or "")
                if cmd:
                    items.append({"id": slug, "label": label, "cmd": cmd})
        except Exception:
            items = []
        _macros["data"] = items
    return _macros["data"]


def run_macro(mid):
    """Run one macro by id, detached from the agent's lifetime."""
    for m in macros():
        if m["id"] == mid:
            try:
                subprocess.Popen(m["cmd"], shell=True, cwd=os.path.expanduser("~"),
                                 start_new_session=True,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                return m["label"]
            except Exception:
                return None
    return None


def audio():
    """Default PipeWire sink -> {"pct": 0..100, "muted": bool}."""
    try:
        out = subprocess.run(["wpctl", "get-volume", "@DEFAULT_AUDIO_SINK@"],
                             capture_output=True, text=True, timeout=3).stdout
    except Exception:
        return None
    m = re.search(r"Volume:\s*([0-9.]+)", out)
    if not m:
        return None
    return {"pct": int(round(float(m.group(1)) * 100)), "muted": "[MUTED]" in out}


def sink(arg):
    """wpctl set-volume with a relative step, e.g. '5%+'."""
    try:
        r = subprocess.run(["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", arg],
                           capture_output=True, text=True, timeout=3)
        return r.returncode == 0
    except Exception:
        return False


def sink_mute():
    try:
        r = subprocess.run(["wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"],
                           capture_output=True, text=True, timeout=3)
        return r.returncode == 0
    except Exception:
        return False


def mpris_call(name, method):
    try:
        r = subprocess.run(
            ["busctl", "--user", "call", name, "/org/mpris/MediaPlayer2",
             "org.mpris.MediaPlayer2.Player", method],
            capture_output=True, text=True, timeout=5)
        return r.returncode == 0
    except Exception:
        return False


_cmds = {"len": None}


def handle_commands(serial):
    """Run transport commands the clock appended to its spool file.

    The file is append-only on the device and truncated by the clock when it
    grows; we remember how much we have already read.
    """
    try:
        r = subprocess.run(["adb", "-s", serial, "shell", "cat", CMDS_REMOTE],
                           capture_output=True, text=True, timeout=8)
    except Exception:
        return False
    if r.returncode != 0:
        return False
    text = r.stdout
    if _cmds["len"] is None:            # first look: never replay an old spool
        _cmds["len"] = len(text)
        return False
    if len(text) < _cmds["len"]:        # the clock truncated the spool
        _cmds["len"] = 0
    fresh = text[_cmds["len"]:]
    end = fresh.rfind("\n")             # only complete lines: no half-written command
    if end < 0:
        return False
    fresh = fresh[:end]
    _cmds["len"] += end + 1

    acted = False
    for line in fresh.splitlines():
        cmd = line.strip().lower()
        if cmd == "mute":
            ok = sink_mute()
            label = "mute"
        elif cmd in CMD_VOLUME:
            ok = sink(CMD_VOLUME[cmd])
            label = f"volume {CMD_VOLUME[cmd]}"
        elif cmd.startswith("macro "):
            label = run_macro(cmd[6:].strip())
            ok = label is not None
            label = f"macro {label}"
        elif cmd in CMD_MPRIS:
            name = mpris_name()
            ok = bool(name) and mpris_call(name, CMD_MPRIS[cmd])
            label = f"transport {CMD_MPRIS[cmd]}"
        else:
            continue
        if ok:
            print(f"{time.strftime('%H:%M:%S')} {label}", flush=True)
            acted = True
    return acted


def now_playing():
    """Current track from MPRIS (Spotify desktop and friends)."""
    name = mpris_name()
    if not name:
        return None
    props = mpris_props(name)
    if not props:
        return None
    md = props.get("Metadata") or {}

    def md_val(key, default=None):
        v = md.get(key)
        return v.get("data", default) if isinstance(v, dict) else default

    artists = md_val("xesam:artist") or []
    if isinstance(artists, str):
        artists = [artists]
    state = props.get("PlaybackStatus") or "Stopped"
    return {
        "state": state,
        "playing": state == "Playing",
        "title": md_val("xesam:title") or "",
        "artist": ", ".join(artists),
        "album": md_val("xesam:album") or "",
        "pos": round(mpris_position(name), 1),
        "dur": round(float(md_val("mpris:length") or 0) / 1e6, 1),
        "art_url": md_val("mpris:artUrl") or "",
        "ts": int(time.time() * 1000),
    }


def gpu_nvidia():
    """Discrete NVIDIA load via nvidia-smi -> (text, percent or None)."""
    try:
        out = subprocess.run(
            ["nvidia-smi", "--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=4,
        ).stdout
        util = float(out.strip().splitlines()[0])
        return f"{util:.0f}%", util
    except Exception:
        return "n/a", None


def gpu_amd():
    """AMD iGPU load via amdgpu sysfs -> (text, percent or None).

    gpu_busy_percent is an instantaneous counter that reads 0 between bursts,
    so average a handful of quick reads instead of trusting a single sample.
    """
    for card in sorted(glob.glob("/sys/class/drm/card[0-9]*")):
        dev = os.path.join(card, "device")
        try:
            if read(os.path.join(dev, "vendor")).strip() != "0x1002":
                continue
            path = os.path.join(dev, "gpu_busy_percent")
            read(path)
        except Exception:
            continue
        vals = []
        for _ in range(6):
            try:
                vals.append(float(read(path).strip()))
            except Exception:
                pass
            time.sleep(0.05)
        if vals:
            util = sum(vals) / len(vals)
            return f"{util:.0f}%", util
    return "n/a", None


def network():
    try:
        out = subprocess.run(["ip", "-4", "-o", "addr", "show", "up"],
                             capture_output=True, text=True, timeout=3).stdout
    except Exception:
        return ""
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 4 and parts[1] != "lo" and parts[2] == "inet":
            return f"{parts[1]} {parts[3].split('/')[0]}"
    return ""


def uptime():
    secs = int(float(read("/proc/uptime").split()[0]))
    days, secs = divmod(secs, 86400)
    hours, secs = divmod(secs, 3600)
    return f"{days}d {hours:02d}:{secs // 60:02d}"


def load():
    return " ".join(read("/proc/loadavg").split()[:3])


AMD_RAW = collections.deque(maxlen=3)


def sample(prev_cpu, cpu_hist, mem_hist, nv_hist, amd_hist):
    pct, cpu_now = cpu_percent(prev_cpu)
    mem_text, mem_pct = memory()
    nv_text, nv_pct = gpu_nvidia()
    amd_text, amd_pct = gpu_amd()
    if amd_pct is not None:
        AMD_RAW.append(amd_pct)
        amd_pct = sum(AMD_RAW) / len(AMD_RAW)
        amd_text = f"{amd_pct:.0f}%"
    if pct is not None:
        cpu_hist.append(round(pct, 1))
    mem_hist.append(round(mem_pct, 1))
    if nv_pct is not None:
        nv_hist.append(round(nv_pct, 1))
    if amd_pct is not None:
        amd_hist.append(round(amd_pct, 1))
    payload = {
        "host": socket.gethostname(),
        "cpu": f"{pct:.1f}%" if pct is not None else "",
        "load": load(),
        "mem": mem_text,
        "gpu_nv": nv_text,
        "gpu_amd": amd_text,
        "disk": disk(),
        "temp": temperature(),
        "batt": battery(),
        "vol": audio(),
        "agents": agents(),
        "macros": [{"id": m["id"], "label": m["label"]} for m in macros()],
        "agent_event": agent_event(),
        "net": network(),
        "up": uptime(),
        "ts": int(time.time() * 1000),
        "weather": weather(),
        "now": now_playing(),
        "hist": {
            "cpu": list(cpu_hist),
            "mem": list(mem_hist),
            "gpu_nv": list(nv_hist),
            "gpu_amd": list(amd_hist),
        },
    }
    return payload, cpu_now


def push(payload):
    serial = adb_serial()
    if not serial:
        return False
    now = payload.get("now") or {}
    if now:
        push_lyrics(serial, now)
    art_url = now.pop("art_url", "")
    if art_url and art_url != _art["url"]:
        try:
            data = urllib.request.urlopen(art_url, timeout=10).read()
            subprocess.run(["adb", "-s", serial, "shell", f"cat > {ART_REMOTE}"],
                           input=data, capture_output=True, timeout=15)
            _art["url"] = art_url
        except Exception:
            pass
    try:
        r = subprocess.run(
            ["adb", "-s", serial, "shell", f"cat > {REMOTE}"],
            input=json.dumps(payload).encode(),
            capture_output=True,
            timeout=15,
        )
        return r.returncode == 0
    except Exception:
        return False


def main():
    interval = DEFAULT_INTERVAL
    once = "--once" in sys.argv
    for arg in sys.argv[1:]:
        if arg.startswith("--interval="):
            interval = float(arg.split("=", 1)[1])

    prev_cpu = cpu_sample()             # prime the CPU delta
    cpu_hist = collections.deque(maxlen=HISTORY)
    mem_hist = collections.deque(maxlen=HISTORY)
    nv_hist = collections.deque(maxlen=HISTORY)
    amd_hist = collections.deque(maxlen=HISTORY)
    time.sleep(0.25)
    last_error = None
    ok = True
    last_push = 0.0
    while True:
        serial = adb_serial()
        # Poll fast for play/pause/next taps; push at the normal interval.
        acted = handle_commands(serial) if serial else False
        if acted or time.time() - last_push >= interval:
            payload, prev_cpu = sample(prev_cpu, cpu_hist, mem_hist, nv_hist, amd_hist)
            ok = push(payload)
            last_push = time.time()
            if ok:
                print(f"{time.strftime('%H:%M:%S')} pushed cpu={payload['cpu']} "
                      f"mem={payload['mem']}", flush=True)
                last_error = None
            else:
                msg = "no adb device" if serial is None else "push failed"
                if msg != last_error:
                    print(f"{time.strftime('%H:%M:%S')} {msg}", flush=True)
                    last_error = msg
        if once:
            return 0 if ok else 1
        time.sleep(0.02 if acted else 0.4)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(0)
