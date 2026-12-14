"""Small, dependency-free console for the LabGuard ESP32 MQTT protocol."""

from __future__ import annotations

import json
import argparse
import shlex
import shutil
import subprocess
import sys
import threading
import uuid
from pathlib import Path


ROOT = Path(__file__).resolve().parent
BROKER_HOST = "127.0.0.1"
BROKER_PORT = "1883"
COMMAND_TOPIC = "labguard/esp32/command"
TOPICS_TO_WATCH = (
    "labguard/esp32/status",
    "labguard/esp32/ack",
    "labguard/esp32/state/+",
    "labguard/esp32/reply",
)


def load_credentials(path: Path | None = None) -> tuple[str, str]:
    path = path or ROOT / "broker" / "credentials.txt"
    settings: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            settings[key] = value
    username = settings.get("username", "")
    password = settings.get("password", "")
    if not username or not password:
        raise RuntimeError(f"{path} 缺少 MQTT 用户名或密码")
    return username, password


def mqtt_binary(name: str) -> str:
    installed = shutil.which(name)
    if installed:
        return installed
    for directory in (Path("G:/Mosquitto"), Path("C:/Program Files/Mosquitto")):
        candidate = directory / f"{name}.exe"
        if candidate.exists():
            return str(candidate)
    raise RuntimeError(f"找不到 {name}.exe")


def connection_options(username: str, password: str, host: str = BROKER_HOST, port: str = BROKER_PORT) -> list[str]:
    return ["-h", host, "-p", port, "-u", username, "-P", password]


def publish(username: str, password: str, payload: str, host: str = BROKER_HOST, port: str = BROKER_PORT) -> None:
    command = [
        mqtt_binary("mosquitto_pub"),
        *connection_options(username, password, host, port),
        "-q", "1", "-t", COMMAND_TOPIC, "-m", payload,
    ]
    subprocess.run(command, check=True)


def send_input(username: str, password: str, words: list[str], host: str = BROKER_HOST, port: str = BROKER_PORT) -> None:
    if words == ["ping"]:
        publish(username, password, "PING", host, port)
        print("已发送 PING；等待 labguard/esp32/reply PONG")
        return

    if len(words) < 2 or len(words) > 3:
        raise ValueError("用法：demo set 42 | demo get | ping | exit")
    module, operation = words[:2]
    if not module.replace("_", "").replace("-", "").isalnum() or len(module) > 24:
        raise ValueError("模块名只能使用字母、数字、_、-，最多 24 字符")
    if operation not in ("set", "get"):
        raise ValueError("当前控制台只发送 set 和 get 操作")
    if operation == "set" and len(words) != 3:
        raise ValueError("set 操作需要整数值，例如 demo set 42")
    if operation == "get" and len(words) != 2:
        raise ValueError("get 操作不需要值，例如 demo get")

    message: dict[str, object] = {
        "v": 1,
        "id": uuid.uuid4().hex[:12],
        "module": module,
        "op": operation,
    }
    if operation == "set":
        try:
            message["value"] = int(words[2], 10)
        except ValueError as exc:
            raise ValueError("set 的值必须是整数") from exc

    publish(username, password, json.dumps(message, ensure_ascii=False, separators=(",", ":")), host, port)
    print(f"已发送命令 id={message['id']}，等待 ACK 和状态上报")


def display_messages(stream) -> None:
    for raw in stream:
        line = raw.rstrip("\r\n")
        if not line:
            continue
        topic, _, payload = line.partition(" ")
        try:
            data = json.loads(payload)
            payload = json.dumps(data, ensure_ascii=False, separators=(",", ":"))
        except json.JSONDecodeError:
            pass
        print(f"\n[收到] {topic} {payload}", flush=True)


def interactive(username: str, password: str, host: str = BROKER_HOST, port: str = BROKER_PORT) -> None:
    command = [mqtt_binary("mosquitto_sub"), *connection_options(username, password, host, port), "-v"]
    for topic in TOPICS_TO_WATCH:
        command.extend(("-t", topic))
    subscriber = subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    assert subscriber.stdout is not None
    reader = threading.Thread(target=display_messages, args=(subscriber.stdout,), daemon=True)
    reader.start()

    print("LabGuard ESP32 MQTT 控制台")
    print("输入：demo set 42、demo get、ping、exit")
    print("demo 是虚拟测试模块；真实风扇和传感器尚未接入。")
    try:
        while True:
            try:
                words = shlex.split(input("\n命令> ").strip())
            except EOFError:
                break
            if not words:
                continue
            if words[0] in ("exit", "quit"):
                break
            try:
                send_input(username, password, words, host, port)
            except (ValueError, subprocess.CalledProcessError) as exc:
                print(f"发送失败：{exc}")
    finally:
        subscriber.terminate()
        try:
            subscriber.wait(timeout=3)
        except subprocess.TimeoutExpired:
            subscriber.kill()


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard ESP32 MQTT control console")
    parser.add_argument("--host", default=BROKER_HOST, help="MQTT broker address")
    parser.add_argument("--port", default=BROKER_PORT, help="MQTT broker port")
    parser.add_argument("--credentials-file", type=Path, default=ROOT / "broker" / "credentials.txt")
    parser.add_argument("command", nargs="*", help="demo set 42 | demo get | ping")
    args = parser.parse_args()
    try:
        username, password = load_credentials(args.credentials_file)
        if not args.command:
            interactive(username, password, args.host, args.port)
        else:
            send_input(username, password, args.command, args.host, args.port)
        return 0
    except (OSError, RuntimeError) as exc:
        print(f"无法启动 MQTT 控制台：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
