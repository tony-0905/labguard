---
name: lab-telemetry-feature
description: 将 LabGuard 实验室多维数值时序遥测与动态基线转换为训练/推理同分布的结构化状态文本，弥合数值遥测与文本决策模型之间的分布鸿沟。
version: 1.1.0
---

# Skill: `lab-telemetry-feature`（遥测特征构造）

## 职责边界
将实验室传感器的原始数值窗口（温度、湿度、LDR 光照、MQ-2 烟雾、执行器状态、安全标志）与动态基线、任务目标整合为标准化特征字典与唯一化的状态文本。

## 四条核心构造原则
1. **给偏差（Deviation）**：不只给绝对数值（如 `21.4℃`），必须给出相对动态基线的偏离（如 `+7.2℃`），避免跨季节与昼夜变化引发误报。
2. **给趋势（Trend / Rate-of-Change）**：计算最近滑窗（如 15 秒 / 3 步）短时差分（`d_temp`、`d_hum`、`d_light`、`d_smoke`），捕捉突变与收敛方向。
3. **给上下文（Actuator & Safety Context）**：注入当前窗户、风扇、LED 占空比及硬件安全锁存状态，区分“执行器正常调节引起的变化”与“真实环境异常”。
4. **给目标区间（Target Band）**：明确当前任务允许的舒适/安全区间与硬红线（如 `smoke >= 50%` 报警、`temp >= 35℃` 极端过温）。

## 唯一实现入口
- 模块路径：`server/features.py`
- 唯一函数：
  - `extract_window_features(window, baseline, target_band) -> TelemetryFeatures`
  - `build_state_text(window, baseline=None, target_band=None, task_goal="") -> str`

## 使用约束
- 禁止在调用方手写字符串模板替代 `build_state_text()`。
- 数值格式固定保留：温度/湿度 1 位小数，光照/烟雾/执行器为整数百分比。
- `light_lux` 字段名兼容协议，实际含义为 PA4 LDR 相对亮度 `0–100%`；`smoke_pct` 正常空气底噪约 `27%`，严禁误设 `>20%` 为异常。
