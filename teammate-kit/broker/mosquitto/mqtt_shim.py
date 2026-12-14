"""Minimal mosquitto_sub / mosquitto_pub compatible shim (pure stdlib, MQTT 3.1.1).

Used by teammate-kit when the real Mosquitto client binaries are not installed.

Usage:
  py -3 mqtt_shim.py sub [mosquitto_sub args...]
  py -3 mqtt_shim.py pub [mosquitto_pub args...]
"""
from __future__ import annotations

import json
import socket
import struct
import sys
from datetime import datetime, timezone


def enc_len(n: int) -> bytes:
    out = b""
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            b |= 0x80
        out += bytes([b])
        if not n:
            return out


def mstr(value) -> bytes:
    if isinstance(value, str):
        value = value.encode("utf-8")
    return struct.pack("!H", len(value)) + value


class Client:
    def __init__(self, host: str, port: int, client_id: str,
                 username: str = "", password: str = "", keepalive: int = 60):
        self.host = host
        self.port = port
        self.client_id = client_id
        self.username = username
        self.password = password
        self.keepalive = keepalive
        self.sock = None
        self.packet_id = 0

    def connect(self) -> None:
        flags = 0x02  # clean session
        payload = mstr(self.client_id)
        if self.username:
            flags |= 0x80
            payload += mstr(self.username)
        if self.password:
            flags |= 0x40
            payload += mstr(self.password)
        vh = mstr(b"MQTT") + bytes([4, flags]) + struct.pack("!H", self.keepalive)
        body = vh + payload
        self.sock = socket.create_connection((self.host, self.port), timeout=10)
        self.sock.sendall(b"\x10" + enc_len(len(body)) + body)
        ptype, data = self.recv(10)
        if ptype != 0x20 or len(data) < 2:
            raise RuntimeError("CONNACK missing")
        rc = data[1]
        if rc != 0:
            raise RuntimeError("CONNACK rc=%d (4=bad user/pass, 5=not authorized)" % rc)

    def _recv_exact(self, n: int) -> bytes:
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("socket closed by peer")
            buf += chunk
        return buf

    def recv(self, timeout: float = 60):
        self.sock.settimeout(timeout)
        h = self._recv_exact(1)
        length = 0
        mult = 1
        while True:
            b = self._recv_exact(1)[0]
            length += (b & 0x7F) * mult
            mult *= 128
            if not (b & 0x80):
                break
        data = self._recv_exact(length) if length else b""
        return h[0], data

    def subscribe(self, topics, qos: int = 0) -> None:
        self.packet_id += 1
        body = struct.pack("!H", self.packet_id)
        for t in topics:
            body += mstr(t) + bytes([qos])
        self.sock.sendall(b"\x82" + enc_len(len(body)) + body)
        ptype, _ = self.recv(10)
        if ptype != 0x90:
            raise RuntimeError("SUBACK missing (got 0x%02x)" % ptype)

    def publish(self, topic: str, payload, qos: int = 0, retain: bool = False) -> None:
        if isinstance(payload, str):
            payload = payload.encode("utf-8")
        body = mstr(topic)
        if qos:
            self.packet_id += 1
            body += struct.pack("!H", self.packet_id)
        body += payload
        header = 0x30 | (qos << 1) | (1 if retain else 0)
        self.sock.sendall(bytes([header]) + enc_len(len(body)) + body)
        if qos:
            ptype, _ = self.recv(10)
            if (ptype & 0xF0) != 0x40:
                raise RuntimeError("PUBACK missing")

    def ping(self) -> None:
        self.sock.sendall(b"\xc0\x00")
        ptype, _ = self.recv(10)

    def close(self) -> None:
        try:
            self.sock.sendall(b"\xe0\x00")
        except Exception:
            pass
        try:
            self.sock.close()
        except Exception:
            pass


