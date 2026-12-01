package tui.clock;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.util.Log;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A terminal-styled clock with swipeable pages:
 * 1. clock + date, 2. month calendar, 3. system info.
 */
public class ClockView extends View implements Runnable, SensorEventListener {

    /** bg, frame, dim, mid, bright */
    private static final int[][] THEMES = {
            {0xFF050A06, 0xFF1D4A32, 0xFF2B6A46, 0xFF57BE84, 0xFFB2FFCD}, // green
            {0xFF0B0700, 0xFF4A3610, 0xFF6B4E1E, 0xFFBE8A2F, 0xFFFFDD8A}, // amber
            {0xFF04090B, 0xFF0F3A44, 0xFF1E5E6B, 0xFF3FA9BE, 0xFFA5F1FF}, // cyan
            {0xFF080808, 0xFF2E2E2E, 0xFF555555, 0xFF9A9A9A, 0xFFF2F2F2}, // mono
    };

    /** 5x7 bitmap font, one bitmask per row, MSB = leftmost column. */
    private static final int[][] DIGIT = {
            {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E}, // 0
            {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E}, // 1
            {0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F}, // 2
            {0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E}, // 3
            {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02}, // 4
            {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E}, // 5
            {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E}, // 6
            {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08}, // 7
            {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E}, // 8
            {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C}, // 9
    };
    private static final int[] COLON = {0x00, 0x00, 0x03, 0x00, 0x00, 0x03, 0x00};

    private static final int PAGE_CLOCK = 0;
    private static final int PAGE_CALENDAR = 1;
    private static final int PAGE_SYSTEM = 2;
    private static final int PAGE_HOST = 3;
    private static final int PAGE_WEATHER = 4;
    private static final int PAGE_MUSIC = 5;
    private static final int PAGE_AGENTS = 6;
    private static final int PAGE_MACROS = 7;
    private static final int PAGE_TIMERS = 8;
    private static final int USER_PAGE_BASE = 100;

    private final Paint block = new Paint();
    private final Paint glow = new Paint();
    private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rule = new Paint();
    private final Paint scan = new Paint();
    private final Paint mono = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint monoDim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint monoBig = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint monoBright = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursor = new Paint();
    private final Paint cut = new Paint();
    private final Paint inverse = new Paint();
    private final Paint inverseText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graphLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graphGrid = new Paint();
    private final Paint graphBox = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Path graphPath = new Path();
    private final Path graphArea = new Path();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final WeatherFetcher deviceWeather;
    private final Calendar cal = Calendar.getInstance();
    private final SimpleDateFormat dateFmt;

    private Config cfg = new Config();
    private int page = 0;
    private long pageAt = SystemClock.uptimeMillis();

    private boolean armed;
    private float downX, downY;
    private long downAt;

    private String[] systemLines;
    private long systemLinesAt;

    /**
     * The device has no battery-backed RTC: a power cut resets the clock to a
     * stale factory date. We keep the last time we believed in and, when the
     * system clock comes back in the past, continue from that instead.
     */
    private static final String LAST_KNOWN = "last_known";
    private long timeOffset;
    private long lastKnown;
    private long lastPersist;

    public ClockView(Context ctx) {
        super(ctx);
        dateFmt = new SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault());

