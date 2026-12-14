# 华为云服务快速开通与端云部署指南

本文说明如何基于 **华为云 CodeArts 代码智能体** 关联并快速开通 **IoTDA、DCS Redis、RDS for MySQL、OBS 与 ECS**，将 LabGuard 从本地原型平滑部署上云。

## 1. 华为云产品协同架构

```text
STM32F103 (本地毫秒级安全联锁 + 传感器/执行器)
    │ 3.3V UART ASCII 115200 8N1
ESP32 网关 (事件驱动节流 + 断线保护)
    │ MQTT over TLS (8883)
华为云 IoTDA (设备影子 + 物模型 + 规则引擎)
    ├──► 华为云 RDS for MySQL  (遥测历史持久化 + 命令/安全审计留痕)
    ├──► 华为云 DCS Redis      (最近 3 分钟热遥测窗口 + 分布式锁 + 任务态)
    └──► 边缘决策进程 (EdgeGate + Skills: lab-telemetry-feature / lab-env-assess)
            │ 仅在不确定性期望风险 >= escalate_cost 时升级
            ▼
         华为云大模型 API (ModelArts / DeepSeek-R1 / Pangu)
            │ 下发结构化受控工具指令
            ▼
         IoTDA 命令下发 → ESP32 → STM32 → 复测闭环
            │
            ▼
         华为云 OBS (decision_archive.jsonl 决策日志归档，支持回放与赛场审计)
```

## 2. 选型论证（为什么用这套云产品组合）
- **为什么用 IoTDA 而不是自建单点 Broker**：提供设备级证书/密钥鉴权、物模型标准化、断线遗嘱与规则引擎无代码转发至 RDS/OBS。
- **为什么实时滑窗用 DCS Redis 而不是直查 RDS**：边缘门控每 5 秒需要读取最近 6~36 帧滑窗与分布式任务锁，Redis 内存毫秒级读写且原生 TTL 过期契合状态快照场景。
- **为什么历史与审计用 RDS**：比赛与高校安全合规要求“全程留痕、可追溯”，RDS 结构化关系表天然支持按设备/时间/异常类型聚合检索。
- **为什么决策回放归档用 OBS**：包含唯一化状态文本 `state_text` 与 LLM 推理依据的 JSONL 属于非结构化冷日志，OBS 成本极低且便于赛后复盘。

## 3. CodeArts 快速开通与部署步骤
1. 在 CodeArts 工作区打开本仓库，自动加载 `.codeartsdoer/skills/` 下的 3 个项目级 Skill 与 `.codeartsdoer/rules/labguard-standards.md`。
2. 在华为云控制台 / CodeArts 服务关联向导中创建：
   - **DCS Redis**（单机 256 MB 即可满足原型）；
   - **RDS for MySQL**（2vCPU 4GB，导入 `server/storage.py` 同构的三张表结构）；
   - **OBS 桶**（`labguard-decision-archive`，用于定时上传 `runtime_data/decision_archive.jsonl`）；
   - **ECS 弹性云服务器**（Ubuntu 22.04，开放 `1883/8883` 与 `8080` 安全组端口）。
3. 在 ECS 上部署服务：
   ```bash
   cp deploy/credentials.example.env deploy/credentials.env
   cp deploy/mosquitto.conf.example deploy/mosquitto.conf
   # 编辑凭据后一键拉起
   cd deploy && docker compose up -d
   ```
4. 更新 `firmware/esp32/sdkconfig.local` 中的 `CONFIG_LABGUARD_MQTT_URI` 为 ECS 公网 IP 或 IoTDA 接入地址，重新编译烧录 ESP32。
