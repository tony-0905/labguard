# laya 推理服务

给 `labguard-edge` 提供本地 laya 决策推理，输入是 `BuildStateText` 生成的状态文本，输出
`action` / `confidence` / `degrade_risk`。

## 目录

```
server.py                  HTTP 推理服务
models/labguard-laya/      微调后的 laya 模型（model.safetensors + encoder + tokenizer + 配置）
```

## 启动

```powershell
$env:LAYA_MODEL_DIR = "<项目路径>\laya-service\models\labguard-laya"
$env:LAYA_DEVICE = "cpu"
py -3 laya-service/server.py
```

默认监听 `http://127.0.0.1:8765`。

## 打开 edge 侧开关

```powershell
java -jar labguard-edge/target/labguard-edge-0.1.0.jar `
  --labguard.laya.enabled=true `
  --labguard.laya.url=http://127.0.0.1:8765/predict
```

关闭时评估器只用规则打分；laya 超时或报错时也会自动回退，不会阻断决策链。

## 接口

```
GET  /health   -> {"status":"ok","mode":"model"}
POST /predict  <- {"state_text":"温度 26.50°C（目标 22–26，偏差 +0.50）..."}
               -> {"action":"ACT","confidence":0.92,"degrade_risk":0.95}
```
