# LabGuard v2.0 — ESP32 网关与后端通信交接文档（接口契约 v1.1）

> **适用对象**：后端开发（Java / Python / Node.js）、AI Agent 开发、前端开发、联调测试同学  
> **固件对齐版本**：`firmware/esp32/main/main.c`（LabGuard GW v2.0） + `firmware/stm32/portable_core/src/labguard_controller.c`  
> **更新日期**：2026-12-11  
> **变更铁律**：本文档为 ESP32 与后端的**唯一接口契约**。任何主题名、字段名、取值范围或错误码变更，必须先同步本文档，再同步修改 ESP32 固件与后端代码。

---

## 一、总体通信链路与职责边界

```text
后端服务 / AI Agent / Web 控制台
        │  MQTT 3.1.1（UTF-8 JSON / 纯文本，TCP 1883 或 TLS 8883）
        ▼
MQTT Broker（开发期 Mosquitto / EMQX / local_broker.py；上云可迁华为云 IoTDA）
        │  2.4 GHz Wi-Fi（仅支持 2.4G，不支持 5G）
        ▼
ESP32 网关（透明协议桥 + 节流 + 离线检测 + 命令超时）
        │  3.3V UART ASCII 115200 8N1（后端无需关心串口细节）
        ▼
STM32F103C8T6（传感器采样 + 执行器 PWM + 本地毫秒级急停/烟雾联锁）
```

### 职责划分
- **ESP32 负责**：Wi-Fi/MQTT 保活重连、将后端 JSON 指令转成 STM32 串口指令、返回同 `id` 的 ACK、上报遥测与事件、维护网关及 STM32 在线状态。
- **后端负责**：订阅全部上行主题、持久化遥测与事件、生成唯一命令 `id` 下发控制、等待同 `id` ACK 并**读取后续更大 `seq` 的新遥测**验证物理效果、处理离线/超时/急停拦截。

---

## 二、MQTT 连接与鉴权约定

| 参数 | 约定值 / 说明 |
| :--- | :--- |
| 协议版本 | **MQTT 3.1.1** |
| 传输地址 | 开发期：`mqtt://<Broker电脑局域网IP>:1883`（注意热点 DHCP IP 可能变化）；正式部署：`mqtts://<域名或公网IP>:8883` |
| 字符编码 | 统一 **UTF-8** |
| KeepAlive | ESP32 固定 `30s`；建议后端客户端设为 `30s ~ 60s` |
| Clean Session | `true`（不堆积离线陈旧控制指令） |
| ESP32 Client ID | 默认 `esp32-lab-01`（多台设备部署时按房间编号，如 `esp32-lab-02`） |
| 遗嘱消息 (LWT) | ESP32 已配置：Topic=`labguard/esp32/status`，Payload=`offline`，QoS=`1`，Retain=`true` |
| 账号鉴权 | 用户名/密码通过私下渠道同步，写入本地 `credentials.env` / `sdkconfig.local`，**严禁提交到 Git 或聊天群公开** |
| 防火墙与热点 | 运行 Broker 的电脑需放行 **TCP 1883 入站**；手机热点需关闭“AP/客户端隔离”，确保后端电脑与 ESP32 可互通 |

---

## 三、MQTT 主题全表（共 7 个主题）

| # | Topic 主题 | 方向 | QoS | Retain | Payload 格式 | 用途说明 |
| :-: | :--- | :--- | :-: | :-: | :--- | :--- |
| 1 | `labguard/esp32/command` | 后端 → ESP32 | **1** | **禁止 (`false`)** | JSON（或纯文本 `PING`） | 下发控制目标、紧急停止、主动拉取遥测 |
| 2 | `labguard/esp32/ack` | ESP32 → 后端 | **1** | `false` | JSON | 对应同一命令 `id` 的执行/拒绝回执 |
| 3 | `labguard/stm32/telemetry` | ESP32 → 后端 | **1** | `false` | JSON | 传感器实测值 + 执行器开度 + 安全状态 |
| 4 | `labguard/stm32/event` | ESP32 → 后端 | **1** | `false` | JSON | 安全联锁告警、急停、复位、本地按键与异常事件 |
| 5 | `labguard/esp32/status` | ESP32 → 后端 | **1** | **是 (`true`)** | 纯文本 `online`/`offline` | ESP32 网关在线状态（支持 LWT 自动离线） |
| 6 | `labguard/stm32/status` | ESP32 → 后端 | **1** | **是 (`true`)** | 纯文本 `online`/`offline` | STM32 串口链路在线状态（15s 无合法帧判离线） |
| 7 | `labguard/esp32/reply` | ESP32 → 后端 | 0 | `false` | 纯文本 `PONG` | 兼容纯文本 `PING` 的链路测试回复 |

