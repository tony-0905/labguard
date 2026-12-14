"""用验证集拟合 laya 的温度校准（支持 CUDA GPU 加速 + 置信度感知软目标对齐）。"""

import argparse
import contextlib
import json
import math
import pathlib
import sys

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
ROOT = SCRIPT_DIR.parent
for candidate in (SCRIPT_DIR, ROOT):
    if (candidate / "laya").is_dir() and str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

import torch
from safetensors.torch import load_file
from transformers import AutoTokenizer

from laya.agent import _fix_tokenizer_config
from laya.common import build_model, build_sequence, render_options, QTYPES

DEFAULT_MODEL = ROOT / "laya-service" / "models" / "labguard-laya"
DEFAULT_DATA = ROOT / "laya-service" / "data" / "labguard_val.jsonl"

ACTION_KEYS = ["noop", "act", "escalate"]
RISK_CENTERS = (0.125, 0.375, 0.625, 0.875)
QUESTIONS = {
    "action": {
        "t": "choice",
        "ins": "根据实验室环境状态文本，判断边缘侧下一步动作。",
        "crit": {
            "noop": "环境在目标区间内，保持观察即可",
            "act": "环境明显偏离目标或存在安全风险，需要本地立即处理",
            "escalate": "信息不足或情况不确定，需要升级到云端大模型复核",
        },
    },
    "risk": {
        "t": "score",
        "ins": "环境退化风险有多高？",
        "crit": ["正常", "轻度偏离", "明显退化", "危险"],
    },
}


def clamp(v, lo, hi):
    return max(lo, min(hi, v))


def soft_target(sample):
    act_str = str(sample.get("action", "escalate")).lower()
    index = ACTION_KEYS.index(act_str) if act_str in ACTION_KEYS else 2
    raw_conf = sample.get("confidence")
    conf = float(0.55 if (raw_conf is None and index == 2) else (0.90 if raw_conf is None else raw_conf))
    p_main = clamp(max(conf, 0.52), 0.52, 0.68) if index == 2 else clamp(conf, 0.78, 0.96)
    p_other = (1.0 - p_main) / 2.0
    action = [p_other, p_other, p_other]
    action[index] = p_main

    r = clamp(float(sample.get("degrade_risk", 0.0)), 0.0, 1.0)
    weights = [math.exp(-0.5 * ((r - c) / 0.16) ** 2) for c in RISK_CENTERS]
    total_w = sum(weights) or 1.0
    risk = [w / total_w for w in weights]
    return action, risk


def build_dataset(tokenizer, cfg, samples):
    items = []
    for sample in samples:
        action_target, risk_target = soft_target(sample)
        for name, question in QUESTIONS.items():
            seq, markers = build_sequence(tokenizer, sample["state_text"], question,
                                          cfg["max_len"], cfg["head_max_len"])
            k = len(render_options(question))
            if len(markers) != k:
                continue
            target = action_target if name == "action" else risk_target
            items.append({"ids": seq, "markers": markers, "question": name,
                          "qtype": QTYPES[question["t"]], "target": target})
    return items


def collate(items, pad_id):
    n = len(items)
    length = max(len(item["ids"]) for item in items)
    kmax = max(len(item["markers"]) for item in items)
    ids = torch.full((n, length), pad_id, dtype=torch.long)
    att = torch.zeros((n, length), dtype=torch.long)
    mpos = torch.zeros((n, kmax), dtype=torch.long)
    mmask = torch.zeros((n, kmax), dtype=torch.bool)
    target = torch.zeros((n, kmax), dtype=torch.float32)
    for i, item in enumerate(items):
        ids[i, :len(item["ids"])] = torch.tensor(item["ids"])
        att[i, :len(item["ids"])] = 1
        k = len(item["markers"])
        mpos[i, :k] = torch.tensor(item["markers"])
        mmask[i, :k] = True
        target[i, :len(item["target"])] = torch.tensor(item["target"])
    return {"input_ids": ids, "attention_mask": att, "marker_pos": mpos,
            "marker_mask": mmask, "target": target,
            "qtype": torch.tensor([it["qtype"] for it in items])}


