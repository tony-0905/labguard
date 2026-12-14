"""LabGuard 协议单一事实来源（主题、命令构造、校验器与强类型数据结构）。"""

from __future__ import annotations

import json
import re
import uuid
from dataclasses import dataclass
from typing import Any

# MQTT 主题常量（严格对齐 protocol/PROTOCOL.md）
PROTOCOL_VERSION = 1
COMMAND_TOPIC = "labguard/esp32/command"
ACK_TOPIC = "labguard/esp32/ack"
TELEMETRY_TOPIC = "labguard/stm32/telemetry"
EVENT_TOPIC = "labguard/stm32/event"
ESP32_STATUS_TOPIC = "labguard/esp32/status"
STM32_STATUS_TOPIC = "labguard/stm32/status"
REPLY_TOPIC = "labguard/esp32/reply"
SIM_FAULT_TOPIC = "labguard/sim/fault"

# 硬件量程与安全红线常量（对齐 STM32 App/board.c）
SMOKE_ALARM_ON_PCT = 50
SMOKE_ALARM_OFF_PCT = 40
EXTREME_TEMP_HIGH_C = 35.0
EXTREME_TEMP_LOW_C = 5.0

# 实验室常态基线（对齐 AHT20 / PA4 LDR / PA3 MQ-2 实机读数）
DEFAULT_BASELINE = {
    "temp_c": 21.0,
    "humidity_pct": 41.0,
    "light_lux": 35.0,
    "smoke_pct": 27.0,
}

# 标准 CSV 字段顺序
CSV_FIELDNAMES = [
    "timestamp",
    "seq",
    "temp_c",
    "humidity_pct",
    "light_lux",
    "smoke_pct",
    "window_pct",
    "fan_pct",
    "light_pct",
    "safety",
    "source",
    "is_anomaly",
    "anomaly_type",
    "notify_admin",
]

_ID_PATTERN = re.compile(r"^[A-Za-z0-9_-]{1,32}$")


def is_valid_command_id(command_id: str) -> bool:
    return isinstance(command_id, str) and bool(_ID_PATTERN.match(command_id))


def new_command_id(prefix: str = "cmd") -> str:
    clean_prefix = re.sub(r"[^A-Za-z0-9_-]", "", prefix)[:10] or "cmd"
    return f"{clean_prefix}-{uuid.uuid4().hex[:12]}"


def validate_targets(window_pct: int, fan_pct: int, light_pct: int) -> dict[str, int]:
    """校验执行器绝对目标百分比（严格限制为 0~100 整数）。"""
    checked: dict[str, int] = {}
    for name, value in (
        ("window_pct", window_pct),
        ("fan_pct", fan_pct),
        ("light_pct", light_pct),
    ):
        if isinstance(value, bool) or not isinstance(value, int):
            raise ValueError(f"{name} 必须为整数，当前为 {value!r}")
        if not 0 <= value <= 100:
            raise ValueError(f"{name} 必须在 0 到 100 之间，当前为 {value}")
        checked[name] = value
    return checked


def make_set_command(command_id: str, targets: dict[str, int]) -> dict[str, Any]:
    if not is_valid_command_id(command_id):
        raise ValueError(f"非法命令 ID: {command_id!r}")
    valid = validate_targets(
        int(targets["window_pct"]),
        int(targets["fan_pct"]),
        int(targets["light_pct"]),
    )
    return {"v": PROTOCOL_VERSION, "id": command_id, "op": "set", **valid}


def make_stop_command(command_id: str) -> dict[str, Any]:
    if not is_valid_command_id(command_id):
        raise ValueError(f"非法命令 ID: {command_id!r}")
    return {"v": PROTOCOL_VERSION, "id": command_id, "op": "stop"}


def make_get_command(command_id: str | None = None) -> dict[str, Any]:
    cid = command_id or new_command_id("get")
    if not is_valid_command_id(cid):
        raise ValueError(f"非法命令 ID: {cid!r}")
    return {"v": PROTOCOL_VERSION, "id": cid, "op": "get"}


def to_compact_json(payload: dict[str, Any]) -> str:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


@dataclass(frozen=True)
class TelemetrySample:
    """强类型单帧遥测样本。"""

    seq: int
    temp_c: float
    humidity_pct: float
    light_lux: int
    smoke_pct: int
    window_pct: int
    fan_pct: int
    light_pct: int
    safety: str = "ok"
    source: str = "stm32"
    timestamp: str = ""

    @classmethod
    def from_mqtt_dict(cls, data: dict[str, Any], timestamp: str = "") -> "TelemetrySample":
        sensors = data.get("sensors")
        actuators = data.get("actuators")
        if not isinstance(sensors, dict) or not isinstance(actuators, dict):
            raise ValueError("遥测缺少 sensors 或 actuators 对象")
        return cls(
            seq=int(data.get("seq", 0)),
            temp_c=float(sensors.get("temp_c", 0.0)),
            humidity_pct=float(sensors.get("humidity_pct", 0.0)),
            light_lux=int(round(float(sensors.get("light_lux", 0)))),
            smoke_pct=int(round(float(sensors.get("smoke_pct", 0)))),
            window_pct=int(actuators.get("window_pct", 0)),
            fan_pct=int(actuators.get("fan_pct", 0)),
            light_pct=int(actuators.get("light_pct", 0)),
            safety=str(data.get("safety", "ok")),
            source=str(data.get("source", "stm32")),
            timestamp=timestamp,
        )

    @classmethod
    def from_csv_row(cls, row: dict[str, str]) -> "TelemetrySample":
        return cls(
            seq=int(row.get("seq", 0)),
            temp_c=float(row.get("temp_c", 0.0)),
            humidity_pct=float(row.get("humidity_pct", 0.0)),
            light_lux=int(round(float(row.get("light_lux", 0)))),
            smoke_pct=int(round(float(row.get("smoke_pct", 0)))),
            window_pct=int(row.get("window_pct", 0)),
            fan_pct=int(row.get("fan_pct", 0)),
            light_pct=int(row.get("light_pct", 0)),
            safety=str(row.get("safety", "ok")),
            source=str(row.get("source", "csv")),
            timestamp=str(row.get("timestamp", "")),
        )

    def to_mqtt_dict(self) -> dict[str, Any]:
        return {
            "v": PROTOCOL_VERSION,
            "seq": self.seq,
            "sensors": {
                "temp_c": round(self.temp_c, 1),
                "humidity_pct": round(self.humidity_pct, 1),
                "light_lux": self.light_lux,
                "smoke_pct": self.smoke_pct,
            },
            "actuators": {
                "window_pct": self.window_pct,
                "fan_pct": self.fan_pct,
                "light_pct": self.light_pct,
            },
            "safety": self.safety,
            "source": self.source,
        }
