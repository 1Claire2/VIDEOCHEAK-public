# Java 后端

项目根目录的 [README](../README.md) 给出了依赖安装、Compose 启动、管理员初始化、推理服务和隔离回归的完整步骤。

- Maven 构建入口为 [pom.xml](pom.xml)，默认从项目根目录执行 `mvn -f server/pom.xml test`。
- [Flyway 迁移](src/main/resources/db/migration/) 在后端首次启动时运行。
- [应用配置](src/main/resources/application.yml) 从环境变量读取依赖连接。使用根目录 `.env.example` 初始化本地配置。
- 模块接口见各 `openapi*.yaml` 和 [docs](../docs/) 中的速查。

## 测试报告

Maven 和隔离脚本运行完成后，在 `server/target/surefire-reports/` 查看 `*.txt` 或 XML。发布与续跑对应 `BackendPublicationE2EIT` 和 `BackendAgentWorkerResumeIT`。
