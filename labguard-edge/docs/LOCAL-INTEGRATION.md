# LabGuard 本机联调接入说明（2026-12-07）

## 1. 网络拓扑与地址

```
ESP32 / 队友电脑（192.168.137.x，Windows 移动热点）
        │  MQTT tcp
        ▼
192.168.137.1:1883        ← Windows 主机热点网卡
        │  netsh portproxy（主机的 TCP 转发，已常驻）
        ▼
192.168.100.101:1883      ← VMware NAT 网段里的 EMQX
        │
        ├─ Redis 192.168.100.101:6379（仅 labguard-edge 使用，不对硬件暴露）
        ▼
labguard-edge（运行在 Windows 主机，HTTP 8080）
        │  遥测窗口读写
        ▼
Redis 192.168.100.101:6379
```

主机侧转发已经落盘并启动：

- `netsh interface portproxy`：`0.0.0.0:1883 → 192.168.100.101:1883`
- Windows 防火墙入站放行：TCP 1883（MQTT）、TCP 8080（edge API），Profile = Any
- 查看转发：`netsh interface portproxy show v4tov4`
- 删除转发（需要管理员）：`netsh interface portproxy delete v4tov4 listenport=1883 listenaddress=0.0.0.0`

> 注意：本机热点当前未开启（WLAN 适配器 Disconnected，`192.168.137.1` 不存在），
> 硬件要连必须先在本机重新打开“移动热点”。

## 2. 硬件 / 队友侧参数

| 项 | 值 |
| --- | --- |
| Broker | `tcp://192.168.137.1:1883` |
| 端口 | 1883（明文 MQTT，QoS 1） |
| 认证 | 用户名 `labguard`，密码由 broker 侧私下发放（已写入本机 `teammate-kit/*/credentials.txt`） |
| client-id | 每台设备唯一，1–32 位 `[A-Za-z0-9_-]` |

订阅 / 发布主题按 `teammate-kit/PROTOCOL.md` v1：

- `labguard/esp32/command`：电脑 → ESP32，UTF-8 JSON，不 retain，单条 ≤256 字节
- `labguard/esp32/ack`：ESP32 → 电脑，`status` = `applied|accepted|rejected`
- `labguard/esp32/state/<module>`：模块最新状态，retained
- `labguard/esp32/status`：`online` / `offline`（遗嘱）

命令示例：

```json
{"v":1,"id":"pc-0001","module":"demo","op":"set","value":42}
```

状态示例（edge 只认这种带真实物理量的状态）：

```json
{"v":1,"module":"env","seq":7,"data":{"celsius":26.5,"humidity":55,"lux":320,"smoke":8,"gas":3}}
```

## 3. edge 侧能识别的遥测字段

`LabGuardTelemetryMapper` 会把 `data` 对象（或顶层）里的字段归一为 `Telemetry`：

| 物理量 | 可用字段名 |
| --- | --- |
| 温度 | `temp_c` / `tempC` / `celsius` / `temperature` |
| 湿度 | `humidity` / `humidityPct` / `hum_pct` / `humidity_pct` |
| 光照 | `lux` / `illuminance` |
| 烟雾 | `smoke` / `smoke_ppm` / `smokePpm` |
| 可燃气 | `gas` / `gas_ppm` / `gasPpm` / `combustible` |
| 时间戳 | `timestampMillis` / `timestamp` / `ts`（毫秒） |

- edge 默认订阅：`labguard/esp32/state/+`、`labguard/stm32/telemetry`
- 只有 `level` 的 `state/demo`（模拟模块）会被忽略，不会写进 Redis 遥测窗口
- 字段缺失记为 NaN，不污染窗口

## 4. edge HTTP 接口（主机 8080）

本机和热点网段都可访问 `http://192.168.137.1:8080`：

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/api/health` | 存活检查 |
| GET | `/api/telemetry/window?limit=10` | 查看 Redis 里的最新遥测窗口 |
| POST | `/api/telemetry` | 手动灌一条遥测（调试用） |
| POST | `/api/assess` | `{telemetry, previous}` 跑不确定性评估 |
| POST | `/api/interlock` | 单条遥测跑安全联锁 |

## 5. 启动与凭据

```powershell
# 构建（必须指定可写本地仓库）
mvn -B -ntp "-Dmaven.repo.local=C:/Users/lenovo/.m2/repository" -DskipTests package

# 运行，凭据只从环境变量注入，不写进 application.yml
$env:LABGUARD_MQTT_USERNAME = '<username>'
$env:LABGUARD_MQTT_PASSWORD = '<password>'
java -jar target\labguard-edge-0.1.0.jar --server.port=8080
```

当前 `application.yml` 已切到本机虚拟机：

```yaml
labguard:
  mqtt:
    enabled: true
    broker-url: tcp://192.168.100.101:1883
  redis:  # 走 spring.redis
spring:
  redis:
    host: 192.168.100.101
    port: 6379
```

## 6. 联调验证顺序

1. 本机打开移动热点，确认 `ipconfig` 里出现 `192.168.137.1`。
2. 硬件连热点，配置 broker 为 `192.168.137.1:1883`，订阅 `labguard/esp32/command`。
3. 硬件向 `labguard/esp32/state/env` 发一条带 `celsius/humidity/lux/smoke/gas` 的 retained 状态。
4. 主机执行并确认返回非空：

   ```powershell
   Invoke-RestMethod 'http://127.0.0.1:8080/api/telemetry/window?limit=5'
   ```

5. 主机发一条控制命令，确认硬件在 `labguard/esp32/ack` 回同 `id` 的 ACK、并在 `state/demo` 更新：

   ```powershell
   py -3 teammate-kit/pc_mqtt_console.py --host 192.168.137.1 --credentials-file teammate-kit/broker/credentials.txt demo set 42
   ```

6. 记录命令、ACK、状态变化的时间线；`applied` 只证明固件处理了命令，不等于物理生效。

## 7. 已知阻塞

- 本机热点当前关闭（WLAN Disconnected，`192.168.137.1` 不存在），硬件无法接入；重新打开“移动热点”后即可用上面的地址。
- 虚拟机 Redis 无密码，因此**没有**对热点网段做 6379 转发。
- EMQX Dashboard：`http://192.168.100.101:18083`，`admin` 密码已重置并单独交接，不在仓库里记录。

