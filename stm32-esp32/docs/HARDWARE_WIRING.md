# LabGuard v2.0 硬件选型、接线与验收指南

本指南严格与 `firmware/stm32/App/board.c`、`firmware/esp32/main/Kconfig.projbuild` 保持 100% 同步，所有引脚均沿用已验证实机的接线方案，可直接烧录运行。

## 一、ESP32 ↔ STM32 串口接线（3.3V 逻辑）
```text
ESP32 GPIO25 (UART1 TX) ────────► STM32 PA10 (USART1 RX)
ESP32 GPIO26 (UART1 RX) ◄──────── STM32 PA9  (USART1 TX)
ESP32 GND               ───────── STM32 GND  (必须共地)
```
参数：`115200 baud, 8N1, 无流控`。严禁接入 5V TTL 电平或 TX 直连 TX。

## 二、STM32F103C8T6 完整引脚映射

| 模块 | 引脚 | 外设/模式 | 说明 |
| :--- | :--- | :--- | :--- |
| ESP32 串口 | `PA9` (TX) / `PA10` (RX) | `USART1` | 115200 8N1，512B 环形接收缓冲 |
| 窗户舵机 (SG90/MG90S) | `PA0` | `TIM2_CH1` | 50 Hz，0.5–2.5 ms（0–180°），**独立 5V 供电** |
| TB6612 风扇 PWM | `PA6` | `TIM3_CH1` | 20 kHz，接 TB6612 `PWMA` |
| TB6612 风扇方向 | `PB0` (AIN1) / `PB10` (AIN2) | GPIO 推挽 | 正转 `AIN1=H, AIN2=L`；`STBY` 接 `3.3V`，`VM` 接独立 `5V` |
| LED 调光 | `PA7` | `TIM3_CH2` | 20 kHz PWM，串联 220Ω–1kΩ 限流电阻 |
| AHT20 温湿度 | `PA1` (SCL) / `PA2` (SDA) | 软件 I²C | 地址 `0x38`，非阻塞两阶段读取 + CRC-8 校验 |
| MQ-2 烟雾传感器 AO | `PA3` | `ADC1_IN3` | 经分压接入 0–3.3V，10 次去极值滤波；`>=50%` 报警 / `<40%` 解除 |
| LDR 光敏模块 AO | `PA4` | `ADC1_IN4` | 3.3V 供电，反向映射为 `0–100%` 相对亮度 |
| 无源蜂鸣器 | `PB15` | GPIO + `TIM4` | 2.5 kHz 间歇鸣叫，低电平触发，空闲拉高静音 |
| 本地急停按钮 | `PB1` | 上拉输入 | 低电平零延迟归零并锁存 `estop` |
| 安全复位按钮 | `PB11` | 上拉输入 | 25ms 消抖；仅在 `PB1` 释放后允许解除急停锁存；开机长按进入 5s 风扇自检 |
| 舵机本地步进键 | `PB14` | 上拉输入 | 25ms 消抖，每按一次窗户 +25%（0→25→50→75→100→0）并主动上报事件 |
| 主状态 OLED | `PB8` (SCL) / `PB9` (SDA) | 软件 I²C | 4 针 SSD1306，地址 `0x78` |
| UART 监视 OLED | `PB12` (SCL) / `PB13` (SDA) | 第二软件 I²C | 显示最近 RX/TX 串口帧，地址 `0x78` |

## 三、ESP32 可选状态 OLED 接线
- `VCC -> 3.3V`，`GND -> GND`，`SDA -> GPIO21`，`SCL -> GPIO22`（自动探测 `0x3C/0x3D`）。
- 切勿将同一块 OLED 同时并联到 ESP32 和 STM32。

## 四、供电与安全铁律
1. **双电源域共地**：逻辑电源（USB 3.3V/5V）与执行器电源（独立 5V/2A 给舵机和 TB6612 `VM`）分离供电，且所有 `GND` 必须可靠共地。
2. **严禁 GPIO 供电**：任何 OLED、AHT20 的 `VCC`/`GND` 必须接真实电源排针，绝不能插在 GPIO 上。
3. **非消防认证声明**：MQ-2 烟雾模块仅用于教学与比赛原型演示，不可替代工业消防报警设备。

## 五、上电验收清单
- [ ] 断电核对 UART 交叉（`GPIO25->PA10`, `GPIO26<-PA9`）与共地；
- [ ] 上电后 STM32 主 OLED 显示 `SEQ` 递增、AHT20 温湿度与 `LIT/SM` 读数；
- [ ] 按 `PB1` 后执行器立即归零、OLED 显示 `EST`、远程指令返回 `safety_stop_active`；
- [ ] 在 `PB1` 仍按住时按 `PB11`，确认拒绝解锁并上报 `safety_stop_clear_blocked`；释放 `PB1` 后再按 `PB11` 恢复 `RUN`；
- [ ] ESP32 OLED 显示 `WF:ON MQ:ON`、`STM32:ONLINE` 及实时传感器读数；
- [ ] 断开 Wi-Fi，确认 STM32 本地急停与烟雾蜂鸣报警完全不受影响。
