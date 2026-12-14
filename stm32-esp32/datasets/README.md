# LabGuard 数据集与帕累托评估说明

本目录包含严格对齐当前 STM32 实机传感器量程与实验室基线的标准异常检测数据集，以及端云协同帕累托前沿实测报告。

## 1. 实机传感器基线（对齐 `firmware/stm32/App/board.c`）

| 字段 | 传感器/引脚 | 实验室常态基线 | 报警/异常特征 |
| :--- | :--- | :--- | :--- |
| `temp_c` | AHT20 (`PA1/PA2`) | 约 `21.0℃`（正常 19.5~23.0℃） | 骤升 / 持续高温 / `>=35℃` 硬红线 |
| `humidity_pct` | AHT20 (`PA1/PA2`) | 约 `41.0%`（正常 36~47%） | 持续高湿 `>=62%` |
| `light_lux` | 4针 LDR (`PA4 / ADC1_IN4`) | 约 `35%`（0~100 相对亮度） | 骤暗 `<16%`（兼容保留 `light_lux` 字段名） |
| `smoke_pct` | MQ-2 (`PA3 / ADC1_IN3`) | 约 `27%`（正常底噪 22~33%） | **`>=50%` 报警、`<40%` 解除**（严禁设 >20% 报警） |

## 2. 数据文件清单

| 文件 | 条数 | 说明 |
| :--- | :---: | :--- |
| `lab_train_normal_3000.csv` | 3,000 | 正常工况训练集（5 秒步长，含少量正常开灯/通风调节） |
| `lab_test_labeled_1000.csv` | 1,000 | 6 类异常标注测试集（`temp_spike`/`high_temp`/`high_humidity`/`light_fault`/`smoke_alert`/`estop`） |
| `lab_test_seasonal_500.csv` | 500 | **新增**：模拟夏季偏暖环境（24.5℃/52%）+ 2 段真实异常，用于验证动态基线抗季节漂移能力 |
| `pareto_eval_report.json` | — | `server/eval_pareto.py` 实测生成的 A/B/C/D 方案对比与帕累托曲线指标 |

## 3. 重新生成与评估命令

```powershell
cd server
python generate_dataset.py
python eval_pareto.py
```

实机接入后，可运行以下命令采集真实传感器 CSV 替换训练：

```powershell
cd server
python collect_mqtt_csv.py --host 127.0.0.1 --port 1883 --output ../datasets/real_telemetry.csv --interval-sec 5
```
