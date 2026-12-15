// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.os.PowerManager;

/**
 * iOS's modes follow Android's, while iOS is on the screen and whenever it comes back:
 * <ul>
 * <li>Low Power Mode, Android's battery saver (guest/hostd/lowpower.m);</li>
 * <li>Do Not Disturb, Android's (any interruption filter but "all"; guest/hostd/focus.m);</li>
 * <li>the Light/Dark appearance, Android's night mode (guest/hostd/appearance.m).</li>
 * </ul>
 * Between Android's changes, what the user sets in iOS stays: the modules act only when
 * what the app writes changes. (The ring/silent switch follows Android's ringer over the
 * panel link: MainActivity.)
 */
final class SystemModes {
    private final Context context;
    private final HostBridge host;
    private boolean started;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(a)) powerSave();
            else if (NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED.equals(a)) dnd();
        }
    };

    SystemModes(Context c, HostBridge host) {
        context = c;
        this.host = host;
    }

    void start() {
        if (started) return;
        started = true;
        IntentFilter f = new IntentFilter();
        f.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        f.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver, f);
        powerSave();
        dnd();
        appearance(context.getResources().getConfiguration());
    }

    void stop() {
        if (!started) return;
        started = false;
        context.unregisterReceiver(receiver);
    }

    /** Android's night mode, now (the activity is not made again for it: configChanges has uiMode). */
    void appearance(Configuration config) {
        int night = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        host.write("appearance", night == Configuration.UI_MODE_NIGHT_YES ? "1 dark\n" : "1 light\n");
    }

    private void powerSave() {
        PowerManager pm = context.getSystemService(PowerManager.class);
        if (pm != null) host.write("lowpower", pm.isPowerSaveMode() ? "1 on\n" : "1 off\n");
    }

    private void dnd() {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        int filter = nm.getCurrentInterruptionFilter();
        boolean on = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN;
        host.write("dnd", on ? "1 on\n" : "1 off\n");
    }
}
