# LabGuard v2.0 STM32F103C8T6 实时控制固件（Keil MDK5）

本工程 100% 沿用已验证实机的 STM32F103C8T6 引脚与 ST-Link SWD（4 MHz）下载配置，可直接双击 `Project.uvprojx` 按 `F7` 编译、`F8` 下载，或运行 `build_stm32.ps1` 自动命令行构建。

## 相比初版的核心优化
1. **非阻塞 AHT20 两阶段状态机**：消除原版 `read_aht20()` 中每秒 85ms 死循环阻塞，急停检测、串口收帧与按键响应全程毫秒级。
2. **AHT20 CRC-8 数据完整性校验**：校验多项式 `0x31`，屏蔽 I2C 瞬态干扰导致的温湿度跳变。
3. **ADC 去极值滤波 + 超时保护**：MQ-2（`PA3`）与 LDR（`PA4`）均采用 10 采样去最大最小求均值，抑制电机/开关电源尖峰。
4. **独立看门狗（IWDG，~2.6s）**：主循环喂狗保护，极端 EMI 卡死时自动安全复位归零执行器，并通过 `EVT boot labguard_stm32_iwdg_reset` 溯源。
5. **精确幂等去重 & 防误解急停**：缓存每条历史命令 ID 对应的执行器目标快照；`PB1` 仍被按住时 `PB11` 不会误清除急停锁存；`PB11` 与 `PB14` 均带 25ms 消抖。
6. **低延迟闭环推送**：执行 `CMD`/`STOP`、烟雾报警变化或按 `PB14` 步进键时立即上报一帧最新 `TEL`；主 OLED 状态栏显示 `RUN` / `SMK` / `EST`。

## 硬件引脚速查（与实机接线一致）
| 功能 | STM32 引脚 | 说明 |
| :--- | :--- | :--- |
| UART1 TX / RX | `PA9` / `PA10` | 115200 8N1，交叉连接 ESP32 `GPIO26/GPIO25` |
| 窗户舵机 PWM | `PA0` (`TIM2_CH1`) | 50 Hz，0.5–2.5 ms（0–180°） |
| TB6612 风扇 PWM / 方向 | `PA6` (`TIM3_CH1`) / `PB0, PB10` | 20 kHz，`STBY` 接 3.3V，`VM` 接独立 5V |
| LED 调光 PWM | `PA7` (`TIM3_CH2`) | 20 kHz，0–100% |
| AHT20 温湿度 | `PA1` (SCL) / `PA2` (SDA) | 软件 I²C，地址 `0x38`，带 CRC-8 |
| 光敏 LDR / 烟雾 MQ-2 | `PA4` (`ADC1_IN4`) / `PA3` (`ADC1_IN3`) | 0–100%，MQ-2 `>=50%` 报警 / `<40%` 解除 |
| 急停 / 复位 / 舵机步进 | `PB1` / `PB11` / `PB14` | 上拉低有效 |
| 无源蜂鸣器 | `PB15` (`TIM4` 2.5kHz) | 低电平驱动，空闲拉高静音 |
| 主 OLED / UART 监视 OLED | `PB8/PB9` / `PB12/PB13` | 双路软件 I²C，地址 `0x78` |

## 命令行一键构建
```powershell
powershell -ExecutionPolicy Bypass -File .\build_stm32.ps1
```
