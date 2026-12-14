# LabGuard 架构说明

## 1. 设计目标

1. **边缘优先**：环境判断、动作决策、安全联锁都在实验室侧完成，不依赖公网。
2. **不确定性感知**：置信度低时宁可升级云端复核，也不在本地乱动。
3. **安全兜底**：烟雾/可燃气超限走同步阈值判断，优先级高于任何模型。
4. **可回放**：遥测、评估、命令、ACK 都写审计，支持事后复盘。

## 2. 数据流

```
MQTT 遥测
  └─ LabGuardTelemetryMapper        归一成 Telemetry（字段缺失记 NaN）
      └─ RedisTelemetryWindowStore  LPUSH + LTRIM + EXPIRE
          └─ TelemetryReceivedEvent
              ├─ SafetyInterlock    纯阈值，同步，无 IO
              ├─ EnvAssessor        规则打分 + laya 置信度
              └─ CommandService     自动命令（可关闭，同值去重）
                    └─ MQTT command topic
                          └─ ESP32 ACK topic
                                └─ CommandService.handleAck → Redis 任务状态
```

## 3. 模块职责

| 包 | 职责 | 关键约束 |
| --- | --- | --- |
| `feature` | 遥测→状态文本 | 唯一实现，禁止内联拼装 |
| `assess` | 风险/置信度/动作 | `escalate_cost`、`cost_wrong_act` 可配 |
| `safety` | 烟雾/可燃气联锁 | 纯函数，无网络、无模型 |
| `pipeline` | 遥测闭环编排 | 异常不影响 MQTT 回调线程 |
| `command` | 命令状态机、ACK、去重 | 绝对目标值、≤256 字节、幂等 |
| `store` | Redis 窗口/任务/锁 | 单主 Redis 近似互斥 |
| `audit` | RDS 审计 + OBS/本地归档 | 失败只降级，不回压主链路 |
| `iotda` | 华为云 IoTDA 桥接 | 设备侧 MQTT，默认关闭 |
| `laya` | laya 推理客户端 | 超时/异常回退规则 |

## 4. 命令状态机

```
PENDING → PUBLISHED → APPLIED
                    ├→ ACCEPTED
                    ├→ REJECTED
                    └→ TIMEOUT（查询时按 ack-timeout 判定）
         ↘ FAILED（校验失败 / payload 超长 / MQTT 未连接）
```

- 人工命令：`POST /api/command`，始终下发。
- 自动命令：`sendIfChanged`，Redis 记录每个模块上次目标值，同值不重发；
  下发前用 `SET NX PX` 锁避免多实例重复。
- QoS 1 可能重复投递，命令本身是绝对目标值，重复执行结果一致。

## 5. 决策与 operating point

```
degradeRisk < 0.2                      → NOOP
气体超限                                → ACT（安全优先，覆盖模型）
confidence < confidence-threshold       → ESCALATE
degradeRisk * costWrongAct
    <= escalateCost * (1 + 1 - confidence) → ACT
否则                                    → ESCALATE
```

`escalateCost` 越高越倾向本地动作，越低越倾向升级。这条曲线就是方案里的
“成本—可靠性帕累托前沿”，可以通过扫描参数产出实验曲线。

laya 接入后：

- laya 的 `confidence` 替换规则置信度，继续走同一套门控；
- laya 建议 `ESCALATE` 时，即使规则给出 ACT 也升级；
- laya 超时/异常时自动回退规则，决策链不断。

## 6. 华为云产品协同

| 产品 | 在本项目中的角色 | 为什么是它 |
| --- | --- | --- |
| IoTDA | 设备接入、物模型、命令通道 | 设备统一身份与在线状态，避免自建 broker 暴露 |
| Redis | 最新遥测窗口、任务状态、分布式锁 | 亚毫秒读写，天然适合滑动窗口与短 TTL |
| RDS for MySQL | 审计事件持久化 | 结构化查询、长期保留、可做报表 |
| OBS | 审计日志归档 | 冷数据低成本、支持生命周期 |
| ECS / SWR | 运行 edge 容器 | 与 RDS/Redis 同 VPC，内网低延迟 |

## 7. 故障与降级

| 故障 | 行为 |
| --- | --- |
| MQTT 断线 | paho 自动重连，重连后恢复订阅 |
| Redis 不可用 | 人工命令仍可下发，命令状态查询不可用；自动命令跳过（无法确认同值去重） |
| RDS 不可用 | 审计写失败只记日志，继续归档 |
| OBS 不可用 | 归档失败只记日志 |
| laya 超时 | 回退规则打分 |
| IoTDA 未配置 | 组件不加载 |

## 8. 安全边界

- 联锁路径禁止任何远程调用和模型推理。
- MQTT 凭据、云 AK/SK、RDS 密码只从环境变量注入。
- 仓库 `.gitignore` 排除真实凭据文件、`target/`、本地运行数据。
- 自动命令默认关闭，确认硬件模块后再打开。
