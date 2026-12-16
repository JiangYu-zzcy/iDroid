// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ContentResolver;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowManager;

/**
 * Brightness bridge between Android and iOS.
 *
 * Android's automatic-brightness mode owns the panel: while it is on, the window uses
 * BRIGHTNESS_OVERRIDE_NONE and the app never writes SCREEN_BRIGHTNESS, so the ambient-light
 * sensor keeps working. Android's current brightness is seeded into iOS and Android changes
 * are followed into iOS. In manual mode iOS's slider moves both the window and Android's
 * stored brightness, with the mode left untouched.
 */
final class Brightness implements HostBridge.Handler {
    private static final String TAG = "iDroid";
    static final String FILE = "brightness";
    private static final float NONE = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;

    /** The panel's Brightness, if any: WindowBrightness clears its cache when prefs change. */
    private static volatile Brightness active;

    private final Activity activity;
    private final HostBridge host;
    private final ContentResolver resolver;
    private final ContentObserver observer;
    private long seq = -1;
    private String session;
    private float baseline = Float.NaN;
    private float applied = Float.NaN;      // manual-mode window level last applied
    private float systemLevel = Float.NaN;  // manual-mode level last written to Android
    private float lastSeed = Float.NaN;     // last Android level sent to iOS

    Brightness(Activity activity, HostBridge host) {
        this.activity = activity;
        this.host = host;
        this.resolver = activity.getContentResolver();
        this.observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) { syncFromAndroid(); }
        };
        resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, observer);
        resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, observer);
        active = this;
    }

    private boolean autoMode() {
        try {
            return Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
                    == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Exception e) {
            return false;
        }
    }

    private float androidLevel() {
        try {
            int raw = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS);
            return Math.max(0f, Math.min(1f, raw / 255f));
        } catch (Exception e) {
            Log.w(TAG, "cannot read Android screen brightness", e);
            return 0.5f;
        }
    }

    /**
     * Android's real level is pushed to iOS at start and whenever Android's brightness or
     * mode changes. In automatic mode this is the only brightness direction: the sensor owns
     * Android and the guest follows it; in manual mode guest moves that are already reflected
     * in Android are not sent back.
     */
    void syncFromAndroid() {
        float level = androidLevel();
        if (autoMode()) {
            setWindow(NONE);
            if (Float.isNaN(lastSeed) || Math.abs(level - lastSeed) >= 0.004f) {
                lastSeed = level;
                sendSeed(level);
            }
            return;
        }
        // Manual: ignore the echo of our own write; otherwise follow an Android-side change.
        if (!Float.isNaN(systemLevel) && Math.abs(level - systemLevel) < 0.01f) return;
        if (Float.isNaN(lastSeed) || Math.abs(level - lastSeed) >= 0.01f) {
            lastSeed = level;
            sendSeed(level);
        }
    }

    private void sendSeed(float level) {
        if (host != null) {
            host.write("brightness.set", String.format(java.util.Locale.US, "%.4f", level));
            Log.d(TAG, "brightness seed from Android " + level);
        }
    }

    private void setWindow(float value) {
        activity.runOnUiThread(() -> {
            WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
            if (lp.screenBrightness == value) return;
            lp.screenBrightness = value;
            activity.getWindow().setAttributes(lp);
        });
    }

    /** Android-side brightness prefs changed: stop reapplying the last guest level. */
    static void forgetGuest() {
        Brightness b = active;
        if (b != null) b.applied = Float.NaN;
    }

    /** Drops the static pointer when the activity is destroyed. */
    void release() {
        try { resolver.unregisterContentObserver(observer); } catch (RuntimeException ignored) { }
        if (active == this) active = null;
    }

    /** Puts the last guest level back after WindowBrightness.apply resets the window. */
    void reapply() {
        if (autoMode()) {
            setWindow(NONE);  // never override Android's automatic brightness
            return;
        }
        if (!Float.isNaN(applied)) setWindow(applied);
    }

    @Override
    public void onText(String text) {
        if (autoMode()) return;  // automatic brightness is the phone's, not the guest slider's
        String[] f = text.split("\\s+");
        if (f.length < 3 || !f[0].equals("1")) return;
        long s = Long.parseLong(f[1]);
        float level = Float.parseFloat(f[2]);
        if (s == seq || Float.isNaN(level)) return;
        seq = s;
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
        systemLevel = raw;
        lastSeed = raw;  // do not treat our own Android write as a new Android-side change
        applied = raw;   // no MIN clamp: Android's minimum must stay reachable
        setWindow(raw);
        applySystemBrightness(raw);
    }

    /** Moves Android's stored brightness in manual mode, when Modify system settings is granted. */
    private void applySystemBrightness(float value) {
        try {
            if (autoMode() || !Settings.System.canWrite(activity)) return;
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS,
                    Math.max(1, Math.min(255, Math.round(value * 255f))));
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot set Android system brightness", e);
        }
    }
}
