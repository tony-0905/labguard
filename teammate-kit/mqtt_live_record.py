"""稳定的 MQTT 实时记录器（paho-mqtt），订阅 labguard/# 并落盘 JSONL。

与 mqtt_record.py 的区别：不依赖 mosquitto_sub，断线自动重连，适合长时间联调。
"""
import argparse
import json
import pathlib
from datetime import datetime, timezone

import paho.mqtt.client as mqtt

ROOT = pathlib.Path(__file__).resolve().parent
DATA = ROOT / "data"
EVENTS = DATA / "mqtt-events-live.txt"
LATEST = DATA / "latest-live.json"


def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def load_credentials(path: pathlib.Path):
    values = {}
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values.get("username", ""), values.get("password", "")


def on_connect(client, userdata, flags, reason_code, properties=None):
    print(f"[{now()}] CONNECT rc={reason_code}", flush=True)
    client.subscribe("labguard/#", qos=1)


def on_disconnect(client, userdata, flags, reason_code, properties=None):
    print(f"[{now()}] DISCONNECT rc={reason_code}", flush=True)


def on_message(client, userdata, msg):
    payload = msg.payload.decode("utf-8", "replace")
    try:
        payload_json = json.loads(payload)
    except json.JSONDecodeError:
        payload_json = None
    record = {
        "received_at": now(),
        "topic": msg.topic,
        "qos": msg.qos,
        "retain": bool(msg.retain),
        "payload": payload_json if payload_json is not None else payload,
    }
    DATA.mkdir(parents=True, exist_ok=True)
    with EVENTS.open("a", encoding="utf-8", newline="\n") as output:
        output.write(json.dumps(record, ensure_ascii=False) + "\n")
        output.flush()
    with LATEST.open("w", encoding="utf-8", newline="\n") as output:
        json.dump(record, output, ensure_ascii=False)
        output.write("\n")
    print(f"[{record['received_at']}] {msg.topic} (retain={msg.retain}) {payload}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="192.168.100.101")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--credentials-file", default=str(ROOT / "broker" / "credentials.txt"))
    args = parser.parse_args()

    username, password = load_credentials(pathlib.Path(args.credentials_file))
    client = mqtt.Client(
        callback_api_version=mqtt.CallbackAPIVersion.VERSION2,
        client_id="labguard-recorder",
        protocol=mqtt.MQTTv311,
        clean_session=True,
    )
    client.username_pw_set(username, password)
    client.reconnect_delay_set(min_delay=1, max_delay=10)
    client.on_connect = on_connect
    client.on_disconnect = on_disconnect
    client.on_message = on_message
    print(f"记录器连接 {args.host}:{args.port}，写入 {EVENTS}", flush=True)
    client.connect(args.host, args.port, keepalive=30)
    client.loop_forever(retry_first_connection=True)


if __name__ == "__main__":
    main()
