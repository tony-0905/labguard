"""LabGuard 状态热窗口、SQLite 持久化审计与 JSONL 决策归档层。

对应华为云协同架构的本地零依赖等效实现：
- 内存热窗口（deque）：等效 Redis 最新 3 分钟遥测缓存与设备在线态；
- SQLite 数据库：等效 RDS 结构化遥测历史与命令/决策审计表；
- JSONL 归档文件：等效 OBS 非结构化决策日志归档，供赛场回放。
"""

from __future__ import annotations

import contextlib
import json
import sqlite3
import threading
from collections import deque
from collections.abc import Iterator
from datetime import datetime
from pathlib import Path
from typing import Any

from config import DEFAULT_DATA_DIR
from protocol import TelemetrySample


class LabGuardStorage:
    def __init__(
        self,
        data_dir: Path | str | None = None,
        hot_window_size: int = 120,
    ) -> None:
        self.data_dir = Path(data_dir) if data_dir else DEFAULT_DATA_DIR
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = self.data_dir / "labguard.db"
        self.archive_path = self.data_dir / "decision_archive.jsonl"
        self._lock = threading.RLock()
        self.hot_telemetry: deque[dict[str, Any]] = deque(maxlen=hot_window_size)
        self.hot_events: deque[dict[str, Any]] = deque(maxlen=100)
        self.hot_decisions: deque[dict[str, Any]] = deque(maxlen=100)
        self._init_db()

    @contextlib.contextmanager
    def _connect(self) -> Iterator[sqlite3.Connection]:
        conn = sqlite3.connect(str(self.db_path), timeout=5.0)
        conn.row_factory = sqlite3.Row
        try:
            with conn:
                yield conn
        finally:
            conn.close()

    def _init_db(self) -> None:
        with self._lock, self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS telemetry_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts TEXT NOT NULL,
                    seq INTEGER NOT NULL,
                    temp_c REAL NOT NULL,
                    humidity_pct REAL NOT NULL,
                    light_lux INTEGER NOT NULL,
                    smoke_pct INTEGER NOT NULL,
                    window_pct INTEGER NOT NULL,
                    fan_pct INTEGER NOT NULL,
                    light_pct INTEGER NOT NULL,
                    safety TEXT NOT NULL,
                    source TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS command_audit (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts TEXT NOT NULL,
                    command_id TEXT NOT NULL,
                    goal TEXT NOT NULL,
                    planner TEXT NOT NULL,
                    targets_json TEXT NOT NULL,
                    ack_status TEXT NOT NULL,
                    before_temp REAL,
                    after_temp REAL,
                    converged INTEGER NOT NULL,
                    detail TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS event_audit (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts TEXT NOT NULL,
                    code TEXT NOT NULL,
                    message TEXT NOT NULL,
                    source TEXT NOT NULL
                );
                """
            )

    @staticmethod
    def _now_str() -> str:
        return datetime.now().strftime("%Y-%m-%d %H:%M:%S")

    def record_telemetry(self, sample: TelemetrySample) -> dict[str, Any]:
        ts = sample.timestamp or self._now_str()
        item = {
            "ts": ts,
            "seq": sample.seq,
            "temp_c": round(sample.temp_c, 1),
            "humidity_pct": round(sample.humidity_pct, 1),
            "light_lux": sample.light_lux,
            "smoke_pct": sample.smoke_pct,
            "window_pct": sample.window_pct,
            "fan_pct": sample.fan_pct,
            "light_pct": sample.light_pct,
            "safety": sample.safety,
            "source": sample.source,
        }
        with self._lock:
            self.hot_telemetry.append(item)
            with self._connect() as conn:
                conn.execute(
                    """
                    INSERT INTO telemetry_history
                    (ts, seq, temp_c, humidity_pct, light_lux, smoke_pct,
                     window_pct, fan_pct, light_pct, safety, source)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        item["ts"],
                        item["seq"],
                        item["temp_c"],
                        item["humidity_pct"],
                        item["light_lux"],
                        item["smoke_pct"],
                        item["window_pct"],
                        item["fan_pct"],
                        item["light_pct"],
                        item["safety"],
                        item["source"],
                    ),
                )
        return item

    def record_event(self, code: str, message: str, source: str = "stm32") -> dict[str, Any]:
        item = {"ts": self._now_str(), "code": code, "message": message, "source": source}
        with self._lock:
            self.hot_events.append(item)
            with self._connect() as conn:
                conn.execute(
                    "INSERT INTO event_audit (ts, code, message, source) VALUES (?, ?, ?, ?)",
                    (item["ts"], code, message, source),
                )
        return item

    def record_decision(
        self,
        command_id: str,
        goal: str,
        planner: str,
        targets: dict[str, int],
        ack_status: str,
        before_temp: float | None,
        after_temp: float | None,
        converged: bool,
        detail: str,
        extra: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        ts = self._now_str()
        record = {
            "ts": ts,
            "command_id": command_id,
            "goal": goal,
            "planner": planner,
            "targets": targets,
            "ack_status": ack_status,
            "before_temp": before_temp,
            "after_temp": after_temp,
            "converged": converged,
            "detail": detail,
            "extra": extra or {},
        }
        with self._lock:
            self.hot_decisions.append(record)
            with self._connect() as conn:
                conn.execute(
                    """
                    INSERT INTO command_audit
                    (ts, command_id, goal, planner, targets_json, ack_status,
                     before_temp, after_temp, converged, detail)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        ts,
                        command_id,
                        goal,
                        planner,
                        json.dumps(targets, ensure_ascii=False),
                        ack_status,
                        before_temp,
                        after_temp,
                        1 if converged else 0,
                        detail,
                    ),
                )
            with self.archive_path.open("a", encoding="utf-8") as f:
                f.write(json.dumps(record, ensure_ascii=False) + "\n")
        return record

    def get_recent_telemetry(self, limit: int = 60) -> list[dict[str, Any]]:
        with self._lock:
            return list(self.hot_telemetry)[-limit:]

    def get_recent_events(self, limit: int = 30) -> list[dict[str, Any]]:
        with self._lock:
            return list(self.hot_events)[-limit:]

    def get_recent_decisions(self, limit: int = 30) -> list[dict[str, Any]]:
        with self._lock:
            return list(self.hot_decisions)[-limit:]

    def count_records(self) -> dict[str, int]:
        with self._lock, self._connect() as conn:
            t_cnt = conn.execute("SELECT COUNT(*) FROM telemetry_history").fetchone()[0]
            c_cnt = conn.execute("SELECT COUNT(*) FROM command_audit").fetchone()[0]
            e_cnt = conn.execute("SELECT COUNT(*) FROM event_audit").fetchone()[0]
            return {"telemetry": t_cnt, "commands": c_cnt, "events": e_cnt}
