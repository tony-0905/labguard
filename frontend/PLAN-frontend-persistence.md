# LabGuard 华为云风格前端与数据落库实施计划（已批准定稿）

> 状态：已确认，执行中
> 日期：2026-12-13
> 范围：华为云控制台风格实时前端、遥测/命令/事件异步落库、历史与实时态势查询 API、对接 `192.168.100.101:3307` Docker MySQL（后续平滑切华为云 RDS）

## 1. 目标

1. 打造**华为云控制台（Huawei Cloud Console / DevUI）**风格 Web 控制台，实时展示硬件传感数据、Laya 模型实时决策与不确定性门控过程，并支持下发 `set` / `stop` / `get`。
2. 遥测、命令、ACK、审计/设备事件从 Redis 短期缓存升级为 MySQL 异步持久化，支持长周期历史查询与冷归档。
3. 本地先接入虚拟机 `192.168.100.101:3307` 的 Docker MySQL（与 EMQX `:1883`、Redis `:6379` 同机），上云时仅换连接串即可无缝切换华为云 RDS for MySQL。
4. 前端零构建、本地离线打包 Vue 3 与 ECharts，随 Spring Boot JAR 一体化部署，赛场断网也可稳定运行。

## 2. 数据落库架构（MySQL 8 / 华为云 RDS）

### 2.1 连接池与启动容错
- 新增 `LabGuardRdsConfig`（`@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")`），基于 `HikariDataSource`（`maximumPoolSize=5`, `connectionTimeout=2000ms`, `initializationFailTimeout=-1`）提供共享 `JdbcTemplate`，取代原 `JdbcAuditService` 无池化的 `DriverManagerDataSource`。
- 默认连接串（`application.yml`，密码仅由环境变量注入）：
  ```yaml
  labguard:
    rds:
      enabled: ${LABGUARD_RDS_ENABLED:false}
      url: ${LABGUARD_RDS_URL:jdbc:mysql://192.168.100.101:3307/labguard?useSSL=false&allowPublicKeyRetrieval=true&createDatabaseIfNotExist=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8}
      username: ${LABGUARD_RDS_USERNAME:root}
      password: ${LABGUARD_RDS_PASSWORD:}
      table: labguard_audit
      telemetry-retention-days: 30
      audit-retention-days: 90
      command-retention-days: 90
  ```
- 新增 `RdsSchemaManager`：DDL 建表逻辑包在 `try-catch` 内并支持懒初始化，确保即使 `192.168.100.101:3307` 未启动或闪断，`labguard-edge` 也能正常启动并在 DB 恢复后自动建表写入。

### 2.2 表结构（自动建表 + `docs/sql/schema.sql` 同步）

```sql
-- 遥测明细（含当帧 Laya/门控决策摘要）
CREATE TABLE IF NOT EXISTS labguard_telemetry (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  seq BIGINT,
  temp_c DECIMAL(5,2),
  humidity_pct DECIMAL(5,2),
  light_lux INT,
  smoke_pct INT,
  window_pct INT,
  fan_pct INT,
  light_pct INT,
  safety VARCHAR(16),
  source VARCHAR(16),
  decision_action VARCHAR(16),
  decision_confidence DECIMAL(4,3),
  degrade_risk DECIMAL(4,3),
  received_at BIGINT NOT NULL,
  INDEX idx_telemetry_ts (received_at),
  INDEX idx_telemetry_seq (seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 命令全生命周期记录
CREATE TABLE IF NOT EXISTS labguard_command (
  id VARCHAR(40) PRIMARY KEY,
  op VARCHAR(8) NOT NULL,
  window_pct INT,
  fan_pct INT,
  light_pct INT,
  state VARCHAR(16) NOT NULL,
  source VARCHAR(16),
  reason VARCHAR(255),
  ack_status VARCHAR(16),
  ack_source VARCHAR(32),
  error VARCHAR(255),
  created_at BIGINT NOT NULL,
  updated_at BIGINT NOT NULL,
  INDEX idx_command_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 审计与安全事件表
CREATE TABLE IF NOT EXISTS labguard_audit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  event_type VARCHAR(64) NOT NULL,
  device_id VARCHAR(64),
  module VARCHAR(64),
  payload TEXT,
  created_at BIGINT NOT NULL,
  INDEX idx_audit_created (created_at),
  INDEX idx_audit_type_created (event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

### 2.3 全链路异步写入与降级策略
- **模型补齐**：
  - `Telemetry` 与 `LabGuardTelemetryMapper` 补齐 `seq`（`Long`）和 `source`（`String`）；
  - `LayaDecision` 补齐 `@JsonAlias("degrade_risk")`；
  - `laya-service/server.py` 优先加载仓库内微调模型 `laya-service/models/labguard-laya`。
- **全量异步队列（零阻塞 MQTT 回调 / HTTP 请求）**：
  - `TelemetryPersistenceService`：有界队列（容量 1000），单守护线程每 `1s` 或满 `20` 条 `batchUpdate`；将所有 `Double.NaN` / `Infinite` 清洗为 SQL `NULL`；队列满或 DB 异常时丢弃并计数 `droppedCount`，限频打 WARN 日志。
  - `JdbcAuditService`：改为有界异步队列（容量 1000）写库与归档，绝不在 MQTT 回调线程同步等待 JDBC / OBS IO。
  - **归档修复**：`NoopAuditService` 同样触发 `ArchiveService` 异步写本地 `data/archive/yyyy-MM-dd.jsonl`（受配置开关控制，默认开启，单元测试可独立关闭避免污染目录）。
  - **审计去噪**：`device_event`、`device_status`、`command`、`ack` 以及非 `NOOP` / 联锁触发的 `assessment` 100% 写入审计；稳态 `NOOP` 评估按可配置间隔（默认 60 秒）心跳留痕，避免刷屏，完整传感与决策轨迹已在 `labguard_telemetry` 全量留存。
  - `CommandService`：维护内存 `ConcurrentLinkedDeque`（最近 50 条命令，支持自动刷新 `TIMEOUT` 状态）+ `CommandPersistenceService` 异步 `INSERT ... ON DUPLICATE KEY UPDATE` 落库；停掉 MySQL 时 `/api/command/recent` 依然可用。
- **保留策略**：`RetentionCleanupJob`（每日 03:00 执行 `@Scheduled`），按配置清理超期遥测（30 天）、命令（90 天）与审计（90 天）。

## 3. 新增与增强 HTTP API

| 方法 | 路径 | 说明 |
| :---: | :--- | :--- |
| GET | `/api/dashboard/status` | 实时态势聚合：MQTT/ESP32/STM32/Laya/RDS/OBS/IoTDA/自动闭环状态、最新遥测、最新 Laya `Assessment`（含 `stateText`）与 `InterlockResult`、最新硬件事件、环境目标区间 `EnvTargets`、门控参数 `operatingPoint` 及持久化统计 |
| POST | `/api/dashboard/auto-command` | 切换 `labguard.pipeline.auto-command-enabled` 运行时状态（便于演示人工接管与自动闭环托管） |
| GET | `/api/command/recent?limit=20` | 返回最近命令列表并实时刷新超时状态（内存环形缓存优先，无 DB 时仍可用） |
| GET | `/api/history/telemetry?from=&to=&limit=600` | 遥测历史查询（默认近 1 小时，limit ≤ 2000；跨度超限时按桶均匀抽样保留全时段形态；RDS 关闭返回 503） |
| GET | `/api/history/events?from=&to=&type=&limit=50` | 审计/设备事件历史，支持按 `event_type` 筛选 |
| GET | `/api/history/commands?from=&to=&limit=50` | 持久化命令历史 |

## 4. 华为云控制台风格前端（Huawei Cloud Console / DevUI）

### 4.1 静态资源结构（零构建、离线内嵌）
```text
labguard-edge/src/main/resources/static/
  ├── index.html
  ├── css/huawei-console.css
  ├── js/app.js
  └── vendor/
      ├── vue.global.prod.js
      └── echarts.min.js
