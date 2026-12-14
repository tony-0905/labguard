# LabGuard ESP32 v1.1 协议摘要（代码对照版）

完整契约以 `date/ESP32_BACKEND_HANDOFF.md` 为准。本文只列 `labguard-edge` 实现时
必须遵守的字段与语义，避免代码和固件再次漂移。

## 主题

| 主题 | 方向 | QoS | Retain | 内容 |
| --- | --- | --- | --- | --- |
| `labguard/esp32/command` | 后端→ESP32 | 1 | **禁止** | `set` / `stop` / `get` / 纯文本 `PING` |
| `labguard/esp32/ack` | ESP32→后端 | 1 | 否 | 同 `id` 的 `applied` / `rejected` |
| `labguard/stm32/telemetry` | ESP32→后端 | 1 | 否 | `sensors` + `actuators` + `safety` |
| `labguard/stm32/event` | ESP32→后端 | 1 | 否 | 烟雾/急停/复位/看门狗等事件 |
| `labguard/esp32/status` | ESP32→后端 | 1 | 是 | `online` / `offline`（LWT） |
| `labguard/stm32/status` | ESP32→后端 | 1 | 是 | 串口链路在线状态 |
| `labguard/esp32/reply` | ESP32→后端 | 0 | 否 | `PONG`（兼容 `PING`） |

## 命令

```json
{"v":1,"id":"cmd-20261211-0001","op":"set","window_pct":70,"fan_pct":60,"light_pct":50}
{"v":1,"id":"stop-20261211-0001","op":"stop"}
{"v":1,"id":"get-20261211-0001","op":"get"}
```

- `set` 必须三路齐全，0~100 整数，绝对目标值。
- `stop` 抢占，任何时刻可插入。
- `get` **不返回 ACK**，只触发一条新遥测。
- 同一时间只允许一条 `set` 等待 ACK；ACK 或 6 秒超时后才能发下一条。
- `id` 正则 `^[A-Za-z0-9_-]{1,32}$`。
- 单条下行 payload ≤ 512 字节。

## 遥测

```json
{"v":1,"seq":109,
 "sensors":{"temp_c":21.8,"humidity_pct":41.2,"light_lux":31,"smoke_pct":27},
 "actuators":{"window_pct":0,"fan_pct":0,"light_pct":0},
 "safety":"ok","source":"stm32"}
```

- `light_lux` 是 0~100 百分比，不是勒克斯。
- `smoke_pct` 是 0~100 百分比，`>=50` 报警、`<40` 解除，正常底噪约 27。
- `seq` 递增，STM32 重启会归零。
- `safety=estop` 表示物理急停已锁存。

## ACK

```json
{"v":1,"id":"cmd-...","status":"applied","source":"stm32",
 "actuators":{"window_pct":70,"fan_pct":60,"light_pct":50}}
{"v":1,"id":"cmd-...","status":"rejected","error":"safety_stop_active","source":"stm32"}
```

`applied` 只代表执行器输出已更新，不代表环境达标；必须看后续 `seq` 更大的遥测。

## 事件

```json
{"v":1,"code":"smoke_alarm","message":"detected","ts_ms":182405,"source":"stm32"}
```

`ts_ms` 是设备开机计时，不是 Unix 时间。一级告警：`smoke_alarm`、`safety_stop`；
恢复事件：`smoke_alarm/cleared`、`safety_stop_cleared`。

## 后端六条铁律

1. 命令禁止 retain。
2. `set` 串行下发，唯一 ID，等 ACK 或 6 秒超时。
3. `set` 三路参数齐全。
4. 不把 ACK `applied` 当任务完成，核对后续遥测。
5. `light_lux` / `smoke_pct` 都是百分比。
6. 兼容 `seq` 归零与 `ts_ms` 开机计时。
