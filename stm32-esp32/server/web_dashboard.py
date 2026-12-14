"""LabGuard v2.0 零外部依赖实时 Web 监控台与 REST API 服务。

功能：
- 实时展示温度、湿度、光照（LDR%）、烟雾（MQ-2%）、执行器进度与设备在线状态；
- 实时 SVG 趋势曲线（温湿度 + 光照烟雾）；
- 展示边缘不确定性门控（`lab-env-assess`）实时决策、不确定度与在线可调 `escalate_cost` 滑块；
- 支持自然语言 Agent 闭环目标下发、手动滑块控制、紧急停止（STOP）与演示故障注入；
- 展示持久化审计日志与安全事件流。
"""

from __future__ import annotations

import argparse
import json
import threading
import time
import uuid
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from agent import LabGuardAgent, describe_result
from config import GateConfig, LlmConfig
from edge_gate import EdgeGateEngine
from mqtt_client import MqttClient
from protocol import (
    ACK_TOPIC,
    COMMAND_TOPIC,
    ESP32_STATUS_TOPIC,
    EVENT_TOPIC,
    SIM_FAULT_TOPIC,
    STM32_STATUS_TOPIC,
    TELEMETRY_TOPIC,
    TelemetrySample,
    make_get_command,
    make_set_command,
    make_stop_command,
    new_command_id,
    to_compact_json,
)
from safety import guard_outgoing_targets
from storage import LabGuardStorage


class DashboardBackend:
    """后台维持 MQTT 订阅、边缘门控实时评估、热状态缓存与指令下发。"""

    def __init__(
        self,
        mqtt_host: str = "127.0.0.1",
        mqtt_port: int = 1883,
        username: str = "",
        password: str = "",
        storage: LabGuardStorage | None = None,
    ) -> None:
        self.mqtt_host = mqtt_host
        self.mqtt_port = mqtt_port
        self.username = username
        self.password = password
        self.storage = storage or LabGuardStorage()
        self.gate = EdgeGateEngine(config=GateConfig.from_env())
        self.lock = threading.RLock()
        self.latest_telemetry: dict[str, Any] | None = None
        self.latest_sample: TelemetrySample | None = None
        self.latest_assessment: dict[str, Any] | None = None
        self.statuses: dict[str, str] = {"esp32": "unknown", "stm32": "unknown"}
        self.mqtt_connected = False
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._pub_client: MqttClient | None = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)

    def _loop(self) -> None:
        client = MqttClient(
            self.mqtt_host,
            self.mqtt_port,
            client_id=f"labguard-web-{uuid.uuid4().hex[:8]}",
            username=self.username,
            password=self.password,
        )
        while not self._stop.is_set():
            try:
                client.connect()
                client.subscribe(
                    [TELEMETRY_TOPIC, EVENT_TOPIC, ACK_TOPIC, ESP32_STATUS_TOPIC, STM32_STATUS_TOPIC],
                    qos=1,
                )
                with self.lock:
                    self.mqtt_connected = True
                    self._pub_client = client
                client.publish(COMMAND_TOPIC, to_compact_json(make_get_command()), qos=1)
                while not self._stop.is_set():
                    msg = client.receive(timeout=0.4)
                    if msg is not None:
                        self._handle_msg(msg.topic, msg.payload)
                    client.maybe_ping()
            except (ConnectionError, OSError):
                with self.lock:
                    self.mqtt_connected = False
                    self._pub_client = None
                client.close()
                time.sleep(1.5)
        client.close()

    def _handle_msg(self, topic: str, raw: str) -> None:
        if topic == ESP32_STATUS_TOPIC:
            with self.lock:
                self.statuses["esp32"] = raw.strip()
            return
        if topic == STM32_STATUS_TOPIC:
            with self.lock:
                self.statuses["stm32"] = raw.strip()
            return
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            return
        if not isinstance(payload, dict):
            return

        if topic == TELEMETRY_TOPIC:
            try:
                sample = TelemetrySample.from_mqtt_dict(payload)
            except ValueError:
                return
            item = self.storage.record_telemetry(sample)
            assessment = self.gate.assess(sample)
            with self.lock:
                self.latest_telemetry = item
                self.latest_sample = sample
                self.latest_assessment = assessment.to_dict()
        elif topic == EVENT_TOPIC:
            self.storage.record_event(
                str(payload.get("code", "event")),
                str(payload.get("message", "")),
                str(payload.get("source", "stm32")),
            )

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "mqtt_connected": self.mqtt_connected,
                "statuses": dict(self.statuses),
                "latest": self.latest_telemetry,
                "assessment": self.latest_assessment,
                "gate_config": {
                    "escalate_cost": self.gate.config.escalate_cost,
                    "cost_wrong_act": self.gate.config.cost_wrong_act,
                    "baseline": {k: round(v, 2) for k, v in self.gate.baseline.items()},
                },
                "history": self.storage.get_recent_telemetry(60),
                "events": self.storage.get_recent_events(25),
                "decisions": self.storage.get_recent_decisions(25),
                "counts": self.storage.count_records(),
            }

    def run_goal(self, goal: str) -> dict[str, Any]:
        client = MqttClient(
            self.mqtt_host,
            self.mqtt_port,
            username=self.username,
            password=self.password,
        )
        agent = LabGuardAgent(client, storage=self.storage, llm_config=LlmConfig.from_env())
        try:
            agent.connect()
            result = agent.execute_goal(goal, timeout=8.0, settle_seconds=1.5, max_rounds=2)
            return {
                "ok": True,
                "command_id": result.command_id,
                "planner": result.planner,
                "rounds": result.rounds,
                "converged": result.converged,
                "summary": describe_result(result),
            }
        finally:
            client.close()

    def manual_set(self, window_pct: int, fan_pct: int, light_pct: int) -> dict[str, Any]:
        with self.lock:
            safe = guard_outgoing_targets(
                {"window_pct": window_pct, "fan_pct": fan_pct, "light_pct": light_pct},
                self.latest_sample,
            )
            client = self._pub_client
        if client is None:
            raise RuntimeError("MQTT 尚未连接")
        cid = new_command_id("web")
        client.publish(COMMAND_TOPIC, to_compact_json(make_set_command(cid, safe)), qos=1)
        return {"ok": True, "command_id": cid, "targets": safe}

    def send_stop(self) -> dict[str, Any]:
        with self.lock:
            client = self._pub_client
        if client is None:
            raise RuntimeError("MQTT 尚未连接")
        cid = new_command_id("stop")
        client.publish(COMMAND_TOPIC, to_compact_json(make_stop_command(cid)), qos=1)
        return {"ok": True, "command_id": cid}

    def inject_fault(self, fault: str) -> dict[str, Any]:
        with self.lock:
            client = self._pub_client
        if client is None:
            raise RuntimeError("MQTT 尚未连接")
        client.publish(SIM_FAULT_TOPIC, to_compact_json({"fault": fault}), qos=1)
        return {"ok": True, "fault": fault}

    def set_gate_cost(self, escalate_cost: float) -> dict[str, Any]:
        clamped = max(0.02, min(0.95, float(escalate_cost)))
        with self.lock:
            self.gate.update_config(escalate_cost=clamped)
        return {"ok": True, "escalate_cost": clamped}