> **后端建议一次性订阅通配符**：`labguard/esp32/#` 和 `labguard/stm32/#`（或精确订阅上表 #2~#7，均用 QoS 1）。  
> **单条下行报文上限**：ESP32 命令接收缓冲区为 `2048` 字节（支持 TCP 分片重组），后端单条命令应控制在 `512` 字节以内。

---

## 四、消息格式与字段含义详解

### 4.1 后端 → ESP32：下发控制指令（`labguard/esp32/command`）

> ⚠️ **严禁设 `retain=true`**！否则 ESP32 每次断线重连都会重新执行历史旧指令，引发物理安全事故。

#### (1) 设置三路执行器绝对目标（`op = "set"`）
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

| 字段 | 类型 | 必填 | 取值范围 / 规则 | 含义 |
| :--- | :---: | :---: | :--- | :--- |
| `v` | int | 推荐 | 固定 `1` | 协议版本号 |
| `id` | string | **必填** | 长度 `1~32`，正则 `^[A-Za-z0-9_-]{1,32}$` | 全局唯一命令 ID（**禁止空格、中文和特殊符号**） |
| `op` | string | **必填** | `"set"` | 操作类型：设置执行器绝对目标 |
| `window_pct` | int | **必填** | `0 ~ 100` 整数 | 窗户舵机目标开度（`0`=关窗，`100`=全开 180°） |
| `fan_pct` | int | **必填** | `0 ~ 100` 整数 | TB6612 风扇 PWM 占空比（`0`=停转，`100`=全速） |
| `light_pct` | int | **必填** | `0 ~ 100` 整数 | LED 照明 PWM 占空比（`0`=关灯，`100`=最亮） |

> **重要约定**：`set` 指令**必须同时携带全部 3 个执行器字段**，且均为**绝对百分比目标**（禁止“风速+10%”之类的相对增量，保证 QoS 1 重复投递天然幂等）。如果后端只想单独调整灯光，请从最新遥测读出当前 `window_pct` 和 `fan_pct` 原样带入。

#### (2) 紧急停止所有执行器（`op = "stop"`，最高优先级）
```json
{"v":1,"id":"stop-20261211-0001","op":"stop"}
```
- 效果：将窗户、风扇、灯光全部归零（`0, 0, 0`）。
- **抢占特性**：即使 ESP32 当前正有一条普通 `set` 等待 ACK，`stop` 也会**强制抢占**并立即下发 STM32，永远不会被 `busy` 拒绝。

#### (3) 主动拉取最新遥测（`op = "get"`）
```json
{"v":1,"id":"get-20261211-0001","op":"get"}
```
- 效果：解除 ESP32 的 5 秒节流，立即向 STM32 请求一帧最新数据并通过 `labguard/stm32/telemetry` 上报。
- ⚠️ **注意**：`op = "get"` **不会**向 `labguard/esp32/ack` 返回 ACK，后端应直接等待 `labguard/stm32/telemetry` 的新消息。

#### (4) 兼容心跳测试（纯文本）
- 发布纯文本 `PING` 到 `labguard/esp32/command`，ESP32 会在 `labguard/esp32/reply` 回复纯文本 `PONG`。

---

### 4.2 ESP32 → 后端：命令执行回执（`labguard/esp32/ack`）

#### (1) 成功应用（`status = "applied"`）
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
- **精确幂等**：STM32 环形缓存最近 8 条已执行命令的 `(id, window, fan, light)`。如果 MQTT QoS 1 重复投递相同 `id`，STM32 不会重复动作，而是直接重发该 `id` 当时应用的 `applied` 回执。
- ⚠️ **语义铁律**：`status = "applied"` **只代表 STM32 已经接受并更新了 PWM/舵机输出，不代表实验室温湿度已经降到目标值**！后端/Agent 必须继续观察后续更大 `seq` 的遥测判断物理闭环效果。

#### (2) 拒绝或超时（`status = "rejected"`）
```json
{
  "v": 1,
  "id": "cmd-20261211-0001",
  "status": "rejected",
  "error": "safety_stop_active",
  "source": "stm32"
}
```

#### (3) 完整错误码字典（后端请按 `error` 做分支处理）

