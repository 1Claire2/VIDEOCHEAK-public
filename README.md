# VIDEOCHEAK

**中文长视频审核后端，覆盖分片上传、异步审查、证据校验、人工裁决和发布。**

上传者把视频分片直传 MinIO。系统合并并检查文件后，将审核任务交给 RabbitMQ。后台从语音、画面文字和二维码中提取带时间戳的广告引流线索，由 Agent 给出建议。三名审核员独立投票，意见不一致时由第四名审核员裁决。视频通过后，匿名访客可以获取短时播放地址。

[功能介绍](#功能介绍) · [系统设计](#系统设计) · [快速复现](#快速复现) · [本地开发](#本地开发) · [接口与使用示例](#接口与使用示例) · [测试与测评](#测试与测评)

## 功能介绍

### 1. 账号、会话和权限

- **上传者**可以注册、登录、修改显示名和密码，管理自己的视频并查看审核结果与通知。
- **审核员**可以在工作台查看初审或裁决队列，领取席位、续约、查看证据、报障和投票。
- **管理员**可以创建账号、修改角色与状态、签发密码重置票据、查看审计日志、重试失败的审核任务，以及处理人工审核报障。
- 服务端用 **Spring Security 和 Redis Session** 管理登录态。写请求需要 CSRF Token，资源读写检查所属用户及角色。关键账号操作有会话撤销、限流和审计。 [用户与权限](docs/01-用户与权限模块接口速查.md)

### 2. 分片上传和私有视频管理

- 客户端先创建上传会话，再拿到指定分片的预签名 PUT 地址。**视频字节直接传 MinIO**，Java 服务负责会话、权限、元数据和状态。
- 断线后查询会话，按已上传和缺失的分片继续。复用同一个业务请求 ID 可以幂等创建上传。同一会话支持查询、完成和取消。
- 后台检查分片数量和大小，完成合并后用 `ffprobe` 检查视频是否可读、实际时长和音轨。最长支持 **2 小时**，默认分片 **32 MiB**，文件大小上限可配置。
- 原件在私有桶里。所有者通过短时签名地址读取自己的视频。失败原件按保留期清理；对象存储临时不可用时，清理任务会重试。 [上传与资源管理](docs/02-视频上传与资源管理模块接口速查.md)

### 3. 异步审核与失败恢复

- 视频就绪时，MySQL 在同一事务中写入视频状态和待发送事件（Outbox）。投递器在 RabbitMQ 确认后标记事件已发送，失败时保留事件供补发。
- 后台任务按 **媒体检查 → 广告证据提取 → Agent 判定** 执行。接口可以查当前阶段、失败原因及重试状态。
- 消费者用状态和代次条件领取任务。同一条消息重复到达时，已经被领取的任务不会再次领取。运行中的任务有租约和心跳，进程退出后，恢复扫描会重排到期任务。
- Worker 更新任务时带执行令牌，接管后旧令牌失效。管理员可以为失败任务发起受控重试。 [任务调度](docs/03-审核任务与消息调度模块接口速查.md)

### 4. 广告引流证据采集

- FFmpeg 按时间段抽帧和提音，OCR 读取画面文字，ASR 转写语音，二维码识别补充外部链接线索。
- 系统把可疑文字和链接按时间段整理成候选，关联原始证据、附近上下文和可用截图。候选是待核查的线索，例如客观出现的官方客服电话还需要结合上下文判断。
- 每个时间段单独记录画面、音频和二维码的处理覆盖。处理失败、材料缺失和本来没有音轨分别记录，审核员可以查看遗漏的区间。 [证据采集](docs/04-广告引流证据采集模块接口速查.md)

### 5. Agent 建议、证据校验和续跑

- 接入 OpenAI 兼容的 Chat Completions 接口。模型按候选给出结构化建议，Java 校验输出格式、规则编号和证据引用，拒绝候选范围外的证据编号。
- 材料不足时，模型可以提出定向补查。Java 控制工具参数，在允许的时间窗内重新检查，单次补查最多 **30 秒**。
- 候选分批处理，结果逐项提交。任务重试时可以复用配置匹配的已提交候选；崩溃时尚未落库的请求可能再调一次。
- 报告可查看候选评估、补查记录和未处理区间。建议包含疑似违规、允许、需人工复核或分析不完整等情况，人工审核仍覆盖完整视频。 [Agent 辅助判定](docs/05-Agent辅助判定与审核分流模块接口速查.md)

### 6. 人工审核工作台与发布

- 后端内置 [审核工作台源码](server/src/main/resources/human-review-workbench.html)。可登录、切换队列、查看本人席位、播放视频、查看线索与覆盖缺口、填写审核清单和提交票。视频无法播放或材料缺失时可以报障，案件暂停等待管理员处理。
- 三个不同的审核员独立提交通过或驳回。三票一致即形成决定；有分歧时开放第四个席位，由未参加初审的审核员裁决。
- 确定通过时，最终决定、视频 `PUBLISHED` 状态和发布事件在同一事务内提交。重放同一张末票返回原结果。发布事件随后通知上传者。
- 匿名访问公开播放接口时，服务端会先检查视频是否已发布，通过后才签发短时地址。 [人工审核与发布](docs/06-三人审核与发布模块接口速查.md)

## 系统设计

```mermaid
flowchart LR
    U["上传者"] --> A["Spring Boot 上传 API"]
    A -->|"预签名地址"| U
    U -->|"直接上传分片"| S["私有 MinIO"]
    A --> W["合并和 ffprobe 校验"]
    W --> D["MySQL：视频、任务和待发事件"]
    D --> Q["RabbitMQ"]
    Q --> P["审核 Worker"]
    P --> E["FFmpeg、OCR、ASR、二维码"]
    E --> G["Agent：候选判定和补查"]
    G --> H["人工审核工作台"]
    H -->|"三票一致或第四人裁决"| F["发布或驳回"]
    F -->|"通过后签发"| L["短时播放地址"]
```

| 范围 | 技术 | 保存或处理什么 |
| --- | --- | --- |
| Java API | Java 21、Spring Boot、Spring Security、MyBatis-Plus | HTTP 接口、业务规则、权限、事务和工作台 |
| 数据库 | MySQL、Flyway | 账号、视频、任务、证据元数据、审核票、最终决定和待发事件 |
| 会话与限流 | Redis、Spring Session | 登录会话及部分接口的请求计数 |
| 异步投递 | RabbitMQ | 审核任务和发布通知，配合数据库状态恢复 |
| 对象存储 | MinIO、S3 兼容 API | 上传分片、视频原件和可用证据截图 |
| 媒体与推理 | FFmpeg、ffprobe、Python、PaddleOCR、FunASR | 格式探测、抽帧、提音、OCR 和转写 |
| 模型判定 | OpenAI 兼容接口 | 根据证据生成结构化建议，通过 Java 校验后落库 |

**三个容易混淆的状态**。上传会话 `READY` 说明视频已合并并通过媒体检查；审核任务 `SUCCEEDED` 说明自动任务跑完；只有视频 `PUBLISHED` 才表示人工审核通过并可以申请公开播放地址。

### 从代码读起的三个场景

| 场景 | 看什么 |
| --- | --- |
| 发送消息失败了，任务还能找回来吗？ | [事务事件投递和执行心跳](server/src/main/java/com/videocheak/review/ReviewMessaging.java) · [租约恢复](server/src/main/java/com/videocheak/review/ReviewRecovery.java) |
| 两个审核员同时提交，会不会漏一票或发布两次？ | [事务内提交投票](server/src/main/java/com/videocheak/human/HumanReviewService.java) · [锁定读计票](server/src/main/java/com/videocheak/human/HumanReviewMapper.java) · [并发测试](server/src/test/java/com/videocheak/human/BackendHumanConcurrentIT.java) |
| Agent 执行一半挂了，要不要重跑前面的候选？ | [候选检查点和补查](server/src/main/java/com/videocheak/agent/AgentReviewService.java) · [强杀 Worker 和迟到响应测试](server/src/test/java/com/videocheak/review/BackendAgentWorkerResumeIT.java) |

## 仓库目录

```text
VIDEOCHEAK-public/
├── server/
│   ├── src/main/java/com/videocheak/     Java 业务模块
│   ├── src/main/resources/db/migration/ Flyway 数据库迁移
│   ├── src/main/resources/              服务配置和审核工作台
│   ├── src/test/                        单元测试和集成测试
│   └── openapi*.yaml                    模块一至五的 API 契约
├── inference/                          Python OCR／ASR 服务及依赖
├── scripts/                            Windows 启动、回归和冒烟脚本
├── docs/                               六个业务模块的接口速查
├── evaluation/                         测评汇总及复现说明
├── compose.yaml                        本地中间件
└── .env.example                        配置模板
```

## 快速复现

第一次了解项目时，可以先跑隔离测试。需要 **JDK 21 或更高版本、Maven、Docker Desktop、FFmpeg、ffprobe**。启动 Docker Desktop，并确认 `mvn.cmd`、`ffmpeg.exe`、`ffprobe.exe` 在 `PATH` 上。下列命令在 Windows PowerShell 运行。

```powershell
git clone https://github.com/1Claire2/VIDEOCHEAK-public.git
Set-Location .\VIDEOCHEAK-public

java -version
mvn -v
docker version
ffmpeg -version
ffprobe -version

# 两个 MinIO 分片、Agent 建议、三人投票、公开播放和末票重放
powershell.exe -NoProfile -File .\scripts\run-backend-publication-e2e.ps1

# 强杀正在处理第三个候选的 Worker，以及过期 Worker 迟到
powershell.exe -NoProfile -File .\scripts\run-backend-publication-e2e.ps1 -AgentWorkerResume
```

脚本会用随机本机端口和临时凭据启动独立容器，执行 Flyway 迁移，结束后清理本轮容器和匿名卷。首次运行会拉取 Docker 镜像和 Maven 依赖。发布测试用四秒合成视频及本地模拟 OCR／Agent。续跑测试从预置证据开始，用本地假模型。两组测试都无需 `.env` 或模型 API Key。

正常预期分别是 **1 个用例通过**与 **2 个用例通过**。测试报告在 `server/target/surefire-reports/`，按 [发布测试](server/src/test/java/com/videocheak/human/BackendPublicationE2EIT.java) 与 [续跑测试](server/src/test/java/com/videocheak/review/BackendAgentWorkerResumeIT.java) 类名查找。

## 本地开发

### 1. 配置并启动中间件

```powershell
Copy-Item .env.example .env
notepad .env
```

将模板中的数据库、Redis、RabbitMQ、MinIO 占位值改成本机配置。已有 `.env` 时直接编辑它。对首次 Compose 启动，至少配置下列值：

| 变量 | 用途 |
| --- | --- |
| `DB_PASSWORD`、`MYSQL_ROOT_PASSWORD` | 应用账号密码、Docker 内 MySQL 初始化密码 |
| `REDIS_PASSWORD` | Redis 连接密码 |
| `RABBITMQ_USER`、`RABBITMQ_PASSWORD` | RabbitMQ 应用账号 |
| `MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY` | MinIO 凭据 |
| `FFMPEG_PATH`、`FFPROBE_PATH` | 默认从 `PATH` 查找，也可填可执行文件路径 |

```powershell
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d
docker compose --env-file .env ps
```

| 服务 | 本机默认地址 |
| --- | --- |
| Java 后端 | `http://127.0.0.1:8080` |
| 审核工作台 | `http://127.0.0.1:8080/review-workbench` |
| MySQL | `127.0.0.1:3306` |
| Redis | `127.0.0.1:6379` |
| RabbitMQ / 管理页 | `127.0.0.1:5672` / `http://127.0.0.1:15672` |
| MinIO API / 控制台 | `http://127.0.0.1:9000` / `http://127.0.0.1:9001` |
| Python 推理服务 | `http://127.0.0.1:8091` |

如果默认端口已有服务，选用已有实例并让 `.env` 对应其连接参数，或者为自己的 Compose 修改端口映射及连接地址。首次启动时，Flyway 会迁移 `videocheak` 数据库。

### 2. 选择运行方式

**只调接口或打开工作台**时，可暂停后台定时任务和 RabbitMQ 监听。在准备启动 Java 的终端执行：

```powershell
$env:APP_SCHEDULING_ENABLED = 'false'
$env:SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP = 'false'
```

此时可以做注册、登录和接口联调。提交上传后，异步合并与分析会等待后台恢复。

**完整本地分析**需要在单独终端启动 OCR／ASR 服务，并用一个启用后台任务的新终端运行 Java。在仓库根目录执行：

```powershell
py -3.11 -m venv .\inference\.venv
.\inference\.venv\Scripts\python.exe -m pip install -r .\inference\requirements.txt
.\inference\.venv\Scripts\python.exe -m uvicorn inference.app:app --host 127.0.0.1 --port 8091
```

首次启动会下载模型权重。Java 通过 `INFERENCE_URL` 访问该服务。[推理接口和依赖](inference/README.md)

真实模型在 `.env` 中配置 `AGENT_MODEL_URL`、`AGENT_MODEL_NAME` 和 `AGENT_API_KEY`。外部模型可能收到候选文字和证据截图，只用获准外发的素材。开发阶段可在另一个终端用 `py -3.11 .\scripts\mock-agent-model.py` 启动项目自带的假模型，将 `AGENT_MODEL_URL` 指向 `http://127.0.0.1:8092/v1/chat/completions`，`AGENT_MODEL_NAME` 填 `local-test-model`，API Key 可以留空。假模型响应只用来调流程。

### 3. 启动 Java

首次需要管理员时，在启动 Java 的 PowerShell 设置用户名和初始密码。账号首次登录后须修改密码。

```powershell
$env:BOOTSTRAP_ADMIN_USERNAME = 'demo_admin'
$pw = Read-Host '输入本机管理员初始密码（至少 12 字符）' -AsSecureString
$env:BOOTSTRAP_ADMIN_PASSWORD = [System.Net.NetworkCredential]::new('', $pw).Password

powershell.exe -NoProfile -File .\scripts\run-local.ps1
```

不需要初始化管理员时，直接运行最后一条。终止服务后，用 `Remove-Item Env:BOOTSTRAP_ADMIN_PASSWORD,Env:BOOTSTRAP_ADMIN_USERNAME -ErrorAction SilentlyContinue` 清除本次终端变量。

## 接口与使用示例

### 先确认登录接口

Java 启动后，在另一个终端运行下列命令。它会创建一个测试上传者，检查登录、当前用户查询、管理员接口权限和退出。

```powershell
py -3.11 .\scripts\smoke-auth.py
```

手动调试时，API 基础路径是 `/api/v1`。先请求 `GET /auth/csrf` 并保留会话 Cookie，写请求带 `X-CSRF-TOKEN`。登录后重新取 token。响应中的 `code` 用来判断业务结果，`requestId` 可用于排查。

### 从接口走一遍业务

1. **创建上传。** 调用 `POST /videos/uploads`，传入客户端请求 ID、名称、大小和内容类型，记录返回的上传会话 ID。
2. **直传分片。** 对每一片调用 `POST /videos/uploads/{id}/parts/{number}/url` 获取地址和签名所需请求头，随后 PUT 分片字节到 MinIO。断线后通过 `GET /videos/uploads/{id}` 查询进度。
3. **完成并查看任务。** 调用 `POST /videos/uploads/{id}/complete`，轮询上传会话至 `READY`，用返回的视频 ID 查询 `GET /videos/{videoId}/review-task`。
4. **领取并审核。** 用管理员接口创建三个 `REVIEWER` 账号，完成首次密码修改后分别登录工作台。领取案件、检查完整视频、查看时间戳证据并独立投票。出现分歧时，由第四名审核员进入裁决队列。
5. **获取发布结果。** 所有者通过 `GET /videos/{videoId}/review-result` 查看结果。发布后可匿名调用 `GET /public/videos/{videoId}/playback-url` 获取短时地址。

| 模块 | 阅读入口 |
| --- | --- |
| 用户、登录、管理员 | [速查](docs/01-用户与权限模块接口速查.md) · [OpenAPI](server/openapi.yaml) |
| 上传与视频资源 | [速查](docs/02-视频上传与资源管理模块接口速查.md) · [OpenAPI](server/openapi-media.yaml) |
| 审核任务 | [速查](docs/03-审核任务与消息调度模块接口速查.md) · [OpenAPI](server/openapi-review.yaml) |
| 原始证据与覆盖 | [速查](docs/04-广告引流证据采集模块接口速查.md) · [OpenAPI](server/openapi-analysis.yaml) |
| Agent 结果与补查 | [速查](docs/05-Agent辅助判定与审核分流模块接口速查.md) · [OpenAPI](server/openapi-agent.yaml) |
| 人工审核与发布 | [速查](docs/06-三人审核与发布模块接口速查.md) |

## 测试与测评

```powershell
# 常规 Java 测试
mvn -f .\server\pom.xml test

# 单独运行账号、媒体探测等常规测试
mvn -f .\server\pom.xml '-Dtest=FieldsTest,MediaProbeTest' test
```

| 验证 | 结果 | 统计条件 |
| --- | --- | --- |
| 常规 Java 回归 | 59/59 通过 | Maven 常规测试集 |
| 后端正确性与故障恢复专项 | 16/16 通过 | 定向覆盖重复投递、租约恢复、并发人工审核和失败原件清理，含部分常规用例 |
| 上传到可审核 | 90/90 到达 `READY`，P50 **28.01 秒**，P95 **47.82 秒** | 9 个约 20 分钟的文件各上传 10 次，同机、单客户端顺序执行。从发起上传到首次发现 `READY` |
| 广告引流 Agent 评测 | 20/20 完成，17/20 有明确自动建议，明确建议中 17/17 与 AI 参考一致 | 已上传视频的单路评测，另有 3 条转人工。参考标签由 AI 生成 |
| 上传到发布端到端 | 1/1 通过 | 短合成视频走两片直传与三票；重放末票后仍只有一份决定和一次发布 |
| Agent Worker 续跑 | 2/2 通过 | 强杀和迟到两种场景，候选调用顺序均为 `1、2、3、3、4、5` |

[测评说明](evaluation/README.md)列出了详细口径。上传 P95 截止到可审核状态，与人工发布耗时是两个不同指标。合成测试和本地假模型用于验证流程与故障恢复，Agent 效果以独立样本和参考标签统计。

## 排查入口

| 现象 | 先检查 |
| --- | --- |
| Compose 提示环境变量缺失 | 检查 `.env` 及模板中需要填写的值，再运行 `docker compose --env-file .env config --quiet`。 |
| 登录成功但写接口返回 403 | 检查是否保留登录 Cookie，以及登录后是否重新获取 CSRF Token。 |
| 上传完成后长时间没到 `READY` | 检查 Java 定时任务是否启用、`ffprobe` 是否可运行、MinIO 连通性和上传状态的失败字段。 |
| `READY` 后没有审核结果 | 检查 RabbitMQ 监听是否启用，查看任务的当前阶段、错误原因、推理服务和模型配置。 |
| 工作台打开但队列为空 | 确认已登录审核员账号、选择正确队列，并确认测试视频已进入人工审核。 |
| 想排除真实推理服务的影响 | 先跑隔离发布和续跑测试，从 `server/target/surefire-reports/` 查看断言和失败日志。 |

部署和运行配置入口见[服务说明](server/README.md)和 [.env.example](.env.example)。
