# LabGuard · 实验室环境边缘决策系统

华为 ICT 大赛赛题 1 参赛项目：面向实验室环境的“边缘决策 + 安全联锁 + 云端审计”系统。
边缘侧用 laya 小模型做不确定性感知决策，只在高不确定时升级云端；气体超限走本地毫秒级联锁，
不依赖网络和大模型。

开源地址：https://gitee.com/along0905/labguard 

https://github.com/tony-0905/labguard



## 当前状态

| 能力 | 状态 |
| --- | --- |
| MQTT 遥测接入（ESP32 v1.1：sensors/actuators/safety） | 已实现并有单测 |
| 状态文本 / 评估 / 联锁（实机阈值） | 已实现并有单测 |
| 命令下发 `set` / `stop` / `get` + ACK + 串行 gate + 超时 | 已实现并有单测 |
| 遥测→联锁→评估→命令闭环 | 已实现，自动下发默认关闭 |
| 设备事件 / 在线状态（stm32/event、stm32/status） | 已实现并写审计/Redis |
| Redis 遥测窗口 / 任务状态 / 分布式锁 | 已实现并实测 |
| RDS 审计 | 代码已实现，默认关闭，需云实例联调 |
| OBS 归档 | 代码已实现，默认关闭；关闭时写本地文件 |
| IoTDA 桥接 | 代码已实现，默认关闭，需设备三元组联调 |
| laya 推理接入 | 代码 + 本地服务脚本已实现，需启动模型服务 |
| laya 训练流水线 | 数据集构建 + 微调脚本已实现，本机无 CUDA 只能冒烟，正式训练走 Kaggle/GPU |
| 华为云部署 | Dockerfile / compose / SWR 脚本已提供 |
| 测试 | 64 个单测，`mvn test` 全绿 |

> 云产品相关模块都通过 `enabled` 开关控制，默认关闭，避免没有云凭据时阻断本地启动。

## 架构

```mermaid
flowchart LR
    DEV[ESP32 / STM32] -->|MQTT labguard/#| MQ[(EMQX / IoTDA)]
    MQ -->|遥测| EDGE[labguard-edge]
    EDGE -->|命令| MQ
    EDGE <-->|状态文本 / typed decision| LAYA[laya 推理服务]
    EDGE -->|遥测窗口 / 任务状态 / 锁| REDIS[(Redis)]
    EDGE -->|审计事件| RDS[(RDS for MySQL)]
    EDGE -->|审计归档| OBS[(OBS)]
    EDGE <-->|属性上报 / 命令| IOTDA[华为云 IoTDA]
```

决策链：

```
遥测 → LabGuardTelemetryMapper → Redis 窗口
     → SafetyInterlock（纯阈值，同步，毫秒级）
     → EnvAssessor（规则 + laya 置信度，不确定性门控）
     → CommandService（绝对目标值、去重、ACK 关联）
     → MQTT labguard/esp32/command
```

## 目录

```
labguard-edge/                 Spring Boot 2.7 / Java 11 边缘进程
  src/main/java/.../command/   命令服务、状态机、ACK
  src/main/java/.../pipeline/  遥测处理流水线
  src/main/java/.../assess/    不确定性门控评估
  src/main/java/.../safety/    安全联锁
  src/main/java/.../audit/     RDS 审计 + OBS/本地归档
  src/main/java/.../iotda/     IoTDA 桥接
  src/main/java/.../laya/      laya 客户端
  src/main/resources/          application.yml / application-cloud.yml
  docs/                        部署、SQL、联调说明
laya-service/                  laya 本地推理服务（Python）
.codeartsdoer/skills/          项目级 Skill（3 个）
.codeartsdoer/rule/            项目级规则
```

## 快速开始（本地）

```powershell
cd labguard-edge

# 构建（本机 Maven 默认仓库不可写，必须指定可写仓库）
mvn -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -DskipTests package

# 凭据只从环境变量注入
$env:LABGUARD_MQTT_USERNAME = "labguard"
$env:LABGUARD_MQTT_PASSWORD = "<password>"

java -jar target\labguard-edge-0.1.0.jar --server.port=8080
```