def fit_temperature(logits, targets):
    z = torch.tensor(logits, dtype=torch.float32)
    t = torch.tensor(targets, dtype=torch.float32)
    log_temp = torch.zeros(1, requires_grad=True)
    opt = torch.optim.LBFGS([log_temp], lr=0.1, max_iter=100)

    def closure():
        opt.zero_grad()
        loss = -(t * torch.log_softmax(z / log_temp.exp(), -1)).sum(-1).mean()
        loss.backward()
        return loss

    opt.step(closure)
    return float(torch.clamp(log_temp.exp(), 0.2, 5.0).item())


def main():
    parser = argparse.ArgumentParser(description="LabGuard Laya 温度校准 (支持 CUDA/CPU)")
    parser.add_argument("--model-dir", default=str(DEFAULT_MODEL))
    parser.add_argument("--data", default=str(DEFAULT_DATA))
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--device", default="auto", choices=["auto", "cuda", "cpu"])
    args = parser.parse_args()

    device = ("cuda" if torch.cuda.is_available() else "cpu") if args.device == "auto" else args.device
    amp_dtype = (torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16) if device == "cuda" else None

    model_dir = pathlib.Path(args.model_dir)
    samples = [json.loads(line) for line in pathlib.Path(args.data).read_text(encoding="utf-8").splitlines() if line.strip()]
    _fix_tokenizer_config(str(model_dir))
    tokenizer = AutoTokenizer.from_pretrained(str(model_dir / "tokenizer"))
    cfg = json.loads((model_dir / "rl_agent_config.json").read_text(encoding="utf-8"))

    model = build_model(cfg, encoder_dir=str(model_dir / "encoder"))
    model.load_state_dict(load_file(str(model_dir / "model.safetensors")), strict=True)
    model.to(device)
    model.eval()

    items = build_dataset(tokenizer, cfg, samples)
    print(f"校准样本 {len(samples)} 条，序列 {len(items)} 条，设备 {device}", flush=True)

    collected = {qt: {"logits": [], "targets": []} for qt in (0, 1)}
    ctx = torch.amp.autocast(device_type="cuda", dtype=amp_dtype) if amp_dtype is not None else contextlib.nullcontext()
    with torch.inference_mode():
        for offset in range(0, len(items), args.batch_size):
            chunk = items[offset:offset + args.batch_size]
            batch = collate(chunk, tokenizer.pad_token_id)
            with ctx:
                logits, _ = model(
                    batch["input_ids"].to(device),
                    batch["attention_mask"].to(device),
                    batch["marker_pos"].to(device),
                    batch["marker_mask"].to(device),
                    batch["qtype"].to(device),
                )
            mask = batch["marker_mask"]
            logits = logits.float().cpu().masked_fill(~mask, -1e4)
            for i, item in enumerate(chunk):
                k = len(item["markers"])
                collected[item["qtype"]]["logits"].append(logits[i, :k].tolist())
                collected[item["qtype"]]["targets"].append(item["target"][:k])
            if offset % 160 == 0:
                print(f"  推理 {min(offset + args.batch_size, len(items))}/{len(items)}", flush=True)

    t_choice = fit_temperature(collected[0]["logits"], collected[0]["targets"])
    t_score = fit_temperature(collected[1]["logits"], collected[1]["targets"])
    print(f"拟合温度 choice={t_choice:.4f} score={t_score:.4f}", flush=True)

    old_temps = cfg.get("temperature", [1.0, 1.0, 1.0])
    t_noul = old_temps[2] if len(old_temps) > 2 else 1.0
    cfg["temperature"] = [t_choice, t_score, t_noul]
    by_options = cfg.setdefault("temperature_by_options", {})
    by_options["choice:2"] = t_choice
    by_options["choice:3-5"] = t_choice
    by_options["score:3-5"] = t_score
    (model_dir / "rl_agent_config.json").write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    print("已更新 rl_agent_config.json", flush=True)


if __name__ == "__main__":
    main()
