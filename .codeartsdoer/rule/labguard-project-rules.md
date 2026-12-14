# LabGuard 项目规则（CodeArts Doer 项目级 Rule）

本规则随仓库提交，约束本项目内所有智能体与开发者的实现方式。

## 1. 架构边界

- 遥测→状态文本必须调用 `BuildStateText.build`，禁止在 Controller、Service 或脚本里内联拼装。
- 安全联锁 `SafetyInterlock` 必须保持同步、无 IO、无模型调用；不得在其中引入 Redis、MQTT、HTTP。
- 边缘决策优先在本地完成，只有 `Action.ESCALATE` 才允许调用云端大模型。
- 云产品（RDS / OBS / IoTDA / laya）必须通过 `enabled` 开关控制，默认关闭，未配置时不得阻断启动。

## 2. 协议约束

- MQTT 主题遵循 `teammate-kit/PROTOCOL.md` v1：
  - 命令 `labguard/esp32/command`，ACK `labguard/esp32/ack`
  - 状态 `labguard/esp32/state/<module>`（retained），在线状态 `labguard/esp32/status`
- 命令必须是绝对目标值，整条 payload ≤256 字节，`id` 为 1–32 位 `[A-Za-z0-9_-]`。
- QoS 1 会重复投递，命令处理必须幂等；自动命令必须走 `CommandService.sendIfChanged` 去重。
- 新增模块名必须先更新协议文档，再同步两端代码。

## 3. 代码规范

- Java 11 + Spring Boot 2.7，构造器注入，不使用字段注入。
- 公共类、接口、配置项必须有中文 Javadoc，说明约束与降级行为。
- 新增外部依赖必须说明用途；云 SDK 只在对应 `enabled=true` 时加载。
- 异常不得吞掉不记录；MQTT 回调、审计、归档等旁路失败只能降级，不能反向阻断主链路。
- 配置项统一放 `application.yml`，敏感值用 `${ENV:}` 占位，不得写真实密码。

## 4. 测试与交付

- 新增业务逻辑必须补单元测试；`mvn test` 必须全绿。
- 提交前检查：`git status` 不包含真实凭据、`target/`、本地 `data/`。
- 云相关能力若未实测，文档必须标注“代码已实现，待云凭据联调”，不得声称已验证。
- 每次交付说明必须包含：改了什么、验证命令与输出、剩余风险。
