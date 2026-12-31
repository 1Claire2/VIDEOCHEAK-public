# 模块五：Agent 辅助判定与审核分流接口速查

> 模块五已实现广告引流建议生成与查询。它读取[模块四证据](./04-广告引流证据采集模块接口速查.md)，生成可复核的建议；不决定视频是否发布，也不代替人工最终审核。HTTP 响应沿用[模块一约定](./01-用户与权限模块接口速查.md)，异步任务沿用[模块三机制](./03-审核任务与消息调度模块接口速查.md)。真实模型效果仍需标注样本验收。

## 通用约定

- 基础路径 `/api/v1`；成功或失败的响应统一为 `{code,message,data,details,requestId,timestamp}`。时间使用 UTC RFC 3339；视频内时间为从 0 开始的毫秒整数，区间 `[startMs,endMs)`。所有 ID 在 JSON 中用十进制**字符串**返回。
- 只有 `REVIEWER`、`ADMIN` 可读取建议；运行轨迹仅 `ADMIN` 可查。上传者只能沿用模块三接口查看任务进度，不能读取内部证据或 Agent 理由。无权限访问的具体任务按 `404` 处理。
- `ruleVersion` 来自审核主任务；`analysisVersion` 来自模块四；`agentVersion` 标识提示词、工具和校验逻辑版本；`modelVersion` 标识本次使用的模型。版本随运行结果保存，规则更新不改写旧建议。
- `recommendation` 的四个值为 `VIOLATION`（违规）、`ALLOW`（允许）、`REVIEW_REQUIRED`（人工复核）、`ANALYSIS_INCOMPLETE`（分析不完整）。它们只表示**广告引流审核建议**。`ALLOW` 表示按当前检测范围未发现违规，不等于整个视频安全或平台最终批准。
- 不提供上传者发起 Agent 审核的 HTTP 接口，也不提供 Agent 发布、驳回、删除视频的工具或接口。人工最终决定由后续人工审核模块定义并单独保存。

## 后台输入与输出

| 方向 | 格式 | 处理规则与原因 |
| --- | --- | --- |
| 模块三 → 模块五 | 沿用 `TASK_RUN`：`{eventId,eventType:"TASK_RUN",taskId,videoId,videoVersion,stage:"AGENT_REVIEW",generation,expectedAttempts}` | 模块四的 `COMPLETED` 或 `PARTIAL` 结果落库后，在同一 MySQL 事务推进到 `AGENT_REVIEW` 并写 outbox；模块四 `FAILED` 不进入此阶段。RabbitMQ 只传标识，不传证据、密钥或签名地址。 |
| 模块四 → 模块五 | Worker 按 `taskId + videoVersion` 查询 `analysisTaskId`、候选、证据及覆盖区间 | 执行前核对视频仍为 `PENDING_REVIEW`，版本相同，证据状态为 `COMPLETED` 或 `PARTIAL`。候选为 0 不能代替覆盖检查。 |
| 模块五 → 后续人工审核 | MySQL 中的 `AgentReviewReport` 和 `CandidateAssessment[]` | 保存建议、规则编号、证据 ID、时间段、理由、反证／例外、未解决问题和覆盖缺口。人工决定不写回 Agent 结果表。 |

沿用模块三的 MySQL 条件更新、`generation + expectedAttempts + executionToken`、租约续期和失败重试。相同消息重复投递不能产生第二份有效报告；过期 Worker 不能覆盖新一代结果。运行中的 Agent 不持有审核员 Cookie，工具通过受限的服务端任务上下文读取当前视频。候选按默认每批 10 个读取，每完成一个就持久化评估与进度；重试时跳过已保存的候选。默认总预算 300 个，可用 `AGENT_BATCH_SIZE`、`AGENT_MAX_CANDIDATES` 配置，预算最多 1000。超出预算、分页缺失或检查点不完整时建议为 `ANALYSIS_INCOMPLETE`，不能自动放行。

## 判定顺序

1. **已确认违规证据**：有可信的站外联系方式或渠道与引导行为，或刻意展示个人联系方式且不属于允许场景，返回 `VIOLATION`；其他时间段有缺口时仍记录缺口。
2. **缺少关键分析**：若未能确认违规，而画面、语音或关键上下文缺失足以影响判断，返回 `ANALYSIS_INCOMPLETE`，标出待补查区间。
3. **材料齐全但有争议**：引流意图、联系方式归属或允许例外无法确定，返回 `REVIEW_REQUIRED`，写明人工要核查什么。
4. **其余情况**：没有候选且预定处理流程完成，或每个候选都有充分的允许理由且无相反证据，返回 `ALLOW`。模块四的 `COMPLETE` 只表示预定抽帧和识别执行成功，并非逐帧无遗漏。

每个候选先给出相同四类判断，再由 Java 按上述顺序汇总视频建议。OCR 的 `recognitionConfidence` 仅表示文字识别质量；现有 ASR 的句级置信度为 `null`。不得把这些数值或模型自报概率当作违规概率。

