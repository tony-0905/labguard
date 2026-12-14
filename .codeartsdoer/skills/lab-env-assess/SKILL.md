---
name: lab-env-assess
description: 当已有状态文本或遥测、需要判断环境退化风险并决定本地动作/升级云端/不动作时使用；封装 laya 推理与不确定性感知门控，可通过 escalate_cost 与 cost_wrong_act 调整 operating point。
---

# 环境状态评估（lab-env-assess）

把状态文本（或结构化遥测）评估为 typed 判断，并给出动作：本地动作 / 升级云端 / 不动作。封装 laya 决策模型的推理逻辑与**不确定性感知门控**。

## 何时使用

- 已有状态文本，需要判断"环境是否退化、要不要动作、要不要升级"时。
- 需要按场景成本动态调整 operating point 时。

## 输入

- `state_text`：来自 `lab-telemetry-feature` 的状态文本；也可直接给结构化遥测。
- 配置参数（**改配置即可，不用改代码**）：

| 参数 | 含义 | 默认 |
| --- | --- | --- |
| `escalate_cost` | 升级云端/人工的代价 | 1.0 |
| `cost_wrong_act` | 误动作代价 | 5.0 |
| `confidence_threshold` | 置信度低于此值则升级 | 0.6 |

## 输出（typed）

```json
{"degrade_risk":0.5,"confidence":0.95,"urgency":0.5,"action":"ESCALATE","reasons":["温度 = 28.00 超出目标区间 [22.00, 26.00]"]}
```

- `degrade_risk` ∈ [0,1]：退化风险；`confidence` ∈ [0,1]：判断置信度；`urgency` ∈ [0,1]：紧迫度。
- `action` ∈ `NOOP | ACT | ESCALATE`；`reasons[]`：决策依据，供审计回放。

## 决策策略（不确定性感知门控）

1. `degrade_risk < 0.2` → **NOOP**（保持观察）。
2. 烟雾 / 可燃气达到阈值 → **ACT**（安全优先，立即本地动作；具体联锁交 `lab-safety-interlock`）。
3. `confidence < confidence_threshold` → **ESCALATE**（不确定就别乱动，交云端/人）。
4. 否则比较期望损失：
   - `actLoss = degrade_risk * cost_wrong_act`
   - `escalateLoss = escalate_cost * (1 + (1 - confidence))`
   - `actLoss <= escalateLoss` → **ACT**，否则 **ESCALATE**。

## 可调 operating point（成本-可靠性帕累托前沿）

`escalate_cost` 调高 → 更倾向本地 ACT（少升级、省云端）；调低 → 更倾向 ESCALATE（更稳、少漏判）。
这条曲线就是赛题创新点：在"省成本"与"少漏判"之间可调的平衡点，**改配置即可移动 operating point，不用改代码**。

## 实现参考

`labguard-edge/src/main/java/com/labguard/edge/assess/EnvAssessor.java`。
真实 laya 小模型接入时只替换打分部分，保持 `Action` 与 `Assessment` 输出契约不变。

## 与其他 Skill 的关系

- 输入来自 `lab-telemetry-feature`。
- 气体超限的安全动作最终由 `lab-safety-interlock` 兜底执行。
