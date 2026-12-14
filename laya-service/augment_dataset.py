"""补全 LabGuard v1.1 的 laya 微调数据集（训练 / 验证 / 独立外部测试）。

设计目标：
  1. 复用 date/lab_train_normal_3000.csv 的正常基线样本，并合成缺失的异常、边界、
     传感器缺失、复合冲突与硬件急停（estop）事件段，构成三类均衡的微调集与独立验证集。
  2. 严格隔离 date/lab_test_labeled_1000.csv：绝不混入训练/验证，单独转为外部测试集，
     避免时间序列泄漏，便于微调后对比评测与绘制帕累托曲线。
  3. state_text 格式与 Java 侧 BuildStateText.java 严格保持 100% 字符一致；
     可选传入 --edge http://127.0.0.1:8080 直接调用 Java 唯一化接口校验/生成。

输出文件（默认写到 laya-service/data/）：
  - labguard_train.jsonl            供 train_laya.py 直接微调
  - labguard_val.jsonl              独立事件段验证集
  - labguard_test.jsonl             基于 date/lab_test_labeled_1000.csv 的外部测试集
  - labguard_augmented_episodes.csv 标准 v1.1 格式的补全 CSV（与 date/*.csv 同字段）

用法：
  py -3 laya-service/augment_dataset.py
  py -3 laya-service/augment_dataset.py --seed 2026 --train-per-class 500 --val-per-class 120
  py -3 laya-service/augment_dataset.py --edge http://127.0.0.1:8080
"""

import argparse
import collections
import csv
import datetime
import json
import math
import pathlib
import random
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_NORMAL_CSV = ROOT / "date" / "lab_train_normal_3000.csv"
DEFAULT_HARDWARE_CSV = ROOT / "laya-service" / "data" / "hardware_capture" / "hardware_telemetry.csv"
DEFAULT_TEST_CSV = ROOT / "date" / "lab_test_labeled_1000.csv"
DEFAULT_OUT_DIR = ROOT / "laya-service" / "data"

# 默认目标区间与阈值，严格对齐 labguard-edge/application.yml（ESP32 v1.1 实机基线）
TARGETS = {
    "temp_min": 19.5,
    "temp_max": 24.0,
    "humidity_min": 36.0,
    "humidity_max": 47.0,
    "lux_min": 24.0,
    "lux_max": 55.0,
    "smoke_threshold": 50.0,
    "gas_threshold": 100.0,
}


def is_missing(value):
    return value is None or (isinstance(value, float) and math.isnan(value))


def clamp(value, lo, hi):
    return max(lo, min(hi, value))


def fmt_num(value):
    if abs(value) < 5e-10:
        value = 0.0
    return f"{value:.2f}"


def fmt_signed(value):
    if abs(value) < 5e-10:
        value = 0.0
    return f"{value:+.2f}"


def deviation_from_range(value, lo, hi):
    if value < lo:
        return value - lo
    if value > hi:
        return value - hi
    return 0.0


def format_trend(current, previous):
    if is_missing(previous):
        return "无历史"
    delta = current - previous
    eps = 0.05
    if delta > eps:
        direction = "上升"
    elif delta < -eps:
        direction = "下降"
    else:
        direction = "平稳"
    return f"{direction} {fmt_signed(delta)}"


def build_state_text(current, previous=None, targets=TARGETS):
    """镜像 com.labguard.edge.feature.BuildStateText.build，确保训练/推理字符级同分布。"""
    parts = []

    t = current.get("tempC")
    pt = None if previous is None else previous.get("tempC")
    if is_missing(t):
        parts.append("温度 缺失")
    else:
        dev = deviation_from_range(t, targets["temp_min"], targets["temp_max"])
        parts.append(
            f"温度 {fmt_num(t)}°C（目标 {fmt_num(targets['temp_min'])}–{fmt_num(targets['temp_max'])}，"
            f"偏差 {fmt_signed(dev)}）趋势 {format_trend(t, pt)}"
        )

    h = current.get("humidityPct")
    ph = None if previous is None else previous.get("humidityPct")
    if is_missing(h):
        parts.append("湿度 缺失")
    else:
        dev = deviation_from_range(h, targets["humidity_min"], targets["humidity_max"])
        parts.append(
            f"湿度 {fmt_num(h)}%（目标 {fmt_num(targets['humidity_min'])}–{fmt_num(targets['humidity_max'])}，"
            f"偏差 {fmt_signed(dev)}）趋势 {format_trend(h, ph)}"
        )

    lux = current.get("lux")
    plux = None if previous is None else previous.get("lux")
    if is_missing(lux):
        parts.append("光照 缺失")
    else:
        dev = deviation_from_range(lux, targets["lux_min"], targets["lux_max"])
        parts.append(
            f"光照 {fmt_num(lux)}%（目标 {fmt_num(targets['lux_min'])}–{fmt_num(targets['lux_max'])}，"
            f"偏差 {fmt_signed(dev)}）趋势 {format_trend(lux, plux)}"
        )

    smoke = current.get("smokePpm")
    if is_missing(smoke):
        parts.append("烟雾 缺失")
    else:
        flag = "超限" if smoke >= targets["smoke_threshold"] else "正常"
        parts.append(f"烟雾 {fmt_num(smoke)}%（阈值 {fmt_num(targets['smoke_threshold'])}%，{flag}）")

    gas = current.get("gasPpm")
    if is_missing(gas):
        parts.append("可燃气 缺失")
    else:
        flag = "超限" if gas >= targets["gas_threshold"] else "正常"
        parts.append(f"可燃气 {fmt_num(gas)}%（阈值 {fmt_num(targets['gas_threshold'])}%，{flag}）")

    safety = current.get("safety")
    parts.append(f"安全状态 {'unknown' if safety is None else safety}")
    return "；".join(parts)


