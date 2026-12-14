"""LabGuard v2.0 一键全链路无硬件演示启动器。

单条命令拉起：
1. 本地 MQTT 3.1.1 Broker（127.0.0.1:1883）
2. 硬件对齐模拟器（支持热室演示或常态演示）
3. 实时 Web 监控台（http://127.0.0.1:8080）
4. 可选自动执行一次完整 Agent 闭环演示并打印结果
"""

from __future__ import annotations

import argparse
import threading
import time
from http.server import ThreadingHTTPServer

from agent import LabGuardAgent, describe_result
from local_broker import BrokerServer
from mqtt_client import MqttClient
from simulator import SimulatorRunner
from storage import LabGuardStorage
from web_dashboard import DashboardBackend, make_handler


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard v2.0 一键全链路演示")
    parser.add_argument("--mqtt-port", type=int, default=1883)
    parser.add_argument("--web-port", type=int, default=8080)
    parser.add_argument("--profile", choices=["real", "hot_lab"], default="hot_lab")
    parser.add_argument("--goal", default="打开窗户并降低温度", help="启动后自动演示一次 Agent 目标")
    parser.add_argument("--once", action="store_true", help="执行完一次自动演示后立即退出")
    args = parser.parse_args()

    broker = BrokerServer(("127.0.0.1", args.mqtt_port), quiet=True)
    broker_thread = threading.Thread(target=broker.serve_forever, daemon=True)
    broker_thread.start()
    print(f"[1/3] 本地 MQTT Broker 已启动 -> 127.0.0.1:{args.mqtt_port}")

    sim = SimulatorRunner(
        host="127.0.0.1",
        port=args.mqtt_port,
        profile=args.profile,
        telemetry_interval=1.0,
        quiet=True,
    )
    sim.start()
    print(f"[2/3] 物理模拟器已就绪 (profile={args.profile})")

    storage = LabGuardStorage()
    backend = DashboardBackend(mqtt_host="127.0.0.1", mqtt_port=args.mqtt_port, storage=storage)
    backend.start()
    web = ThreadingHTTPServer(("127.0.0.1", args.web_port), make_handler(backend))
    web_thread = threading.Thread(target=web.serve_forever, daemon=True)
    web_thread.start()
    print(f"[3/3] 实时 Web 监控台已启动 -> http://127.0.0.1:{args.web_port}")

    time.sleep(0.8)
    if args.goal:
        print(f"\n>>> 自动执行闭环演示目标：{args.goal}")
        client = MqttClient("127.0.0.1", args.mqtt_port)
        agent = LabGuardAgent(client, storage=storage)
        try:
            agent.connect()
            res = agent.execute_goal(args.goal, timeout=8.0, settle_seconds=1.5)
            print(describe_result(res))
        finally:
            client.close()

    if args.once:
        web.shutdown()
        backend.stop()
        sim.stop()
        broker.shutdown()
        return 0

    print("\n系统持续运行中，请在浏览器打开上述地址交互体验（按 Ctrl+C 停止全部服务）...")
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        print("\n正在关闭全部演示服务...")
    finally:
        web.shutdown()
        backend.stop()
        sim.stop()
        broker.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
