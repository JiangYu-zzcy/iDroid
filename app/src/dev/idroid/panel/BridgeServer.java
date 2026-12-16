// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;

/**
 * The computer's ADB-like connection to the running iOS (tools/idroid.py): a local socket in
 * Android's abstract namespace, reached through
 * `adb forward tcp:27099 localabstract:idroid.bridge`. A request and a reply are a 4-byte
 * big-endian length and a JSON object; the raw payload of push, pull and install follows
 * its header. Input goes through the current PanelLink and needs the app in front.
 */
final class BridgeServer {
    private static final String SOCKET = "idroid.bridge";
    private static final int MAX_JSON = 1 << 20;
    private static final Object startLock = new Object();
    private static boolean started;
    private static volatile PanelLink link;

    private BridgeServer() { }

    static void setLink(PanelLink l) {
        link = l;
    }

    static void start(Context context) {
        final Context app = context.getApplicationContext();
        synchronized (startLock) {
            if (started) return;
            started = true;
            Thread t = new Thread(() -> serve(app), "idroid-bridge");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void serve(Context app) {
        while (true) {
            try (LocalServerSocket server = new LocalServerSocket(SOCKET)) {
                while (true) {
                    LocalSocket client = server.accept();
                    Thread t = new Thread(() -> handle(app, client), "idroid-bridge-client");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (IOException | RuntimeException e) {
                SystemClock.sleep(500);
            }
        }
    }

    private static void handle(Context app, LocalSocket socket) {
        try (LocalSocket s = socket;
             DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16))) {
            while (true) {
                int len;
                try {
                    len = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (len <= 0 || len > MAX_JSON) break;
                byte[] buf = new byte[len];
                in.readFully(buf);
                JSONObject req = new JSONObject(new String(buf, StandardCharsets.UTF_8));
                JSONObject res;
                try {
                    res = dispatch(app, req, in, out);
                } catch (Exception e) {
                    res = new JSONObject();
                    res.put("ok", false);
                    res.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                }
                if (res != null) send(out, res);
                out.flush();
            }
        } catch (Exception ignored) {
            // The tool went away or sent something broken: this connection is over.
        }
    }

    private static void send(DataOutputStream out, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static JSONObject dispatch(Context app, JSONObject req, DataInputStream in, DataOutputStream out)
            throws Exception {
        String op = req.getString("op");
        switch (op) {
            case "ping": return ok().put("version", 1);
            case "info": return info(app);
            case "ls": return ls(app, req);
            case "stat": return stat(app, req);
            case "mkdir": return mkdir(app, req);
            case "rm": return rm(app, req);
            case "push": return push(app, req, in);
            case "pull": return pull(app, req, out);
            case "install": return install(app, req, in);
            case "jobs": return jobs(app);
            case "quick": return quick(app, req);
            case "input": return input(req);
            case "log": return log(app, req);
            default: throw new IOException("unknown op: " + op);
        }
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject info(Context app) throws Exception {
        Device d = Device.current(app);
        JSONObject o = ok();
        o.put("bridge", 1);
        o.put("deviceModel", d.model);
        o.put("deviceName", d.name);
        o.put("system", d.system);
        o.put("systemVersion", d.version);
        o.put("systemBuild", d.build);
        o.put("androidModel", Build.MODEL);
        o.put("androidRelease", Build.VERSION.RELEASE);
        o.put("androidSdk", Build.VERSION.SDK_INT);
        PackageInfo p = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
        o.put("appVersion", p.versionName);
        o.put("appVersionCode", Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode);
        File home = Kernel.home(app);
        o.put("installed", new File(home, "root/sbin/launchd").exists());
        o.put("homeReady", new File(home, "root/private/var/idroid/home-ready").exists());
        o.put("panelConnected", link != null && link.connected());
        int w = d.panelWidth;
        int h = d.aspect > 0 ? Math.round(w / d.aspect) : w;
        if (d == Device.PHONE) {
            SharedPreferences pd = app.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE);
            if (pd.getBoolean(PhoneDisplay.ISLAND, false)) {
                w = 1179;
                h = 2556;
            }
        }
        o.put("panelWidth", w);
        o.put("panelHeight", h);
        return o;
    }

    private static File root(Context app) throws IOException {
        return new File(Kernel.home(app), "root").getCanonicalFile();
    }

    private static File resolve(Context app, String path) throws IOException {
        if (path == null) throw new IOException("missing path");
        File root = root(app);
        String rel = path.startsWith("/") ? path.substring(1) : path;
        File f = new File(root, rel).getCanonicalFile();
        String r = root.getPath(), p = f.getPath();
        if (!p.equals(r) && !p.startsWith(r + File.separator))
            throw new IOException("path is outside the iOS root: " + path);
        return f;
    }

    private static String baseName(String name) throws IOException {
        String n = new File(name == null ? "" : name).getName();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) throw new IOException("bad name");
        return n;
    }

    private static JSONObject ls(Context app, JSONObject req) throws Exception {
        File f = resolve(app, req.getString("path"));
        File[] files = f.listFiles();
        if (files == null) throw new IOException("not a directory: " + req.getString("path"));
        Arrays.sort(files, Comparator.comparing(File::getName));
        JSONArray arr = new JSONArray();
        for (File c : files) {
            JSONObject e = new JSONObject();
            e.put("name", c.getName());
            e.put("dir", c.isDirectory());
            e.put("size", c.isFile() ? c.length() : 0);
            e.put("mtime", c.lastModified());
            arr.put(e);
        }
        return ok().put("entries", arr);
    }

    private static JSONObject stat(Context app, JSONObject req) throws Exception {
        File f = resolve(app, req.getString("path"));
        JSONObject o = ok();
        o.put("exists", f.exists());
        o.put("dir", f.isDirectory());
        o.put("size", f.isFile() ? f.length() : 0);
        o.put("mtime", f.exists() ? f.lastModified() : 0);
        return o;
    }

    private static JSONObject mkdir(Context app, JSONObject req) throws Exception {
        File f = resolve(app, req.getString("path"));
        if (!f.isDirectory() && !f.mkdirs()) throw new IOException("cannot create directory: " + req.getString("path"));
        return ok();
    }

    private static JSONObject rm(Context app, JSONObject req) throws Exception {
        File f = resolve(app, req.getString("path"));
        if (f.equals(root(app))) throw new IOException("refusing to remove the iOS root");
        if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS) && !Files.exists(f.toPath()))
            throw new IOException("no such file: " + req.getString("path"));
        boolean recursive = req.optBoolean("recursive", false);
        if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            String[] kids = f.list();
            if (kids != null && kids.length > 0 && !recursive)
                throw new IOException("directory is not empty (use -r): " + req.getString("path"));
        }
        delete(f, recursive);
        return ok();
    }