| `error` | `source` | 产生原因 | 后端推荐处理策略 |
| :--- | :---: | :--- | :--- |
| `invalid_json` | `esp32` | 下行 payload 不是合法 JSON | 检查后端序列化代码，记录错误日志 |
| `invalid_id` | `esp32` / `stm32` | `id` 为空、超 32 字节或含非法字符 | 修正 ID 生成规则（仅用 `A-Za-z0-9_-`） |
| `unsupported_operation` | `esp32` | `op` 不是 `set` / `stop` / `get` | 检查命令构造 |
| `missing_or_invalid_targets` | `esp32` | `set` 缺少三路目标之一或非数字 | 补齐三路整型目标 |
| `invalid_parameters` | `stm32` | 串口帧参数缺失或格式非法 | 排查协议一致性 |
| `target_out_of_range` | `esp32` / `stm32` | 目标值 `< 0` 或 `> 100` | 后端下发前做 `[0, 100]` 截断校验 |
| `busy` | `esp32` | 上一条普通 `set` 仍在等待 STM32 ACK | 退避 `300~500ms` 后换新 `id` 重试（建议后端串行发令） |
| `stm32_offline` | `esp32` | ESP32 判定 STM32 串口离线，快速失败 | 前端提示“控制板离线”，禁止盲目重试 |
| `uart_tx_failed` | `esp32` | ESP32 写入 UART 失败 | 告警硬件串口故障 |
| `command_timeout` | `esp32` | 下发后 5 秒内未收到 STM32 回执 | 标记任务超时，发 `op="get"` 核对当前状态 |
| `safety_stop_active` | `stm32` | 现场物理急停按钮（`PB1`）已锁存 | **严禁自动重试**！前端高亮“硬件急停已锁存，需现场排查后按 PB11 复位” |
| `invalid_ack_payload` / `unknown_ack_status` | `esp32` | 串口 ACK 帧被干扰损坏 | 发 `op="get"` 核对执行器真实状态 |

---

### 4.3 ESP32 → 后端：传感器与执行器遥测（`labguard/stm32/telemetry`）

