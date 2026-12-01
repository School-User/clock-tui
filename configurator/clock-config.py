#!/usr/bin/env python3
"""clock.tui configurator — GTK4 front-end for the Android clock.

Reads/writes /sdcard/Android/data/tui.clock/files/config.json over adb and
pushes new settings into the running clock via a base64 intent extra.
"""

import base64
import json
import os
import re
import shutil
import subprocess
import threading
import time

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gdk", "4.0")
from gi.repository import Gdk, GLib, Gtk  # noqa: E402

APP_ID = "tui.clock.Configurator"
REMOTE = "/sdcard/Android/data/tui.clock/files/config.json"
ACTIVITY = "tui.clock/.MainActivity"
PAGES_REMOTE = "/sdcard/Android/data/tui.clock/files/pages.json"
MACROS_PATH = os.path.expanduser("~/.config/clock-tui/macros.json")
MACROS_MAX = 8

THEMES = ["green", "amber", "cyan", "mono"]
THEME_LABELS = ["Phosphor green", "Amber", "Ice cyan", "Mono white"]
DATES = ["long", "short", "iso", "off"]
ROTATE = [0, 15, 30, 60]
SAVER = ["dim", "off"]
SAVER_LABELS = ["Dim clock", "Blank screen"]
ROTATE_LABELS = ["Off — swipe only", "Every 15 s", "Every 30 s", "Every 60 s"]
DATE_LABELS = [
    "Long — Monday, 30 November 2026",
    "Short — Mon 30 Nov 2026",
    "ISO — 2026-11-30",
    "Hidden",
]

def battery_text(parts):
    if not parts:
        return "—"
    level = parts[0] + "%"
    if len(parts) >= 2:
        try:
            tenths = int(parts[1])
        except ValueError:
            return level
        if tenths > 0:
            return f"{level}  {tenths / 10:.1f}°C"
    return level


METRICS = [
    ("cpu", "CPU"), ("mem", "MEM"), ("gpu_nv", "GPU NV"), ("gpu_amd", "GPU AMD"),
    ("disk", "DISK"), ("temp", "TEMP"), ("load", "LOAD"), ("batt", "BATT"),
    ("net", "NET"), ("up", "UPTIME"), ("weather", "WEATHER"), ("date", "DATE"),
    ("time", "TIME"), ("host", "HOST"), ("agents", "AGENTS"),
]

STAT_KEYS = ["MODEL", "ANDROID", "UPTIME", "LOAD", "MEMORY", "STORAGE", "BATTERY", "NETWORK"]

DEFAULTS = {
    "h24": False,
    "seconds": True,
    "blink": True,
    "scanlines": False,
    "calendar": True,
    "system": True,
    "host": True,
    "weather": True,
    "music": True,
    "agents": True,
    "macros": True,
    "timers": True,
    "alarmOn": False,
    "alarm": "06:30",
    "boost": False,
    "rotate": 0,
    "date": "long",
    "theme": "green",
    "brightness": 100,
    "night": True,
    "nightLux": 20,
    "nightLevel": 18,
    "saver": False,
    "saverMin": 5,
    "saverMode": "dim",
}

CSS = b"""
window { background: #0f0f13; }
.card { background: #17171d; border: 1px solid #26262f; border-radius: 12px; padding: 16px; }
.title { font-size: 19px; font-weight: 700; color: #ececf3; }
.sub { color: #85859a; font-size: 12px; }
.section { color: #85859a; font-size: 11px; font-weight: 700; letter-spacing: 1px; }
.preview { background: #000000; border: 1px solid #26262f; border-radius: 12px; }
.status { font-family: monospace; font-size: 12px; color: #9a9aae; }
.status.error { color: #ff8a8a; }
.status.ok { color: #8fe6a8; }
.statkey { font-family: monospace; font-size: 11px; color: #7c7c90; }
.statval { font-family: monospace; font-size: 12px; color: #d2d2de; }
.pagecard { background: #1c1c23; border: 1px solid #2a2a33; border-radius: 8px; padding: 8px; }
.mono { font-family: monospace; }
label { color: #d6d6e2; }
"""


def load_macros(path=MACROS_PATH):
    """Read macros.json (label + command pairs), or [] when it is absent."""
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    if not isinstance(raw, dict):
        raise ValueError("expected a JSON object at the top level")
    macros = []
    for item in (raw.get("macros") or [])[:MACROS_MAX]:
        if isinstance(item, dict):
            macros.append({
                "label": str(item.get("label") or ""),
                "cmd": str(item.get("cmd") or ""),
            })
    return macros


def save_macros(macros, path=MACROS_PATH):
    """Write the macro list atomically, keeping any unrelated top-level keys."""
    existing = {}
    if os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                existing = data
            else:
                raise ValueError("not an object")
        except Exception:
            # Never silently destroy a hand-edited file we could not parse.
            try:
                shutil.copyfile(path, path + ".bak")
            except OSError:
                pass
    existing["macros"] = macros
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(existing, fh, indent=2)
        fh.write("\n")
    os.replace(tmp, path)


