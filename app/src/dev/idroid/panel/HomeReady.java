// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;

import java.io.File;

/**
 * When iOS's Home Screen is up: the app installer's daemon in iOS (guest/installer) writes
 * /private/var/idroid/home-ready once SpringBoard has finished starting, and its Apple
 * logo boot screen is gone. A file, not a message: it says so as well to an app process that
 * comes later, or was not looking then. Kernel.boot removes it before it boots iOS.
 */
final class HomeReady {
    private static final String NAME = "home-ready";

    private static File dir(Context c) {
        // Not /var/run: the boot makes that anew, and a watch on the one before sees nothing.
        return new File(Kernel.home(c), "root/private/var/idroid");
    }

    /** A new system is about to boot: what the last one said goes. */
    static void forget(Context c) {
        new File(dir(c), NAME).delete();
    }

    /** Has the Home Screen of the system that runs been up for `ms`? */
    static boolean isSince(Context c, long ms) {
        long at = new File(dir(c), NAME).lastModified();  // 0: there is none
        long age = System.currentTimeMillis() - at;
        return at != 0 && (age >= ms || age < 0);  // (negative: the clock was set back)
    }

    private final File dir;
    private final PanelView panel;
    private final GuestShare share;
    private final Runnable onHomeReady;
    private final DirWatch.Listener watcher = name -> {
        if (NAME.equals(name)) check();
    };
    private boolean watching;
    private long lastNotifiedStamp = -1L;

    HomeReady(Context c, PanelView panel, GuestShare share) {
        this(c, panel, share, null);
    }

    HomeReady(Context c, PanelView panel, GuestShare share, Runnable onHomeReady) {
        this.dir = dir(c);
        this.panel = panel;
        this.share = share;
        this.onHomeReady = onHomeReady;
    }

    /** Tells the panel now, and when the file comes. */
    synchronized void start() {
        if (!watching) {
            watching = true;
            DirWatch.add(dir, watcher);  // the directory's one watch (DirWatch)
        }
        check();
    }

    synchronized void stop() {
        // Drop watching first so a late DirWatch callback cannot revive share / the panel
        // after the activity has stopped (and keep the activity reachable).
        if (watching) {
            watching = false;
            DirWatch.remove(dir, watcher);
        }
        share.stop();
    }

    private synchronized void check() {
        if (!watching) return;
        File f = new File(dir, NAME);
        boolean ready = f.exists();
        long stamp = ready ? f.lastModified() : 0L;
        panel.onReady(ready, stamp);
        if (ready) {
            share.start();
            if (stamp != lastNotifiedStamp) {
                lastNotifiedStamp = stamp;
                if (onHomeReady != null) onHomeReady.run();
            }
        } else {
            lastNotifiedStamp = -1L;
        }
    }
}
