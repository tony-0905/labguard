# LabGuard Edge HTTP API

Base URL：`http://<host>:8080`（控制台前端随同一端口访问 `/`）

> 字段单位提示（对齐 ESP32 v1.1 契约）：`lux` 为 `0~100%` 相对亮度百分比，`smokePpm` 为 `0~100%` MQ-2 烟雾浓度百分比（`>=50%` 报警、`<40%` 解除，正常底噪约 `27%`）。缺失浮点值在 JSON 中可能序列化为 `"NaN"`。

## GET /api/health

```json
{"status":"ok","service":"labguard-edge"}
```

## GET /api/dashboard/status

控制台实时态势聚合接口，一次性返回：
- `links`：`mqttConnected`、`esp32Online`、`stm32Online`、`redisHealthy`、`layaEnabled`、`layaActive`、`rdsEnabled`、`rdsHealthy`、`obsEnabled`、`iotdaEnabled`、`autoCommandEnabled`
- `latestTelemetry`、`latestAssessment`、`gateMetrics`（`actLoss` / `escalateLoss` / `layaHit`）、`latestInterlock`、`lastDeviceEvent`
- `targets`（目标区间与烟雾阈值）、`operatingPoint`（`escalateCost` / `costWrongAct` / `confidenceThreshold`）
- `persistenceStats`（遥测/命令/审计已写与丢弃计数）

## POST /api/dashboard/auto-command

运行时切换 Laya 自动闭环控制开关并记入审计：

```json
{"enabled": true}
```

## GET /api/telemetry/window?limit=60

返回 Redis 遥测滑动窗口，最新在前（最大 180 条）。

```json
[
  {"tempC":23.1,"humidityPct":36.9,"lux":37.0,"smokePpm":26.0,"gasPpm":"NaN","windowPct":0.0,"fanPct":0.0,"lightPct":0.0,"safety":"ok","seq":1134,"source":"stm32","timestampMillis":1797150000000}
]
```

## POST /api/telemetry

手动灌入一条遥测，同时触发 `TelemetryReceivedEvent` 评估与落库流水线。

## POST /api/assess

支持可选 `escalateCost` / `costWrongAct` / `confidenceThreshold` 覆盖参数，用于在线门控沙盒演练：

```json
{
  "telemetry": {"tempC":28.5,"humidityPct":52,"lux":38,"smokePpm":27,"gasPpm":0},
  "previous": {"tempC":27.5,"humidityPct":52,"lux":38,"smokePpm":26,"gasPpm":0},
  "escalateCost": 2.0,
  "costWrongAct": 5.0,
  "confidenceThreshold": 0.6
}
```

## POST /api/interlock

```json
{"smokePpm":60,"gasPpm":0,"safety":"ok"}
```

## POST /api/command

```json
{"op":"set","window_pct":70,"fan_pct":60,"light_pct":50,"reason":"manual test"}
```

急停：`{"op":"stop","reason":"smoke alarm"}`；拉取遥测：`{"op":"get"}`。

## GET /api/command/recent?limit=20

返回最近控制指令列表（最新在前），并自动刷新超时 `PUBLISHED -> TIMEOUT` 状态；RDS 关闭时仍由内存环形缓存提供服务。

## GET /api/command/{id}

查询单条命令与 ACK 状态；未知 id 返回 404。

## GET /api/history/telemetry?from=&to=&limit=600

查询 MySQL / RDS `labguard_telemetry` 历史记录（毫秒时间戳，默认近 1 小时，limit ≤ 2000，超限时按桶均匀抽样）。RDS 关闭或不可达时返回 HTTP 503。

## GET /api/history/events?from=&to=&type=&excludeNoop=true&limit=50

查询 `labguard_audit` 审计与硬件事件历史，支持按 `event_type` 筛选及过滤稳态 `NOOP`。

## GET /api/history/commands?from=&to=&limit=50

查询 `labguard_command` 持久化命令历史。

## GET /api/llm/status

查询云端大模型复核模块（DeepSeek / 华为云 ModelArts MaaS）状态、模型名、在途标记、调用统计与最新复核建议（绝不返回 API Key）。

## GET /api/llm/reviews?limit=10

返回最近云端大模型复核建议列表（最新在前）。

## POST /api/llm/review

手动触发一次云端大模型复核（空请求体 `{}` 直接复核当前最新实机遥测与评估；也可传入 `{telemetry, previous}` 复核模拟场景）。

## POST /api/llm/reviews/{id}/adopt

模式 A 一键采纳该条复核建议并经由 `CommandService` 下发真实控制命令（会校验现场 `estop` 锁存安全边界并写审计）。

## POST /api/llm/reviews/{id}/dismiss

忽略该条复核建议并记录审计。
