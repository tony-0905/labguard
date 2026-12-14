# 电脑与 ESP32 的 MQTT 通信协议（v1）

电脑和 ESP32 都连接到电脑上的 Mosquitto。电脑把命令发布到 `labguard/esp32/command`；ESP32 在 `labguard/esp32/ack` 回答处理结果，并在 `labguard/esp32/state/<模块名>` 发布该模块的最新状态。

## 命令

命令采用 UTF-8 JSON，MQTT QoS 1，**不设为 retained**。`id` 用于把 ACK 与命令对应起来，允许 1–32 个 ASCII 字母、数字、`_`、`-`。首版固件限制整条命令为 256 字节。控制操作应使用绝对目标值，例如“设置目标转速 1200 rpm”，避免重复投递时把“增加 100 rpm”执行两次。

```json
{"v":1,"id":"pc-0001","module":"demo","op":"set","value":42}
```

目前唯一真正可执行的目标是**虚拟 `demo` 模块**：`set` 接受 0–100 的整数，`get` 请求重发当前状态。尚未接入的模块（如 `fan`）会收到 `unsupported_module`，不会假装已控制硬件。

## ACK 与状态

ESP32 在 `labguard/esp32/ack` 回复同一个 `id`。`status` 可为 `applied`、`accepted` 或 `rejected`；拒绝时附带 `error`。ACK 表示固件已经解析并处理命令，**不能代替传感器对真实设备效果的测量**。

```json
{"v":1,"id":"pc-0001","module":"demo","status":"applied"}
```

ESP32 在 `labguard/esp32/state/demo` 发布保留的最新状态。`seq` 是本次启动后的上报序号，`"source":"simulated"` 明确说明这只是内存中的测试值。

```json
{"v":1,"module":"demo","seq":2,"data":{"level":42,"unit":"percent","source":"simulated"}}
```

将来真实模块可以保持相同外层结构，只更换 `module` 和 `data`，例如风扇上报 `target_rpm`、`rpm`、`running`，光照上报 `lux`，温度上报 `celsius`；这些字段目前尚未实现或验证。

`labguard/esp32/status` 保留 `online`；若 MQTT 意外断开，broker 的遗嘱消息会把它更新为 `offline`。旧的纯文本 `PING` → `PONG` 测试仍然保留在 `labguard/esp32/command` 和 `labguard/esp32/reply`。

## 在电脑上测试

双击根目录的 `05-esp32-console.cmd`，输入 `demo set 42`、`demo get`、`ping`。窗口会同时显示 ACK、状态和连接消息。这个测试不需要接风扇、光照或温度模块。
