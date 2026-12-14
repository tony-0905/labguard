"""端到端真实 Socket 集成测试：Local Broker + Simulator + Agent + Storage + Web API。"""

from __future__ import annotations

import json
import sys
import tempfile
import threading
import time
import unittest
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parent.parent / "server"
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from agent import LabGuardAgent
from local_broker import BrokerServer
from mqtt_client import MqttClient
from protocol import SIM_FAULT_TOPIC, to_compact_json
from simulator import SimulatorRunner
from storage import LabGuardStorage
from web_dashboard import DashboardBackend, make_handler


class EndToEndLoopTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.storage = LabGuardStorage(data_dir=self.tmpdir.name)
        # 端口 0 由操作系统分配空闲临时端口，杜绝测试冲突
        self.broker = BrokerServer(("127.0.0.1", 0), quiet=True)
        self.mqtt_port = self.broker.server_address[1]
        self.broker_thread = threading.Thread(target=self.broker.serve_forever, daemon=True)
        self.broker_thread.start()

        self.sim = SimulatorRunner(
            host="127.0.0.1",
            port=self.mqtt_port,
            profile="hot_lab",
            telemetry_interval=0.4,
            quiet=True,
        )
        self.sim.start()

    def tearDown(self) -> None:
        self.sim.stop()
        self.broker.shutdown()
        self.broker.server_close()
        self.tmpdir.cleanup()

    def test_full_closed_loop_cooling_and_audit(self) -> None:
        client = MqttClient("127.0.0.1", self.mqtt_port)
        agent = LabGuardAgent(client, storage=self.storage)
        try:
            agent.connect()
            result = agent.execute_goal("打开窗户并降低温度", timeout=6.0, settle_seconds=1.0)
            self.assertEqual(result.ack["status"], "applied")
            self.assertGreater(int(result.after["seq"]), int(result.before["seq"]))
            self.assertLess(
                float(result.after["sensors"]["temp_c"]),
                float(result.before["sensors"]["temp_c"]),
            )
            self.assertEqual(result.after["actuators"]["window_pct"], 70)
            self.assertEqual(result.after["actuators"]["fan_pct"], 60)

            counts = self.storage.count_records()
            self.assertGreaterEqual(counts["commands"], 1)
            self.assertGreaterEqual(counts["telemetry"], 2)
        finally:
            client.close()

    def test_estop_blocks_agent_and_stop_works(self) -> None:
        client = MqttClient("127.0.0.1", self.mqtt_port)
        agent = LabGuardAgent(client, storage=self.storage)
        try:
            agent.connect()
            # 通过模拟器故障注入触发硬件急停
            client.publish(SIM_FAULT_TOPIC, to_compact_json({"fault": "estop"}), qos=1)
            time.sleep(0.5)
            with self.assertRaises(RuntimeError):
                agent.execute_goal("打开照明", timeout=5.0, settle_seconds=0.5)

            # STOP 指令仍然可正常收到 ACK
            stop_ack = agent.send_stop(timeout=5.0)
            self.assertEqual(stop_ack["status"], "applied")

            # 恢复常态后 Agent 再次可用
            client.publish(SIM_FAULT_TOPIC, to_compact_json({"fault": "reset"}), qos=1)
            time.sleep(0.5)
            res = agent.execute_goal("打开照明", timeout=5.0, settle_seconds=0.6)
            self.assertEqual(res.after["actuators"]["light_pct"], 80)
        finally:
            client.close()

    def test_web_dashboard_api_snapshot_and_gate_tuning(self) -> None:
        backend = DashboardBackend(
            mqtt_host="127.0.0.1",
            mqtt_port=self.mqtt_port,
            storage=self.storage,
        )
        backend.start()
        web = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(backend))
        web_port = web.server_address[1]
        web_thread = threading.Thread(target=web.serve_forever, daemon=True)
        web_thread.start()
        try:
            time.sleep(0.8)
            with urllib.request.urlopen(f"http://127.0.0.1:{web_port}/api/state", timeout=3.0) as resp:
                snap = json.loads(resp.read().decode("utf-8"))
            self.assertTrue(snap["mqtt_connected"])
            self.assertIsNotNone(snap["latest"])
            self.assertIsNotNone(snap["assessment"])

            req = urllib.request.Request(
                f"http://127.0.0.1:{web_port}/api/gate-config",
                data=json.dumps({"escalate_cost": 0.42}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=3.0) as resp:
                updated = json.loads(resp.read().decode("utf-8"))
            self.assertAlmostEqual(updated["escalate_cost"], 0.42, places=2)
        finally:
            web.shutdown()
            web.server_close()
            backend.stop()


if __name__ == "__main__":
    unittest.main()