```
所有请求均使用相对路径 `/api/...`，兼容本机、热点局域网及华为云 ECS 公网访问。

### 4.2 华为云视觉规范（Design Tokens）
- **顶栏（48px）**：深炭黑 `#191919` + 华为品牌红 `#C7000B` 微标点缀 + 区域/节点标识 `华北-北京四 (cn-north-4) | esp32-lab-01` + 云边组件健康胶囊灯。
- **主色与底色**：DevUI 蓝 `#5E7CE0` 为主交互色，品牌红 `#C7000B` 仅克制用于标识点缀、急停按钮与一级安全横幅；政企浅灰底 `#F3F5F8` + 纯白卡片 `#FFFFFF`（细边框 `#DFE1E6`，4~6px 圆角）。
- **字体与数字**：`'HarmonyOS Sans SC', 'Huawei Sans', 'PingFang SC', 'Microsoft YaHei', sans-serif`，全数值强制 `font-variant-numeric: tabular-nums`。

### 4.3 四大单页视图
1. **实时态势与边缘决策**：四维传感 KPI 卡（含 `NaN` 容错、目标区间进度条、烟雾 50% 红线）+ 双 Y 轴四通道实时折线图 + **Laya 不确定性门控与 `stateText` 实时透视舱** + 三路执行器协同控制舱（区分实测开度与目标值、串行 Gate 锁定、原生 `<dialog>` 急停确认、`stop` 随时抢占、`seq` 物理闭环复核徽章）+ 最近指令与硬件事件流。
2. **历史遥测与趋势回放**：`15m / 1h / 6h / 24h` 快捷窗 + ECharts `dataZoom` 缩放趋势回放（叠加 Laya 决策标记）+ 历史遥测明细表。
3. **指令追踪与安全审计中心**：命令全生命周期表 + `labguard_audit` 多类型过滤事件流 + JSON 原始载荷详情弹窗。
4. **端云协同架构与帕累托门控演练台**：华为云 IoTDA / DCS Redis / RDS / OBS + CodeArts 3 大 Skill 协同状态视图 + 基于 `POST /api/assess` 的在线门控沙盒演练。

## 5. 验证标准

- [ ] 新增核心类全部覆盖单元测试，`mvn test` 全绿（不依赖外网/外部 MySQL）。
- [ ] 连接 `192.168.100.101:3307` Docker MySQL 后自动建表，遥测/命令/审计正常入库；停掉 MySQL 后 MQTT、Redis、Laya 与前端实时监控仍正常，恢复后自动重连。
- [ ] 前端零外网依赖，支持下发 `set` / `stop` / `get` 并追踪 `PUBLISHED -> APPLIED -> seq 物理复核`。
- [ ] 1920×1080 与 1366×768 分辨率下华为云控制台布局规整、无溢出与报错。
