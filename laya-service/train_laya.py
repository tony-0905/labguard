"""在 LabGuard 采集与增强数据上微调 laya（Phase 2：置信度校准软标签 + GPU AMP + 验证集择优）。

改进亮点：
  1. 置信度感知软标签：按样本真实 confidence 构造 action 目标分布（clear NOOP/ACT 保持高置信，
     模糊/缺传感 ESCALATE 保留真实熵），彻底修复旧版统一 0.96 导致的置信度塌缩问题；
  2. 平滑高斯风险分布：对 degrade_risk 按 4 档中心 [0.125, 0.375, 0.625, 0.875] 做平滑软目标，
     避免 0.25/0.50/0.75 边界跳变；
  3. NVIDIA GPU 混合精度（AMP bf16/fp16 自动切换）+ 梯度累积（6GB/8GB 笔记本显卡无 OOM）
     + 每轮验证集评估择优保存最佳权重。

用法：
  # NVIDIA 显卡正式训练（默认自动开启 CUDA + AMP）
  python train_laya.py --data data/labguard_train.jsonl --val-data data/labguard_val.jsonl --model-dir base_model/laya-en --out output/labguard-laya

  # 6GB 显存保守模式
  python train_laya.py --batch-size 4 --grad-accum 2

  # CPU 冒烟验证（只跑 2 步）
  py -3 laya-service/train_laya.py --device cpu --max-steps 2 --batch-size 2
"""

import argparse
import collections
import contextlib
import json
import math
import pathlib
import random
import sys
import time

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
ROOT = SCRIPT_DIR.parent
for candidate in (SCRIPT_DIR, ROOT):
    if (candidate / "laya").is_dir() and str(candidate) not in sys.path:
        sys.path.insert(0, str(candidate))

import torch
from safetensors.torch import load_file, save_file
from transformers import AutoTokenizer

from laya.agent import _fix_tokenizer_config
from laya.common import build_model, build_sequence, render_options, QTYPES

DEFAULT_DATA = ROOT / "laya-service" / "data" / "labguard_train.jsonl"
DEFAULT_VAL = ROOT / "laya-service" / "data" / "labguard_val.jsonl"
DEFAULT_MODEL = r"D:\develop\explore\laya\models\laya-en"
DEFAULT_OUT = ROOT / "laya-service" / "models" / "labguard-laya"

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
    """置信度感知软标签 + 连续平滑风险分布（消除旧版全类 0.96 置信度压平缺陷）。"""
    act_str = str(sample.get("action", "escalate")).lower()
    index = ACTION_KEYS.index(act_str) if act_str in ACTION_KEYS else 2

    raw_conf = sample.get("confidence")
    if raw_conf is None:
        raw_conf = 0.55 if index == 2 else 0.90
    conf = float(raw_conf)

    if index == 2:
        # ESCALATE：保证 argmax 明确指向 escalate（>0.50），同时保留真实不确定性熵
        p_main = clamp(max(conf, 0.52), 0.52, 0.68)
    else:
        p_main = clamp(conf, 0.78, 0.96)
    p_other = (1.0 - p_main) / 2.0
    action = [p_other, p_other, p_other]
    action[index] = p_main

    r = clamp(float(sample.get("degrade_risk", 0.0)), 0.0, 1.0)
    sigma = 0.16
    weights = [math.exp(-0.5 * ((r - c) / sigma) ** 2) for c in RISK_CENTERS]
    total_w = sum(weights) or 1.0
    risk = [w / total_w for w in weights]
    return action, risk


def build_items(samples, tokenizer, cfg):
    items = []
    for sample in samples:
        state = sample.get("state_text")
        if not state:
            continue
        action_target, risk_target = soft_target(sample)
        for name, question in QUESTIONS.items():
            target = action_target if name == "action" else risk_target
            seq, markers = build_sequence(tokenizer, state, question,
                                          cfg["max_len"], cfg["head_max_len"])
            k = len(render_options(question))
            if len(markers) != k:
                continue
            items.append({
                "ids": seq,
                "markers": markers,
                "qtype": QTYPES[question["t"]],
                "question": name,
                "target": target,
                "label": target.index(max(target)),
                "gold_risk": clamp(float(sample.get("degrade_risk", 0.0)), 0.0, 1.0),
            })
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
    return {
        "input_ids": ids,
        "attention_mask": att,
        "marker_pos": mpos,
        "marker_mask": mmask,
        "target": target,
        "qtype": torch.tensor([item["qtype"] for item in items]),
    }


