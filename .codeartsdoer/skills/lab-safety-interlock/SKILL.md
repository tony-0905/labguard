---
name: lab-safety-interlock
description: 当下发任何控制指令前、或收到可能超限的烟雾/可燃气读数时使用；边缘本地毫秒级硬联锁，禁止依赖网络与模型，超限立即断电/报警。
---

# 安全联锁（lab-safety-interlock）

在下发任何控制指令前、以及持续监控中，检查烟雾 / 可燃气是否超限。
**硬约束：本地毫秒级、同步、无 IO，不依赖网络与任何模型。**

## 何时使用

- 每次准备下发风扇 / 电机 / 报警等控制指令之前。
- 每收到一批含烟雾或可燃气读数的遥测时。

## 硬约束（违反即故障）

- **不得**调用网络、数据库、云端大模型或任何远程服务。
- **不得**依赖 `lab-env-assess` 的推理结果才做安全判断——安全判断先于且独立于模型。
- 必须在边缘本地毫秒级完成，纯内存阈值比较。

## 输入

- `smokePpm`、`gasPpm` 当前读数（缺失时不臆造触发）。
- 阈值：`烟雾 <= 200 ppm`、`可燃气 <= 400 ppm`（默认，团队确认后可改 `EnvTargets`）。

## 触发规则

- `smokePpm >= smoke_threshold` **或** `gasPpm >= gas_threshold` → 触发。

## 输出

```json
{"triggered":true,"emergency_shutdown":true,"reasons":["烟雾 250.00ppm >= 阈值 200.00ppm"]}
```

- `triggered`：是否触发联锁；`emergency_shutdown`：是否需立即断电/报警；`reasons[]`：触发依据。

## 触发后的动作

- 立即断电 / 关闭执行器、拉起本地声光报警。
- 记录触发时刻与读数，交给上层（`RDS` 审计）持久化——**持久化不在本 Skill 内做 IO**。

## 实现参考

`labguard-edge/src/main/java/com/labguard/edge/safety/SafetyInterlock.java`。

## 与其他 Skill 的关系

- `lab-env-assess` 判定气体超限并倾向 ACT 时，由本 Skill 执行强制联锁兜底。