def parse_args(argv):
    opts = {
        "host": "127.0.0.1", "port": 1883, "user": "", "password": "",
        "qos": 0, "topics": [], "fmt": "", "verbose": False, "client_id": "",
        "message": None, "retain": False,
    }
    i = 0
    while i < len(argv):
        a = argv[i]
        if a in ("-h", "--host") and i + 1 < len(argv):
            opts["host"] = argv[i + 1]; i += 2
        elif a in ("-p", "--port") and i + 1 < len(argv):
            opts["port"] = int(argv[i + 1]); i += 2
        elif a in ("-u", "--username") and i + 1 < len(argv):
            opts["user"] = argv[i + 1]; i += 2
        elif a in ("-P", "--pw", "--password") and i + 1 < len(argv):
            opts["password"] = argv[i + 1]; i += 2
        elif a in ("-q", "--qos") and i + 1 < len(argv):
            opts["qos"] = int(argv[i + 1]); i += 2
        elif a in ("-t", "--topic") and i + 1 < len(argv):
            opts["topics"].append(argv[i + 1]); i += 2
        elif a in ("-i", "--id") and i + 1 < len(argv):
            opts["client_id"] = argv[i + 1]; i += 2
        elif a in ("-F", "--format") and i + 1 < len(argv):
            opts["fmt"] = argv[i + 1]; i += 2
        elif a in ("-v", "--verbose"):
            opts["verbose"] = True; i += 1
        elif a in ("-c", "--disable-clean-session"):
            i += 1
        elif a in ("-m", "--message") and i + 1 < len(argv):
            opts["message"] = argv[i + 1]; i += 2
        elif a in ("-r", "--retain"):
            opts["retain"] = True; i += 1
        else:
            i += 1
    if not opts["client_id"]:
        opts["client_id"] = "shim-%d" % (os.getpid() if (os := __import__("os")) else 0)
    return opts


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def run_sub(opts) -> int:
    client = Client(opts["host"], opts["port"], opts["client_id"],
                    opts["user"], opts["password"])
    client.connect()
    client.subscribe(opts["topics"], opts["qos"])
    while True:
        try:
            ptype, data = client.recv(30)
        except socket.timeout:
            client.ping()
            continue
        if ptype >> 4 == 3:  # PUBLISH
            qos = (ptype >> 1) & 0x03
            retain = bool(ptype & 0x01)
            if len(data) < 2:
                continue
            tlen = struct.unpack("!H", data[:2])[0]
            topic = data[2:2 + tlen].decode("utf-8", "replace")
            pos = 2 + tlen
            if qos:
                pos += 2
            payload_bytes = data[pos:]
            payload = payload_bytes.decode("utf-8", "replace")
            if "%j" in opts["fmt"]:
                print(json.dumps({
                    "tst": now_iso(),
                    "topic": topic,
                    "qos": qos,
                    "retain": retain,
                    "payload": payload,
                }, ensure_ascii=False), flush=True)
            elif opts["verbose"]:
                print("%s %s" % (topic, payload), flush=True)
            else:
                print(payload, flush=True)
        elif ptype >> 4 == 13:  # PINGRESP
            continue
        # ignore other packet types
    return 0


def run_pub(opts) -> int:
    client = Client(opts["host"], opts["port"], opts["client_id"],
                    opts["user"], opts["password"])
    client.connect()
    client.publish(opts["topics"][0], opts["message"] or "", opts["qos"], opts["retain"])
    client.close()
    return 0


def main() -> int:
    if len(sys.argv) < 2 or sys.argv[1] not in ("sub", "pub"):
        print("usage: mqtt_shim.py sub|pub [options]", file=sys.stderr)
        return 2
    mode = sys.argv[1]
    opts = parse_args(sys.argv[2:])
    try:
        if mode == "sub":
            return run_sub(opts)
        return run_pub(opts)
    except (OSError, RuntimeError, ConnectionError) as exc:
        print("mqtt_shim %s error: %s" % (mode, exc), file=sys.stderr, flush=True)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
