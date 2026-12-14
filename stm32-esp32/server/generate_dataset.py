"""LabGuard v2.0 异常检测与跨季节鲁棒性数据集生成器。

严格对齐当前 STM32 实机传感器量程与常态基线：
- temp_c:       AHT20（冬季常态 ~21.0℃）
- humidity_pct: AHT20（冬季常态 ~41.0%）
- light_lux:    PA4 LDR 相对亮度 0~100%（自然环境光 ~35%）
- smoke_pct:    PA3 MQ-2 模拟量 0~100%（正常空气底噪 ~27%，>=50% 报警 / <40% 解除）

除生成 `lab_train_normal_3000.csv` 与 `lab_test_labeled_1000.csv` 外，
新增 `lab_test_seasonal_500.csv`（模拟夏季昼夜慢漂 + 真实突变），用于验证动态基线防误报能力。
"""

from __future__ import annotations

import argparse
import csv
import math
import random
from datetime import datetime, timedelta
from pathlib import Path

from config import DEFAULT_DATASETS_DIR
from protocol import CSV_FIELDNAMES


def _clamp(value: float, low: float, high: float) -> float:
    return max(low, min(high, value))


def generate_normal_series(
    rows: int,
    step_seconds: int = 5,
    seed: int = 42,
    start_time: datetime | None = None,
    base_temp: float = 21.0,
    base_hum: float = 41.0,
    base_light: float = 35.0,
    base_smoke: float = 27.0,
) -> list[dict[str, object]]:
    rng = random.Random(seed)
    t0 = start_time or datetime(2026, 12, 11, 8, 30, 0)

    temp = base_temp
    hum = base_hum
    smoke = base_smoke
    window_pct = 0
    fan_pct = 0
    light_pct = 0
    records: list[dict[str, object]] = []

    for i in range(rows):
        ts = t0 + timedelta(seconds=i * step_seconds)
        phase = 2.0 * math.pi * (i / max(rows, 1))
        ambient_temp = base_temp + 1.1 * math.sin(phase)
        ambient_hum = base_hum - 2.5 * math.sin(phase)
        ambient_light = base_light + 8.0 * math.sin(phase + 0.3)
        ambient_smoke = base_smoke + 1.5 * math.sin(phase * 1.5)

        cycle_pos = i % 600
        if cycle_pos == 0:
            window_pct, fan_pct, light_pct = 0, 0, 0
        elif cycle_pos == 460:
            light_pct = rng.choice([30, 50, 70])
        elif cycle_pos == 510:
            light_pct = 0
        elif cycle_pos == 530:
            window_pct = rng.choice([30, 50])
            fan_pct = rng.choice([0, 30])
        elif cycle_pos == 575:
            window_pct, fan_pct = 0, 0

        cooling = 0.008 * window_pct + 0.014 * fan_pct
        target_temp = ambient_temp - cooling * 0.7
        target_hum = ambient_hum - 0.04 * window_pct - 0.05 * fan_pct
        target_light = ambient_light + light_pct * 0.35
        target_smoke = ambient_smoke - 0.03 * window_pct - 0.04 * fan_pct

        temp += (target_temp - temp) * 0.06 + rng.gauss(0.0, 0.04)
        hum += (target_hum - hum) * 0.06 + rng.gauss(0.0, 0.12)
        smoke += (target_smoke - smoke) * 0.08 + rng.gauss(0.0, 0.35)
        light_val = target_light + rng.gauss(0.0, 1.2)

        temp = _clamp(temp, base_temp - 2.2, base_temp + 2.2)
        hum = _clamp(hum, base_hum - 6.0, base_hum + 7.0)
        light_int = int(_clamp(round(light_val), 20, 88))
        smoke_int = int(_clamp(round(smoke), 22, 33))

        records.append(
            {
                "timestamp": ts.strftime("%Y-%m-%d %H:%M:%S"),
                "seq": i + 1,
                "temp_c": round(temp, 1),
                "humidity_pct": round(hum, 1),
                "light_lux": light_int,
                "smoke_pct": smoke_int,
                "window_pct": window_pct,
                "fan_pct": fan_pct,
                "light_pct": light_pct,
                "safety": "ok",
                "source": "synthetic_sim",
                "is_anomaly": 0,
                "anomaly_type": "normal",
                "notify_admin": 0,
            }
        )
    return records


