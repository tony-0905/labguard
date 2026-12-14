# LabGuard CodeArts 开发规范与工程约束

本规范放置于 `.codeartsdoer/rules/`，供华为云 CodeArts 代码智能体与团队开发者在需求、设计、编码与审查阶段强制遵循。

## 1. 特征序列化唯一化（强制）
- 任何将原始遥测序列转换为决策模型/LLM 状态文本的代码，**必须**调用 `server/features.py` 中的 `build_state_text()`。
- **严禁**在 Agent、评估脚本、Web 服务或测试代码中内联拼接遥测 Prompt，确保训练期、仿真评估期与线上推理期特征分布严格一致。

## 2. 协议单一事实来源（强制）
- 所有 MQTT 主题、消息版本、错误码与量程边界定义在 `server/protocol.py` 和 `protocol/PROTOCOL.md`。
- 修改任何协议字段时，必须同步检查并更新：
  1. `protocol/PROTOCOL.md`
  2. `server/protocol.py`
  3. `firmware/esp32/main/main.c`
  4. `firmware/stm32/portable_core/src/labguard_controller.c`

## 3. 安全红线（不可妥协）
- `smoke_pct >= 50`（对齐 STM32 `SMOKE_ALARM_ON_PCT`）或 `safety == "estop"` 必须由边缘本地硬规则毫秒级拦截，不得依赖云端大模型或网络连通性。
- 所有控制指令必须使用 `0–100` 的绝对百分比目标，禁止相对增量指令，防止 MQTT QoS 1 重传叠加。
- 严禁在 `Kconfig.projbuild`、`sdkconfig.defaults` 或任何提交至 Git 的源码中写入真实 Wi-Fi/MQTT/云服务明文密码。

## 4. 闭环验证原则
- Agent 收到 `ACK applied` 仅代表指令下发成功，必须等待后续更大 `seq` 的新遥测验证环境变化趋势。
- 严禁将模拟器结果伪装为实机硬件验收结果。
