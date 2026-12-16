#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Present the iOS running inside iDroid as an Apple mobile device to desktop tools.

An ordinary Android phone cannot change its USB descriptors, so Windows' Apple Mobile
Device Service still sees an Android device when the phone is plugged in.  This bridge
instead speaks the network side of Apple's device protocols on the computer:

  * mDNS/DNS-SD advertises _apple-mobdev2._tcp (the service iPhone Wi-Fi sync uses).
  * TCP 62078 answers the lockdownd property-list protocol with the iDroid device identity
    read from the running app over tools/idroid.py's ADB bridge.
  * An optional usbmuxd-compatible listener (--usbmuxd-port) lists the same device and
    forwards Connect requests to lockdownd/services for tools configured to use it.

It is experimental: tools that insist on a real USB connection or on a paired TLS session
will not accept an unencrypted session.  Start it while iDroid is running and on the same
network as the computer, then let the phone app's ADB bridge be reachable:

    python tools/idroid_ios_bridge.py --check
    python tools/idroid_ios_bridge.py
"""
import argparse
import hashlib
import json
import os
import plistlib
import select
import socket
import socketserver
import struct
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

MDNS_ADDR = "224.0.0.251"
MDNS_PORT = 5353
LOCKDOWN_PORT = 62078
MOBDEV2 = "_apple-mobdev2._tcp.local."
QTYPE_A, QTYPE_PTR, QTYPE_TXT, QTYPE_SRV, QTYPE_ANY = 1, 12, 16, 33, 255


def _import_bridge():
    import idroid as bridge  # tools/idroid.py
    return bridge


def read_bridge_info(serial=None):
    """The running app's info reply, or None with a reason."""
    try:
        bridge = _import_bridge()
        if serial:
            bridge.SERIAL = serial
        else:
            bridge.pick_serial()
        return bridge.call({"op": "info"})
    except Exception as e:  # bridge absent, adb absent, app not running
        return {"__error__": str(e)}


def device_identity(serial=None):
    info = read_bridge_info(serial)
    err = info.get("__error__")
    if err:
        # Keep enough identity for checking the protocol without a phone attached.
        info = {"deviceModel": "iPhone15,4", "system": "iOS", "systemVersion": "27.2.1",
                "systemBuild": "24B156", "deviceName": "iDroid", "homeReady": False}
    model = info.get("deviceModel") or "iPhone15,4"
    version = info.get("systemVersion") or "27.2.1"
    build = info.get("systemBuild") or "24B156"
    serial_number = "F2LXJ0NN0D27"
    digest = hashlib.sha1(("iDroid:" + serial_number + ":" + model).encode()).hexdigest().upper()
    mac = "02:D2:7A:00:00:01"
    values = {
        "DeviceClass": "iPhone",
        "DeviceName": info.get("deviceName") or "iDroid",
        "ProductName": "iPhone OS",
        "ProductType": model,
        "ProductVersion": version,
        "BuildVersion": build,
        "ModelNumber": "MPUX3",
        "SerialNumber": serial_number,
        "UniqueDeviceID": digest,
        "UniqueChipID": 0x001A2B3C4D5E6F70,
        "CPUArchitecture": "arm64e",
        "HardwareModel": "D37AP" if model.startswith("iPhone15") else "D27AP",
        "BoardId": 0x0E,
        "WiFiAddress": mac,
        "BluetoothAddress": "02:D2:7A:00:00:02",
        "EthernetAddress": "02:D2:7A:00:00:03",
        "InternationalMobileEquipmentIdentity": "",
        "MobileEquipmentIdentifier": "",
        "ActivationState": "Activated",
        "PasswordProtected": False,
        "TimeZoneOffsetFromUTC": 28800,
        "RegionInfo": "CH/A",
        "Language": "zh",
        "Locale": "zh_CN",
        "SIMStatus": "kCTSIMSupportSIMStatusNotInserted",
        "CarrierBundleInfoArray": [],
        "DevicePublicKey": b"",
        "BridgeError": err or "",
    }
    return values, info


def plist_bytes(obj):
    return plistlib.dumps(obj, fmt=plistlib.FMT_XML)


class LockdownServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, addr, values, verbose=False):
        super().__init__(addr, LockdownHandler)
        self.values = values
        self.verbose = verbose
        self.services = {}  # identifier -> (listener, port, thread)
        self.services_lock = threading.Lock()
        self.usbmuxd = None
        self.session_id = "IDROID-" + hashlib.sha1(str(time.time()).encode()).hexdigest()[:16].upper()

    def port_of(self, identifier):
        with self.services_lock:
            if identifier in self.services:
                return self.services[identifier][1]
            listener = ServiceListener(("0.0.0.0", 0), identifier, self.verbose, self.values)
            port = listener.server_address[1]
            if self.usbmuxd is not None:
                self.usbmuxd.register_port(port)
            thread = threading.Thread(target=listener.serve_forever, daemon=True)
            thread.start()
            self.services[identifier] = (listener, port, thread)
            return port

    def shutdown_services(self):
        with self.services_lock:
            for listener, _, _ in self.services.values():
                listener.shutdown()
                listener.server_close()
            self.services.clear()


class ServiceListener(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, addr, identifier, verbose=False, values=None):
        self.identifier = identifier
        self.verbose = verbose
        self.values = values or {}
        super().__init__(addr, ServiceHandler)


def recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return bytes(buf)


class LockdownHandler(socketserver.BaseRequestHandler):
    def _send(self, obj):
        data = plist_bytes(obj)
        self.request.sendall(struct.pack(">I", len(data)) + data)

    def handle(self):
        server = self.server
        if server.verbose:
            print("[lockdown] connection from", self.client_address, flush=True)
        try:
            while True:
                header = recv_exact(self.request, 4)
                if not header:
                    return
                length = struct.unpack(">I", header)[0]
                if length == 0 or length > 8 << 20:
                    return
                payload = recv_exact(self.request, length)
                if payload is None:
                    return
                try:
                    req = plistlib.loads(payload)
                except Exception:
                    return
                if not isinstance(req, dict):
                    return
                reply = self.dispatch(req)
                if server.verbose:
                    print("[lockdown]", req.get("Request"), "->",
                          "Error" in reply and reply.get("Error") or "ok", flush=True)
                self._send(reply)
        except (OSError, ValueError):
            return

    def dispatch(self, req):
        server = self.server
        request = req.get("Request")
        if request == "QueryType":
            return {"Request": "QueryType", "Type": "com.apple.mobile.lockdown"}
        if request == "GetValue":
            key = req.get("Key")
            if key is None:
                return {"Request": "GetValue", "Value": dict(server.values)}
            if key in server.values:
                return {"Request": "GetValue", "Key": key, "Value": server.values[key]}
            return {"Request": "GetValue", "Key": key, "Error": "MissingValue"}
        if request in ("SetValue", "Pair", "ValidatePair", "Unpair"):
            reply = {"Request": request}
            if request == "Pair":
                record = req.get("PairRecord") or {}
                for k in ("DeviceCertificate", "HostCertificate", "RootCertificate"):
                    if k in record:
                        reply[k] = record[k]
                reply["EscrowBag"] = b"\x00" * 32
            return reply
        if request == "StartSession":
            return {"Request": "StartSession", "SessionID": server.session_id,
                    "EnableSessionSSL": False}
        if request == "StopSession":
            return {"Request": "StopSession"}
        if request == "EnableService" or request == "StartService":
            identifier = req.get("Service") or ""
            port = server.port_of(identifier)
            return {"Request": request, "Service": identifier, "Port": port,
                    "EnableServiceSSL": False}
        return {"Request": request, "Error": "InvalidRequest"}


# ---- mDNS responder for _apple-mobdev2._tcp -------------------------------------------

def encode_dns_name(name):
    if not name.endswith("."):
        name += "."
    out = bytearray()
    for label in name[:-1].split("."):
        b = label.encode("utf-8")
        out.append(len(b))
        out += b
    out.append(0)
    return bytes(out)


def build_rr(name, rtype, ttl, rdata, flush=False):
    cls = 0x8001 if flush else 0x0001
    return encode_dns_name(name) + struct.pack("!HHIH", rtype, cls, ttl, len(rdata)) + rdata