DASHBOARD_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>LabGuard v2.0 智能实验室环境监控与端云门控台</title>
<style>
  :root {
    --bg: #0b1220; --panel: #131d33; --border: #233354;
    --text: #e6eefc; --muted: #8ea2c8; --accent: #38bdf8;
    --ok: #22c55e; --warn: #f59e0b; --danger: #ef4444;
  }
  * { box-sizing: border-box; font-family: "Segoe UI", "Microsoft YaHei", sans-serif; }
  body { margin: 0; background: var(--bg); color: var(--text); padding: 18px; }
  header { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 16px; }
  h1 { margin: 0; font-size: 20px; letter-spacing: .5px; }
  .badges { display: flex; gap: 8px; flex-wrap: wrap; }
  .badge { padding: 4px 10px; border-radius: 999px; font-size: 12px; border: 1px solid var(--border); background: var(--panel); }
  .badge.on { border-color: var(--ok); color: var(--ok); }
  .badge.off { border-color: var(--danger); color: var(--danger); }
  .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 12px; margin-bottom: 14px; }
  .card { background: var(--panel); border: 1px solid var(--border); border-radius: 12px; padding: 14px; }
  .label { color: var(--muted); font-size: 12px; margin-bottom: 6px; }
  .val { font-size: 28px; font-weight: 700; }
  .sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
  .two-col { display: grid; grid-template-columns: 1.4fr 1fr; gap: 14px; margin-bottom: 14px; }
  @media (max-width: 960px) { .two-col { grid-template-columns: 1fr; } }
  .row { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
  input[type=text] { flex: 1; min-width: 200px; background: #0d1629; border: 1px solid var(--border); color: var(--text); padding: 9px 12px; border-radius: 8px; }
  button { background: #1d4ed8; color: #fff; border: none; padding: 9px 14px; border-radius: 8px; cursor: pointer; font-weight: 600; }
  button:hover { filter: brightness(1.12); }
  button.danger { background: #b91c1c; }
  button.warn { background: #b45309; }
  button.ghost { background: #1e293b; border: 1px solid var(--border); }
  .slider-row { display: grid; grid-template-columns: 80px 1fr 48px; gap: 8px; align-items: center; margin: 8px 0; font-size: 13px; }
  svg { width: 100%; height: 170px; background: #0c1527; border-radius: 8px; border: 1px solid var(--border); }
  pre { background: #0c1527; border: 1px solid var(--border); border-radius: 8px; padding: 10px; font-size: 12px; max-height: 190px; overflow: auto; margin: 8px 0 0; white-space: pre-wrap; }
  .log-list { max-height: 200px; overflow: auto; font-size: 12px; }
  .log-item { padding: 6px 0; border-bottom: 1px solid #1c2a46; }
  .pill { display: inline-block; padding: 2px 7px; border-radius: 6px; font-size: 11px; margin-right: 6px; font-weight: 700; }
  .pill.keep { background: #14532d; color: #86efac; }
  .pill.local_act { background: #78350f; color: #fde68a; }
  .pill.escalate { background: #7f1d1d; color: #fecaca; }
</style>
</head>
<body>
<header>
  <h1>LabGuard v2.0 智能实验室环境监控与端云门控台</h1>
  <div class="badges">
    <span id="b-mqtt" class="badge">MQTT: --</span>
    <span id="b-esp" class="badge">ESP32: --</span>
    <span id="b-stm" class="badge">STM32: --</span>
    <span id="b-safe" class="badge">SAFETY: --</span>
  </div>
</header>

<section class="grid">
  <div class="card"><div class="label">温度 (AHT20)</div><div class="val" id="v-temp">--</div><div class="sub" id="s-temp">基线: --</div></div>
  <div class="card"><div class="label">相对湿度 (AHT20)</div><div class="val" id="v-hum">--</div><div class="sub" id="s-hum">基线: --</div></div>
  <div class="card"><div class="label">环境光照 (PA4 LDR)</div><div class="val" id="v-light">--</div><div class="sub" id="s-light">LED 占空比: --</div></div>
  <div class="card"><div class="label">烟雾浓度 (PA3 MQ-2)</div><div class="val" id="v-smoke">--</div><div class="sub">硬报警线 >=50% / 解除 &lt;40%</div></div>
  <div class="card"><div class="label">执行器当前开度</div><div class="val" style="font-size:20px" id="v-act">W:0 F:0 L:0</div><div class="sub" id="s-seq">SEQ: --</div></div>
</section>

<section class="two-col">
  <div class="card">
    <div class="label">实时温湿度与烟雾趋势（最近 60 帧）</div>
    <svg id="chart" viewBox="0 0 600 170"></svg>
    <div class="sub" style="margin-top:6px">
      <span style="color:#38bdf8">● 温度(℃)</span> &nbsp;
      <span style="color:#22c55e">● 湿度(%)</span> &nbsp;
      <span style="color:#ef4444">● 烟雾(%)</span>
    </div>
  </div>
  <div class="card">
    <div class="label">边缘不确定性感知门控（Skill: lab-env-assess）</div>
    <div id="gate-summary" style="margin:6px 0;font-size:14px">等待遥测...</div>
    <div class="slider-row">
      <span>升级成本</span>
      <input type="range" id="r-cost" min="5" max="90" value="25" onchange="updateGateCost(this.value/100)">
      <span id="v-cost">0.25</span>
    </div>
    <div class="sub">调低 <code>escalate_cost</code> 提高保守度（更高升级率）；调高则优先边缘自治。</div>
    <pre id="state-text">等待唯一化状态文本 build_state_text() ...</pre>
  </div>
</section>

<section class="two-col">
  <div class="card">
    <div class="label">自然语言闭环 Agent 控制</div>
    <div class="row">
      <input type="text" id="goal-input" value="打开窗户并降低温度" placeholder="如：打开窗户并降低温度 / 除湿 / 打开照明 / 降温到22度">
      <button onclick="runGoal()">执行闭环</button>
      <button class="danger" onclick="sendStop()">紧急停止</button>
    </div>
    <pre id="agent-out">尚未执行 Agent 任务</pre>
    <div class="label" style="margin-top:12px">演示故障注入（仅连接模拟器时生效）</div>
    <div class="row">
      <button class="warn" onclick="inject('heat')">注入高温</button>
      <button class="warn" onclick="inject('humidity')">注入高湿</button>
      <button class="warn" onclick="inject('dark')">注入骤暗</button>
      <button class="danger" onclick="inject('smoke')">注入烟雾(&gt;=50%)</button>
      <button class="danger" onclick="inject('estop')">触发急停</button>
      <button class="ghost" onclick="inject('reset')">恢复常态</button>
    </div>
  </div>

  <div class="card">
    <div class="label">手动执行器绝对目标控制</div>
    <div class="slider-row"><span>窗户舵机</span><input type="range" id="s-w" min="0" max="100" value="0" oninput="el('n-w').textContent=this.value+'%'"><span id="n-w">0%</span></div>
    <div class="slider-row"><span>TB6612风扇</span><input type="range" id="s-f" min="0" max="100" value="0" oninput="el('n-f').textContent=this.value+'%'"><span id="n-f">0%</span></div>
    <div class="slider-row"><span>LED 照明</span><input type="range" id="s-l" min="0" max="100" value="0" oninput="el('n-l').textContent=this.value+'%'"><span id="n-l">0%</span></div>
    <button onclick="manualSet()">下发目标 (QoS 1)</button>
    <div class="label" style="margin-top:12px">最近安全事件与决策审计</div>
    <div class="log-list" id="logs"></div>
  </div>
</section>

<script>
const el = id => document.getElementById(id);
function setBadge(id, text, ok) {
  const b = el(id); b.textContent = text;
  b.className = 'badge ' + (ok ? 'on' : 'off');
}
function polyline(arr, minV, maxV, color) {
  if (arr.length < 2) return '';
  const pts = arr.map((v, i) => {
    const x = 10 + (i / (arr.length - 1)) * 580;
    const y = 155 - ((Math.max(minV, Math.min(maxV, v)) - minV) / (maxV - minV)) * 140;
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  }).join(' ');
  return `<polyline fill="none" stroke="${color}" stroke-width="2" points="${pts}"/>`;
}
async function poll() {
  try {
    const r = await fetch('/api/state');
    const d = await r.json();
    setBadge('b-mqtt', 'MQTT: ' + (d.mqtt_connected ? 'ONLINE' : 'OFFLINE'), d.mqtt_connected);
    setBadge('b-esp', 'ESP32: ' + d.statuses.esp32.toUpperCase(), d.statuses.esp32 === 'online');
    setBadge('b-stm', 'STM32: ' + d.statuses.stm32.toUpperCase(), d.statuses.stm32 === 'online');
    const cur = d.latest;
    if (cur) {
      setBadge('b-safe', 'SAFETY: ' + cur.safety.toUpperCase(), cur.safety === 'ok');
      el('v-temp').textContent = cur.temp_c.toFixed(1) + ' ℃';
      el('v-hum').textContent = cur.humidity_pct.toFixed(1) + ' %';
      el('v-light').textContent = cur.light_lux + ' %';
      el('v-smoke').textContent = cur.smoke_pct + ' %';
      el('v-smoke').style.color = cur.smoke_pct >= 50 ? '#ef4444' : '#e6eefc';
      el('v-act').textContent = `W:${cur.window_pct}% F:${cur.fan_pct}% L:${cur.light_pct}%`;
      el('s-seq').textContent = `SEQ: ${cur.seq} | 来源: ${cur.source}`;
      el('s-light').textContent = `LED 占空比: ${cur.light_pct}%`;
    }
    if (d.gate_config && d.gate_config.baseline) {
      el('s-temp').textContent = `动态基线: ${d.gate_config.baseline.temp_c} ℃`;
      el('s-hum').textContent = `动态基线: ${d.gate_config.baseline.humidity_pct} %`;
      el('v-cost').textContent = Number(d.gate_config.escalate_cost).toFixed(2);
    }
    if (d.assessment) {
      const a = d.assessment;
      el('gate-summary').innerHTML =
        `<span class="pill ${a.decision}">${a.decision.toUpperCase()}</span>` +
        `类型: <b>${a.anomaly_type}</b> | 风险分: <b>${a.anomaly_score}</b> | 不确定度: <b>${a.uncertainty}</b><br>` +
        `<span style="color:#94a3b8;font-size:12px">${a.reason}</span>`;
      el('state-text').textContent = a.state_text;
    }
    const hist = d.history || [];
    el('chart').innerHTML =
      polyline(hist.map(x => x.temp_c), 10, 45, '#38bdf8') +
      polyline(hist.map(x => x.humidity_pct), 0, 100, '#22c55e') +
      polyline(hist.map(x => x.smoke_pct), 0, 100, '#ef4444');

    const items = [];
    (d.events || []).slice(-8).reverse().forEach(e =>
      items.push(`<div class="log-item">[EVT ${e.ts}] <b>${e.code}</b>: ${e.message}</div>`)
    );
    (d.decisions || []).slice(-8).reverse().forEach(c =>
      items.push(`<div class="log-item">[CMD ${c.ts}] <b>${c.goal}</b> (${c.planner}) -> ${c.ack_status}</div>`)
    );
    el('logs').innerHTML = items.join('') || '<div class="sub">暂无日志</div>';
  } catch (e) {}
}
async function postJson(url, body) {
  const r = await fetch(url, { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify(body) });
  return await r.json();
}
async function runGoal() {
  el('agent-out').textContent = '正在执行闭环规划与物理复测...';
  const res = await postJson('/api/goal', { goal: el('goal-input').value });
  el('agent-out').textContent = res.ok ? res.summary : ('失败: ' + res.error);
}
async function manualSet() {
  await postJson('/api/set', { window_pct: +el('s-w').value, fan_pct: +el('s-f').value, light_pct: +el('s-l').value });
}
async function sendStop() {
  const res = await postJson('/api/stop', {});
  el('agent-out').textContent = res.ok ? ('已发送紧急停止 STOP: ' + res.command_id) : res.error;
}
async function inject(fault) {
  await postJson('/api/fault', { fault });
  poll();
}
async function updateGateCost(val) {
  el('v-cost').textContent = Number(val).toFixed(2);
  await postJson('/api/gate-config', { escalate_cost: Number(val) });
}
poll();
setInterval(poll, 1200);
</script>
</body>
</html>
"""


def make_handler(backend: DashboardBackend):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: object) -> None:
            return

        def _send_json(self, obj: dict[str, Any], status: int = HTTPStatus.OK) -> None:
            data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b"{}"
            return json.loads(raw.decode("utf-8"))

        def do_GET(self) -> None:
            if self.path in ("/", "/index.html"):
                body = DASHBOARD_HTML.encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path == "/api/state":
                self._send_json(backend.snapshot())
                return
            self._send_json({"ok": False, "error": "not_found"}, HTTPStatus.NOT_FOUND)

        def do_POST(self) -> None:
            try:
                body = self._read_json()
                if self.path == "/api/goal":
                    self._send_json(backend.run_goal(str(body.get("goal", ""))))
                elif self.path == "/api/set":
                    self._send_json(
                        backend.manual_set(
                            int(body.get("window_pct", 0)),
                            int(body.get("fan_pct", 0)),
                            int(body.get("light_pct", 0)),
                        )
                    )
                elif self.path == "/api/stop":
                    self._send_json(backend.send_stop())
                elif self.path == "/api/fault":
                    self._send_json(backend.inject_fault(str(body.get("fault", ""))))
                elif self.path == "/api/gate-config":
                    self._send_json(backend.set_gate_cost(float(body.get("escalate_cost", 0.25))))
                else:
                    self._send_json({"ok": False, "error": "not_found"}, HTTPStatus.NOT_FOUND)
            except Exception as exc:
                self._send_json({"ok": False, "error": str(exc)}, HTTPStatus.BAD_REQUEST)

    return Handler


def main() -> int:
    parser = argparse.ArgumentParser(description="LabGuard v2.0 实时 Web 监控台")
    parser.add_argument("--mqtt-host", default="127.0.0.1")
    parser.add_argument("--mqtt-port", type=int, default=1883)
    parser.add_argument("--username", default="")
    parser.add_argument("--password", default="")
    parser.add_argument("--web-host", default="127.0.0.1")
    parser.add_argument("--web-port", type=int, default=8080)
    args = parser.parse_args()

    backend = DashboardBackend(
        mqtt_host=args.mqtt_host,
        mqtt_port=args.mqtt_port,
        username=args.username,
        password=args.password,
    )
    backend.start()
    server = ThreadingHTTPServer((args.web_host, args.web_port), make_handler(backend))
    print(f"LabGuard Web 监控台已启动: http://{args.web_host}:{args.web_port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nWeb 监控台已停止")
    finally:
        backend.stop()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
