// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.FileObserver;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One FileObserver for each directory, shared by everything in the process that watches it.
 * Android's FileObserver keeps one inotify watch for a path: a second observer of the same
 * path takes its events from the first (the watch's descriptor maps to the last observer
 * started), and stopping any of them ends the watch for all. The host bridges' directory has
 * several watchers (HomeReady, MainActivity's HostBridge, Notifications'): with an observer
 * each, brightness levels from iOS never reached the window, and once the activity stopped
 * its bridge, iOS's notifications stopped reaching the shade (seen on a device).
 */
final class DirWatch {
    /** A file in the directory was written or moved in: its name. On the observer's thread. */
    interface Listener {
        void onFile(String name);
    }

    private static final int MASK = FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.CREATE;
    private static final Map<String, DirWatch> watches = new HashMap<>();

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final FileObserver observer;

    @SuppressWarnings("deprecation")  // FileObserver(File, int) is Android 10's
    private DirWatch(String path) {
        observer = new FileObserver(path, MASK) {
            @Override
            public void onEvent(int event, String name) {
                if (name == null) return;
                for (Listener l : listeners) l.onFile(name);
            }
        };
    }

    /** Starts telling `l` of `dir`'s files; the directory's watch starts with its first listener. */
    static synchronized void add(File dir, Listener l) {
        dir.mkdirs();
        String path = dir.getAbsolutePath();
        DirWatch w = watches.get(path);
        if (w == null) {
            w = new DirWatch(path);
            watches.put(path, w);
            w.observer.startWatching();
        }
        w.listeners.addIfAbsent(l);
    }

    /** Stops telling `l`; the directory's watch ends with its last listener. */
    static synchronized void remove(File dir, Listener l) {
        String path = dir.getAbsolutePath();
        DirWatch w = watches.get(path);
        if (w == null) return;
        w.listeners.remove(l);
        if (w.listeners.isEmpty()) {
            w.observer.stopWatching();
            watches.remove(path);
        }
    }
}
