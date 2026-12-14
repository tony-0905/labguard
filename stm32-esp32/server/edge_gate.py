"""LabGuard 边缘不确定性感知门控引擎（对应 Skill: lab-env-assess）。

实现端云协同架构中的“成本-可靠性帕累托前沿”可调工作点：
- Layer 0: 调用 `safety.py` 毫秒级硬联锁（烟雾 >= 50%、estop、极端温度 >= 35℃），零延迟直通。
- Layer 1: 基于动态滑窗基线偏离 + 变化率提取多维标准化风险分，过滤跨季节/昼夜缓慢漂移。
- act_head: 同时估计异常概率 p_anom 与决策不确定性 uncertainty，结合可配参数
  `escalate_cost` 与 `cost_wrong_act` 在三态动作间做最小期望代价决策：
  `keep`（正常保持）/ `local_act`（边缘直接执行）/ `escalate`（升级至云端大模型研判）。
"""

from __future__ import annotations

import math
import time
from collections import deque
from dataclasses import asdict, dataclass
from typing import Any

from config import GateConfig
from features import TargetBand, build_state_text, extract_window_features
from protocol import DEFAULT_BASELINE, TelemetrySample
from safety import check_safety_interlock


@dataclass(frozen=True)
class GateAssessment:
    decision: str                 # keep | local_act | escalate
    anomaly_type: str             # normal | temp_spike | high_temp | high_humidity | light_fault | smoke_alert | estop | compound
    urgency: str                  # low | medium | high | critical
    anomaly_score: float          # 0.0 ~ 1.0 校准风险分
    uncertainty: float            # 0.0 ~ 1.0 边界/复合不确定度
    converging: bool
    notify_admin: bool
    recommended_targets: dict[str, int] | None
    state_text: str
    reason: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def _sigmoid(x: float) -> float:
    if x >= 0:
        z = math.exp(-x)
        return 1.0 / (1.0 + z)
    z = math.exp(x)
    return z / (1.0 + z)


