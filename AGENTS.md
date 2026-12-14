# AGENTS.md — LabGuard（华为 ICT 大赛 · 赛题1）

## 项目现状（先看这里）

- 参赛方案与设计文档已定稿。代码分两块：`labguard-edge/`（Spring Boot 边缘决策进程）和 `teammate-kit/`（PC 端 MQTT 控制台 + 记录器 + 协议 shim）。
- `labguard-edge` 已实现：ESP32 v1.1 遥测接入（sensors/actuators/safety）、`build_state_text` 唯一化、不确定性门控评估、安全联锁（实机阈值：烟雾 >=50% 报警）、**命令下发 set/stop/get + ACK 关联 + 串行 gate + 超时 + 同值去重**、遥测→评估→命令闭环、设备事件/在线状态、Redis 窗口/任务状态/锁、RDS 审计、OBS/本地归档、IoTDA 桥接、laya 客户端、Dockerfile / compose / SWR 部署脚本。云模块默认关闭，需云凭据联调。
- 通信契约以 `date/ESP32_BACKEND_HANDOFF.md`（v1.1）为准，代码对照 `labguard-edge/docs/PROTOCOL-v1.1.md`；`teammate-kit/PROTOCOL.md` 是旧的 v1 协议，仅供历史参考。
- 测试：`mvn test` 64 个用例全绿。构建仍必须指定可写本地仓库。
- git 已在当前目录初始化并完成 root commit（`b4e8d9e`），尚无 remote；开源前需推到 Gitee/GitHub。
- **2026-12-10 环境状态**：虚拟机 `192.168.100.101` 的 1883/6379/22 均不可达（ping 通），联调前先确认 EMQX/Redis/SSH 已启动，并重新做端口映射。
- 文档事实来源：
  - `README.md` —— 架构、快速开始、API、比赛要求对照
  - `labguard-edge/docs/ARCHITECTURE.md` —— 数据流、模块职责、故障降级
  - `labguard-edge/docs/DEPLOY.md` —— 华为云资源开通与部署
  - `MQTT通信模块-团队交接说明.md` —— 链路现状、验证范围、团队分工
  - `teammate-kit/PROTOCOL.md` —— 电脑↔ESP32 MQTT 协议 v1（当前唯一权威协议）
  - `优化.md` —— 赛题1要求与方案的差距、CodeArts/Skill/华为云叙事调整
- **不要臆造文件**：交接说明引用的 `esp32_gateway/`、`MQTT-README.md`、`通信联调.md`、`05-esp32-*.cmd`、根目录 `data/` 都不在本工作区。ESP32 固件在另一台机器上，仓库里没有。
- 无 git 仓库、无构建 / lint / 测试配置。Python 用 `py -3`（已装 3.12.6），脚本仅限 Windows（`msvcrt`、`.cmd`）。

## 赛题硬约束（写任何新代码前必读）

- 必须使用**华为云 CodeArts 代码智能体**开发；项目级 Skill 放 `.codeartsdoer/skills/`，随仓库提交、可被评委检查。
- 必须体现 RDS / Redis 的**快速开通关联**、应用在**华为云部署**、最终开源到 Gitee/GitHub。创新性评分权重最高（初赛 60%）。
- 已定架构方向（来自 `优化.md`）：边缘决策进程（laya 小模型 + 不确定性感知门控）→ IoTDA → Redis（最新遥测窗口 / 任务状态 / 锁）→ RDS（审计持久化）→ OBS（日志归档）；**仅 escalate 时**调云端大模型。
- 方案中的强制规则：遥测→状态文本转换必须走唯一化函数 `build_state_text`，禁止内联实现。新代码要服从这条，而不是另起炉灶。
- 三个目标 Skill 的分工：`lab-telemetry-feature`（特征构造）、`lab-env-assess`（推理 + 可配置 `escalate_cost`/`cost_wrong_act`）、`lab-safety-interlock`（烟雾/可燃气超限本地毫秒级联锁）。

## MQTT 链路（现网事实）

- Broker 已从 Mosquitto 迁到**虚拟机内 EMQX**，经端口转发暴露在 `10.48.46.110:1883`（见 `teammate-kit/peer-config.cmd:3`）；IP 随手机热点变化，变了只改 `peer-config.cmd`。
- 主题（v1，QoS 1，命令不 retain）：
  - `labguard/esp32/command` 电脑→ESP32，UTF-8 JSON `{"v":1,"id":...,"module":...,"op":"set|get","value":...}`，整条 ≤256 字节，`id` 1–32 位 `[A-Za-z0-9_-]`
  - `labguard/esp32/ack` ESP32→电脑，`status` = `applied|accepted|rejected`
  - `labguard/esp32/state/<module>` 模块最新状态（retained）
  - `labguard/esp32/status` `online`/`offline`（遗嘱消息）
  - `labguard/esp32/reply` 旧版 `PING`→`PONG`
  - `labguard/stm32/command|telemetry` 已预留，**未与 STM32 实测**
