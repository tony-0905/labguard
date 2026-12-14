# LabGuard 通信协议规范（v1.1，完全兼容 v1.0）

本协议是 LabGuard 系统 **Agent / 服务端 ↔ MQTT Broker（或华为云 IoTDA）↔ ESP32 网关 ↔ STM32F103 控制器** 的唯一通信契约。任何主题或字段变更，必须同步更新 `server/protocol.py`、`firmware/esp32/main/main.c`、`firmware/stm32/portable_core/src/labguard_controller.c` 与本文档。

---

## 一、MQTT 主题清单

| 主题 | 方向 | QoS | Retain | 说明 |
| :--- | :--- | :---: | :---: | :--- |
| `labguard/esp32/command` | Agent/服务端 → ESP32 | 1 | No | 控制目标指令或状态查询（严禁 Retain，防止断线重连误执行） |
| `labguard/esp32/ack` | ESP32 → Agent/服务端 | 1 | No | 对应同一命令 `id` 的接收/执行回执 |
| `labguard/stm32/telemetry` | ESP32 → Agent/服务端 | 1 | No | 传感器实测值、执行器状态与安全标志 |
| `labguard/stm32/event` | ESP32 → Agent/服务端 | 1 | No | 本地安全事件、烟雾报警、重启原因与协议告警 |
| `labguard/esp32/status` | ESP32 → Agent/服务端 | 1 | Yes | ESP32 网关在线状态（`online` / `offline`，配置 LWT 遗嘱） |
| `labguard/stm32/status` | ESP32 → Agent/服务端 | 1 | Yes | STM32 串口链路在线状态（`online` / `offline`） |
| `labguard/esp32/reply` | ESP32 → Agent/服务端 | 0 | No | 兼容心跳 `PING` → `PONG` 回复 |
| `labguard/sim/fault` | Web/测试 → 模拟器 | 1 | No | （仅无硬件演示）动态故障注入指令，实机不订阅 |

> **ID 命名规范**：命令 `id` 必须全局唯一，长度 `1–32` 字节，仅允许 ASCII 字母、数字、`_` 和 `-`。

---

## 二、MQTT JSON 消息格式

### 1. 下发控制命令（`labguard/esp32/command`）

- **设置目标（`op = "set"`，绝对目标值，天然幂等）**：
```json
{
  "v": 1,
  "id": "cmd-20261211-0001",
  "op": "set",
  "window_pct": 70,
  "fan_pct": 60,
  "light_pct": 50
}
```

- **紧急停止所有执行器（`op = "stop"`，高优先级，可抢占挂起指令）**：
```json
{"v": 1, "id": "stop-0001", "op": "stop"}
```

- **主动拉取最新遥测（`op = "get"`，触发 ESP32 解除节流立即上报）**：
```json
{"v": 1, "id": "get-0001", "op": "get"}
```

### 2. 命令回执（`labguard/esp32/ack`）

- **成功应用**：
```json
{
  "v": 1,
  "id": "cmd-20261211-0001",
  "status": "applied",
  "source": "stm32",
  "actuators": {
    "window_pct": 70,
    "fan_pct": 60,
    "light_pct": 50
  }
}
```

- **拒绝或超时**：
```json
{
  "v": 1,
  "id": "cmd-20261211-0001",
  "status": "rejected",
  "error": "safety_stop_active",
  "source": "stm32"
}
```

常见 `error` 错误码：

| `error` | 来源 | 含义 |
| :--- | :--- | :--- |
| `invalid_json` | `esp32` | JSON 解析失败 |
| `invalid_id` | `esp32` / `stm32` | `id` 缺失、超长或含非法字符 |
| `unsupported_operation` | `esp32` / `stm32` | `op` 不是 `set`/`stop`/`get` |
| `missing_or_invalid_targets` | `esp32` | `set` 缺少目标字段或非整数 |
| `target_out_of_range` | `esp32` / `stm32` | 目标值超出 `0–100` 范围 |
| `busy` | `esp32` | 上一条普通 `set` 尚未收到 ACK（`stop` 不受此限制） |
| `stm32_offline` | `esp32` | 串口链路判定 STM32 离线，快速失败 |
| `uart_tx_failed` | `esp32` | UART 写入失败 |
| `command_timeout` | `esp32` | 等待 STM32 回执超过 `CONFIG_LABGUARD_COMMAND_TIMEOUT_MS`（默认 5s） |
| `safety_stop_active` | `stm32` | 实体急停（PB1）已锁存，拒绝执行器控制 |

### 3. 遥测数据（`labguard/stm32/telemetry`）

