"""LabGuard v2.0 硬件对齐物理模拟器（支持动态故障注入与实时演示）。

修复了原版 simulator.py 基线与实机不一致的问题：
- 默认实机基线（`--profile real`）：21.0℃ / 41.0% / LDR 35% / MQ-2 27%，对齐 STM32 AHT20+LDR+MQ-2；
- 热室演示场景（`--profile hot_lab`）：31.0℃ / 72.0% / LDR 35% / MQ-2 27%，方便展示明显降温效果；
- 支持精确的命令 ID 幂等结果缓存、烟雾滞回报警（>=50% 报警 / <40% 解除）、物理急停锁存；
- 订阅 `labguard/sim/fault`，可在 Web 控制台或脚本中一键注入高温、高湿、骤暗、烟雾与急停故障！
"""

from __future__ import annotations

import argparse
import json
import random
import threading
import time
import uuid
from collections import OrderedDict
from typing import Any

from mqtt_client import MqttClient
from protocol import (
    ACK_TOPIC,
    COMMAND_TOPIC,
    ESP32_STATUS_TOPIC,
    EVENT_TOPIC,
    PROTOCOL_VERSION,
    SIM_FAULT_TOPIC,
    SMOKE_ALARM_OFF_PCT,
    SMOKE_ALARM_ON_PCT,
    STM32_STATUS_TOPIC,
    TELEMETRY_TOPIC,
    is_valid_command_id,
    to_compact_json,
)