def fetch_edge_state_text(edge_url, current, previous):
    def clean(obj):
        if obj is None:
            return None
        out = {}
        for k, v in obj.items():
            if not is_missing(v):
                out[k] = v
        return out

    body = json.dumps({"telemetry": clean(current), "previous": clean(previous)}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        edge_url.rstrip("/") + "/api/assess",
        data=body,
        headers={"Content-Type": "application/json; charset=utf-8"},
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8")).get("stateText")


def row_to_telemetry(row):
    return {
        "tempC": round(float(row["temp_c"]), 1),
        "humidityPct": round(float(row["humidity_pct"]), 1),
        "lux": float(int(round(float(row["light_lux"])))),
        "smokePpm": float(int(round(float(row["smoke_pct"])))),
        "gasPpm": None,
        "windowPct": int(round(float(row.get("window_pct", 0)))),
        "fanPct": int(round(float(row.get("fan_pct", 0)))),
        "lightPct": int(round(float(row.get("light_pct", 0)))),
        "safety": row.get("safety", "ok") or "ok",
    }


def make_step(t, h, lux, smoke, window=0, fan=0, light=0, safety="ok"):
    return {
        "tempC": None if t is None else round(float(t), 1),
        "humidityPct": None if h is None else round(float(h), 1),
        "lux": None if lux is None else float(int(round(clamp(lux, 0, 100)))),
        "smokePpm": None if smoke is None else float(int(round(clamp(smoke, 0, 100)))),
        "gasPpm": None,
        "windowPct": int(round(clamp(window, 0, 100))),
        "fanPct": int(round(clamp(fan, 0, 100))),
        "lightPct": int(round(clamp(light, 0, 100))),
        "safety": safety,
    }


def norm_baseline(rng):
    return (
        rng.uniform(20.0, 23.3),
        rng.uniform(37.5, 44.5),
        rng.uniform(28.0, 46.0),
        rng.uniform(24.0, 30.0),
    )


def in_comfort_zone(tel):
    t, h, l, s = tel["tempC"], tel["humidityPct"], tel["lux"], tel["smokePpm"]
    return (
        not is_missing(t)
        and TARGETS["temp_min"] <= t <= TARGETS["temp_max"]
        and not is_missing(h)
        and TARGETS["humidity_min"] <= h <= TARGETS["humidity_max"]
        and not is_missing(l)
        and TARGETS["lux_min"] <= l <= TARGETS["lux_max"]
        and not is_missing(s)
        and s < 35.0
        and tel["safety"] == "ok"
    )


def build_normal_episodes_from_csv(csv_path, rng, count, split_name, start_frac, end_frac):
    with pathlib.Path(csv_path).open(encoding="utf-8-sig") as handle:
        rows = list(csv.DictReader(handle))
    lo = int(len(rows) * start_frac)
    hi = int(len(rows) * end_frac)
    pool = []
    for idx in range(max(1, lo), min(len(rows), hi)):
        cur = row_to_telemetry(rows[idx])
        prev = row_to_telemetry(rows[idx - 1])
        if in_comfort_zone(cur):
            pool.append((idx, cur, prev))
    rng.shuffle(pool)
    records = []
    for idx, cur, prev in pool[:count]:
        records.append({
            "episode_id": f"{split_name}_csv_normal_{idx // 30}",
            "scenario": "normal_from_csv",
            "anomaly_type": "normal",
            "is_anomaly": 0,
            "notify_admin": 0,
            "action": "NOOP",
            "degrade_risk": round(rng.uniform(0.01, 0.14), 3),
            "confidence": round(rng.uniform(0.86, 0.96), 3),
            "source": "date_train_normal_csv",
            "current": cur,
            "previous": prev,
        })
    return records


def build_hardware_capture_episodes(csv_path, rng, max_noop, max_non_noop, split_name, start_frac, end_frac):
    """融合实机硬件录制的真实遥测（按时间切片隔离训练/验证，消除仿真与实机分布漂移）。"""
    path = pathlib.Path(csv_path) if csv_path else None
    if not path or not path.exists():
        return []
    with path.open(encoding="utf-8-sig") as handle:
        rows = list(csv.DictReader(handle))
    if len(rows) < 2:
        return []
    lo = int(len(rows) * start_frac)
    hi = int(len(rows) * end_frac)
    noop_pool = []
    act_pool = []
    esc_pool = []
    for idx in range(max(1, lo), min(len(rows), hi)):
        try:
            cur = row_to_telemetry(rows[idx])
            prev = row_to_telemetry(rows[idx - 1])
        except (ValueError, KeyError):
            continue
        t, h, l, s = cur["tempC"], cur["humidityPct"], cur["lux"], cur["smokePpm"]
        if cur["safety"] == "estop":
            esc_pool.append((idx, cur, prev, "estop", 0.92, 0.50, 1))
        elif s >= TARGETS["smoke_threshold"]:
            act_pool.append((idx, cur, prev, "smoke_alert", 0.94, 0.94, 1))
        elif in_comfort_zone(cur):
            noop_pool.append((idx, cur, prev, "normal", round(rng.uniform(0.02, 0.14), 3), round(rng.uniform(0.88, 0.96), 3), 0))
        else:
            clear_high_t = t > TARGETS["temp_max"] + 1.0
            clear_low_t = t < TARGETS["temp_min"] - 1.0
            clear_high_h = h > TARGETS["humidity_max"] + 5.0
            clear_low_h = h < TARGETS["humidity_min"] - 5.0
            clear_dark = l < TARGETS["lux_min"] - 4.0
            clear_bright = l > TARGETS["lux_max"] + 8.0
            if clear_high_t or clear_low_t or clear_high_h or clear_low_h or clear_dark or clear_bright:
                risk = clamp(0.45 + max(0.0, t - TARGETS["temp_max"]) / 12.0 + max(0.0, h - TARGETS["humidity_max"]) / 50.0, 0.45, 0.86)
                atype = "high_temp" if clear_high_t else ("high_humidity" if clear_high_h else ("light_fault" if clear_dark else "hw_clear_drift"))
                act_pool.append((idx, cur, prev, atype, round(risk, 3), round(rng.uniform(0.84, 0.94), 3), 0))
            else:
                esc_pool.append((idx, cur, prev, "ambiguous_drift", round(rng.uniform(0.32, 0.48), 3), round(rng.uniform(0.44, 0.58), 3), 0))

    rng.shuffle(noop_pool)
    rng.shuffle(act_pool)
    rng.shuffle(esc_pool)

    records = []
    for idx, cur, prev, atype, risk, conf, notify in noop_pool[:max_noop]:
        records.append({
            "episode_id": f"{split_name}_hw_normal_{idx // 25}",
            "scenario": "hardware_real_normal",
            "anomaly_type": atype,
            "is_anomaly": 0,
            "notify_admin": notify,
            "action": "NOOP",
            "degrade_risk": risk,
            "confidence": conf,
            "source": "hardware_capture_csv",
            "current": cur,
            "previous": prev,
        })
    for idx, cur, prev, atype, risk, conf, notify in act_pool[:max_non_noop]:
        records.append({
            "episode_id": f"{split_name}_hw_act_{idx // 15}",
            "scenario": "hardware_real_act",
            "anomaly_type": atype,
            "is_anomaly": 1,
            "notify_admin": notify,
            "action": "ACT",
            "degrade_risk": risk,
            "confidence": conf,
            "source": "hardware_capture_csv",
            "current": cur,
            "previous": prev,
        })
    for idx, cur, prev, atype, risk, conf, notify in esc_pool[:max_non_noop]:
        records.append({
            "episode_id": f"{split_name}_hw_esc_{idx // 15}",
            "scenario": "hardware_real_escalate",
            "anomaly_type": atype,
            "is_anomaly": 1,
            "notify_admin": notify,
            "action": "ESCALATE",
            "degrade_risk": risk,
            "confidence": conf,
            "source": "hardware_capture_csv",
            "current": cur,
            "previous": prev,
        })
    return records


def gen_noop_synthetic_episode(rng, ep_id, kind, length):
    t, h, l, s = norm_baseline(rng)
    prev = None
    out = []
    if kind == "normal_edge_stable":
        # 贴近目标区边界但仍处于正常范围且波动平稳，防误报
        edge_pick = rng.choice(["high_t", "low_t", "high_h", "low_h", "high_l", "low_l", "high_s"])
        if edge_pick == "high_t":
            t = rng.uniform(23.1, 23.9)
        elif edge_pick == "low_t":
            t = rng.uniform(19.6, 20.1)
        elif edge_pick == "high_h":
            h = rng.uniform(45.2, 46.8)
        elif edge_pick == "low_h":
            h = rng.uniform(36.2, 37.5)
        elif edge_pick == "high_l":
            l = rng.uniform(49.0, 54.0)
        elif edge_pick == "low_l":
            l = rng.uniform(24.5, 27.0)
        else:
            s = rng.uniform(30.0, 34.0)

    for step_idx in range(length):
        t = clamp(t + rng.uniform(-0.12, 0.12), 19.6, 23.9)
        h = clamp(h + rng.uniform(-0.35, 0.35), 36.2, 46.8)
        l = clamp(l + rng.uniform(-1.5, 1.5), 24.5, 54.0)
        s = clamp(s + rng.uniform(-1.0, 1.0), 23.0, 34.0)
        win = rng.choice([0, 0, 0, 20, 30])
        fan = rng.choice([0, 0, 0, 20])
        led = rng.choice([0, 0, 0, 30, 50])
        cur = make_step(t, h, l, s, window=win, fan=fan, light=led, safety="ok")
        use_prev = None if (kind == "normal_no_history" or step_idx == 0 and rng.random() < 0.3) else prev
        risk = rng.uniform(0.08, 0.22) if kind == "normal_edge_stable" else rng.uniform(0.02, 0.14)
        out.append({
            "episode_id": ep_id,
            "scenario": kind,
            "anomaly_type": "normal",
            "is_anomaly": 0,
            "notify_admin": 0,
            "action": "NOOP",
            "degrade_risk": round(risk, 3),
            "confidence": round(rng.uniform(0.84, 0.95), 3),
            "source": "synthetic_aug",
            "current": cur,
            "previous": use_prev,
        })
        prev = cur
    return out


def gen_act_episode(rng, ep_id, kind, length):
    t, h, l, s = norm_baseline(rng)
    prev = make_step(t, h, l, s)
    out = []

    # 设定每种明确可本地处理（ACT）场景的起始值和步进
    if kind == "high_temp_clear":
        t = rng.uniform(25.2, 28.0)
        slope = rng.uniform(0.08, 0.35)
        peak = rng.uniform(27.5, 31.8)
    elif kind == "low_temp_clear":
        t = rng.uniform(15.5, 18.0)
        slope = -rng.uniform(0.06, 0.25)
        floor = rng.uniform(12.5, 16.5)
    elif kind == "high_humidity_clear":
        h = rng.uniform(53.0, 62.0)
        slope = rng.uniform(0.4, 1.5)
        peak = rng.uniform(64.0, 82.0)
    elif kind == "low_humidity_clear":
        h = rng.uniform(24.0, 31.0)
        slope = -rng.uniform(0.2, 0.9)
        floor = rng.uniform(16.0, 26.0)
    elif kind == "light_dark_fault":
        l = rng.uniform(2.0, 16.0)
    elif kind == "light_overbright":
        l = rng.uniform(66.0, 92.0)
    elif kind == "temp_humidity_co_high":
        t = rng.uniform(25.2, 28.5)
        h = rng.uniform(54.0, 64.0)
    elif kind == "smoke_alarm_breach":
        s = rng.uniform(50.0, 62.0)
        peak = rng.uniform(65.0, 94.0)

    for step_idx in range(length):
        win, fan, led = 0, 0, 0
        anomaly_type = kind
        notify_admin = 0

        if kind == "high_temp_clear":
            t = clamp(t + slope + rng.uniform(-0.1, 0.15), 25.1, peak)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 46.5)
            l = clamp(l + rng.uniform(-1.0, 1.0), 26.0, 52.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.38 + (t - 24.0) / 14.0, 0.38, 0.85)
            anomaly_type = "high_temp"
        elif kind == "low_temp_clear":
            t = clamp(t + slope + rng.uniform(-0.1, 0.1), floor, 18.1)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 46.5)
            l = clamp(l + rng.uniform(-1.0, 1.0), 26.0, 52.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.35 + (19.5 - t) / 12.0, 0.35, 0.78)
            anomaly_type = "low_temp"
        elif kind == "high_humidity_clear":
            t = clamp(t + rng.uniform(-0.1, 0.1), 19.8, 22.8)
            h = clamp(h + slope + rng.uniform(-0.4, 0.6), 52.0, peak)
            l = clamp(l + rng.uniform(-1.0, 1.0), 26.0, 52.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.38 + (h - 47.0) / 55.0, 0.38, 0.82)
            anomaly_type = "high_humidity"
        elif kind == "low_humidity_clear":
            t = clamp(t + rng.uniform(-0.1, 0.1), 19.8, 22.8)
            h = clamp(h + slope + rng.uniform(-0.4, 0.3), floor, 31.5)
            l = clamp(l + rng.uniform(-1.0, 1.0), 26.0, 52.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.34 + (36.0 - h) / 35.0, 0.34, 0.72)
            anomaly_type = "low_humidity"
        elif kind == "light_dark_fault":
            t = clamp(t + rng.uniform(-0.1, 0.1), 19.8, 22.8)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 46.5)
            l = clamp(l + rng.uniform(-2.0, 2.0), 1.0, 18.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.36 + (24.0 - l) / 42.0, 0.36, 0.74)
            anomaly_type = "light_fault"
        elif kind == "light_overbright":
            t = clamp(t + rng.uniform(-0.1, 0.1), 19.8, 22.8)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 46.5)
            l = clamp(l + rng.uniform(-2.0, 2.5), 65.0, 96.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            led = rng.choice([50, 70, 100])
            risk = clamp(0.34 + (l - 55.0) / 65.0, 0.34, 0.72)
            anomaly_type = "light_overbright"
        elif kind == "temp_humidity_co_high":
            t = clamp(t + rng.uniform(0.05, 0.3), 25.4, 31.5)
            h = clamp(h + rng.uniform(0.3, 1.2), 54.0, 78.0)
            l = clamp(l + rng.uniform(-1.0, 1.0), 26.0, 52.0)
            s = clamp(s + rng.uniform(-0.8, 0.8), 24.0, 31.0)
            risk = clamp(0.55 + (t - 24.0) / 20.0 + (h - 47.0) / 100.0, 0.55, 0.88)
            anomaly_type = "high_temp"
        elif kind == "smoke_alarm_breach":
            t = clamp(t + rng.uniform(0.0, 0.25), 20.0, 29.0)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 48.0)
            l = clamp(l + rng.uniform(-1.5, 1.5), 24.0, 52.0)
            s = clamp(s + rng.uniform(1.0, 5.0), 50.0, peak)
            risk = clamp(0.88 + (s - 50.0) / 250.0, 0.88, 0.99)
            anomaly_type = "smoke_alert"
            notify_admin = 1

        cur = make_step(t, h, l, s, window=win, fan=fan, light=led, safety="ok")
        out.append({
            "episode_id": ep_id,
            "scenario": kind,
            "anomaly_type": anomaly_type,
            "is_anomaly": 1,
            "notify_admin": notify_admin,
            "action": "ACT",
            "degrade_risk": round(risk, 3),
            "confidence": round(rng.uniform(0.84, 0.96), 3),
            "source": "synthetic_aug",
            "current": cur,
            "previous": prev if step_idx > 0 or rng.random() < 0.85 else None,
        })
        prev = cur
    return out


