// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ContentResolver;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowManager;

/**
 * iOS's brightness as this window's: the brightness module of the host bridges'
 * daemon (guest/hostd/brightness.m, which has the format) writes iOS's slider, 0 to 1, as
 * it changes, and the window takes it while iOS is on the screen. Android's own setting
 * comes back when the app leaves the screen.
 */
final class Brightness implements HostBridge.Handler {
    private static final String TAG = "iDroid";
    static final String FILE = "brightness";
    /** Never darker than this: a window at 0 is too dark to find the slider again. */
    private static final float MIN = 0.1f;

    /** The panel's Brightness, if any: WindowBrightness clears its cache when prefs change. */
    private static volatile Brightness active;

    private final Activity activity;
    private final HostBridge host;
    private long seq = -1;
    // The first level seen in a showing is not applied, only a level that differs from it:
    // what the slider has moved to. Without a backlight behind the firmware, backboardd's own
    // idea of the brightness may be anything (0 would make this screen all but black at every
    // start), and a level left from an earlier run is not this one's.
    private float baseline = Float.NaN;
    private String session;  // the daemon run the baseline is from (the file's fourth field)
    // Last level written to the window. WindowBrightness.apply on focus/resume clears it;
    // reapply() puts it back while the guest slider still owns the panel. Cleared when the
    // Android panel brightness prefs change so Settings can take effect again.
    private float applied = Float.NaN;
    private float systemLevel = Float.NaN;  // the actual iOS level 0..1

    Brightness(Activity activity, HostBridge host) {
        this.activity = activity;
        this.host = host;
        active = this;
    }

    /**
     * At start (and when returning from Settings) Android's real screen brightness is the one
     * iOS should show first. The guest's own saved value is ignored until our seed has landed:
     * without a backlight behind the firmware it is usually just 0.5.
     */
    void syncFromAndroid() {
        float level = 0.5f;
        try {
            int raw = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            level = Math.max(0f, Math.min(1f, raw / 255f));
        } catch (Exception e) {
            Log.w(TAG, "cannot read Android screen brightness", e);
        }
        if (host != null) {
            host.write("brightness.set", String.format(java.util.Locale.US, "%.4f", level));
            Log.d(TAG, "brightness seed from Android " + level);
        }
    }

    /** Android-side brightness prefs changed: stop reapplying the last guest level. */
    static void forgetGuest() {
        Brightness b = active;
        if (b != null) b.applied = Float.NaN;
    }

    /** Drops the static pointer when the activity is destroyed. */
    void release() {
        if (active == this) active = null;
    }

    /** Puts the last guest level back after WindowBrightness.apply resets the window. */
    void reapply() {
        if (Float.isNaN(applied)) return;
        setWindow(applied);
    }

    @Override
    public void onText(String text) {
        String[] f = text.split("\\s+");
        if (f.length < 3 || !f[0].equals("1")) return;
        long s = Long.parseLong(f[1]);
        float level = Float.parseFloat(f[2]);
        if (s == seq || Float.isNaN(level)) return;
        seq = s;
        // A new daemon run (a new boot): its first level is where backboardd starts, not a
        // move of the slider, whatever the last run's was.
        String run = f.length > 3 ? f[3] : null;
        if (run != null && !run.equals(session)) {
            session = run;
            baseline = level;
            applied = Float.NaN;
            return;
        }
        if (Float.isNaN(baseline)) {
            baseline = level;
            return;
        }
        if (Math.abs(level - baseline) < 0.01f) return;
        baseline = -1;  // moved: every later level is the slider's
        float raw = Math.max(0f, Math.min(1f, level));
        float value = Math.max(MIN, raw);
        systemLevel = raw;
        applied = value;
        setWindow(value);
    }

    private void setWindow(float value) {
        if (!Float.isNaN(systemLevel)) applySystemBrightness(systemLevel);
        activity.runOnUiThread(() -> {
            WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
            if (lp.screenBrightness == value) return;
            lp.screenBrightness = value;
            activity.getWindow().setAttributes(lp);
        });
    }

    /** Also move Android's own screen brightness, when the user granted Modify system settings. */
    private void applySystemBrightness(float value) {
        try {
            if (!Settings.System.canWrite(activity)) return;
            ContentResolver r = activity.getContentResolver();
            // Leave Android's automatic-brightness mode alone: only the value follows iOS.
            Settings.System.putInt(r, Settings.System.SCREEN_BRIGHTNESS,
                    Math.max(1, Math.min(255, Math.round(value * 255f))));
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot set Android system brightness", e);
        }
    }
}