        Typeface tf = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL);
        Typeface tfb = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
        mono.setTypeface(tf);
        monoDim.setTypeface(tf);
        monoBig.setTypeface(tfb);
        monoBright.setTypeface(tfb);
        title.setTypeface(tfb);

        frame.setStyle(Paint.Style.STROKE);
        block.setStyle(Paint.Style.FILL);
        scan.setColor(0x12000000);

        initClock();
        deviceWeather = new WeatherFetcher(ctx);
        setConfig(new Config());
    }

    /** Restore the time floor: last known epoch, or 0 if the clock is sane. */
    private void initClock() {
        lastKnown = readLastKnown();
        long real = System.currentTimeMillis();
        timeOffset = lastKnown > real ? lastKnown - real : 0;
        lastPersist = real;
    }

    /** Corrected wall clock: system time plus the floor offset. */
    private long now() {
        return System.currentTimeMillis() + timeOffset;
    }

    /** Called once a second: drop the offset if the RTC was fixed, persist hourly. */
    private void persistClock() {
        long real = System.currentTimeMillis();
        if (timeOffset > 0 && real >= lastKnown) timeOffset = 0;   // clock got fixed
        long t = real + timeOffset;
        if (t - lastPersist >= 60_000L) {
            lastKnown = t;
            lastPersist = t;
            writeLastKnown(t);
        }
    }

    private long readLastKnown() {
        try {
            File f = new File(getContext().getFilesDir(), LAST_KNOWN);
            if (!f.exists()) return 0;
            String s = new String(readAll(f), StandardCharsets.UTF_8).trim();
            return Long.parseLong(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private void writeLastKnown(long epochMs) {
        try {
            FileOutputStream out = new FileOutputStream(
                    new File(getContext().getFilesDir(), LAST_KNOWN));
            out.write(String.valueOf(epochMs).getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {
        }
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

    /** Swap in new settings and repaint. */
    public void setConfig(Config c) {
        String prevAlarm = cfg.alarm;
        cfg = c;
        int[] p = THEMES[themeIndex(c.theme)].clone();
        if (c.boost) {
            // one step up the palette and pure white on top: same backlight,
            // noticeably brighter pixels on a mostly-dark TUI
            p[1] = p[2];
            p[2] = p[3];
            p[3] = p[4];
            p[4] = 0xFFFFFFFF;
        }
        int bg = p[0], bright = p[4];

        block.setColor(bright);
        glow.setColor((0x2A << 24) | (bright & 0x00FFFFFF));
        frame.setColor(p[1]);
        rule.setColor(p[2]);
        mono.setColor(p[3]);
        monoDim.setColor(p[2]);
        monoBig.setColor(p[3]);
        monoBright.setColor(bright);
        title.setColor(bright);
        cursor.setColor(bright);
        cut.setColor(bg);
        inverse.setColor(bright);
        inverseText.setColor(bg);
        inverseText.setTypeface(monoBig.getTypeface());
        graphFill.setColor((0x33 << 24) | (bright & 0x00FFFFFF));
        graphLine.setColor(bright);
        graphLine.setStyle(Paint.Style.STROKE);
        graphGrid.setColor((0x55 << 24) | (p[2] & 0x00FFFFFF));
        graphBox.setColor(p[1]);
        graphBox.setStyle(Paint.Style.STROKE);

        setBackgroundColor(bg);
        page = Math.max(0, Math.min(page, pages().size() - 1));
        if (!c.alarmOn) {
            snoozeAt = 0;
            if (alarmRinging) dismissAlarm();
        } else if (!c.alarm.equals(prevAlarm)) {
            alarmDay = -1;                   // a new time may still fire today
            snoozeAt = 0;
        }
        invalidate();
    }

    public void shiftPage(int delta) {
        List<Integer> ids = pages();
        if (ids.isEmpty()) return;
        page = Math.floorMod(page + delta, ids.size());
        pageAt = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    public void run() {
        persistClock();
        cal.setTimeInMillis(now());
        tickTimers();
        tickAlarm();
        tickSound();
        boolean takeover = alarmRinging || timerDone;
        if (takeover) {
            saverOn = false;                 // an alarm always beats the screen saver
            lastActiveAt = SystemClock.elapsedRealtime();
        }
        if (cfg.saver && cfg.saverMin > 0) {
            if (!saverOn && SystemClock.elapsedRealtime() - lastActiveAt >= cfg.saverMin * 60_000L) {
                saverOn = true;
            }
        } else if (saverOn) {
            saverOn = false;
        }
        tickNight();
        if (cfg.weather) deviceWeather.tick();
        if (!takeover && !saverOn && cfg.rotate > 0
                && SystemClock.uptimeMillis() - pageAt >= cfg.rotate * 1000L) {
            shiftPage(1);
        }
        invalidate();
        long now = System.currentTimeMillis();
        handler.postDelayed(this, 1000L - (now % 1000L) + 8L);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (sensors == null) {
            sensors = (SensorManager) getContext().getSystemService(Context.SENSOR_SERVICE);
        }
        Sensor light = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (light != null) {
            sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
        }
        handler.post(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (sensors != null) sensors.unregisterListener(this);
        stopSound();
        handler.removeCallbacks(this);
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                wake();
                if (nightOn) {
                    wakeAt = SystemClock.elapsedRealtime() + 20_000L;
                    invalidate();
                }
                armed = true;
                downX = e.getX();
                downY = e.getY();
                downAt = SystemClock.uptimeMillis();
                return true;
            case MotionEvent.ACTION_UP:
                if (armed) {
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    long held = SystemClock.uptimeMillis() - downAt;
                    if (alarmRinging || timerDone) {
                        tapOverlay(e.getX(), e.getY());
                    } else if (held < 1200 && Math.abs(dx) > getHeight() * 0.10f
                            && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        shiftPage(dx < 0 ? 1 : -1);
                    } else if (held < 800 && Math.abs(dx) < getWidth() * 0.04f
                            && Math.abs(dy) < getHeight() * 0.05f) {
                        tapControls(e.getX(), e.getY());
                        tapMacros(e.getX(), e.getY());
                        tapTimers(e.getX(), e.getY());
                    }
                }
                armed = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                armed = false;
                return true;
            default:
                return true;
        }
    }

    // ------------------------------------------------------------- drawings

    @Override
    protected void onDraw(Canvas c) {
        final int w = getWidth();
        final int h = getHeight();
        if (w == 0 || h == 0) return;

        final float m = h * 0.030f;
        final float l = m, t = m, r = w - m, b = h - m;

        cal.setTimeInMillis(now());

        if (alarmRinging || timerDone) {
            drawFrame(c, w, h, l, t, r, b);
            drawBorderText(c, w, h, l, r, t);
            if (alarmRinging) drawAlarmOverlay(c, w, h, l, t, r, b);
            else drawTimerDoneOverlay(c, w, h, l, t, r, b);
            drawScanlines(c, w, h);
            return;
        }
        if (saverOn) {
            drawSaver(c, w, h);
            return;
        }
        drawFrame(c, w, h, l, t, r, b);
        drawBorderText(c, w, h, l, r, t);

        int id = pages().get(Math.floorMod(page, pages().size()));
        if (id >= USER_PAGE_BASE) {
            List<UserPage> user = userPages();
            int idx = id - USER_PAGE_BASE;
            if (idx < user.size()) {
                drawUserPage(c, w, h, l, t, r, b, user.get(idx));
            } else {
                drawClockPage(c, w, h, l, t, r, b);
            }
        } else if (id == PAGE_CLOCK) {
            drawClockPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_CALENDAR) {
            drawCalendarPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_WEATHER) {
            drawWeatherPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_MUSIC) {
            drawMusicPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_AGENTS) {
            drawAgentsPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_MACROS) {
            drawMacrosPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_TIMERS) {
            drawTimersPage(c, w, h, l, t, r, b);
        } else if (id == PAGE_HOST) {
            drawHostPage(c, w, h, l, t, r, b);
        } else {
            drawSystemPage(c, w, h, l, t, r, b);
        }

        drawStatus(c, w, h, l, r, b, id);
        drawVolumeOsd(c, w, h, l, t, r, b);
        drawAgentToast(c, w, h, l, t, r, b);
        drawScanlines(c, w, h);
    }

    private void drawFrame(Canvas c, int w, int h, float l, float t, float r, float b) {
        float bw = Math.max(2f, h * 0.0045f);
        frame.setStrokeWidth(bw);
        c.drawRect(l, t, r, b, frame);

        float cs = bw * 1.5f;
        for (float[] p : new float[][]{{l, t}, {r, t}, {l, b}, {r, b}}) {
            c.drawRect(p[0] - cs, p[1] - cs, p[0] + cs, p[1] + cs, cursor);
        }
    }

    private void drawBorderText(Canvas c, int w, int h, float l, float r, float t) {
        title.setTextSize(h * 0.050f);
        String ttl = " clock.tui ";
        float tw = title.measureText(ttl);
        float tx = l + w * 0.022f;
        c.drawRect(tx - h * 0.012f, t - title.getTextSize() * 0.62f,
                tx + tw + h * 0.012f, t + title.getTextSize() * 0.62f, cut);
        c.drawText(ttl, tx, t + title.getTextSize() * 0.33f, title);

        monoDim.setTextSize(h * 0.031f);
        String tty = cfg.h24
                ? "tty1  24h "
                : (cal.get(Calendar.AM_PM) == Calendar.PM ? "tty1  12h pm " : "tty1  12h am ");
        if (cfg.alarmOn) tty += "\u00B7 AL " + alarmText() + " ";
        float tyx = r - w * 0.020f - monoDim.measureText(tty);
        c.drawRect(tyx - h * 0.010f, t - monoDim.getTextSize() * 0.62f,
                tyx + monoDim.measureText(tty) + h * 0.010f,
                t + monoDim.getTextSize() * 0.62f, cut);
        c.drawText(tty, tyx, t + monoDim.getTextSize() * 0.34f, monoDim);
    }

    private void drawClockPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        int hh = cal.get(Calendar.HOUR_OF_DAY);
        int mi = cal.get(Calendar.MINUTE);
        int ss = cal.get(Calendar.SECOND);

        String time = cfg.h24
                ? String.format(Locale.US, "%02d:%02d", hh, mi)
                : String.format(Locale.US, "%2d:%02d", hh % 12 == 0 ? 12 : hh % 12, mi);
        boolean colonOn = !cfg.blink || (ss % 2 == 0);

        float clockTop = t + h * 0.095f;
        float clockBot = t + h * 0.700f;
        float ph = (clockBot - clockTop) / 7f;
        float pw = ph * 0.66f;
        float x = (w - 26f * pw) / 2f;

        for (int i = 0; i < time.length(); i++) {
            char ch = time.charAt(i);
            if (ch == ':') {
                if (colonOn) drawGlyph(c, COLON, 2, x, clockTop, pw, ph);
                x += 3f * pw;
            } else if (ch == ' ') {
                x += 6f * pw;
            } else {
                drawGlyph(c, DIGIT[ch - '0'], 5, x, clockTop, pw, ph);
                x += 6f * pw;
            }
        }

        if (cfg.date.equals("off")) return;
        monoBig.setTextSize(h * 0.058f);
        String dstr = dateFor(cfg.date);
        c.drawText(dstr, (w - monoBig.measureText(dstr)) / 2f, b - h * 0.140f, monoBig);
    }

    private void drawCalendarPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        Calendar mc = (Calendar) cal.clone();
        mc.set(Calendar.DAY_OF_MONTH, 1);

        String month = mc.getDisplayName(Calendar.MONTH, Calendar.LONG, Locale.getDefault())
                + " " + mc.get(Calendar.YEAR);
        monoBig.setTextSize(h * 0.062f);
        c.drawText(month.toUpperCase(Locale.getDefault()),
                (w - monoBig.measureText(month.toUpperCase(Locale.getDefault()))) / 2f,
                t + h * 0.145f, monoBig);

        int firstDow = mc.get(Calendar.DAY_OF_WEEK);       // 1 = Sunday
        int startCol = (firstDow + 5) % 7;                 // Monday-first
        int days = mc.getActualMaximum(Calendar.DAY_OF_MONTH);
        int today = cal.get(Calendar.DAY_OF_MONTH);

        final float gridTop = t + h * 0.205f;
        final float gridBot = b - h * 0.115f;
        final float cellW = (r - l) * 0.86f / 7f;
        final float cellH = (gridBot - gridTop) / 7f;
        final float x0 = (l + r) / 2f - cellW * 3.5f;
        final float y0 = gridTop;

        String[] dow = {"MO", "TU", "WE", "TH", "FR", "SA", "SU"};
        mono.setTextSize(h * 0.034f);
        for (int i = 0; i < 7; i++) {
            float x = x0 + i * cellW + (cellW - mono.measureText(dow[i])) / 2f;
            c.drawText(dow[i], x, y0 + cellH * 0.55f, monoDim);
        }

        monoBig.setTextSize(h * 0.052f);
        for (int d = 1; d <= days; d++) {
            int idx = startCol + d - 1;
            int col = idx % 7;
            int row = idx / 7;
            float cx = x0 + col * cellW;
            float cy = y0 + cellH * (row + 1);
            String num = String.valueOf(d);
            float tw = monoBig.measureText(num);
            float tx = cx + (cellW - tw) / 2f;

            if (d == today) {
                float pad = cellW * 0.14f;
                c.drawRect(cx + pad, cy + cellH * 0.10f,
                        cx + cellW - pad, cy + cellH * 0.94f, inverse);
                inverseText.setTextSize(monoBig.getTextSize());
                c.drawText(num, tx, cy + cellH * 0.72f, inverseText);
            } else {
                c.drawText(num, tx, cy + cellH * 0.72f, monoBig);
            }
        }
    }

    private void drawSystemPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        drawStatsPage(c, w, h, l, t, r, b, "SYSINFO", systemInfo());
    }

    private void drawStatsPage(Canvas c, int w, int h, float l, float t, float r, float b,
                               String heading, String[] lines) {
        monoBig.setTextSize(h * 0.060f);
        c.drawText(heading, l + w * 0.045f, t + h * 0.150f, monoBig);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + w * 0.045f, t + h * 0.185f,
                r - w * 0.045f, t + h * 0.185f, rule);

        float size = h * 0.042f;
        mono.setTextSize(size);
        monoDim.setTextSize(size);
        float charW = mono.measureText("M");
        float x1 = l + w * 0.045f;
        float x2 = x1 + charW * 10f;
        float y = t + h * 0.255f;
        float lineH = h * 0.075f;

        for (String line : lines) {
            int sep = line.indexOf('|');
            String label = line.substring(0, sep);
            String value = line.substring(sep + 1);
            c.drawText(label, x1, y, monoDim);
            c.drawText(value, x2, y, mono);
            y += lineH;
        }
    }

    /** Page: laptop/desktop stats pushed by host-agent/hoststats.py over adb. */
    private void drawHostPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        HostData d = hostData();
        if (d == null) {
            monoBig.setTextSize(h * 0.060f);
            c.drawText("HOST", l + w * 0.045f, t + h * 0.150f, monoBig);
            mono.setTextSize(h * 0.042f);
            c.drawText("no host data", l + w * 0.045f, t + h * 0.290f, monoDim);
            mono.setTextSize(h * 0.032f);
            c.drawText("run host-agent/hoststats.py on the computer",
                    l + w * 0.045f, t + h * 0.345f, monoDim);
            return;
        }

        monoBig.setTextSize(h * 0.060f);
        c.drawText(d.heading, l + w * 0.045f, t + h * 0.150f, monoBig);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + w * 0.045f, t + h * 0.190f,
                r - w * 0.045f, t + h * 0.190f, rule);

        float pad = w * 0.045f;
        float gap = w * 0.030f;
        float gw = (r - l - 2 * pad - gap) / 2f;
        float gh = h * 0.200f;
        float gy = t + h * 0.215f;
        float gy2 = gy + gh + h * 0.026f;
        drawGraph(c, l + pad, gy, gw, gh, d.cpu, "CPU", d.cpuText);
        drawGraph(c, l + pad + gw + gap, gy, gw, gh, d.mem, "MEM",
                String.format(Locale.US, "%.0f%%", d.memPct));
        drawGraph(c, l + pad, gy2, gw, gh, d.gpuNv, "GPU NV", d.gpuNvText);
        drawGraph(c, l + pad + gw + gap, gy2, gw, gh, d.gpuAmd, "GPU AMD", d.gpuAmdText);

        float fs = h * 0.034f;
        mono.setTextSize(fs);
        monoDim.setTextSize(fs);
        float labelW = mono.measureText("BATTERY  ");
        float c1 = l + pad;
        float c2 = l + w * 0.520f;
        float iy = t + h * 0.700f;
        float step = h * 0.080f;
        infoRow(c, c1, iy, labelW, "LOAD", d.load);
        infoRow(c, c2, iy, labelW, "TEMP", d.temp);
        infoRow(c, c1, iy + step, labelW, "MEMORY", d.memText);
        infoRow(c, c2, iy + step, labelW, "BATTERY", d.batt);
        infoRow(c, c1, iy + 2 * step, labelW, "DISK", d.disk);
        infoRow(c, c2, iy + 2 * step, labelW, "NETWORK", d.net);
    }

    private void infoRow(Canvas c, float x, float y, float labelW, String label, String value) {
        c.drawText(label, x, y, monoDim);
        c.drawText(value, x + labelW, y, mono);
    }

    /** Filled area chart on a fixed 0..100 scale. */
    private void drawGraph(Canvas c, float x, float y, float gw, float gh,
                           float[] data, String label, String value) {
        graphBox.setStrokeWidth(Math.max(1.5f, gh * 0.008f));
        c.drawRect(x, y, x + gw, y + gh, graphBox);

        for (int i = 1; i < 4; i++) {
            float gy = y + gh * i / 4f;
            c.drawLine(x + 1f, gy, x + gw - 1f, gy, graphGrid);
        }

        if (data != null && data.length >= 2) {
            float step = gw / (data.length - 1);
            graphPath.reset();
            graphPath.moveTo(x, valueY(y, gh, data[0]));
            for (int i = 1; i < data.length; i++) {
                graphPath.lineTo(x + i * step, valueY(y, gh, data[i]));
            }
            graphArea.reset();
            graphArea.addPath(graphPath);
            graphArea.lineTo(x + gw, y + gh);
            graphArea.lineTo(x, y + gh);
            graphArea.close();
            c.drawPath(graphArea, graphFill);
            graphLine.setStrokeWidth(Math.max(2f, gh * 0.012f));
            c.drawPath(graphPath, graphLine);
        } else {
            monoDim.setTextSize(gh * 0.10f);
            String wait = "n/a".equals(value) ? "not available" : "collecting\u2026";
            c.drawText(wait, x + (gw - monoDim.measureText(wait)) / 2f,
                    y + gh * 0.62f, monoDim);
        }

        monoDim.setTextSize(gh * 0.125f);
        c.drawText(label, x + 10f, y + gh * 0.18f, monoDim);
        monoBig.setTextSize(gh * 0.155f);
        c.drawText(value, x + gw - 12f - monoBig.measureText(value),
                y + gh * 0.17f, monoBig);
    }

    private static float valueY(float top, float height, float pct) {
        float v = Math.max(0f, Math.min(100f, pct));
        return top + height - height * v / 100f;
    }

    // ------------------------------------------------------------ host stats

    private static final class HostData {
        final String heading, cpuText, memText, gpuNvText, gpuAmdText;
        final String load, temp, disk, batt, net, up;
        final float[] cpu, mem, gpuNv, gpuAmd;
        final float memPct;

        HostData(String heading, String cpuText, String memText,
                 String gpuNvText, String gpuAmdText,
                 String load, String temp, String disk, String batt, String net, String up,
                 float[] cpu, float[] mem, float[] gpuNv, float[] gpuAmd) {
            this.heading = heading;
            this.cpuText = cpuText;
            this.memText = memText;
            this.gpuNvText = gpuNvText;
            this.gpuAmdText = gpuAmdText;
            this.load = load;
            this.temp = temp;
            this.disk = disk;
            this.batt = batt;
            this.net = net;
            this.up = up;
            this.cpu = cpu;
            this.mem = mem;
            this.gpuNv = gpuNv;
            this.gpuAmd = gpuAmd;
            this.memPct = mem.length > 0 ? mem[mem.length - 1] : memPercentOf(memText);
        }
    }

    private HostData hostCache;
    private long hostCacheAt;

    private HostData hostData() {
        long since = SystemClock.elapsedRealtime();
        if (hostCache != null && since - hostCacheAt < 1000) return hostCache;
        hostCacheAt = since;
        hostCache = readHostData();
        return hostCache;
    }

    private JSONObject jsonCache;
    private long jsonCacheAt;

    private JSONObject hostJson() {
        long since = SystemClock.elapsedRealtime();
        if (jsonCache != null && since - jsonCacheAt < 1000) return jsonCache;
        jsonCacheAt = since;
        jsonCache = null;
        try {
            File dir = getContext().getExternalFilesDir(null);
            if (dir == null) return null;
            File f = new File(dir, "host.json");
            if (!f.exists()) return null;
            jsonCache = new JSONObject(new String(readAll(f), StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
        return jsonCache;
    }

    private HostData readHostData() {
        try {
            JSONObject o = hostJson();
            if (o == null) return null;
            long age = now() - o.optLong("ts", 0L);
            String heading = age > 30_000L
                    ? "HOST  \u00B7  STALE (" + ageShort(age) + ")"
                    : "HOST  \u00B7  updated " + ageText(age);

            JSONObject hist = o.optJSONObject("hist");
            float[] cpu = floats(hist == null ? null : hist.optJSONArray("cpu"));
            float[] mem = floats(hist == null ? null : hist.optJSONArray("mem"));
            float[] gpuNv = floats(hist == null ? null : hist.optJSONArray("gpu_nv"));
            float[] gpuAmd = floats(hist == null ? null : hist.optJSONArray("gpu_amd"));

            return new HostData(heading,
                    o.optString("cpu", ""),
                    o.optString("mem", ""),
                    o.optString("gpu_nv", ""),
                    o.optString("gpu_amd", ""),
                    o.optString("load", ""),
                    o.optString("temp", ""),
                    o.optString("disk", ""),
                    o.optString("batt", ""),
                    o.optString("net", ""),
                    o.optString("up", ""),
                    cpu, mem, gpuNv, gpuAmd);
        } catch (Exception e) {
            return null;
        }
    }

    /** Fallback when no history is sent: "9.4 / 14.9 GB" -> 63.1 */
    private static float memPercentOf(String memText) {
        try {
            String[] parts = memText.replace("GB", "").split("/");
            float used = Float.parseFloat(parts[0].trim());
            float total = Float.parseFloat(parts[1].trim());
            return total > 0 ? 100f * used / total : 0f;
        } catch (Exception e) {
            return 0f;
        }
    }

    private static float[] floats(JSONArray a) {
        if (a == null) return new float[0];
        float[] out = new float[a.length()];
        for (int i = 0; i < out.length; i++) out[i] = (float) a.optDouble(i, 0);
        return out;
    }

    private static String ageText(long ms) {
        return ageShort(ms) + " ago";
    }

    private static String ageShort(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s < 60) return s + "s";
        return (s / 60) + "m " + (s % 60) + "s";
    }

    // --------------------------------------------------------------- macros

    private final RectF[] macroRects = {new RectF(), new RectF(), new RectF(), new RectF(),
            new RectF(), new RectF(), new RectF(), new RectF()};
    private int hitMacro = -1;
    private long hitMacroAt;

    private int macroCount() {
        JSONObject root = hostJson();
        JSONArray arr = root == null ? null : root.optJSONArray("macros");
        return arr == null ? 0 : arr.length();
    }

    private void layoutMacros(int w, int h, float l, float t, float r, float b, int n) {
        int rows = Math.max(1, (n + 1) / 2);
        float pad = w * 0.045f;
        float gap = w * 0.020f;
        float top = t + h * 0.245f;
        float bot = b - h * 0.090f;
        float cellW = (r - pad - (l + pad) - gap) / 2f;
        float vgap = h * 0.022f;
        float cellH = Math.min(h * 0.130f, (bot - top - (rows - 1) * vgap) / rows);
        for (int i = 0; i < macroRects.length; i++) {
            int col = i % 2, row = i / 2;
            float x = l + pad + col * (cellW + gap);
            float y = top + row * (cellH + vgap);
            macroRects[i].set(x, y, x + cellW, y + cellH);
        }
    }

    /** Page: buttons that run commands defined on the PC (macros.json). */
    private void drawMacrosPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        JSONObject root = hostJson();
        JSONArray arr = root == null ? null : root.optJSONArray("macros");
        int n = arr == null ? 0 : arr.length();
        float pad = w * 0.045f;

        monoBig.setTextSize(h * 0.060f);
        c.drawText("MACROS", l + pad, t + h * 0.150f, monoBig);

        monoDim.setTextSize(h * 0.030f);
        String count = n + (n == 1 ? " BUTTON" : " BUTTONS");
        c.drawText(count, r - pad - monoDim.measureText(count), t + h * 0.150f, monoDim);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + pad, t + h * 0.185f, r - pad, t + h * 0.185f, rule);

        if (n == 0) {
            mono.setTextSize(h * 0.042f);
            c.drawText("no macros defined", l + pad, t + h * 0.300f, monoDim);
            mono.setTextSize(h * 0.032f);
            c.drawText("add ~/.config/clock-tui/macros.json on the computer",
                    l + pad, t + h * 0.355f, monoDim);
            return;
        }

        layoutMacros(w, h, l, t, r, b, n);
        long since = SystemClock.elapsedRealtime() - hitMacroAt;
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        mono.setTextSize(h * 0.042f);

        for (int i = 0; i < n; i++) {
            JSONObject m = arr.optJSONObject(i);
            String label = m == null ? "?" : m.optString("label", "?");
            RectF rc = macroRects[i];
            boolean lit = i == hitMacro && since < 300;
            if (lit) {
                c.drawRect(rc, inverse);
                inverseText.setTextSize(mono.getTextSize());
                String txt = fit(label, inverseText, rc.width() - h * 0.06f);
                c.drawText(txt, rc.centerX() - inverseText.measureText(txt) / 2f,
                        rc.centerY() + h * 0.014f, inverseText);
            } else {
                c.drawRect(rc, graphBox);
                String txt = fit(label, mono, rc.width() - h * 0.06f);
                c.drawText(txt, rc.centerX() - mono.measureText(txt) / 2f,
                        rc.centerY() + h * 0.014f, mono);
            }
        }

        monoDim.setTextSize(h * 0.028f);
        String hint = "tap to run on the computer";
        c.drawText(hint, (w - monoDim.measureText(hint)) / 2f, b - h * 0.085f, monoDim);
    }

    /** Tap on a macro button -> tell the agent which id to run. */
    private void tapMacros(float x, float y) {
        int id = pages().get(Math.floorMod(page, pages().size()));
        if (id != PAGE_MACROS) return;
        int w = getWidth(), h = getHeight();
        float m = h * 0.030f;
        JSONObject root = hostJson();
        JSONArray arr = root == null ? null : root.optJSONArray("macros");
        if (arr == null) return;
        int n = arr.length();
        layoutMacros(w, h, m, m, w - m, h - m, n);
        for (int i = 0; i < n && i < macroRects.length; i++) {
            if (!macroRects[i].contains(x, y)) continue;
            JSONObject mo = arr.optJSONObject(i);
            String mid = mo == null ? "" : mo.optString("id", "");
            if (mid.isEmpty()) return;
            hitMacro = i;
            hitMacroAt = SystemClock.elapsedRealtime();
            sendCommand("macro " + mid);
            invalidate();
            return;
        }
    }

    // -------------------------------------------------------------- timers

    private static final class Timer {
        final long end;                  // elapsedRealtime deadline
        final int minutes;

        Timer(long end, int minutes) {
            this.end = end;
            this.minutes = minutes;
        }
    }

    private long timerLeft(Timer t) {
        return Math.max(0L, t.end - SystemClock.elapsedRealtime());
    }

    private static String fmtLeft(long ms) {
        long s = (ms + 999L) / 1000L;
        long hh = s / 3600L, mm = (s % 3600L) / 60L, ss = s % 60L;
        return hh > 0
                ? String.format(Locale.US, "%d:%02d:%02d", hh, mm, ss)
                : String.format(Locale.US, "%02d:%02d", mm, ss);
    }

    private Timer nearestTimer() {
        Timer best = null;
        for (Timer t : timers) {
            if (best == null || t.end < best.end) best = t;
        }
        return best;
    }

    private void addTimer(int minutes) {
        if (timers.size() >= MAX_TIMERS) return;
        timers.add(new Timer(SystemClock.elapsedRealtime() + minutes * 60_000L, minutes));
        timers.sort((a, b) -> Long.compare(a.end, b.end));
        invalidate();
    }

    private void tickTimers() {
        long e = SystemClock.elapsedRealtime();
        boolean expired = false;
        for (java.util.Iterator<Timer> it = timers.iterator(); it.hasNext(); ) {
            Timer t = it.next();
            if (e < t.end) continue;
            it.remove();
            if (!timerDone) {
                timerDone = true;
                timerDoneMin = t.minutes;
                timerDoneAt = e;
                expired = true;
            }
        }
        if (expired) {
            lastBeepAt = 0L;
            wake();
            ensureTone();
            Log.d("clock.tui", "timer done: " + timerDoneMin + " min");
            invalidate();
        }
    }

    private void dismissTimer() {
        timerDone = false;
        stopSound();
        lastActiveAt = SystemClock.elapsedRealtime();
        invalidate();
    }

    private void moreTimer() {
        timerDone = false;
        stopSound();
        addTimer(5);
        lastActiveAt = SystemClock.elapsedRealtime();
        invalidate();
    }

    /** Test hook: show the timer-finished takeover for N minutes. */
    public void forceTimerDone(int minutes) {
        timerDone = true;
        timerDoneMin = Math.max(1, Math.min(240, minutes));
        timerDoneAt = SystemClock.elapsedRealtime();
        lastBeepAt = 0L;
        wake();
        ensureTone();
        invalidate();
    }

    private void tickAlarm() {
        long e = SystemClock.elapsedRealtime();
        if (!cfg.alarmOn) {
            snoozeAt = 0L;
            return;
        }
        if (snoozeAt > 0L) {
            if (e >= snoozeAt) {
                snoozeAt = 0L;
                startAlarm();
            }
            return;
        }
        if (alarmRinging) return;
        int hh = cal.get(Calendar.HOUR_OF_DAY);
        int mm = cal.get(Calendar.MINUTE);
        String hm = String.format(Locale.US, "%02d:%02d", hh, mm);
        int day = cal.get(Calendar.YEAR) * 400 + cal.get(Calendar.DAY_OF_YEAR);
        if (hm.equals(cfg.alarm) && day != alarmDay) startAlarm();
    }

    private void startAlarm() {
        alarmRinging = true;
        alarmStartedAt = SystemClock.elapsedRealtime();
        alarmDay = cal.get(Calendar.YEAR) * 400 + cal.get(Calendar.DAY_OF_YEAR);
        lastBeepAt = 0L;
        saverOn = false;
        wake();
        ensureTone();
        Log.d("clock.tui", "alarm ringing");
        invalidate();
    }

    private void dismissAlarm() {
        alarmRinging = false;
        snoozeAt = 0L;
        stopSound();
        lastActiveAt = SystemClock.elapsedRealtime();
        invalidate();
    }

    private void snoozeAlarm() {
        alarmRinging = false;
        snoozeAt = SystemClock.elapsedRealtime() + 9 * 60_000L;
        alarmDay = cal.get(Calendar.YEAR) * 400 + cal.get(Calendar.DAY_OF_YEAR);
        stopSound();
        lastActiveAt = SystemClock.elapsedRealtime();
        Log.d("clock.tui", "alarm snoozed 9 min");
        invalidate();
    }

    /** Test hook: ring the alarm now. */
    public void forceAlarm() {
        cal.setTimeInMillis(now());
        startAlarm();
    }

    private void ensureTone() {
        if (tone != null) return;
        try {
            allowThroughDnd();           // first: it may re-apply the stream volume
            AudioManager am = (AudioManager) getContext()
                    .getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                if (prevAlarmVol < 0) {
                    prevAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
                }
                am.setStreamVolume(AudioManager.STREAM_ALARM,
                        am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            }
            tone = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
        } catch (Exception e) {
            Log.w("clock.tui", "alarm tone unavailable: " + e);
            tone = null;
        }
    }

    private void beep() {
        if (tone == null) return;
        try {
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 900);
        } catch (Exception ignored) {
        }
    }

    private void stopSound() {
        if (tone != null) {
            try {
                tone.stopTone();
                tone.release();
            } catch (Exception ignored) {
            }
            tone = null;
        }
        restoreDnd();
        if (prevAlarmVol >= 0) {
            try {
                AudioManager am = (AudioManager) getContext()
                        .getSystemService(Context.AUDIO_SERVICE);
                if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, prevAlarmVol, 0);
            } catch (Exception ignored) {
            }
            prevAlarmVol = -1;
        }
    }

    /**
     * The Show may sit in total-silence DND, which mutes even the alarm stream.
     * Switch the interruption filter to alarms-only while we ring, and put the
     * previous filter back afterwards. Needs ACCESS_NOTIFICATION_POLICY, granted
     * once with `adb shell cmd notification allow_dnd tui.clock`.
     */
    private void allowThroughDnd() {
        try {
            NotificationManager nm = (NotificationManager) getContext()
                    .getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.isNotificationPolicyAccessGranted()) {
                Log.w("clock.tui", "no DND access: alarm may be silent");
                return;
            }
            int cur = nm.getCurrentInterruptionFilter();
            if (cur == NotificationManager.INTERRUPTION_FILTER_ALARMS
                    || cur == NotificationManager.INTERRUPTION_FILTER_ALL) return;
            prevFilter = cur;
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS);
            Log.d("clock.tui", "DND lifted for alarm (was " + cur + ")");
        } catch (Exception e) {
            Log.w("clock.tui", "could not lift DND: " + e);
            prevFilter = -1;
        }
    }

    private void restoreDnd() {
        if (prevFilter < 0) return;
        try {
            NotificationManager nm = (NotificationManager) getContext()
                    .getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.isNotificationPolicyAccessGranted()) {
                nm.setInterruptionFilter(prevFilter);
                Log.d("clock.tui", "DND restored to " + prevFilter);
            }
        } catch (Exception e) {
            Log.w("clock.tui", "could not restore DND: " + e);
        }
        prevFilter = -1;
    }

    /** Repeat the chime while a timer is finished or an alarm is ringing. */
    private void tickSound() {
        long e = SystemClock.elapsedRealtime();
        if (alarmRinging) {
            if (e - alarmStartedAt >= 10 * 60_000L) {   // don't ring all day
                stopSound();
                return;
            }
            if (e - lastBeepAt >= 2000L) {
                beep();
                lastBeepAt = e;
            }
            return;
        }
        if (timerDone && e - timerDoneAt < 5 * 60_000L) {
            long since = e - timerDoneAt;
            long gap = since < 5000L ? 1400L : 15000L;
            if (e - lastBeepAt >= gap) {
                beep();
                lastBeepAt = e;
            }
            return;
        }
        if (tone != null) stopSound();            // dismissed or quiet now
    }

    private void layoutTimers(int w, int h, float l, float t, float r, float b) {
        float pad = w * 0.045f;
        float gap = w * 0.025f;
        float split = l + pad + (r - l - pad * 2f) * 0.52f;
        float top = t + h * 0.255f;
        float rowH = h * 0.105f;
        float vgap = h * 0.022f;
        float cellW = (split - l - pad - gap) / 2f;
        for (int i = 0; i < TIMER_PRESETS.length; i++) {
            int col = i % 2, row = i / 2;
            float x = l + pad + col * (cellW + gap);
            float y = top + row * (rowH + vgap);
            timerPresetRects[i].set(x, y, x + cellW, y + rowH);
        }
        float rx = split + gap;
        for (int i = 0; i < timerRowRects.length; i++) {
            float y = top + i * (h * 0.128f);
            timerRowRects[i].set(rx, y, r - pad, y + h * 0.110f);
        }
    }

    /** Page: tap a preset to start a countdown; tap a running one to cancel. */
    private void drawTimersPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        float pad = w * 0.045f;
        float gap = w * 0.025f;
        float split = l + pad + (r - l - pad * 2f) * 0.52f;

        monoBig.setTextSize(h * 0.060f);
        c.drawText("TIMERS", l + pad, t + h * 0.150f, monoBig);

        monoDim.setTextSize(h * 0.030f);
        String state = timers.isEmpty() ? "READY"
                : timers.size() + (timers.size() == 1 ? " RUNNING" : " RUNNING");
        c.drawText(state, r - pad - monoDim.measureText(state), t + h * 0.150f, monoDim);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + pad, t + h * 0.185f, r - pad, t + h * 0.185f, rule);

        monoDim.setTextSize(h * 0.028f);
        c.drawText("START", l + pad, t + h * 0.232f, monoDim);
        c.drawText("RUNNING", split + gap, t + h * 0.232f, monoDim);

        layoutTimers(w, h, l, t, r, b);
        long since = SystemClock.elapsedRealtime() - hitPresetAt;
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        mono.setTextSize(h * 0.042f);
        for (int i = 0; i < TIMER_PRESETS.length; i++) {
            RectF rc = timerPresetRects[i];
            String label = TIMER_PRESETS[i] + " MIN";
            boolean lit = i == hitPreset && since < 300;
            if (lit) {
                c.drawRect(rc, inverse);
                inverseText.setTextSize(mono.getTextSize());
                c.drawText(label, rc.centerX() - inverseText.measureText(label) / 2f,
                        rc.centerY() + h * 0.014f, inverseText);
            } else {
                c.drawRect(rc, graphBox);
                c.drawText(label, rc.centerX() - mono.measureText(label) / 2f,
                        rc.centerY() + h * 0.014f, mono);
            }
        }

        if (timers.isEmpty()) {
            monoDim.setTextSize(h * 0.034f);
            c.drawText("no timers running", split + gap, t + h * 0.310f, monoDim);
            monoDim.setTextSize(h * 0.028f);
            c.drawText("tap a preset on the left", split + gap, t + h * 0.360f, monoDim);
        } else {
            for (int i = 0; i < timers.size() && i < timerRowRects.length; i++) {
                Timer tm = timers.get(i);
                RectF rc = timerRowRects[i];
                c.drawRect(rc, graphBox);
                monoBright.setTextSize(h * 0.058f);
                String left = fmtLeft(timerLeft(tm));
                c.drawText(left, rc.left + h * 0.025f, rc.centerY() + h * 0.021f, monoBright);
                monoDim.setTextSize(h * 0.028f);
                String lbl = tm.minutes + " MIN";
                c.drawText(lbl, rc.right - h * 0.020f - monoDim.measureText(lbl),
                        rc.centerY() + h * 0.010f, monoDim);
            }
        }

        monoDim.setTextSize(h * 0.028f);
        String hint = "tap a preset to start \u00B7 tap a running timer to cancel";
        c.drawText(hint, (w - monoDim.measureText(hint)) / 2f, b - h * 0.085f, monoDim);
    }

    private void tapTimers(float x, float y) {
        int id = pages().get(Math.floorMod(page, pages().size()));
        if (id != PAGE_TIMERS) return;
        int w = getWidth(), h = getHeight();
        float m = h * 0.030f;
        layoutTimers(w, h, m, m, w - m, h - m);
        for (int i = 0; i < TIMER_PRESETS.length; i++) {
            if (!timerPresetRects[i].contains(x, y)) continue;
            hitPreset = i;
            hitPresetAt = SystemClock.elapsedRealtime();
            addTimer(TIMER_PRESETS[i]);
            return;
        }
        for (int i = 0; i < timers.size() && i < timerRowRects.length; i++) {
            if (!timerRowRects[i].contains(x, y)) continue;
            timers.remove(i);
            invalidate();
            return;
        }
    }

    private void layoutOverlayButtons(int w, int h, float b) {
        float bw = w * 0.24f, bh = h * 0.13f, gap = w * 0.03f;
        float x = (w - bw * 2f - gap) / 2f;
        float y = b - h * 0.20f;
        overlayBtns[0].set(x, y, x + bw, y + bh);
        overlayBtns[1].set(x + bw + gap, y, x + bw * 2f + gap, y + bh);
    }

    private void drawOverlayButton(Canvas c, int idx, String label, int h) {
        RectF rc = overlayBtns[idx];
        boolean lit = idx == hitOverlay
                && SystemClock.elapsedRealtime() - hitOverlayAt < 300;
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        if (lit) {
            c.drawRect(rc, inverse);
            inverseText.setTextSize(h * 0.045f);
            c.drawText(label, rc.centerX() - inverseText.measureText(label) / 2f,
                    rc.centerY() + h * 0.016f, inverseText);
        } else {
            c.drawRect(rc, graphBox);
            mono.setTextSize(h * 0.045f);
            c.drawText(label, rc.centerX() - mono.measureText(label) / 2f,
                    rc.centerY() + h * 0.016f, mono);
        }
    }

    private void drawAlarmOverlay(Canvas c, int w, int h, float l, float t, float r, float b) {
        monoBig.setTextSize(h * 0.070f);
        String head = "*** ALARM ***";
        c.drawText(head, (w - monoBig.measureText(head)) / 2f, t + h * 0.145f, monoBig);

        monoBright.setTextSize(h * 0.26f);
        String time = clockText();
        c.drawText(time, (w - monoBright.measureText(time)) / 2f, t + h * 0.500f, monoBright);

        monoDim.setTextSize(h * 0.042f);
        String date = dateFor(cfg.date.equals("off") ? "long" : cfg.date);
        c.drawText(date, (w - monoDim.measureText(date)) / 2f, t + h * 0.600f, monoDim);

        layoutOverlayButtons(w, h, b);
        drawOverlayButton(c, 0, "SNOOZE 9 MIN", h);
        drawOverlayButton(c, 1, "STOP", h);
    }

    private void drawTimerDoneOverlay(Canvas c, int w, int h, float l, float t, float r, float b) {
        monoBig.setTextSize(h * 0.070f);
        String head = "*** TIMER DONE ***";
        c.drawText(head, (w - monoBig.measureText(head)) / 2f, t + h * 0.145f, monoBig);

        monoBright.setTextSize(h * 0.21f);
        String big = timerDoneMin + " MIN";
        c.drawText(big, (w - monoBright.measureText(big)) / 2f, t + h * 0.480f, monoBright);

        monoDim.setTextSize(h * 0.042f);
        String time = clockText();
        c.drawText(time, (w - monoDim.measureText(time)) / 2f, t + h * 0.585f, monoDim);

        layoutOverlayButtons(w, h, b);
        drawOverlayButton(c, 0, "+5 MIN", h);
        drawOverlayButton(c, 1, "STOP", h);
    }

    private void tapOverlay(float x, float y) {
        int w = getWidth(), h = getHeight();
        layoutOverlayButtons(w, h, h - h * 0.030f);
        for (int i = 0; i < overlayBtns.length; i++) {
            if (!overlayBtns[i].contains(x, y)) continue;
            hitOverlay = i;
            hitOverlayAt = SystemClock.elapsedRealtime();
            if (alarmRinging) {
                if (i == 0) snoozeAlarm();
                else dismissAlarm();
            } else {
                if (i == 0) moreTimer();
                else dismissTimer();
            }
            return;
        }
    }

    private String clockText() {
        int hh = cal.get(Calendar.HOUR_OF_DAY);
        int mm = cal.get(Calendar.MINUTE);
        if (cfg.h24) return String.format(Locale.US, "%02d:%02d", hh, mm);
        int h12 = hh % 12;
        if (h12 == 0) h12 = 12;
        return String.format(Locale.US, "%d:%02d %s", h12, mm,
                cal.get(Calendar.AM_PM) == Calendar.PM ? "PM" : "AM");
    }

    /** Alarm time in the clock's current 12/24-hour style, for the border. */
    private String alarmText() {
        if (cfg.h24) return cfg.alarm;
        int hh = Integer.parseInt(cfg.alarm.substring(0, 2));
        int mm = Integer.parseInt(cfg.alarm.substring(3, 5));
        int h12 = hh % 12;
        if (h12 == 0) h12 = 12;
        return String.format(Locale.US, "%d:%02d%s", h12, mm, hh < 12 ? "am" : "pm");
    }

    /** Page: AI coding sessions running on the PC, pushed by the agent. */
    private void drawAgentsPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        JSONObject root = hostJson();
        JSONArray arr = root == null ? null : root.optJSONArray("agents");
        int n = arr == null ? 0 : arr.length();
        float pad = w * 0.045f;

        monoBig.setTextSize(h * 0.060f);
        c.drawText("ACTIVE AGENTS", l + pad, t + h * 0.150f, monoBig);

        monoDim.setTextSize(h * 0.030f);
        String count = n == 0 ? "IDLE" : (n == 1 ? "1 RUNNING" : n + " RUNNING");
        c.drawText(count, r - pad - monoDim.measureText(count), t + h * 0.150f, monoDim);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + pad, t + h * 0.185f, r - pad, t + h * 0.185f, rule);

        if (n == 0) {
            mono.setTextSize(h * 0.042f);
            c.drawText("no agents running", l + pad, t + h * 0.290f, monoDim);
            mono.setTextSize(h * 0.032f);
            c.drawText("start opencode / claude / codex on the computer",
                    l + pad, t + h * 0.345f, monoDim);
            return;
        }

        float x = l + pad;
        float dirX = x + w * 0.200f;
        float upRight = r - pad - w * 0.135f;
        float cpuRight = r - pad;

        monoDim.setTextSize(h * 0.026f);
        c.drawText("AGENT", x, t + h * 0.238f, monoDim);
        c.drawText("PROJECT", dirX, t + h * 0.238f, monoDim);
        String hup = "UPTIME";
        c.drawText(hup, upRight - monoDim.measureText(hup), t + h * 0.238f, monoDim);
        String hstate = "STATE";
        c.drawText(hstate, cpuRight - monoDim.measureText(hstate), t + h * 0.238f, monoDim);

        float fs = h * 0.038f;
        mono.setTextSize(fs);
        monoDim.setTextSize(fs);
        float y = t + h * 0.305f;
        float lineH = h * 0.078f;

        for (int i = 0; i < n && i < 8; i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "?").toUpperCase(Locale.getDefault());
            if (name.length() > 9) name = name.substring(0, 9);
            String dir = a.optString("dir", "");
            String up = a.optString("up", "");
            float cpu = (float) a.optDouble("cpu", -1);
            String state = a.optString("state", "idle");
            int doneS = a.optInt("done_s", -1);

            c.drawText(name, x, y, mono);
            c.drawText(fit(dir, monoDim, upRight - dirX - w * 0.02f), dirX, y, monoDim);
            c.drawText(up, upRight - mono.measureText(up), y, monoDim);

            String status;
            Paint statusPaint;
            if (state.equals("busy")) {
                status = "BUSY " + (cpu < 0 ? "--" : String.format(Locale.US, "%.1f%%", cpu));
                statusPaint = mono;
            } else if (state.equals("done") && doneS >= 0) {
                status = "DONE " + shortAge(doneS);
                statusPaint = mono;
            } else {
                status = "IDLE";
                statusPaint = monoDim;
            }
            c.drawText(status, cpuRight - mono.measureText(status), y, statusPaint);
            y += lineH;
        }

        JSONObject ev = root.optJSONObject("agent_event");
        if (ev != null) {
            long age = eventAge(root, ev);
            if (age <= 3600) {
                monoDim.setTextSize(h * 0.030f);
                float fy = t + h * 0.845f;
                String what = ev.optString("kind", "done").equals("exit") ? "FINISHED" : "DONE";
                String label = "LAST " + what;
                c.drawText(label, x, fy, monoDim);
                String who = ev.optString("name", "").toUpperCase(Locale.getDefault());
                c.drawText(who, x + monoDim.measureText(label + "  "), fy, mono);
                String ago = shortAge((int) age) + " AGO";
                c.drawText(ago, r - pad - monoDim.measureText(ago), fy, monoDim);
            }
        }

        if (n > 8) {
            monoDim.setTextSize(h * 0.028f);
            c.drawText("+" + (n - 8) + " more", x, y, monoDim);
        }
    }

    /** Page: now playing from MPRIS (Spotify on the PC), pushed by the agent. */
    private void drawMusicPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        JSONObject root = hostJson();
        JSONObject now = root == null ? null : root.optJSONObject("now");
        String track = now == null ? "" : now.optString("title", "");
        boolean playing = now != null && now.optBoolean("playing", false);

        monoBig.setTextSize(h * 0.060f);
        String head = "NOW PLAYING";
        if (now != null && !playing) head += "  ·  PAUSED";
        c.drawText(head, l + w * 0.045f, t + h * 0.150f, monoBig);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + w * 0.045f, t + h * 0.190f,
                r - w * 0.045f, t + h * 0.190f, rule);

        float pad = w * 0.045f;

        if (track.isEmpty()) {
            mono.setTextSize(h * 0.042f);
            c.drawText("nothing playing", l + pad, t + h * 0.300f, monoDim);
            mono.setTextSize(h * 0.032f);
            c.drawText("start Spotify on the computer", l + pad, t + h * 0.355f, monoDim);
            drawControls(c, w, h, l, t, r, b, playing);
            return;
        }

        Bitmap art = albumArt();
        float artSize = h * 0.42f;
        float artX = l + pad;
        float artY = t + h * 0.235f;
        if (art != null) {
            c.drawBitmap(art, null, new RectF(artX, artY, artX + artSize, artY + artSize), artPaint);
        }

        float tx = art != null ? artX + artSize + w * 0.030f : l + pad;
        float maxW = r - pad - tx;

        monoBig.setTextSize(h * 0.056f);
        c.drawText(fit(track, monoBig, maxW), tx, t + h * 0.300f, monoBig);

        mono.setTextSize(h * 0.040f);
        c.drawText(fit(now.optString("artist", ""), mono, maxW), tx, t + h * 0.372f, mono);

        monoDim.setTextSize(h * 0.034f);
        c.drawText(fit(now.optString("album", ""), monoDim, maxW), tx, t + h * 0.428f, monoDim);

        float dur = (float) now.optDouble("dur", 0);
        float pos = (float) now.optDouble("pos", 0);
        long ts = now.optLong("ts", 0L);
        if (ts != nowSeenTs) {
            nowSeenTs = ts;
            nowSeenAt = SystemClock.elapsedRealtime();
        }
        if (playing) {
            pos += (SystemClock.elapsedRealtime() - nowSeenAt) / 1000f;
        }
        if (dur > 0) pos = Math.max(0f, Math.min(pos, dur));

        float barY = t + h * 0.482f;
        float barH = h * 0.020f;
        float barX2 = r - pad;
        c.drawRect(tx, barY, barX2, barY + barH, graphBox);
        float frac = dur > 0 ? Math.max(0f, Math.min(1f, pos / dur)) : 0f;
        if (frac > 0f) {
            c.drawRect(tx, barY, tx + (barX2 - tx) * frac, barY + barH, block);
        }

        monoDim.setTextSize(h * 0.030f);
        c.drawText(mmss(pos), tx, t + h * 0.528f, monoDim);
        String total = mmss(dur);
        c.drawText(total, barX2 - monoDim.measureText(total), t + h * 0.528f, monoDim);

        drawLyrics(c, w, h, l, t, r, b, tx, maxW, pos, playing);
        drawControls(c, w, h, l, t, r, b, playing);
    }

    // --------------------------------------------- transport + PC volume row

    /** 0-2 = prev/play/next, 3 = vol-, 4 = mute, 5 = vol+. */
    private final RectF[] zones = {new RectF(), new RectF(), new RectF(),
            new RectF(), new RectF(), new RectF()};
    private int hitZone = -1;
    private long hitAt;

    /** Same geometry for drawing and hit-testing every control on this page. */
    private void layoutControls(int w, int h, float l, float t, float r, float b) {
        float pad = w * 0.045f;
        float gap = w * 0.020f;

        float trTop = t + h * 0.782f;
        float trBot = t + h * 0.880f;
        float bw = (r - pad - (l + pad) - 2f * gap) / 3f;
        for (int i = 0; i < 3; i++) {
            float x = l + pad + i * (bw + gap);
            zones[i].set(x, trTop, x + bw, trBot);
        }

        float vTop = t + h * 0.700f;
        float vBot = t + h * 0.766f;
        float key = h * 0.075f;
        float mute = w * 0.085f;
        zones[3].set(l + pad, vTop, l + pad + key, vBot);
        zones[4].set(zones[3].right + gap * 0.6f, vTop,
                zones[3].right + gap * 0.6f + mute, vBot);
        zones[5].set(r - pad - key, vTop, r - pad, vBot);
    }

    private void drawControls(Canvas c, int w, int h, float l, float t, float r, float b,
                              boolean playing) {
        layoutControls(w, h, l, t, r, b);
        long since = SystemClock.elapsedRealtime() - hitAt;

        mono.setTextSize(h * 0.038f);
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        drawKey(c, zones[0], "<< PREV", since, 0);
        drawKey(c, zones[1], playing ? "PAUSE" : "PLAY", since, 1);
        drawKey(c, zones[2], "NEXT >>", since, 2);

        drawVolume(c, w, h, since);
    }

    private void drawKey(Canvas c, RectF rc, String label, long since, int zone) {
        float baseline = rc.centerY() + mono.getTextSize() * 0.36f;
        if (zone == hitZone && since < 280) {
            c.drawRect(rc, inverse);
            inverseText.setTextSize(mono.getTextSize());
            float tw = inverseText.measureText(label);
            c.drawText(label, rc.centerX() - tw / 2f, baseline, inverseText);
        } else {
            c.drawRect(rc, graphBox);
            float tw = mono.measureText(label);
            c.drawText(label, rc.centerX() - tw / 2f, baseline, mono);
        }
    }

    /** Loudness of the PC's default sink (wpctl), with -/+ and mute taps. */
    private void drawVolume(Canvas c, int w, int h, long since) {
        JSONObject root = hostJson();
        JSONObject vol = root == null ? null : root.optJSONObject("vol");
        int pct = vol == null ? -1 : vol.optInt("pct", -1);
        boolean muted = vol != null && vol.optBoolean("muted", false);

        mono.setTextSize(h * 0.030f);
        monoDim.setTextSize(h * 0.030f);
        drawKey(c, zones[3], "-", since, 3);
        drawKey(c, zones[4], muted ? "UNMUTE" : "MUTE", since, 4);
        drawKey(c, zones[5], "+", since, 5);

        float baseline = zones[3].centerY() + mono.getTextSize() * 0.36f;
        float bx = zones[4].right + w * 0.018f;
        float bx2 = zones[5].left - w * 0.018f;

        String tail = pct < 0 ? "--" : (muted ? "MUTED" : pct + "%");
        float tw = mono.measureText(tail);
        float barX = bx + monoDim.measureText("VOL ");
        float barR = bx2 - tw - w * 0.012f;

        c.drawText("VOL", bx, baseline, monoDim);
        float by = zones[3].centerY() - h * 0.011f;
        float bh = h * 0.022f;
        if (barR > barX) {
            c.drawRect(barX, by, barR, by + bh, graphBox);
            if (pct > 0 && !muted) {
                float frac = Math.min(1f, pct / 100f);
                c.drawRect(barX, by, barX + (barR - barX) * frac, by + bh, block);
            }
        }
        c.drawText(tail, bx2 - tw, baseline, muted ? monoDim : mono);
    }

    private long osdUntil;
    private long lastVolKey;
    private long lastActiveAt = SystemClock.elapsedRealtime();
    private boolean saverOn;
    private static final float SAVER_BRIGHTNESS = 0.04f;

    // timers & alarm
    private static final int MAX_TIMERS = 4;
    private static final int[] TIMER_PRESETS = {1, 5, 10, 15, 25, 45};
    private final List<Timer> timers = new ArrayList<>();
    private final RectF[] timerPresetRects = {new RectF(), new RectF(), new RectF(),
            new RectF(), new RectF(), new RectF()};
    private final RectF[] timerRowRects = {new RectF(), new RectF(), new RectF(), new RectF()};
    private int hitPreset = -1;
    private long hitPresetAt;
    private boolean timerDone;
    private int timerDoneMin = 5;
    private long timerDoneAt;
    private boolean alarmRinging;
    private long alarmStartedAt;
    private long snoozeAt;
    private int alarmDay = -1;
    private long lastBeepAt;
    private ToneGenerator tone;
    private int prevAlarmVol = -1;
    private int prevFilter = -1;
    private final RectF[] overlayBtns = {new RectF(), new RectF()};
    private int hitOverlay = -1;
    private long hitOverlayAt;
    private int osdPct = -1;              // optimistic level while the push lands

    /** Called for the physical volume buttons: nudge the PC's sink, show an OSD. */
    public void nudgeVolume(int dir) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastVolKey < 150) return;        // swallow key auto-repeat storms
        lastVolKey = now;
        JSONObject root = hostJson();
        JSONObject vol = root == null ? null : root.optJSONObject("vol");
        int cur = osdPct >= 0 ? osdPct : (vol == null ? -1 : vol.optInt("pct", -1));
        if (cur >= 0) osdPct = Math.max(0, Math.min(100, cur + 5 * dir));
        osdUntil = now + 2000L;
        wake();
        if (nightOn) wakeAt = now + 20_000L;
        sendCommand(dir > 0 ? "volup" : "voldown");
        invalidate();
    }

    /** Volume toast, top right: shown briefly after a volume key press. */
    private void drawVolumeOsd(Canvas c, int w, int h, float l, float t, float r, float b) {
        if (SystemClock.elapsedRealtime() > osdUntil) {
            osdPct = -1;
            return;
        }

        JSONObject root = hostJson();
        JSONObject vol = root == null ? null : root.optJSONObject("vol");
        int pct = osdPct >= 0 ? osdPct : (vol == null ? -1 : vol.optInt("pct", -1));
        boolean muted = vol != null && vol.optBoolean("muted", false);

        float bw = w * 0.27f;
        float bh = h * 0.115f;
        float x2 = r - w * 0.030f;
        float x1 = x2 - bw;
        float y1 = t + h * 0.055f;
        float y2 = y1 + bh;

        c.drawRect(x1, y1, x2, y2, cut);
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        c.drawRect(x1, y1, x2, y2, graphBox);

        float pad = h * 0.030f;
        monoDim.setTextSize(h * 0.032f);
        mono.setTextSize(h * 0.032f);
        float base = y1 + bh * 0.68f;
        c.drawText("VOL", x1 + pad, base, monoDim);

        String tail = muted ? "MUTED" : (pct < 0 ? "--" : pct + "%");
        float tw = mono.measureText(tail);
        float bx = x1 + pad + monoDim.measureText("VOL ");
        float bx2 = x2 - pad - tw - w * 0.010f;
        float by = y1 + bh * 0.38f;
        float barH = h * 0.022f;
        if (bx2 > bx) {
            c.drawRect(bx, by, bx2, by + barH, graphBox);
            if (pct > 0 && !muted) {
                c.drawRect(bx, by, bx + (bx2 - bx) * Math.min(1f, pct / 100f), by + barH, block);
            }
        }
        c.drawText(tail, x2 - pad - tw, base, muted ? monoDim : mono);
    }

    /** Tap on the transport row -> append a command for the PC agent. */
    private void tapControls(float x, float y) {
        int id = pages().get(Math.floorMod(page, pages().size()));
        if (id != PAGE_MUSIC) return;
        int w = getWidth(), h = getHeight();
        float m = h * 0.030f;
        layoutControls(w, h, m, m, w - m, h - m);
        String[] cmd = {"prev", "toggle", "next", "voldown", "mute", "volup"};
        for (int i = 0; i < zones.length; i++) {
            if (zones[i].contains(x, y)) {
                hitZone = i;
                hitAt = SystemClock.elapsedRealtime();
                sendCommand(cmd[i]);
                invalidate();
                return;
            }
        }
    }

    /**
     * Commands go into a spool file the host agent polls and turns into MPRIS
     * or PipeWire calls; art/lyrics/state come back through host.json.
     */
    private void sendCommand(String cmd) {
        try {
            File dir = getContext().getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "cmds");
            if (f.length() > 4096) new FileOutputStream(f, false).close();
            FileOutputStream out = new FileOutputStream(f, true);
            out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {
        }
    }

    // --------------------------------------------------------- night dimming

    private SensorManager sensors;
    private float lux = -1f;              // -1 = no reading yet
    private boolean nightOn;
    private long wakeAt;                  // tap-to-wake: full brightness until then
    private long luxOverrideUntil;
    private boolean luxOverride;
    private float brightCur = -1f;

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (SystemClock.elapsedRealtime() < luxOverrideUntil) return;
        if (e.values.length == 0) return;
        if (lux < 0f || Math.abs(e.values[0] - lux) > Math.max(2f, lux * 0.1f)) {
            Log.d("clock.tui", "ambient " + e.values[0] + " lux");
        }
        lux = e.values[0];
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /** Any real interaction cancels the screen saver and resets the idle timer. */
    public void wake() {
        lastActiveAt = SystemClock.elapsedRealtime();
        if (saverOn) {
            saverOn = false;
            tickNight();
            invalidate();
        }
    }

    /** Test hook: pretend the screen has been idle long enough to sleep. */
    public void forceIdle() {
        lastActiveAt = SystemClock.elapsedRealtime()
                - (Math.max(1, cfg.saverMin) * 60_000L + 1000L);
    }

    /** Test hook: pretend the room is this bright for a minute. */
    public void overrideLux(float value) {
        lux = value;
        luxOverride = true;
        luxOverrideUntil = SystemClock.elapsedRealtime() + 60_000L;
        invalidate();
    }

    private void tickNight() {
        if (luxOverride && SystemClock.elapsedRealtime() >= luxOverrideUntil) {
            luxOverride = false;            // hand control back to the real sensor
            lux = -1f;
            nightOn = false;
        }
        float full = cfg.boost ? 1f : Math.max(0.2f, cfg.brightness / 100f);
        if (!cfg.night && !saverOn && !alarmRinging && !timerDone) {
            if (brightCur >= 0f) {           // hand brightness back to the activity
                brightCur = -1f;
                applyBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
            }
            return;
        }
        if (cfg.night && lux >= 0f) {        // hysteresis, so a lamp flicker is not a strobe
            if (nightOn && lux > cfg.nightLux * 1.6f) nightOn = false;
            else if (!nightOn && lux < cfg.nightLux) nightOn = true;
        }
        float target = nightOn ? Math.max(0.02f, cfg.nightLevel / 100f) : full;
        if (alarmRinging || timerDone) target = full;
        else if (saverOn) target = SAVER_BRIGHTNESS;
        else if (SystemClock.elapsedRealtime() < wakeAt) target = full;
        if (brightCur < 0f) brightCur = target;
        brightCur += (target - brightCur) * 0.3f;   // ~4 s fade
        if (Math.abs(target - brightCur) < 0.01f) brightCur = target;
        applyBrightness(brightCur);
    }

    private void applyBrightness(float value) {
        Context ctx = getContext();
        if (!(ctx instanceof Activity)) return;
        Activity a = (Activity) ctx;
        WindowManager.LayoutParams lp = a.getWindow().getAttributes();
        if (Math.abs(lp.screenBrightness - value) < 0.005f) return;
        lp.screenBrightness = value;
        a.getWindow().setAttributes(lp);
    }

    /** Three lyric lines: previous (dim), current (bright + marker), next (dim). */
    private void drawLyrics(Canvas c, int w, int h, float l, float t, float r, float b,
                            float x, float maxW, float pos, boolean playing) {
        Lyrics lyric = lyricsData();
        if (lyric == null) return;

        if (lyric.instrumental) {
            monoDim.setTextSize(h * 0.034f);
            String txt = "\u00B7 instrumental \u00B7";
            c.drawText(txt, x + (maxW - monoDim.measureText(txt)) / 2f, t + h * 0.625f, monoDim);
            return;
        }
        if (lyric.times.length == 0) return;

        int idx = -1;
        for (int i = 0; i < lyric.times.length; i++) {
            if (lyric.times[i] <= pos) idx = i;
            else break;
        }
        if (idx < 0) idx = 0;
        while (idx > 0 && lyric.texts[idx].trim().isEmpty()) idx--;

        int prevIdx = idx - 1;
        while (prevIdx >= 0 && lyric.texts[prevIdx].trim().isEmpty()) prevIdx--;
        int nextIdx = idx + 1;
        while (nextIdx < lyric.texts.length && lyric.texts[nextIdx].trim().isEmpty()) nextIdx++;

        float prevY = t + h * 0.575f;
        float curY = prevY + h * 0.050f;
        float nextY = curY + h * 0.050f;

        monoDim.setTextSize(h * 0.034f);
        if (prevIdx >= 0) {
            c.drawText(fit(lyric.texts[prevIdx], monoDim, maxW), x, prevY, monoDim);
        }
        if (nextIdx < lyric.texts.length) {
            c.drawText(fit(lyric.texts[nextIdx], monoDim, maxW), x, nextY, monoDim);
        }

        monoBig.setTextSize(h * 0.042f);
        String cur = fit(lyric.texts[idx], monoBig, maxW - h * 0.03f);
        c.drawText(cur, x + h * 0.03f, curY, monoBig);
        if (playing) {
            c.drawRect(x - h * 0.014f, curY - h * 0.030f, x - h * 0.006f, curY + h * 0.004f, block);
        }
    }

    private long nowSeenTs;
    private long nowSeenAt;

    private static final class Lyrics {
        final float[] times;
        final String[] texts;
        final boolean instrumental;

        Lyrics(float[] times, String[] texts, boolean instrumental) {
            this.times = times;
            this.texts = texts;
            this.instrumental = instrumental;
        }
    }

    private Lyrics lyricsCache;
    private long lyricsMtime = -1;

    private Lyrics lyricsData() {
        try {
            File dir = getContext().getExternalFilesDir(null);
            if (dir == null) return null;
            File f = new File(dir, "lyrics.json");
            if (!f.exists() || f.length() == 0) return null;
            if (lyricsCache != null && f.lastModified() == lyricsMtime) return lyricsCache;

            JSONObject o = new JSONObject(new String(readAll(f), StandardCharsets.UTF_8));
            JSONArray arr = o.optJSONArray("lines");
            int n = arr == null ? 0 : arr.length();
            float[] times = new float[n];
            String[] texts = new String[n];
            for (int i = 0; i < n; i++) {
                JSONArray pair = arr.optJSONArray(i);
                times[i] = pair == null ? 0f : (float) pair.optDouble(0, 0);
                texts[i] = pair == null ? "" : pair.optString(1, "");
            }
            lyricsMtime = f.lastModified();
            lyricsCache = new Lyrics(times, texts, o.optBoolean("instrumental", false));
            return lyricsCache;
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap artBmp;
    private long artMtime;

    private Bitmap albumArt() {
        try {
            File dir = getContext().getExternalFilesDir(null);
            if (dir == null) return null;
            File f = new File(dir, "art.jpg");
            if (!f.exists() || f.length() == 0) return null;
            if (artBmp != null && f.lastModified() == artMtime) return artBmp;
            artMtime = f.lastModified();
            artBmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            return artBmp;
        } catch (Exception e) {
            return null;
        }
    }

    private long eventAge(JSONObject root, JSONObject ev) {
        long pushed = root.optLong("ts", now());
        return Math.max(0, ev.optInt("age", 0) + (now() - pushed) / 1000L);
    }

    private static String shortAge(int seconds) {
        if (seconds < 60) return seconds + "s";
        if (seconds < 3600) return (seconds / 60) + "m";
        return (seconds / 3600) + "h";
    }

    /** Transient "agent finished" banner, top left, for ~10 s. */
    private void drawAgentToast(Canvas c, int w, int h, float l, float t, float r, float b) {
        JSONObject root = hostJson();
        JSONObject ev = root == null ? null : root.optJSONObject("agent_event");
        if (ev == null) return;
        long age = eventAge(root, ev);
        if (age > 10) return;

        String name = ev.optString("name", "").toUpperCase(Locale.getDefault());
        String kind = ev.optString("kind", "done");
        String msg = name + (kind.equals("exit") ? " FINISHED" : " DONE");

        mono.setTextSize(h * 0.034f);
        float bw = Math.min(w * 0.46f, mono.measureText(msg) + h * 0.16f);
        float bh = h * 0.078f;
        float x1 = (w - bw) / 2f;
        float y1 = t + h * 0.014f;
        float x2 = x1 + bw;
        float y2 = y1 + bh;

        c.drawRect(x1, y1, x2, y2, cut);
        graphBox.setStrokeWidth(Math.max(1.5f, h * 0.004f));
        c.drawRect(x1, y1, x2, y2, graphBox);
        c.drawRect(x1 + h * 0.024f, y1 + bh * 0.28f,
                x1 + h * 0.024f + h * 0.014f, y1 + bh * 0.72f, block);
        c.drawText(msg, x1 + h * 0.056f, y1 + bh * 0.70f, mono);
    }

    private static String mmss(float seconds) {
        int s = Math.max(0, Math.round(seconds));
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private static String fit(String text, Paint p, float maxWidth) {
        if (p.measureText(text) <= maxWidth) return text;
        String s = text;
        while (s.length() > 1 && p.measureText(s + "...") > maxWidth) {
            s = s.substring(0, s.length() - 1);
        }
        return s + "...";
    }

    /** Page: weather for the PC's city, pushed by host-agent/hoststats.py. */
    private void drawWeatherPage(Canvas c, int w, int h, float l, float t, float r, float b) {
        WeatherData d = weatherData();
        if (d == null) {
            monoBig.setTextSize(h * 0.060f);
            c.drawText("WEATHER", l + w * 0.045f, t + h * 0.150f, monoBig);
            mono.setTextSize(h * 0.042f);
            c.drawText("no weather data", l + w * 0.045f, t + h * 0.290f, monoDim);
            mono.setTextSize(h * 0.032f);
            c.drawText("connect the Show to Wi-Fi", l + w * 0.045f, t + h * 0.345f, monoDim);
            c.drawText("or run the host agent on the computer",
                    l + w * 0.045f, t + h * 0.395f, monoDim);
            return;
        }

        monoBig.setTextSize(h * 0.060f);
        c.drawText(d.heading, l + w * 0.045f, t + h * 0.150f, monoBig);
        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + w * 0.045f, t + h * 0.190f,
                r - w * 0.045f, t + h * 0.190f, rule);

        // big temperature in block digits
        float ph = h * 0.051f;
        float pw = ph * 0.66f;
        float ty = t + h * 0.235f;
        float x = l + w * 0.045f;
        for (int i = 0; i < d.temp.length(); i++) {
            char ch = d.temp.charAt(i);
            if (ch == '-') {
                c.drawRect(x, ty + ph * 3f, x + 3f * pw, ty + ph * 4f, block);
                x += 4f * pw;
            } else if (ch >= '0' && ch <= '9') {
                drawGlyph(c, DIGIT[ch - '0'], 5, x, ty, pw, ph);
                x += 6f * pw;
            }
        }
        monoBig.setTextSize(h * 0.085f);
        c.drawText(d.unit, x + 6f, ty + ph * 6.3f, monoBig);

        // condition + details
        float cx = l + w * 0.470f;
        monoBig.setTextSize(h * 0.055f);
        c.drawText(d.cond, cx, t + h * 0.315f, monoBig);

        float fs = h * 0.036f;
        mono.setTextSize(fs);
        monoDim.setTextSize(fs);
        float labelW = mono.measureText("HUMIDITY  ");
        infoRow(c, cx, t + h * 0.405f, labelW, "FEELS", d.feels);
        infoRow(c, cx, t + h * 0.467f, labelW, "HUMIDITY", d.hum);
        infoRow(c, cx, t + h * 0.529f, labelW, "WIND", d.wind);

        // 4-day forecast
        c.drawLine(l + w * 0.045f, t + h * 0.615f,
                r - w * 0.045f, t + h * 0.615f, rule);
        float colW = (r - l - 2 * (w * 0.045f)) / 4f;
        float fx = l + w * 0.045f;
        float py = t + h * 0.690f;
        for (int i = 0; i < d.day.length && i < 4; i++) {
            float x0 = fx + i * colW;
            monoDim.setTextSize(h * 0.030f);
            c.drawText(d.day[i], x0, py, monoDim);
            monoBig.setTextSize(h * 0.042f);
            c.drawText(d.range[i], x0, py + h * 0.055f, monoBig);
            monoDim.setTextSize(h * 0.030f);
            c.drawText(d.cday[i], x0, py + h * 0.100f, monoDim);
        }
    }

    private static final class WeatherData {
        final String heading, temp, unit, cond, feels, hum, wind;
        final String[] day, range, cday;

        WeatherData(String heading, String temp, String unit, String cond, String feels,
                    String hum, String wind, String[] day, String[] range, String[] cday) {
            this.heading = heading;
            this.temp = temp;
            this.unit = unit;
            this.cond = cond;
            this.feels = feels;
            this.hum = hum;
            this.wind = wind;
            this.day = day;
            this.range = range;
            this.cday = cday;
        }
    }

    private WeatherData weatherData() {
        JSONObject fromDevice = deviceWeather.cached();
        JSONObject root = hostJson();
        JSONObject fromHost = root == null ? null : root.optJSONObject("weather");

        // Either source can be fresher: the device fetches on its own, while the
        // PC can still push weather when the Show has no internet.
        JSONObject wx = fromDevice;
        if (fromHost != null
                && (wx == null || fromHost.optLong("at", 0L) > wx.optLong("at", 0L))) {
            wx = fromHost;
        }
        if (wx == null) return null;

        long at = wx.optLong("at", 0L) * 1000L;
        long age = now() - at;
        String heading = "WEATHER  \u00B7  " + wx.optString("place", "?")
                + (age > 3_600_000L ? "  \u00B7  STALE" : "  \u00B7  " + ageShort(age) + " ago");

        JSONArray days = wx.optJSONArray("days");
        int n = days == null ? 0 : Math.min(4, days.length());
        String[] day = new String[n];
        String[] range = new String[n];
        String[] cond = new String[n];
        for (int i = 0; i < n; i++) {
            JSONObject dd = days.optJSONObject(i);
            if (dd == null) continue;
            day[i] = dd.optString("d", "");
            range[i] = dd.optString("hi", "?") + "/" + dd.optString("lo", "?") + "\u00B0";
            cond[i] = dd.optString("c", "");
        }

        return new WeatherData(heading,
                wx.optString("temp", "?"),
                wx.optString("unit", "\u00B0C"),
                wx.optString("cond", ""),
                wx.optString("feels", ""),
                wx.optString("hum", ""),
                wx.optString("wind", ""),
                day, range, cond);
    }

    // ------------------------------------------------------------ user pages

    private static final class UserPage {
        final String title;
        final String[] text;
        final String[] metrics;

        UserPage(String title, String[] text, String[] metrics) {
            this.title = title;
            this.text = text;
            this.metrics = metrics;
        }
    }

    private List<UserPage> userPagesCache;
    private long userPagesAt;

    private List<UserPage> userPages() {
        long since = SystemClock.elapsedRealtime();
        if (userPagesCache != null && since - userPagesAt < 1000) return userPagesCache;
        userPagesAt = since;
        userPagesCache = readUserPages();
        return userPagesCache;
    }

    private List<UserPage> readUserPages() {
        List<UserPage> out = new ArrayList<>();
        try {
            File dir = getContext().getExternalFilesDir(null);
            if (dir == null) return out;
            File f = new File(dir, "pages.json");
            if (!f.exists()) return out;
            JSONObject root = new JSONObject(new String(readAll(f), StandardCharsets.UTF_8));
            JSONArray arr = root.optJSONArray("pages");
            if (arr == null) return out;
            for (int i = 0; i < arr.length() && i < 10; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                JSONArray tx = o.optJSONArray("text");
                List<String> lines = new ArrayList<>();
                if (tx != null) {
                    for (int k = 0; k < tx.length(); k++) lines.add(tx.optString(k, ""));
                }
                JSONArray mx = o.optJSONArray("metrics");
                List<String> keys = new ArrayList<>();
                if (mx != null) {
                    for (int k = 0; k < mx.length(); k++) keys.add(mx.optString(k, ""));
                }
                out.add(new UserPage(o.optString("title", "PAGE " + (i + 1)),
                        lines.toArray(new String[0]), keys.toArray(new String[0])));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void drawUserPage(Canvas c, int w, int h, float l, float t, float r, float b,
                              UserPage p) {
        monoBig.setTextSize(h * 0.060f);
        String head = p.title.toUpperCase(Locale.getDefault());
        c.drawText(head, l + w * 0.045f, t + h * 0.150f, monoBig);

        rule.setStrokeWidth(Math.max(1f, h * 0.0035f));
        rule.setPathEffect(new DashPathEffect(new float[]{h * 0.010f, h * 0.008f}, 0f));
        c.drawLine(l + w * 0.045f, t + h * 0.190f,
                r - w * 0.045f, t + h * 0.190f, rule);

        float pad = w * 0.045f;
        float x = l + pad;
        float y = t + h * 0.255f;
        float fs = h * 0.038f;
        mono.setTextSize(fs);
        float charW = mono.measureText("M");
        int maxChars = Math.max(10, (int) ((r - l - 2 * pad) / charW));
        float lineH = h * 0.056f;
        boolean wroteText = false;

        for (String line : p.text) {
            for (String wrapped : wrap(line, maxChars)) {
                if (y > b - h * 0.10f) break;
                c.drawText(wrapped, x, y, mono);
                y += lineH;
                wroteText = true;
            }
        }

        if (p.metrics.length > 0) {
            if (wroteText) {
                c.drawLine(l + pad, y - lineH * 0.45f, r - pad, y - lineH * 0.45f, rule);
                y += h * 0.02f;
            }
            float mfs = h * 0.040f;
            mono.setTextSize(mfs);
            monoDim.setTextSize(mfs);
            float labelW = mono.measureText("NETWORK  ");
            for (String key : p.metrics) {
                if (y > b - h * 0.085f) break;
                String[] kv = metric(key);
                if (kv == null) continue;
                c.drawText(kv[0], x, y, monoDim);
                c.drawText(kv[1], x + labelW, y, mono);
                y += h * 0.062f;
            }
        }
    }

    private static String[] wrap(String line, int maxChars) {
        if (line.length() <= maxChars) return new String[]{line};
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String word : line.split(" ")) {
            if (cur.length() > 0 && cur.length() + 1 + word.length() > maxChars) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(word);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    /** Metric key -> {label, value}; values come from host.json or the clock. */
    private String[] metric(String key) {
        JSONObject o = hostJson();
        switch (key) {
            case "cpu":     return row2("CPU", o, "cpu");
            case "mem":     return row2("MEMORY", o, "mem");
            case "gpu_nv":  return row2("GPU NV", o, "gpu_nv");
            case "gpu_amd": return row2("GPU AMD", o, "gpu_amd");
            case "load":    return row2("LOAD", o, "load");
            case "temp":    return row2("TEMP", o, "temp");
            case "batt":    return row2("BATTERY", o, "batt");
            case "net":     return row2("NETWORK", o, "net");
            case "up":      return row2("UPTIME", o, "up");
            case "host":    return row2("HOST", o, "host");
            case "weather": {
                if (o == null) return null;
                JSONObject wx = o.optJSONObject("weather");
                if (wx == null) return null;
                String v = wx.optString("temp", "?") + wx.optString("unit", "")
                        + " " + wx.optString("cond", "");
                return new String[]{"WEATHER", v};
            }
            case "date": {
                if (cfg.date.equals("off")) return null;
                return new String[]{"DATE", dateFor(cfg.date)};
            }
            case "agents": {
                if (o == null) return null;
                JSONArray a = o.optJSONArray("agents");
                int n = a == null ? 0 : a.length();
                return new String[]{"AGENTS", n == 0 ? "none" : (n == 1 ? "1 running" : n + " running")};
            }
            case "time":
                return new String[]{"TIME", String.format(Locale.US, "%02d:%02d",
                        cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))};
            default:
                return null;
        }
    }

    private static String[] row2(String label, JSONObject o, String key) {
        if (o == null) return new String[]{label, "—"};
        String v = o.optString(key, "");
        return v.isEmpty() ? null : new String[]{label, v};
    }

    /** Minimal clock shown while the screen saver is running. */
    private void drawSaver(Canvas c, int w, int h) {
        int hh = cal.get(Calendar.HOUR_OF_DAY);
        int mm = cal.get(Calendar.MINUTE);
        String time;
        if (cfg.h24) {
            time = String.format(Locale.US, "%02d:%02d", hh, mm);
        } else {
            int h12 = hh % 12;
            if (h12 == 0) h12 = 12;
            time = String.format(Locale.US, "%d:%02d %s", h12, mm,
                    cal.get(Calendar.AM_PM) == Calendar.PM ? "pm" : "am");
        }
        if (cfg.saverMode.equals("off")) {
            return;                          // black; the backlight does the rest
        }
        monoBig.setTextSize(h * 0.30f);
        float tw = monoBig.measureText(time);
        c.drawText(time, (w - tw) / 2f, h * 0.56f, monoBig);

        monoDim.setTextSize(h * 0.045f);
        String date = dateFor(cfg.date.equals("off") ? "long" : cfg.date);
        float dw = monoDim.measureText(date);
        c.drawText(date, (w - dw) / 2f, h * 0.70f, monoDim);
    }

    private void drawStatus(Canvas c, int w, int h, float l, float r, float b, int id) {
        List<Integer> ids = pages();
        int idx = ids.indexOf(id) + 1;
        String name;
        if (id >= USER_PAGE_BASE) {
            List<UserPage> user = userPages();
            int ui = id - USER_PAGE_BASE;
            name = ui < user.size() ? user.get(ui).title.toUpperCase(Locale.getDefault()) : "PAGE";
            if (name.length() > 14) name = name.substring(0, 14);
        } else {
            name = id == PAGE_CLOCK ? "CLOCK"
                    : id == PAGE_CALENDAR ? "CALENDAR"
                    : id == PAGE_HOST ? "HOST"
                    : id == PAGE_WEATHER ? "WEATHER"
                    : id == PAGE_MUSIC ? "MUSIC"
                    : id == PAGE_AGENTS ? "AGENTS"
                    : id == PAGE_MACROS ? "MACROS"
                    : id == PAGE_TIMERS ? "TIMERS"
                    : "SYSTEM";
        }

        mono.setTextSize(h * 0.032f);
        String left = (cfg.h24 ? "FMT 24H" : "FMT 12H") + "  \u00B7  LOCAL";
        if (timeOffset > 0) left += "  \u00B7  RTC LOST";
        if (cfg.night && nightOn) left += "  \u00B7  NIGHT";
        c.drawText(left, l + w * 0.022f, b - h * 0.020f, mono);

        monoDim.setTextSize(h * 0.032f);
        String mid = idx + "/" + ids.size() + " " + name;
        c.drawText(mid, (w - monoDim.measureText(mid)) / 2f, b - h * 0.020f, monoDim);

        int hh = cal.get(Calendar.HOUR_OF_DAY);
        int mi = cal.get(Calendar.MINUTE);
        int ss = cal.get(Calendar.SECOND);
        String secs = cfg.seconds
                ? String.format(Locale.US, "%02d:%02d:%02d", hh, mi, ss)
                : String.format(Locale.US, "%02d:%02d", hh, mi);
        float sx = r - w * 0.022f - monoDim.measureText(secs);
        c.drawText(secs, sx, b - h * 0.020f, monoDim);

        float cw = h * 0.018f, ch2 = h * 0.030f;
        float cy = b - h * 0.020f;
        if (!timers.isEmpty()) {
            String badge = "T-" + fmtLeft(timerLeft(nearestTimer()));
            if (timers.size() > 1) badge += " +" + (timers.size() - 1);
            mono.setTextSize(h * 0.032f);
            float bx = sx - cw - h * 0.014f - h * 0.022f - mono.measureText(badge);
            c.drawText(badge, bx, b - h * 0.020f, mono);
        }
        c.drawRect(sx - cw - h * 0.014f, cy - ch2,
                sx - h * 0.014f, cy, cursor);
    }

    private void drawGlyph(Canvas c, int[] g, int cols,
                           float x, float y, float pw, float ph) {
        for (int row = 0; row < 7; row++) {
            int bits = g[row];
            int col = 0;
            while (col < cols) {
                if ((bits & (1 << (cols - 1 - col))) != 0) {
                    int start = col;
                    while (col < cols && (bits & (1 << (cols - 1 - col))) != 0) col++;
                    float x1 = x + start * pw;
                    float x2 = x + col * pw;
                    float y1 = y + row * ph;
                    float y2 = y1 + ph;
                    c.drawRect(x1 - 2f, y1 - 2f, x2 + 2f, y2 + 2f, glow);
                    c.drawRect(x1, y1, x2, y2, block);
                } else {
                    col++;
                }
            }
        }
    }

    private void drawScanlines(Canvas c, int w, int h) {
        if (!cfg.scanlines) return;
        for (float y = 0; y < h; y += 3f) {
            c.drawRect(0, y, w, y + 1f, scan);
        }
    }

    // ---------------------------------------------------------------- pages

    private List<Integer> pages() {
        List<Integer> ids = new ArrayList<>(5);
        ids.add(PAGE_CLOCK);
        if (cfg.timers) ids.add(PAGE_TIMERS);
        if (cfg.weather) ids.add(PAGE_WEATHER);
        if (cfg.music) ids.add(PAGE_MUSIC);
        if (cfg.agents) ids.add(PAGE_AGENTS);
        if (cfg.macros && macroCount() > 0) ids.add(PAGE_MACROS);
        if (cfg.host) ids.add(PAGE_HOST);
        if (cfg.calendar) ids.add(PAGE_CALENDAR);
        if (cfg.system) ids.add(PAGE_SYSTEM);
        List<UserPage> user = userPages();
        for (int i = 0; i < user.size(); i++) ids.add(USER_PAGE_BASE + i);
        return ids;
    }

    private String dateFor(String style) {
        Date d = new Date(now());
        if (cfg.date.equals("short")) return new SimpleDateFormat("EEE d MMM yyyy", Locale.getDefault()).format(d);
        if (cfg.date.equals("iso")) return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(d);
        return dateFmt.format(d);
    }

    // -------------------------------------------------------------- sysinfo

    private String[] systemInfo() {
        long since = SystemClock.elapsedRealtime();
        if (systemLines != null && since - systemLinesAt < 5000) return systemLines;

        List<String> lines = new ArrayList<>(9);
        String pkg = null;
        try {
            pkg = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }

        lines.add("MODEL     |" + Build.MODEL);
        lines.add("OS        |Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        lines.add("KERNEL    |" + System.getProperty("os.version"));
        lines.add("DEVICE    |" + Build.DEVICE);
        lines.add("UPTIME    |" + uptime(since));
        lines.add("MEMORY    |" + memory());
        lines.add("STORAGE   |" + storage());
        lines.add("NETWORK   |" + network());
        lines.add("CLOCK.TUI |v" + (pkg == null || pkg.isEmpty() ? "1.0" : pkg));

        systemLines = lines.toArray(new String[0]);
        systemLinesAt = since;
        return systemLines;
    }

    private static String uptime(long elapsed) {
        long s = elapsed / 1000, d = s / 86400, h = (s % 86400) / 3600, m = (s % 3600) / 60;
        if (d > 0) return d + "d " + String.format(Locale.US, "%02d:%02d", h, m);
        return String.format(Locale.US, "%02d:%02d", h, m);
    }

    private String memory() {
        ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return "n/a";
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return gb(mi.totalMem - mi.availMem) + " / " + gb(mi.totalMem);
    }

    private String storage() {
        try {
            StatFs fs = new StatFs(android.os.Environment.getDataDirectory().getPath());
            long total = fs.getBlockCountLong() * fs.getBlockSizeLong();
            long free = fs.getAvailableBlocksLong() * fs.getBlockSizeLong();
            return gb(total - free) + " / " + gb(total);
        } catch (Exception e) {
            return "n/a";
        }
    }

    private static String gb(long bytes) {
        return String.format(Locale.US, "%.1fG", bytes / 1073741824.0);
    }

    private static String network() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) {
                        return ni.getName() + "  " + a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "offline";
    }

    private static int themeIndex(String name) {
        if ("amber".equals(name)) return 1;
        if ("cyan".equals(name)) return 2;
        if ("mono".equals(name)) return 3;
        return 0;
    }
}