def gen_escalate_episode(rng, ep_id, kind, length):
    t, h, l, s = norm_baseline(rng)
    prev = make_step(t, h, l, s)
    out = []

    if kind == "smoke_near_threshold":
        s = rng.uniform(37.0, 44.0)
    elif kind == "severe_temp_spike":
        t = rng.uniform(25.5, 31.0)
    elif kind == "conflicting_anomalies":
        conflict_mode = rng.choice(["cold_wet", "hot_dry_dark", "temp_drop_smoke_rise"])
        if conflict_mode == "cold_wet":
            t = rng.uniform(14.5, 17.8)
            h = rng.uniform(62.0, 76.0)
        elif conflict_mode == "hot_dry_dark":
            t = rng.uniform(26.5, 30.0)
            h = rng.uniform(18.0, 28.0)
            l = rng.uniform(3.0, 14.0)
        else:
            t = rng.uniform(16.0, 18.5)
            s = rng.uniform(39.0, 47.0)
    elif kind == "ambiguous_mild_drift":
        drift_mode = rng.choice(["mild_temp", "mild_hum", "mild_lux", "mild_multi"])
        if drift_mode == "mild_temp":
            t = rng.uniform(24.1, 24.9)
        elif drift_mode == "mild_hum":
            h = rng.uniform(47.3, 50.8)
        elif drift_mode == "mild_lux":
            l = rng.uniform(19.0, 23.0) if rng.random() < 0.5 else rng.uniform(56.0, 61.0)
        else:
            t = rng.uniform(24.1, 24.8)
            h = rng.uniform(47.2, 49.8)
    elif kind == "sensor_missing":
        missing_mode = rng.choice(["aht20_drop", "temp_only", "smoke_only", "lux_only", "multi_drop"])

    for step_idx in range(length):
        win, fan, led = 0, 0, 0
        safety = "ok"
        anomaly_type = kind
        notify_admin = 0

        if kind == "smoke_near_threshold":
            t = clamp(t + rng.uniform(-0.1, 0.2), 20.0, 25.5)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 47.0)
            l = clamp(l + rng.uniform(-1.0, 1.0), 25.0, 50.0)
            s = clamp(s + rng.uniform(-0.5, 2.2), 37.0, 49.0)
            cur = make_step(t, h, l, s)
            risk = clamp(0.50 + (s - 37.0) / 35.0, 0.50, 0.78)
            conf = rng.uniform(0.38, 0.58)
            anomaly_type = "smoke_near_threshold"
        elif kind == "sensor_missing":
            t = clamp(t + rng.uniform(-0.2, 0.2), 19.5, 25.0)
            h = clamp(h + rng.uniform(-0.5, 0.5), 36.0, 50.0)
            l = clamp(l + rng.uniform(-1.5, 1.5), 24.0, 55.0)
            s = clamp(s + rng.uniform(-1.0, 1.0), 24.0, 34.0)
            cur = make_step(t, h, l, s)
            if missing_mode == "aht20_drop":
                cur["tempC"] = None
                cur["humidityPct"] = None
            elif missing_mode == "temp_only":
                cur["tempC"] = None
            elif missing_mode == "smoke_only":
                cur["smokePpm"] = None
            elif missing_mode == "lux_only":
                cur["lux"] = None
            else:
                cur["tempC"] = None
                cur["smokePpm"] = None
            risk = rng.uniform(0.45, 0.72)
            conf = rng.uniform(0.28, 0.52)
            anomaly_type = "sensor_missing"
            notify_admin = 1 if missing_mode in ("aht20_drop", "multi_drop", "smoke_only") else 0
        elif kind == "sensor_zero_offline":
            # 对齐交接文档 4.3：AHT20 未接/脱落时可能报 temp_c=0.0, humidity_pct=0.0
            l = clamp(l + rng.uniform(-1.5, 1.5), 25.0, 50.0)
            s = clamp(s + rng.uniform(-1.0, 1.0), 24.0, 32.0)
            cur = make_step(0.0, 0.0, l, s)
            risk = rng.uniform(0.62, 0.84)
            conf = rng.uniform(0.25, 0.48)
            anomaly_type = "sensor_offline"
            notify_admin = 1
        elif kind == "ambiguous_mild_drift":
            if drift_mode == "mild_temp":
                t = clamp(t + rng.uniform(-0.15, 0.18), 24.1, 25.0)
            elif drift_mode == "mild_hum":
                h = clamp(h + rng.uniform(-0.4, 0.5), 47.2, 51.2)
            elif drift_mode == "mild_lux":
                if l < 24.0:
                    l = clamp(l + rng.uniform(-1.0, 1.0), 19.0, 23.0)
                else:
                    l = clamp(l + rng.uniform(-1.0, 1.0), 56.0, 62.0)
            else:
                t = clamp(t + rng.uniform(-0.15, 0.15), 24.1, 24.9)
                h = clamp(h + rng.uniform(-0.4, 0.4), 47.1, 50.5)
            cur = make_step(t, h, l, s)
            risk = rng.uniform(0.28, 0.48)
            conf = rng.uniform(0.42, 0.58)
            anomaly_type = "ambiguous_drift"
        elif kind == "conflicting_anomalies":
            if conflict_mode == "cold_wet":
                t = clamp(t + rng.uniform(-0.2, 0.15), 13.5, 18.2)
                h = clamp(h + rng.uniform(-0.4, 0.9), 60.0, 82.0)
            elif conflict_mode == "hot_dry_dark":
                t = clamp(t + rng.uniform(-0.1, 0.25), 26.0, 31.5)
                h = clamp(h + rng.uniform(-0.6, 0.3), 15.0, 29.0)
                l = clamp(l + rng.uniform(-1.5, 1.5), 2.0, 16.0)
            else:
                t = clamp(t + rng.uniform(-0.25, 0.1), 14.5, 18.8)
                s = clamp(s + rng.uniform(0.0, 1.8), 38.0, 48.0)
            cur = make_step(t, h, l, s, window=rng.choice([0, 50]), fan=rng.choice([0, 50]))
            risk = rng.uniform(0.58, 0.82)
            conf = rng.uniform(0.35, 0.55)
            anomaly_type = "conflicting_anomaly"
            notify_admin = 1
        elif kind == "severe_temp_spike":
            t = clamp(t + rng.uniform(1.0, 3.2), 27.5, 42.0)
            h = clamp(h + rng.uniform(-0.8, 0.8), 34.0, 52.0)
            l = clamp(l + rng.uniform(-1.5, 1.5), 24.0, 54.0)
            s = clamp(s + rng.uniform(-0.5, 2.0), 25.0, 44.0)
            cur = make_step(t, h, l, s, window=100, fan=80)
            risk = clamp(0.82 + (t - 28.0) / 60.0, 0.82, 0.98)
            conf = rng.uniform(0.40, 0.62)
            anomaly_type = "temp_spike"
            notify_admin = 1
        elif kind == "estop_latched":
            t = clamp(t + rng.uniform(-0.1, 0.1), 19.5, 24.5)
            h = clamp(h + rng.uniform(-0.3, 0.3), 37.0, 49.0)
            l = clamp(l + rng.uniform(-1.0, 1.0), 24.0, 52.0)
            s = clamp(s + rng.uniform(-1.0, 1.0), 25.0, 42.0)
            safety = "estop"
            cur = make_step(t, h, l, s, window=0, fan=0, light=0, safety=safety)
            risk = rng.uniform(0.86, 0.97)
            conf = rng.uniform(0.45, 0.65)
            anomaly_type = "estop"
            notify_admin = 1

        use_prev = None if (step_idx == 0 and rng.random() < 0.35) else prev
        out.append({
            "episode_id": ep_id,
            "scenario": kind,
            "anomaly_type": anomaly_type,
            "is_anomaly": 1,
            "notify_admin": notify_admin,
            "action": "ESCALATE",
            "degrade_risk": round(risk, 3),
            "confidence": round(conf, 3),
            "source": "synthetic_aug",
            "current": cur,
            "previous": use_prev,
        })
        prev = cur
    return out