def generate_labeled_test_series(
    rows: int = 1000,
    step_seconds: int = 5,
    seed: int = 2026,
) -> list[dict[str, object]]:
    rng = random.Random(seed)
    records = generate_normal_series(
        rows=rows,
        step_seconds=step_seconds,
        seed=seed,
        start_time=datetime(2026, 12, 11, 14, 0, 0),
    )

    events = [
        (80, 28, "temp_spike", 0),
        (200, 30, "high_temp", 0),
        (330, 26, "high_humidity", 0),
        (460, 28, "light_fault", 0),
        (590, 24, "smoke_alert", 1),
        (700, 26, "temp_spike", 1),
        (820, 22, "estop", 1),
        (910, 20, "high_humidity", 0),
    ]

    for start, duration, kind, notify in events:
        if start >= rows:
            continue
        end = min(rows, start + duration)
        for idx in range(start, end):
            progress = (idx - start + 1) / max(duration, 1)
            row = records[idx]
            row["is_anomaly"] = 1
            row["anomaly_type"] = kind
            row["notify_admin"] = notify

            if kind == "temp_spike":
                base = float(row["temp_c"])
                delta = (13.0 if notify else 7.5) * math.sin(min(progress * 1.4, 1.0) * math.pi / 2)
                row["temp_c"] = round(base + delta + rng.gauss(0.0, 0.15), 1)
                row["humidity_pct"] = round(max(28.0, float(row["humidity_pct"]) - delta * 0.4), 1)
            elif kind == "high_temp":
                row["temp_c"] = round(28.0 + 3.0 * progress + rng.gauss(0.0, 0.12), 1)
                row["humidity_pct"] = round(55.0 + 6.0 * progress + rng.gauss(0.0, 0.3), 1)
                row["window_pct"] = 0
                row["fan_pct"] = 0
            elif kind == "high_humidity":
                row["humidity_pct"] = round(65.0 + 13.0 * progress + rng.gauss(0.0, 0.4), 1)
                row["temp_c"] = round(float(row["temp_c"]) + 1.0, 1)
            elif kind == "light_fault":
                row["light_pct"] = 0
                row["light_lux"] = int(_clamp(round(6 + rng.gauss(0.0, 2.0)), 1, 12))
            elif kind == "smoke_alert":
                row["smoke_pct"] = int(_clamp(round(52 + 33 * progress + rng.gauss(0.0, 1.8)), 50, 92))
                row["temp_c"] = round(float(row["temp_c"]) + 2.5 * progress, 1)
            elif kind == "estop":
                row["safety"] = "estop"
                row["window_pct"] = 0
                row["fan_pct"] = 0
                row["light_pct"] = 0
    return records


def generate_seasonal_drift_series(
    rows: int = 500,
    step_seconds: int = 5,
    seed: int = 2027,
) -> list[dict[str, object]]:
    """生成模拟夏季偏暖环境（常态 24.5℃ / 52% 缓变）+ 2 段真实异常的鲁棒性测试集。"""
    rng = random.Random(seed)
    records = generate_normal_series(
        rows=rows,
        step_seconds=step_seconds,
        seed=seed,
        start_time=datetime(2026, 7, 15, 13, 0, 0),
        base_temp=24.5,
        base_hum=52.0,
        base_light=42.0,
        base_smoke=27.0,
    )
    # 注入两段真实突发异常（烟雾 + 高温高湿复合异常）
    for idx in range(220, 245):
        p = (idx - 220 + 1) / 25.0
        records[idx]["is_anomaly"] = 1
        records[idx]["anomaly_type"] = "smoke_alert"
        records[idx]["notify_admin"] = 1
        records[idx]["smoke_pct"] = int(_clamp(round(54 + 28 * p + rng.gauss(0, 1.5)), 50, 90))

    for idx in range(360, 390):
        p = (idx - 360 + 1) / 30.0
        records[idx]["is_anomaly"] = 1
        records[idx]["anomaly_type"] = "temp_spike"
        records[idx]["notify_admin"] = 1
        records[idx]["temp_c"] = round(float(records[idx]["temp_c"]) + 8.5 * p + rng.gauss(0, 0.15), 1)
        records[idx]["humidity_pct"] = round(float(records[idx]["humidity_pct"]) + 15.0 * p, 1)
    return records


def write_csv(path: Path, records: list[dict[str, object]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8-sig") as f:
        writer = csv.DictWriter(f, fieldnames=CSV_FIELDNAMES)
        writer.writeheader()
        writer.writerows(records)


def main() -> int:
    parser = argparse.ArgumentParser(description="生成 LabGuard v2.0 完整训练/测试/跨季节数据集")
    parser.add_argument("--out-dir", default=str(DEFAULT_DATASETS_DIR))
    parser.add_argument("--train-rows", type=int, default=3000)
    parser.add_argument("--test-rows", type=int, default=1000)
    parser.add_argument("--seasonal-rows", type=int, default=500)
    args = parser.parse_args()

    out_dir = Path(args.out_dir)
    train_records = generate_normal_series(rows=args.train_rows)
    test_records = generate_labeled_test_series(rows=args.test_rows)
    seasonal_records = generate_seasonal_drift_series(rows=args.seasonal_rows)

    train_path = out_dir / f"lab_train_normal_{args.train_rows}.csv"
    test_path = out_dir / f"lab_test_labeled_{args.test_rows}.csv"
    seasonal_path = out_dir / f"lab_test_seasonal_{args.seasonal_rows}.csv"

    write_csv(train_path, train_records)
    write_csv(test_path, test_records)
    write_csv(seasonal_path, seasonal_records)

    print(f"已生成训练集: {train_path} ({len(train_records)} 条)")
    print(f"已生成标注测试集: {test_path} ({len(test_records)} 条)")
    print(f"已生成跨季节测试集: {seasonal_path} ({len(seasonal_records)} 条)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
