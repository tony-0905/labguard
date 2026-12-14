# LabGuard v2.0 ESP32 网关固件（ESP-IDF 5.1.2）

## 相比初版的核心优化
1. **凭据脱敏与安全配置分离**：彻底移除 `Kconfig.projbuild` 中的明文 Wi-Fi/MQTT 密码；本地凭据放入 `.gitignore` 忽略的 `sdkconfig.local`，编译脚本自动合并。
2. **事件驱动智能遥测节流**：常态按 `CONFIG_LABGUARD_TELEMETRY_INTERVAL_MS`（默认 5 秒）节流上报；但遇到 **MQTT 初连、`op=get`、STM32 返回 ACK、急停态切换、烟雾 `>=50%` 或执行器变更** 时立即突破节流上报，大幅降低闭环延迟。
3. **高优先级 `STOP` 抢占**：`op="stop"` 紧急停止指令直接抢占挂起队列，不被普通 `set` 阻塞。
4. **MQTT 跨包分片重组**：支持任意合法大小（`<2048B`）的跨 TCP 分片 JSON 指令。
5. **离线快速失败 & Wi-Fi 指数退避**：STM32 离线时直接返回 `stm32_offline`，Wi-Fi 断线采用 `1s -> 2s -> 4s -> 8s -> 15s` 退避重连。
6. **增强型 8 行实时 OLED 状态页**：同屏展示 Wi-Fi/MQTT/Broker/STM32 状态、实时温湿度、LDR 光照、MQ-2 烟雾、三路执行器百分比与本机 IP/错误码。

## 硬件接线（与实机完全一致）
- `GPIO25 (UART1 TX)` → `STM32 PA10 (RX)`
- `GPIO26 (UART1 RX)` ← `STM32 PA9 (TX)`
- `GND` ↔ `STM32 GND`（3.3V 共地，严禁接 5V TTL）
- 可选 SSD1306 OLED：`SDA=GPIO21`, `SCL=GPIO22`, `VCC=3.3V`, `GND=GND`

## 配置、编译与烧录
1. 复制 `sdkconfig.local.example` 为 `sdkconfig.local`，填入真实 2.4 GHz Wi-Fi 与 Broker IP/凭据。
2. 双击 `Build.cmd` 或运行：
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\build_esp32_ascii.ps1
   ```
3. 插入 ESP32 USB 串口后双击 `Flash.cmd` 或运行：
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\flash_esp32.ps1 -Port COMx
   ```