```json
{
  "v": 1,
  "seq": 103,
  "sensors": {
    "temp_c": 21.4,
    "humidity_pct": 41.2,
    "light_lux": 36,
    "smoke_pct": 27
  },
  "actuators": {
    "window_pct": 0,
    "fan_pct": 0,
    "light_pct": 0
  },
  "safety": "ok",
  "source": "stm32"
}
```

**字段量程与实机标定对齐说明**：
- `sensors.temp_c`：AHT20 实测温度（℃），实验室冬季常态基线约 `21.0℃`。
- `sensors.humidity_pct`：AHT20 实测相对湿度（%），常态基线约 `41.0%`。
- `sensors.light_lux`：保留字段名兼容原协议；当前实机接入 `PA4` 模拟光敏（LDR），量程 **`0–100`（相对亮度百分比）**，关灯自然环境光约 `35%`。
- `sensors.smoke_pct`：接入 `PA3` MQ-2 模拟量，量程 **`0–100`（百分比）**，正常空气底噪约 `27%`；固件滞回报警阈值 **`>= 50%` 触发、`< 40%` 解除**。
- `safety`：`"ok"` 或 `"estop"`（本地物理急停锁存）。

**智能事件驱动节流机制（v1.1 优化）**：
- STM32 固定 `1 Hz` 经 UART 上报 `TEL`，并在执行 `CMD`/`STOP` 后立即追加一帧新 `TEL`。
- ESP32 正常周期按 `CONFIG_LABGUARD_TELEMETRY_INTERVAL_MS`（默认 `5000 ms`）向 MQTT 节流上报；但在以下**高优先级触发条件**下立即突破节流上报：
  1. MQTT 刚建立连接；
  2. 收到 Agent 的 `op="get"`；
  3. STM32 刚返回 `ACK`（确保 Agent 毫秒级收到动作后的新遥测，无需苦等 5 秒）；
  4. `safety` 状态切换（`ok` ↔ `estop`）；
  5. `smoke_pct >= 50`（烟雾高危状态即时上云）；
  6. 执行器百分比发生变化（例如现场按下 STM32 `PB14` 舵机步进键）。

### 4. 安全与系统事件（`labguard/stm32/event`）

```json
{
  "v": 1,
  "code": "smoke_alarm",
  "message": "detected",
  "ts_ms": 182405,
  "source": "stm32"
}
```

标准 `EVT` 编码：
- `boot`：`labguard_stm32_ready` / `labguard_stm32_iwdg_reset`（看门狗复位溯源）
- `smoke_alarm`：`detected` / `cleared`
- `safety_stop`：`local_emergency_input`
- `safety_stop_cleared`：`operator_reset`
- `safety_stop_clear_blocked`：`emergency_input_still_active`（PB1 仍被按住时拒绝误清除锁存）
- `local_override`：`step_button_window`（现场按 PB14 手动步进窗户）
- `protocol_error`：`unsupported_command` / `line_too_long` / `message_too_long`

---

## 三、ESP32 ↔ STM32 串口行协议（115200 8N1）

采用纯 ASCII 行协议（`\r\n` 结尾），免去 MCU 端 JSON 解析开销并防止内存碎片。

### ESP32 → STM32
```text
CMD <id> <window_pct> <fan_pct> <light_pct>
STOP <id>
GET
PING
```

### STM32 → ESP32
```text
ACK <id> APPLIED <window_pct> <fan_pct> <light_pct>
ACK <id> REJECT <reason>
TEL <seq> <temp_tenths> <humidity_tenths> <light_val> <smoke_pct> <window_pct> <fan_pct> <light_pct> <safety>
EVT <code> <message_without_spaces>
PONG
```

**单向心跳约束**：仅由 ESP32 每 3 秒发送 `PING`，STM32 被动回复 `PONG`（STM32 不主动发 `PING`），彻底避免双端心跳回环风暴。温湿度在 UART 上采用 `0.1` 单位整数（如 `214` 表示 `21.4℃`）。

---

## 四、核心安全与闭环契约

1. **ACK ≠ 物理目标达成**：`ACK applied` 仅表示 STM32 已校验参数并更新 PWM/舵机输出，Agent 必须读取命令之后递增 `seq` 的新遥测来判断环境趋势是否收敛。
2. **精确幂等去重**：STM32 环形缓存最近 8 条命令的 `(id, window_pct, fan_pct, light_pct)`，QoS 1 重复投递时直接重发该 `id` 对应的历史结果，不重复驱动外设。
3. **离线安全独立性**：网络或 ESP32 断联时，STM32 仍独立维持 `PB1` 物理急停、`PA3` MQ-2 烟雾滞回报警 + `PB15` 蜂鸣器以及独立看门狗（IWDG）保护。
4. **不缓存离线控制命令**：MQTT 命令严禁设 `retain=true`，ESP32 断线期间不缓存滞后指令，防止复网后突然动作。
