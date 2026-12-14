"""LabGuard laya 推理服务。

把 LabGuard 的状态文本送进 laya 的 typed decision，返回 action / confidence / degrade_risk，
供 Java 侧 LayaClient 调用。

两种模式：
  py -3 server.py --mock     # 不加载模型，用关键词规则返回，用于联调链路
  py -3 server.py            # 加载本地 laya 模型（需要 pip install laya torch transformers）

环境变量：
  LAYA_MODEL_DIR  本地模型目录，默认 D:\\develop\\explore\\laya\\models\\laya-en
  LAYA_PORT       监听端口，默认 8765
"""

import argparse
import json
import os
import pathlib
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPO_MODEL_DIR = pathlib.Path(__file__).resolve().parent / "models" / "labguard-laya"
FALLBACK_MODEL_DIR = r"D:\develop\explore\laya\models\laya-en"
DEFAULT_MODEL_DIR = str(REPO_MODEL_DIR) if REPO_MODEL_DIR.exists() else FALLBACK_MODEL_DIR

QUESTIONS = {
    "action": {
        "type": "choice",
        "instructions": "根据实验室环境状态文本，判断边缘侧下一步动作。",
        "criteria": {
            "noop": "环境在目标区间内，保持观察即可",
            "act": "环境明显偏离目标或存在安全风险，需要本地立即处理",
            "escalate": "信息不足或情况不确定，需要升级到云端大模型复核",
        },
    },
    "risk": {
        "type": "score",
        "instructions": "环境退化风险有多高？",
        "criteria": ["正常", "轻度偏离", "明显退化", "危险"],
    },
}

_agent = None


def load_agent(model_dir, threads=0):
    import torch
    from laya import Agent  # 延迟导入，mock 模式不需要 torch

    if threads > 0:
        torch.set_num_threads(threads)
        print(f"[laya] torch cpu threads={torch.get_num_threads()}", flush=True)
    print(f"[laya] loading model from {model_dir}", flush=True)
    return Agent(model_dir, device=os.environ.get("LAYA_DEVICE", "cpu"))


def predict_real(state_text):
    import torch

    with torch.inference_mode():
        result = _agent.predict(state_text, QUESTIONS)
    answers = result.get("answers", {})
    action = answers.get("action", {}).get("choice", "escalate")
    # confidence 口径与训练评估（evaluate.py softmax 最大值）保持一致；
    # laya Agent 的 probabilities 已带温度校准，取最大概率即可
    action_probs = answers.get("action", {}).get("probabilities") or {}
    if action_probs:
        confidence = max(float(v) for v in action_probs.values())
    else:
        confidence = float(answers.get("action", {}).get("confidence", 0.5))
    risk_raw = answers.get("risk", {})
    risk_value = risk_raw.get("score", risk_raw.get("choice", 0.5))
    try:
        risk = float(risk_value)
        if risk > 1.0:
            risk = risk / 3.0
    except (TypeError, ValueError):
        risk = 1.0 - confidence
    return {
        "action": str(action).upper(),
        "confidence": max(0.0, min(1.0, confidence)),
        "degrade_risk": max(0.0, min(1.0, risk)),
    }


def predict_mock(state_text):
    text = state_text or ""
    if "超限" in text or "危险" in text:
        return {"action": "ACT", "confidence": 0.92, "degrade_risk": 0.95}
    if "缺失" in text or "接近阈值" in text:
        return {"action": "ESCALATE", "confidence": 0.45, "degrade_risk": 0.55}
    if "偏差 +0.00" in text and "正常" in text:
        return {"action": "NOOP", "confidence": 0.90, "degrade_risk": 0.05}
    return {"action": "ESCALATE", "confidence": 0.55, "degrade_risk": 0.40}


class Handler(BaseHTTPRequestHandler):
    def _send(self, code, body):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {"status": "ok", "mode": "mock" if ARGS.mock else "model"})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/predict":
            self._send(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length) or b"{}")
            state_text = body.get("state_text", "")
            result = predict_mock(state_text) if ARGS.mock else predict_real(state_text)
            self._send(200, result)
        except Exception as exc:  # 推理失败要显式返回，Java 侧会回退规则
            import traceback
            traceback.print_exc()
            self._send(500, {"error": str(exc)})

    def log_message(self, fmt, *args):
        sys.stderr.write("[laya] " + fmt % args + "\n")


def main():
    global ARGS, _agent
    parser = argparse.ArgumentParser()
    parser.add_argument("--mock", action="store_true", help="不加载模型，使用关键词规则")
    parser.add_argument("--port", type=int, default=int(os.environ.get("LAYA_PORT", "8765")))
    parser.add_argument("--threads", type=int, default=int(os.environ.get("LAYA_THREADS", str(min(8, os.cpu_count() or 4)))))
    ARGS = parser.parse_args()

    if not ARGS.mock:
        model_dir = os.environ.get("LAYA_MODEL_DIR", DEFAULT_MODEL_DIR)
        _agent = load_agent(model_dir, threads=ARGS.threads)

    server = ThreadingHTTPServer(("127.0.0.1", ARGS.port), Handler)
    print(f"[laya] listening on http://127.0.0.1:{ARGS.port} mock={ARGS.mock}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
