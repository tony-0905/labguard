# laya 训练流程

目标：用硬件上报的真实遥测训练 laya，让它在 LabGuard 的状态文本上给出
`noop / act / escalate` 和风险分，替代当前的纯规则打分。

## 1. 采集数据

1. 启动 edge（纯规则标签，先不要开 `labguard.laya.enabled`）。
2. 启动记录器：

```powershell
py -3 teammate-kit/mqtt_live_record.py --host 192.168.100.101
```

3. 让硬件连续上报 10–30 分钟，建议覆盖：
   - 正常区间
   - 温度/湿度/光照单点偏离
   - 烟雾或可燃气接近阈值、超限
   - 字段缺失（拔传感器）

数据写到 `teammate-kit/data/mqtt-events-live.txt`，每条一行 JSON。

## 2. 构建数据集

```powershell
py -3 laya-service/dataset_builder.py
```

脚本会：

- 只取 `labguard/esp32/state/<module>` 的遥测
- 按时间顺序配对 `previous`，调用 edge `/api/assess` 生成弱标签
- 去重后写 `laya-service/data/labguard_train.jsonl`

样本格式：

```json
{"state_text":"温度 27.50°C（目标 22.00–26.00，偏差 +1.50）...","action":"ESCALATE","degrade_risk":0.375,"confidence":0.9,"topic":"labguard/esp32/state/env","received_at":"..."}
```

> 弱标签来自规则评估器，不是人工标注。训练前建议抽查 20–30 条，确认标签合理。

## 3. 训练

### 3.1 本机（无 NVIDIA GPU）

先装齐推理/训练依赖（本机已装 torch CPU 版）：

```powershell
py -3 -m pip install "transformers>=4.48,<5" "huggingface_hub>=0.30,<1.0" regex
py -3 -m pip install -e "D:\develop\explore\laya" --no-deps
```

本机是 AMD 核显，`torch` 为 CPU 版，421M 模型在 CPU 上训练非常慢，只适合冒烟：

```powershell
py -3 laya-service/train_laya.py --max-steps 20 --batch-size 2
```

能跑通说明数据、tokenizer、模型结构没问题。

### 3.2 GPU（推荐）

把 `laya-service/data/labguard_train.jsonl` 和 `laya-service/train_laya.py` 上传到
Kaggle/Colab（T4/P100 均可），安装依赖：

```bash
pip install -q "laya>=0.1.6" "transformers>=4.48.0" torch safetensors
python train_laya.py --data labguard_train.jsonl --model-dir /kaggle/input/laya-en \
  --out /kaggle/working/labguard-laya --epochs 4 --batch-size 8
```

模型目录需要包含：`model.safetensors`、`encoder/`、`tokenizer/`、`rl_agent_config.json`。
本机对应 `D:\develop\explore\laya\models\laya-en`。

训练脚本默认：

| 参数 | 值 |
| --- | --- |
| epochs | 4 |
| batch-size | 8 |
| lr encoder | 2.5e-5 |
| lr head | 1e-4 |
| 损失 | 软标签交叉熵（action + risk 两个问题） |

## 4. 评估与替换

训练输出目录结构与原模型一致。用微调模型启动推理服务：

```powershell
$env:LAYA_MODEL_DIR = "F:\学习\竞赛\华为ict\laya-service\models\labguard-laya"
py -3 laya-service/server.py
```

然后打开 edge 的 laya：

```powershell
java -jar labguard-edge/target/labguard-edge-0.1.0.jar `
  --labguard.laya.enabled=true `
  --labguard.laya.url=http://127.0.0.1:8765/predict
```

对比指标：

- 与规则评估的 `action` 一致率
- 高风险（烟雾/可燃气超限）召回率：必须 100% 走 ACT
- `confidence` 与人工判断的校准（低置信度应集中在边界样本）

## 5. 之后接大语言模型

laya 负责边缘快速决策；`Action.ESCALATE` 时再调云端大模型复核。接入点已经留在
`EnvAssessor` 的动作分支，后续加一个 `EscalateClient`（HTTP）即可，不影响现有链路。

## 6. 数据量建议

| 样本数 | 用途 |
| --- | --- |
| < 100 | 只能冒烟，容易过拟合 |
| 300–1000 | 可以做第一版微调，建议按 8:2 划分训练/验证 |
| > 3000 | 覆盖多种异常组合，适合对比不同 operating point |
