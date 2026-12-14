"""归档并导出实机硬件已发送与持续采集的全部遥测、指令、ACK 与事件数据，用于 Laya 后续微调训练。

数据来源：
  1. teammate-kit/data/mqtt-events-live.txt（实时 MQTT 原始抓包 JSONL，覆盖自联调起全量报文）
  2. 可选：MySQL labguard_telemetry 表（补充边缘侧 Laya 决策动作、置信度与退化风险）

输出（默认写到 laya-service/data/hardware_capture/）：
  - hardware_telemetry.csv             标准 v1.1 训练 CSV（与 date/lab_train_normal_3000.csv 同列，可直接喂给 augment_dataset.py）
  - hardware_telemetry_samples.jsonl   含 BuildStateText 同分布 state_text 与 previous 配对的训练语料
  - hardware_events_commands.jsonl     全部硬件事件、指令下发、ACK 与在线状态时间线（用于回放与异常标注）
  - capture_summary.json               本次归档统计报告（条数、时间跨度、传感极值与均值）

用法：
  py -3 laya-service/export_live_dataset.py
  py -3 laya-service/export_live_dataset.py --mysql-host 192.168.100.101 --mysql-port 3307 --mysql-user root
"""

import argparse
import collections
import csv
import datetime
import json
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "laya-service"))
from augment_dataset import build_state_text, TARGETS  # noqa: E402

DEFAULT_MQTT_LOG = ROOT / "teammate-kit" / "data" / "mqtt-events-live.txt"
DEFAULT_OUT_DIR = ROOT / "laya-service" / "data" / "hardware_capture"
DEFAULT_MYSQL_BIN = r"D:\develop\mysql-8.0.34-winx64\bin\mysql.exe"


def parse_iso_local(ts_str):
    if not ts_str:
        return "", 0
    dt = datetime.datetime.fromisoformat(ts_str.replace("Z", "+00:00"))
    local_dt = dt.astimezone(datetime.timezone(datetime.timedelta(hours=8)))
    return local_dt.strftime("%Y-%m-%d %H:%M:%S"), int(dt.timestamp() * 1000)


def extract_telemetry_row(received_at, payload):
    if not isinstance(payload, dict):
        return None
    sensors = payload.get("sensors") if isinstance(payload.get("sensors"), dict) else payload
    actuators = payload.get("actuators") if isinstance(payload.get("actuators"), dict) else {}

    def num(obj, *keys):
        for k in keys:
            v = obj.get(k)
            if isinstance(v, (int, float)):
                return float(v)
            if isinstance(v, str):
                try:
                    return float(v.strip())
                except ValueError:
                    pass
        return None

    temp_c = num(sensors, "temp_c", "tempC", "celsius")
    hum = num(sensors, "humidity_pct", "humidity", "humidityPct")
    lux = num(sensors, "light_lux", "lux")
    smoke = num(sensors, "smoke_pct", "smoke", "smoke_ppm")
    if temp_c is None and hum is None and lux is None and smoke is None:
        return None

    ts_fmt, ts_ms = parse_iso_local(received_at)
    safety = str(payload.get("safety") or "ok")
    source = str(payload.get("source") or "stm32")
    seq = payload.get("seq")
    return {
        "timestamp": ts_fmt,
        "received_at_ms": ts_ms,
        "received_at_iso": received_at,
        "seq": int(seq) if isinstance(seq, (int, float)) else None,
        "temp_c": round(temp_c, 2) if temp_c is not None else None,
        "humidity_pct": round(hum, 2) if hum is not None else None,
        "light_lux": int(round(lux)) if lux is not None else None,
        "smoke_pct": int(round(smoke)) if smoke is not None else None,
        "window_pct": int(round(num(actuators, "window_pct", "windowPct") or 0)),
        "fan_pct": int(round(num(actuators, "fan_pct", "fanPct") or 0)),
        "light_pct": int(round(num(actuators, "light_pct", "lightPct") or 0)),
        "safety": safety,
        "source": source,
    }


