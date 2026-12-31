# VIDEOCHEAK

VIDEOCHEAK 是一个面向中文长视频的审核后端。上传者把视频分片直传 MinIO，后台生成带时间戳的广告引流证据和 Agent 建议。审核员独立投票，通过后系统才会签发短时播放地址。

这个仓库包含 Java 后端、独立 OCR／ASR 服务、简单的审核工作台，以及可以在本机复跑的测试。自动分析聚焦广告引流。人工审核清单覆盖广告引流与其他内容类别，最终决定由审核员作出。

## 系统流程

```mermaid
flowchart LR
    U["上传者"] --> A["Spring Boot 上传 API"]
    A -->|"预签名地址"| U
    U -->|"分片直传"| S["MinIO"]
    A --> W["合并和 ffprobe 校验"]
    W --> D["MySQL · 视频与待发事件"]
    D --> Q["RabbitMQ"]
    Q --> P["Worker · 媒体检查与证据提取"]
    P --> G["Agent · 建议与证据校验"]
    G --> H["人工审核工作台"]
    H -->|"三票一致，分歧交第四人"| F["事务发布或驳回"]
    F -->|"通过后签发"| L["短时播放地址"]
```

| 模块 | 主要实现 |
| --- | --- |
| 用户与权限 | Spring Security、Redis Session、CSRF、资源归属检查、审计和登录限流 |
| 视频上传 | MinIO 原生分片、断点续传、幂等完成、合并失败重试、私有对象存储 |
| 异步调度 | MySQL 事务事件表、RabbitMQ 发布确认、手动 ACK、执行租约和 Worker 恢复 |
| 证据与 Agent | FFmpeg 抽帧／提音、OCR、ASR、二维码识别、证据引用校验、限定窗口补查和候选检查点 |
| 人工审核 | 三人独立投票、分歧裁决、数据库事务发布、末票请求重放和短时公开播放地址 |

### 两个适合从代码读起的案例

- **并发投票只发布一次。** 同一案件按行锁串行计票，重新查票时用当前读。视频状态、最终决定与发布事件一起提交。 [审核服务](server/src/main/java/com/videocheak/human/HumanReviewService.java) · [计票 SQL](server/src/main/java/com/videocheak/human/HumanReviewMapper.java) · [并发测试](server/src/test/java/com/videocheak/human/BackendHumanConcurrentIT.java)
- **Worker 跑到一半可以继续。** RabbitMQ 消息确认后，任务仍由 MySQL 租约跟踪。Agent 每完成一条候选就落库，一个新 Worker 能跳过已有结果。测试强杀正在处理第三个候选的 JVM，并另测旧 Worker 迟到。 [消息消费](server/src/main/java/com/videocheak/review/ReviewMessaging.java) · [任务恢复](server/src/main/java/com/videocheak/review/ReviewRecovery.java) · [续跑测试](server/src/test/java/com/videocheak/review/BackendAgentWorkerResumeIT.java)

## 仓库目录

| 目录或文件 | 内容 |
| --- | --- |
| [server/](server/) | Java 21、Spring Boot、MyBatis-Plus、Flyway、后端测试和审核工作台 |
| [inference/](inference/) | 本地 Python OCR／ASR 服务及依赖 |
| [scripts/](scripts/) | Windows 启动脚本、隔离测试、本地假模型与 HTTP 冒烟测试 |
| [docs/](docs/) | 用户、上传、任务、证据、Agent 和人工发布的 API 速查 |
| [evaluation/README.md](evaluation/README.md) | 测评结果、测试条件和复现入口 |
| [compose.yaml](compose.yaml) | MySQL、Redis、RabbitMQ 和 MinIO 本地编排 |

## 一条命令验证核心流程

推荐先跑隔离测试。命令在仓库根目录执行，适用于 Windows PowerShell。需要 **JDK 21 或更高版本、Maven、Docker Desktop、FFmpeg 和 ffprobe**。把 `mvn.cmd`、`ffmpeg.exe` 和 `ffprobe.exe` 放到 `PATH`，并启动 Docker Desktop。

```powershell
java -version
mvn -v
docker version
ffmpeg -version
ffprobe -version

# 两片直传 → RabbitMQ → Agent 建议 → 三票 → 发布 → 公开播放
powershell.exe -NoProfile -File .\scripts\run-backend-publication-e2e.ps1

# 第三个候选调用中强杀 Worker，以及旧 Worker 迟到
powershell.exe -NoProfile -File .\scripts\run-backend-publication-e2e.ps1 -AgentWorkerResume
```

