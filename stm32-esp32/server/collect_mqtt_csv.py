"""LabGuard 实机 MQTT 遥测 CSV 采集器（带断线自动重连与硬安全自动标注）。"""

from __future__ import annotations

import argparse
import csv
import json
import time
import uuid
from datetime import datetime
from pathlib import Path

from config import DEFAULT_DATASETS_DIR
from mqtt_client import MqttClient
from protocol import CSV_FIELDNAMES, SMOKE_ALARM_ON_PCT, TELEMETRY_TOPIC


def parse_telemetry_row(
    payload_text: str,
    anomaly_flag: int,
    anomaly_type: str,
) -> dict[str, object] | None:
    try:
        data = json.loads(payload_text)
    except json.JSONDecodeError:
        return None
    if not isinstance(data, dict):
        return None
    sensors = data.get("sensors")
    actuators = data.get("actuators")
    if not isinstance(sensors, dict) or not isinstance(actuators, dict):
        return None

    smoke = int(round(float(sensors.get("smoke_pct", 0))))
    safety = str(data.get("safety", "ok"))
    auto_anom = anomaly_flag
    auto_type = anomaly_type
    auto_notify = 1 if anomaly_flag else 0

    # 自动捕获硬件急停或烟雾超限，防止实机录制漏标
    if safety == "estop":
        auto_anom, auto_type, auto_notify = 1, "estop", 1
    elif smoke >= SMOKE_ALARM_ON_PCT:
        auto_anom, auto_type, auto_notify = 1, "smoke_alert", 1

    return {
        "timestamp": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "seq": data.get("seq", 0),
        "temp_c": sensors.get("temp_c", 0.0),
        "humidity_pct": sensors.get("humidity_pct", 0.0),
        "light_lux": sensors.get("light_lux", 0),
        "smoke_pct": smoke,
        "window_pct": actuators.get("window_pct", 0),
        "fan_pct": actuators.get("fan_pct", 0),
        "light_pct": actuators.get("light_pct", 0),
        "safety": safety,
        "source": data.get("source", "stm32"),
        "is_anomaly": auto_anom,
        "anomaly_type": auto_type,
        "notify_admin": auto_notify,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="订阅 LabGuard MQTT 遥测并保存为标准 CSV")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--username", default="")
    parser.add_argument("--password", default="")
    parser.add_argument("--output", default=str(DEFAULT_DATASETS_DIR / "real_telemetry.csv"))
    parser.add_argument("--max-rows", type=int, default=0)
    parser.add_argument("--interval-sec", type=float, default=1.0)
    parser.add_argument("--label", type=int, default=0, choices=[0, 1])
    parser.add_argument("--anomaly-type", default="normal")
    args = parser.parse_args()

    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    write_header = not out_path.exists() or out_path.stat().st_size == 0

    client = MqttClient(
        args.host,
        args.port,
        client_id=f"labguard-collector-{uuid.uuid4().hex[:8]}",
        username=args.username,
        password=args.password,
    )
    client.connect()
    client.subscribe([TELEMETRY_TOPIC], qos=1)
    print(f"已连接 {args.host}:{args.port}，开始采集至 {out_path}（Ctrl+C 退出）")

    count = 0
    last_saved = 0.0
    try:
        with out_path.open("a", newline="", encoding="utf-8-sig") as f:
            writer = csv.DictWriter(f, fieldnames=CSV_FIELDNAMES)
            if write_header:
                writer.writeheader()
                f.flush()
            while True:
                try:
                    msg = client.receive(timeout=1.0)
                    client.maybe_ping()
                except (ConnectionError, OSError) as exc:
                    print(f"连接中断({exc})，2 秒后重连...")
                    time.sleep(2.0)
                    client.reconnect()
                    continue
                if msg is None or msg.topic != TELEMETRY_TOPIC:
                    continue
                now = time.monotonic()
                if args.interval_sec > 0 and (now - last_saved) < args.interval_sec:
                    continue
                row = parse_telemetry_row(msg.payload, args.label, args.anomaly_type)
                if row is None:
                    continue
                writer.writerow(row)
                f.flush()
                last_saved = now
                count += 1
                if count == 1 or count % 20 == 0:
                    print(
                        f"已采集 {count} 条 | seq={row['seq']} T={row['temp_c']}C "
                        f"H={row['humidity_pct']}% LIT={row['light_lux']}% SM={row['smoke_pct']}%"
                    )
                if args.max_rows > 0 and count >= args.max_rows:
                    break
    except KeyboardInterrupt:
        print(f"\n用户中断，共保存 {count} 条记录")
    finally:
        client.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
