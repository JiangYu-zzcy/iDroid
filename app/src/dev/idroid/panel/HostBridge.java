// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The app's end of the host bridges in iOS's userland (guest/hostd, which has the protocol):
 * small files in /private/var/idroid in the root. What iOS writes there is seen at once
 * (inotify) and goes to the handler registered for its name; what the app writes there
 * (write) the daemon picks up within a second. Runs while the screen is shown.
 */
final class HostBridge {
    private static final String TAG = "iDroid";

    /** A file from iOS: its text, one line. Called on the observer's thread. */
    interface Handler {
        void onText(String text);
    }

    private final File dir;
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final DirWatch.Listener deliverer = this::deliver;
    private boolean watching;

    HostBridge(Context c) {
        dir = new File(Kernel.home(c), "root/private/var/idroid");
    }

    /** Hands kIDHostDir/name's text to `handler` whenever iOS writes it. */
    void on(String name, Handler handler) {
        handlers.put(name, handler);
    }

    synchronized void start() {
        if (watching) return;
        watching = true;
        DirWatch.add(dir, deliverer);
        // What iOS said while nobody watched.
        for (String name : handlers.keySet()) deliver(name);
    }

    synchronized void stop() {
        if (!watching) return;
        watching = false;
        DirWatch.remove(dir, deliverer);
    }

    /** Replaces kIDHostDir/name with `text` whole, for the daemon; nothing if it has that. */
    void write(String name, String text) {
        File file = new File(dir, name), fresh = new File(dir, name + ".app");
        if (text.equals(read(file))) return;
        try {
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(fresh)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            if (!fresh.renameTo(file)) throw new IOException("cannot put " + file + " in place");
        } catch (IOException e) {
            Log.w(TAG, "host bridge: cannot write " + name, e);
        }
    }

    /** kIDHostDir/name's text as it is now; null if there is none. */
    String read(String name) {
        String text = read(new File(dir, name));
        return text == null ? null : record(text);
    }

    /**
     * The text without the line ends after its last record. Not trim(): a record's last field
     * may be empty, and its tab before the newline is part of it (an untitled timer).
     */
    static String record(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) end--;
        return text.substring(0, end);
    }

    private void deliver(String name) {
        Handler h = handlers.get(name);
        if (h == null) return;
        String text = read(new File(dir, name));
        if (text == null) return;
        try {
            h.onText(record(text));
        } catch (RuntimeException e) {
            Log.w(TAG, "host bridge: " + name + ": " + text, e);
        }
    }

    private static String read(File f) {
        if (f.length() > 1 << 16) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            for (int r; n < b.length && (r = in.read(b, n, b.length - n)) > 0; ) n += r;
            return new String(b, 0, n, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