    private static void delete(File f, boolean recursive) throws IOException {
        if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            String[] kids = f.list();
            if (kids != null && kids.length > 0) {
                if (!recursive) throw new IOException("directory is not empty: " + f.getName());
                for (String k : kids) delete(new File(f, k), true);
            }
        }
        Files.delete(f.toPath());
    }

    private static JSONObject push(Context app, JSONObject req, DataInputStream in) throws Exception {
        long size = req.getLong("size");
        if (size < 0) throw new IOException("bad size");
        File target = resolve(app, req.getString("path"));
        if (target.isDirectory()) {
            target = new File(target, baseName(req.optString("name", ""))).getCanonicalFile();
            if (!target.getPath().startsWith(root(app).getPath() + File.separator))
                throw new IOException("path is outside the iOS root");
        }
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs()))
            throw new IOException("cannot create directory for " + target.getName());
        File tmp = new File(parent, "." + target.getName() + ".idroid-part");
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
            copy(in, out, size);
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return ok().put("bytes", size);
    }

    private static JSONObject pull(Context app, JSONObject req, DataOutputStream out) throws Exception {
        File f = resolve(app, req.getString("path"));
        if (!f.isFile()) throw new IOException("not a file: " + req.getString("path"));
        long size = f.length();
        send(out, ok().put("size", size));
        out.flush();
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            copy(in, out, size);
        }
        out.flush();
        return null;
    }

    private static JSONObject install(Context app, JSONObject req, DataInputStream in) throws Exception {
        long size = req.getLong("size");
        if (size <= 0) throw new IOException("empty file");
        String name = baseName(req.optString("name", "package.ipa"));
        File tmpDir = new File(app.getFilesDir(), "bridge-tmp");
        if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) throw new IOException("cannot create staging directory");
        File tmp = new File(tmpDir, "upload.ipa");
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
                copy(in, out, size);
            }
            String id = Installer.installLocal(app, tmp, name);
            return ok().put("job", id);
        } finally {
            tmp.delete();
        }
    }

    private static JSONObject jobs(Context app) throws Exception {
        File dir = new File(Kernel.home(app), "root/private/var/idroid/install-jobs");
        File[] files = dir.listFiles();
        JSONArray arr = new JSONArray();
        if (files != null) {
            Arrays.sort(files, Comparator.comparing((File f) -> f.getName()).reversed());
            for (int i = 0; i < files.length && i < 20; i++) {
                File f = files[i];
                if (!f.isFile() || f.length() > 16384) continue;
                String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                String[] p = text.split("\n", -1);
                JSONObject j = new JSONObject();
                j.put("id", f.getName());
                j.put("name", p.length > 0 ? p[0] : "");
                try {
                    j.put("bytes", p.length > 1 ? Long.parseLong(p[1].trim()) : 0);
                } catch (NumberFormatException e) {
                    j.put("bytes", 0);
                }
                j.put("stage", p.length > 2 ? p[2] : "");
                j.put("detail", p.length > 3 ? p[3] : "");
                arr.put(j);
            }
        }
        return ok().put("jobs", arr);
    }

    private static JSONObject quick(Context app, JSONObject req) throws Exception {
        String name = req.getString("action");
        byte cmd;
        switch (name) {
            case "network-check": cmd = 'D'; break;
            case "orient-lock": cmd = 'R'; break;
            case "orient-unlock": cmd = 'r'; break;
            case "control-center": cmd = 'C'; break;
            case "notification-center": cmd = 'N'; break;
            case "assistive-touch": cmd = 'E'; break;
            case "settings-wifi": cmd = 'W'; break;
            case "settings-location": cmd = 'L'; break;
            case "settings-accessibility": cmd = 'A'; break;
            default: throw new IOException("unknown quick action: " + name);
        }
        if (!Installer.quickAction(app, cmd)) throw new IOException("iOS is not running");
        return ok();
    }

    private static JSONObject input(JSONObject req) throws Exception {
        PanelLink l = link;
        if (l == null || !l.connected()) throw new IOException("panel link is not connected (keep iDroid in front)");
        String kind = req.getString("kind");
        if ("key".equals(kind)) {
            String name = req.getString("name");
            int usage;
            boolean keyboard = false;
            switch (name) {
                case "home": usage = PanelLink.USAGE_HOME; break;
                case "power": usage = PanelLink.USAGE_POWER; break;
                case "volup": usage = PanelLink.USAGE_VOLUME_UP; break;
                case "voldown": usage = PanelLink.USAGE_VOLUME_DOWN; break;
                case "return": usage = PanelLink.USAGE_RETURN; keyboard = true; break;
                case "play": usage = PanelLink.USAGE_PLAY; break;
                case "pause": usage = PanelLink.USAGE_PAUSE; break;
                case "playpause": usage = PanelLink.USAGE_PLAY_PAUSE; break;
                case "next": usage = PanelLink.USAGE_NEXT; break;
                case "previous": usage = PanelLink.USAGE_PREVIOUS; break;
                case "mute": usage = PanelLink.USAGE_MUTE; break;
                default: throw new IOException("unknown key: " + name);
            }
            if (keyboard) {
                l.hidKey(PanelLink.PAGE_KEYBOARD, usage, true);
                SystemClock.sleep(30);
                l.hidKey(PanelLink.PAGE_KEYBOARD, usage, false);
            } else {
                l.key(usage, true);
                SystemClock.sleep(30);
                l.key(usage, false);
            }
            return ok();
        }
        if ("tap".equals(kind)) {
            float x = (float) req.getDouble("x"), y = (float) req.getDouble("y");
            long hold = Math.max(0, req.optInt("hold", 40));
            l.touch(System.nanoTime(), 0, PanelLink.DOWN, x, y, false);
            if (hold > 0) SystemClock.sleep(hold);
            l.touch(System.nanoTime(), 0, PanelLink.UP, x, y, false);
            return ok();
        }
        if ("swipe".equals(kind)) {
            float x1 = (float) req.getDouble("x1"), y1 = (float) req.getDouble("y1");
            float x2 = (float) req.getDouble("x2"), y2 = (float) req.getDouble("y2");
            int ms = Math.max(20, req.optInt("ms", 300));
            int steps = Math.max(2, ms / 16);
            l.touch(System.nanoTime(), 0, PanelLink.DOWN, x1, y1, false);
            long start = SystemClock.uptimeMillis();
            for (int i = 1; i <= steps; i++) {
                long due = start + (long) ms * i / steps;
                long wait = due - SystemClock.uptimeMillis();
                if (wait > 0) SystemClock.sleep(wait);
                float t = (float) i / steps;
                l.touch(System.nanoTime(), 0, PanelLink.MOVE, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, false);
            }
            l.touch(System.nanoTime(), 0, PanelLink.UP, x2, y2, false);
            return ok();
        }
        throw new IOException("unknown input kind: " + kind);
    }

    private static JSONObject log(Context app, JSONObject req) throws Exception {
        File file = new File(Kernel.home(app).getParentFile(), "ikernel.log");
        if (!file.isFile()) throw new IOException("no ikernel.log");
        long size = file.length();
        long from = req.optLong("from", -1);
        long max = Math.max(1024, Math.min(req.optLong("max", 65536), 1 << 20));
        long start = from >= 0 ? Math.max(0, Math.min(from, size)) : Math.max(0, size - max);
        int n = (int) Math.min(size - start, max);
        byte[] b = new byte[n];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            raf.readFully(b);
        }
        JSONObject o = ok();
        o.put("size", size);
        o.put("offset", start);
        o.put("data", new String(b, StandardCharsets.UTF_8));
        return o;
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new EOFException("connection closed with " + left + " bytes left");
            out.write(buf, 0, n);
            left -= n;
        }
    }
}
