"""LabGuard 协议校验、安全联锁与 Agent 规划器单元测试。"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent / "server"
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from agent import RunResult, describe_result, plan_from_goal
from protocol import (
    TelemetrySample,
    is_valid_command_id,
    make_set_command,
    make_stop_command,
    validate_targets,
)
from safety import check_safety_interlock, guard_outgoing_targets

CURRENT_REAL = {
    "seq": 10,
    "sensors": {
        "temp_c": 29.5,
        "humidity_pct": 68.0,
        "light_lux": 35,
        "smoke_pct": 27,
    },
    "actuators": {
        "window_pct": 0,
        "fan_pct": 0,
        "light_pct": 0,
    },
    "safety": "ok",
}


class ProtocolAndAgentTests(unittest.TestCase):
    def test_command_id_validation(self) -> None:
        self.assertTrue(is_valid_command_id("cmd-2026_01"))
        self.assertFalse(is_valid_command_id(""))
        self.assertFalse(is_valid_command_id("bad id with spaces"))
        self.assertFalse(is_valid_command_id("x" * 33))

    def test_ventilation_and_cooling(self) -> None:
        targets = plan_from_goal("打开窗户并降低温度", CURRENT_REAL)
        self.assertEqual(targets["window_pct"], 70)
        self.assertEqual(targets["fan_pct"], 60)
        self.assertEqual(targets["light_pct"], 0)

    def test_numeric_targets_override_keywords(self) -> None:
        targets = plan_from_goal("风扇调到45%，窗户设为80，灯光调到35", CURRENT_REAL)
        self.assertEqual(targets["fan_pct"], 45)
        self.assertEqual(targets["window_pct"], 80)
        self.assertEqual(targets["light_pct"], 35)

    def test_target_temperature_parsing(self) -> None:
        targets = plan_from_goal("降温到22度", CURRENT_REAL)
        self.assertGreaterEqual(targets["window_pct"], 80)
        self.assertGreaterEqual(targets["fan_pct"], 80)

    def test_dehumidify_and_smoke_vent(self) -> None:
        dehum = plan_from_goal("太潮湿了帮我除湿", CURRENT_REAL)
        self.assertGreaterEqual(dehum["window_pct"], 75)
        self.assertGreaterEqual(dehum["fan_pct"], 65)

        smoke = plan_from_goal("紧急排烟", CURRENT_REAL)
        self.assertEqual(smoke["window_pct"], 100)
        self.assertEqual(smoke["fan_pct"], 100)

    def test_invalid_range_and_type_rejected(self) -> None:
        with self.assertRaises(ValueError):
            validate_targets(101, 20, 0)
        with self.assertRaises(ValueError):
            validate_targets(-1, 20, 0)
        with self.assertRaises(ValueError):
            validate_targets(True, 20, 0)  # type: ignore[arg-type]

    def test_commands_and_description(self) -> None:
        cmd = make_set_command("cmd-test", {"window_pct": 50, "fan_pct": 60, "light_pct": 10})
        self.assertEqual(cmd["op"], "set")
        self.assertEqual(cmd["window_pct"], 50)
        stop = make_stop_command("stop-1")
        self.assertEqual(stop["op"], "stop")

        after = {
            **CURRENT_REAL,
            "seq": 11,
            "sensors": {**CURRENT_REAL["sensors"], "temp_c": 28.4},
            "actuators": {"window_pct": 70, "fan_pct": 60, "light_pct": 0},
        }
        res = RunResult("cmd-test", {"status": "applied"}, CURRENT_REAL, after)
        text = describe_result(res)
        self.assertIn("29.5 -> 28.4", text)
        self.assertIn("window=70%", text)

    def test_safety_interlock_hard_redlines(self) -> None:
        normal = TelemetrySample(1, 21.2, 41.0, 35, 27, 0, 0, 0, "ok")
        self.assertFalse(check_safety_interlock(normal).triggered)

        # 正常 MQ-2 底噪 27%~33% 绝不能误报
        air_noise = TelemetrySample(2, 21.5, 42.0, 35, 33, 0, 0, 0, "ok")
        self.assertFalse(check_safety_interlock(air_noise).triggered)

        # 烟雾 >= 50% 立即触发硬联锁
        smoke = TelemetrySample(3, 22.0, 41.0, 35, 52, 0, 0, 0, "ok")
        v_smoke = check_safety_interlock(smoke)
        self.assertTrue(v_smoke.triggered)
        self.assertEqual(v_smoke.code, "smoke_alert")
        self.assertTrue(v_smoke.notify_admin)

        # estop 必须阻断远程开启执行器
        estop = TelemetrySample(4, 21.0, 41.0, 35, 27, 0, 0, 0, "estop")
        v_estop = check_safety_interlock(estop)
        self.assertTrue(v_estop.block_remote_control)
        with self.assertRaises(RuntimeError):
            guard_outgoing_targets({"window_pct": 50, "fan_pct": 0, "light_pct": 0}, estop)


if __name__ == "__main__":
    unittest.main()