脚本会用随机本机端口和临时凭据启动独立容器，执行 Flyway 迁移，结束后清理本轮容器和匿名卷。首次运行会拉取 Docker 镜像和 Maven 依赖。发布测试使用 FFmpeg 生成的四秒短片和本地模拟 OCR／Agent，续跑测试使用预置的候选证据和本地假模型。两条命令都无需创建 `.env` 或配置 API Key。测试报告在 [server/target/surefire-reports](server/README.md#测试报告)。

只跑常规 Java 测试时，从根目录执行：

```powershell
mvn -f .\server\pom.xml test
```

## 启动本地开发服务

### 1. 配置并启动中间件

```powershell
Copy-Item .env.example .env
notepad .env
```

将 `DB_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`REDIS_PASSWORD`、`RABBITMQ_PASSWORD`、`MINIO_ACCESS_KEY` 和 `MINIO_SECRET_KEY` 改成本机值。如果 FFmpeg 和 ffprobe 已在 `PATH` 上，保留默认命令名即可。配置好后运行：

```powershell
docker compose --env-file .env up -d
docker compose --env-file .env ps
```

默认端口为 MySQL `3306`、Redis `6379`、RabbitMQ `5672`、MinIO `9000`。如果本机已有实例占用了这些端口，可使用已有服务，并将 `.env` 的地址和凭据配成对应实例。MySQL 使用 `videocheak` 库，Flyway 首次启动时执行迁移。

### 2. 选择推理方式

**只查看接口和工作台**时，跳过推理服务，并在启动 Java 的终端暂停后台调度和消费：

```powershell
$env:APP_SCHEDULING_ENABLED = 'false'
$env:SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP = 'false'
```

**运行真实 OCR／ASR**时，在一个单独终端执行：

```powershell
py -3.11 -m venv .\inference\.venv
.\inference\.venv\Scripts\python.exe -m pip install -r .\inference\requirements.txt
.\inference\.venv\Scripts\python.exe -m uvicorn inference.app:app --host 127.0.0.1 --port 8091
```

首次启动会下载权重。Java 默认访问 `http://127.0.0.1:8091`。可以在 `.env` 中指定自己的 OpenAI 兼容 `AGENT_MODEL_URL`、`AGENT_MODEL_NAME`、`AGENT_API_KEY`。真实外部模型可能收到候选文字和证据截图，请用获准外发的测试素材。想在不调用外部模型的情况下验收全链路，可直接使用上面的隔离命令。 [推理接口与依赖](inference/README.md)

### 3. 启动 Java 和访问工作台

首次需要管理员时，在启动后端的 PowerShell 设置以下变量。启动完成后，通过账号接口登录并按要求修改初始密码。

```powershell
$env:BOOTSTRAP_ADMIN_USERNAME = 'demo_admin'
$pw = Read-Host '输入本机管理员初始密码（至少 12 字符）' -AsSecureString
$env:BOOTSTRAP_ADMIN_PASSWORD = [System.Net.NetworkCredential]::new('', $pw).Password
powershell.exe -NoProfile -File .\scripts\run-local.ps1
```

默认工作台是 `http://127.0.0.1:8080/review-workbench`，REST 路径以 `/api/v1` 开头。写请求先获取 `GET /api/v1/auth/csrf` 返回的 token，保留会话 Cookie，并随请求发送 `X-CSRF-TOKEN`。登录后重新获取 token。上传按接口速查走创建会话、获取分片地址、PUT 分片、完成和轮询五步。 [账号接口](docs/01-用户与权限模块接口速查.md) · [上传接口](docs/02-视频上传与资源管理模块接口速查.md) · [审核发布接口](docs/06-三人审核与发布模块接口速查.md)

使用隔离终端运行开发服务。停止服务后用 `Remove-Item Env:BOOTSTRAP_ADMIN_PASSWORD,Env:BOOTSTRAP_ADMIN_USERNAME -ErrorAction SilentlyContinue` 清除该终端中的初始化变量。

## 测评摘要

| 项目 | 结果 | 口径 |
| --- | --- | --- |
| 上传至可审核状态 | 90/90 成功，P50 28.01 秒，P95 47.82 秒 | 本机单客户端顺序上传，9 个约 20 分钟的文件各重复 10 次，从发起上传到首次观察到 `READY` |
| Agent 广告引流评测 | 20/20 任务完成，17/20 有明确自动建议；明确建议的 17/17 与 AI 参考标签一致 | 已上传视频上的独立单路批次，另有 3 条转人工，参考标签由 AI 生成 |
| 发布端到端 | 1 个用例通过 | 两个分片，前三票走真实 HTTP，第三票通过后匿名可下载原件，重放末票不重复发布 |
| Agent Worker 续跑 | 2 个用例通过 | 强杀与迟到两种场景，调用顺序均为 `1、2、3、3、4、5` |

历史性能与效果结果的详细边界和复现命令见[测评说明](evaluation/README.md)。
