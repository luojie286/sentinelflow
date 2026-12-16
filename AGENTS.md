# AGENTS.md — 本项目 AI 协作须知

## 已知环境问题

### Zed 的 Java 扩展会向 Maven `target/` 写入"毒化 class"（2026-12 已实际发生一次）

- **现象**：`mvn test` 报 `NoClassDefFoundError` / `ClassNotFoundException`（类名可能不带包名），
  或 surefire 报 `TestEngine with ID 'junit-jupiter' failed to discover tests`；用文本工具搜出错的 class
  文件能搜到 `Unresolved compilation problems` 字符串。
  **注意：这不是代码问题，不要去改测试代码。**

- **根因**：开发机的 Zed 编辑器装有 Java 扩展（zed-extensions/java），内置 Eclipse jdtls 语言服务器
  （`%LOCALAPPDATA%\Zed\extensions\work\java\jdtls`）。jdtls 在文件变更时后台自动编译整个工程，
  按 m2e 约定把 class 写到与 Maven 共用的 `target/classes` / `target/test-classes`；多模块依赖索引
  处于中间态时，ECJ 会"带错误编译"产出嵌有 `Unresolved compilation problems` 的毒化 class。
  Maven 按时间戳判断 class 新于源码就跳过重编译，直接使用毒化产物导致测试崩溃。

- **处理**：`mvn clean test` 全量重建即可恢复；CI 干净检出不受影响。
  通用经验：本地构建遇到"没改代码却莫名编译/类加载错误"，优先怀疑此竞态，先 clean 再排查代码。

## 测试注意事项

- 自动化测试需要 Docker 引擎（Testcontainers 启动真实 MySQL / Redis / RocketMQ 容器），详见 README
  「关键故障演练与离线回放评测」中的测试覆盖边界说明。
