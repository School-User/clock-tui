package tui.clock;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Fetches the forecast straight from Open-Meteo, so the weather page keeps
 * working while the PC is off. The location comes from the host agent when it
 * is available, then from the device timezone, then from IP geolocation.
 * Results are cached on the device and the host's last push is a fallback.
 */
final class WeatherFetcher {

    private static final String TAG = "clock.tui";
    private static final long TTL_MS = 10 * 60_000L;      // matches the PC agent
    private static final long RETRY_MS = 5 * 60_000L;

    private final Context ctx;
    private final File cacheFile;
    private final File placeFile;

    private volatile JSONObject cache;
    private volatile boolean fetching;
    private long lastAttempt;

    WeatherFetcher(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        File dir = this.ctx.getExternalFilesDir(null);
        if (dir == null) dir = this.ctx.getFilesDir();
        cacheFile = new File(dir, "weather-device.json");
        placeFile = new File(dir, "weather-place.json");
        cache = readJson(cacheFile);
    }

    /** Last successful fetch, or null. Safe to call from the UI thread. */
    JSONObject cached() {
        return cache;
    }

    /** Called once a second; refreshes in the background when the cache ages out. */
    void tick() {
        if (fetching) return;
        long now = System.currentTimeMillis();
        JSONObject c = cache;
        long at = c == null ? 0L : c.optLong("at", 0L) * 1000L;
        if (c != null && now - at < TTL_MS) return;
        if (now - lastAttempt < RETRY_MS) return;
        lastAttempt = now;
        fetching = true;
        Thread t = new Thread(this::refresh, "weather-fetch");
        t.setDaemon(true);
        t.start();
    }

    private void refresh() {
        try {
            JSONObject place = location();
            if (place == null) return;
            JSONObject fresh = fetch(place);
            if (fresh == null) return;
            cache = fresh;
            writeJson(cacheFile, fresh.toString());
            Log.d(TAG, "weather fetched: " + fresh.optString("temp")
                    + fresh.optString("unit") + " " + fresh.optString("place"));
        } catch (Exception e) {
            Log.d(TAG, "weather fetch failed: " + e);
        } finally {
            fetching = false;
        }
    }

    /** lat/lon/label/units; host.json wins so the PC's weather.json location is used. */
    private JSONObject location() throws Exception {
        JSONObject hostWeather = hostWeather();
        if (hostWeather != null && hostWeather.has("lat") && hostWeather.has("lon")) {
            JSONObject place = makePlace(hostWeather.optDouble("lat"),
                    hostWeather.optDouble("lon"),
                    hostWeather.optString("place", ""),
                    hostWeather.optString("units", defaultUnits()));
            writeJson(placeFile, place.toString());
            return place;
        }

        JSONObject saved = readJson(placeFile);
        if (saved != null && saved.has("lat") && saved.has("lon")) return saved;

        String city = zoneCity();
        if (!city.isEmpty()) {
            try {
                String q = URLEncoder.encode(city, "UTF-8");
                JSONObject g = getJson("https://geocoding-api.open-meteo.com/v1/search"
                        + "?count=1&language=en&format=json&name=" + q);
                JSONArray results = g.optJSONArray("results");
                JSONObject first = results == null ? null : results.optJSONObject(0);
                if (first != null) {
                    return makePlace(first.optDouble("latitude"), first.optDouble("longitude"),
                            first.optString("name", city), defaultUnits());
                }
            } catch (Exception e) {
                Log.d(TAG, "weather geocode failed: " + e);
            }
        }

        JSONObject ip = getJson("https://ipwho.is/");
        if (ip.optBoolean("success", true)) {
            return makePlace(ip.optDouble("latitude"), ip.optDouble("longitude"),
                    ip.optString("city", ""), defaultUnits());
        }
        return null;
    }

    private static JSONObject makePlace(double lat, double lon, String label, String units)
            throws Exception {
        JSONObject p = new JSONObject();
        p.put("lat", lat);
        p.put("lon", lon);
        p.put("place", label == null ? "" : label);
        p.put("units", "imperial".equals(units) ? "imperial" : "metric");
        return p;
    }