def generate_split(split_name, rng, normal_csv, hardware_csv, per_class, csv_start_frac, csv_end_frac):
    records = []

    # 0. 融合实机硬件录制的真实数据（按时间段切分，防止分布漂移与时间泄漏）
    hw_records = build_hardware_capture_episodes(
        hardware_csv, rng,
        max_noop=int(per_class * 0.35),
        max_non_noop=int(per_class * 0.18),
        split_name=split_name,
        start_frac=csv_start_frac,
        end_frac=csv_end_frac,
    )
    records.extend(hw_records)
    hw_counts = collections.Counter(r["action"] for r in hw_records)

    # 1. NOOP: 实机正常 + date/lab_train_normal_3000.csv + 边界平稳与开机无历史样本
    noop_left = max(0, per_class - hw_counts.get("NOOP", 0))
    csv_noop_n = int(noop_left * 0.55)
    records.extend(
        build_normal_episodes_from_csv(normal_csv, rng, csv_noop_n, split_name, csv_start_frac, csv_end_frac)
    )
    remain_noop = max(0, per_class - sum(1 for r in records if r["action"] == "NOOP"))
    noop_kinds = ["normal_edge_stable", "normal_edge_stable", "normal_no_history"]
    ep_idx = 0
    while remain_noop > 0:
        kind = noop_kinds[ep_idx % len(noop_kinds)]
        seg_len = min(remain_noop, rng.randint(6, 12))
        records.extend(gen_noop_synthetic_episode(rng, f"{split_name}_noop_{ep_idx:03d}", kind, seg_len))
        remain_noop -= seg_len
        ep_idx += 1

    # 2. ACT: 覆盖单因可本地调节 + 高危烟雾超限（确保烟雾超限占比充足，保证高危召回）
    act_kinds = [
        "high_temp_clear",
        "high_temp_clear",
        "low_temp_clear",
        "high_humidity_clear",
        "high_humidity_clear",
        "low_humidity_clear",
        "light_dark_fault",
        "light_overbright",
        "temp_humidity_co_high",
        "smoke_alarm_breach",
        "smoke_alarm_breach",
    ]
    remain_act = max(0, per_class - hw_counts.get("ACT", 0))
    ep_idx = 0
    while remain_act > 0:
        kind = act_kinds[ep_idx % len(act_kinds)]
        seg_len = min(remain_act, rng.randint(6, 12))
        records.extend(gen_act_episode(rng, f"{split_name}_act_{ep_idx:03d}", kind, seg_len))
        remain_act -= seg_len
        ep_idx += 1

    # 3. ESCALATE: 覆盖烟雾近阈值、传感器缺失/掉线、边界模糊、冲突复合、剧烈升温、硬件急停
    esc_kinds = [
        "smoke_near_threshold",
        "smoke_near_threshold",
        "sensor_missing",
        "sensor_missing",
        "sensor_zero_offline",
        "ambiguous_mild_drift",
        "ambiguous_mild_drift",
        "conflicting_anomalies",
        "severe_temp_spike",
        "estop_latched",
    ]
    remain_esc = max(0, per_class - hw_counts.get("ESCALATE", 0))
    ep_idx = 0
    while remain_esc > 0:
        kind = esc_kinds[ep_idx % len(esc_kinds)]
        seg_len = min(remain_esc, rng.randint(6, 12))
        records.extend(gen_escalate_episode(rng, f"{split_name}_esc_{ep_idx:03d}", kind, seg_len))
        remain_esc -= seg_len
        ep_idx += 1

    return records