```json
{
  "v": 1,
  "seq": 109,
  "sensors": {
    "temp_c": 21.8,
    "humidity_pct": 41.2,
    "light_lux": 31,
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

#### 字段精确含义与实机量程（⚠️ 后端/算法必读，防止误报！）

| 字段路径 | 类型 | 单位 / 量程 | 实机传感器与常态基线 | 关键注意事项 |
| :--- | :---: | :--- | :--- | :--- |
| `v` | int | `1` | 协议版本 | — |
| `seq` | int | `1 ~ 2^32-1` | 每次 STM32 上电从 1 递增 | **用于区分新旧遥测**；若发现 `seq < last_seq`，说明 STM32 发生过重启，后端需重置缓存基线 |
| `sensors.temp_c` | float | `℃`（1 位小数） | AHT20，实验室常态约 **`21.0℃`**（正常 `19.5~23.0℃`） | 若 AHT20 未接/脱落，可能报 `0.0`（可结合 `humidity_pct == 0.0` 判传感器离线） |
| `sensors.humidity_pct` | float | `%RH`（1 位小数） | AHT20，实验室常态约 **`41.0%`**（正常 `36~47%`） | — |
| `sensors.light_lux` | int | **`0 ~ 100`（%）** | **PA4 模拟光敏（LDR）**，自然光约 **`35%`** | ⚠️ **字段名沿用 `light_lux` 兼容协议，但实际值不是勒克斯，而是 `0~100` 相对亮度百分比**！开 100% LED 约增加 `35~40%` |
| `sensors.smoke_pct` | int | **`0 ~ 100`（%）** | **PA3 MQ-2 模拟量**，正常空气底噪约 **`27%`**（`22~33%`） | ⚠️ **绝对不要把 `smoke_pct > 20` 当报警！** STM32 固件硬报警阈值是 **`>= 50%` 触发、`< 40%` 解除** |
| `actuators.window_pct` | int | `0 ~ 100`（%） | PA0 舵机当前目标开度 | 实机按 `PB14` 本地步进键也会改变此值 |
| `actuators.fan_pct` | int | `0 ~ 100`（%） | PA6 TB6612 风扇当前目标 | — |
| `actuators.light_pct` | int | `0 ~ 100`（%） | PA7 LED 当前目标 | — |
| `safety` | string | `"ok"` / `"estop"` | STM32 本地安全锁存态 | 为 `"estop"` 时前端应锁死控制按钮并醒目告警 |
| `source` | string | `"stm32"` / `"simulator"` | 数据来源标识 | 用于区分真机与开发模拟器，演示/入库可据此标识 |

#### 上报频率与事件驱动节流机制
- **常态频率**：STM32 每 `1s` 发给 ESP32，ESP32 默认按 **每 `5s` 节流上报一次 MQTT**（减轻数据库与网络压力）。
- **突破节流立即上报（毫秒级）**：发生以下任意情况时，ESP32 立即放行上报，无需等 5 秒：
  1. ESP32 刚连上 MQTT；
  2. 收到后端 `op = "get"`；
  3. 刚收到 STM32 的命令 `ACK`（便于后端秒级复测）；
  4. `safety` 状态变化（`ok` ↔ `estop`）；
  5. `smoke_pct >= 50`（烟雾高危状态即时上云）；
  6. 任意执行器百分比变化（含现场手动按 `PB14` 按钮）；
  7. 刚收到任意 `EVT` 安全事件。

---

### 4.4 ESP32 → 后端：安全与系统事件（`labguard/stm32/event`）

```json
{
  "v": 1,
  "code": "smoke_alarm",
  "message": "detected",
  "ts_ms": 182405,
  "source": "stm32"
}
```

> ⚠️ **时间戳说明**：`ts_ms` 是 ESP32 **自开机以来的毫秒运行时间**（非 Unix 时间戳），后端入库与前端展示时请统一使用**后端收到消息时的服务器 UTC/本地时间戳**。

#### 完整事件编码表

| `code` | `message` | 含义 | 后端推荐响应 |
| :--- | :--- | :--- | :--- |
| `boot` | `labguard_stm32_ready` | STM32 正常上电启动就绪 | 记录设备启动日志，重置 `seq` 跟踪 |
| `boot` | `labguard_stm32_iwdg_reset` | STM32 触发硬件独立看门狗（IWDG）异常复位 | 记录**高优运维告警**（可能遭遇干扰或卡死） |
| `smoke_alarm` | `detected` | MQ-2 烟雾浓度 `>= 50%`，蜂鸣器已本地鸣叫 | **一级告警**：通知管理员、写入审计表、可联动排风 |
| `smoke_alarm` | `cleared` | MQ-2 烟雾浓度回落至 `< 40%`，报警解除 | 解除前端告警横幅并记录恢复时间 |
| `safety_stop` | `local_emergency_input` | 现场按下物理急停（`PB1`），执行器已强制归零锁存 | **一级告警**：锁定远程控制并通知管理员 |
| `safety_stop_cleared` | `operator_reset` | 现场确认安全后按下复位键（`PB11`），急停解除 | 恢复远程控制权限并记录审计 |
| `safety_stop_clear_blocked` | `emergency_input_still_active` | `PB1` 急停仍处于按下状态时尝试按 `PB11` 解锁被拒 | 记录提示日志 |
| `local_override` | `step_button_window` | 现场人员按下 `PB14` 手动步进开窗（+25%） | 记录人工干预日志，同步刷新前端执行器状态 |
| `protocol_error` | `unsupported_command` / `line_too_long` / `message_too_long` | 串口层协议异常 | 记录告警日志，排查线路干扰 |

---

### 4.5 ESP32 → 后端：在线状态（`labguard/esp32/status` & `labguard/stm32/status`）

- **Payload**：纯文本字符串（**不是 JSON**）：`"online"` 或 `"offline"`。
- **Retain = `true`**：后端刚订阅时，Broker 会立刻补发一次最后保留的状态。
- **离线判定时延**：
  - `labguard/esp32/status`：ESP32 异常断电/断网后，Broker 在约 `1.5 × KeepAlive`（约 `30~45s`）自动代发 LWT `"offline"`。
  - `labguard/stm32/status`：ESP32 连续 **`15s`** 未收到 STM32 任何合法串口帧时，主动发布 `"offline"`；恢复收到合法帧后立即发布 `"online"`。

---

## 五、标准交互时序约定

### 5.1 正常闭环控制流程（后端必须遵守）

```mermaid
sequenceDiagram
    participant B as 后端 / Agent
    participant M as MQTT Broker
    participant E as ESP32 网关
    participant S as STM32 主控

    B->>M: PUBLISH labguard/esp32/command {"v":1,"id":"get-1","op":"get"}
    M->>E: 转发 get
    E->>S: UART: GET
    S-->>E: UART: TEL 100 285 650 35 27 0 0 0 ok
    E-->>M: PUBLISH labguard/stm32/telemetry (seq=100, temp=28.5C)
    M-->>B: 收到初始状态 (before_seq=100)

    Note over B: 校验 safety=="ok"，规划目标 W=70, F=60, L=0，生成唯一 id="cmd-1001"
    B->>M: PUBLISH labguard/esp32/command {"v":1,"id":"cmd-1001","op":"set","window_pct":70,"fan_pct":60,"light_pct":0}
    M->>E: 转发 set
    E->>S: UART: CMD cmd-1001 70 60 0
    S-->>E: UART: ACK cmd-1001 APPLIED 70 60 0
    S-->>E: UART: TEL 101 285 650 35 27 70 60 0 ok
    E-->>M: PUBLISH labguard/esp32/ack (id="cmd-1001", status="applied")
    E-->>M: PUBLISH labguard/stm32/telemetry (seq=101, 立即突破节流上报)
    M-->>B: 收到 ACK(applied) + 新遥测(seq=101)

    Note over B: 等待物理环境响应数秒，发 op="get" 或等后续 seq>101 遥测，确认温度真实下降