    private JSONObject fetch(JSONObject place) throws Exception {
        boolean imperial = "imperial".equals(place.optString("units", "metric"));
        String url = "https://api.open-meteo.com/v1/forecast"
                + "?latitude=" + place.optDouble("lat")
                + "&longitude=" + place.optDouble("lon")
                + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,"
                + "weather_code,wind_speed_10m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min"
                + "&forecast_days=4&timezone=auto";
        if (imperial) url += "&temperature_unit=fahrenheit&wind_speed_unit=mph";

        JSONObject j = getJson(url);
        JSONObject cur = j.optJSONObject("current");
        JSONObject daily = j.optJSONObject("daily");
        if (cur == null || daily == null) return null;

        String unit = imperial ? "\u00B0F" : "\u00B0C";
        JSONArray times = daily.optJSONArray("time");
        JSONArray highs = daily.optJSONArray("temperature_2m_max");
        JSONArray lows = daily.optJSONArray("temperature_2m_min");
        JSONArray codes = daily.optJSONArray("weather_code");
        JSONArray days = new JSONArray();
        int n = times == null ? 0 : Math.min(4, times.length());
        for (int i = 0; i < n; i++) {
            JSONObject day = new JSONObject();
            day.put("d", dayLabel(times.optString(i, "")));
            day.put("hi", String.valueOf(Math.round(optDouble(highs, i))));
            day.put("lo", String.valueOf(Math.round(optDouble(lows, i))));
            day.put("c", condition((int) Math.round(optDouble(codes, i))));
            days.put(day);
        }

        JSONObject w = new JSONObject();
        w.put("place", place.optString("place", ""));
        w.put("temp", String.valueOf(Math.round(cur.optDouble("temperature_2m", 0))));
        w.put("unit", unit);
        w.put("feels", Math.round(cur.optDouble("apparent_temperature", 0)) + unit);
        w.put("cond", condition((int) Math.round(cur.optDouble("weather_code", 0))));
        w.put("hum", Math.round(cur.optDouble("relative_humidity_2m", 0)) + "%");
        w.put("wind", Math.round(cur.optDouble("wind_speed_10m", 0))
                + (imperial ? " mph" : " km/h"));
        w.put("days", days);
        w.put("at", System.currentTimeMillis() / 1000L);
        w.put("lat", place.optDouble("lat"));
        w.put("lon", place.optDouble("lon"));
        w.put("units", place.optString("units", "metric"));
        return w;
    }

    private JSONObject hostWeather() {
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) return null;
            JSONObject host = readJson(new File(dir, "host.json"));
            return host == null ? null : host.optJSONObject("weather");
        } catch (Exception e) {
            return null;
        }
    }

    private static String zoneCity() {
        String id = TimeZone.getDefault().getID();
        if (id == null || id.isEmpty() || id.equals("UTC") || id.equals("GMT")) return "";
        int slash = id.lastIndexOf('/');
        String city = slash >= 0 ? id.substring(slash + 1) : "";
        return city.replace('_', ' ').trim();
    }

    private static String defaultUnits() {
        return "US".equals(Locale.getDefault().getCountry()) ? "imperial" : "metric";
    }

    private static String dayLabel(String date) {
        try {
            return LocalDate.parse(date).getDayOfWeek()
                    .getDisplayName(TextStyle.SHORT, Locale.US).toUpperCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    private static double optDouble(JSONArray a, int i) {
        return a == null ? 0 : a.optDouble(i, 0);
    }

    private static String condition(int code) {
        switch (code) {
            case 0: return "Clear";
            case 1: return "Mainly clear";
            case 2: return "Partly cloudy";
            case 3: return "Overcast";
            case 45: return "Fog";
            case 48: return "Rime fog";
            case 51: return "Light drizzle";
            case 53: case 55: return "Drizzle";
            case 56: case 57: return "Freezing drizzle";
            case 61: return "Light rain";
            case 63: return "Rain";
            case 65: return "Heavy rain";
            case 66: case 67: return "Freezing rain";
            case 71: return "Light snow";
            case 73: return "Snow";
            case 75: return "Heavy snow";
            case 77: return "Snow grains";
            case 80: case 81: return "Showers";
            case 82: return "Heavy showers";
            case 85: case 86: return "Snow showers";
            case 95: case 96: case 99: return "Thunderstorm";
            default: return "?";
        }
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "clock-tui/1.4");
        try {
            if (c.getResponseCode() != 200) {
                throw new IllegalStateException("HTTP " + c.getResponseCode());
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return new JSONObject(out.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject readJson(File f) {
        try {
            if (!f.exists() || f.length() == 0 || f.length() > 1_000_000L) return null;
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
            return new JSONObject(new String(buf, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeJson(File f, String json) {
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.close();
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Exception e) {
            Log.w(TAG, "could not save " + f.getName() + ": " + e);
        }
    }
}