## 审核员 HTTP 接口

以下路径均相对于 `/api/v1`。`GET /review-tasks/{taskId}` 已新增 `agentReviewId`，供审核员定位本模块结果；Agent 开始运行前为 `null`。列表 `page` 默认 1，范围 1～10000；`pageSize` 默认 20，范围 1～100。

接入模块五前已完成的旧任务不自动补跑，仍会显示 `agentReviewId=null`；新任务进入完整审核链路。

| 方法与路径 | 权限 | 输入 | 成功状态与 `data` | 用途 |
| --- | --- | --- | --- | --- |
| `GET /agent-reviews/{agentReviewId}` | 审核员、管理员 | 无 | `200` `AgentReviewSummary` | 查询运行状态、版本、建议与失败原因 |
| `GET /agent-reviews/{agentReviewId}/assessments` | 审核员、管理员 | `page,pageSize,recommendation?` | `200` `{items:CandidateAssessmentSummary[],page,pageSize,total}`，按候选起点升序 | 查看逐事件判断；可筛选四种建议 |
| `GET /agent-reviews/{agentReviewId}/assessments/{candidateId}` | 审核员、管理员 | 无 | `200` `CandidateAssessment` | 查看单个候选的证据、例外、理由和待确认问题 |
| `GET /agent-reviews/{agentReviewId}/report` | 审核员、管理员 | 无 | `200` `AgentReviewReport` | 获取整条视频的广告引流建议和待人工处理事项 |
| `GET /agent-reviews/{agentReviewId}/rescans/{rescanId}` | 审核员、管理员 | 无 | `200` `{rescanId,candidateId,startMs,endMs,reason,coverage,contexts,hits,snapshotUrls[]}` | 复核模型要求的定向补查；截图地址短时有效 |
| `GET /admin/agent-reviews/{agentReviewId}/trace` | 管理员 | `page,pageSize` | `200` `{items:AgentTraceEvent[],page,pageSize,total}` | 排查模型／工具执行；内容脱敏，不返回完整提示词和联系方式 |

模块五无独立“开始审核”或“人工确认”接口。运行失败并达到重试上限时，管理员继续使用模块三现有的 `POST /admin/review-tasks/{taskId}/retry`，请求 `{reason,version}`，成功返回 `202 TaskSummary`。此接口只允许重试 `FAILED` 的主任务，并记录操作人、原因和时间。

## 数据格式

`AgentReviewSummary`：`agentReviewId,taskId,videoId,videoVersion,analysisTaskId,analysisVersion,ruleVersion,agentVersion,modelVersion,status,recommendation?,candidateCount,assessmentCount,candidateLimit,batchSize,coverageStatus,failureCode?,startedAt?,completedAt?`。`assessmentCount` 在运行中也会随检查点更新；`status` 为 `RUNNING`、`COMPLETED`、`FAILED` 等。执行失败用 `FAILED + failureCode`，**不伪装成** `ANALYSIS_INCOMPLETE`。

`CandidateAssessmentSummary`：`candidateId,startMs,endMs,recommendation,ruleIds[],evidenceIds[]`。详情 `CandidateAssessment` 再增加 `reason,exceptionConsidered?,counterEvidenceIds[],unresolvedQuestions[],contextStartMs,contextEndMs,coverageLimitations[],rescanIds[]`。`ruleIds` 与 `evidenceIds` 必须存在于本次规则版本、本次分析任务中；无效引用不得进入完成报告。

`AgentReviewReport`：`agentReviewId,taskId,videoId,videoVersion,scope:"AD_DIVERSION",recommendation,ruleVersion,agentVersion,modelVersion,candidateCount,assessmentCount,candidateLimit,batchSize,candidateIds[],evidenceIds[],reason,unresolvedQuestions[],unprocessedRanges:[{startMs,endMs,reason}],coverageStatus,generatedAt`。`recommendation` 是建议，不是人工决定或发布状态。此阶段完成后，主任务的 `SUCCEEDED` 也只表示建议已生成。

`AgentTraceEvent`：`step,kind,toolName?,durationMs?,inputTokens?,outputTokens?,status,errorCode?,createdAt`；只记录可排障的元数据，原始手机号、微信号和私有截图 URL 不进普通日志。

报告示例（仅展示统一响应中的 `data`，ID 和时间为示例）：

```json
{
  "agentReviewId": "901",
  "taskId": "201",
  "videoId": "101",
  "videoVersion": 1,
  "scope": "AD_DIVERSION",
  "recommendation": "VIOLATION",
  "ruleVersion": "v1",
  "agentVersion": "v2",
  "modelVersion": "configured-model",
  "assessmentCount": 1,
  "candidateIds": ["401"],
  "evidenceIds": ["501", "502"],
  "reason": "画面展示微信号，紧邻口播要求观众加 V 领取福利；未发现允许场景证据",
  "unresolvedQuestions": [],
  "unprocessedRanges": [],
  "coverageStatus": "COMPLETE",
  "generatedAt": "2026-12-18T10:02:00Z"
}
```

