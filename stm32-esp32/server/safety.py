"""LabGuard 边缘本地毫秒级安全联锁（对应 Skill: lab-safety-interlock）。

核心原则：不依赖网络与大语言模型，在边缘本地直接拦截高危工况。
"""

from __future__ import annotations

from dataclasses import dataclass

from protocol import (
    EXTREME_TEMP_HIGH_C,
    EXTREME_TEMP_LOW_C,
    SMOKE_ALARM_ON_PCT,
    TelemetrySample,
    validate_targets,
)


@dataclass(frozen=True)
class SafetyVerdict:
    triggered: bool
    code: str                    # ok | estop | smoke_alert | extreme_temp
    severity: str                # normal | critical
    notify_admin: bool
    block_remote_control: bool
    recommended_action: str      # none | stop | emergency_vent | emergency_cool
    recommended_targets: dict[str, int] | None
    reason: str


def check_safety_interlock(sample: TelemetrySample) -> SafetyVerdict:
    """对单帧遥测执行确定性安全硬红线检查（毫秒级，零外部依赖）。"""
    if sample.safety == "estop":
        return SafetyVerdict(
            triggered=True,
            code="estop",
            severity="critical",
            notify_admin=True,
            block_remote_control=True,
            recommended_action="stop",
            recommended_targets={"window_pct": 0, "fan_pct": 0, "light_pct": 0},
            reason="STM32 本地物理急停（PB1）已锁存，禁止远程下发控制指令，需现场排查后按 PB11 复位。",
        )

    if sample.smoke_pct >= SMOKE_ALARM_ON_PCT:
        return SafetyVerdict(
            triggered=True,
            code="smoke_alert",
            severity="critical",
            notify_admin=True,
            block_remote_control=False,
            recommended_action="emergency_vent",
            recommended_targets={"window_pct": 100, "fan_pct": 100, "light_pct": 100},
            reason=f"MQ-2 烟雾浓度 {sample.smoke_pct}% >= 硬红线 {SMOKE_ALARM_ON_PCT}%，立即启动全速排风并通知管理员。",
        )

    if sample.temp_c >= EXTREME_TEMP_HIGH_C:
        return SafetyVerdict(
            triggered=True,
            code="extreme_temp",
            severity="critical",
            notify_admin=True,
            block_remote_control=False,
            recommended_action="emergency_cool",
            recommended_targets={"window_pct": 100, "fan_pct": 100, "light_pct": sample.light_pct},
            reason=f"环境温度 {sample.temp_c:.1f}℃ >= 极端过温红线 {EXTREME_TEMP_HIGH_C:.1f}℃，立即强力降温并通知管理员。",
        )

    if sample.temp_c <= EXTREME_TEMP_LOW_C:
        return SafetyVerdict(
            triggered=True,
            code="extreme_temp",
            severity="critical",
            notify_admin=True,
            block_remote_control=False,
            recommended_action="stop",
            recommended_targets={"window_pct": 0, "fan_pct": 0, "light_pct": sample.light_pct},
            reason=f"环境温度 {sample.temp_c:.1f}℃ <= 极端低温红线 {EXTREME_TEMP_LOW_C:.1f}℃，立即关闭窗户与风扇并通知管理员。",
        )

    return SafetyVerdict(
        triggered=False,
        code="ok",
        severity="normal",
        notify_admin=False,
        block_remote_control=False,
        recommended_action="none",
        recommended_targets=None,
        reason="安全联锁检查正常",
    )


def guard_outgoing_targets(
    targets: dict[str, int],
    latest: TelemetrySample | None,
) -> dict[str, int]:
    """指令下发前二次联锁门禁：校验范围并阻止在 estop 下发无效控制。"""
    valid = validate_targets(
        int(targets["window_pct"]),
        int(targets["fan_pct"]),
        int(targets["light_pct"]),
    )
    if latest is not None and latest.safety == "estop":
        if any(v > 0 for v in valid.values()):
            raise RuntimeError("安全联锁拦截：STM32 处于硬件急停锁存状态（estop），拒绝开启执行器")
    return valid
