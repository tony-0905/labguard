# 华为云部署说明

## 1. 资源清单

| 资源 | 用途 | 最低规格 |
| --- | --- | --- |
| VPC + 子网 | 所有资源同 VPC | 默认 |
| ECS | 运行 edge 容器 | 2C4G，Ubuntu 22.04 |
| RDS for MySQL | 审计表 | 2C4G，8.0 |
| DCS Redis | 遥测窗口/任务状态/锁 | 1G 主备 |
| OBS | 审计归档 | 标准存储 |
| SWR | 镜像仓库 | 组织 `labguard` |
| IoTDA | 设备接入 | 标准版 |

> 安全组：ECS 只需对实验室内网开放 8080；RDS/Redis 只允许 ECS 安全组访问。

## 2. 开通顺序

1. 创建 VPC 与子网，记录子网 ID。
2. 创建 RDS MySQL，数据库 `labguard`，账号 `labguard`。
3. 创建 DCS Redis，记录内网地址与密码。
4. 创建 OBS 桶 `labguard-audit`，创建 AK/SK（建议用 IAM 子用户，只授 OBS 权限）。
5. 创建 IoTDA 产品与设备，记录设备 ID 与密钥。
6. 创建 ECS，安装 Docker。
7. 创建 SWR 组织 `labguard`。

## 3. 构建与推送镜像

在开发机（有 Docker）执行：

```bash
export SWR_REGISTRY=swr.cn-north-4.myhuaweicloud.com
export SWR_ORG=labguard
export SWR_USERNAME=<region>@<AK>
export SWR_PASSWORD=<login key>
bash labguard-edge/deploy/ecs-deploy.sh
```

## 4. ECS 上启动

```bash
sudo mkdir -p /etc/labguard
sudo cp edge.env.example /etc/labguard/edge.env
sudo vi /etc/labguard/edge.env     # 填真实值

docker run -d --name labguard-edge --restart unless-stopped \
  --env-file /etc/labguard/edge.env \
  -p 8080:8080 \
  swr.cn-north-4.myhuaweicloud.com/labguard/labguard-edge:0.1.0
```

## 5. 验证

```bash
curl http://127.0.0.1:8080/api/health
# {"status":"ok","service":"labguard-edge"}

# 发一条遥测（本地 MQTT 或 IoTDA 均可）
curl -X POST http://127.0.0.1:8080/api/telemetry \
  -H 'Content-Type: application/json' \
  -d '{"tempC":26.5,"humidityPct":55,"lux":320,"smokePpm":8,"gasPpm":3}'

curl 'http://127.0.0.1:8080/api/telemetry/window?limit=5'

# 命令下发
curl -X POST http://127.0.0.1:8080/api/command \
  -H 'Content-Type: application/json' \
  -d '{"module":"demo","op":"set","value":42}'
```

RDS 里确认审计：

```sql
SELECT event_type, module, created_at FROM labguard_audit ORDER BY id DESC LIMIT 20;
```

OBS 控制台确认 `labguard/audit/yyyy/MM/dd/` 下有对象。

## 6. 本地一键起栈

```bash
cd labguard-edge
docker compose up --build
```

compose 会起 edge + Redis + MySQL，MySQL 首次启动执行 `docs/sql/schema.sql`。

## 7. 常见问题

| 现象 | 处理 |
| --- | --- |
| 启动报 DataSource 相关错误 | 默认已排除 DataSource 自动配置；检查是否误改了 `spring.autoconfigure.exclude` |
| RDS 连不上 | 安全组是否放行 ECS；URL 是否带 `useSSL` 与 `serverTimezone` |
| OBS 403 | AK/SK 权限、桶名、endpoint 区域是否一致 |
| IoTDA 连不上 | 设备 ID/密钥、8883 端口、域名区域 |
| 命令一直 PUBLISHED | 硬件未回 ACK；查 `labguard/esp32/ack` 与 `ack-timeout-seconds` |