def load_samples(path):
    samples = []
    with pathlib.Path(path).open(encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                samples.append(json.loads(line))
    return samples


def resolve_device(raw):
    if raw == "auto":
        return "cuda" if torch.cuda.is_available() else "cpu"
    return raw


def resolve_amp_dtype(amp_mode, device):
    if not device.startswith("cuda"):
        return None
    if amp_mode == "none":
        return None
    if amp_mode == "bf16":
        return torch.bfloat16
    if amp_mode == "fp16":
        return torch.float16
    return torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16


def amp_context(device, amp_dtype):
    if amp_dtype is None:
        return contextlib.nullcontext()
    return torch.amp.autocast(device_type="cuda", dtype=amp_dtype)


@torch.no_grad()
def evaluate_split(model, items, pad_id, device, amp_dtype, batch_size):
    model.eval()
    total_loss = 0.0
    batches = 0
    act_correct = 0
    act_total = 0
    risk_err_sum = 0.0
    risk_total = 0
    conf_by_class = collections.defaultdict(list)
    centers = torch.tensor(RISK_CENTERS, dtype=torch.float32)

    for offset in range(0, len(items), batch_size):
        chunk = items[offset:offset + batch_size]
        batch = collate(chunk, pad_id)
        with amp_context(device, amp_dtype):
            logits, _ = model(
                batch["input_ids"].to(device),
                batch["attention_mask"].to(device),
                batch["marker_pos"].to(device),
                batch["marker_mask"].to(device),
                batch["qtype"].to(device),
            )
            mask = batch["marker_mask"].to(device)
            target = batch["target"].to(device)
            masked_logits = logits.float().masked_fill(~mask, -1e4)
            log_probs = torch.log_softmax(masked_logits, -1)
            loss = -(target * log_probs).sum(-1).mean()
        total_loss += float(loss.item())
        batches += 1

        probs = torch.softmax(masked_logits, -1).cpu()
        for i, item in enumerate(chunk):
            k = len(item["markers"])
            p = probs[i, :k]
            if item["question"] == "action":
                pred = int(p.argmax().item())
                act_total += 1
                if pred == item["label"]:
                    act_correct += 1
                conf_by_class[ACTION_KEYS[item["label"]]].append(float(p.max().item()))
            else:
                pred_risk = float((p * centers[:k]).sum().item())
                risk_err_sum += abs(pred_risk - item["gold_risk"])
                risk_total += 1

    model.train()
    mean_conf = {k: round(sum(v) / max(1, len(v)), 3) for k, v in conf_by_class.items()}
    return {
        "loss": round(total_loss / max(1, batches), 4),
        "action_acc": round(act_correct / max(1, act_total), 4),
        "risk_mae": round(risk_err_sum / max(1, risk_total), 4),
        "mean_conf": mean_conf,
    }


def save_checkpoint(model, tokenizer, cfg, out_dir, training_meta):
    out = pathlib.Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    save_file({k: v.half().contiguous().cpu() for k, v in model.state_dict().items()},
              str(out / "model.safetensors"))
    model.encoder.config.save_pretrained(str(out / "encoder"))
    tokenizer.save_pretrained(str(out / "tokenizer"))
    cfg_out = dict(cfg)
    cfg_out["fine_tuned"] = True
    cfg_out["model_name"] = "labguard-laya"
    cfg_out["training"] = training_meta
    (out / "rl_agent_config.json").write_text(json.dumps(cfg_out, ensure_ascii=False, indent=2),
                                              encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description="LabGuard Laya GPU/CPU 微调脚本 (Phase 2 校准版)")
    parser.add_argument("--data", default=str(DEFAULT_DATA))
    parser.add_argument("--val-data", default=str(DEFAULT_VAL), help="验证集 jsonl（存在时每轮择优保存）")
    parser.add_argument("--model-dir", default=str(DEFAULT_MODEL))
    parser.add_argument("--out", default=str(DEFAULT_OUT))
    parser.add_argument("--epochs", type=int, default=4)
    parser.add_argument("--batch-size", type=int, default=8)
    parser.add_argument("--grad-accum", type=int, default=1, help="梯度累积步数（显存偏紧时可配 --batch-size 4 --grad-accum 2）")
    parser.add_argument("--lr-encoder", type=float, default=2.5e-5)
    parser.add_argument("--lr-head", type=float, default=1.0e-4)
    parser.add_argument("--max-steps", type=int, default=0, help=">0 时只跑指定步数，用于冒烟验证")
    parser.add_argument("--device", default="auto", choices=["auto", "cuda", "cpu"])
    parser.add_argument("--amp", default="auto", choices=["auto", "bf16", "fp16", "none"])
    parser.add_argument("--threads", type=int, default=0, help="CPU 模式下设置 torch 线程数")
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    device = resolve_device(args.device)
    amp_dtype = resolve_amp_dtype(args.amp, device)
    if args.threads > 0:
        torch.set_num_threads(args.threads)
        torch.set_num_interop_threads(min(args.threads, 16))
        print(f"torch CPU 线程数：{torch.get_num_threads()}", flush=True)

    random.seed(args.seed)
    torch.manual_seed(args.seed)
    if device.startswith("cuda"):
        torch.cuda.manual_seed_all(args.seed)
        gpu_name = torch.cuda.get_device_name(0)
        vram_gb = torch.cuda.get_device_properties(0).total_memory / (1024 ** 3)
        print(f"检测到 GPU：{gpu_name} ({vram_gb:.1f} GB VRAM) | AMP={amp_dtype}", flush=True)
    else:
        print("当前使用 CPU 模式（仅建议冒烟；正式训练请使用 NVIDIA GPU）", flush=True)

    samples = load_samples(args.data)
    if not samples:
        print(f"数据为空：{args.data}", file=sys.stderr)
        return 2
    val_path = pathlib.Path(args.val_data) if args.val_data else None
    val_samples = load_samples(val_path) if (val_path and val_path.exists()) else []
    print(f"训练样本 {len(samples)} 条，验证样本 {len(val_samples)} 条，设备 {device}", flush=True)

    model_dir = pathlib.Path(args.model_dir)
    if not (model_dir / "model.safetensors").exists():
        print(f"模型目录缺少 model.safetensors：{model_dir}", file=sys.stderr)
        return 2

    _fix_tokenizer_config(str(model_dir))
    tokenizer = AutoTokenizer.from_pretrained(str(model_dir / "tokenizer"))
    cfg = json.loads((model_dir / "rl_agent_config.json").read_text(encoding="utf-8"))
    cfg["max_len"] = min(cfg.get("max_len", 512), 1024)
    cfg["head_max_len"] = min(cfg.get("head_max_len", 192), 256)

    items = build_items(samples, tokenizer, cfg)
    val_items = build_items(val_samples, tokenizer, cfg) if val_samples else []
    if not items:
        print("没有可训练序列，检查 state_text 与 laya tokenizer", file=sys.stderr)
        return 2
    print(f"训练序列 {len(items)} 条，验证序列 {len(val_items)} 条", flush=True)

    model = build_model(cfg, encoder_dir=str(model_dir / "encoder"))
    weights = load_file(str(model_dir / "model.safetensors"))
    model.load_state_dict(weights, strict=True)
    model.to(device)
    model.train()

    encoder_params = [p for n, p in model.named_parameters() if n.startswith("encoder.")]
    head_params = [p for n, p in model.named_parameters() if not n.startswith("encoder.")]
    optimizer = torch.optim.AdamW([
        {"params": encoder_params, "lr": args.lr_encoder},
        {"params": head_params, "lr": args.lr_head},
    ], weight_decay=0.01)

    grad_accum = max(1, args.grad_accum)
    steps_per_epoch = math.ceil(math.ceil(len(items) / args.batch_size) / grad_accum)
    total_opt_steps = args.max_steps or max(1, steps_per_epoch * args.epochs)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=total_opt_steps, eta_min=1e-6)
    scaler = torch.amp.GradScaler("cuda", enabled=(amp_dtype == torch.float16))

    opt_step = 0
    best_val_loss = float("inf")
    best_val_metrics = None
    saved_any = False
    started = time.time()

    for epoch in range(args.epochs):
        random.shuffle(items)
        epoch_loss = 0.0
        micro_batches = 0
        optimizer.zero_grad(set_to_none=True)

        for offset in range(0, len(items), args.batch_size):
            chunk = items[offset:offset + args.batch_size]
            batch = collate(chunk, tokenizer.pad_token_id)
            with amp_context(device, amp_dtype):
                logits, _ = model(
                    batch["input_ids"].to(device),
                    batch["attention_mask"].to(device),
                    batch["marker_pos"].to(device),
                    batch["marker_mask"].to(device),
                    batch["qtype"].to(device),
                )
                mask = batch["marker_mask"].to(device)
                target = batch["target"].to(device)
                log_probs = torch.log_softmax(logits.float().masked_fill(~mask, -1e4), -1)
                raw_loss = -(target * log_probs).sum(-1).mean()
                loss = raw_loss / grad_accum

            if scaler.is_enabled():
                scaler.scale(loss).backward()
            else:
                loss.backward()

            epoch_loss += float(raw_loss.item())
            micro_batches += 1

            is_boundary = (micro_batches % grad_accum == 0) or (offset + args.batch_size >= len(items))
            if is_boundary:
                if scaler.is_enabled():
                    scaler.unscale_(optimizer)
                    torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                    scaler.step(optimizer)
                    scaler.update()
                else:
                    torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                    optimizer.step()
                optimizer.zero_grad(set_to_none=True)
                scheduler.step()
                opt_step += 1

                if opt_step % 20 == 0 or opt_step == 1:
                    print(f"epoch {epoch + 1}/{args.epochs} step {opt_step}/{total_opt_steps} "
                          f"loss {raw_loss.item():.4f} ({time.time() - started:.1f}s)", flush=True)
                if args.max_steps and opt_step >= args.max_steps:
                    break

        avg_train_loss = epoch_loss / max(1, micro_batches)
        msg = f"=== epoch {epoch + 1}/{args.epochs} 完成 | train_loss={avg_train_loss:.4f} | 耗时 {time.time() - started:.1f}s"

        if val_items and not args.max_steps:
            val_metrics = evaluate_split(model, val_items, tokenizer.pad_token_id,
                                         device, amp_dtype, max(16, args.batch_size * 2))
            msg += (f" | val_loss={val_metrics['loss']:.4f} val_acc={val_metrics['action_acc']:.4f}"
                    f" risk_mae={val_metrics['risk_mae']:.4f} conf={val_metrics['mean_conf']} ===")
            print(msg, flush=True)
            if val_metrics["loss"] < best_val_loss:
                best_val_loss = val_metrics["loss"]
                best_val_metrics = val_metrics
                save_checkpoint(model, tokenizer, cfg, args.out, {
                    "samples": len(samples),
                    "val_samples": len(val_samples),
                    "sequences": len(items),
                    "steps": opt_step,
                    "epochs": args.epochs,
                    "best_epoch": epoch + 1,
                    "device": device,
                    "amp": str(amp_dtype),
                    "phase": "phase2_calibrated_soft_target",
                    "val_metrics": val_metrics,
                })
                saved_any = True
                print(f"  -> 新最佳验证损失 {best_val_loss:.4f}，已更新保存至 {args.out}", flush=True)
        else:
            print(msg + " ===", flush=True)

        if args.max_steps and opt_step >= args.max_steps:
            break

    if not saved_any:
        save_checkpoint(model, tokenizer, cfg, args.out, {
            "samples": len(samples),
            "val_samples": len(val_samples),
            "sequences": len(items),
            "steps": opt_step,
            "epochs": args.epochs,
            "device": device,
            "amp": str(amp_dtype),
            "phase": "phase2_calibrated_soft_target",
            "val_metrics": best_val_metrics,
        })
    print(f"训练结束，模型已保存：{args.out}（总耗时 {time.time() - started:.1f}s）", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
