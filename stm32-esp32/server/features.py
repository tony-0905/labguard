"""LabGuard 唯一化遥测特征构造与状态序列化模块（对应 Skill: lab-telemetry-feature）。

遵循 `.codeartsdoer/rules/labguard-standards.md`：
全系统所有将数值遥测转为决策模型 / LLM 输入文本的逻辑必须统一调用 `build_state_text()`，
杜绝训练、仿真评估与线上推理之间的分布漂移。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence

from protocol import (
    DEFAULT_BASELINE,
    EXTREME_TEMP_HIGH_C,
    SMOKE_ALARM_ON_PCT,
    TelemetrySample,
)


@dataclass(frozen=True)
class TargetBand:
    """当前实验场景允许的舒适/安全目标区间。"""

    temp_min_c: float = 18.0
    temp_max_c: float = 26.0
    humidity_min_pct: float = 30.0
    humidity_max_pct: float = 60.0
    light_min_pct: int = 20
    smoke_alarm_pct: int = SMOKE_ALARM_ON_PCT


@dataclass(frozen=True)
class TelemetryFeatures:
    """单窗口结构化特征（绝对值 + 动态基线偏离 + 短时变化率 + 执行器上下文）。"""

    temp_c: float
    humidity_pct: float
    light_lux: int
    smoke_pct: int
    dev_temp_c: float
    dev_humidity_pct: float
    dev_light_pct: float
    dev_smoke_pct: float
    delta_temp_c: float
    delta_humidity_pct: float
    delta_light_pct: float
    delta_smoke_pct: float
    window_pct: int
    fan_pct: int
    light_pct: int
    safety: str
    converging: bool


def extract_window_features(
    window: Sequence[TelemetrySample],
    baseline: dict[str, float] | None = None,
    target_band: TargetBand | None = None,
) -> TelemetryFeatures:
    """从时序遥测滑窗中提取偏差、趋势与收敛性特征。"""
    if not window:
        raise ValueError("遥测滑窗不能为空")

    base = {**DEFAULT_BASELINE, **(baseline or {})}
    band = target_band or TargetBand()
    cur = window[-1]
    prev = window[0] if len(window) >= 2 else cur

    # 考虑 LED 补光对 LDR 读数的正常贡献（约 +0.35 * light_pct），避免把正常开灯误判为异常
    expected_light = base["light_lux"] + cur.light_pct * 0.35

    dev_temp = round(cur.temp_c - base["temp_c"], 2)
    dev_hum = round(cur.humidity_pct - base["humidity_pct"], 2)
    dev_light = round(cur.light_lux - expected_light, 1)
    dev_smoke = round(cur.smoke_pct - base["smoke_pct"], 1)

    delta_temp = round(cur.temp_c - prev.temp_c, 2)
    delta_hum = round(cur.humidity_pct - prev.humidity_pct, 2)
    delta_light = round(float(cur.light_lux - prev.light_lux), 1)
    delta_smoke = round(float(cur.smoke_pct - prev.smoke_pct), 1)

    # 判断当前趋势是否正在向目标区间收敛
    converging = True
    if cur.temp_c > band.temp_max_c and delta_temp >= 0.0:
        converging = False
    if cur.humidity_pct > band.humidity_max_pct and delta_hum >= 0.0:
        converging = False
    if cur.light_lux < band.light_min_pct and delta_light <= 0.0:
        converging = False
    if cur.smoke_pct >= band.smoke_alarm_pct or (delta_smoke >= 8.0 and cur.smoke_pct > base["smoke_pct"] + 10.0):
        converging = False
    if cur.safety == "estop":
        converging = False

    return TelemetryFeatures(
        temp_c=cur.temp_c,
        humidity_pct=cur.humidity_pct,
        light_lux=cur.light_lux,
        smoke_pct=cur.smoke_pct,
        dev_temp_c=dev_temp,
        dev_humidity_pct=dev_hum,
        dev_light_pct=dev_light,
        dev_smoke_pct=dev_smoke,
        delta_temp_c=delta_temp,
        delta_humidity_pct=delta_hum,
        delta_light_pct=delta_light,
        delta_smoke_pct=delta_smoke,
        window_pct=cur.window_pct,
        fan_pct=cur.fan_pct,
        light_pct=cur.light_pct,
        safety=cur.safety,
        converging=converging,
    )


def build_state_text(
    window: Sequence[TelemetrySample],
    baseline: dict[str, float] | None = None,
    target_band: TargetBand | None = None,
    task_goal: str = "",
) -> str:
    """全项目唯一状态文本序列化函数（严格落实四原则：偏差、趋势、上下文、目标区间）。"""
    band = target_band or TargetBand()
    feat = extract_window_features(window, baseline=baseline, target_band=band)
    goal_text = task_goal.strip() or "维持实验室温湿度、光照与空气安全稳定"

    return (
        f"[LABGUARD_STATE v1]\n"
        f"TASK: {goal_text}\n"
        f"TARGET_BAND: temp=[{band.temp_min_c:.1f},{band.temp_max_c:.1f}]C "
        f"hum=[{band.humidity_min_pct:.1f},{band.humidity_max_pct:.1f}]% "
        f"light>={band.light_min_pct}% smoke<{band.smoke_alarm_pct}% "
        f"extreme_temp<{EXTREME_TEMP_HIGH_C:.1f}C\n"
        f"CURRENT: temp={feat.temp_c:.1f}C hum={feat.humidity_pct:.1f}% "
        f"light={feat.light_lux}% smoke={feat.smoke_pct}% safety={feat.safety}\n"
        f"DEVIATION: dT={feat.dev_temp_c:+.1f}C dH={feat.dev_humidity_pct:+.1f}% "
        f"dL={feat.dev_light_pct:+.0f}% dS={feat.dev_smoke_pct:+.0f}%\n"
        f"TREND({len(window)}steps): slopeT={feat.delta_temp_c:+.1f}C "
        f"slopeH={feat.delta_humidity_pct:+.1f}% "
        f"slopeL={feat.delta_light_pct:+.0f}% "
        f"slopeS={feat.delta_smoke_pct:+.0f}% converging={feat.converging}\n"
        f"ACTUATORS: window={feat.window_pct}% fan={feat.fan_pct}% light={feat.light_pct}%"
    )
