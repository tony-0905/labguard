# laya 推理服务

给 `labguard-edge` 提供本地 laya 决策推理，输入是 `BuildStateText` 生成的状态文本，输出是
`action` / `confidence` / `degrade_risk`。

## 启动

```powershell
# 1. 联调链路（不加载模型）
py -3 laya-service/server.py --mock

# 2. 真实模型（需要 pip install laya torch transformers）
$env:LAYA_MODEL_DIR = "D:\develop\explore\laya\models\laya-en"
py -3 laya-service/server.py
```

默认监听 `http://127.0.0.1:8765`。

## 打开 edge 侧开关

```powershell
java -jar target\labguard-edge-0.1.0.jar `
  --labguard.laya.enabled=true `
  --labguard.laya.url=http://127.0.0.1:8765/predict
```

关闭时评估器只用规则打分；laya 超时或报错时也会自动回退，不会阻断决策链。

## 接口

```
GET  /health   -> {"status":"ok","mode":"mock|model"}
POST /predict  <- {"state_text":"温度 26.50°C（目标 22–26，偏差 +0.50）..."}
               -> {"action":"ACT","confidence":0.92,"degrade_risk":0.95}
```

## 用硬件数据训练

采集 → 弱标签 → 微调的完整流程见 [`TRAINING.md`](TRAINING.md)：

```powershell
py -3 laya-service/dataset_builder.py      # 从记录生成训练集
py -3 laya-service/train_laya.py --max-steps 20   # 本机冒烟
```

正式训练建议在 Kaggle/Colab 的 GPU 上跑，本机是 AMD 核显，只能冒烟。