```

### 5.2 后端开发“六条铁律”（避坑清单）
1. **命令禁止 Retain**：发往 `labguard/esp32/command` 的消息必须 `retain=false`。
2. **串行下发 + 唯一 ID**：同一时间只下发一条 `set` 命令，收到对应 `id` 的 ACK（或超过 6 秒超时）后再发下一条；只有 `op="stop"` 允许随时并发插队。
3. **三路参数齐全**：`op="set"` 必须带齐 `window_pct`、`fan_pct`、`light_pct`（0–100 整数）。
4. **不要把 `ACK applied` 当成任务完成**：务必核对后续 `seq > before_seq` 的传感器数值变化。
5. **正确理解 `light_lux` 和 `smoke_pct`**：光照是 `0–100%`（不是 lux），烟雾正常底噪约 `27%`、`>=50%` 才报警。
6. **兼容 `seq` 归零与 `ts_ms` 开机计时**：STM32 重启后 `seq` 从 1 重新计数；事件时间以服务器接收时间为准。

---

## 六、后端联调与验收方法

### 6.1 无硬件先期联调（后端可在自己电脑独立跑通）
本仓库已内置与实机协议 **100% 同构** 的本地 Broker 与模拟器（纯 Python 标准库，无需装依赖）：
```powershell
# 终端 1：启动本地 MQTT Broker
cd server
python local_broker.py --host 0.0.0.0 --port 1883

# 终端 2：启动硬件对齐模拟器（--profile hot_lab 可模拟 31℃ 高温场景）
cd server
python simulator.py --host 127.0.0.1 --port 1883 --profile hot_lab
```
然后后端直接连接 `127.0.0.1:1883` 即可按本文档全部主题与消息格式完成开发与联调。

### 6.2 真机对接验收清单（硬件与后端共同签收）
- [ ] 后端连上同一局域网 Broker 后，立即收到保留消息 `labguard/esp32/status = online` 与 `labguard/stm32/status = online`；
- [ ] 后端不发指令时，每 5 秒稳定收到 1 条 `labguard/stm32/telemetry`，且 `seq` 严格递增；
- [ ] 发送 `op="get"` 后，1 秒内突破节流收到最新遥测；
- [ ] 发送 `op="set"`（如 `window=50, fan=30, light=50`），1 秒内收到同 `id` 的 `status="applied"` ACK，且紧随其后的新 `seq` 遥测 `actuators` 与目标一致、物理外设真实动作；
- [ ] 重复发送同一 `id` 的 `set` 命令，返回相同 `applied` 回执且不异常报错；
- [ ] 发送越界参数（如 `fan_pct=150`），收到 `status="rejected", error="target_out_of_range"`；
- [ ] 发送 `op="stop"`，三路执行器立即归零并返回 `applied`；
- [ ] 现场按下 `PB1` 急停，后端收到 `EVT safety_stop` 且遥测 `safety="estop"`；此时后端再发 `set` 收到 `error="safety_stop_active"`；
- [ ] 现场释放 `PB1` 并按 `PB11` 复位，后端收到 `EVT safety_stop_cleared` 且恢复可控；
- [ ] 拔掉 ESP32 电源，约 30~45 秒内后端收到 `labguard/esp32/status = offline`。