def build_external_test_from_csv(test_csv):
    """把 date/lab_test_labeled_1000.csv 转换为独立外部评测集，不混入训练/验证。"""
    with pathlib.Path(test_csv).open(encoding="utf-8-sig") as handle:
        rows = list(csv.DictReader(handle))

    records = []
    prev = None
    ep_counter = 0
    last_type = None
    for idx, row in enumerate(rows):
        cur = row_to_telemetry(row)
        atype = row["anomaly_type"]
        if atype != last_type:
            ep_counter += 1
            last_type = atype
        notify = int(row["notify_admin"])
        is_anom = int(row["is_anomaly"])

        if atype == "normal":
            action = "NOOP"
            risk = 0.05
            conf = 0.90
        elif atype == "smoke_alert":
            action = "ACT"
            risk = 0.95
            conf = 0.94
        elif atype == "estop":
            action = "ESCALATE"
            risk = 0.92
            conf = 0.55
        elif atype in ("high_temp", "high_humidity", "light_fault"):
            action = "ACT"
            risk = 0.65
            conf = 0.88
        elif atype == "temp_spike":
            delta_t = 0.0 if prev is None else abs(cur["tempC"] - prev["tempC"])
            if notify == 1 or cur["tempC"] >= 31.0:
                action = "ESCALATE"
                risk = 0.88
                conf = 0.50
            elif cur["tempC"] > TARGETS["temp_max"] + 0.8:
                action = "ACT"
                risk = 0.65
                conf = 0.85
            elif delta_t >= 0.8:
                action = "ESCALATE"
                risk = 0.45
                conf = 0.55
            else:
                action = "NOOP"
                risk = 0.15
                conf = 0.80
        else:
            action = "ESCALATE"
            risk = 0.60
            conf = 0.50

        records.append({
            "episode_id": f"ext_test_ep_{ep_counter:02d}_{atype}",
            "scenario": atype,
            "anomaly_type": atype,
            "is_anomaly": is_anom,
            "notify_admin": notify,
            "action": action,
            "degrade_risk": risk,
            "confidence": conf,
            "source": row.get("source", "synthetic_sim"),
            "timestamp": row.get("timestamp"),
            "seq": int(row["seq"]),
            "current": cur,
            "previous": prev,
        })
        prev = cur
    return records


