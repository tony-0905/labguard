"""LabGuard 端云协同“成本-可靠性帕累托前沿”对照实验脚本。

对比四种策略在标注测试集与跨季节测试集上的表现：
- 方案 A：无不确定性感知的固定阈值门控
- 方案 B：纯云端大模型（100% 升级）
- 方案 C：纯边缘固定规则（0% 升级）
- 方案 D（本方案）：不确定性感知边缘门控（可调 escalate_cost 扫描帕累托前沿）

输出汇总表与 JSON 报告 `datasets/pareto_eval_report.json`。
"""

from __future__ import annotations

import argparse
import csv
import json
from pathlib import Path
from typing import Any

from config import DEFAULT_DATASETS_DIR, GateConfig
from edge_gate import EdgeGateEngine
from protocol import SMOKE_ALARM_ON_PCT, TelemetrySample


def load_labeled_csv(path: Path) -> list[tuple[TelemetrySample, int, int, str]]:
    rows: list[tuple[TelemetrySample, int, int, str]] = []
    with path.open("r", encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            sample = TelemetrySample.from_csv_row(row)
            rows.append(
                (
                    sample,
                    int(row.get("is_anomaly", 0)),
                    int(row.get("notify_admin", 0)),
                    str(row.get("anomaly_type", "normal")),
                )
            )
    return rows


def evaluate_fixed_threshold(
    data: list[tuple[TelemetrySample, int, int, str]],
) -> dict[str, Any]:
    """方案 A：无不确定性感知的固定绝对阈值门控（易受季节基线漂移误报）。"""
    tp = fp = fn = tn = 0
    escalations = 0
    missed_critical = 0
    total_critical = 0
    for sample, is_anom, notify, _ in data:
        triggered = (
            sample.safety == "estop"
            or sample.smoke_pct >= SMOKE_ALARM_ON_PCT
            or sample.temp_c >= 24.0
            or sample.humidity_pct >= 56.0
            or sample.light_lux <= 15
        )
        # 固定阈值无不确定性感知，只要触发便全部升级
        if triggered:
            escalations += 1
        if triggered and is_anom:
            tp += 1
        elif triggered and not is_anom:
            fp += 1
        elif not triggered and is_anom:
            fn += 1
        else:
            tn += 1
        if notify:
            total_critical += 1
            if not triggered:
                missed_critical += 1
    return _metrics("Scheme_A_FixedThreshold", tp, fp, fn, tn, escalations, len(data), missed_critical, total_critical)


def evaluate_always_cloud(
    data: list[tuple[TelemetrySample, int, int, str]],
) -> dict[str, Any]:
    """方案 B：全量上云大模型（可靠性极高但 100% 升级，成本最高）。"""
    positives = sum(1 for _, is_anom, _, _ in data if is_anom)
    negatives = len(data) - positives
    total_critical = sum(1 for _, _, notify, _ in data if notify)
    return _metrics("Scheme_B_AlwaysCloud", positives, 0, 0, negatives, len(data), len(data), 0, total_critical)


def evaluate_edge_only(
    data: list[tuple[TelemetrySample, int, int, str]],
) -> dict[str, Any]:
    """方案 C：纯边缘无升级（0% 云端成本，但高危/复合事件无法升级给大模型深度处置）。"""
    engine = EdgeGateEngine(config=GateConfig(escalate_cost=999.0, cooldown_seconds=0.0))
    tp = fp = fn = tn = 0
    missed_critical = 0
    total_critical = 0
    for idx, (sample, is_anom, notify, _) in enumerate(data):
        res = engine.assess(sample, now_sec=idx * 5.0, use_debounce=True)
        detected = res.decision != "keep"
        if detected and is_anom:
            tp += 1
        elif detected and not is_anom:
            fp += 1
        elif not detected and is_anom:
            fn += 1
        else:
            tn += 1
        if notify:
            total_critical += 1
            # 纯边缘模式永不升级云端研判（除硬联锁）
            if not res.notify_admin:
                missed_critical += 1
    return _metrics("Scheme_C_EdgeOnly", tp, fp, fn, tn, 0, len(data), missed_critical, total_critical)


def evaluate_uncertainty_gate(
    data: list[tuple[TelemetrySample, int, int, str]],
    escalate_cost: float,
    cost_wrong_act: float = 1.0,
) -> dict[str, Any]:
    """方案 D（本方案）：不确定性感知边缘门控，可调 escalate_cost 扫描帕累托前沿。"""
    engine = EdgeGateEngine(
        config=GateConfig(
            escalate_cost=escalate_cost,
            cost_wrong_act=cost_wrong_act,
            debounce_steps=2,
            cooldown_seconds=10.0,
        )
    )
    tp = fp = fn = tn = 0
    escalations = 0
    local_acts = 0
    missed_critical = 0
    total_critical = 0

    for idx, (sample, is_anom, notify, _) in enumerate(data):
        res = engine.assess(sample, now_sec=idx * 5.0, use_debounce=True)
        detected = res.decision != "keep"
        if res.decision == "escalate":
            escalations += 1
        elif res.decision == "local_act":
            local_acts += 1

        if detected and is_anom:
            tp += 1
        elif detected and not is_anom:
            fp += 1
        elif not detected and is_anom:
            fn += 1
        else:
            tn += 1

        if notify:
            total_critical += 1
            if res.decision != "escalate":
                missed_critical += 1

    metrics = _metrics(
        f"Scheme_D_UncertaintyGate(c={escalate_cost:.2f})",
        tp,
        fp,
        fn,
        tn,
        escalations,
        len(data),
        missed_critical,
        total_critical,
    )
    metrics["escalate_cost"] = escalate_cost
    metrics["local_act_rate"] = round(local_acts / max(len(data), 1), 4)
    return metrics


def _metrics(
    name: str,
    tp: int,
    fp: int,
    fn: int,
    tn: int,
    escalations: int,
    total: int,
    missed_critical: int,
    total_critical: int,
) -> dict[str, Any]:
    precision = tp / max(tp + fp, 1)
    recall = tp / max(tp + fn, 1)
    f1 = 2 * precision * recall / max(precision + recall, 1e-9)
    fpr = fp / max(fp + tn, 1)
    escalation_rate = escalations / max(total, 1)
    critical_miss_rate = missed_critical / max(total_critical, 1)
    return {
        "scheme": name,
        "precision": round(precision, 4),
        "recall": round(recall, 4),
        "f1": round(f1, 4),
        "false_positive_rate": round(fpr, 4),
        "escalation_rate": round(escalation_rate, 4),
        "critical_miss_rate": round(critical_miss_rate, 4),
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "tn": tn,
    }


def run_benchmark(datasets_dir: Path) -> dict[str, Any]:
    test_path = datasets_dir / "lab_test_labeled_1000.csv"
    seasonal_path = datasets_dir / "lab_test_seasonal_500.csv"
    report: dict[str, Any] = {}

    for label, path in (("standard_test_1000", test_path), ("seasonal_drift_500", seasonal_path)):
        if not path.exists():
            continue
        data = load_labeled_csv(path)
        results = [
            evaluate_fixed_threshold(data),
            evaluate_always_cloud(data),
            evaluate_edge_only(data),
        ]
        for cost in (0.05, 0.15, 0.25, 0.40, 0.60, 0.85):
            results.append(evaluate_uncertainty_gate(data, escalate_cost=cost))
        report[label] = results
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description="运行 LabGuard 端云帕累托前沿对照实验")
    parser.add_argument("--datasets-dir", default=str(DEFAULT_DATASETS_DIR))
    parser.add_argument("--output", default=str(DEFAULT_DATASETS_DIR / "pareto_eval_report.json"))
    args = parser.parse_args()

    report = run_benchmark(Path(args.datasets_dir))
    out_path = Path(args.output)
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    for dataset_name, rows in report.items():
        print(f"\n=== 数据集: {dataset_name} ===")
        print(f"{'方案':<36} {'F1':>6} {'误报率':>7} {'升级率':>7} {'高危漏升':>8}")
        for r in rows:
            print(
                f"{r['scheme']:<36} {r['f1']:>6.3f} {r['false_positive_rate']:>7.3f} "
                f"{r['escalation_rate']:>7.3f} {r['critical_miss_rate']:>8.3f}"
            )
    print(f"\n评估报告已保存: {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