def build_mdns_response(instance, host, addresses, port, values):
    udid = values["UniqueDeviceID"]
    txt = {"deviceid": udid, "srcvers": values["ProductVersion"],
           "model": values["ProductType"], "flags": "0x2"}
    txt_rdata = b"".join(bytes([len(k + "=" + v)]) + (k + "=" + v).encode() for k, v in txt.items())
    service = MOBDEV2
    instance_fqdn = instance + "." + service
    answers = [
        build_rr(service, QTYPE_PTR, 120, encode_dns_name(instance_fqdn)),
        build_rr(instance_fqdn, QTYPE_SRV, 120,
                 struct.pack("!HHH", 0, 0, port) + encode_dns_name(host + ".local."), flush=True),
        build_rr(instance_fqdn, QTYPE_TXT, 120, txt_rdata, flush=True),
    ]
    additionals = [build_rr(host + ".local.", QTYPE_A, 120, socket.inet_aton(a), flush=True)
                   for a in addresses]
    header = struct.pack("!HHHHHH", 0, 0x8400, 0, len(answers), 0, len(additionals))
    return header + b"".join(answers) + b"".join(additionals)


def parse_mdns_question_names(packet):
    if len(packet) < 12:
        return []
    qd = struct.unpack("!H", packet[4:6])[0]
    off = 12
    names = []
    for _ in range(min(qd, 32)):
        labels = []
        while off < len(packet):
            n = packet[off]
            off += 1
            if n == 0:
                break
            if n & 0xC0:
                off += 1
                break
            labels.append(packet[off:off + n].decode("ascii", "replace"))
            off += n
        if off + 4 > len(packet):
            break
        qtype, _qclass = struct.unpack("!HH", packet[off:off + 4])
        off += 4
        names.append((".".join(labels).lower() + ".", qtype))
    return names


def local_ipv4_addresses():
    found = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in found:
                found.append(ip)
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if not ip.startswith("127.") and ip not in found:
            found.append(ip)
    except OSError:
        pass
    return found or ["127.0.0.1"]


class MdnsResponder(threading.Thread):
    def __init__(self, instance, port, values, verbose=False):
        super().__init__(daemon=True)
        self.instance = instance
        self.host = socket.gethostname().split(".")[0] or "idroid"
        self.addresses = local_ipv4_addresses()
        self.port = port
        self.values = values
        self.verbose = verbose
        self.stop_event = threading.Event()
        self.sock = None

    def run(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("", MDNS_PORT))
            try:
                mreq = socket.inet_aton(MDNS_ADDR) + socket.inet_aton("0.0.0.0")
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
            except OSError:
                pass
            sock.settimeout(0.5)
        except OSError:
            # Another Bonjour responder owns 5353: still try announcements from an
            # ephemeral port so passive listeners can see us.
            sock.bind(("", 0))
            sock.settimeout(0.5)
        self.sock = sock
        packet = build_mdns_response(self.instance, self.host, self.addresses, self.port, self.values)
        for _ in range(3):
            try:
                sock.sendto(packet, (MDNS_ADDR, MDNS_PORT))
            except OSError:
                pass
            time.sleep(0.3)
        instance_fqdn = (self.instance + "." + MOBDEV2).lower()
        service_fqdn = MOBDEV2
        while not self.stop_event.is_set():
            try:
                data, addr = sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                flags = struct.unpack("!H", data[2:4])[0]
            except struct.error:
                continue
            if flags & 0x8000:
                continue
            questions = parse_mdns_question_names(data)
            if not questions:
                continue
            for name, qtype in questions:
                if name in (service_fqdn, instance_fqdn) or name == self.host + ".local.":
                    try:
                        sock.sendto(packet, (MDNS_ADDR, MDNS_PORT))
                        if addr[1] != MDNS_PORT:
                            sock.sendto(packet, addr)
                    except OSError:
                        pass
                    break
        try:
            goodbye = build_mdns_response(self.instance, self.host, self.addresses,
                                          self.port, self.values)
            sock.sendto(goodbye[:12] + goodbye[12:], (MDNS_ADDR, MDNS_PORT))
        except OSError:
            pass
        sock.close()


# ---- optional usbmuxd-compatible server ------------------------------------------------

class UsbmuxdServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, addr, values, lockdown_port, verbose=False):
        self.values = values
        self.lockdown_port = lockdown_port
        self.verbose = verbose
        self.known_ports = {lockdown_port, 62078}
        super().__init__(addr, UsbmuxdHandler)

    def register_port(self, port):
        self.known_ports.add(port)