def load_mysql_decisions(mysql_bin, host, port, user, password, database):
    """按 (seq, received_at_sec) 读取 MySQL 中已落库的 Laya 决策，补充到导出样本中。"""
    if not password or not pathlib.Path(mysql_bin).exists():
        return {}
    import os
    env = os.environ.copy()
    env["MYSQL_PWD"] = password
    sql = (
        "SELECT seq, received_at, decision_action, decision_confidence, degrade_risk "
        "FROM labguard_telemetry ORDER BY id ASC;"
    )
    try:
        proc = subprocess.run(
            [mysql_bin, "-h", host, "-P", str(port), "-u", user, "-N", "-B", database, "-e", sql],
            env=env, capture_output=True, text=True, timeout=10, check=True,
        )
    except Exception as exc:
        print(f"[export] MySQL 决策补充跳过（不影响 MQTT 全量导出）：{exc}", file=sys.stderr)
        return {}

    decisions = {}
    for line in proc.stdout.splitlines():
        parts = line.split("\t")
        if len(parts) < 5:
            continue
        seq_s, ts_s, act, conf_s, risk_s = parts[:5]
        if seq_s == "NULL" or act == "NULL":
            continue
        try:
            key = (int(seq_s), int(ts_s) // 10000)
            decisions[key] = {
                "decision_action": act,
                "decision_confidence": None if conf_s == "NULL" else float(conf_s),
                "degrade_risk": None if risk_s == "NULL" else float(risk_s),
            }
        except ValueError:
            continue
    return decisions


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mqtt-log", default=str(DEFAULT_MQTT_LOG))
    parser.add_argument("--out-dir", default=str(DEFAULT_OUT_DIR))
    parser.add_argument("--temp-max", type=float, default=24.0,
                        help="构造 state_text 时使用的温度上限（默认 24.0 对齐实机配置）")
    parser.add_argument("--mysql-bin", default=DEFAULT_MYSQL_BIN)
    parser.add_argument("--mysql-host", default="")
    parser.add_argument("--mysql-port", type=int, default=3307)
    parser.add_argument("--mysql-user", default="root")
    parser.add_argument("--mysql-password-env", default="LABGUARD_RDS_PASSWORD")
    parser.add_argument("--mysql-db", default="labguard")
    args = parser.parse_args()

    log_path = pathlib.Path(args.mqtt_log)
    if not log_path.exists():
        print(f"找不到实时抓包文件：{log_path}", file=sys.stderr)
        return 2

    import os
    mysql_pwd = os.environ.get(args.mysql_password_env, "")
    decisions = (
        load_mysql_decisions(args.mysql_bin, args.mysql_host, args.mysql_port,
                             args.mysql_user, mysql_pwd, args.mysql_db)
        if args.mysql_host else {}
    )

    targets = dict(TARGETS)
    targets["temp_max"] = args.temp_max

    telemetry_rows = []
    events_commands = []
    topic_counts = collections.Counter()

    for line in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            rec = json.loads(line)
        except json.JSONDecodeError:
            continue
        topic = rec.get("topic", "")
        topic_counts[topic] += 1
        if topic == "labguard/stm32/telemetry":
            row = extract_telemetry_row(rec.get("received_at"), rec.get("payload"))
            if row is not None:
                telemetry_rows.append(row)
        elif topic in (
            "labguard/stm32/event",
            "labguard/esp32/command",
            "labguard/esp32/ack",
            "labguard/esp32/status",
            "labguard/stm32/status",
        ):
            events_commands.append(rec)

    out_dir = pathlib.Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. 导出标准训练 CSV（与 date/lab_train_normal_3000.csv 字段 100% 兼容）
    csv_path = out_dir / "hardware_telemetry.csv"
    csv_fields = [
        "timestamp", "seq", "temp_c", "humidity_pct", "light_lux", "smoke_pct",
        "window_pct", "fan_pct", "light_pct", "safety", "source",
        "is_anomaly", "anomaly_type", "notify_admin",
    ]
    with csv_path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=csv_fields)
        writer.writeheader()
        for row in telemetry_rows:
            is_estop = row["safety"].lower() == "estop"
            is_smoke = row["smoke_pct"] is not None and row["smoke_pct"] >= targets["smoke_threshold"]
            anomaly_type = "estop" if is_estop else ("smoke_alert" if is_smoke else "normal")
            writer.writerow({
                "timestamp": row["timestamp"],
                "seq": "" if row["seq"] is None else row["seq"],
                "temp_c": "" if row["temp_c"] is None else row["temp_c"],
                "humidity_pct": "" if row["humidity_pct"] is None else row["humidity_pct"],
                "light_lux": "" if row["light_lux"] is None else row["light_lux"],
                "smoke_pct": "" if row["smoke_pct"] is None else row["smoke_pct"],
                "window_pct": row["window_pct"],
                "fan_pct": row["fan_pct"],
                "light_pct": row["light_pct"],
                "safety": row["safety"],
                "source": row["source"],
                "is_anomaly": 1 if (is_estop or is_smoke) else 0,
                "anomaly_type": anomaly_type,
                "notify_admin": 1 if (is_estop or is_smoke) else 0,
            })

    # 2. 导出含 BuildStateText state_text 的训练 JSONL（自动处理 STM32 重启 seq 归零）
    jsonl_path = out_dir / "hardware_telemetry_samples.jsonl"
    prev_tel = None
    prev_seq = None
    with jsonl_path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in telemetry_rows:
            cur_seq = row["seq"]
            if prev_seq is not None and cur_seq is not None and cur_seq < prev_seq:
                prev_tel = None  # STM32 重启导致 seq 归零，重置趋势基线
            cur_tel = {
                "tempC": row["temp_c"],
                "humidityPct": row["humidity_pct"],
                "lux": None if row["light_lux"] is None else float(row["light_lux"]),
                "smokePpm": None if row["smoke_pct"] is None else float(row["smoke_pct"]),
                "gasPpm": None,
                "safety": row["safety"],
            }
            state_text = build_state_text(cur_tel, prev_tel, targets)
            dec = decisions.get((cur_seq, row["received_at_ms"] // 10000), {}) if cur_seq is not None else {}
            sample = {
                "timestamp": row["timestamp"],
                "received_at_ms": row["received_at_ms"],
                "seq": cur_seq,
                "state_text": state_text,
                "sensors": {
                    "temp_c": row["temp_c"],
                    "humidity_pct": row["humidity_pct"],
                    "light_lux": row["light_lux"],
                    "smoke_pct": row["smoke_pct"],
                },
                "actuators": {
                    "window_pct": row["window_pct"],
                    "fan_pct": row["fan_pct"],
                    "light_pct": row["light_pct"],
                },
                "safety": row["safety"],
                "source": row["source"],
                "edge_decision_action": dec.get("decision_action"),
                "edge_decision_confidence": dec.get("decision_confidence"),
                "edge_degrade_risk": dec.get("degrade_risk"),
            }
            handle.write(json.dumps(sample, ensure_ascii=False) + "\n")
            prev_tel = cur_tel
            prev_seq = cur_seq

    # 3. 导出事件、命令与 ACK 全量时间线
    ev_path = out_dir / "hardware_events_commands.jsonl"
    with ev_path.open("w", encoding="utf-8", newline="\n") as handle:
        for rec in events_commands:
            handle.write(json.dumps(rec, ensure_ascii=False) + "\n")

    # 4. 汇总统计报告
    temps = [r["temp_c"] for r in telemetry_rows if r["temp_c"] is not None]
    hums = [r["humidity_pct"] for r in telemetry_rows if r["humidity_pct"] is not None]
    luxes = [r["light_lux"] for r in telemetry_rows if r["light_lux"] is not None]
    smokes = [r["smoke_pct"] for r in telemetry_rows if r["smoke_pct"] is not None]

    def stat(vals):
        if not vals:
            return None
        return {"min": min(vals), "max": max(vals), "avg": round(sum(vals) / len(vals), 2)}

    summary = {
        "exported_at": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "source_mqtt_log": str(log_path),
        "telemetry_count": len(telemetry_rows),
        "events_commands_count": len(events_commands),
        "mysql_decisions_matched": len(decisions),
        "time_span": {
            "first": telemetry_rows[0]["timestamp"] if telemetry_rows else None,
            "last": telemetry_rows[-1]["timestamp"] if telemetry_rows else None,
        },
        "topic_counts": dict(topic_counts),
        "sensor_stats": {
            "temp_c": stat(temps),
            "humidity_pct": stat(hums),
            "light_lux": stat(luxes),
            "smoke_pct": stat(smokes),
        },
        "files": {
            "csv": str(csv_path),
            "samples_jsonl": str(jsonl_path),
            "events_commands_jsonl": str(ev_path),
        },
    }
    summary_path = out_dir / "capture_summary.json"
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
