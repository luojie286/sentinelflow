# SentinelFlow — AI Multi-Stage Compliance Review Orchestration System (MVP)

> 把慢、贵、不稳定的外部大模型（LLM）明确视为「高延迟、低可用、输出不可预测的外部垃圾 RPC」，通过 **本地消息表 + 乐观锁 FSM + RocketMQ 快慢/延迟/DLQ 队列 + LiteFlow 断点续跑 DAG + Redis Lua 集群限流 + Sentinel 熔断降级 + JSON Schema 有界自愈重试 + 确定性后置仲裁 + 人工兜底**，将其安全、可控、低成本地嵌入高并发主业务链路。

## 1. 模块架构

```text
sentinelflow/
├── docker-compose.yml           # MySQL 8.0 + Redis 7 + RocketMQ 5.3.4 (NameSrv + Broker)
├── docker/mysql/init/01_schema.sql  # 4 张核心表：review_task / node_execution_log / outbox_event / llm_audit_log
├── docs/DESIGN.md               # 系统架构与边界设计文档
├── sentinelflow-domain/         # FSM 有限状态机(乐观锁 CAS)、本地消息表 Outbox + RelayJob、僵尸租约巡检、TTL TraceContext
├── sentinelflow-llm-gateway/    # 责任链网关(PII脱敏 -> 指纹缓存 -> Redis+Lua RPM/TPM限流 -> 主备路由+Sentinel熔断+慢线程池隔离 -> JSON Schema校验&自愈重试 -> 审计落盘)
├── sentinelflow-engine/         # LiteFlow EL 编排(contentReviewChain)、AbstractCheckpointedNode 断点续跑、DFA 规则初筛、并行特征聚合、确定性仲裁
├── sentinelflow-mq/             # RocketMQ 生产/消费(REVIEW_FAST / REVIEW_SLOW_RETRY 延迟退避 / REVIEW_DLQ 死信兜底) + Webhook 幂等回调
├── sentinelflow-api/            # Spring Boot 3.3 入口、3 个核心 REST 接口 + SSE 实时轨迹 + 单页可观测与人工兜底工作台
└── sentinelflow-mock-llm/       # 可控故障注入 Mock LLM Server(主备模型/超时/429/503/残缺JSON) + Webhook Sink + 200 样本离线回放评测
```

## 2. 核心接口契约（仅 3 个核心接口）

| 接口 | 方法与路径 | 说明 |
| :--- | :--- | :--- |
| **1. 提交审核任务** | `POST /api/v1/reviews` | `(bizType, bizId)` 唯一键幂等；本地事务写 `review_task` + `outbox_event`，零 AI 阻塞，<20ms 返回 `taskId` |
| **2. 查询轨迹与 SSE** | `GET /api/v1/reviews/{taskId}`<br>`GET /api/v1/reviews/{taskId}/events` | 返回任务状态、决策来源、各 LiteFlow 节点执行快照及 LLM 审计账本；SSE 实时推送执行轨迹 |
| **3. 人工复核兜底** | `POST /api/v1/reviews/{taskId}/manual-decision` | 人工对 `MANUAL_REVIEW` 任务裁决（带 `version` 乐观锁防并发乱序），推进终态并写回调 Outbox |

*(注：额外提供 `GET /api/v1/reviews?status=MANUAL_REVIEW` 仅供单页工作台读取待人工复核队列。)*

## 3. 快速启动（本地全栈实跑）

### Step 1：启动基础设施（MySQL 8.0 + Redis 7 + RocketMQ 5.3.4）
```bash
docker compose up -d
```

### Step 2：编译打包
```bash
mvn clean package -DskipTests
```

### Step 3：启动可控故障注入 Mock LLM Server（端口 18081）
```bash
java -jar sentinelflow-mock-llm/target/sentinelflow-mock-llm-1.0.0-SNAPSHOT-exec.jar
```
*(若要对接真实 DeepSeek / Qwen / OpenAI，仅需通过环境变量覆盖 `SENTINELFLOW_LLM_PRIMARY_URL`、`SENTINELFLOW_LLM_PRIMARY_API_KEY`、`SENTINELFLOW_LLM_PRIMARY_MODEL`。)*

### Step 4：启动 SentinelFlow 主服务（端口 8080）
```bash
java -jar sentinelflow-api/target/sentinelflow-api-1.0.0-SNAPSHOT.jar
```

### Step 5：打开单页可观测 & 人工兜底工作台
浏览器访问：`http://localhost:8080/`

## 4. 关键故障演练与离线回放评测

1. **运行自动化单测 & 集成测试**：
   ```bash
   mvn test
   ```
   > **测试覆盖边界**：自动化测试需要 Docker 引擎(Testcontainers 启动真实中间件容器)，按模块逐一说明：
   > - **MySQL 8.0**(真实服务端 + 生产 schema `docker/mysql/init/01_schema.sql`)：domain 全部用例、api 全部用例的真实落库；
   > - **Redis 7**(真实服务端)：llm-gateway 模块的 RPM/TPM Lua 限流与内容指纹缓存用例；
   > - **RocketMQ 5.3.4**(真实 NameSrv + Broker)：仅 `RocketMqPipelineTest` 的快队列/延迟退避/DLQ 用例
   >   (broker 端口动态挑选空闲端口，与 docker-compose 里的 RocketMQ 可同时运行)；
   > - **LLM 边界**：项目自带 Mock LLM 真实服务(真实 HTTP + 真实规则评估 + X-Mock-* 故障注入契约)——外部真实大模型
   >   (DeepSeek/Qwen)输出不确定、按量收费、会被限流，无法进入确定性自动化测试。Mock 服务自身的规则评估、
   >   故障注入、主备语义与混沌面板由 `MockLlmControllerContractTest` 独立钉住(替身失真会让上层用例失去意义)；
   > - **并发竞争语义**：`ConcurrencyRaceTest` 以真实线程 + 真实 MySQL 验证 `(bizType,bizId)` 幂等摄入竞争
   >   (唯一键收敛到单一任务)与人工复核并发抢审(乐观锁恰好一个赢家)；
   > - **限流器语义**：`RedisLuaRateLimiterTest` 对真实 Redis 验证 RPM/TPM 精确边界、计数窗口 TTL 有界与
   >   过期重置、Redis 不可用时 fail-open 降级契约；
   >
   > **仍在使用内存件的范围**：api 集成测试默认剖面(`application-test.yml`)以进程内内存 MQ(`mq.mode: in-memory`)
   > 驱动异步链路，并关闭 Redisson、限流与缓存开关——即 api 测试进程内的 MQ 收发与限流/缓存两条生产路径
   > 在 api 用例中未启用(前者由 `RocketMqPipelineTest` 以真实 RocketMQ 单独覆盖，后者由 llm-gateway 模块以真实 Redis 单独覆盖)。
   > in-memory MQ 的失败重试/延迟退避/DLQ 兜底契约由 `MqRetryDlqBoundaryTest` 独立覆盖。
   > 尚未纳入自动化覆盖：`OfflineReplayEvaluator`(手工离线评测工具)、Sentinel 熔断打开瞬间的 BlockException 分支
   > (进程级全局时序状态；其降级后果已由 ArbitrateNode 降级矩阵用例覆盖)、MQ 延迟档位映射的越界 clamp 微边界。
   > 覆盖率度量：`mvn test` 后各模块 `target/site/jacoco/` 生成 JaCoCo 单模块报告，另有全仓聚合报告
   > `sentinelflow-api/target/site/jacoco-aggregate/`(含 api E2E 对 domain/engine/mq 的跨模块覆盖，
   > 仅度量，不设阈值门禁)。
2. **故障注入测试（Mock LLM 动态配置）**：
   ```bash
   # 模拟主备大模型 80% 503 雪崩，触发 Sentinel 熔断与降级兜底
   curl -X POST http://localhost:18081/mock/chaos -H "Content-Type: application/json" \
     -d '{"serverError5xxRate":0.8,"backupHealthy":false}'

   # 恢复正常
   curl -X POST http://localhost:18081/mock/chaos -H "Content-Type: application/json" -d '{"reset":true}'
   ```
3. **全链路 7 场景 E2E & 故障注入自动化验收脚本**（需已启动 Docker + Mock LLM + API）：
   ```powershell
   .\scripts\verify-e2e.ps1 -ApiBase http://localhost:8080 -MockBase http://localhost:18081
   ```
4. **200 样本离线回放评测**：
   ```bash
   mvn -q -pl sentinelflow-mock-llm exec:java "-Dexec.mainClass=com.sentinelflow.mock.eval.OfflineReplayEvaluator" "-Dexec.args=http://localhost:8080 200"
   ```

### 本地实测基线数据（MySQL 8.0 + Redis 7 + RocketMQ 5.3.4）
- **同步接入耗时（200 样本冷/热回放）**：`P50 = 11~12ms`，`P95 = 15~17ms`，`P99 = 21~23ms`
- **多级漏斗前置拦截率**：冷启动首次回放 `74.5%`（`RULE=60%` + `CACHE=14.5%`），重复热点回放可达 `99.5%`
- **故障注入验证**：
  - 残缺 JSON 注入：`attempt #1 schemaValid=0` -> 有界自愈重试 `attempt #2 schemaValid=1`
  - 主模型故障：自动切换 `backup-mock` 备用模型
  - 主备 100% 503 雪崩：Sentinel 秒级开启熔断（`DegradeException`），高危医疗类目全部安全降级至 `MANUAL_REVIEW`
  - LLM 后宕机模拟：RocketMQ 延迟队列（10s）重试后命中 `node_execution_log` 快照跳过 LLM，审计记录严格保持 1 条
  - 人工复核并发抢审：过期 `version` 返回 HTTP `409 OPTIMISTIC_LOCK_CONFLICT`
