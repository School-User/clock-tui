package tui.clock;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

public class MainActivity extends Activity {

    /** Intent extra used by the desktop configurator: base64 JSON. */
    private static final String EXTRA_CONFIG = "c64";
    private static final String EXTRA_PAGE_DELTA = "page_delta";
    /** Testing hook: pretend the room is this bright for a minute. */
    private static final String EXTRA_LUX = "lux";
    /** Testing hook: force the screen saver on. */
    private static final String EXTRA_IDLE = "idle";
    /** Testing hook: ring the alarm now. */
    private static final String EXTRA_ALARM = "alarm";
    /** Testing hook: show the timer-done takeover for this many minutes. */
    private static final String EXTRA_TIMER = "timer";

    private ClockView clock;
    private Config cfg;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }

        cfg = Config.load(this);
        boolean pushed = applyPushedConfig(getIntent());

        clock = new ClockView(this);
        clock.setConfig(cfg);
        setContentView(clock);

        if (pushed) cfg.save(this);   // only persist what was actually pushed
        applyBrightness();
        shiftFromIntent(getIntent());
        applyDebugLux(getIntent());
        applyDebugIdle(getIntent());
        applyDebugAlarm(getIntent());
        applyDebugTimer(getIntent());
        hideBars();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (applyPushedConfig(intent) && clock != null) {
            clock.setConfig(cfg);
            cfg.save(this);
            applyBrightness();
        }
        shiftFromIntent(intent);
        applyDebugLux(intent);
        applyDebugIdle(intent);
        applyDebugAlarm(intent);
        applyDebugTimer(intent);
    }

    private void applyDebugAlarm(Intent intent) {
        if (intent == null || clock == null || !intent.hasExtra(EXTRA_ALARM)) return;
        clock.forceAlarm();
        intent.removeExtra(EXTRA_ALARM);
    }

    private void applyDebugTimer(Intent intent) {
        if (intent == null || clock == null || !intent.hasExtra(EXTRA_TIMER)) return;
        clock.forceTimerDone(intent.getIntExtra(EXTRA_TIMER, 5));
        intent.removeExtra(EXTRA_TIMER);
    }

    private void applyDebugIdle(Intent intent) {
        if (intent == null || clock == null || !intent.hasExtra(EXTRA_IDLE)) return;
        clock.forceIdle();
        intent.removeExtra(EXTRA_IDLE);
    }

    private void applyDebugLux(Intent intent) {
        if (intent == null || clock == null || !intent.hasExtra(EXTRA_LUX)) return;
        clock.overrideLux(intent.getIntExtra(EXTRA_LUX, 0));
        clock.wake();
        intent.removeExtra(EXTRA_LUX);
    }

    /** Pulls a base64 JSON config out of the launch intent, if present. */
    private boolean applyPushedConfig(Intent intent) {
        if (intent == null) return false;
        String b64 = intent.getStringExtra(EXTRA_CONFIG);
        if (b64 == null || b64.isEmpty()) return false;
        try {
            String json = new String(Base64.decode(b64, Base64.NO_WRAP), "UTF-8");
            cfg = Config.parse(json);
            intent.removeExtra(EXTRA_CONFIG);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Optional --ei page_delta N used by the configurator to flip pages remotely. */
    private void shiftFromIntent(Intent intent) {
        if (intent == null || clock == null) return;
        if (intent.hasExtra(EXTRA_PAGE_DELTA)) {
            clock.wake();
            clock.shiftPage(intent.getIntExtra(EXTRA_PAGE_DELTA, 0));
            intent.removeExtra(EXTRA_PAGE_DELTA);
        }
    }

    private void applyBrightness() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = cfg.boost
                ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
                : Math.max(0.2f, cfg.brightness / 100f);
        getWindow().setAttributes(lp);
    }

    /**
     * The Show's physical volume buttons are KEY_VOLUMEUP/DOWN from gpio-keys.
     * Swallow them so the panel's own stream never changes, and use them for
     * the laptop's output instead.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && clock != null) {
                clock.nudgeVolume(code == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        // kiosk/home mode: never leave the clock by accident
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    private void hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }
}
