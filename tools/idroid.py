#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""An ADB-like tool for the iOS running inside the iDroid app.

  tools/idroid.py info
  tools/idroid.py ls /private/var/mobile/Media
  tools/idroid.py push notes.txt /private/var/mobile/Media/notes.txt
  tools/idroid.py pull /private/var/mobile/Media/note.txt out.txt
  tools/idroid.py install app.ipa
  tools/idroid.py jobs
  tools/idroid.py tap 500 1200
  tools/idroid.py swipe 590 2300 590 700 300
  tools/idroid.py key home
  tools/idroid.py quick control-center
  tools/idroid.py log -n 100 -f
  tools/idroid.py screencap screen.png
  tools/idroid.py reboot

It reaches the app through `adb forward tcp:27099 localabstract:idroid.bridge`
(BridgeServer.java); file paths are paths in iOS's root, where /private/var/mobile is
the user's home. Tap and swipe take panel pixels (see `info` for the panel size).
IDROID_SERIAL / ANDROID_SERIAL picks the device, ADB the adb program, IDROID_BRIDGE_PORT
the local port.
"""
import json
import os
import socket
import struct
import subprocess
import sys
import time

SOCKET_NAME = "idroid.bridge"
ADB = os.environ.get("ADB") or "adb"
PORT = int(os.environ.get("IDROID_BRIDGE_PORT", "27099"))
SERIAL = None
PANEL = (1179, 2556)


class BridgeError(Exception):
    pass


def run_adb(args, binary=False, check=True):
    cmd = [ADB]
    if SERIAL:
        cmd += ["-s", SERIAL]
    cmd += args
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if check and r.returncode != 0:
        raise BridgeError((r.stderr or r.stdout).decode("utf-8", "replace").strip() or "adb failed")
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def devices():
    out = run_adb(["devices"], check=False)
    found = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            found.append(parts[0])
    return found


def pick_serial():
    global SERIAL
    if SERIAL:
        return
    SERIAL = os.environ.get("IDROID_SERIAL") or os.environ.get("ANDROID_SERIAL")
    if not SERIAL:
        found = devices()
        if not found:
            raise BridgeError("no Android device connected (adb devices is empty)")
        SERIAL = found[0]


def ensure_forward():
    run_adb(["forward", "tcp:%d" % PORT, "localabstract:" + SOCKET_NAME])


def connect():
    ensure_forward()
    try:
        return socket.create_connection(("127.0.0.1", PORT), timeout=15)
    except OSError as e:
        raise BridgeError("cannot reach the iDroid bridge (is the iDroid app running?): %s" % e)


def send_json(sock, obj):
    data = json.dumps(obj).encode("utf-8")
    sock.sendall(struct.pack(">I", len(data)) + data)


def recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(min(1 << 16, n - len(buf)))
        if not chunk:
            raise BridgeError("bridge closed the connection")
        buf += chunk
    return bytes(buf)


def read_json(sock):
    n = struct.unpack(">I", recv_exact(sock, 4))[0]
    if n <= 0 or n > 1 << 20:
        raise BridgeError("bad reply from bridge")
    return json.loads(recv_exact(sock, n).decode("utf-8"))


def call(obj, upload=None):
    with connect() as sock:
        send_json(sock, obj)
        if upload is not None:
            with open(upload, "rb") as f:
                while True:
                    chunk = f.read(1 << 16)
                    if not chunk:
                        break
                    sock.sendall(chunk)
        res = read_json(sock)
        if not res.get("ok"):
            raise BridgeError(res.get("error", "request failed"))
        return res


def call_large(obj, upload=None, timeout=None):
    with connect() as sock:
        if timeout:
            sock.settimeout(timeout)
        send_json(sock, obj)
        if upload is not None:
            with open(upload, "rb") as f:
                while True:
                    chunk = f.read(1 << 16)
                    if not chunk:
                        break
                    sock.sendall(chunk)
        res = read_json(sock)
        if not res.get("ok"):
            raise BridgeError(res.get("error", "request failed"))
        return res


def human(n):
    if n is None:
        return "-"
    n = float(n)
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return ("%d%s" % (n, unit)) if unit == "B" else ("%.1f%s" % (n, unit))
        n /= 1024.0


def format_info(d):
    lines = [
        "device:   %s (%s)" % (d.get("deviceModel"), d.get("deviceName")),
        "system:   %s %s (%s)" % (d.get("system"), d.get("systemVersion"), d.get("systemBuild")),
        "app:      %s (%s)" % (d.get("appVersion"), d.get("appVersionCode")),
        "android:  %s / Android %s (SDK %s)" % (d.get("androidModel"), d.get("androidRelease"), d.get("androidSdk")),
        "installed: %s" % ("yes" if d.get("installed") else "no"),
        "home-ready: %s" % ("yes" if d.get("homeReady") else "no"),
        "panel:    %sx%s, link %s" % (d.get("panelWidth"), d.get("panelHeight"),
                                      "connected" if d.get("panelConnected") else "not connected"),
    ]
    return "\n".join(lines)


def print_jobs(jobs):
    if not jobs:
        print("no install jobs")
        return
    for j in jobs:
        detail = ("  " + j.get("detail", "")) if j.get("detail") else ""
        print("%s  %-10s %s%s" % (j.get("id"), j.get("stage"), j.get("name"), detail))


def cmd_info(args):
    d = call({"op": "info"})
    if "--json" in args:
        print(json.dumps(d, indent=2, ensure_ascii=False))
    else:
        print(format_info(d))


def cmd_ls(args):
    if not args:
        raise BridgeError("usage: idroid ls <path>")
    res = call({"op": "ls", "path": args[0]})
    for e in res["entries"]:
        if e["dir"]:
            print("d %-10s %s/" % ("-", e["name"]))
        else:
            print("- %-10s %s" % (human(e["size"]), e["name"]))


def cmd_stat(args):
    if not args:
        raise BridgeError("usage: idroid stat <path>")
    res = call({"op": "stat", "path": args[0]})
    print("exists: %s\ndir: %s\nsize: %s\nmtime: %s" % (
        res["exists"], res["dir"], res["size"],
        time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(res["mtime"] / 1000.0)) if res["mtime"] else "-"))


def cmd_mkdir(args):
    if not args:
        raise BridgeError("usage: idroid mkdir <path>")
    call({"op": "mkdir", "path": args[0]})


def cmd_rm(args):
    recursive = "-r" in args
    rest = [a for a in args if a != "-r"]
    if len(rest) != 1:
        raise BridgeError("usage: idroid rm [-r] <path>")
    call({"op": "rm", "path": rest[0], "recursive": recursive})


def cmd_push(args):
    if len(args) != 2:
        raise BridgeError("usage: idroid push <local> <remote>")
    local, remote = args
    size = os.path.getsize(local)
    call_large({"op": "push", "path": remote, "name": os.path.basename(local), "size": size},
               upload=local, timeout=600)
    print("pushed %s (%s) -> %s" % (local, human(size), remote))


def cmd_pull(args):
    if len(args) != 2:
        raise BridgeError("usage: idroid pull <remote> <local>")
    remote, local = args
    with connect() as sock:
        sock.settimeout(600)
        send_json(sock, {"op": "pull", "path": remote})
        res = read_json(sock)
        if not res.get("ok"):
            raise BridgeError(res.get("error", "pull failed"))
        size = res["size"]
        with open(local, "wb") as f:
            left = size
            while left > 0:
                chunk = sock.recv(min(1 << 16, left))
                if not chunk:
                    raise BridgeError("bridge closed while pulling")
                f.write(chunk)
                left -= len(chunk)
    print("pulled %s (%s) -> %s" % (remote, human(size), local))


def cmd_install(args):
    if not args:
        raise BridgeError("usage: idroid install <file.ipa> [--no-wait]")
    wait = "--no-wait" not in args
    path = [a for a in args if not a.startswith("--")][0]
    if not os.path.isfile(path):
        raise BridgeError("no such file: %s" % path)
    size = os.path.getsize(path)
    print("uploading %s (%s)..." % (path, human(size)))
    res = call_large({"op": "install", "name": os.path.basename(path), "size": size},
                     upload=path, timeout=900)
    job = res["job"]
    print("install job %s" % job)
    if not wait:
        return
    deadline = time.time() + 240
    last = None
    while time.time() < deadline:
        jobs = call({"op": "jobs"})["jobs"]
        cur = next((j for j in jobs if j["id"] == job), None)
        if cur is None:
            time.sleep(0.5)
            continue
        stage = cur["stage"]
        if stage != last:
            print("  %s%s" % (stage, ("  " + cur["detail"]) if cur.get("detail") else ""), flush=True)
            last = stage
        if stage in ("installed", "restored"):
            print("installed")
            return
        if stage in ("failed", "invalid", "unpack_failed", "interrupted", "unknown"):
            raise BridgeError("install failed (%s): %s" % (stage, cur.get("detail") or ""))
        time.sleep(0.5)
    raise BridgeError("timed out waiting for the install job (check `idroid jobs`)")


def cmd_jobs(args):
    print_jobs(call({"op": "jobs"})["jobs"])


def cmd_quick(args):
    if len(args) != 1:
        names = "network-check orient-lock orient-unlock control-center notification-center assistive-touch settings-wifi settings-location settings-accessibility"
        raise BridgeError("usage: idroid quick <action>  (%s)" % names)
    call({"op": "quick", "action": args[0]})
    print("ok")


def panel_size():
    try:
        d = call({"op": "info"})
        w, h = int(d.get("panelWidth", PANEL[0])), int(d.get("panelHeight", PANEL[1]))
        if w > 0 and h > 0:
            return w, h
    except BridgeError:
        pass
    return PANEL


def norm(x, y, w, h):
    return max(0.0, min(1.0, x / float(w))), max(0.0, min(1.0, y / float(h)))


def cmd_tap(args):
    if len(args) < 2:
        raise BridgeError("usage: idroid tap <x> <y> [hold_ms]")
    w, h = panel_size()
    x, y = norm(float(args[0]), float(args[1]), w, h)
    hold = int(args[2]) if len(args) > 2 else 40
    call({"op": "input", "kind": "tap", "x": x, "y": y, "hold": hold})
    print("tapped %s,%s" % (args[0], args[1]))


def cmd_swipe(args):
    if len(args) < 4:
        raise BridgeError("usage: idroid swipe <x1> <y1> <x2> <y2> [ms]")
    w, h = panel_size()
    x1, y1 = norm(float(args[0]), float(args[1]), w, h)
    x2, y2 = norm(float(args[2]), float(args[3]), w, h)
    ms = int(args[4]) if len(args) > 4 else 300
    call({"op": "input", "kind": "swipe", "x1": x1, "y1": y1, "x2": x2, "y2": y2, "ms": ms})
    print("swiped %s,%s -> %s,%s in %dms" % (args[0], args[1], args[2], args[3], ms))


def cmd_key(args):
    if len(args) != 1:
        raise BridgeError("usage: idroid key <home|power|volup|voldown|return|play|pause|playpause|next|previous|mute>")
    call({"op": "input", "kind": "key", "name": args[0]})
    print("key %s" % args[0])


def cmd_log(args):
    lines = 100
    follow = "-f" in args
    for i, a in enumerate(args):
        if a == "-n" and i + 1 < len(args):
            lines = int(args[i + 1])
    start = -1
    if follow:
        r = call({"op": "log", "max": 1})
        start = r["size"]
    while True:
        req = {"op": "log", "from": start, "max": 1 << 20} if start >= 0 else {"op": "log", "max": 1 << 20}
        r = call(req)
        if start >= 0 and r["size"] < start:
            start = 0
            continue
        data = r["data"]
        if data:
            if start < 0:
                parts = data.splitlines()
                data = "\n".join(parts[-lines:]) + ("\n" if parts else "")
                sys.stdout.write(data)
            else:
                sys.stdout.write(data)
            sys.stdout.flush()
        if not follow:
            break
        start = r["size"]
        time.sleep(0.4)


def cmd_screencap(args):
    out = args[0] if args else "screenshot.png"
    data = run_adb(["exec-out", "screencap", "-p"], binary=True)
    if out == "-":
        sys.stdout.buffer.write(data)
    else:
        with open(out, "wb") as f:
            f.write(data)
        print("saved %s (%s)" % (out, human(len(data))))


def cmd_reboot(args):
    run_adb(["shell", "am force-stop dev.idroid.panel"])
    run_adb(["shell", "am start -n dev.idroid.panel/.MainActivity"])
    print("restarting iDroid (wait for home-ready in `idroid info`)")


def cmd_devices(args):
    out = run_adb(["devices"], check=False)
    print(out.rstrip())
    try:
        pick_serial()
        ensure_forward()
        with connect() as sock:
            send_json(sock, {"op": "ping"})
            res = read_json(sock)
        print("bridge: reachable on %s (version %s)" % (SERIAL, res.get("version")))
    except BridgeError as e:
        print("bridge: %s" % e)


COMMANDS = {
    "info": cmd_info, "ls": cmd_ls, "stat": cmd_stat, "mkdir": cmd_mkdir, "rm": cmd_rm,
    "push": cmd_push, "pull": cmd_pull, "install": cmd_install, "jobs": cmd_jobs,
    "quick": cmd_quick, "tap": cmd_tap, "swipe": cmd_swipe, "key": cmd_key, "log": cmd_log,
    "screencap": cmd_screencap, "reboot": cmd_reboot, "devices": cmd_devices,
}


def main(argv):
    global SERIAL, PORT
    args = list(argv)
    while args and args[0].startswith("-"):
        a = args.pop(0)
        if a in ("-s", "--serial") and args:
            SERIAL = args.pop(0)
        elif a in ("-p", "--port") and args:
            PORT = int(args.pop(0))
        elif a in ("-h", "--help"):
            print(__doc__.split("\n\n")[1])
            return 0
        else:
            raise BridgeError("unknown option: %s" % a)
    if not args:
        print(__doc__.split("\n\n")[1])
        return 2
    cmd = args.pop(0)
    if cmd not in COMMANDS:
        raise BridgeError("unknown command: %s" % cmd)
    if cmd not in ("devices", "reboot"):
        pick_serial()
    COMMANDS[cmd](args)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except BridgeError as e:
        print("error: %s" % e, file=sys.stderr)
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(130)