def finalize_jsonl(records, edge_url=None, dedupe=True):
    items = []
    seen = set()
    edge_checked = 0
    for rec in records:
        local_text = build_state_text(rec["current"], rec["previous"])
        state_text = local_text
        if edge_url:
            edge_text = fetch_edge_state_text(edge_url, rec["current"], rec["previous"])
            if edge_text != local_text:
                raise RuntimeError(f"state_text 与 Java 侧不一致：\n  local={local_text}\n  edge ={edge_text}")
            state_text = edge_text
            edge_checked += 1
        if dedupe and state_text in seen:
            continue
        seen.add(state_text)
        items.append({
            "state_text": state_text,
            "action": rec["action"],
            "degrade_risk": rec["degrade_risk"],
            "confidence": rec["confidence"],
            "episode_id": rec["episode_id"],
            "scenario": rec["scenario"],
            "anomaly_type": rec["anomaly_type"],
            "notify_admin": rec["notify_admin"],
            "source": rec["source"],
        })
    return items, edge_checked


def write_jsonl(path, items):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for item in items:
            handle.write(json.dumps(item, ensure_ascii=False) + "\n")


def write_v11_csv(path, records):
    """同步导出标准 v1.1 格式 CSV（跳过含缺失值的行用空字符串表示），便于复用或人工抽检。"""
    fieldnames = [
        "timestamp", "seq", "temp_c", "humidity_pct", "light_lux", "smoke_pct",
        "window_pct", "fan_pct", "light_pct", "safety", "source",
        "is_anomaly", "anomaly_type", "notify_admin", "target_action", "degrade_risk", "episode_id",
    ]
    base_time = datetime.datetime(2026, 12, 12, 9, 0, 0)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fieldnames)
        writer.writeheader()
        for idx, rec in enumerate(records, start=1):
            cur = rec["current"]
            ts = (base_time + datetime.timedelta(seconds=5 * idx)).strftime("%Y-%m-%d %H:%M:%S")
            writer.writerow({
                "timestamp": ts,
                "seq": idx,
                "temp_c": "" if is_missing(cur["tempC"]) else f"{cur['tempC']:.1f}",
                "humidity_pct": "" if is_missing(cur["humidityPct"]) else f"{cur['humidityPct']:.1f}",
                "light_lux": "" if is_missing(cur["lux"]) else int(round(cur["lux"])),
                "smoke_pct": "" if is_missing(cur["smokePpm"]) else int(round(cur["smokePpm"])),
                "window_pct": cur["windowPct"],
                "fan_pct": cur["fanPct"],
                "light_pct": cur["lightPct"],
                "safety": cur["safety"],
                "source": rec["source"],
                "is_anomaly": rec["is_anomaly"],
                "anomaly_type": rec["anomaly_type"],
                "notify_admin": rec["notify_admin"],
                "target_action": rec["action"],
                "degrade_risk": rec["degrade_risk"],
                "episode_id": rec["episode_id"],
            })