laya 推理服务（可选）：

```powershell
py -3 laya-service/server.py --mock        # 联调链路
py -3 laya-service/server.py               # 真实模型
```

打开 edge 的 laya 开关：

```powershell
java -jar target\labguard-edge-0.1.0.jar `
  --labguard.laya.enabled=true `
  --labguard.laya.url=http://127.0.0.1:8765/predict
```

## 配置

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `labguard.mqtt.enabled` | true | 是否连接 broker |
| `labguard.mqtt.broker-url` | `tcp://192.168.100.101:1883` | EMQX / broker 地址 |
| `labguard.command.ack-timeout-seconds` | 10 | 命令 ACK 超时 |
| `labguard.command.dedupe-ttl-seconds` | 60 | 自动命令同值去重窗口 |
| `labguard.pipeline.auto-command-enabled` | false | 是否允许决策自动下发命令 |
| `labguard.rds.enabled` | false | 写 RDS 审计 |
| `labguard.obs.enabled` | false | 归档到 OBS，否则写 `data/archive` |
| `labguard.iotda.enabled` | false | IoTDA 设备侧桥接 |
| `labguard.laya.enabled` | false | 调用 laya 推理服务 |

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 存活检查 |
| GET | `/api/telemetry/window?limit=10` | Redis 遥测窗口 |
| POST | `/api/telemetry` | 手动灌入遥测 |
| POST | `/api/assess` | 评估一条遥测 |
| POST | `/api/interlock` | 单条遥测跑联锁 |
| POST | `/api/command` | 下发命令，返回 id 与状态 |
| GET | `/api/command/{id}` | 查询命令与 ACK 状态 |

命令示例：

```json
POST /api/command
{"op":"set","window_pct":70,"fan_pct":60,"light_pct":50,"reason":"manual test"}
```

急停：`{"op":"stop"}`；拉取遥测：`{"op":"get"}`。

## 硬件协议

以 `date/ESP32_BACKEND_HANDOFF.md`（v1.1）为准，代码对照见
[`labguard-edge/docs/PROTOCOL-v1.1.md`](labguard-edge/docs/PROTOCOL-v1.1.md)。

- 命令：`set` 必须带 `window_pct` / `fan_pct` / `light_pct`（0–100），另有 `stop` / `get`
- 遥测：`labguard/stm32/telemetry`，嵌套 `sensors` / `actuators` / `safety`
- 事件：`labguard/stm32/event`；在线：`labguard/esp32/status`、`labguard/stm32/status`
- 单条下行 ≤512 字节，命令禁止 retain，同一时间只发一条 `set`

## 测试

```powershell
cd labguard-edge
mvn -B -ntp "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" test
```

覆盖：状态文本唯一化、评估门控、laya 融合/降级、联锁、命令状态机与超时、去重、
遥测流水线、IoTDA payload/命令解析、本地归档。

## 华为云部署

见 [`labguard-edge/docs/DEPLOY.md`](labguard-edge/docs/DEPLOY.md) 和
[`labguard-edge/docs/ARCHITECTURE.md`](labguard-edge/docs/ARCHITECTURE.md)。

## 比赛要求对照

| 要求 | 落点 |
| --- | --- |
| CodeArts 智能体开发 | `.codeartsdoer/skills` 3 个 Skill + `.codeartsdoer/rule` 规则 + 代码索引 |
| 项目级 Skill 随仓库提交 | `lab-telemetry-feature` / `lab-env-assess` / `lab-safety-interlock` |
| RDS / Redis 快速开通关联 | Redis 已用于窗口/状态/锁；RDS 审计表与写入代码已就绪 |
| 应用部署华为云 | Dockerfile + SWR 推送脚本 + ECS 运行说明 |
| 开源 Gitee/GitHub | 仓库已初始化，推送到远端后公开 |
| 创新性 | laya 不确定性门控 + 可调 operating point + 本地联锁 |