- `demo` 是 ESP32 内存里的**模拟模块**（0–100 整数）；`applied` 只证明固件处理了命令，**不等于物理生效**。不要把它当真实控制效果。
- 改协议的顺序：先改 `PROTOCOL.md`，再同步改两端代码；新增模块名前必须团队确认。控制命令必须用绝对目标值并做幂等 / 去重（QoS 1 会重复投递）。

## teammate-kit 怎么跑

- 有两个真实凭据文件：`teammate-kit/credentials.txt` 和 `teammate-kit/broker/credentials.txt`（明文账号密码，**勿打印、勿复制进文档/日志/提交**）。`credentials.example.txt` 才是占位符。
- 单次发命令（推荐给 Agent）：
  ```powershell
  py -3 teammate-kit/pc_mqtt_console.py --host 10.48.46.110 --credentials-file teammate-kit/broker/credentials.txt demo set 42
  ```
  命令里带 `get`/`set`/`ping` 时只发一条即退出；不带参数进入交互模式。
- 持续记录：`start-record.cmd`（或 `mqtt_record.py`）。记录器用 `.mqtt-recorder.lock` 做单写者锁，重复启动会报错；靠 Ctrl+C 停止。
- 验证用有限运行，避免挂死：`py -3 teammate-kit/mqtt_record.py --max-events 3 --host 10.48.46.110 --credentials-file teammate-kit/broker/credentials.txt`。
- 客户端依赖 `mosquitto_sub.exe`/`mosquitto_pub.exe`（PATH、`C:/Program Files/Mosquitto`、`G:/Mosquitto`）。缺失时 `teammate-kit/broker/mosquitto/mqtt_shim.py` 提供纯标准库 MQTT 3.1.1 替代，`start-*.cmd` 会把它注入 PATH。
- 输出契约：`data/mqtt-events.txt` 一行一条 JSON 事件；`data/latest-state.json` 含 `status`、`modules.<name>`、`last_command`、`last_ack`、`last_reply`。Agent 读这两个文件，**不要编辑日志来发命令**。

## Java 模块：labguard-edge（Spring Boot 2.7 / Java 11）

- 位置 `labguard-edge/`，Maven + Spring Boot 2.7.18。已实现：`build_state_text` 唯一化、不确定性门控评估（可配 `escalate-cost`/`cost-wrong-act`）、安全联锁，以及最小 REST（`POST /api/assess`、`POST /api/interlock`、`GET /api/health`）。
- **构建必须先指定可写本地仓库**：默认 `D:\develop\apache-maven-3.9.4\maven_repo` 无写权限，直接 `mvn` 会 `AccessDeniedException`。统一用：
  ```powershell
  mvn -B -ntp -Dmaven.repo.local="C:/Users/lenovo/.m2/repository" test
  mvn -B -ntp -Dmaven.repo.local="C:/Users/lenovo/.m2/repository" -DskipTests package
  ```
- 运行：`java -jar target/labguard-edge-0.1.0.jar --server.port=18080`（编译目标是 Java 11，实际 JVM 17 也能跑）。
- 待接入（需云实例/凭据，勿凭空实现）：IoTDA MQTT 适配（对接现有 `labguard/*` 主题）、Redis 最新遥测窗口、RDS 审计持久化、OBS 归档；项目级 Skill 仍待建到 `.codeartsdoer/skills/`。

## 可用的验证手段

- 没有单元测试 / lint / CI。最小回归就是实跑 `demo set 42`，再在事件日志里确认 `command` → 同 `id` 的 `ack` → `state/demo` 的 `level` 变化；同时检查 `latest-state.json` 的 `modules.demo.value.data.level`。
- 离线验证协议逻辑时可用 shim，但 shim 与真实 EMQX 行为可能有差异，结论要标注。
- 任何“已跑通”的说法都要附带命令、输出或日志行；`applied` 不是物理闭环证据。

## 仓库卫生

- 根 `.gitignore` 已排除真实凭据、`teammate-kit/data/`、`__pycache__`、`.codeartsdoer/.codebase/`。新增忽略项前不要删既有规则。
- 不要提交 `teammate-kit.zip` 之外的任何含密码压缩包；历史 zip 里的凭据示例也要先确认是占位符。
- 团队共享靠同一版协议文档和 Skill，不靠复制某台机器的 `data/` 文件。