---
name: lab-safety-interlock
description: 实验室边缘本地毫秒级安全联锁约束，在指令下发与遥测接入前强制拦截烟雾超限、硬件急停与极端过温，不依赖网络与大模型。
version: 1.1.0
---

# Skill: `lab-safety-interlock`（本地安全联锁）

## 核心铁律
1. **本地独立生效**：高危安全判断必须在 STM32 固件与边缘进程本地毫秒级完成，严禁等待云端大模型响应或依赖公网连通。
2. **三级硬红线**：
   - **硬件急停（`safety == "estop"`）**：STM32 `PB1` 低电平立即归零全部执行器并锁存，拒绝所有 `CMD`，仅当 `PB1` 释放且按下 `PB11` 才允许解锁；服务端同步拦截一切控制下发并标记 `notify_admin=True`。
   - **烟雾超限（`smoke_pct >= 50`）**：对齐 STM32 `SMOKE_ALARM_ON_PCT=50%`（`<40%` 滞回解除）；STM32 立即触发 `PB15` 2.5kHz 蜂鸣器与 `EVT smoke_alarm detected`；服务端立即触发排风预案或告警并强制 `notify_admin=True`。
   - **极端过温（`temp_c >= 35.0`）**：跳过防抖直接进入紧急降温与管理员通知流程。
3. **执行器合法性校验**：所有下发目标必须通过 `validate_targets()`，严格限定 `0 <= pct <= 100` 的整型绝对值。

## 实现入口
- 服务端硬联锁：`server/safety.py`
- MCU 固件联锁：`firmware/stm32/portable_core/src/labguard_controller.c`、`firmware/stm32/App/board.c`