def adb(serial, args, timeout=12):
    cmd = ["adb"] + (["-s", serial] if serial else []) + args
    return subprocess.run(cmd, capture_output=True, timeout=timeout)


def detect_devices(attempts=3):
    """adb can be mid-restart; retry briefly before declaring the device gone."""
    for attempt in range(attempts):
        try:
            out = subprocess.run(
                ["adb", "devices"], capture_output=True, text=True, timeout=10
            ).stdout
        except Exception:
            out = ""
        found = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                found.append(parts[0])
        if found:
            return found
        if attempt + 1 < attempts:
            time.sleep(0.5)
    return []


class Window(Gtk.ApplicationWindow):
    def __init__(self, app):
        super().__init__(application=app, title="clock.tui · configurator")
        self.set_default_size(1080, 600)

        self.serial = None
        self._timer = None
        self.page_editors = []
        self.pages_loaded = False
        self.macro_editor = None

        root = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=18)
        for side in ("top", "bottom", "start", "end"):
            getattr(root, f"set_margin_{side}")(18)
        self.set_child(root)

        panel_box = self._panel()
        scroller = Gtk.ScrolledWindow()
        scroller.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scroller.set_child(panel_box)
        scroller.set_size_request(400, -1)
        root.append(scroller)
        root.append(self._preview())

        self._load_css()
        self.reload(from_device=True)
        self._timer = GLib.timeout_add_seconds(4, self._auto_tick)

    # ---------------------------------------------------------------- layout

    def _panel(self):
        panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        panel.add_css_class("card")
        panel.set_size_request(380, -1)

        head = Gtk.Label(label="clock.tui", xalign=0.0)
        head.add_css_class("title")
        sub = Gtk.Label(label="configure the clock on the Echo Show", xalign=0.0)
        sub.add_css_class("sub")
        panel.append(head)
        panel.append(sub)

        self.device_line = Gtk.Label(xalign=0.0)
        self.device_line.add_css_class("status")
        panel.append(self.device_line)

        grid = Gtk.Grid(column_spacing=16, row_spacing=12)
        panel.append(grid)
        self._row = 0

        def section(text):
            label = Gtk.Label(label=text, xalign=0.0)
            label.add_css_class("section")
            label.set_margin_top(6)
            grid.attach(label, 0, self._row, 2, 1)
            self._row += 1

        def field(text, widget):
            label = Gtk.Label(label=text, xalign=0.0)
            widget.set_hexpand(True)
            grid.attach(label, 0, self._row, 1, 1)
            grid.attach(widget, 1, self._row, 1, 1)
            self._row += 1
            return widget

        def switch(active):
            s = Gtk.Switch(active=active, halign=Gtk.Align.START)
            s.connect("notify::active", self._dirty)
            return s

        section("DISPLAY")
        self.dd_theme = field("Theme", Gtk.DropDown(model=Gtk.StringList.new(THEME_LABELS)))
        self.dd_theme.connect("notify::selected", self._dirty)

        self.sw_24h = field("24-hour clock", switch(False))
        self.sw_sec = field("Live seconds", switch(True))
        self.sw_blink = field("Blinking colon", switch(True))
        self.sw_scan = field("CRT scanlines", switch(False))

        section("TEXT")
        self.dd_date = field("Date line", Gtk.DropDown(model=Gtk.StringList.new(DATE_LABELS)))
        self.dd_date.connect("notify::selected", self._dirty)

        section("PAGES")
        self.sw_wx = field("Weather page", switch(True))
        self.sw_music = field("Music page (now playing)", switch(True))
        self.sw_agents = field("Agents page (AI sessions)", switch(True))
        self.sw_macros = field("Macros page (tap buttons)", switch(True))
        self.sw_timers = field("Timers page (countdowns)", switch(True))
        self.sw_host = field("Host page (this PC's stats)", switch(True))
        self.sw_cal = field("Calendar page", switch(True))
        self.sw_sys = field("System page", switch(True))
        self.dd_rotate = field("Auto-rotate", Gtk.DropDown(model=Gtk.StringList.new(ROTATE_LABELS)))
        self.dd_rotate.connect("notify::selected", self._dirty)

        pager = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        prev_btn = Gtk.Button(label="\u25C0 Prev page")
        prev_btn.connect("clicked", lambda *_: self.jump(-1))
        next_btn = Gtk.Button(label="Next page \u25B6")
        next_btn.connect("clicked", lambda *_: self.jump(1))
        pager.append(prev_btn)
        pager.append(next_btn)
        grid.attach(pager, 0, self._row, 2, 1)
        self._row += 1

        self.sw_boost = field("Max brightness (white boost)", switch(False))

        section("CUSTOM PAGES")
        self.pages_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        grid.attach(self.pages_box, 0, self._row, 2, 1)
        self._row += 1
        add_btn = Gtk.Button(label="+ Add page")
        add_btn.connect("clicked", lambda *_: self.add_page())
        grid.attach(add_btn, 0, self._row, 2, 1)
        self._row += 1

        section("SCREEN")
        self.sc_bright = Gtk.Scale.new_with_range(Gtk.Orientation.HORIZONTAL, 20, 100, 5)
        self.sc_bright.set_digits(0)
        self.sc_bright.set_draw_value(True)
        self.sc_bright.set_value_pos(Gtk.PositionType.RIGHT)
        self.sc_bright.connect("value-changed", self._dirty)
        field("Brightness %", self.sc_bright)

        self.sw_night = field("Night dimming (light sensor)", switch(True))
        self.sp_night_lux = Gtk.SpinButton.new_with_range(1, 2000, 1)
        self.sp_night_lux.set_value(20)
        self.sp_night_lux.connect("value-changed", self._dirty)
        field("Dark below (lux)", self.sp_night_lux)

        self.sc_night = Gtk.Scale.new_with_range(Gtk.Orientation.HORIZONTAL, 2, 100, 1)
        self.sc_night.set_digits(0)
        self.sc_night.set_draw_value(True)
        self.sc_night.set_value_pos(Gtk.PositionType.RIGHT)
        self.sc_night.connect("value-changed", self._dirty)
        field("Night brightness %", self.sc_night)

        preview = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        dark_btn = Gtk.Button(label="Preview dark")
        dark_btn.connect("clicked", lambda *_: self.preview_lux(5))
        light_btn = Gtk.Button(label="Preview bright")
        light_btn.connect("clicked", lambda *_: self.preview_lux(600))
        preview.append(dark_btn)
        preview.append(light_btn)
        field("Try it", preview)

        section("SCREEN SAVER")
        self.sw_saver = field("Dim after inactivity", switch(False))

        self.sp_saver_min = Gtk.SpinButton.new_with_range(1, 240, 1)
        self.sp_saver_min.set_value(5)
        self.sp_saver_min.connect("value-changed", self._dirty)
        field("Idle minutes", self.sp_saver_min)

        self.dd_saver = field("Style", Gtk.DropDown(model=Gtk.StringList.new(SAVER_LABELS)))
        self.dd_saver.connect("notify::selected", self._dirty)

        section("ALARM")
        self.sw_alarm = field("Wake-up alarm (daily)", switch(False))

        alarm_box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=6)
        self.sp_alarm_h = Gtk.SpinButton.new_with_range(0, 23, 1)
        self.sp_alarm_h.set_value(6)
        self.sp_alarm_h.set_width_chars(2)
        self.sp_alarm_h.connect("value-changed", self._dirty)
        self.sp_alarm_m = Gtk.SpinButton.new_with_range(0, 59, 1)
        self.sp_alarm_m.set_value(30)
        self.sp_alarm_m.set_width_chars(2)
        self.sp_alarm_m.connect("value-changed", self._dirty)
        alarm_box.append(self.sp_alarm_h)
        alarm_box.append(Gtk.Label(label=":"))
        alarm_box.append(self.sp_alarm_m)
        field("Time (24-hour)", alarm_box)

        test_alarm = Gtk.Button(label="Test alarm now")
        test_alarm.connect("clicked", lambda *_: self.preview_alarm())
        field("Try it", test_alarm)

        section("MACRO BUTTONS")
        macro_hint = Gtk.Label(
            label="Up to eight buttons that run commands on this PC. "
                  "The clock only ever sees the labels.",
            xalign=0.0,
        )
        macro_hint.add_css_class("sub")
        macro_hint.set_wrap(True)
        grid.attach(macro_hint, 0, self._row, 2, 1)
        self._row += 1
        edit_macros = Gtk.Button(label="Edit macro buttons…")
        edit_macros.connect("clicked", lambda *_: self.edit_macros())
        grid.attach(edit_macros, 0, self._row, 2, 1)
        self._row += 1

        buttons = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        buttons.set_margin_top(8)
        apply_btn = Gtk.Button(label="Apply to device")
        apply_btn.add_css_class("suggested-action")
        apply_btn.connect("clicked", lambda *_: self.apply())
        reload_btn = Gtk.Button(label="Reload")
        reload_btn.connect("clicked", lambda *_: self.reload(from_device=True))
        buttons.append(apply_btn)
        buttons.append(reload_btn)
        panel.append(buttons)

        sync_btn = Gtk.Button(label="Sync device clock (uses this PC's time)")
        sync_btn.set_margin_top(2)
        sync_btn.connect("clicked", lambda *_: self.sync_clock())
        panel.append(sync_btn)

        self.status = Gtk.Label(label="", xalign=0.0)
        self.status.add_css_class("status")
        self.status.set_wrap(True)
        panel.append(self.status)

        return panel

    def _preview(self):
        right = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        right.set_hexpand(True)

        head = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        label = Gtk.Label(label="DEVICE PREVIEW", xalign=0.0)
        label.add_css_class("section")
        label.set_hexpand(True)
        head.append(label)
        self.sw_live = Gtk.Switch(active=True)
        head.append(Gtk.Label(label="live"))
        head.append(self.sw_live)
        right.append(head)

        frame = Gtk.Box()
        frame.add_css_class("preview")
        frame.set_hexpand(True)
        frame.set_vexpand(True)
        frame.set_size_request(640, 340)
        self.picture = Gtk.Picture()
        self.picture.set_content_fit(Gtk.ContentFit.CONTAIN)
        self.picture.set_can_shrink(True)
        self.picture.set_hexpand(True)
        self.picture.set_vexpand(True)
        frame.append(self.picture)
        right.append(frame)

        self.preview_note = Gtk.Label(label="", xalign=0.0)
        self.preview_note.add_css_class("status")
        right.append(self.preview_note)

        stats = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6)
        stats.add_css_class("card")
        stats_head = Gtk.Label(label="DEVICE STATS", xalign=0.0)
        stats_head.add_css_class("section")
        stats.append(stats_head)

        grid = Gtk.Grid(column_spacing=16, row_spacing=3)
        stats.append(grid)
        self.stat_values = {}
        for i, key in enumerate(STAT_KEYS):
            k = Gtk.Label(label=key, xalign=0.0)
            k.add_css_class("statkey")
            v = Gtk.Label(label="—", xalign=0.0)
            v.add_css_class("statval")
            v.set_hexpand(True)
            grid.attach(k, 0, i, 1, 1)
            grid.attach(v, 1, i, 1, 1)
            self.stat_values[key] = v
        right.append(stats)

        return right

    def _load_css(self):
        provider = Gtk.CssProvider()
        provider.load_from_data(CSS)
        Gtk.StyleContext.add_provider_for_display(
            Gdk.Display.get_default(),
            provider,
            Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION,
        )

    # ---------------------------------------------------------- custom pages

    def add_page(self, data=None):
        data = data or {}
        editor = PageEditor(
            self,
            title=data.get("title", ""),
            text="\n".join(data.get("text", []) or []),
            metrics=data.get("metrics", ()) or (),
        )
        self.page_editors.append(editor)
        self.pages_box.append(editor)
        self._say("New page added — press Apply to send it.")

    def preview_lux(self, lux):
        """Fake a light level on the device for a minute (night tuning)."""
        if not self.serial:
            self._say("No device connected.", error=True)
            return
        r = adb(self.serial, ["shell", "am", "start", "-n", ACTIVITY,
                              "--ei", "lux", str(lux)])
        if r.returncode == 0:
            self._say(f"Previewing {lux} lux for a minute.")
        else:
            self._say("Preview failed.", error=True)

    def preview_alarm(self):
        """Ring the alarm on the device now (no waiting until morning)."""
        if not self.serial:
            self._say("No device connected.", error=True)
            return
        r = adb(self.serial, ["shell", "am", "start", "-n", ACTIVITY,
                              "--ei", "alarm", "1"])
        if r.returncode == 0:
            self._say("Alarm ringing on the device — press STOP there.")
        else:
            self._say("Test failed.", error=True)

    def edit_macros(self):
        """Open the macro editor; it edits this PC's macros.json directly."""
        if self.macro_editor is not None and self.macro_editor.get_visible():
            self.macro_editor.present()
            return
        self.macro_editor = MacroEditor(self)
        self.macro_editor.present()

    def remove_page(self, editor):
        if editor in self.page_editors:
            self.page_editors.remove(editor)
        self.pages_box.remove(editor)
        self._say("Page removed — press Apply to send it.")

    def _load_pages(self, serial):
        self.pages_loaded = False
        try:
            raw = adb(serial, ["shell", "cat", PAGES_REMOTE], timeout=15)
            pages = json.loads(raw.stdout.decode("utf-8", "replace") or "{}").get("pages", [])
            self.pages_loaded = True
        except Exception as exc:
            pages = []
            self._say(f"Could not read custom pages: {exc}", error=True)
        for editor in list(self.page_editors):
            self.pages_box.remove(editor)
        self.page_editors = []
        for page in pages:
            self.add_page({k: page.get(k) for k in ("title", "text", "metrics")})

    # ---------------------------------------------------------------- values

    def _widgets_to_cfg(self):
        return {
            "h24": self.sw_24h.get_active(),
            "seconds": self.sw_sec.get_active(),
            "blink": self.sw_blink.get_active(),
            "scanlines": self.sw_scan.get_active(),
            "calendar": self.sw_cal.get_active(),
            "system": self.sw_sys.get_active(),
            "host": self.sw_host.get_active(),
            "weather": self.sw_wx.get_active(),
            "music": self.sw_music.get_active(),
            "agents": self.sw_agents.get_active(),
            "macros": self.sw_macros.get_active(),
            "timers": self.sw_timers.get_active(),
            "alarmOn": self.sw_alarm.get_active(),
            "alarm": f"{int(self.sp_alarm_h.get_value()):02d}:{int(self.sp_alarm_m.get_value()):02d}",
            "rotate": ROTATE[self.dd_rotate.get_selected()],
            "date": DATES[self.dd_date.get_selected()],
            "theme": THEMES[self.dd_theme.get_selected()],
            "brightness": int(round(self.sc_bright.get_value())),
            "boost": self.sw_boost.get_active(),
            "night": self.sw_night.get_active(),
            "nightLux": int(round(self.sp_night_lux.get_value())),
            "nightLevel": int(round(self.sc_night.get_value())),
            "saver": self.sw_saver.get_active(),
            "saverMin": int(round(self.sp_saver_min.get_value())),
            "saverMode": SAVER[self.dd_saver.get_selected()],
        }

    def _cfg_to_widgets(self, cfg):
        def pick(options, value):
            return options.index(value) if value in options else 0

        self.dd_theme.set_selected(pick(THEMES, cfg.get("theme", "green")))
        self.dd_date.set_selected(pick(DATES, cfg.get("date", "long")))
        self.sw_24h.set_active(bool(cfg.get("h24", False)))
        self.sw_sec.set_active(bool(cfg.get("seconds", True)))
        self.sw_blink.set_active(bool(cfg.get("blink", True)))
        self.sw_scan.set_active(bool(cfg.get("scanlines", False)))
        self.sw_wx.set_active(bool(cfg.get("weather", True)))
        self.sw_music.set_active(bool(cfg.get("music", True)))
        self.sw_agents.set_active(bool(cfg.get("agents", True)))
        self.sw_macros.set_active(bool(cfg.get("macros", True)))
        self.sw_timers.set_active(bool(cfg.get("timers", True)))
        self.sw_alarm.set_active(bool(cfg.get("alarmOn", False)))
        try:
            ah, am = [int(x) for x in str(cfg.get("alarm", "06:30")).split(":")[:2]]
        except Exception:
            ah, am = 6, 30
        self.sp_alarm_h.set_value(float(ah))
        self.sp_alarm_m.set_value(float(am))
        self.sw_host.set_active(bool(cfg.get("host", True)))
        self.sw_cal.set_active(bool(cfg.get("calendar", True)))
        self.sw_sys.set_active(bool(cfg.get("system", True)))
        self.dd_rotate.set_selected(pick(ROTATE, cfg.get("rotate", 0)))
        self.sc_bright.set_value(float(cfg.get("brightness", 100)))
        self.sw_boost.set_active(bool(cfg.get("boost", False)))
        self.sw_night.set_active(bool(cfg.get("night", True)))
        self.sp_night_lux.set_value(float(cfg.get("nightLux", 20)))
        self.sc_night.set_value(float(cfg.get("nightLevel", 18)))
        self.sw_saver.set_active(bool(cfg.get("saver", False)))
        self.sp_saver_min.set_value(float(cfg.get("saverMin", 5)))
        self.dd_saver.set_selected(pick(SAVER, cfg.get("saverMode", "dim")))

    # ------------------------------------------------------------------- adb

    def reload(self, from_device=True):
        devices = detect_devices()
        if not devices:
            self.serial = None
            self.device_line.set_text("no device — connect the Echo Show with adb")
            self._say("No authorized adb device found.", error=True)
            return
        self.serial = devices[0]
        self.device_line.set_text(f"device  {self.serial}")

        if not from_device:
            return
        try:
            r = adb(self.serial, ["shell", "cat", REMOTE])
            cfg = dict(DEFAULTS)
            if r.returncode == 0 and r.stdout.strip():
                cfg.update(json.loads(r.stdout.decode("utf-8", "replace")))
            self._cfg_to_widgets(cfg)
            self._load_pages(self.serial)
            self._say("Loaded settings from device.")
        except Exception as exc:
            self._say(f"Could not read config: {exc}", error=True)
        self._screenshot()
        self._refresh_stats()

    def apply(self):
        if not self.serial:
            self._say("No device connected.", error=True)
            return
        cfg = self._widgets_to_cfg()
        payload = json.dumps(cfg, separators=(",", ":"))
        b64 = base64.b64encode(payload.encode()).decode()
        if self.pages_loaded:
            pages = json.dumps({"pages": [e.data() for e in self.page_editors]}).encode()
            try:
                keep = os.path.expanduser("~/.cache/clock-tui/pages.last.json")
                os.makedirs(os.path.dirname(keep), exist_ok=True)
                with open(keep, "wb") as fh:
                    fh.write(pages)
                subprocess.run(["adb", "-s", self.serial, "shell", f"cat > {PAGES_REMOTE}"],
                               input=pages, capture_output=True, timeout=15)
            except Exception as exc:
                self._say(f"Could not send pages: {exc}", error=True)
                return
        try:
            r = adb(self.serial, ["shell", "am", "start", "-n", ACTIVITY, "--es", "c64", b64])
            if r.returncode != 0:
                raise RuntimeError(r.stderr.decode("utf-8", "replace").strip())
            self._say("Applied. Refreshing preview…")
            GLib.timeout_add(1200, self._after_apply)
        except Exception as exc:
            self._say(f"Apply failed: {exc}", error=True)

    def sync_clock(self):
        """Set the device clock from this machine (adb root + RTC write)."""
        if not self.serial:
            self._say("No device connected.", error=True)
            return
        threading.Thread(target=self._sync_clock, daemon=True).start()

    def _sync_clock(self):
        serial = self.serial

        def sh(args, timeout=25):
            return subprocess.run(["adb"] + (["-s", serial] if serial else []) + args,
                                  capture_output=True, timeout=timeout)

        GLib.idle_add(self._say, "Syncing clock (restarting adb as root)…")
        try:
            sh(["root"], timeout=30)
            time.sleep(2)
            subprocess.run(["adb", "-s", serial, "wait-for-device"], timeout=30)

            stamp = time.strftime("%m%d%H%M%Y") + "." + time.strftime("%S")
            r = sh(["shell", "date", stamp])
            if r.returncode != 0:
                raise RuntimeError(r.stderr.decode("utf-8", "replace").strip() or "date failed")
            sh(["shell", "hwclock", "-w", "-u"])

            sh(["unroot"], timeout=30)
            time.sleep(2)
            subprocess.run(["adb", "-s", serial, "wait-for-device"], timeout=30)

            GLib.idle_add(self._say, "Device clock synced to this computer.", False, True)
            GLib.idle_add(self._after_jump)
        except Exception as exc:
            GLib.idle_add(self._say, f"Clock sync failed: {exc}", True)

    def jump(self, delta):
        if not self.serial:
            self._say("No device connected.", error=True)
            return
        try:
            adb(self.serial, ["shell", "am", "start", "-n", ACTIVITY,
                              "--ei", "page_delta", str(delta)])
            GLib.timeout_add(800, self._after_jump)
        except Exception as exc:
            self._say(f"Page switch failed: {exc}", error=True)

    def _after_jump(self):
        self._screenshot()
        return False

    def _after_apply(self):
        self._screenshot()
        self._refresh_stats()
        self._say("Applied.", ok=True)
        return False

    def _screenshot(self):
        if not self.serial:
            return
        try:
            r = adb(self.serial, ["exec-out", "screencap", "-p"], timeout=20)
            if r.returncode != 0 or not r.stdout:
                raise RuntimeError("screencap failed")
            texture = Gdk.Texture.new_from_bytes(GLib.Bytes.new(r.stdout))
            self.picture.set_paintable(texture)
            self.preview_note.set_text(
                GLib.DateTime.new_now_local().format("%H:%M:%S") + "  ·  live from device"
            )
        except Exception as exc:
            self.preview_note.set_text(f"preview unavailable: {exc}")

    def _auto_tick(self):
        if not self.serial:
            self.reload(from_device=True)     # device (re)appeared while we waited
        else:
            self._refresh_stats()
            if self.sw_live.get_active():
                self._screenshot()
        return True

    # ---------------------------------------------------------- device stats

    def _set_stats(self, values):
        for key, label in self.stat_values.items():
            label.set_text(values.get(key, "—") if values else "—")

    def _refresh_stats(self):
        """One round-trip of device metrics; blanks out when adb is gone."""
        if not self.serial:
            self._set_stats(None)
            return
        try:
            self._refresh_stats_inner()
        except Exception:
            self._set_stats(None)

    def _refresh_stats_inner(self):
        cmd = (
            "echo M=$(getprop ro.product.model);"
            "echo A=$(getprop ro.build.version.release) API$(getprop ro.build.version.sdk);"
            "echo P=$(cat /sys/devices/system/cpu/present);"
            "echo U=$(cut -d' ' -f1 /proc/uptime);"
            "echo L=$(cut -d' ' -f1 /proc/loadavg);"
            "echo MT=$(awk '/MemTotal/{print $2}' /proc/meminfo);"
            "echo MA=$(awk '/MemAvailable/{print $2}' /proc/meminfo);"
            "echo DF=$(df -k /data | tail -1);"
            "echo B=$(dumpsys battery | awk -F': ' '/level:|temperature:/{printf \"%s;\", $2}');"
            "echo I=$(ip -4 addr show wlan0 2>/dev/null | awk '/inet /{print $2}' | head -1)"
        )
        try:
            r = adb(self.serial, ["shell", cmd], timeout=15)
            raw = {}
            for line in r.stdout.decode("utf-8", "replace").splitlines():
                if "=" in line:
                    k, _, v = line.partition("=")
                    raw[k.strip()] = v.strip()
        except Exception:
            self._set_stats(None)
            self.preview_note.set_text("device stats unavailable")
            return

        def num(key, default=0.0):
            try:
                return float(raw.get(key, default))
            except ValueError:
                return default

        up = int(num("U"))
        d, rem = divmod(up, 86400)
        h, rem = divmod(rem, 3600)
        m = rem // 60

        mt, ma = num("MT"), num("MA")

        # "df -k /data" -> fs total used avail use% mount
        df = (raw.get("DF") or "").split()
        df_total = int(df[1]) if len(df) >= 3 and df[1].isdigit() else 0
        df_used = int(df[2]) if df_total and df[2].isdigit() else 0

        cores = 0
        for part in (raw.get("P") or "").split(","):
            if "-" in part:
                lo, _, hi = part.partition("-")
                if lo.isdigit() and hi.isdigit():
                    cores += int(hi) - int(lo) + 1
            elif part.isdigit():
                cores += 1

        battery = [b for b in (raw.get("B") or "").split(";") if b]

        vals = {
            "MODEL": raw.get("M", "—"),
            "ANDROID": raw.get("A", "—"),
            "UPTIME": f"{d}d {h:02d}:{m:02d}",
            "LOAD": f"{raw.get('L', '?')}" + (f"  ({cores} cores)" if cores else ""),
            "MEMORY": f"{(mt - ma) / 1048576:.1f} / {mt / 1048576:.1f} GB",
            "STORAGE": (f"{df_used / 1048576:.1f} / {df_total / 1048576:.1f} GB"
                        if df_total else "—"),
            "BATTERY": battery_text(battery),
            "NETWORK": raw.get("I", "offline") or "offline",
        }
        self._set_stats(vals)

    # --------------------------------------------------------------- helpers

    def _dirty(self, *_):
        self._say("Unsaved changes — press Apply.")

    def _say(self, text, error=False, ok=False):
        self.status.set_text(text)
        self.status.remove_css_class("error")
        self.status.remove_css_class("ok")
        if error:
            self.status.add_css_class("error")
        elif ok:
            self.status.add_css_class("ok")