class UsbmuxdHandler(socketserver.BaseRequestHandler):
    def _send(self, obj):
        data = plist_bytes(obj)
        self.request.sendall(struct.pack("<I", len(data)) + data)

    def _recv(self):
        header = recv_exact(self.request, 4)
        if not header:
            return None
        length = struct.unpack("<I", header)[0]
        if length == 0 or length > 1 << 20:
            return None
        payload = recv_exact(self.request, length)
        if payload is None:
            return None
        try:
            return plistlib.loads(payload)
        except Exception:
            return None

    def _device(self):
        v = self.server.values
        return {
            "MessageType": "Attached",
            "DeviceID": 1,
            "Properties": {
                "DeviceID": 1,
                "MessageType": "Attached",
                "ProductID": 0x12A8,
                "SerialNumber": v["UniqueDeviceID"],
                "ConnectionType": "Network",
                "LocationID": 1,
                "DeviceClass": "iPhone",
                "ProductType": v["ProductType"],
                "ProductVersion": v["ProductVersion"],
            },
        }

    def handle(self):
        server = self.server
        if server.verbose:
            print("[usbmuxd] connection from", self.client_address, flush=True)
        try:
            while True:
                req = self._recv()
                if not isinstance(req, dict):
                    return
                msg = req.get("MessageType")
                if msg == "ListDevices":
                    self._send({"MessageType": "ListDevices", "DeviceList": [self._device()]})
                elif msg == "Listen":
                    self._send({"MessageType": "Result", "Number": 0})
                    self._send(self._device())
                elif msg == "ReadPairRecord":
                    host_id = "IDROID-HOST-" + server.values["UniqueDeviceID"][:8]
                    record = {
                        "DeviceCertificate": b"IDROID-DEVICE-CERT",
                        "HostCertificate": b"IDROID-HOST-CERT",
                        "RootCertificate": b"IDROID-ROOT-CERT",
                        "RootPrivateKey": b"IDROID-ROOT-KEY",
                        "HostPrivateKey": b"IDROID-HOST-KEY",
                        "HostID": host_id,
                        "SystemBUID": "IDROID-BUID-0001",
                        "EscrowBag": b"\x00" * 32,
                    }
                    self._send({"MessageType": "Result", "Number": 0,
                                "PairRecordData": plist_bytes(record)})
                elif msg == "SavePairRecord":
                    self._send({"MessageType": "Result", "Number": 0})
                elif msg == "Connect":
                    raw_port = int(req.get("PortNumber") or 0)
                    port = raw_port
                    candidates = {raw_port, socket.ntohs(raw_port & 0xFFFF)}
                    known = server.known_ports | {server.lockdown_port}
                    match = next((p for p in candidates if p in known), None)
                    if match is None:
                        match = socket.ntohs(raw_port & 0xFFFF)
                    self._send({"MessageType": "Result", "Number": 0})
                    try:
                        upstream = socket.create_connection(("127.0.0.1", match), timeout=5)
                    except OSError:
                        return
                    self._relay(upstream)
                    return
                elif msg == "ReadBUID":
                    self._send({"MessageType": "Result", "Number": 0, "BUID": "IDROID-BUID-0001"})
                else:
                    self._send({"MessageType": "Result", "Number": 1})
        except OSError:
            return

    def _relay(self, upstream):
        sockets = [self.request, upstream]
        try:
            while True:
                readable, _, _ = select.select(sockets, [], [], 60)
                if not readable:
                    break
                for s in readable:
                    data = s.recv(65536)
                    if not data:
                        return
                    (upstream if s is self.request else self.request).sendall(data)
        finally:
            try:
                upstream.close()
            except OSError:
                pass



# ---- AFC (Apple File Conduit) over the ADB bridge -------------------------------------
#
# The service exposes the iPhone's user media directory (/private/var/mobile/Media) as "/",
# which is the root desktop iOS file tools expect from com.apple.afc. Reads and writes go
# through tools/idroid.py's bridge operations so no path of the Android host is exposed.