class DeviceSimulator:
    def __init__(self, profile: str = "real", seed: int = 42) -> None:
        self.rng = random.Random(seed)
        self.profile = profile
        if profile == "hot_lab":
            self.ambient_temp_c = 31.0
            self.ambient_humidity_pct = 72.0
            self.ambient_light_pct = 35.0
            self.ambient_smoke_pct = 27.0
        else:
            # 默认严格对齐实机 STM32 基线
            self.ambient_temp_c = 21.0
            self.ambient_humidity_pct = 41.0
            self.ambient_light_pct = 35.0
            self.ambient_smoke_pct = 27.0

        self.temp_c = self.ambient_temp_c
        self.humidity_pct = self.ambient_humidity_pct
        self.light_lux = int(self.ambient_light_pct)
        self.smoke_pct = int(self.ambient_smoke_pct)

        self.window_pct = 0
        self.fan_pct = 0
        self.light_pct = 0
        self.safety_stop_latched = False
        self.smoke_alarm_active = False

        self.seq = 0
        # 精确幂等缓存：记录 command_id -> 当时应用的执行器状态
        self.seen_results: OrderedDict[str, dict[str, int]] = OrderedDict()
        self.pending_events: list[dict[str, Any]] = []
        self.last_tick = time.monotonic()

    def _emit_event(self, code: str, message: str) -> None:
        self.pending_events.append(
            {
                "v": PROTOCOL_VERSION,
                "code": code,
                "message": message,
                "ts_ms": int(time.monotonic() * 1000),
                "source": "simulator",
            }
        )

    def pop_events(self) -> list[dict[str, Any]]:
        events = list(self.pending_events)
        self.pending_events.clear()
        return events

    def telemetry(self) -> dict[str, Any]:
        self.seq += 1
        return {
            "v": PROTOCOL_VERSION,
            "seq": self.seq,
            "sensors": {
                "temp_c": round(self.temp_c, 1),
                "humidity_pct": round(self.humidity_pct, 1),
                "light_lux": int(max(0, min(100, round(self.light_lux)))),
                "smoke_pct": int(max(0, min(100, round(self.smoke_pct)))),
            },
            "actuators": {
                "window_pct": self.window_pct,
                "fan_pct": self.fan_pct,
                "light_pct": self.light_pct,
            },
            "safety": "estop" if self.safety_stop_latched else "ok",
            "source": "simulator",
        }

    def inject_fault(self, fault: str, value: float | None = None) -> str:
        """动态故障注入接口（用于比赛演示与自动化测试）。"""
        f = fault.strip().lower()
        if f == "smoke":
            self.smoke_pct = int(value if value is not None else 68)
            self._update_smoke_alarm()
            return f"已注入烟雾告警：smoke_pct={self.smoke_pct}%"
        if f == "heat":
            self.temp_c = float(value if value is not None else 31.5)
            self.ambient_temp_c = max(self.ambient_temp_c, self.temp_c)
            return f"已注入高温故障：temp_c={self.temp_c:.1f}℃"
        if f == "humidity":
            self.humidity_pct = float(value if value is not None else 74.0)
            self.ambient_humidity_pct = max(self.ambient_humidity_pct, self.humidity_pct)
            return f"已注入高湿故障：humidity_pct={self.humidity_pct:.1f}%"
        if f == "dark":
            self.ambient_light_pct = float(value if value is not None else 5.0)
            self.light_lux = int(self.ambient_light_pct)
            return f"已注入环境骤暗故障：light_lux={self.light_lux}%"
        if f == "estop":
            self.safety_stop_latched = True
            self.window_pct = self.fan_pct = self.light_pct = 0
            self._emit_event("safety_stop", "local_emergency_input")
            return "已触发硬件急停锁存（estop）"
        if f == "reset":
            self.safety_stop_latched = False
            self.ambient_temp_c = 21.0
            self.ambient_humidity_pct = 41.0
            self.ambient_light_pct = 35.0
            self.ambient_smoke_pct = 27.0
            self.temp_c = 21.0
            self.humidity_pct = 41.0
            self.light_lux = 35
            self.smoke_pct = 27
            self._update_smoke_alarm()
            self._emit_event("safety_stop_cleared", "operator_reset")
            return "已恢复实验室正常基线并解除急停"
        return f"未知故障类型: {fault}"

    def _update_smoke_alarm(self) -> None:
        if not self.smoke_alarm_active and self.smoke_pct >= SMOKE_ALARM_ON_PCT:
            self.smoke_alarm_active = True
            self._emit_event("smoke_alarm", "detected")
        elif self.smoke_alarm_active and self.smoke_pct < SMOKE_ALARM_OFF_PCT:
            self.smoke_alarm_active = False
            self._emit_event("smoke_alarm", "cleared")

    def _remember(self, command_id: str) -> None:
        self.seen_results[command_id] = {
            "window_pct": self.window_pct,
            "fan_pct": self.fan_pct,
            "light_pct": self.light_pct,
        }
        while len(self.seen_results) > 16:
            self.seen_results.popitem(last=False)

    def apply(self, payload: dict[str, Any]) -> dict[str, Any]:
        command_id = payload.get("id")
        if not isinstance(command_id, str) or not is_valid_command_id(command_id):
            return self._ack("", "rejected", "invalid_id")
        if command_id in self.seen_results:
            return self._ack(command_id, "applied", actuators=self.seen_results[command_id])

        operation = payload.get("op")
        if operation == "stop":
            self.window_pct = self.fan_pct = self.light_pct = 0
            self._remember(command_id)
            return self._ack(command_id, "applied")

        if operation == "set":
            if self.safety_stop_latched:
                return self._ack(command_id, "rejected", "safety_stop_active")
            values: dict[str, int] = {}
            for key in ("window_pct", "fan_pct", "light_pct"):
                value = payload.get(key)
                if not isinstance(value, (int, float)) or isinstance(value, bool):
                    return self._ack(command_id, "rejected", "invalid_parameters")
                integer = int(value)
                if integer != value or not 0 <= integer <= 100:
                    return self._ack(command_id, "rejected", "target_out_of_range")
                values[key] = integer
            self.window_pct = values["window_pct"]
            self.fan_pct = values["fan_pct"]
            self.light_pct = values["light_pct"]
            self._remember(command_id)
            return self._ack(command_id, "applied")

        return self._ack(command_id, "rejected", "unsupported_operation")

    def _ack(
        self,
        command_id: str,
        status: str,
        error: str | None = None,
        actuators: dict[str, int] | None = None,
    ) -> dict[str, Any]:
        result: dict[str, Any] = {
            "v": PROTOCOL_VERSION,
            "id": command_id,
            "status": status,
            "source": "simulator",
        }
        if status == "applied":
            result["actuators"] = actuators or {
                "window_pct": self.window_pct,
                "fan_pct": self.fan_pct,
                "light_pct": self.light_pct,
            }
        elif error:
            result["error"] = error
        return result

    def tick(self, elapsed_override: float | None = None) -> None:
        now = time.monotonic()
        elapsed = min(now - self.last_tick, 2.0) if elapsed_override is None else elapsed_override
        self.last_tick = now

        # 一阶物理响应模型：开窗与风扇同步降低温湿度与烟雾
        vent_power = 0.008 * self.window_pct + 0.015 * self.fan_pct
        if vent_power > 0:
            cool_floor = 19.5 if self.ambient_temp_c < 25.0 else 22.0
            self.temp_c = max(cool_floor, self.temp_c - (0.35 * vent_power) * elapsed)
            self.humidity_pct = max(36.0, self.humidity_pct - (0.65 * vent_power) * elapsed)
            if self.smoke_pct > self.ambient_smoke_pct:
                self.smoke_pct = max(
                    self.ambient_smoke_pct,
                    self.smoke_pct - (3.5 * vent_power) * elapsed,
                )
        else:
            self.temp_c += (self.ambient_temp_c - self.temp_c) * 0.04 * elapsed
            self.humidity_pct += (self.ambient_humidity_pct - self.humidity_pct) * 0.04 * elapsed

        # LDR 相对亮度 0~100%：LED 补光最多提升约 40%
        target_light = min(100.0, self.ambient_light_pct + self.light_pct * 0.40)
        self.light_lux = int(round(self.light_lux + (target_light - self.light_lux) * min(1.0, 0.5 * elapsed)))

        # 轻微真实传感器抖动
        self.temp_c = max(0.0, min(60.0, self.temp_c + self.rng.gauss(0.0, 0.02)))
        self.humidity_pct = max(10.0, min(99.0, self.humidity_pct + self.rng.gauss(0.0, 0.05)))
        self._update_smoke_alarm()


