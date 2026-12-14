# 给队友 Agent 的 MQTT 接口

队友在另一台电脑上，且能连接同一个手机热点/局域网。两台电脑通过 **同一个 MQTT broker** 交换消息：ESP32 和队友电脑都连接本机电脑上的 Mosquitto。TXT 只保存在各自电脑上；队友不需要读取本机电脑的文件。

## 队友电脑准备

把 `teammate-kit.zip` 解压到队友电脑。安装 Python 3 和 Mosquitto 客户端（需要 `mosquitto_sub.exe`、`mosquitto_pub.exe`；程序在 PATH、`C:\Program Files\Mosquitto` 或 `G:\Mosquitto` 均可）。

连接到与 ESP32、broker 电脑相同的手机热点/局域网。当前 broker 地址是 `10.48.46.110:1883`；若热点分配的新 IP 变化，修改队友包里的 `peer-config.cmd`。如果热点阻止设备之间互访，即使同一个热点也连不上，应先检查手机热点的客户端隔离设置。

在队友包的 `broker` 目录中新建 `credentials.txt`，填写两行：

```text
username=实际用户名
password=实际密码
```

用户名和密码由 broker 电脑的所有者通过私下方式交给队友，**不要写进聊天、zip 或仓库**。示例文件 `credentials.example.txt` 只是占位符。

## 实时读取与发送

队友双击 `start-record.cmd`，保持窗口运行。队友电脑会实时接收 `labguard/esp32/#`、`labguard/stm32/#`，并写入自己电脑的：

- `data/latest-state.json`：最新在线状态、每个模块的最新状态、最近的命令和 ACK，供 agent 快速读取。
- `data/mqtt-events.txt`：按到达顺序追加的交互日志，每行一个 JSON 对象，供 agent 追踪过程。

`kind="mqtt"` 的日志行有 `received_at`（UTC）、`mqtt.topic`、`mqtt.payload`、`mqtt.qos`、`mqtt.retain`，JSON payload 还会解析成 `payload_json`。`retain=true` 表示 broker 在订阅时补发了上次保留的状态；它不一定是刚发生的动作。记录器停止期间不保证补齐所有历史消息。

人可以双击 `start-console.cmd`，输入 `demo set 42` 或 `demo get`。Agent 可在队友包目录里运行：

```powershell
py -3 pc_mqtt_console.py --host 10.48.46.110 --credentials-file broker/credentials.txt demo set 42
py -3 pc_mqtt_console.py --host 10.48.46.110 --credentials-file broker/credentials.txt demo get
```

Agent **不要编辑日志文件来发命令**；应调用发送脚本。脚本会生成唯一 `id`，向 `labguard/esp32/command` 发布命令。Agent 随后在日志里找同一 `id` 的 `labguard/esp32/ack`，再查看 `state/demo`。`applied` 表示固件处理了命令，状态里的 `level` 是当前演示值。真实外设接入后，还需要检查传感器上报值来确认物理效果。

当前 `demo` 只是虚拟模块。风扇、光照、温度等还没有接入；向未知模块发命令会得到 `unsupported_module`。协议细节见 `PROTOCOL.md`。

## 当前验证范围

已在 broker 电脑上经热点 IP `10.48.46.110:1883` 验证订阅与 `demo get` 发送。队友的电脑尚未实际连接测试；届时需要在那台电脑确认能看到 `online` 和 `state/demo`，再发一次 `demo get` 检查同 ID 的 ACK。若队友电脑收不到消息，先检查它能否连接 `10.48.46.110:1883`，以及热点是否允许设备互访。