AFC_MAGIC = b"CFA6LPAA"
AFC_HEADER = 40
AFC_OP_STATUS = 1
AFC_OP_DATA = 2
AFC_OP_READ_DIR = 3
AFC_OP_READ_FILE = 4
AFC_OP_WRITE_FILE = 5
AFC_OP_TRUNCATE = 7
AFC_OP_REMOVE_PATH = 8
AFC_OP_MAKE_DIR = 9
AFC_OP_GET_FILE_INFO = 10
AFC_OP_GET_DEVINFO = 11
AFC_OP_FILE_OPEN = 13
AFC_OP_FILE_OPEN_RES = 14
AFC_OP_FILE_READ = 15
AFC_OP_FILE_WRITE = 16
AFC_OP_FILE_SEEK = 17
AFC_OP_FILE_TELL = 18
AFC_OP_FILE_TELL_RES = 19
AFC_OP_FILE_CLOSE = 20
AFC_OP_FILE_SET_SIZE = 21
AFC_OP_GET_CON_INFO = 22
AFC_OP_SET_CON_OPTIONS = 23
AFC_OP_RENAME_PATH = 24
AFC_OP_SET_FS_BS = 25
AFC_OP_SET_SOCKET_BS = 26
AFC_OP_FILE_LOCK = 27
AFC_OP_MAKE_LINK = 28
AFC_OP_REMOVE_PATH_AND_CONTENTS = 34

AFC_E_SUCCESS = 0
AFC_E_OP_HEADER_INVALID = 2
AFC_E_READ_ERROR = 4
AFC_E_WRITE_ERROR = 5
AFC_E_INVALID_ARG = 7
AFC_E_OBJECT_NOT_FOUND = 8
AFC_E_OBJECT_IS_DIR = 9
AFC_E_PERM_DENIED = 10
AFC_E_OP_NOT_SUPPORTED = 15
AFC_E_OBJECT_EXISTS = 16
AFC_E_IO_ERROR = 20

AFC_MEDIA_ROOT = "/private/var/mobile/Media"


def _bridge():
    return _import_bridge()


def _bridge_call(obj):
    bridge = _bridge()
    return bridge.call(obj)


def _bridge_pull(path):
    bridge = _bridge()
    with bridge.connect() as sock:
        sock.settimeout(600)
        bridge.send_json(sock, {"op": "pull", "path": path})
        res = bridge.read_json(sock)
        if not res.get("ok"):
            raise RuntimeError(res.get("error", "pull failed"))
        size = int(res["size"])
        out = bytearray()
        while len(out) < size:
            chunk = sock.recv(min(1 << 16, size - len(out)))
            if not chunk:
                raise RuntimeError("bridge closed while pulling")
            out += chunk
        return bytes(out)


def _bridge_push(path, data):
    bridge = _bridge()
    with bridge.connect() as sock:
        sock.settimeout(600)
        bridge.send_json(sock, {"op": "push", "path": path, "name": os.path.basename(path),
                                "size": len(data)})
        sock.sendall(data)
        res = bridge.read_json(sock)
        if not res.get("ok"):
            raise RuntimeError(res.get("error", "push failed"))
        return int(res.get("bytes", len(data)))


def _afc_path(value):
    """The bridge path for an AFC path; rejects parent references."""
    if not isinstance(value, str):
        return None
    parts = [p for p in value.replace("\\", "/").split("/") if p not in ("", ".")]
    if any(p == ".." for p in parts):
        return None
    return AFC_MEDIA_ROOT + ("/" + "/".join(parts) if parts else "")


