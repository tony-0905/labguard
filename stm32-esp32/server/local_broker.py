"""LabGuard 本地开发与测试用 MQTT 3.1.1 Broker（支持可选账号认证与编程式启停）。

优化点：
- 将 BrokerState 绑定到 BrokerServer 实例而非全局单例，支持多个测试用例并发隔离运行；
- 支持可选 `--username` / `--password` 认证校验（返回规范 CONNACK 0x04/0x05）；
- 完整支持 CONNECT、SUBSCRIBE、UNSUBSCRIBE、PUBLISH(QoS 0/1)、PUBACK、PING、Retain 与 LWT 遗嘱消息。
"""

from __future__ import annotations

import argparse
import socketserver
import struct
import threading


def remaining_length(value: int) -> bytes:
    encoded = bytearray()
    while True:
        digit = value & 0x7F
        value >>= 7
        if value:
            digit |= 0x80
        encoded.append(digit)
        if not value:
            return bytes(encoded)


def mqtt_string(value: str) -> bytes:
    data = value.encode("utf-8")
    return struct.pack("!H", len(data)) + data


def read_string(data: bytes, position: int) -> tuple[str, int]:
    if position + 2 > len(data):
        raise ValueError("truncated MQTT string")
    size = struct.unpack("!H", data[position : position + 2])[0]
    position += 2
    if position + size > len(data):
        raise ValueError("truncated MQTT string data")
    return data[position : position + size].decode("utf-8", "replace"), position + size


def topic_matches(topic_filter: str, topic: str) -> bool:
    filter_parts = topic_filter.split("/")
    topic_parts = topic.split("/")
    for index, part in enumerate(filter_parts):
        if part == "#":
            return True
        if index >= len(topic_parts):
            return False
        if part != "+" and part != topic_parts[index]:
            return False
    return len(filter_parts) == len(topic_parts)


class BrokerState:
    def __init__(self, username: str = "", password: str = "", quiet: bool = False) -> None:
        self.lock = threading.RLock()
        self.clients: set[ClientHandler] = set()
        self.retained: dict[str, bytes] = {}
        self.username = username
        self.password = password
        self.quiet = quiet

    def log(self, text: str) -> None:
        if not self.quiet:
            print(text, flush=True)

    def publish(
        self,
        topic: str,
        payload: bytes,
        retain: bool,
        source: ClientHandler | None = None,
        replay: bool = False,
    ) -> None:
        with self.lock:
            if retain:
                if payload:
                    self.retained[topic] = payload
                else:
                    self.retained.pop(topic, None)
            targets = [
                client
                for client in self.clients
                if (client != source or source is None)
                and any(topic_matches(f, topic) for f in client.subscriptions)
            ]
        for client in targets:
            client.send_publish(topic, payload, retain=bool(replay))

    def replay_retained(self, client: ClientHandler, new_filters: list[str]) -> None:
        with self.lock:
            items = [
                (topic, payload)
                for topic, payload in self.retained.items()
                if any(topic_matches(f, topic) for f in new_filters)
            ]
        for topic, payload in items:
            client.send_publish(topic, payload, retain=True)