class SimulatorRunner:
    """可在后台线程中启停的模拟器服务封装（供 run_demo.py 与集成测试复用）。"""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 1883,
        username: str = "",
        password: str = "",
        profile: str = "real",
        telemetry_interval: float = 1.0,
        quiet: bool = False,
    ) -> None:
        self.host = host
        self.port = port
        self.username = username
        self.password = password
        self.device = DeviceSimulator(profile=profile)
        self.telemetry_interval = telemetry_interval
        self.quiet = quiet
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.ready = threading.Event()

    def start(self) -> None:
        self._thread = threading.Thread(target=self.run_forever, daemon=True)
        self._thread.start()
        self.ready.wait(timeout=5.0)

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)

    def run_forever(self) -> None:
        client = MqttClient(
            self.host,
            self.port,
            client_id=f"labguard-sim-{uuid.uuid4().hex[:8]}",
            username=self.username,
            password=self.password,
        )
        client.connect(
            will_topic=ESP32_STATUS_TOPIC,
            will_payload="offline",
            will_retain=True,
        )
        try:
            client.subscribe([COMMAND_TOPIC, SIM_FAULT_TOPIC], qos=1)
            client.publish(ESP32_STATUS_TOPIC, "online", qos=1, retain=True)
            client.publish(STM32_STATUS_TOPIC, "online", qos=1, retain=True)
            client.publish(TELEMETRY_TOPIC, to_compact_json(self.device.telemetry()), qos=1)
            self.ready.set()
            if not self.quiet:
                print(
                    f"[simulator] 已连接 {self.host}:{self.port} (profile={self.device.profile})",
                    flush=True,
                )

            last_tel = time.monotonic()
            while not self._stop.is_set():
                msg = client.receive(timeout=0.2)
                if msg is not None:
                    self._handle_message(client, msg.topic, msg.payload)
                self.device.tick()
                for evt in self.device.pop_events():
                    client.publish(EVENT_TOPIC, to_compact_json(evt), qos=1)
                now = time.monotonic()
                if now - last_tel >= self.telemetry_interval:
                    last_tel = now
                    client.publish(TELEMETRY_TOPIC, to_compact_json(self.device.telemetry()), qos=1)
                client.maybe_ping()
        finally:
            try:
                client.publish(ESP32_STATUS_TOPIC, "offline", qos=1, retain=True)
                client.publish(STM32_STATUS_TOPIC, "offline", qos=1, retain=True)
            except OSError:
                pass
            client.close()

    def _handle_message(self, client: MqttClient, topic: str, raw_payload: str) -> None:
        try:
            payload = json.loads(raw_payload)
        except json.JSONDecodeError:
            return
        if not isinstance(payload, dict):
            return

        if topic == SIM_FAULT_TOPIC:
            fault = str(payload.get("fault", ""))
            val = payload.get("value")
            info = self.device.inject_fault(fault, float(val) if val is not None else None)
            if not self.quiet:
                print(f"[simulator] {info}", flush=True)
            for evt in self.device.pop_events():
                client.publish(EVENT_TOPIC, to_compact_json(evt), qos=1)
            client.publish(TELEMETRY_TOPIC, to_compact_json(self.device.telemetry()), qos=1)
            return

        if topic == COMMAND_TOPIC:
            if payload.get("op") == "get":
                client.publish(TELEMETRY_TOPIC, to_compact_json(self.device.telemetry()), qos=1)
                return
            ack = self.device.apply(payload)
            client.publish(ACK_TOPIC, to_compact_json(ack), qos=1)
            client.publish(TELEMETRY_TOPIC, to_compact_json(self.device.telemetry()), qos=1)
            if ack.get("status") == "rejected":
                client.publish(
                    EVENT_TOPIC,
                    to_compact_json(
                        {
                            "v": PROTOCOL_VERSION,
                            "code": str(ack.get("error", "rejected")),
                            "message": "command_rejected",
                            "source": "simulator",
                        }
                    ),
                    qos=1,
                )


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard v2.0 ESP32+STM32 硬件对齐模拟器")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--username", default="")
    parser.add_argument("--password", default="")
    parser.add_argument(
        "--profile",
        choices=["real", "hot_lab"],
        default="real",
        help="real=对齐实机(21℃/41%/35%/27%), hot_lab=热室演示(31℃/72%)",
    )
    parser.add_argument("--interval", type=float, default=1.0, help="遥测周期(秒)")
    args = parser.parse_args()

    runner = SimulatorRunner(
        host=args.host,
        port=args.port,
        username=args.username,
        password=args.password,
        profile=args.profile,
        telemetry_interval=args.interval,
    )
    try:
        runner.run_forever()
    except KeyboardInterrupt:
        print("\n模拟器已停止")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
