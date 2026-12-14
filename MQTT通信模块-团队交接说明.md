# LabGuard MQTT 通信模块：进展与团队交接

更新日期：2026-10-12

## 先看结论

我负责的**电脑 ↔ ESP32 MQTT 通信基础链路已经跑通**：电脑能发送带参数的命令，ESP32 能返回处理回执和当前状态；电脑也能把收到的消息实时追加到 TXT，并生成方便程序读取的最新状态文件。2026-10-12 的实测中，发送 `demo set 99` 后，日志依次记录了命令、相同 `id` 的 `applied` 回执和 `level=99` 状态。

这里的 `demo` 是 ESP32 内存里的**模拟模块**。这个结果证明通信链路有效，**不代表风扇、电机、温度或光照传感器已经接入**。STM32F103C8T6 尚未与 ESP32 接线，ESP32 ↔ STM32 的 UART 链路也尚未实测。

## 整体数据路径

```text
队员电脑 / Agent ──局域网 MQTT──┐
                               ↓
本机电脑（Mosquitto broker） ↔ 2.4 GHz 手机热点 ↔ ESP32 ↔ 3.3 V UART ↔ STM32F103C8T6 ↔ 传感器/执行器
                               ↑                  ↑                 ↑
                          已验证 MQTT        网关程序已预留       待接线、待联调
```

在上述实测时，Mosquitto 运行在我的 Windows 电脑上，监听本机 `127.0.0.1:1883` 和热点地址 `10.48.46.71:1883`，需要用户名、密码；热点地址会随网络变化，不能当成永久地址。ESP32 当时已连接 2.4 GHz 热点并连上 broker。再次联调前需确认服务仍在运行、电脑当前 IP 未变化。队员电脑若加入同一局域网，可以直接作为另一个 MQTT 客户端连接 broker；它**不需要直接访问我电脑的 TXT 文件**。

## 我已经完成并验证的工作

| 工作 | 当前结果 | 证据或入口 |
| --- | --- | --- |
| ESP-IDF 网关工程 | ESP32-D0WD-V3，ESP-IDF v6.1；已编译并通过 COM7 烧录 | [`esp32_gateway/`](esp32_gateway/) |
| Wi-Fi / MQTT | ESP32 已获取热点地址并连接电脑的 Mosquitto；broker 采用账号密码认证 | [`MQTT-README.md`](MQTT-README.md)、[`通信联调.md`](通信联调.md) |
| 双向基本通信 | 电脑发 `PING`，ESP32 回 `PONG`；JSON 命令也已实测 | [`esp32_gateway/PROTOCOL.md`](esp32_gateway/PROTOCOL.md) |
| 命令与回执 | 电脑发送 `demo set <0–100>`、`demo get`；ESP32 返回同 `id` 的 ACK | [`pc_mqtt_console.py`](pc_mqtt_console.py) |
| 状态上报 | ESP32 在 `labguard/esp32/state/demo` 上报模拟 `level`，并保留最新值 | [`esp32_gateway/main/gateway_main.c`](esp32_gateway/main/gateway_main.c) |
| 本机记录 | 订阅消息并逐行写入 TXT，同时生成最新状态 JSON | [`05-esp32-subscribe.cmd`](05-esp32-subscribe.cmd)、[`mqtt_record.py`](mqtt_record.py) |
| 给队员的客户端包 | 已打包不含真实账号密码的脚本和协议文档；**另一台电脑尚未实测连接** | [`teammate-kit.zip`](teammate-kit.zip)、[`AGENT-MQTT.md`](AGENT-MQTT.md) |

最近一次 `demo set 99` 的关键记录可以简化成：

```text
电脑 → ESP32   command  id=8e2a25ae7717  module=demo  op=set  value=99
ESP32 → 电脑   ack      id=8e2a25ae7717  status=applied
ESP32 → 电脑   state/demo  data.level=99  source=simulated
```

`id` 用来确认 ACK 属于哪条命令；`applied` 表示固件处理了命令，**不是物理设备已经达到目标的证明**。真实设备接入后，还要依靠新采集的传感器/转速数据判断实际效果。

## 当前协议：队员对接时要保持一致

| MQTT 主题 | 方向 | 用途 |
| --- | --- | --- |
| `labguard/esp32/command` | 电脑/Agent → ESP32 | JSON 控制命令，QoS 1，不保留；也兼容测试用 `PING` |
| `labguard/esp32/ack` | ESP32 → 电脑/Agent | 同一 `id` 的处理结果：`applied`、`accepted` 或 `rejected` |
| `labguard/esp32/state/<模块名>` | ESP32 → 电脑/Agent | 模块最新状态；现在只有模拟的 `state/demo` |
| `labguard/esp32/status` | ESP32 → 电脑/Agent | `online` / `offline` 在线状态 |
| `labguard/esp32/reply` | ESP32 → 电脑/Agent | 旧版 `PING` → `PONG` 测试回复 |
| `labguard/stm32/command` | MQTT → ESP32 → UART | 已预留的短 ASCII 行转发，尚未与 STM32 实测 |
| `labguard/stm32/telemetry` | UART → ESP32 → MQTT | 已预留的按行遥测转发，尚未与 STM32 实测 |

当前 ESP32 JSON 命令示例：

```json
{"v":1,"id":"team-0001","module":"demo","op":"set","value":99}
```

`demo` 的 `set` 只接受 0–100 整数；`get` 只查询并重新上报。给尚未实现的 `fan` 等模块发送命令，目前会收到 `rejected` / `unsupported_module`。不要把未来模块名称和字段当作已经发布的稳定接口；新增字段前请在团队内统一并更新 [`esp32_gateway/PROTOCOL.md`](esp32_gateway/PROTOCOL.md)。QoS 1 可能重复投递，执行器控制应使用“设置目标值”这类可重复执行的命令，并由接收端做好去重或幂等处理。

## 如何在我的电脑上复现

1. 确保电脑和 ESP32 都连上当前 2.4 GHz 热点，Mosquitto 服务运行，ESP32 上电。
2. 双击 [`05-esp32-subscribe.cmd`](05-esp32-subscribe.cmd)，**保持记录窗口运行**。它会把收到的消息追加到 [`data/mqtt-events.txt`](data/mqtt-events.txt)，并更新 [`data/latest-state.json`](data/latest-state.json)。
3. 另开 [`05-esp32-console.cmd`](05-esp32-console.cmd)，输入 `demo set 42`、`demo get` 或 `ping`。
4. 在 TXT 末尾查看 `command` → 同 `id` 的 `ack` → `state/demo`；在最新状态 JSON 中查看 `modules.demo.value.data.level`。

TXT 是“一行一条 JSON 消息”的机器可读日志。`mqtt.topic` 是消息类别；`payload_json` 比带转义符的原始 `mqtt.payload` 更容易读。`retain=true` 通常是刚订阅时 broker 补发的旧状态，不应当作刚执行的命令。记录器只在运行时持续记录，停机期间不保证补齐所有历史消息；如日志出现 `recorder_error`，应检查记录器是否仍在运行。

## 队员们接下来需要做什么

### 负责 STM32 和硬件的队员

1. 将 STM32F103C8T6 的 Keil 工程放到团队可共享的位置，并列清所用传感器、执行器、供电方式和引脚。当前没有实际串口接线。
2. 与我共同完成 3.3 V UART 接线：ESP32 **IO25/TX → STM32 PA10/RX**，ESP32 **IO26/RX ← STM32 PA9/TX**，双方 **GND 共地**。两端设为 **115200、8N1、无硬件流控**；接线前先断电，不要向 GPIO 输入 5 V。具体步骤见 [`通信联调.md`](通信联调.md)。
3. 先实现最小串口收发验证，再定义“设置执行器目标”和“回报传感器实测值”的消息格式；提供正常、越界、断线和重复命令的行为。现有桥接代码只转发短的 ASCII 行，复杂控制协议需双方一起确定后修改。
4. 对风扇、电机、报警等动作在本地做参数校验和必要的安全约束；网络或 Agent 失联时不能只依赖 MQTT 保证安全。

**交付结果**：Keil 工程、接线表、UART 消息样例和实测日志；至少证明一条电脑命令能到 STM32，且一条 STM32 数据能回到 MQTT。

### 负责 Agent / 电脑端应用的队员

1. 如果在另一台电脑开发，先加入与 broker 电脑相同的局域网，解压 [`teammate-kit.zip`](teammate-kit.zip)，按 [`AGENT-MQTT.md`](AGENT-MQTT.md) 配置客户端。账号密码要私下传递，不要放进聊天、代码仓库或分享包；当前 broker 地址若变化，需更新配置。队员电脑连通性**尚待实际验证**，手机热点也可能限制设备间互访。
2. 在自己的电脑上运行包内 `start-record.cmd`。Agent 读取本机的 `data/latest-state.json` 获取最新状态，读取 `data/mqtt-events.txt` 追踪过程；**不要通过改写 TXT 发命令**。发命令应调用包内 `pc_mqtt_console.py`，或按同一协议实现 MQTT 发布。
3. 发命令时生成唯一 `id`，等待同 `id` 的 ACK，并核对后续状态/传感器数据。超时、`rejected`、状态未变化、重复消息和离线都要给出明确处理；仅有 `applied` 不算物理闭环成功。
4. 先用 `demo set/get` 完成端到端联调；接入真实模块后再将 Agent 的动作映射到经过团队确认的命令与状态字段。

**交付结果**：另一台电脑上的连接测试记录、可复现的 `demo` 命令与 ACK/状态结果，以及 Agent 读状态、发命令、等待反馈的代码或使用说明。

### 全体联调时一起确认

- 真实模块命名、单位和数据范围，例如风扇目标转速与实测转速要分开；温度、光照等数据明确采样时间、异常值和离线含义。
- STM32、ESP32、Agent 三方使用同一版协议样例；变更先更新协议文档，再同时修改双方程序。
- 演示时按“下发目标 → 收到 ACK → 读取**新的真实测量值** → 判断是否达标”的顺序展示，不把模拟 `demo` 数字当作真实控制效果。

目前已通过的验收仅覆盖**电脑 ↔ ESP32 的 MQTT 链路与本机文件记录**。下一阶段的验收是另一台电脑直连 broker、ESP32 ↔ STM32 串口收发、真实传感器上报和执行器闭环，均需分别实测后再标记完成。