class PageEditor(Gtk.Box):
    """One custom page: title, body text, and the metrics block to include."""

    def __init__(self, window, title="", text="", metrics=()):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=6)
        self.add_css_class("pagecard")

        head = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=6)
        self.title = Gtk.Entry()
        self.title.set_placeholder_text("page title")
        self.title.set_hexpand(True)
        self.title.set_text(title or "")
        remove = Gtk.Button(label="Remove")
        remove.connect("clicked", lambda *_: window.remove_page(self))
        head.append(self.title)
        head.append(remove)
        self.append(head)

        scroller = Gtk.ScrolledWindow()
        scroller.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scroller.set_size_request(-1, 80)
        self.text = Gtk.TextView()
        self.text.set_wrap_mode(Gtk.WrapMode.WORD_CHAR)
        self.text.set_monospace(True)
        self.text.get_buffer().set_text(text or "")
        scroller.set_child(self.text)
        self.append(scroller)

        flow = Gtk.FlowBox()
        flow.set_selection_mode(Gtk.SelectionMode.NONE)
        flow.set_max_children_per_line(3)
        flow.set_min_children_per_line(2)
        flow.set_column_spacing(4)
        flow.set_row_spacing(2)
        self.checks = {}
        for key, label in METRICS:
            cb = Gtk.CheckButton(label=label)
            cb.set_active(key in metrics)
            self.checks[key] = cb
            flow.insert(cb, -1)
        self.append(flow)

    def data(self):
        buf = self.text.get_buffer()
        text = buf.get_text(buf.get_start_iter(), buf.get_end_iter(), False)
        return {
            "title": self.title.get_text().strip() or "PAGE",
            "text": [line.rstrip() for line in text.splitlines()],
            "metrics": [k for k, cb in self.checks.items() if cb.get_active()],
        }


