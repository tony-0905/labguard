"""LabGuard v2.0 多轮闭环智能 Agent（规则兜底 + 可插拔大模型 + 安全联锁 + 审计追踪）。

核心升级点：
1. 完全兼容 v1 `plan_from_goal()`、`validate_targets()`、`make_set_command()` 与命令行 `--goal`；
2. 新增中文/英文复合意图解析（降温、除湿、排烟、补光、调暗、节能、目标温度如“降温到22度”）；
3. 支持多轮闭环复测收敛（`run_closed_loop`）：下发 -> ACK -> 新 seq 遥测 -> 趋势评估 -> 未收敛自动加码重试；
4. 可插拔外部 LLM 规划器（仅通过严格 JSON 工具白名单输出目标，校验失败或离线自动无缝降级到确定性规划器）；
5. 全程调用 `features.build_state_text()` 构造状态文本，并调用 `safety.guard_outgoing_targets()` 二次门禁。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any

from config import LlmConfig
from features import build_state_text
from mqtt_client import Message, MqttClient
from protocol import (
    ACK_TOPIC,
    COMMAND_TOPIC,
    ESP32_STATUS_TOPIC,
    EVENT_TOPIC,
    STM32_STATUS_TOPIC,
    TELEMETRY_TOPIC,
    TelemetrySample,
    make_get_command,
    make_set_command,
    make_stop_command,
    new_command_id,
    to_compact_json,
    validate_targets,
)
from safety import check_safety_interlock, guard_outgoing_targets
from storage import LabGuardStorage


def _number(text: str, keywords: tuple[str, ...]) -> int | None:
    for keyword in keywords:
        match = re.search(
            rf"{re.escape(keyword)}\s*(?:调到|设为|设置为|调整到|开到|到|[:：=])?\s*(\d{{1,3}})\s*%?",
            text,
        )
        if match:
            return int(match.group(1))
    return None


def _target_temp(text: str) -> float | None:
    match = re.search(r"(?:温度|降温|调温|恒温|保持在)\s*(?:到|至|为)?\s*(\d{1,2}(?:\.\d)?)\s*(?:度|℃|c)", text)
    if match:
        return float(match.group(1))
    return None


def plan_from_goal(goal: str, current: dict[str, Any]) -> dict[str, int]:
    """将自然语言目标转换为安全、幂等的绝对百分比执行器目标。"""
    text = goal.strip().lower()
    sensors = current.get("sensors", {}) if isinstance(current.get("sensors"), dict) else {}
    actuators = current.get("actuators", {}) if isinstance(current.get("actuators"), dict) else {}

    window = int(actuators.get("window_pct", 0))
    fan = int(actuators.get("fan_pct", 0))
    light = int(actuators.get("light_pct", 0))
    cur_temp = float(sensors.get("temp_c", 21.0))

    if any(word in text for word in ("急停", "停止全部", "关闭全部", "全停", "全部关闭", "stop all")):
        return validate_targets(0, 0, 0)

    if any(word in text for word in ("排烟", "烟雾", "除味", "紧急通风")):
        window = 100
        fan = 100
        light = max(light, 80)
    elif any(word in text for word in ("节能", "无人", "离开实验室", "待机")):
        window, fan, light = 0, 0, 0
    else:
        if any(word in text for word in ("打开窗户", "开窗", "通风", "换气", "open window")):
            window = max(window, 70)
        if any(word in text for word in ("关闭窗户", "关窗", "close window")):
            window = 0
        if any(word in text for word in ("降温", "制冷", "变凉", "降低温度", "散热", "cool")):
            fan = max(fan, 60)
            window = max(window, 50)
        if any(word in text for word in ("除湿", "降低湿度", "太潮湿", "dehumidify")):
            window = max(window, 75)
            fan = max(fan, 65)
        if any(word in text for word in ("升温", "变暖", "提高温度", "保温", "warm")):
            fan = 0
            window = 0
        if any(word in text for word in ("开灯", "照明", "补光", "增加光照", "亮一点", "light on")):
            light = max(light, 80)
        if any(word in text for word in ("调暗", "弱光", "柔光", "dim")):
            light = min(light, 30) if light > 0 else 30
        if any(word in text for word in ("关灯", "关闭照明", "light off")):
            light = 0

        desired_temp = _target_temp(text)
        if desired_temp is not None:
            gap = cur_temp - desired_temp
            if gap >= 3.0:
                window, fan = max(window, 90), max(fan, 85)
            elif gap >= 1.0:
                window, fan = max(window, 70), max(fan, 60)
            elif gap <= -1.0:
                window, fan = 0, 0

    parsed_window = _number(text, ("窗户", "开窗", "window"))
    parsed_fan = _number(text, ("风扇", "吊扇", "风机", "fan"))
    parsed_light = _number(text, ("照明", "灯光", "补光", "led", "light"))
    if parsed_window is not None:
        window = parsed_window
    if parsed_fan is not None:
        fan = parsed_fan
    if parsed_light is not None:
        light = parsed_light

    orig = (
        int(actuators.get("window_pct", 0)),
        int(actuators.get("fan_pct", 0)),
        int(actuators.get("light_pct", 0)),
    )
    if (window, fan, light) == orig and not any(
        k in text for k in ("关", "停", "节能", "待机", "0", "stop")
    ):
        raise ValueError(f"目标未识别出有效的设备调整：{goal!r}")
    return validate_targets(window, fan, light)


def plan_with_llm(
    goal: str,
    window_samples: list[TelemetrySample],
    llm_config: LlmConfig,
) -> tuple[dict[str, int], str]:
    """调用 OpenAI 兼容 / 华为云大模型接口规划执行器目标（仅限受控 JSON 白名单）。"""
    state_text = build_state_text(window_samples, task_goal=goal)
    system_prompt = (
        "你是 LabGuard 实验室环境控制智能体。请严格输出一个 JSON 对象，仅包含整数键："
        "window_pct(0-100), fan_pct(0-100), light_pct(0-100), reason(简短中文说明)。"
        "严禁输出 Markdown 代码块或多余文字。"
    )
    body = json.dumps(
        {
            "model": llm_config.model,
            "temperature": 0.1,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": state_text},
            ],
        },
        ensure_ascii=False,
    ).encode("utf-8")

    req = urllib.request.Request(
        llm_config.api_url,
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {llm_config.api_key}",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=llm_config.timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    content = data["choices"][0]["message"]["content"].strip()
    # 提取首个 JSON 对象，防止模型偶尔包裹解释文字
    start = content.find("{")
    end = content.rfind("}")
    if start < 0 or end <= start:
        raise ValueError("LLM 返回不含有效 JSON")
    parsed = json.loads(content[start : end + 1])
    targets = validate_targets(
        int(parsed["window_pct"]),
        int(parsed["fan_pct"]),
        int(parsed["light_pct"]),
    )
    return targets, str(parsed.get("reason", "LLM 规划"))


@dataclass
class RunResult:
    command_id: str
    ack: dict[str, Any]
    before: dict[str, Any]
    after: dict[str, Any]
    rounds: int = 1
    converged: bool = True
    planner: str = "rule"
    reason: str = ""


class LabGuardAgent:
    def __init__(
        self,
        client: MqttClient,
        storage: LabGuardStorage | None = None,
        llm_config: LlmConfig | None = None,
    ) -> None:
        self.client = client
        self.storage = storage
        self.llm_config = llm_config or LlmConfig()
        self.latest: dict[str, Any] | None = None
        self.history: list[TelemetrySample] = []
        self.acks: dict[str, dict[str, Any]] = {}
        self.events: list[dict[str, Any]] = []
        self.statuses: dict[str, str] = {}

    def connect(self) -> None:
        self.client.connect()
        self.client.subscribe(
            [
                ACK_TOPIC,
                TELEMETRY_TOPIC,
                EVENT_TOPIC,
                ESP32_STATUS_TOPIC,
                STM32_STATUS_TOPIC,
            ],
            qos=1,
        )

    def _apply_message(self, message: Message) -> None:
        if message.topic in (ESP32_STATUS_TOPIC, STM32_STATUS_TOPIC):
            self.statuses[message.topic] = message.payload.strip()
            return
        try:
            payload = json.loads(message.payload)
        except json.JSONDecodeError:
            return
        if not isinstance(payload, dict):
            return
        if message.topic == TELEMETRY_TOPIC:
            self.latest = payload
            try:
                sample = TelemetrySample.from_mqtt_dict(payload)
                self.history.append(sample)
                if len(self.history) > 30:
                    self.history = self.history[-30:]
                if self.storage is not None:
                    self.storage.record_telemetry(sample)
            except ValueError:
                pass
        elif message.topic == ACK_TOPIC:
            command_id = payload.get("id")
            if isinstance(command_id, str):
                self.acks[command_id] = payload
        elif message.topic == EVENT_TOPIC:
            self.events.append(payload)
            if self.storage is not None:
                self.storage.record_event(
                    str(payload.get("code", "event")),
                    str(payload.get("message", "")),
                    str(payload.get("source", "stm32")),
                )

    def _drain_pending(self, max_messages: int = 32) -> None:
        """排空接收队列与套接字中积压的旧消息，防止读取到过期遥测。"""
        for _ in range(max_messages):
            msg = self.client.receive(0.01)
            if msg is None:
                break
            self._apply_message(msg)

    def request_state(self, timeout: float = 8.0, force_fresh: bool = True) -> dict[str, Any]:
        if force_fresh:
            self._drain_pending()
        prev_seq = int(self.latest.get("seq", 0)) if (self.latest and force_fresh) else -1
        cmd = make_get_command()
        self.client.publish(COMMAND_TOPIC, to_compact_json(cmd), qos=1)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            message = self.client.receive(min(0.4, max(0.05, deadline - time.monotonic())))
            if message is not None:
                self._apply_message(message)
            if self.latest is not None and int(self.latest.get("seq", 0)) > prev_seq:
                return self.latest
        if self.latest is not None:
            return self.latest
        raise TimeoutError("超时：没有收到 STM32 遥测状态")

    def send_stop(self, timeout: float = 8.0) -> dict[str, Any]:
        command_id = new_command_id("stop")
        cmd = make_stop_command(command_id)
        self.client.publish(COMMAND_TOPIC, to_compact_json(cmd), qos=1)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            message = self.client.receive(0.3)
            if message is not None:
                self._apply_message(message)
            ack = self.acks.get(command_id)
            if ack is not None:
                return ack
        raise TimeoutError(f"急停命令 {command_id} 等待 ACK 超时")

    def send_targets(
        self,
        targets: dict[str, int],
        timeout: float = 8.0,
        settle_seconds: float = 2.0,
        goal: str = "",
        planner: str = "rule",
        reason: str = "",
    ) -> RunResult:
        before = self.request_state(timeout=timeout, force_fresh=False)
        before_sample = TelemetrySample.from_mqtt_dict(before)
        safe_targets = guard_outgoing_targets(targets, before_sample)

        command_id = new_command_id("cmd")
        command = make_set_command(command_id, safe_targets)
        self.client.publish(COMMAND_TOPIC, to_compact_json(command), qos=1)

        deadline = time.monotonic() + timeout
        ack = None
        while time.monotonic() < deadline:
            message = self.client.receive(0.3)
            if message is not None:
                self._apply_message(message)
            ack = self.acks.get(command_id)
            if ack is not None:
                break
        if ack is None:
            raise TimeoutError(f"命令 {command_id} 没有收到 ACK")
        if ack.get("status") != "applied":
            raise RuntimeError(f"命令被拒绝: {ack.get('error', ack)}")

        before_seq = int(before.get("seq", 0))
        observe_until = time.monotonic() + settle_seconds
        deadline = time.monotonic() + max(timeout, settle_seconds + 4.0)
        requested_refresh = False
        while time.monotonic() < deadline:
            message = self.client.receive(0.3)
            if message is not None:
                self._apply_message(message)
            now = time.monotonic()
            # 稳定观察期到达后主动触发一次 GET，避免遇到 ESP32 5 秒节流空等
            if now >= observe_until and not requested_refresh:
                self.client.publish(COMMAND_TOPIC, to_compact_json(make_get_command()), qos=1)
                requested_refresh = True
            if (
                now >= observe_until
                and self.latest is not None
                and int(self.latest.get("seq", 0)) > before_seq
            ):
                after = self.latest
                after_sample = TelemetrySample.from_mqtt_dict(after)
                result = RunResult(
                    command_id=command_id,
                    ack=ack,
                    before=before,
                    after=after,
                    rounds=1,
                    converged=True,
                    planner=planner,
                    reason=reason,
                )
                if self.storage is not None:
                    self.storage.record_decision(
                        command_id=command_id,
                        goal=goal or "direct_set",
                        planner=planner,
                        targets=safe_targets,
                        ack_status=str(ack.get("status", "unknown")),
                        before_temp=before_sample.temp_c,
                        after_temp=after_sample.temp_c,
                        converged=True,
                        detail=describe_result(result),
                    )
                return result
        raise TimeoutError("命令已应用（ACK applied），但等待新遥测验证超时")

    def execute_goal(
        self,
        goal: str,
        timeout: float = 8.0,
        settle_seconds: float = 2.0,
        max_rounds: int = 2,
    ) -> RunResult:
        """完整闭环执行自然语言目标：读取状态 -> 安全联锁 -> 规划 -> 下发 -> 复测 -> 必要时二轮加码。"""
        state = self.request_state(timeout=timeout, force_fresh=True)
        initial_sample = TelemetrySample.from_mqtt_dict(state)
        verdict = check_safety_interlock(initial_sample)
        if verdict.block_remote_control:
            raise RuntimeError(verdict.reason)

        planner = "rule"
        reason = "本地确定性规则规划"
        if self.llm_config.enabled:
            try:
                targets, reason = plan_with_llm(goal, self.history[-6:] or [initial_sample], self.llm_config)
                planner = "llm"
            except (urllib.error.URLError, ValueError, KeyError, OSError) as exc:
                targets = plan_from_goal(goal, state)
                planner = "rule_fallback"
                reason = f"LLM 不可用({exc})，自动降级至确定性规则规划"
        else:
            targets = plan_from_goal(goal, state)

        first_before = state
        result = self.send_targets(
            targets,
            timeout=timeout,
            settle_seconds=settle_seconds,
            goal=goal,
            planner=planner,
            reason=reason,
        )

        # 检查物理收敛趋势：若目标含“降温/通风”但第一轮后温度未下降且执行器未满载，自动二次加码
        want_cool = any(k in goal for k in ("降温", "降低温度", "散热", "cool"))
        rounds = 1
        converged = True
        if want_cool:
            b_temp = float(first_before["sensors"]["temp_c"])
            a_temp = float(result.after["sensors"]["temp_c"])
            if a_temp >= b_temp and max_rounds > 1 and (
                targets["fan_pct"] < 100 or targets["window_pct"] < 100
            ):
                boosted = {
                    "window_pct": min(100, targets["window_pct"] + 25),
                    "fan_pct": min(100, targets["fan_pct"] + 30),
                    "light_pct": targets["light_pct"],
                }
                result = self.send_targets(
                    boosted,
                    timeout=timeout,
                    settle_seconds=settle_seconds,
                    goal=f"{goal} [第2轮收敛加码]",
                    planner=planner,
                    reason="首轮复测温度尚未明显下降，自动提升开窗与风扇力度",
                )
                rounds = 2
                converged = float(result.after["sensors"]["temp_c"]) < b_temp

        return RunResult(
            command_id=result.command_id,
            ack=result.ack,
            before=first_before,
            after=result.after,
            rounds=rounds,
            converged=converged,
            planner=planner,
            reason=reason,
        )


def describe_result(result: RunResult) -> str:
    before_sensors = result.before.get("sensors", {})
    after_sensors = result.after.get("sensors", {})
    after_actuators = result.after.get("actuators", {})
    return (
        f"command={result.command_id} ack={result.ack.get('status')} "
        f"planner={result.planner} rounds={result.rounds} converged={result.converged}\n"
        f"temperature {before_sensors.get('temp_c')} -> {after_sensors.get('temp_c')} C\n"
        f"humidity {before_sensors.get('humidity_pct')} -> {after_sensors.get('humidity_pct')} %\n"
        f"light {before_sensors.get('light_lux')} -> {after_sensors.get('light_lux')} % | "
        f"smoke {before_sensors.get('smoke_pct')} -> {after_sensors.get('smoke_pct')} %\n"
        f"window={after_actuators.get('window_pct')}% "
        f"fan={after_actuators.get('fan_pct')}% "
        f"light={after_actuators.get('light_pct')}%"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard v2.0 多轮闭环 Agent")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=1883)
    parser.add_argument("--username", default="")
    parser.add_argument("--password", default="")
    parser.add_argument("--goal", required=True, help="例如：打开窗户并降低温度")
    parser.add_argument("--timeout", type=float, default=8.0)
    parser.add_argument("--settle", type=float, default=2.0, help="ACK 后等待环境响应秒数")
    parser.add_argument("--max-rounds", type=int, default=2, help="最大闭环复测轮数")
    parser.add_argument("--no-storage", action="store_true", help="禁用本地 SQLite 审计写入")
    args = parser.parse_args()

    client = MqttClient(
        args.host,
        args.port,
        username=args.username,
        password=args.password,
    )
    storage = None if args.no_storage else LabGuardStorage()
    agent = LabGuardAgent(client, storage=storage, llm_config=LlmConfig.from_env())
    try:
        agent.connect()
        result = agent.execute_goal(
            args.goal,
            timeout=args.timeout,
            settle_seconds=args.settle,
            max_rounds=args.max_rounds,
        )
        print(describe_result(result))
        if agent.events:
            print(f"events={json.dumps(agent.events[-3:], ensure_ascii=False)}")
        return 0
    except (OSError, TimeoutError, RuntimeError, ValueError) as exc:
        print(f"Agent 失败: {exc}", file=sys.stderr)
        return 1
    finally:
        client.close()


if __name__ == "__main__":
    raise SystemExit(main())