class AfcConnection:
    def __init__(self, request, server):
        self.sock = request
        self.server = server
        self.handles = {}
        self.next_handle = 1

    @staticmethod
    def recv_exact(sock, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = sock.recv(n - len(buf))
            if not chunk:
                return None
            buf += chunk
        return bytes(buf)

    def send_packet(self, op, data=b"", packet_num=0):
        header = AFC_MAGIC + struct.pack("<QQQQ", AFC_HEADER + len(data), AFC_HEADER + len(data),
                                         packet_num, op)
        self.sock.sendall(header + data)

    def status(self, code, packet_num=0):
        self.send_packet(AFC_OP_STATUS, struct.pack("<Q", code), packet_num)

    def data(self, payload, packet_num=0):
        self.send_packet(AFC_OP_DATA, payload, packet_num)

    def ok(self, packet_num=0):
        self.status(AFC_E_SUCCESS, packet_num)

    def loop(self):
        while True:
            header = self.recv_exact(self.sock, AFC_HEADER)
            if header is None:
                return
            if header[:8] != AFC_MAGIC:
                return
            entire, this_len, packet_num, op = struct.unpack("<QQQQ", header[8:])
            if entire < AFC_HEADER or this_len < AFC_HEADER or this_len > entire or entire > (256 << 20):
                return
            body = self.recv_exact(self.sock, entire - AFC_HEADER) or b""
            data_len = this_len - AFC_HEADER
            if data_len > len(body):
                return
            cmd_data = body[:data_len]
            payload = body[data_len:]
            try:
                self.dispatch(op, packet_num, cmd_data, payload)
            except Exception:
                self.status(AFC_E_IO_ERROR, packet_num)

    def dispatch(self, op, pkt, data, payload):
        if op == AFC_OP_GET_DEVINFO:
            values = self.server.values
            pairs = [
                "Model", values.get("ProductType", "iPhone"),
                "FSTotalBytes", "68719476736",
                "FSFreeBytes", "34359738368",
                "FSBlockSize", "4096",
                "DeviceClass", values.get("DeviceClass", "iPhone"),
            ]
            self.data(("\0".join(pairs) + "\0").encode(), pkt)
            return
        if op == AFC_OP_GET_CON_INFO:
            pairs = ["Version", "3", "DeviceID", "1", "FamilyID", "0"]
            self.data(("\0".join(pairs) + "\0").encode(), pkt)
            return
        if op in (AFC_OP_SET_CON_OPTIONS, AFC_OP_SET_FS_BS, AFC_OP_SET_SOCKET_BS,
                  AFC_OP_FILE_LOCK, AFC_OP_FILE_SET_SIZE):
            if op == AFC_OP_FILE_SET_SIZE and len(data) >= 16:
                handle, size = struct.unpack("<QQ", data[:16])
                item = self.handles.get(handle)
                if item is not None:
                    want = int(size)
                    if want < len(item["data"]):
                        item["data"] = item["data"][:want]
                    elif want > len(item["data"]):
                        item["data"] += b"\0" * (want - len(item["data"]))
                    item["dirty"] = True
            self.ok(pkt)
            return
        if op == AFC_OP_READ_DIR:
            path = data.split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                res = _bridge_call({"op": "ls", "path": bpath})
            except Exception:
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
                return
            names = [e.get("name", "") for e in res.get("entries", []) if e.get("name")]
            self.data(("\0".join(names) + ("\0" if names else "")).encode("utf-8"), pkt)
            return
        if op == AFC_OP_GET_FILE_INFO:
            path = data.split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                res = _bridge_call({"op": "stat", "path": bpath})
            except Exception:
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
                return
            if not res.get("exists"):
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
                return
            is_dir = bool(res.get("dir"))
            mtime = int(res.get("mtime", 0)) // 1000
            pairs = [
                "st_size", "0" if is_dir else str(int(res.get("size", 0))),
                "st_ifmt", "S_IFDIR" if is_dir else "S_IFREG",
                "st_mtime", str(mtime),
                "st_birthtime", str(mtime),
                "st_nlink", "2" if is_dir else "1",
            ]
            self.data(("\0".join(pairs) + "\0").encode(), pkt)
            return
        if op == AFC_OP_MAKE_DIR:
            path = data.split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                _bridge_call({"op": "mkdir", "path": bpath})
                self.ok(pkt)
            except Exception:
                self.status(AFC_E_OBJECT_EXISTS, pkt)
            return
        if op == AFC_OP_REMOVE_PATH:
            path = data.split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None or bpath == AFC_MEDIA_ROOT:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                _bridge_call({"op": "rm", "path": bpath, "recursive": False})
                self.ok(pkt)
            except Exception:
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
            return
        if op == AFC_OP_REMOVE_PATH_AND_CONTENTS:
            path = data.split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None or bpath == AFC_MEDIA_ROOT:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                _bridge_call({"op": "rm", "path": bpath, "recursive": True})
                self.ok(pkt)
            except Exception:
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
            return
        if op == AFC_OP_RENAME_PATH:
            parts = data.split(b"\0")
            if len(parts) < 2:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            src = _afc_path(parts[0].decode("utf-8", "replace"))
            dst = _afc_path(parts[1].decode("utf-8", "replace"))
            if not src or not dst:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                st = _bridge_call({"op": "stat", "path": src})
                if not st.get("exists") or st.get("dir"):
                    self.status(AFC_E_OP_NOT_SUPPORTED, pkt)
                    return
                blob = _bridge_pull(src)
                _bridge_push(dst, blob)
                _bridge_call({"op": "rm", "path": src, "recursive": False})
                self.ok(pkt)
            except Exception:
                self.status(AFC_E_IO_ERROR, pkt)
            return
        if op == AFC_OP_FILE_OPEN:
            if len(data) < 9:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            mode = struct.unpack("<Q", data[:8])[0]
            path = data[8:].split(b"\0", 1)[0].decode("utf-8", "replace")
            bpath = _afc_path(path)
            if bpath is None:
                self.status(AFC_E_PERM_DENIED, pkt)
                return
            try:
                st = _bridge_call({"op": "stat", "path": bpath})
            except Exception:
                self.status(AFC_E_OBJECT_NOT_FOUND, pkt)
                return
            if st.get("dir"):
                self.status(AFC_E_OBJECT_IS_DIR, pkt)
                return
            write_mode = mode not in (1, 0)  # AFC_FOPEN_RDONLY = 1
            try:
                blob = _bridge_pull(bpath) if st.get("exists") else b""
            except Exception:
                blob = b""
            handle = self.next_handle
            self.next_handle += 1
            self.handles[handle] = {"path": bpath, "data": bytearray(blob), "offset": 0,
                                    "write": write_mode, "dirty": not st.get("exists") and write_mode}
            self.send_packet(AFC_OP_FILE_OPEN_RES, struct.pack("<Q", handle), pkt)
            return
        if op == AFC_OP_FILE_READ:
            if len(data) < 16:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            handle, length = struct.unpack("<QQ", data[:16])
            item = self.handles.get(handle)
            if item is None:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            start = item["offset"]
            chunk = bytes(item["data"][start:start + length])
            item["offset"] = start + len(chunk)
            self.data(chunk, pkt)
            return
        if op == AFC_OP_FILE_WRITE:
            if len(data) < 8:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            handle = struct.unpack("<Q", data[:8])[0]
            item = self.handles.get(handle)
            if item is None:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            start = item["offset"]
            if start > len(item["data"]):
                item["data"] += b"\0" * (start - len(item["data"]))
            item["data"][start:start + len(payload)] = payload
            item["offset"] = start + len(payload)
            item["dirty"] = True
            self.ok(pkt)
            return
        if op == AFC_OP_FILE_SEEK:
            if len(data) < 24:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            handle, offset, whence = struct.unpack("<QQQ", data[:24])
            item = self.handles.get(handle)
            if item is None:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            base = 0 if whence == 0 else (len(item["data"]) if whence == 2 else item["offset"])
            item["offset"] = max(0, min(len(item["data"]), base + offset))
            self.ok(pkt)
            return
        if op == AFC_OP_FILE_TELL:
            if len(data) < 8:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            handle = struct.unpack("<Q", data[:8])[0]
            item = self.handles.get(handle)
            if item is None:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            self.send_packet(AFC_OP_FILE_TELL_RES, struct.pack("<Q", item["offset"]), pkt)
            return
        if op == AFC_OP_FILE_CLOSE:
            if len(data) < 8:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            handle = struct.unpack("<Q", data[:8])[0]
            item = self.handles.pop(handle, None)
            if item is None:
                self.status(AFC_E_INVALID_ARG, pkt)
                return
            try:
                if item.get("dirty"):
                    _bridge_push(item["path"], bytes(item["data"]))
                self.ok(pkt)
            except Exception:
                self.status(AFC_E_WRITE_ERROR, pkt)
            return
        if op in (AFC_OP_READ_FILE, AFC_OP_WRITE_FILE, AFC_OP_TRUNCATE, AFC_OP_MAKE_LINK):
            self.status(AFC_E_OP_NOT_SUPPORTED, pkt)
            return
        self.status(AFC_E_OP_NOT_SUPPORTED, pkt)


def serve_afc(request, server):
    AfcConnection(request, server).loop()

class ServiceHandler(socketserver.BaseRequestHandler):
    def handle(self):
        # Unknown services: accept and wait briefly for input, then close. The notification
        # proxy keeps its connection open and acknowledges plist commands; AFC serves files.
        request = self.request
        server = self.server
        try:
            request.settimeout(None if server.identifier == "com.apple.afc" else 10)
            if server.identifier == "com.apple.afc":
                serve_afc(request, server)
                return
            if server.identifier == "com.apple.mobile.notification_proxy":
                while True:
                    header = recv_exact(request, 4)
                    if not header:
                        break
                    length = struct.unpack(">I", header)[0]
                    if length == 0 or length > 1 << 20:
                        break
                    payload = recv_exact(request, length)
                    if not payload:
                        break
                    try:
                        plistlib.loads(payload)
                    except Exception:
                        continue
                    data = plist_bytes({"Command": "Received"})
                    request.sendall(struct.pack(">I", len(data)) + data)
            else:
                while request.recv(4096):
                    pass
        except (OSError, TimeoutError):
            pass
        finally:
            try:
                request.close()
            except OSError:
                pass


def run_check(lockdown_port, usbmuxd_port=None, verbose=False):
    """Start the servers on loopback/ephemeral ports and exercise their protocols."""
    values, _ = device_identity(None)
    # Use an ephemeral port so --check never collides with a running bridge.
    lockdown = LockdownServer(("127.0.0.1", 0), values, verbose)
    port = lockdown.server_address[1]
    threading.Thread(target=lockdown.serve_forever, daemon=True).start()
    try:
        def request(sock, obj):
            data = plist_bytes(obj)
            sock.sendall(struct.pack(">I", len(data)) + data)
            header = recv_exact(sock, 4)
            length = struct.unpack(">I", header)[0]
            return plistlib.loads(recv_exact(sock, length))

        with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
            assert request(s, {"Request": "QueryType"})["Type"] == "com.apple.mobile.lockdown"
            value = request(s, {"Request": "GetValue", "Key": "ProductType"})
            assert value["Value"] == values["ProductType"], value
            start = request(s, {"Request": "StartSession", "HostID": "check"})
            assert start["SessionID"] and start["EnableSessionSSL"] is False
            pair = request(s, {"Request": "Pair", "PairRecord": {"HostCertificate": b"x"}})
            assert pair["Request"] == "Pair"
            service = request(s, {"Request": "EnableService", "Service": "com.apple.afc"})
            assert service["Port"] > 0
        listener = socket.create_connection(("127.0.0.1", port), timeout=5)
        listener.close()
        print("check: lockdownd ok (ProductType=%s, session=%s)" %
              (values["ProductType"], start["SessionID"]))
    finally:
        lockdown.shutdown()
        lockdown.server_close()
        lockdown.shutdown_services()
    print("check: device values =", json.dumps(
        {k: (v.hex() if isinstance(v, bytes) else v) for k, v in values.items()
         if k in ("DeviceClass", "DeviceName", "ProductType", "ProductVersion",
                  "BuildVersion", "SerialNumber", "UniqueDeviceID")}, indent=2))
    return 0


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--port", type=int, default=LOCKDOWN_PORT, help="lockdownd TCP port")
    ap.add_argument("--usbmuxd-port", type=int, default=0,
                    help="also serve the usbmuxd protocol on this port (e.g. 27100)")
    ap.add_argument("--no-mdns", action="store_true", help="do not advertise via mDNS")
    ap.add_argument("--serial", help="ADB serial of the Android device")
    ap.add_argument("--check", action="store_true", help="self-check protocols and exit")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args(argv)
    if args.check:
        return run_check(args.port, args.usbmuxd_port or None, args.verbose)
    values, info = device_identity(args.serial)
    if values.get("BridgeError"):
        print("idroid bridge unavailable (%s); using placeholder identity" % values["BridgeError"],
              file=sys.stderr)
    lockdown = LockdownServer(("0.0.0.0", args.port), values, args.verbose)
    threading.Thread(target=lockdown.serve_forever, daemon=True).start()
    print("idroid-ios-bridge: lockdownd on 0.0.0.0:%d (%s %s)" %
          (args.port, values["ProductType"], values["ProductVersion"]))
    if args.usbmuxd_port:
        box = UsbmuxdServer(("127.0.0.1", args.usbmuxd_port), values, args.port, args.verbose)
        lockdown.usbmuxd = box
        threading.Thread(target=box.serve_forever, daemon=True).start()
        print("idroid-ios-bridge: usbmuxd on 127.0.0.1:%d" % args.usbmuxd_port)
    if not args.no_mdns:
        responder = MdnsResponder("iDroid", args.port, values, args.verbose)
        responder.start()
        print("idroid-ios-bridge: advertising _apple-mobdev2._tcp on %s:%d" %
              (",".join(responder.addresses), args.port))
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        print("stopping")
    finally:
        lockdown.shutdown()
        lockdown.server_close()
        lockdown.shutdown_services()
    return 0


if __name__ == "__main__":
    sys.exit(main())