class MacroRow(Gtk.Box):
    """One label + command pair."""

    def __init__(self, editor, label="", cmd=""):
        super().__init__(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        self.add_css_class("pagecard")

        self.label_entry = Gtk.Entry()
        self.label_entry.set_placeholder_text("LABEL")
        self.label_entry.set_max_length(20)
        self.label_entry.set_width_chars(14)
        self.label_entry.set_text(label or "")

        self.cmd_entry = Gtk.Entry()
        self.cmd_entry.set_placeholder_text("command to run on this PC")
        self.cmd_entry.set_hexpand(True)
        self.cmd_entry.add_css_class("mono")
        self.cmd_entry.set_text(cmd or "")

        remove = Gtk.Button(label="Remove")
        remove.connect("clicked", lambda *_: editor.remove_row(self))

        self.append(self.label_entry)
        self.append(self.cmd_entry)
        self.append(remove)

    def data(self):
        return {
            "label": self.label_entry.get_text().strip()[:20],
            "cmd": self.cmd_entry.get_text().strip(),
        }


class MacroEditor(Gtk.Window):
    """Edit ~/.config/clock-tui/macros.json; the host agent picks it up live."""

    def __init__(self, parent):
        super().__init__(transient_for=parent, modal=True, title="Macro buttons")
        self.parent_window = parent
        self.set_default_size(860, 560)
        self.rows = []

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        for side in ("top", "bottom", "start", "end"):
            getattr(root, f"set_margin_{side}")(18)
        self.set_child(root)

        title = Gtk.Label(label="Macro buttons", xalign=0.0)
        title.add_css_class("title")
        sub = Gtk.Label(
            label="Each button runs a shell command on this computer (in your "
                  "home folder). The clock only receives the labels, so it can "
                  "never choose what runs. Up to eight macros; edits apply as "
                  "soon as you save.",
            xalign=0.0,
        )
        sub.add_css_class("sub")
        sub.set_wrap(True)
        root.append(title)
        root.append(sub)

        scroller = Gtk.ScrolledWindow()
        scroller.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scroller.set_vexpand(True)
        self.rows_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        scroller.set_child(self.rows_box)
        root.append(scroller)

        self.add_btn = Gtk.Button(label="+ Add macro")
        self.add_btn.connect("clicked", lambda *_: self.add_row())
        root.append(self.add_btn)

        footer = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        self.status = Gtk.Label(label="", xalign=0.0)
        self.status.add_css_class("status")
        self.status.set_hexpand(True)
        self.status.set_wrap(True)
        cancel = Gtk.Button(label="Cancel")
        cancel.connect("clicked", lambda *_: self.close())
        save = Gtk.Button(label="Save macros")
        save.add_css_class("suggested-action")
        save.connect("clicked", lambda *_: self.save())
        footer.append(self.status)
        footer.append(cancel)
        footer.append(save)
        root.append(footer)

        key = Gtk.EventControllerKey()
        key.connect("key-pressed", self._on_key)
        self.add_controller(key)

        try:
            macros = load_macros()
        except FileNotFoundError:
            macros = []
        except Exception as exc:
            macros = []
            self._say(f"Could not read macros.json: {exc}", error=True)
        for macro in macros:
            self.add_row(macro.get("label", ""), macro.get("cmd", ""))
        if not macros:
            self.add_row()
        if self.rows:
            self.rows[0].label_entry.grab_focus()

    def _on_key(self, _controller, keyval, _keycode, _state):
        if keyval == Gdk.KEY_Escape:
            self.close()
            return True
        return False

    def add_row(self, label="", cmd=""):
        if len(self.rows) >= MACROS_MAX:
            return None
        row = MacroRow(self, label, cmd)
        self.rows.append(row)
        self.rows_box.append(row)
        self._update_add_button()
        return row

    def remove_row(self, row):
        if row in self.rows:
            self.rows.remove(row)
        self.rows_box.remove(row)
        self._update_add_button()

    def _update_add_button(self):
        full = len(self.rows) >= MACROS_MAX
        self.add_btn.set_sensitive(not full)
        self.add_btn.set_tooltip_text(
            "Eight macros is the maximum." if full else None
        )

    def save(self):
        macros = []
        seen = set()
        for index, row in enumerate(self.rows):
            data = row.data()
            label = data["label"] or f"MACRO {index + 1}"
            cmd = data["cmd"]
            if not cmd:
                self._say(f"“{label}” has no command.", error=True)
                row.cmd_entry.grab_focus()
                return
            slug = re.sub(r"[^a-z0-9]+", "-", label.lower()).strip("-") or f"m{index}"
            if slug in seen:
                self._say(f"Two macros use the label “{label}” — labels must be unique.",
                          error=True)
                row.label_entry.grab_focus()
                return
            seen.add(slug)
            macros.append({"label": label[:20], "cmd": cmd})
        try:
            save_macros(macros)
        except Exception as exc:
            self._say(f"Could not save: {exc}", error=True)
            return
        self.parent_window._say(
            f"Saved {len(macros)} macro button(s) — the clock updates in a moment.",
            ok=True,
        )
        self.close()

    def _say(self, text, error=False):
        self.status.set_text(text)
        self.status.remove_css_class("error")
        self.status.remove_css_class("ok")
        if error:
            self.status.add_css_class("error")


class App(Gtk.Application):
    def __init__(self):
        super().__init__(application_id=APP_ID)

    def do_activate(self):
        win = self.props.active_window
        if not win:
            win = Window(self)
        win.present()


if __name__ == "__main__":
    App().run()
