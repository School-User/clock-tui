package tui.clock;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Persistent settings for the clock, shared with the desktop configurator. */
public final class Config {

    private static final String TAG = "clock.tui";

    public boolean h24       = false;   // false = 12-hour display
    public boolean seconds   = true;    // live seconds in the status bar
    public boolean blink     = true;    // blink the colon
    public boolean scanlines = false;   // CRT scanline overlay
    public boolean calendar  = true;    // show the calendar page
    public boolean system    = true;    // show the system info page
    public boolean host      = true;    // show the laptop/desktop stats page
    public boolean weather   = true;    // show the weather page
    public boolean music     = true;    // show the now-playing page
    public boolean agents    = true;    // show the AI agents page
    public boolean macros    = true;    // show the macro buttons page
    public boolean timers    = true;    // show the timers page
    public boolean alarmOn   = false;   // wake-up alarm enabled
    public String  alarm     = "06:30"; // alarm time, 24-hour HH:MM
    public boolean boost     = false;   // max brightness: palette pushed to white
    public int     rotate    = 0;       // auto-advance pages every N seconds (0 = off)
    public String  date      = "long";  // long | short | iso | off
    public String  theme     = "green"; // green | amber | cyan | mono
    public int     brightness = 100;    // 20..100 (window brightness, %)
    public boolean night     = true;    // dim the panel when the room is dark
    public int     nightLux  = 20;      // ambient light below this = night
    public int     nightLevel = 18;     // brightness % while the room is dark
    public boolean saver     = false;   // screensaver after a period of no input
    public int     saverMin  = 5;       // idle minutes before it starts
    public String  saverMode = "dim";   // dim (minimal clock) | off (black)

    /** config.json lives in the app's external files dir so adb can read it. */
    public static File file(Context ctx) {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) dir = ctx.getFilesDir();
        return new File(dir, "config.json");
    }

    public static Config load(Context ctx) {
        File f = file(ctx);
        if (!f.exists()) {
            Config c = new Config();
            c.save(ctx);           // publish defaults once, so adb can read them
            return c;
        }
        try {
            return parse(new String(readAll(f), StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "config unreadable, using defaults: " + e);
            return new Config();
        }
    }

    public static Config parse(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        Config c = new Config();
        c.h24        = o.optBoolean("h24", c.h24);
        c.seconds    = o.optBoolean("seconds", c.seconds);
        c.blink      = o.optBoolean("blink", c.blink);
        c.scanlines  = o.optBoolean("scanlines", c.scanlines);
        c.calendar   = o.optBoolean("calendar", c.calendar);
        c.system     = o.optBoolean("system", c.system);
        c.host       = o.optBoolean("host", c.host);
        c.weather    = o.optBoolean("weather", c.weather);
        c.boost      = o.optBoolean("boost", c.boost);
        c.music      = o.optBoolean("music", c.music);
        c.agents     = o.optBoolean("agents", c.agents);
        c.macros     = o.optBoolean("macros", c.macros);
        c.timers     = o.optBoolean("timers", c.timers);
        c.alarmOn    = o.optBoolean("alarmOn", c.alarmOn);
        c.alarm      = validAlarm(o.optString("alarm", c.alarm));
        c.rotate     = Math.max(0, Math.min(3600, o.optInt("rotate", c.rotate)));
        c.date       = oneOf(o.optString("date", c.date), "long", "short", "iso", "off");
        c.theme      = oneOf(o.optString("theme", c.theme), "green", "amber", "cyan", "mono");
        c.brightness = Math.max(20, Math.min(100, o.optInt("brightness", c.brightness)));
        c.night      = o.optBoolean("night", c.night);
        c.nightLux   = Math.max(1, Math.min(5000, o.optInt("nightLux", c.nightLux)));
        c.nightLevel = Math.max(2, Math.min(100, o.optInt("nightLevel", c.nightLevel)));
        c.saver      = o.optBoolean("saver", c.saver);
        c.saverMin   = Math.max(1, Math.min(240, o.optInt("saverMin", c.saverMin)));
        c.saverMode  = oneOf(o.optString("saverMode", c.saverMode), "dim", "off");
        return c;
    }

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("h24", h24);
            o.put("seconds", seconds);
            o.put("blink", blink);
            o.put("scanlines", scanlines);
            o.put("calendar", calendar);
            o.put("system", system);
            o.put("host", host);
            o.put("weather", weather);
            o.put("boost", boost);
            o.put("music", music);
            o.put("agents", agents);
            o.put("macros", macros);
            o.put("timers", timers);
            o.put("alarmOn", alarmOn);
            o.put("alarm", alarm);
            o.put("rotate", rotate);
            o.put("date", date);
            o.put("theme", theme);
            o.put("brightness", brightness);
            o.put("night", night);
            o.put("nightLux", nightLux);
            o.put("nightLevel", nightLevel);
            o.put("saver", saver);
            o.put("saverMin", saverMin);
            o.put("saverMode", saverMode);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public void save(Context ctx) {
        File f = file(ctx);
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(toJson().getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception e) {
            Log.w(TAG, "could not save config: " + e);
        }
    }

    /** Accept only HH:MM in 24-hour time; anything else falls back to 06:30. */
    private static String validAlarm(String v) {
        if (v != null && v.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) return v;
        return "06:30";
    }

    private static String oneOf(String v, String... allowed) {
        for (String a : allowed) if (a.equals(v)) return v;
        return allowed[0];
    }

    private static byte[] readAll(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        byte[] buf = new byte[(int) f.length()];
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) break;
            off += n;
        }
        in.close();
        return buf;
    }
}
