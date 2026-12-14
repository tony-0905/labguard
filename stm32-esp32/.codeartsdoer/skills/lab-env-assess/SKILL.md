---
name: lab-env-assess
description: 封装 LabGuard 边缘不确定性感知门控模型，输出结构化环境风险评估与 act/escalate 决策，支持通过配置参数在成本-可靠性帕累托前沿上动态调节工作点。
version: 1.1.0
---

# Skill: `lab-env-assess`（边缘环境评估与不确定性门控）

## 职责边界
在端云协同架构中承担边缘门控决策：对每次遥测滑窗输出结构化判断（`anomaly_type`、`anomaly_score`、`uncertainty`、`converging`、`urgency`）及三态路由决策：
- `keep`：环境正常或正在收敛，无需动作，零云端调用；
- `local_act`：确定性高的常见异常（如单一高温/高湿/骤暗），由边缘直接下发受控执行器方案，低延迟零云端成本；
- `escalate`：复合异常、高不确定性或高危风险，升级至云端大模型（华为云/LLM Agent）深度研判，并决定是否 `notify_admin`。

## 帕累托工作点配置（无需改代码）
通过 `GateConfig`（环境变量或 JSON 配置）调节：
- `escalate_cost`（默认 `0.25`）：升级调用云端大模型的相对代价；降低该值系统更保守（升级率上升、漏判率下降），升高该值更偏重边缘自治。
- `cost_wrong_act`（默认 `1.00`）：边缘误判/漏升级的惩罚代价。
- `debounce_steps`（默认 `3`）：连续异常防抖步数，过滤瞬时毛刺。
- `cooldown_seconds`（默认 `30.0`）：单次升级冷却时间，防止告警风暴。

## 实现入口与验证
- 核心实现：`server/edge_gate.py`（`EdgeGateEngine.assess()`）
- 帕累托前沿对照实验：`server/eval_pareto.py`（自动对比 A 固定阈值 / B 纯云端 / C 纯边缘 / D 不确定性感知门控）