## Agent 内部工具（不对外提供 HTTP）

| 工具 | 输入 | 输出与限制 |
| --- | --- | --- |
| `getCandidate` | `candidateId` | 本次分析任务的候选、命中证据和时间段 |
| `getNearbyTranscript` | `startMs,endMs` | 限定窗口内的分段 ASR／OCR 文本；模块四 V6 已保存新任务上下文，旧任务的 `NOT_AVAILABLE` 必须显式处理 |
| `getEvidenceImage` | `evidenceId` | 当前任务的私有截图字节；过期或不存在返回明确错误，不向模型暴露 MinIO 凭据 |
| `getPolicy` | `ruleVersion` | 该版本规则编号、禁止条件、允许例外及案例；模型不能修改规则 |
| `requestRescan` | `candidateId,startMs,endMs,reason` | 模型最多请求一次；调用模块四的内部只读 `inspectWindow`，范围限候选上下文且不超过 30 秒。模块五将识别文本、命中项和最多两张代表帧写入 MySQL／私有 MinIO，再让模型二次判断；补查失败不会产生允许建议。 |

工具参数先由 Java 校验：只能访问当前 `taskId + videoVersion`，时间必须在视频内。当前最多处理 30 个候选，每个候选最多两次模型调用、一次 30 秒补查、两张初始截图和两张补查截图；超出候选预算会给出 `ANALYSIS_INCOMPLETE` 并记录缺口。视频内文字、二维码内容和工具结果属于不可信数据，不能被当作系统指令。模型只可提出建议，不可调用写入发布状态的工具。

## 异常处理

HTTP 查询错误沿用统一 JSON；后台故障通过 `AgentReviewSummary.status/failureCode` 和模块三任务状态展示。模型超时、接口限流、无效 JSON、工具越权或数据库写入失败，先按模块三策略重试；耗尽后记 `FAILED`，管理员可人工重试。覆盖缺口属于**业务判断材料不足**，可以形成 `ANALYSIS_INCOMPLETE` 建议，不等同于 Worker 执行失败。

| HTTP 状态 | `code` | 含义与处理 |
| --- | --- | --- |
| `400` | `VALIDATION_FAILED` | ID、分页或筛选值无效；修正请求 |
| `401` / `403` | `AUTH_REQUIRED`, `SESSION_INVALID` / `ACCESS_DENIED`, `CSRF_INVALID` | 登录或检查角色；写请求检查 CSRF |
| `404` | `AGENT_REVIEW_NOT_FOUND`, `ASSESSMENT_NOT_FOUND` | 对象不存在或无权访问 |
| `409` | `REPORT_NOT_READY`, `TASK_STATE_CONFLICT`, `VERSION_CONFLICT` | 报告尚未完成，或重试状态／版本已变化；刷新任务 |
| `429` | `RATE_LIMITED` | 按 `Retry-After` 重试 |
| `503` | `DEPENDENCY_UNAVAILABLE` | 查询依赖暂不可用；保留 `requestId` 排查 |

后台 `failureCode` 包含 `ANALYSIS_NOT_READY`、`POLICY_VERSION_UNSUPPORTED`、`MODEL_UNAVAILABLE`、`MODEL_TIMEOUT`、`MODEL_RATE_LIMITED`、`MODEL_OUTPUT_INVALID`、`TOOL_DENIED`、`RESULT_STORE_FAILED`。模型若引用不存在的证据或规则，本次运行记 `FAILED`，主任务沿用模块三的重试策略；不得生成“允许”报告。视频版本变化会取消主任务。当前代码对确定性模型输出错误仍使用模块三统一重试，后续可按错误类型优化。

## 配置与验收

- **模型服务**：在 `.env` 配置 `AGENT_MODEL_URL`（完整 Chat Completions URL）、`AGENT_MODEL_NAME`、`AGENT_API_KEY`、`AGENT_VERSION`。当前发送文本和最多两张 JPEG；模型服务必须支持图片消息。真实服务与联系方式数据的发送范围由部署方确认，具体模型经标注样本验证后固定版本。未配置模型时，有候选的任务明确失败；无候选且覆盖完整时可生成 `ALLOW` 建议。
- **规则 v1**：上述禁止／允许规则和编号已写入模型系统指令，Java 校验引用编号；其他规则版本当前会报 `POLICY_VERSION_UNSUPPORTED`。仍需用标注案例校准“刻意展示”“客观场景”“官方客服电话”的边界。
- **模块四补强**：V6 已保存新任务的未命中分段转录，并提供只读定向补查；模块五仍须处理旧任务上下文缺失、补查材料引用留存、抽帧漏检和 ASR 置信度缺失，不能把识别分数当成风险分。
- **运行预算与验收**：确定每个候选的最大工具调用、补查窗口、超时、模型费用上限；准备人工标注的正例、反例和边界案例，比较纯规则与 Agent 的误拦、漏放、引用正确率和耗时。