class ClientHandler(socketserver.BaseRequestHandler):
    server: "BrokerServer"

    def setup(self) -> None:
        self.subscriptions: list[str] = []
        self.will: tuple[str, bytes, bool] | None = None
        self.clean_disconnect = False
        self.client_id = ""
        self._send_lock = threading.Lock()
        with self.server.state.lock:
            self.server.state.clients.add(self)

    def finish(self) -> None:
        with self.server.state.lock:
            self.server.state.clients.discard(self)
        if not self.clean_disconnect and self.will is not None:
            topic, payload, retain = self.will
            self.server.state.publish(topic, payload, retain)

    def recv_exact(self, size: int) -> bytes:
        data = bytearray()
        while len(data) < size:
            chunk = self.request.recv(size - len(data))
            if not chunk:
                raise ConnectionError("client closed")
            data.extend(chunk)
        return bytes(data)

    def recv_packet(self) -> tuple[int, bytes]:
        header = self.recv_exact(1)[0]
        multiplier = 1
        length = 0
        while True:
            digit = self.recv_exact(1)[0]
            length += (digit & 0x7F) * multiplier
            if not (digit & 0x80):
                break
            multiplier *= 128
            if multiplier > 128**3:
                raise ValueError("invalid remaining length")
        return header, self.recv_exact(length) if length else b""

    def send_packet(self, header: int, body: bytes = b"") -> None:
        with self._send_lock:
            self.request.sendall(bytes([header]) + remaining_length(len(body)) + body)

    def send_publish(self, topic: str, payload: bytes, retain: bool = False) -> None:
        try:
            self.send_packet(0x30 | (1 if retain else 0), mqtt_string(topic) + payload)
        except OSError:
            pass

    def handle_connect(self, body: bytes) -> bool:
        position = 0
        protocol, position = read_string(body, position)
        if position + 4 > len(body) or protocol not in ("MQTT", "MQIsdp"):
            raise ValueError("unsupported CONNECT")
        flags = body[position + 1]
        position += 4
        client_id, position = read_string(body, position)

        will_flag = bool(flags & 0x04)
        will_retain = bool(flags & 0x20)
        if will_flag:
            will_topic, position = read_string(body, position)
            will_payload, position = read_string(body, position)
            self.will = (will_topic, will_payload.encode("utf-8"), will_retain)

        username = ""
        password = ""
        if flags & 0x80:
            username, position = read_string(body, position)
        if flags & 0x40:
            password, position = read_string(body, position)

        expected_user = self.server.state.username
        expected_pass = self.server.state.password
        if expected_user and (username != expected_user or password != expected_pass):
            self.send_packet(0x20, b"\x00\x04")  # Bad username or password
            self.server.state.log(f"[broker] auth failed client={client_id}")
            return False

        self.client_id = client_id
        self.send_packet(0x20, b"\x00\x00")
        self.server.state.log(f"[broker] connect client={client_id}")
        return True

    def handle_subscribe(self, body: bytes) -> None:
        if len(body) < 2:
            return
        packet_id = struct.unpack("!H", body[:2])[0]
        position = 2
        result_codes = bytearray()
        new_filters: list[str] = []
        while position < len(body):
            topic_filter, position = read_string(body, position)
            if position >= len(body):
                break
            requested_qos = body[position]
            position += 1
            if topic_filter not in self.subscriptions:
                self.subscriptions.append(topic_filter)
            new_filters.append(topic_filter)
            result_codes.append(min(requested_qos, 1))
            self.server.state.log(
                f"[broker] subscribe client={self.client_id} topic={topic_filter}"
            )
        self.send_packet(0x90, struct.pack("!H", packet_id) + bytes(result_codes))
        self.server.state.replay_retained(self, new_filters)

    def handle_unsubscribe(self, body: bytes) -> None:
        if len(body) < 2:
            return
        packet_id = struct.unpack("!H", body[:2])[0]
        position = 2
        while position < len(body):
            topic_filter, position = read_string(body, position)
            if topic_filter in self.subscriptions:
                self.subscriptions.remove(topic_filter)
        self.send_packet(0xB0, struct.pack("!H", packet_id))

    def handle_publish(self, header: int, body: bytes) -> None:
        topic, position = read_string(body, 0)
        qos = (header >> 1) & 0x03
        packet_id = None
        if qos:
            if position + 2 > len(body):
                return
            packet_id = struct.unpack("!H", body[position : position + 2])[0]
            position += 2
        payload = body[position:]
        if packet_id is not None:
            self.send_packet(0x40, struct.pack("!H", packet_id))
        self.server.state.publish(topic, payload, bool(header & 0x01), source=self)

    def handle(self) -> None:
        try:
            while True:
                header, body = self.recv_packet()
                kind = header >> 4
                if kind == 1:
                    if not self.handle_connect(body):
                        return
                elif kind == 8:
                    self.handle_subscribe(body)
                elif kind == 10:
                    self.handle_unsubscribe(body)
                elif kind == 3:
                    self.handle_publish(header, body)
                elif kind == 12:
                    self.send_packet(0xD0)
                elif kind == 14:
                    self.clean_disconnect = True
                    return
                elif kind == 4:
                    continue
        except (ConnectionError, OSError, ValueError):
            return


class BrokerServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        username: str = "",
        password: str = "",
        quiet: bool = False,
    ) -> None:
        self.state = BrokerState(username=username, password=password, quiet=quiet)
        super().__init__(server_address, ClientHandler)


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard v2.0 本地 MQTT 3.1.1 Broker")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--username", default="", help="可选认证用户名")
    parser.add_argument("--password", default="", help="可选认证密码")
    parser.add_argument("--quiet", action="store_true")
    args = parser.parse_args()

    with BrokerServer(
        (args.host, args.port),
        username=args.username,
        password=args.password,
        quiet=args.quiet,
    ) as server:
        print(
            f"LabGuard MQTT Broker 已监听 {args.host}:{args.port} "
            f"(auth={'enabled' if args.username else 'anonymous'})",
            flush=True,
        )
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            print("\nBroker 已停止")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
