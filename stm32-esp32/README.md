# LabGuard v2.0 — 面向高校实验室的端云协同智能环境管控系统

本项目整合、重构并深度优化了原分散在 `华为ict`、`ESP32Projects`、`STM32Project` 三个目录中的全部代码、协议、数据集与比赛方案，形成一套**结构统一、零明文凭据、可直接编译烧录与一键无硬件演示**的完整工程。

---

## 一、核心亮点与架构总览

```text
用户自然语言目标 / 实时 Web 监控台 (server/web_dashboard.py)
       │
       ▼
闭环 Agent + 边缘不确定性感知门控 (server/agent.py + server/edge_gate.py)
  ├─ 唯一特征序列化 Skill: lab-telemetry-feature (server/features.py)
  ├─ 帕累托工作点评估 Skill: lab-env-assess (escalate_cost 实时可调)
  ├─ 本地毫秒级硬联锁 Skill: lab-safety-interlock (server/safety.py)
  └─ SQLite 审计 + JSONL 归档 (等效华为云 RDS / Redis / OBS)
       │ MQTT QoS 1 JSON (local_broker.py / Mosquitto / 华为云 IoTDA)
       ▼
ESP32 网关 (firmware/esp32/) — 事件驱动智能节流 / STOP 高优抢占 / 分片重组 / 实时 8 行 OLED
       │ 3.3V UART ASCII 115200 8N1
       ▼
STM32F103C8T6 (firmware/stm32/) — 非阻塞 AHT20(CRC-8) / ADC 去极值滤波 / IWDG 看门狗 / 本地急停与烟雾报警
       │ PWM / ADC / 软件 I²C / GPIO
       ▼
窗户舵机(PA0) · TB6612风扇(PA6) · LED调光(PA7) · AHT20(PA1/2) · MQ-2(PA3) · LDR(PA4) · 蜂鸣器(PB15) · 双OLED
```

---

## 二、仓库目录导航

| 目录 / 文件 | 说明 |
| :--- | :--- |
| [README.md](README.md) | 项目总入口与快速上手指南 |
| [.codeartsdoer/](.codeartsdoer/) | 华为云 CodeArts 项目级 Skills（3 个）与开发规范 Rules |
| [protocol/PROTOCOL.md](protocol/PROTOCOL.md) | 统一 MQTT + UART v1.1 通信协议契约（向后兼容 v1.0） |
| [firmware/esp32/](firmware/esp32/) | 完整可编译 ESP-IDF 5.1.2 网关工程（支持中文路径自动构建） |
| [firmware/stm32/](firmware/stm32/) | 完整可编译 Keil MDK5 STM32F103C8T6 固件工程（含 CMSIS & 标准库） |
| [server/](server/) | 零外部依赖 Python 服务端：Broker、模拟器、闭环 Agent、边缘门控、Web 监控台与评估脚本 |
| [datasets/](datasets/) | 实机量程对齐的训练集（3000）、标注测试集（1000）、跨季节测试集（500）及帕累托报告 |
| [deploy/](deploy/) | Docker Compose、Mosquitto 模板、凭据模板与华为云（IoTDA/RDS/Redis/OBS/ECS）部署指南 |
| [tests/](tests/) | 协议、特征、边缘门控与真实 Socket 端到端闭环自动化测试 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 系统架构、CodeArts 开发主线与端云帕累托前沿技术说明 |
| [docs/HARDWARE_WIRING.md](docs/HARDWARE_WIRING.md) | 硬件选型、完整引脚映射、电源共地规范与实机验收清单 |
| [docs/OPTIMIZATION_REPORT.md](docs/OPTIMIZATION_REPORT.md) | 相比原三目录版本的逐项缺陷修复与架构升级清单 |
| [docs/DEMO_GUIDE.md](docs/DEMO_GUIDE.md) | 比赛答辩现场演示剧本与故障注入指南 |
| [docs/ESP32_BACKEND_HANDOFF.md](docs/ESP32_BACKEND_HANDOFF.md) | **ESP32 与后端通信交接文档**（主题、JSON 格式、错误码、事件码、时序与验收清单） |

---

## 三、30 秒无硬件一键体验（零第三方 Python 依赖）

只需安装 Python 3.10+，无需 `pip install` 任何第三方包：

```powershell
cd server
python run_demo.py
```

命令会自动拉起：
1. 本地 MQTT 3.1.1 Broker（`127.0.0.1:1883`）
2. 对齐实机量程的热室物理模拟器（支持网页端实时故障注入）
3. 实时 Web 监控台：**http://127.0.0.1:8080**
4. 并自动执行一次完整闭环演示（`打开窗户并降低温度` → ACK → 新遥测复测降温）

---

## 四、硬件编译与烧录

### 1. ESP32 网关（ESP-IDF 5.1.2）
```powershell
cd firmware\esp32
copy sdkconfig.local.example sdkconfig.local   # 填入你的真实 2.4G Wi-Fi 与 Broker 地址
powershell -ExecutionPolicy Bypass -File .\build_esp32_ascii.ps1
powershell -ExecutionPolicy Bypass -File .\flash_esp32.ps1
```

### 2. STM32F103C8T6 主控（Keil MDK5）
- 方式 A（IDE）：双击 `firmware\stm32\Project.uvprojx`，按 `F7` 编译、`F8` 下载（已预设 ST-Link SWD 4 MHz + 下载校验）。
- 方式 B（命令行，自动兼容中文路径）：
  ```powershell
  cd firmware\stm32
  powershell -ExecutionPolicy Bypass -File .\build_stm32.ps1
  powershell -ExecutionPolicy Bypass -File .\flash_stm32.ps1 -SkipBuild
  ```

---

## 五、运行测试与帕累托前沿实验

```powershell
# 运行全部单元与端到端集成测试
python -m unittest discover -s tests -v

# 重新生成数据集并运行 A/B/C/D 帕累托对照实验
cd server
python generate_dataset.py
python eval_pareto.py
```
