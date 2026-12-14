"""从 MQTT 记录里构建 laya 微调数据集。

流程：
  1. 读 teammate-kit/data/mqtt-events-live.txt（paho 记录器写的 JSONL）
  2. 只取 labguard/esp32/state/<module> 的遥测，按时间顺序配对 previous
  3. 调 edge /api/assess 生成弱标签（状态文本 + action + 风险/置信度）
  4. 去重后输出 laya-service/data/labguard_train.jsonl

用法：
  py -3 laya-service/dataset_builder.py
  py -3 laya-service/dataset_builder.py --edge http://127.0.0.1:8080 --min-samples 50
"""

import argparse
import json
import pathlib
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_EVENTS = ROOT / "teammate-kit" / "data" / "mqtt-events-live.txt"
DEFAULT_OUT = ROOT / "laya-service" / "data" / "labguard_train.jsonl"

FIELD_ALIASES = {
    "tempC": ("temp_c", "tempC", "celsius", "temperature"),
    "humidityPct": ("humidity", "humidityPct", "hum_pct", "humidity_pct"),
    "lux": ("lux", "illuminance"),
    "smokePpm": ("smoke", "smoke_ppm", "smokePpm"),
    "gasPpm": ("gas", "gas_ppm", "gasPpm", "combustible"),
}


def first_number(data, names):
    for name in names:
        value = data.get(name)
        if isinstance(value, (int, float)):
            return float(value)
        if isinstance(value, str):
            try:
                return float(value.strip())
            except ValueError:
                continue
    return None


def to_telemetry(payload):
    """把设备 payload 转成 edge /api/telemetry 的结构；缺失字段不传。"""
    data = payload.get("data") if isinstance(payload.get("data"), dict) else payload
    telemetry = {}
    for target, aliases in FIELD_ALIASES.items():
        value = first_number(data, aliases)
        if value is not None:
            telemetry[target] = value
    ts = data.get("timestampMillis") or data.get("timestamp") or data.get("ts")
    if isinstance(ts, (int, float)):
        telemetry["timestampMillis"] = int(ts)
    return telemetry if telemetry else None


def load_events(path):
    if not path.exists():
        print(f"找不到事件文件：{path}", file=sys.stderr)
        return []
    events = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if event.get("topic", "").startswith("labguard/esp32/state/"):
            events.append(event)
    return events


def assess(edge, telemetry, previous):
    body = json.dumps({"telemetry": telemetry, "previous": previous}, ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request(edge.rstrip("/") + "/api/assess", data=body,
                                     headers={"Content-Type": "application/json; charset=utf-8"})
    with urllib.request.urlopen(request, timeout=5) as response:
        return json.loads(response.read().decode("utf-8"))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--events", default=str(DEFAULT_EVENTS))
    parser.add_argument("--out", default=str(DEFAULT_OUT))
    parser.add_argument("--edge", default="http://127.0.0.1:8080")
    parser.add_argument("--min-samples", type=int, default=1,
                        help="少于该样本数时以非零退出，方便流水线判断数据是否够")
    args = parser.parse_args()

    events = load_events(pathlib.Path(args.events))
    print(f"读取状态事件：{len(events)} 条")

    samples = []
    seen = set()
    previous = {}
    for event in events:
        telemetry = to_telemetry(event.get("payload") or {})
        if not telemetry:
            continue
        module = event["topic"].rsplit("/", 1)[-1]
        try:
            result = assess(args.edge, telemetry, previous.get(module))
        except Exception as exc:
            print(f"评估失败，跳过一条：{exc}", file=sys.stderr)
            continue
        previous[module] = telemetry

        state_text = result.get("stateText")
        if not state_text or state_text in seen:
            continue
        seen.add(state_text)
        samples.append({
            "state_text": state_text,
            "action": result.get("action", "ESCALATE"),
            "degrade_risk": float(result.get("degradeRisk", 0.0)),
            "confidence": float(result.get("confidence", 0.5)),
            "topic": event.get("topic"),
            "received_at": event.get("received_at"),
        })

    out = pathlib.Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8", newline="\n") as output:
        for sample in samples:
            output.write(json.dumps(sample, ensure_ascii=False) + "\n")

    counts = {}
    for sample in samples:
        counts[sample["action"]] = counts.get(sample["action"], 0) + 1
    print(f"写出样本：{len(samples)} 条 -> {out}")
    print(f"动作分布：{counts}")
    if len(samples) < args.min_samples:
        print(f"样本不足（{len(samples)} < {args.min_samples}），先继续采集硬件数据", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
