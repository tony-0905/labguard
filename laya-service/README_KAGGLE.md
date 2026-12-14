# 在 Kaggle 上训练 laya

本机是 AMD 核显、torch 为 CPU 版，421M 模型全量训练不现实；这份数据包用于
Kaggle/Colab 的 GPU（T4/P100）训练。

## 1. 上传数据

把 `laya-service/data/labguard_laya_kaggle.zip` 上传为 Kaggle Dataset（或直接上传
三个 JSONL）。解压后包含：

```
labguard_train.jsonl   1482 条，动作三分类均衡
labguard_val.jsonl      351 条
labguard_test.jsonl    1000 条（原始测试集，仅评估，不参与训练）
train_laya.py           训练脚本
```

## 2. Notebook 里执行

```bash
pip install -q "laya>=0.1.6" "transformers>=4.48,<5" "huggingface_hub>=0.30,<1.0" \
  torch safetensors

python -c "from huggingface_hub import snapshot_download; print(snapshot_download('convaiinnovations/laya'))"
```

记下输出的模型目录，然后：

```bash
python train_laya.py \
  --data /kaggle/input/labguard-laya/labguard_train.jsonl \
  --model-dir /root/.cache/huggingface/hub/models--convaiinnovations--laya/snapshots/<hash> \
  --out /kaggle/working/labguard-laya \
  --epochs 4 --batch-size 8
```

训练完成后 `/kaggle/working/labguard-laya` 就是完整模型目录：

```
model.safetensors
encoder/config.json
tokenizer/
rl_agent_config.json
```

打包下载：

```bash
cd /kaggle/working && zip -r labguard-laya.zip labguard-laya
```

## 3. 回到本机

把解压后的目录放到任意位置，启动推理服务：

```powershell
$env:LAYA_MODEL_DIR = "F:\学习\竞赛\华为ict\laya-service\models\labguard-laya"
py -3 laya-service/server.py
```

再打开 edge：

```powershell
java -jar labguard-edge/target/labguard-edge-0.1.0.jar `
  --labguard.laya.enabled=true `
  --labguard.laya.url=http://127.0.0.1:8765/predict
```

## 4. 评估

- 用 `labguard_test.jsonl` 的 `action` 与模型输出对比一致率；
- 高风险（`smoke_alert`、`estop`）必须全部走 ACT；
- `confidence` 在边界样本上应明显低于明确样本。

## 备注

- 训练数据来自 `date/lab_train_normal_3000.csv` 的正常基线 + 合成异常，测试集来自
  `date/lab_test_labeled_1000.csv`，三者 `state_text` 无交集。
- 合成场景覆盖：高温/高湿/低温/低湿、光照故障/过亮、烟雾接近/超限、急停锁存、
  传感器缺失/离线、模糊漂移、冲突异常、温度尖峰。
