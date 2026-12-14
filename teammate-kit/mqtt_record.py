"""Record the complete ESP32/STM32 MQTT exchange for local agents."""

from __future__ import annotations

import argparse
import hashlib
import json
import msvcrt
import os
import socket
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

from pc_mqtt_console import BROKER_HOST, BROKER_PORT, connection_options, load_credentials, mqtt_binary


ROOT = Path(__file__).resolve().parent
DATA_DIR = ROOT / "data"
EVENTS_PATH = DATA_DIR / "mqtt-events.txt"
LATEST_PATH = DATA_DIR / "latest-state.json"
LOCK_PATH = DATA_DIR / ".mqtt-recorder.lock"
TOPICS = ("labguard/esp32/#", "labguard/stm32/#")


def now_utc() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def json_text(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def save_latest(latest: dict[str, object]) -> None:
    temporary = LATEST_PATH.with_suffix(".json.tmp")
    with temporary.open("w", encoding="utf-8", newline="\n") as output:
        output.write(json_text(latest) + "\n")
        output.flush()
        os.fsync(output.fileno())
    for attempt in range(5):
        try:
            os.replace(temporary, LATEST_PATH)
            return
        except PermissionError:
            if attempt == 4:
                raise
            time.sleep(0.05)


def initial_latest() -> dict[str, object]:
    if LATEST_PATH.exists():
        try:
            existing = json.loads(LATEST_PATH.read_text(encoding="utf-8"))
            if isinstance(existing, dict):
                return existing
        except (OSError, json.JSONDecodeError):
            pass
    return {
        "updated_at": None,
        "status": None,
        "modules": {},
        "last_command": None,
        "last_ack": None,
        "last_reply": None,
    }


def append_record(events, record: dict[str, object]) -> None:
    events.write(json_text(record) + "\n")
    events.flush()
    os.fsync(events.fileno())


def record_mqtt_line(events, latest: dict[str, object], line: str) -> bool:
    received_at = now_utc()
    try:
        mqtt = json.loads(line)
    except json.JSONDecodeError:
        append_record(events, {"kind": "recorder_error", "received_at": received_at, "message": line})
        print(f"[{received_at}] MQTT client output: {line}", flush=True)
        return False
    if not isinstance(mqtt, dict) or not isinstance(mqtt.get("topic"), str):
        append_record(events, {"kind": "recorder_error", "received_at": received_at, "message": line})
        return False

    topic = mqtt["topic"]
    payload_text = mqtt.get("payload", "")
    if not isinstance(payload_text, str):
        payload_text = str(payload_text)
    try:
        payload_json: object = json.loads(payload_text)
    except json.JSONDecodeError:
        payload_json = None

    record: dict[str, object] = {
        "kind": "mqtt",
        "received_at": received_at,
        "mqtt": mqtt,
    }
    if payload_json is not None:
        record["payload_json"] = payload_json
    append_record(events, record)

    value = payload_json if payload_json is not None else payload_text
    snapshot = {"received_at": received_at, "retained": bool(mqtt.get("retain")), "value": value}
    if topic == "labguard/esp32/status":
        latest["status"] = snapshot
    elif topic.startswith("labguard/esp32/state/"):
        module = topic[len("labguard/esp32/state/"):]
        if module:
            latest.setdefault("modules", {})[module] = snapshot
    elif topic == "labguard/esp32/command":
        latest["last_command"] = snapshot
    elif topic == "labguard/esp32/ack":
        latest["last_ack"] = snapshot
    elif topic == "labguard/esp32/reply":
        latest["last_reply"] = snapshot
    latest["updated_at"] = received_at
    save_latest(latest)
    print(f"[{received_at}] {topic} {payload_text}", flush=True)
    return True


def acquire_single_writer():
    lock = LOCK_PATH.open("a+b")
    lock.seek(0, os.SEEK_END)
    if lock.tell() == 0:
        lock.write(b"1")
        lock.flush()
    lock.seek(0)
    try:
        msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
    except OSError as exc:
        lock.close()
        raise RuntimeError("MQTT 记录器已经在运行，请不要重复启动") from exc
    return lock


def default_client_id() -> str:
    identity = f"{socket.gethostname()}:{ROOT}".encode("utf-8")
    return "lg-rec-" + hashlib.sha256(identity).hexdigest()[:12]


def run_recorder(max_events: int = 0, host: str = BROKER_HOST, port: str = BROKER_PORT,
                 credentials_file: Path | None = None, client_id: str | None = None) -> None:
    DATA_DIR.mkdir(exist_ok=True)
    lock = acquire_single_writer()
    process: subprocess.Popen[str] | None = None
    try:
        username, password = load_credentials(credentials_file)
        client_id = client_id or default_client_id()
        latest = initial_latest()
        recorded = 0
        with EVENTS_PATH.open("a", encoding="utf-8", newline="\n", buffering=1) as events:
            print(f"实时记录到 {EVENTS_PATH}")
            print(f"最新状态在 {LATEST_PATH}")
            print(f"MQTT 服务端 {host}:{port}；记录器 ID {client_id}")
            print("按 Ctrl+C 停止记录。\n")
            while True:
                command = [
                    mqtt_binary("mosquitto_sub"),
                    *connection_options(username, password, host, port),
                    "-q", "1", "-c", "-i", client_id,
                    "-F", "%j",
                ]
                for topic in TOPICS:
                    command.extend(("-t", topic))
                process = subprocess.Popen(
                    command,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    bufsize=1,
                )
                assert process.stdout is not None
                for line in process.stdout:
                    if record_mqtt_line(events, latest, line.rstrip("\r\n")):
                        recorded += 1
                        if max_events and recorded >= max_events:
                            return
                exit_code = process.wait()
                append_record(events, {
                    "kind": "recorder_error",
                    "received_at": now_utc(),
                    "message": f"mosquitto_sub exited with code {exit_code}; restarting",
                })
                print(f"MQTT 订阅进程退出（{exit_code}），2 秒后重连。", flush=True)
                time.sleep(2)
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
        lock.close()


def main() -> int:
    parser = argparse.ArgumentParser(description="Record LabGuard MQTT messages into text and snapshot files")
    parser.add_argument("--max-events", type=int, default=0, help="stop after N MQTT events (for verification)")
    parser.add_argument("--host", default=BROKER_HOST, help="MQTT broker address")
    parser.add_argument("--port", default=BROKER_PORT, help="MQTT broker port")
    parser.add_argument("--credentials-file", type=Path, default=ROOT / "broker" / "credentials.txt")
    parser.add_argument("--client-id", default=None, help="unique MQTT client ID for this recorder")
    args = parser.parse_args()
    try:
        run_recorder(args.max_events, args.host, args.port, args.credentials_file, args.client_id)
    except KeyboardInterrupt:
        print("\nMQTT 记录已停止。")
    except (OSError, RuntimeError) as exc:
        print(f"MQTT 记录器无法启动：{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
