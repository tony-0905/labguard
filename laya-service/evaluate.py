"""评估微调后的 laya：动作准确率、混淆矩阵、高风险召回、温度校准后分动作置信度分离度。

用法：
  python evaluate.py --data laya-service/data/labguard_val.jsonl
  python evaluate.py --data laya-service/data/labguard_test.jsonl --out eval_test.json
"""

import argparse
import collections
import contextlib
import json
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
HIGH_RISK_TYPES = {"smoke_alert", "smoke_near_threshold", "estop", "severe_temp_spike"}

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


def load_samples(path, limit):
    rows = []
    with pathlib.Path(path).open(encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows[:limit] if limit > 0 else rows


def build_eval_items(samples, tokenizer, cfg):
    items = []
    for index, sample in enumerate(samples):
        state = sample.get("state_text")
        if not state:
            continue
        for name, question in QUESTIONS.items():
            seq, markers = build_sequence(tokenizer, state, question,
                                          cfg["max_len"], cfg["head_max_len"])
            k = len(render_options(question))
            if len(markers) != k:
                continue
            if name == "action":
                gold = ACTION_KEYS.index(sample["action"].lower()) if sample["action"].lower() in ACTION_KEYS else 2
            else:
                gold = max(0, min(3, int(float(sample.get("degrade_risk", 0)) * 4)))
            items.append({"sample": index, "question": name, "ids": seq,
                          "markers": markers, "qtype": QTYPES[question["t"]], "gold": gold})
    return items


def collate(items, pad_id):
    n = len(items)
    length = max(len(item["ids"]) for item in items)
    kmax = max(len(item["markers"]) for item in items)
    ids = torch.full((n, length), pad_id, dtype=torch.long)
    att = torch.zeros((n, length), dtype=torch.long)
    mpos = torch.zeros((n, kmax), dtype=torch.long)
    mmask = torch.zeros((n, kmax), dtype=torch.bool)
    for i, item in enumerate(items):
        ids[i, :len(item["ids"])] = torch.tensor(item["ids"])
        att[i, :len(item["ids"])] = 1
        k = len(item["markers"])
        mpos[i, :k] = torch.tensor(item["markers"])
        mmask[i, :k] = True
    return {"input_ids": ids, "attention_mask": att, "marker_pos": mpos,
            "marker_mask": mmask, "qtype": torch.tensor([it["qtype"] for it in items])}


def main():
    parser = argparse.ArgumentParser(description="LabGuard Laya 离线评估脚本 (支持 CUDA/CPU)")
    parser.add_argument("--data", default=str(DEFAULT_DATA))
    parser.add_argument("--model-dir", default=str(DEFAULT_MODEL))
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--limit", type=int, default=0)
    parser.add_argument("--device", default="auto", choices=["auto", "cuda", "cpu"])
    parser.add_argument("--out", default=str(ROOT / "laya-service" / "data" / "eval_report.json"))
    args = parser.parse_args()

    device = ("cuda" if torch.cuda.is_available() else "cpu") if args.device == "auto" else args.device
    amp_dtype = (torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16) if device == "cuda" else None

    samples = load_samples(args.data, args.limit)
    if not samples:
        print(f"数据为空：{args.data}", file=sys.stderr)
        return 2
    print(f"评估样本 {len(samples)} 条，模型 {args.model_dir}，设备 {device}", flush=True)

    model_dir = pathlib.Path(args.model_dir)
    _fix_tokenizer_config(str(model_dir))
    tokenizer = AutoTokenizer.from_pretrained(str(model_dir / "tokenizer"))
    cfg = json.loads((model_dir / "rl_agent_config.json").read_text(encoding="utf-8"))
    temps = cfg.get("temperature", [1.0, 1.0, 1.0])
    t_choice = float(temps[0]) if len(temps) > 0 else 1.0
    t_score = float(temps[1]) if len(temps) > 1 else 1.0

    model = build_model(cfg, encoder_dir=str(model_dir / "encoder"))
    model.load_state_dict(load_file(str(model_dir / "model.safetensors")), strict=True)
    model.to(device)
    model.eval()

    items = build_eval_items(samples, tokenizer, cfg)
    print(f"评估序列 {len(items)} 条 (temperature choice={t_choice:.3f}, score={t_score:.3f})", flush=True)

    action_pred = {}
    action_conf = {}
    risk_pred = {}
    risk_value = {}
    centers = torch.tensor(RISK_CENTERS, dtype=torch.float32)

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
                temp = t_choice if item["question"] == "action" else t_score
                probs = torch.softmax(logits[i, :k] / max(0.05, temp), -1)
                pred = int(probs.argmax().item())
                if item["question"] == "action":
                    action_pred[item["sample"]] = pred
                    action_conf[item["sample"]] = float(probs.max().item())
                else:
                    risk_pred[item["sample"]] = pred
                    risk_value[item["sample"]] = float((probs * centers[:k]).sum().item())
            if offset % 160 == 0:
                print(f"  已推理 {min(offset + args.batch_size, len(items))}/{len(items)}", flush=True)

    confusion = collections.Counter()
    conf_by_gold = collections.defaultdict(list)
    risk_by_gold = collections.defaultdict(list)
    correct = 0
    total = 0
    risk_correct = 0
    risk_total = 0
    risk_mae_sum = 0.0
    act_total = 0
    act_correct = 0
    high_risk_total = 0
    high_risk_non_noop = 0
    notify_total = 0
    notify_non_noop = 0

    for index, sample in enumerate(samples):
        if index not in action_pred:
            continue
        gold = ACTION_KEYS.index(sample["action"].lower()) if sample["action"].lower() in ACTION_KEYS else 2
        pred = action_pred[index]
        gold_name = ACTION_KEYS[gold]
        confusion[(gold_name, ACTION_KEYS[pred])] += 1
        conf_by_gold[gold_name].append(action_conf[index])
        total += 1
        if gold == pred:
            correct += 1
        if gold_name == "act":
            act_total += 1
            if ACTION_KEYS[pred] == "act":
                act_correct += 1
        if sample.get("anomaly_type") in HIGH_RISK_TYPES:
            high_risk_total += 1
            if ACTION_KEYS[pred] != "noop":
                high_risk_non_noop += 1
        if str(sample.get("notify_admin")) == "1":
            notify_total += 1
            if ACTION_KEYS[pred] != "noop":
                notify_non_noop += 1
        if index in risk_pred:
            risk_total += 1
            gold_risk_val = float(sample.get("degrade_risk", 0))
            gold_risk_bin = max(0, min(3, int(gold_risk_val * 4)))
            risk_mae_sum += abs(risk_value[index] - gold_risk_val)
            risk_by_gold[gold_name].append(risk_value[index])
            if risk_pred[index] == gold_risk_bin:
                risk_correct += 1

    report = {
        "samples": total,
        "temperature": {"choice": round(t_choice, 4), "score": round(t_score, 4)},
        "action_accuracy": round(correct / max(1, total), 4),
        "confusion": {f"{gold}->{pred}": count for (gold, pred), count in sorted(confusion.items())},
        "risk_level_accuracy": round(risk_correct / max(1, risk_total), 4),
        "risk_mae": round(risk_mae_sum / max(1, risk_total), 4),
        "mean_confidence_by_gold_class": {
            k: round(sum(v) / max(1, len(v)), 4) for k, v in sorted(conf_by_gold.items())
        },
        "mean_risk_by_gold_class": {
            k: round(sum(v) / max(1, len(v)), 4) for k, v in sorted(risk_by_gold.items())
        },
        "gold_act_recall": round(act_correct / max(1, act_total), 4),
        "gold_act_samples": act_total,
        "high_risk_non_noop_rate": round(high_risk_non_noop / max(1, high_risk_total), 4),
        "high_risk_samples": high_risk_total,
        "notify_admin_non_noop_rate": round(notify_non_noop / max(1, notify_total), 4),
        "notify_admin_samples": notify_total,
    }
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