def summarize(name, items):
    act = collections.Counter(x["action"] for x in items)
    risk = collections.Counter(max(0, min(3, int(float(x["degrade_risk"]) * 4))) for x in items)
    scenarios = collections.Counter(x["scenario"] for x in items)
    episodes = len({x["episode_id"] for x in items})
    print(f"[{name}] total={len(items)}, episodes={episodes}")
    print(f"  action   : {dict(act)}")
    print(f"  risk(0-3): {dict(sorted(risk.items()))}")
    print(f"  scenarios: {dict(scenarios)}")


def main():
    parser = argparse.ArgumentParser(description="补全 LabGuard v1.1 的 laya 微调数据集")
    parser.add_argument("--normal-csv", default=str(DEFAULT_NORMAL_CSV))
    parser.add_argument("--hardware-csv", default=str(DEFAULT_HARDWARE_CSV),
                        help="实机录制遥测 CSV（存在时自动按 80/20 时间切分混入训练与验证）")
    parser.add_argument("--test-csv", default=str(DEFAULT_TEST_CSV))
    parser.add_argument("--out-dir", default=str(DEFAULT_OUT_DIR))
    parser.add_argument("--train-per-class", type=int, default=650, help="训练集每个动作类的目标样本数")
    parser.add_argument("--val-per-class", type=int, default=150, help="验证集每个动作类的目标样本数")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--edge", default="", help="可选：Java edge 服务地址（如 http://127.0.0.1:8080），用于强校验 state_text 一致性")
    args = parser.parse_args()

    out_dir = pathlib.Path(args.out_dir)
    edge_url = args.edge.strip() or None

    # 训练集用前 80% 区间，验证集用后 20% 区间 + 独立随机种子，杜绝时间序列泄漏
    train_rng = random.Random(args.seed)
    val_rng = random.Random(args.seed + 10007)

    train_raw = generate_split("train", train_rng, args.normal_csv, args.hardware_csv, args.train_per_class, 0.0, 0.80)
    val_raw = generate_split("val", val_rng, args.normal_csv, args.hardware_csv, args.val_per_class, 0.80, 1.00)
    test_raw = build_external_test_from_csv(args.test_csv)

    train_items, checked_t = finalize_jsonl(train_raw, edge_url=edge_url, dedupe=True)
    val_items, checked_v = finalize_jsonl(val_raw, edge_url=edge_url, dedupe=True)
    test_items, checked_e = finalize_jsonl(test_raw, edge_url=edge_url, dedupe=False)

    # 额外防护：把验证集中与训练集完全撞文本的样本剔除
    train_texts = {x["state_text"] for x in train_items}
    val_items = [x for x in val_items if x["state_text"] not in train_texts]

    train_rng.shuffle(train_items)
    val_rng.shuffle(val_items)

    write_jsonl(out_dir / "labguard_train.jsonl", train_items)
    write_jsonl(out_dir / "labguard_val.jsonl", val_items)
    write_jsonl(out_dir / "labguard_test.jsonl", test_items)
    write_v11_csv(out_dir / "labguard_augmented_episodes.csv", train_raw + val_raw)

    summarize("train", train_items)
    summarize("val  ", val_items)
    summarize("test ", test_items)
    if edge_url:
        print(f"已与 Java edge ({edge_url}) 完成 {checked_t + checked_v + checked_e} 条 state_text 强一致性校验")
    print(f"已写出到：{out_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