class EdgeGateEngine:
    """带动态基线跟踪、防抖、冷却与可调帕累托工作点的边缘评估引擎。"""

    def __init__(
        self,
        config: GateConfig | None = None,
        target_band: TargetBand | None = None,
        initial_baseline: dict[str, float] | None = None,
    ) -> None:
        self.config = config or GateConfig()
        self.target_band = target_band or TargetBand()
        self.baseline: dict[str, float] = {**DEFAULT_BASELINE, **(initial_baseline or {})}
        self.window: deque[TelemetrySample] = deque(maxlen=max(2, self.config.window_size))
        self._consecutive_anom = 0
        self._last_escalate_ts = -1e9
        self._step_index = 0

    def update_config(
        self,
        escalate_cost: float | None = None,
        cost_wrong_act: float | None = None,
    ) -> None:
        self.config = GateConfig(
            escalate_cost=self.config.escalate_cost if escalate_cost is None else escalate_cost,
            cost_wrong_act=self.config.cost_wrong_act if cost_wrong_act is None else cost_wrong_act,
            debounce_steps=self.config.debounce_steps,
            cooldown_seconds=self.config.cooldown_seconds,
            baseline_alpha=self.config.baseline_alpha,
            window_size=self.config.window_size,
        )

    def _update_baseline(self, sample: TelemetrySample) -> None:
        """仅在正常平稳工况下用低通 EMA 慢速跟踪基线，适应昼夜和季节缓慢漂移。"""
        alpha = self.config.baseline_alpha
        # 若 LED 开灯，先扣除 LED 对 LDR 读数的预期增量再更新自然光基线
        ambient_light_est = max(5.0, sample.light_lux - sample.light_pct * 0.35)
        self.baseline["temp_c"] = (1.0 - alpha) * self.baseline["temp_c"] + alpha * sample.temp_c
        self.baseline["humidity_pct"] = (
            (1.0 - alpha) * self.baseline["humidity_pct"] + alpha * sample.humidity_pct
        )
        self.baseline["light_lux"] = (
            (1.0 - alpha) * self.baseline["light_lux"] + alpha * ambient_light_est
        )
        self.baseline["smoke_pct"] = (
            (1.0 - alpha) * self.baseline["smoke_pct"] + alpha * sample.smoke_pct
        )

    def _suggest_local_targets(
        self, anomaly_type: str, sample: TelemetrySample
    ) -> dict[str, int]:
        w, f, l = sample.window_pct, sample.fan_pct, sample.light_pct
        if anomaly_type in ("temp_spike", "high_temp"):
            w = max(w, 80)
            f = max(f, 75)
        elif anomaly_type == "high_humidity":
            w = max(w, 75)
            f = max(f, 65)
        elif anomaly_type == "light_fault":
            l = max(l, 80)
        elif anomaly_type == "smoke_alert":
            w, f, l = 100, 100, 100
        elif anomaly_type == "estop":
            w, f, l = 0, 0, 0
        else:
            w = max(w, 70)
            f = max(f, 60)
        return {"window_pct": w, "fan_pct": f, "light_pct": l}

    def assess(
        self,
        sample: TelemetrySample,
        task_goal: str = "",
        now_sec: float | None = None,
        use_debounce: bool = True,
    ) -> GateAssessment:
        """对新到达的一帧遥测执行完整评估。"""
        ts = time.monotonic() if now_sec is None else now_sec
        self._step_index += 1
        self.window.append(sample)
        state_text = build_state_text(
            list(self.window),
            baseline=self.baseline,
            target_band=self.target_band,
            task_goal=task_goal,
        )

        # ---- Layer 0：硬安全联锁（毫秒级直通，不受防抖与冷却限制）----
        safety = check_safety_interlock(sample)
        if safety.triggered:
            self._consecutive_anom = self.config.debounce_steps
            self._last_escalate_ts = ts
            return GateAssessment(
                decision="escalate",
                anomaly_type=safety.code if safety.code != "extreme_temp" else "temp_spike",
                urgency="critical",
                anomaly_score=1.0,
                uncertainty=0.0,
                converging=False,
                notify_admin=safety.notify_admin,
                recommended_targets=safety.recommended_targets,
                state_text=state_text,
                reason=f"[硬安全联锁] {safety.reason}",
            )

        # ---- Layer 1：动态偏离 + 变化率异常通道评分 ----
        feat = extract_window_features(
            list(self.window),
            baseline=self.baseline,
            target_band=self.target_band,
        )

        # 各维度标准化异常强度（结合相对偏离与绝对舒适界，天然抵抗季节慢漂）
        temp_z = max(
            0.0,
            (feat.dev_temp_c - 2.8) / 1.8,
            (feat.delta_temp_c - 1.2) / 0.8,
            (feat.temp_c - 27.5) / 2.0,
        )
        hum_z = max(
            0.0,
            (feat.dev_humidity_pct - 12.0) / 5.5,
            (feat.delta_humidity_pct - 4.5) / 2.5,
            (feat.humidity_pct - 62.0) / 5.0,
        )
        # 光照异常仅在明显骤暗且低于安全下限时触发，避免白天正常变亮或开灯误报
        light_z = max(
            0.0,
            ((16.0 - feat.light_lux) / 4.0) if feat.light_lux < 16 else 0.0,
            ((-feat.dev_light_pct - 18.0) / 6.0) if feat.light_lux < 18 else 0.0,
        )
        smoke_z = max(
            0.0,
            (feat.dev_smoke_pct - 11.0) / 4.5,
            (feat.delta_smoke_pct - 6.0) / 3.0,
            (feat.smoke_pct - 38.0) / 4.0,
        )

        channel_scores = {
            "temp_spike": temp_z if feat.delta_temp_c >= 0.8 or feat.dev_temp_c >= 5.5 else 0.0,
            "high_temp": temp_z if feat.temp_c >= 27.0 and feat.delta_temp_c < 0.8 else 0.0,
            "high_humidity": hum_z,
            "light_fault": light_z,
            "smoke_alert": smoke_z,
        }
        active_channels = [k for k, v in channel_scores.items() if v >= 0.8]
        max_z = max(channel_scores.values())
        anomaly_score = round(_sigmoid((max_z - 1.0) * 2.2), 4)

        # 判断主异常类别
        if not active_channels:
            anomaly_type = "normal"
        elif len(active_channels) >= 2 and not (
            set(active_channels) <= {"temp_spike", "high_temp", "high_humidity"}
            and max(temp_z, hum_z) > 2.2
        ):
            anomaly_type = "compound"
        else:
            anomaly_type = max(channel_scores, key=lambda k: channel_scores[k])

        # ---- 不确定性估计（act_head 核心）----
        # 1) 边界不确定性：p_anom 越靠近 0.5，熵越高
        # 2) 复合冲突不确定性：多通道同时告警或急速攀升时不确定性增大
        # 3) 趋势恶化加成：执行器已开但仍未收敛时不确定性增大
        boundary_u = 4.0 * anomaly_score * (1.0 - anomaly_score)  # 0~1，在 0.5 处最大
        compound_u = 0.38 if len(active_channels) >= 2 else 0.0
        rapid_surge_u = 0.35 if (feat.delta_temp_c >= 1.4 or feat.delta_smoke_pct >= 6.0) else 0.0
        severity_u = 0.50 if (feat.temp_c >= 30.0 or feat.dev_temp_c >= 5.5 or feat.smoke_pct >= 42) else 0.0
        non_converge_u = (
            0.25
            if (not feat.converging and (sample.fan_pct > 0 or sample.window_pct > 0))
            else 0.0
        )
        uncertainty = round(
            min(1.0, 0.55 * boundary_u + compound_u + rapid_surge_u + severity_u + non_converge_u),
            4,
        )

        # ---- 正常工况处理与动态基线慢跟踪 ----
        is_candidate_anom = anomaly_score >= 0.52 or max_z >= 1.0
        if not is_candidate_anom:
            self._consecutive_anom = 0
            # 只有非常平稳的帧才更新动态基线，防止异常缓慢污染基线
            if max_z < 0.35 and sample.smoke_pct < 38:
                self._update_baseline(sample)
            return GateAssessment(
                decision="keep",
                anomaly_type="normal",
                urgency="low",
                anomaly_score=anomaly_score,
                uncertainty=round(uncertainty * 0.3, 4),
                converging=True,
                notify_admin=False,
                recommended_targets=None,
                state_text=state_text,
                reason="环境读数位于动态基线正常范围内",
            )

        self._consecutive_anom += 1
        if use_debounce and self._consecutive_anom < self.config.debounce_steps and max_z < 2.0:
            return GateAssessment(
                decision="keep",
                anomaly_type=anomaly_type,
                urgency="low",
                anomaly_score=anomaly_score,
                uncertainty=uncertainty,
                converging=feat.converging,
                notify_admin=False,
                recommended_targets=None,
                state_text=state_text,
                reason=(
                    f"防抖观察中 ({self._consecutive_anom}/{self.config.debounce_steps})，"
                    f"暂不触发动作 (score={anomaly_score:.2f})"
                ),
            )

        # ---- 帕累托决策头：比较“边缘直接执行期望风险”与“云端升级代价” ----
        # 边缘误判/漏升级的期望风险：expected_local_risk = uncertainty * cost_wrong_act
        expected_local_risk = uncertainty * self.config.cost_wrong_act
        severe_notify = (
            feat.temp_c >= 31.0
            or (feat.dev_temp_c >= 6.0 and feat.delta_temp_c >= 1.2)
            or feat.smoke_pct >= 46
        )
        in_cooldown = (ts - self._last_escalate_ts) < self.config.cooldown_seconds

        if (expected_local_risk >= self.config.escalate_cost or severe_notify) and (
            not in_cooldown or severe_notify
        ):
            self._last_escalate_ts = ts
            urgency = "critical" if severe_notify else "high"
            return GateAssessment(
                decision="escalate",
                anomaly_type=anomaly_type,
                urgency=urgency,
                anomaly_score=anomaly_score,
                uncertainty=uncertainty,
                converging=feat.converging,
                notify_admin=severe_notify,
                recommended_targets=self._suggest_local_targets(anomaly_type, sample),
                state_text=state_text,
                reason=(
                    f"不确定性期望风险 {expected_local_risk:.2f} >= 升级成本 {self.config.escalate_cost:.2f} "
                    f"(u={uncertainty:.2f}, type={anomaly_type})，升级云端大模型研判"
                ),
            )

        targets = self._suggest_local_targets(anomaly_type, sample)
        return GateAssessment(
            decision="local_act",
            anomaly_type=anomaly_type,
            urgency="medium",
            anomaly_score=anomaly_score,
            uncertainty=uncertainty,
            converging=feat.converging,
            notify_admin=False,
            recommended_targets=targets,
            state_text=state_text,
            reason=(
                f"边缘高置信度处置 ({anomaly_type}, score={anomaly_score:.2f}, u={uncertainty:.2f} < "
                f"阈值 {self.config.escalate_cost / max(self.config.cost_wrong_act, 1e-6):.2f})，"
                f"直接本地下发执行器目标，免去云端调用"
            ),
        )
