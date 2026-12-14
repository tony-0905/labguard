"""轻量级、零外部依赖、线程安全的 MQTT 3.1.1 客户端（用于 LabGuard v2.0）。

优化点：
- 增加发送锁保护并发 publish/ping；
- 支持自动心跳（keepalive）与断线重连辅助；
- 正确处理订阅/等待 PUBACK 期间交错到达的 PUBLISH 包（缓冲至 deque）；
- 兼容无认证与用户名/密码认证、LWT 遗嘱与 QoS 1。
"""

from __future__ import annotations

import os
import socket
import struct
import threading
import time
from collections import deque
from dataclasses import dataclass


def _remaining_length(value: int) -> bytes:
    encoded = bytearray()
    while True:
        digit = value & 0x7F
        value >>= 7
        if value:
            digit |= 0x80
        encoded.append(digit)
        if not value:
            return bytes(encoded)


def _mqtt_string(value: str) -> bytes:
    data = value.encode("utf-8")
    return struct.pack("!H", len(data)) + data


@dataclass(frozen=True)
class Message:
    topic: str
    payload: str
    qos: int
    retain: bool


class MqttError(RuntimeError):
    pass


class MqttClient:
    def __init__(
        self,
        host: str,
        port: int = 1883,
        client_id: str | None = None,
        username: str = "",
        password: str = "",
        timeout: float = 5.0,
        keepalive: int = 30,
    ) -> None:
        self.host = host
        self.port = port
        self.client_id = client_id or f"labguard-{os.getpid()}-{os.urandom(3).hex()}"
        self.username = username
        self.password = password
        self.timeout = timeout
        self.keepalive = keepalive
        self.sock: socket.socket | None = None
        self.packet_id = 0
        self.inbox: deque[Message] = deque()
        self._tx_lock = threading.RLock()
        self._last_tx = 0.0
        self._subscriptions: list[tuple[str, int]] = []
        self._will: tuple[str, str, bool] | None = None

    @property
    def connected(self) -> bool:
        return self.sock is not None

    def _next_packet_id(self) -> int:
        with self._tx_lock:
            self.packet_id = (self.packet_id % 65535) + 1
            return self.packet_id

    def _read_exact(self, size: int) -> bytes:
        if self.sock is None:
            raise ConnectionError("MQTT 未连接")
        result = bytearray()
        while len(result) < size:
            chunk = self.sock.recv(size - len(result))
            if not chunk:
                raise ConnectionError("MQTT 连接已关闭")
            result.extend(chunk)
        return bytes(result)

    def _read_packet(self) -> tuple[int, bytes]:
        header = self._read_exact(1)[0]
        multiplier = 1
        length = 0
        while True:
            digit = self._read_exact(1)[0]
            length += (digit & 0x7F) * multiplier
            if not (digit & 0x80):
                break
            multiplier *= 128
            if multiplier > 128**3:
                raise MqttError("无效的 MQTT Remaining Length")
        body = self._read_exact(length) if length else b""
        return header, body

    def _send(self, header: int, body: bytes = b"") -> None:
        with self._tx_lock:
            if self.sock is None:
                raise ConnectionError("MQTT 未连接")
            self.sock.sendall(bytes([header]) + _remaining_length(len(body)) + body)
            self._last_tx = time.monotonic()

    @staticmethod
    def _decode_publish(header: int, body: bytes) -> tuple[Message, int | None]:
        qos = (header >> 1) & 0x03
        if len(body) < 2:
            raise MqttError("PUBLISH 报文过短")
        topic_length = struct.unpack("!H", body[:2])[0]
        position = 2 + topic_length
        topic = body[2:position].decode("utf-8", "replace")
        packet_id = None
        if qos:
            if position + 2 > len(body):
                raise MqttError("QoS 1 PUBLISH 缺少 packet_id")
            packet_id = struct.unpack("!H", body[position : position + 2])[0]
            position += 2
        payload = body[position:].decode("utf-8", "replace")
        return Message(topic, payload, qos, bool(header & 0x01)), packet_id

    def connect(
        self,
        will_topic: str | None = None,
        will_payload: str = "",
        will_retain: bool = True,
    ) -> None:
        self.close()
        self._will = (will_topic, will_payload, will_retain) if will_topic else None
        flags = 0x02  # Clean Session
        payload = _mqtt_string(self.client_id)
        if will_topic:
            flags |= 0x04 | 0x08 | (0x20 if will_retain else 0)
            payload += _mqtt_string(will_topic) + _mqtt_string(will_payload)
        if self.username:
            flags |= 0x80
            payload += _mqtt_string(self.username)
        if self.password:
            flags |= 0x40
            payload += _mqtt_string(self.password)

        variable_header = (
            _mqtt_string("MQTT")
            + bytes([4, flags])
            + struct.pack("!H", self.keepalive)
        )
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(self.timeout)
        self._send(0x10, variable_header + payload)
        packet_type, response = self._read_packet()
        if (packet_type >> 4) != 2 or len(response) < 2:
            self.close()
            raise MqttError("Broker 未返回有效 CONNACK")
        result_code = response[1]
        if result_code != 0:
            self.close()
            raise MqttError(f"MQTT 连接被拒绝: return_code={result_code}")

    def reconnect(self) -> None:
        """使用既有参数和订阅列表重连。"""
        if self._will is not None:
            self.connect(*self._will)
        else:
            self.connect()
        if self._subscriptions:
            by_qos: dict[int, list[str]] = {}
            for topic, qos in self._subscriptions:
                by_qos.setdefault(qos, []).append(topic)
            for qos, topics in by_qos.items():
                self.subscribe(topics, qos=qos, record=False)

    def subscribe(self, topics: list[str], qos: int = 1, record: bool = True) -> None:
        packet_id = self._next_packet_id()
        body = struct.pack("!H", packet_id)
        for topic in topics:
            body += _mqtt_string(topic) + bytes([qos])
            if record and (topic, qos) not in self._subscriptions:
                self._subscriptions.append((topic, qos))
        self._send(0x82, body)
        deadline = time.monotonic() + self.timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise MqttError("等待 SUBACK 超时")
            assert self.sock is not None
            self.sock.settimeout(remaining)
            packet_type, response = self._read_packet()
            kind = packet_type >> 4
            if kind == 9:
                if len(response) >= 2 and struct.unpack("!H", response[:2])[0] == packet_id:
                    return
            elif kind == 3:
                message, incoming_id = self._decode_publish(packet_type, response)
                self.inbox.append(message)
                if incoming_id is not None:
                    self._send(0x40, struct.pack("!H", incoming_id))
            elif kind == 13:
                continue
            else:
                raise MqttError(f"等待 SUBACK 时收到意外报文类型 {kind}")

    def _receive_until_puback(self, expected_packet_id: int, deadline: float) -> None:
        assert self.sock is not None
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise MqttError("等待 PUBACK 超时")
            self.sock.settimeout(remaining)
            packet_type, response = self._read_packet()
            kind = packet_type >> 4
            if kind == 4:
                if len(response) >= 2 and struct.unpack("!H", response[:2])[0] == expected_packet_id:
                    return
            elif kind == 3:
                message, incoming_id = self._decode_publish(packet_type, response)
                self.inbox.append(message)
                if incoming_id is not None:
                    self._send(0x40, struct.pack("!H", incoming_id))
            elif kind == 13:
                continue
            else:
                raise MqttError(f"等待 PUBACK 时收到意外报文类型 {kind}")

    def publish(
        self,
        topic: str,
        payload: str,
        qos: int = 1,
        retain: bool = False,
        timeout: float = 5.0,
    ) -> None:
        packet_id = self._next_packet_id() if qos else 0
        body = _mqtt_string(topic)
        if qos:
            body += struct.pack("!H", packet_id)
        body += payload.encode("utf-8")
        header = 0x30 | (qos << 1) | (1 if retain else 0)
        self._send(header, body)
        if qos:
            self._receive_until_puback(packet_id, time.monotonic() + timeout)

    def maybe_ping(self) -> None:
        if self.sock is not None and (time.monotonic() - self._last_tx) >= max(5.0, self.keepalive * 0.6):
            self.ping()

    def receive(self, timeout: float = 1.0) -> Message | None:
        if self.inbox:
            return self.inbox.popleft()
        if self.sock is None:
            raise ConnectionError("MQTT 未连接")
        self.sock.settimeout(timeout)
        try:
            packet_type, response = self._read_packet()
        except socket.timeout:
            return None
        kind = packet_type >> 4
        if kind == 3:
            message, packet_id = self._decode_publish(packet_type, response)
            if packet_id is not None:
                self._send(0x40, struct.pack("!H", packet_id))
            return message
        if kind in (4, 12, 13):
            return None
        raise MqttError(f"收到意外 MQTT 报文类型 {kind}")

    def ping(self) -> None:
        self._send(0xC0)

    def close(self) -> None:
        sock = self.sock
        self.sock = None
        if sock is None:
            return
        try:
            sock.sendall(b"\xE0\x00")
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass
