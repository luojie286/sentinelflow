# SentinelFlow：面向高并发业务的 AI 多级合规审核编排系统 — 详细设计文档

## 一、项目定位与设计边界

### 1.1 核心业务命题
电商商品上架、UGC 社区发帖等高频写入场景需要进行内容合规审核：
- **纯规则引擎**：毫秒级、成本极低，但无法识别隐晦语义违规（谐音、反讽、图文暗示），漏杀率高。
- **直接全量同步调大模型（LLM）**：耗时极长（2s~15s）、成本高、限流频发（429）、输出可能不符合约定格式或产生幻觉，极易拖垮主业务线程池和数据库连接池。

**本系统的核心使命**：将大模型明确视为一个**“高延迟、低可用、输出不可预测的外部垃圾 RPC”**，通过确定性编排、异步解耦、多级漏斗、限流熔断与人工兜底，把 AI 安全、可控、低成本地嵌入主业务数据链路。

### 1.2 系统边界
- **要做的**：一条严密的端到端数据处理链路（接入幂等 -> 异步削峰 -> 多级 DAG 编排 -> 受控 AI 网关 -> 确定性仲裁 -> 终态回调/人工兜底 -> 离线回放）。
- **坚决不做的**：用户登录注册、RBAC 权限中心、商品 CRUD 商城、微服务拆分、复杂前端管理系统。

## 二、核心技术栈
- Spring Boot 3.3 + Java 21
- LiteFlow 2.12（EL 表达式编排 + 断点续跑）
- MySQL 8.0 + MyBatis-Plus 3.5（FSM 乐观锁 + Outbox 本地消息表 + 节点快照 + LLM 审计）
- RocketMQ 5.3（快慢队列隔离 + 延迟消息退避 + DLQ 死信兜底）
- Redis 7 + Redisson + Lua（RPM/TPM 集群原子限流 + 内容指纹缓存 + 分布式锁）
- Sentinel（滑动窗口慢调用/异常熔断 + 主备切换与降级）
- JUC ThreadPoolExecutor + TransmittableThreadLocal（舱壁隔离 + TraceId 跨线程透传）
- JSON Schema Validator（强结构化校验 + 有界自愈重试）

## 三、核心接口契约
1. `POST /api/v1/reviews`：提交审核任务，幂等入库 + Outbox，20ms 内返回 `taskId` 与 `PENDING`。
2. `GET /api/v1/reviews/{taskId}`（及 `GET /api/v1/reviews/{taskId}/events` SSE 端点）：查询任务状态、最终决策及节点快照轨迹。
3. `POST /api/v1/reviews/{taskId}/manual-decision`：人工复核兜底决策（乐观锁防并发乱序并触发回调）。

## 四、工程模块结构
- `sentinelflow-domain`：核心领域模型、FSM 状态机、乐观锁仓储、Outbox 本地消息表、僵尸租约巡检。
- `sentinelflow-llm-gateway`：LLM 责任链（PII 脱敏 -> 内容指纹缓存 -> Redis Lua RPM/TPM 限流 -> 主备路由 + Sentinel 熔断 + 慢线程池隔离 -> JSON Schema 强校验与自愈重试 -> 审计落盘）。
- `sentinelflow-engine`：LiteFlow DAG 编排规则、断点续跑基类 `AbstractCheckpointedNode` 与全部业务组件节点。
- `sentinelflow-mq`：RocketMQ 生产/消费（快慢队列、延迟退避、DLQ 兜底）与 Webhook 回调分发器。
- `sentinelflow-api`：极简 REST/SSE 入口、线程池与 TTL 配置、单页可观测与人工兜底工作台。
- `sentinelflow-mock-llm`：可控故障注入 Mock LLM 服务（主备模型、超时/429/残缺 JSON/5xx 雪崩）与 200 样本离线回放评测脚本。
