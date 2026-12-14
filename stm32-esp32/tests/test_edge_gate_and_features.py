"""唯一化特征序列化（lab-telemetry-feature）与边缘不确定性门控（lab-env-assess）测试。"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent / "server"
DATASETS_DIR = Path(__file__).resolve().parent.parent / "datasets"
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from config import GateConfig
from edge_gate import EdgeGateEngine
from eval_pareto import evaluate_uncertainty_gate, load_labeled_csv
from features import build_state_text, extract_window_features
from protocol import TelemetrySample


class FeatureAndGateTests(unittest.TestCase):
    def test_unique_state_text_contains_four_principles(self) -> None:
        win = [
            TelemetrySample(1, 21.0, 41.0, 35, 27, 0, 0, 0, "ok"),
            TelemetrySample(2, 23.5, 42.0, 35, 28, 0, 0, 0, "ok"),
        ]
        text = build_state_text(win, task_goal="保持实验室恒温")
        self.assertIn("[LABGUARD_STATE v1]", text)
        self.assertIn("TASK: 保持实验室恒温", text)
        self.assertIn("TARGET_BAND:", text)
        self.assertIn("DEVIATION:", text)
        self.assertIn("TREND(2steps):", text)
        self.assertIn("ACTUATORS:", text)

        feat = extract_window_features(win)
        self.assertAlmostEqual(feat.delta_temp_c, 2.5, places=1)
        self.assertAlmostEqual(feat.dev_temp_c, 2.5, places=1)

    def test_normal_baseline_and_led_compensation_no_false_alarm(self) -> None:
        engine = EdgeGateEngine(config=GateConfig(escalate_cost=0.25))
        # 正常开启 70% LED 补光，LDR 从 35% 升至 60%，不应误报
        for i in range(6):
            s = TelemetrySample(i + 1, 21.3, 41.2, 60, 28, 0, 0, 70, "ok")
            res = engine.assess(s, now_sec=i * 5.0)
            self.assertEqual(res.decision, "keep")
            self.assertEqual(res.anomaly_type, "normal")

    def test_smoke_bypasses_debounce_immediately(self) -> None:
        engine = EdgeGateEngine(config=GateConfig(debounce_steps=5))
        s = TelemetrySample(1, 21.5, 41.0, 35, 55, 0, 0, 0, "ok")
        res = engine.assess(s, now_sec=0.0)
        self.assertEqual(res.decision, "escalate")
        self.assertEqual(res.urgency, "critical")
        self.assertTrue(res.notify_admin)

    def test_pareto_frontier_monotonicity_on_dataset(self) -> None:
        test_csv = DATASETS_DIR / "lab_test_labeled_1000.csv"
        self.assertTrue(test_csv.exists(), "请先运行 server/generate_dataset.py")
        data = load_labeled_csv(test_csv)
        low_cost = evaluate_uncertainty_gate(data, escalate_cost=0.05)
        high_cost = evaluate_uncertainty_gate(data, escalate_cost=0.80)
        # 升级成本越低，升级率应不低于高成本配置，且 F1 保持高位、误报率极低
        self.assertGreaterEqual(low_cost["escalation_rate"], high_cost["escalation_rate"])
        self.assertGreaterEqual(low_cost["f1"], 0.95)
        self.assertLessEqual(low_cost["false_positive_rate"], 0.02)

    def test_seasonal_drift_zero_false_positives(self) -> None:
        seasonal_csv = DATASETS_DIR / "lab_test_seasonal_500.csv"
        self.assertTrue(seasonal_csv.exists())
        data = load_labeled_csv(seasonal_csv)
        res = evaluate_uncertainty_gate(data, escalate_cost=0.25)
        self.assertLessEqual(res["false_positive_rate"], 0.01)


if __name__ == "__main__":
    unittest.main()
