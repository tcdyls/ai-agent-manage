# 个人多智能体管理平台 · P5 前端接入指南

供独立前端项目开发、联调和验收使用。本文覆盖 **P0 至 P5 的全部 95 个 HTTP 接口**，包括浏览器授权回调和 SSE 连接，并列出 37 种具名 SSE 事件。后端运行在用户的 Windows 电脑上，默认地址为 `http://127.0.0.1:17860`。

| 要实现的功能 | 阅读位置 |
|---|---|
| 连通后端，跑通第一条对话 | [本机连接与请求头](#connection) · [最短联调流程](#quickstart) · [账号授权](#auth) |
| 选择项目、配置模型和推理强度 | [本机项目](#projects) · [模型与推理强度](#models) · [项目审批](#project-approvals) |
| 切换角色、维护记忆、查看历史 | [角色与记忆](#agents) · [会话和消息](#conversations) |
| 发送、追加、中断、排队、恢复和核对 | [任务与按钮状态](#tasks) · [任务中心和排队原因](#center) |
| 生成文件、预览、改版、批准并下载 | [交付方式](#delivery) · [审批中心](#approvals) · [产物与下载](#artifacts) |
| 显示待办、未读角标和 Windows 提醒 | [消息中心](#notifications) · [桌面通知设置](#desktop) |
| 配置监控、接入采集数据、查看策略 | [监控规则](#monitor-rules) · [上报与阈值](#samples) · [事件历史](#monitor-events) · [策略建议](#monitor-advices) |
| 将定稿或摘要交给下一个角色 | [交接预览与确认](#handoffs) · [交接记录](#handoff-history) |
| 复盘任务，在本角色的新会话中继续 | [长期经验](#experiences) · [结构化进度](#checkpoints) · [续接预览与确认](#continuations) · [续接记录](#continuation-history) |
| 同步页面、处理异常并验收 | [SSE 与重连](#events) · [错误处理](#errors) · [联调清单](#checklist) |

### 已有 P0～P4 前端如何升级

- **保留原对话流程。** 继续用 `writer`、`designer` 或自建角色 ID。只传 `{"input":"给出两条标题。"}` 仍是纯文本任务。P0、P1 旧任务按 `TEXT` 展示，旧记录的 `modelFinishedAt` 可能为空，已完成的旧任务不补发通知。
- **先更新共用状态。** 即使当前页面只发文本，也可能遇到同角色的文件交付。角色筛选增至 7 种状态，任务筛选增至 10 种。`WAITING_APPROVAL`、`SAVING` 会出现在角色、任务、会话摘要和排队原因中。不能只按 `RUNNING` 判断角色能否停用。
- **再接文件和消息。** P2 新增 6 个审批接口、3 个产物接口、6 个消息及设置接口。任务详情和完整结果返回 `approvalId`、`artifactId`。审批数量、任务数量和未读数量分别查各自的统计接口。
- **接入 P3 新模块。** 新增 9 个规则与采集接口、4 个监控事件接口、3 个策略建议接口和 5 个角色交接接口。原任务新增 `sourceType`、`sourceId`。原通知新增 7 种类型和 4 个关联 ID。原角色删除预览新增 `monitorRuleCount`。已有页面需要兼容这些字段和枚举，原 49 个接口继续可用。
- **从 P3 升级到 P4。** 增加 5 个经验接口、2 个结构化进度接口、3 个同角色续接接口和 3 种 SSE 事件。保留原 `/progress` 文字进度和 `/resume` 恢复排队。任务来源 `USER` 的 `sourceId` 现在可能有值。角色删除预览新增经验、结构化进度及续接数量。
- **从 P4 升级到 P5。** 新增 6 个项目接口、3 个模型目录及验证接口、6 个默认设置接口和 4 种 SSE 事件。原会话仍未绑定项目。上线前先确认目标后端已支持 P5，旧实例不显示新操作入口。接入时先按所选模型核对验证状态，再把项目和模型设置接入会话，最后分开处理项目操作与平台产物审批。

| 页面操作 | 实际改变 | 成功依据 |
|---|---|---|
| 批准项目操作 | 只同意预览中的单个文件变更或一条命令 | 追踪 `taskStatus`、`errorCode` 和命令的 `executionResult`。项目操作不产生可下载产物 |
| 批准保存平台产物 | 授权后端保存用户刚预览的那个版本 | 审批 `APPROVED` 表示已授权。任务 `COMPLETED` 且有 `artifactId` 才表示保存已核验 |
| 人工核对 | 给 `PENDING_REVIEW` 任务补记结论 | 查看 `reviewResult` 和 `reviewedAt`。核对不会创建文件或再次调用模型 |
| 标记已读 | 改变站内通知的已读状态 | 查看通知 `read`、`readAt`。审批和任务状态不变 |
| 手动分析 | 为当前异常申请一次分析，可能复用已有申请 | 返回 `PENDING` 时等待建议变化。只有仍与当前异常匹配的 `VALID` 建议可作为当前提示 |
| 确认交接 | 创建目标角色的独立会话、任务和交接记录 | `targetTaskId` 表示已受理。执行进度看目标任务，目标文件另行审批 |
| 确认经验 | 将用户核对过的实际结果和结论保存为本角色可用的经验 | `status=CONFIRMED`。后续编辑会使经验回到草稿 |
| 确认续接 | 在同一角色的新会话中，以预览过的材料创建独立任务 | 通过 `targetTaskId` 跟踪新任务，源任务状态不变 |

<a id="connection"></a>
## 1. 本机连接与请求约定

### 独立前端项目如何连接

推荐开发期间直连本机后端。假设前端浏览器地址是 `http://127.0.0.1:5173`，按下表配置。端口 5173 仅作示例，实际值取浏览器的 `location.origin`。

| 项目 | 建议值或要求 |
|---|---|
| 前端请求根地址 | `http://127.0.0.1:17860`，下文路径均从根地址开始，避免重复拼接 `/api` |
| 后端启动参数 | `--platform.allowed-origin=http://127.0.0.1:5173`。填写前端来源，修改后重启后端才生效 |
| 默认跨域行为 | 默认仅同源。只可配置一个额外来源，协议、主机、端口必须完全一致，不加路径或尾斜杠。`localhost` 与 `127.0.0.1` 需区分 |
| 浏览器请求 | 由浏览器发送 `Origin`。无需添加 Bearer Token、API Key、Cookie、`X-Requested-With` 或其他自定义公共头。跨域请求不启用携带凭据模式 |
| 使用前端开发代理时 | 发往后端的 `Host` 必须为 `127.0.0.1:17860` 或 `localhost:17860`，转发的 `Origin` 也要被允许。SSE 路径须支持流式转发且关闭响应缓冲。授权回调仍直接到后端 |

先从前端页面请求 `GET /api/auth/status`。返回 JSON 即说明 REST 可达，未登录也能联调角色和本地历史。再检查 `GET /api/events` 能保持连接。地址栏访问成功而页面请求失败时，先看开发者工具中的请求来源和 OPTIONS 预检。后端根路径没有管理页面。

> 仅适用于可信的单用户本机环境。所有角色共享同一个 ChatGPT 账号。`X-Agent-Id` 用于检查资源归属，不提供身份认证。不要把后端或开发代理暴露到公网。

### 请求与响应

| 请求范围 | 必须携带的业务请求头 |
|---|---|
| `/api/conversations/{conversationId}/…` | `X-Agent-Id: 当前会话所属角色 ID`，包含读取消息、提交任务与读写会话模型设置 |
| `/api/tasks/{taskId}` 及它的所有子路径 | `X-Agent-Id: 当前任务所属角色 ID`，从任务列表进入时取该行的 `agentId`。包括经验详情与写入、进度、续接、交接和任务产物 |
| `/api/approvals/{approvalId}`、`/api/artifacts/{artifactId}` 及各自子路径 | `X-Agent-Id` 取该申请或产物的 `agentId`。任务产物列表也按任务归属传头 |
| `DELETE /api/agents/{agentId}` | `X-Deletion-Token: 本次预览返回的 deletionToken` |
| `POST /api/monitor-rules`、`/api/monitor-rules/{ruleId}`、`/api/monitor-events/{eventId}`、`/api/monitor-advices/{adviceId}` 及其子路径 | `X-Agent-Id` 取规则所属角色。包含样本上报、规则事件查询和手动分析 |
| `GET /api/handoffs/{handoffId}` | `X-Agent-Id` 可为仍可见的来源或目标角色。交接预览、确认走源任务路径，用源角色头 |
| 项目路径、模型目录及验证、平台及角色模型设置、其他角色路径、账号、各模块全局列表及统计、通知及设置、SSE | 无需以上业务头。`/statistics` 是固定路径，不能当作资源 ID。角色筛选通常使用查询参数 `agentId`，交接列表用 `sourceAgentId` 和 `targetAgentId` |

- 有正文时使用 `Content-Type: application/json` 和 UTF-8 JSON。标为“无”的操作不发送请求体。字符串长度按 Java UTF-16 代码单元计。
- 常规成功响应为 HTTP 200，直接读取对象或数组，无统一 `data` 包装。移除项目、删除角色、记忆、监控规则或经验成功均为 **204 空响应**，跳过 JSON 解析。文件下载成功读取二进制，失败读取错误 JSON。回调和 SSE 单独处理。
- 路径中花括号代表实际返回的 ID。项目、角色、会话、任务、消息、记忆、审批、产物、通知、操作记录、监控规则、异常周期、事件、建议、交接、经验和续接的 ID 都按字符串保存。消息 ID 和操作记录 ID 即使全是数字，也不要转换成 JavaScript Number。
- 时间戳为 Unix 毫秒，耗时为毫秒，未发生的时间可能为 `null`。授权入口的 `expiresInSeconds` 单位为秒，删除预览的 `expiresAt` 则是绝对毫秒时间戳。
- 用户草稿按角色和会话分别保存。切换角色后丢弃不属于当前视图的旧请求结果，或只写回原资源缓存。不要把授权链接、回调参数或删除令牌写入浏览器持久存储、埋点和日志。

<a id="quickstart"></a>
## 2. 跑通第一条对话和文件交付

下面使用内置写作助手 `writer`。如果它已被停用或删除，改用角色列表里任一已启用角色的实际 ID。示例数据仅用于说明响应结构。

| 顺序 | 请求与动作 | 前端如何使用结果 |
|---|---|---|
| 1 | 建立 `GET /api/events` 的 EventSource，注册具名事件 | 页面共享一条连接。REST 初始化可并行进行，SSE 暂时失败时仍可查看历史 |
| 2 | 并行查询 `GET /api/auth/status`、`GET /api/agents` | 根据 `status` 展示账号操作。选中角色后保留它的 `id`。导航栏可并行取 `GET /api/approvals/statistics` 的 `pending` 和 `GET /api/notifications/statistics` 的 `unread` |
| 3 | `GET /api/agents/writer/conversations` | 已有会话可直接选用。新会话用 `POST /api/agents/writer/conversations` 发送 `{"title":"第一章大纲"}`，取返回的 `id` |
| 4 | `GET /api/conversations/{conversationId}/messages?limit=50&afterId=0` | 此步起带 `X-Agent-Id: writer`。按消息 ID 建立历史记录，记住提交前的最后一个游标 |
| 5 | 确认授权 `READY`、[所选模型](#models) 已验证、角色启用、会话未归档后，只提交一次下方请求 | 消耗真实套餐用量。用返回的 `id` 关联本次任务，先显示“已入队” |
| 6 | 接收 `task.started`、`message.delta` 等事件 | 按角色、会话、任务分开显示。若事件已到，保留较新的状态 |
| 7 | 结束事件到达后，查询 `GET /api/tasks/{taskId}/result`，并从第 4 步的游标补读消息 | 用持久化结果替换临时输出，刷新会话摘要与任务列表。任务结果看 `task.status` |

**提交示例**（会话 ID 须换成第 3 步取得的值）

```http
POST /api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"input":"给出两条标题。"}
```

**HTTP 200 入队快照**

```json
{
  "id": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "status": "QUEUED",
  "turnId": null,
  "goal": "给出两条标题。",
  "progress": "",
  "errorCode": null,
  "createdAt": 1798000003000,
  "startedAt": null,
  "finishedAt": null,
  "restartPaused": false,
  "reviewedAt": null,
  "reviewResult": null,
  "deliveryType": "TEXT",
  "fileName": null,
  "modelFinishedAt": null,
  "sourceType": "USER",
  "sourceId": null,
  "projectId": null,
  "projectName": null,
  "model": "model-a",
  "reasoningEffort": "medium",
  "modelSource": "PLATFORM",
  "reasoningEffortSource": "MODEL_DEFAULT"
}
```

**提交成功只代表受理。** 后端会在响应返回前启动调度。若同一任务已经收到 `task.started` 或结束事件，迟到的 `QUEUED` 响应只用于关联提交记录，不得把状态改回排队。若提交超时，保留草稿，先按会话查询最近任务并核对目标和时间，避免重复扣用量。

### 再跑通一次文件交付

沿用同一会话和请求头，把第 5 步的请求体换成下方 JSON。模型每次可能生成不同文字，后面的示例用同一份正文演示改版和下载，实际接入一律使用响应中的 ID、版本和摘要。

```json
{"input":"仅回复以下这句中文：春风吹过山谷，溪水流向远方。","deliveryType":"TEXT_FILE","fileName":"原文.txt"}
```

1. 收到 `task.waiting_approval` 或发现任务为 `WAITING_APPROVAL` 后，停止拼接模型增量。用 `GET /api/tasks/{taskId}` 取最新 `approvalId`，再查 `GET /api/approvals/{approvalId}`。
2. 展示完整正文、文件名、目标路径及影响。用户可[修改为定稿.md](#revise)，重新预览后再决定。只有用户明确同意，才向**所看版本**的 `/approve` 提交该版本号。
3. 任务完成后用 `GET /api/tasks/{taskId}/result` 取 `artifactId`，再查文件完整性并[下载](#artifacts)。如收到的是旧审批提醒，先检查该版本是否仍待处理。
4. 所属角色的下一项排队任务可在本次交付结束后继续。用户也可以从消息中心回到任务，无需保持审批弹窗打开。

<a id="auth"></a>
## 3. 账号授权

| 方法 | 路径 | 请求 | 成功结果 |
|---|---|---|---|
| GET | `/api/auth/status` | 无 | `status`、`loggedIn`、`planAuthorized`、`modelVerified` |
| POST | `/api/auth/login` | 无 | `authorizationUrl`、`expiresInSeconds`，当前为 600 秒 |
| GET | `/auth/callback` | 授权方重定向，前端不主动请求 | 成功返回 303，浏览器跳到后端 `/api/auth/status` |
| POST | `/api/auth/verify` | 无 | 验证平台默认模型，校验通过后返回授权状态，占一个执行名额 |
| POST | `/api/auth/logout` | 无 | `status` 和 `revocation`，随后重查完整授权状态与任务队列 |

### 用户点击“连接 ChatGPT”后

1. 请求一次登录入口，用独立浏览器窗口或标签打开服务端返回的完整链接。若弹窗被拦截，提供用户可点击的“继续授权”链接。重复调用登录接口会使上一条未完成的授权链接失效。
2. 浏览器会回到 `http://127.0.0.1:17860/auth/callback`，成功后显示后端状态 JSON。原页面不会自动收到路由跳转或 `postMessage`。禁止前端自行换码或重放回调。
3. 原页面监听 `auth.changed`，窗口重新获得焦点时重查状态。必要时在登录等待期间限时轮询 `/api/auth/status`，超时或用户取消即停止。拒绝授权或换码失败可能保留旧状态，没有状态变化事件。
4. 根据下表显示下一步。验证请求会使用真实套餐，建议由用户主动触发，按钮防重复点击。轮次启动后最多等待 120 秒，客户端还需为进程启动和授权续期留时间。**禁止用 verify 轮询登录状态。**

| `status` | 页面提示和主操作 |
|---|---|
| `NOT_LOGGED_IN` | 未登录，显示“连接 ChatGPT” |
| `PLAN_DENIED` | 未取得套餐权限，保留输入并引导重新授权 |
| `UNVERIFIED` | 已授权，显示“验证模型”。此时不允许发送任务 |
| `READY` | 至少一个模型已验证。提交前按 `GET /api/models` 的 `model` 匹配目标模型并核对 `verified`，仍需检查角色及会话状态 |
| `AUTH_EXPIRED` | 授权已失效，刷新状态后引导重新授权 |
| `USAGE_LIMIT` | 额度不足，保留草稿及等待任务，待额度恢复后验证模型 |

例如下方状态表示登录和套餐授权都已经成功，下一步是验证模型。

```json
{"loggedIn":true,"modelVerified":false,"status":"UNVERIFIED","planAuthorized":true}
```

角色管理、长期记忆和历史查询在未登录时也可使用。主动退出会停止旧进程并取消所有排队任务，包括重启暂停的任务，确认退出前应提示影响。主动退出后待审批的文件或命令申请仍保留，后端不会自动批准。查询审批、确认本地保存和下载已有产物均不需要重新调用模型。直接重新授权同一账号会停止旧进程并保留队列，待验证成功后继续调度。`revocation` 可为 `CONFIRMED`、`UNCONFIRMED`、`NOT_REQUIRED`，远端撤销未确认时应如实提示。

本地数值检测、断流检查与基础告警不依赖模型登录。授权不可用时，策略建议可能为 `SKIPPED`。用户处理授权问题后先核对事件是否仍有效，再决定是否手动分析。经验和进度管理、交接与续接预览不消耗模型用量。首次确认交接或续接需要模型可用。

<a id="projects"></a>
### 3.1 选择本机项目

项目选择器提供“无项目”和已登记项目。第一次添加项目时，请提示用户：绑定后，模型可以按需读取允许访问的代码，读取到的内容可能发送给当前授权模型。后端不会自动发送整个目录。修改文件、执行命令均需[单独审批](#project-approvals)。绝对路径、文件正文和命令输出不应进入前端埋点或错误上报。

| 方法 | 路径 | 请求 | 成功结果 |
|---|---|---|---|
| GET | `/api/projects` | 无 | 项目数组，最近使用的排在前面 |
| POST | `/api/projects` | `{"name":"示例服务","rootPath":"D:\\Work\\demo"}` | 创建的项目对象 |
| GET | `/api/projects/{projectId}` | 无 | 包含当前可用状态的项目对象 |
| PUT | `/api/projects/{projectId}` | `{"name":"订单示例"}` | 只修改显示名称，原项目 ID 和目录不变 |
| DELETE | `/api/projects/{projectId}` | 无 | 204，解除关联，保留本机源文件 |
| GET | `/api/projects/{projectId}/files` | 可选查询 `path=src%2Fmain` | 该层可见目录及文件，省略路径或传 `.` 从根目录开始 |

**添加与展示。** 名称必填、非空白、最多 120 个字符。`rootPath` 必填、最多 2048 个字符，填写后端所在 Windows 电脑上已存在的可读绝对目录。普通网页可提供路径输入框，不能用文件名、浏览器的文件句柄或 `fakepath` 代替绝对目录。拒绝盘符根目录、网络路径、链接重定向、平台数据目录及过大的授权范围。项目对象示例如下。

```json
{
  "id": "614d0091-cb72-46f0-879c-9cdfc3439ddd",
  "name": "示例服务",
  "rootPath": "D:\\Work\\demo",
  "available": true,
  "createdAt": 1798000000000,
  "updatedAt": 1798000000000,
  "lastUsedAt": null
}
```

`available=false` 时，仍可改名、移除、查看历史。禁用新绑定和项目操作，提示检查原目录是否被移动、替换或失去访问权限。不能静默切到另一个目录。相同路径下重新创建的目录也要重新登记，并用新的项目 ID 新建会话。存在排队、运行、中断中、待审批、执行中或待人工核对的任务时，移除会返回 `ACTIVE_TASKS`。

**目录浏览。** 上述 `path` 使用相对路径，最多 1024 个字符。下一层直接取行的 `path`，用 `URLSearchParams` 编码一次。响应中的 `sizeBytes` 为字节数，目录返回 0。单次最多返回 200 项，`truncated=true` 时提示“仅展示部分条目”，不要显示错误的总数。

```json
{
  "items": [
    {"path":"src/main/java","directory":true,"sizeBytes":0},
    {"path":"src/main/README.md","directory":false,"sizeBytes":342}
  ],
  "truncated":false
}
```

前端目录接口只列条目。模型可在项目会话中按文件名检索或读取不超过 128 KiB 的 UTF-8 文本。越界路径、链接、部分构建目录及常见密钥、凭据文件会被拦截。列表可见不代表内容一定可读。

**绑定与切换。** 选中项目后，先用 `GET /api/agents/{agentId}/conversations?projectId=614d0091-cb72-46f0-879c-9cdfc3439ddd` 筛选会话。省略 `projectId` 会返回该角色在当前归档筛选下的全部会话。“无项目”视图按 `projectId == null` 过滤时，要考虑历史会话分页。

向 `POST /api/agents/{agentId}/conversations` 发送以下请求。只需绑定项目时省略模型和强度。新建无项目会话则省略 `projectId` 或传 `null`。`projectId` 最多 64 个字符。

```json
{
  "title": "检查启动逻辑",
  "projectId": "614d0091-cb72-46f0-879c-9cdfc3439ddd",
  "model": "model-a",
  "reasoningEffort": "medium"
}
```

创建与列表返回 `projectId` 和 `projectName`，未绑定时均为 `null`。项目归属由会话固定。切到另一项目时，打开该项目的已有会话或创建新会话，不能改绑旧线程。向任务接口提交时不再附加项目 ID 或绝对目录。草稿、消息和任务按角色及会话分别缓存。角色通用记忆仍按角色共享，普通经验按项目限定。交接、同角色续接和监控任务使用目标角色默认设置，不会自动获得源项目文件访问权。

<a id="models"></a>
### 3.2 模型选择与推理强度

示例中的 `model-a` 和强度仅用来说明字段。`model` 最多 128 个字符，`reasoningEffort` 最多 32 个字符。界面始终读取当前目录，选择值使用 `model`，显示文字使用 `displayName`。不要把目录条目的 `id` 或显示名发送为模型标识。

| 方法 | 路径 | 请求 | 成功结果 |
|---|---|---|---|
| GET | `/api/models` | 无 | 模型数组，含各自的推理强度及验证状态 |
| POST | `/api/models/refresh` | 无 | 重新读取目录并返回数组，不逐个发起推理 |
| POST | `/api/models/verify` | `{"model":"model-a","reasoningEffort":"medium"}` | 对指定模型发起一次实际验证，强度可省略 |
| GET | `/api/model-settings` | 无 | 平台设置 |
| PUT | `/api/model-settings` | 两个可选设置字段 | 替换平台设置 |
| GET | `/api/agents/{agentId}/model-settings` | 无 | 角色设置 |
| PUT | `/api/agents/{agentId}/model-settings` | 两个可选设置字段 | 替换角色设置 |
| GET | `/api/conversations/{conversationId}/model-settings` | `X-Agent-Id` | 会话设置 |
| PUT | `/api/conversations/{conversationId}/model-settings` | `X-Agent-Id` 和两个可选设置字段 | 替换会话设置，归档会话只读 |

**第一步，填充联动选项。** 登录且取得套餐授权后查询目录。列表中的 `isDefault` 是客户端默认标识。当前会话实际使用哪个模型应查设置的 `effective`。目录响应示例如下。

```json
[
  {
    "id": "catalog-item-a",
    "model": "model-a",
    "displayName": "示例模型 A",
    "description": "示例",
    "isDefault": true,
    "supportedReasoningEfforts": [
      {"reasoningEffort":"medium","description":"常规分析"},
      {"reasoningEffort":"high","description":"深入分析"}
    ],
    "defaultReasoningEffort": "medium",
    "inputModalities": ["text"],
    "verified": false
  }
]
```

切换模型时重新生成强度选项。读取 `supportedReasoningEfforts[].reasoningEffort` 和 `description`，并标注 `defaultReasoningEffort`。新模型不支持原选择时清除旧值，显示新模型默认强度，或让用户重新选择。`inputModalities` 仅描述目录能力，当前任务接口仍提交文本。

**第二步，验证所选模型。** 目录可见只说明有候选项。`verified=false` 时保留草稿并提供验证按钮。验证消耗套餐用量，成功后重查目录，失败时展示错误并保留选择。验证模型 B 不会替换模型 A 的成功记录。只改变合法强度无需重复验证。账号授权或额度变化后重新查询状态及模型列表。不要用 `modelVerified` 推断所有模型都可用。下方是指定模型验证成功的示例。

```json
{"loggedIn":true,"planAuthorized":true,"status":"READY","modelVerified":true,"model":"model-a","reasoningEffort":"medium","verified":true}
```

**第三步，区分默认设置与临时覆盖。** 每个 PUT 都替换当前层。可传 `{"model":"model-a","reasoningEffort":"high"}`。省略字段或传 `null` 会清除该字段在当前层的覆盖值。`{}` 清空当前层。只想改变一个选项且保留另一个选项时，连同本层另一个原始值一起提交。切勿把 `effective` 展开回填，否则会把继承值固化到当前层。

```json
{
  "model": null,
  "reasoningEffort": "high",
  "effective": {
    "model": "model-a",
    "reasoningEffort": "high",
    "modelSource": "AGENT",
    "reasoningEffortSource": "CONVERSATION"
  }
}
```

此例中，会话沿用角色模型，单独设定强度。读取和保存都返回本层原始字段与 `effective`。模型优先级为本次任务 `TASK`、会话 `CONVERSATION`、角色 `AGENT`、平台 `PLATFORM`。平台如未覆盖，先使用后端启动配置，再使用目录默认模型。同一模型下，强度按层继承。切换到不同模型后不继承上一模型的强度，未明确选择时采用新模型默认值，来源为 `MODEL_DEFAULT`。更改上层设置后，重新查询当前角色及会话的有效值。

**第四步，发送任务。** 只想本次使用高强度时，向 `POST /api/conversations/{conversationId}/tasks` 发送下方正文并带 `X-Agent-Id`。也可只传 `reasoningEffort` 沿用当前模型。下一条任务省略这两个字段即可恢复既有设置，无需调用 PUT。

```json
{"input":"阅读启动入口，列出初始化顺序。","deliveryType":"TEXT","model":"model-a","reasoningEffort":"high"}
```

任务快照、列表行、详情和完整结果的 `task` 都包含 `projectId`、`projectName`、`model`、`reasoningEffort`、`modelSource`、`reasoningEffortSource`。它们反映任务提交时的配置，排队期间再改默认值也不改旧任务。追加指令没有模型或强度参数。历史任务可能缺少这些值，显示“未记录”，不要用当前设置补写。对升级前已暂停且未记录模型的排队项，用户手动恢复时后端才首次按当前设置选择并核对模型，恢复后重新查询详情。示例模型和强度需替换为目标实例目录中的真实组合。

<a id="agents"></a>
## 4. 角色与长期记忆

### 角色列表与编辑

| 方法 | 路径 | 参数或正文 | 返回 |
|---|---|---|---|
| GET | `/api/agents` | 可选查询 `keyword`、`status`、`enabled` | 角色数组，按创建顺序，无分页 |
| POST | `/api/agents` | `{"name":"校对助手","description":"终稿校对","prompt":"检查人名一致性。","enabled":true}` | 新角色 |
| GET | `/api/agents/{agentId}` | 无 | 角色详情 |
| PUT | `/api/agents/{agentId}` | `{"name":"校对助手","description":"","prompt":"核对人名和日期。"}` | 更新后的角色 |
| POST | `/api/agents/{agentId}/enable` | 无 | 启用后的角色 |
| POST | `/api/agents/{agentId}/disable` | 无 | 停用后的角色 |
| POST | `/api/agents/{agentId}/deletion-preview` | 无 | 本次影响范围、确认令牌与过期时间 |
| DELETE | `/api/agents/{agentId}` | 仅带 `X-Deletion-Token` 业务头 | 204 |

角色对象含 `id`、`name`、`description`、`prompt`、`enabled`、`status`、`createdAt`、`updatedAt`。兼容原有 `writer`、`designer` 及新建 UUID。同名角色可以共存，选项值和缓存键使用 `id`。

- `name` 必填非空白，最多 64。`prompt` 必填非空白，最多 8000。`description` 最多 512。创建时可省略描述和启用状态，默认空串和 `true`。编辑时三个文本字段都要传，启停单独调用。
- `keyword` 最多 512，按名称或描述包含匹配，忽略大小写。`enabled` 为布尔值，未选时省略。`status` 单选 `IDLE`、`QUEUED`、`RUNNING`、`INTERRUPTING`、`WAITING_APPROVAL`、`SAVING`、`DISABLED`。停用时固定为 `DISABLED`。有后续排队任务时，优先显示当前正在执行、中断、等待审批或保存的任务状态。
- 停用角色仍可查历史、改资料，不可创建会话或提交任务。停用或删除会检查该角色全部会话中的活动任务。`QUEUED`（含重启暂停）、`RUNNING`、`INTERRUPTING`、`WAITING_APPROVAL`、`SAVING` 都会阻止操作。项目任务处于 `PENDING_REVIEW` 时也会阻止操作，无项目任务仍按原规则处理。
- 成功停用角色时，其启用中的监控规则会暂停。重新启用角色不会自动恢复监控，需由用户逐条启用。角色删除后，关联规则、事件、建议和相应通知会隐藏。已确认交给其他角色的材料仍保留在接收方。

### 删除确认弹窗

1. 每次打开弹窗重新预览。展示 `agentId`、`name`、`conversationCount`（含归档）、`messageCount`、`memoryCount`、`taskCount`、`monitorRuleCount`（未删除的关联规则数）、`experienceCount`（经验数）、`checkpointCount`（结构化进度数）、`continuationCount`（续接记录数）、`activeTaskCount`、`activeTaskIds`、`directory` 和 `impact`。有活动任务时先引导处理。
2. 用户确认后才携带当前预览的 `deletionToken` 发起删除。令牌限该角色和影响范围，一次有效，最长 5 分钟。同角色再次预览会替换旧令牌，重启后也需重新预览。关窗、切换角色、超过 `expiresAt` 时丢弃。修改经验或保存结构化进度可能令旧预览失效，即使计数未变也要重新核对。
3. HTTP 409 时按错误码处理，重新预览后仍须用户再次确认。成功后清除该角色的选中态、会话、任务、记忆、经验、结构化进度、续接、审批、产物、监控和通知缓存，刷新交接记录及各项统计。逻辑删除会隐藏关联数据，本机记录和文件仍保留。

### 长期记忆

| 方法 | 路径 | 参数或正文 | 返回 |
|---|---|---|---|
| GET | `/api/agents/{agentId}/memories` | 无 | 按创建时间升序的记忆数组 |
| POST | `/api/agents/{agentId}/memories` | `{"kind":"PREFERENCE","content":"使用第一人称。"}` | 新记忆 |
| PUT | `/api/agents/{agentId}/memories/{memoryId}` | `{"kind":"DECISION","content":"第一章采用第一人称。"}` | 修改后的记忆 |
| DELETE | `/api/agents/{agentId}/memories/{memoryId}` | 无 | 204 |

记忆对象含 `id`、`agentId`、`kind`、`content`、`createdAt`、`updatedAt`。新增和修改都需同时传类型和正文。`PREFERENCE` 表示偏好，`DECISION` 表示已确认决定，正文非空白且最多 4000。提交后主动更新列表，当前没有记忆变更 SSE 事件。

新会话会使用本角色当前记忆。删除记忆会停止后续注入，原线程仍可能保留此前上下文。界面应让用户明确决定哪些内容进入长期记忆。需要将任务采纳情况和实际结果作为依据时，使用[长期经验](#experiences)，不向记忆的 `kind` 添加枚举。

<a id="conversations"></a>
## 5. 会话和消息

| 方法 | 路径 | 参数或正文 | 返回 |
|---|---|---|---|
| GET | `/api/agents/{agentId}/conversations` | 可选查询 `archived=false&limit=50&offset=0`，可加 `projectId` | 按最近更新倒序的会话数组 |
| POST | `/api/agents/{agentId}/conversations` | `{"title":"第一章大纲"}`，可加 `projectId`、`model`、`reasoningEffort` | 新会话 |
| PUT | `/api/conversations/{conversationId}/title` | `{"title":"第一章定稿"}` | 修改后的会话 |
| POST | `/api/conversations/{conversationId}/archive` | 无 | 归档后的会话 |
| POST | `/api/conversations/{conversationId}/unarchive` | 无 | 恢复后的会话 |
| GET | `/api/conversations/{conversationId}/messages` | 可选查询 `limit=50&afterId=0` | 按消息 ID 升序的消息数组 |

会话的 `title` 非空白且最多 120。未指定模型或强度时可离线创建。指定任一项会读取模型目录并校验，不发起推理。创建响应示意如下。

```json
{
  "id": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "agentId": "writer",
  "title": "第一章大纲",
  "threadId": null,
  "lastTaskId": null,
  "lastTaskStatus": null,
  "createdAt": 1798000001000,
  "updatedAt": 1798000001000,
  "archived": false,
  "archivedAt": null,
  "projectId": null,
  "projectName": null
}
```

- 会话列表默认只看未归档，`archived=true` 只看已归档。两个列表单独维护偏移量，`offset` 从 0 开始，`limit` 范围 1～100，默认 50。顶层数组不带总数。会话更新后排序可能改变，刷新第一页并按 ID 去重。
- `threadId` 是只读的底层会话标识。续聊继续向本地会话 `id` 提交。`lastTaskId` 是最近**提交**的任务，同一会话可能有更早的任务正在执行。不要直接把它作为“停止生成”按钮的目标。
- 当前会话内有 `QUEUED`、`RUNNING`、`INTERRUPTING`、`WAITING_APPROVAL` 或 `SAVING` 任务时无法归档。同角色其他会话的活动不阻止本会话归档。归档后允许查看消息和任务结果，要改名、提交或修改任务进度需先取消归档。取消归档不会重发任务。

### 消息分页与显示

初次从 `afterId=0` 读取，`limit` 默认 50，范围 1～100。返回最早一页，下一页传上一页最后一条的字符串 `id`，游标本身不重复返回。接口没有倒序取最后一页的参数。长会话可按页加载到末尾。

```json
[
  {"id":"41","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","role":"USER","content":"给出两条标题。","createdAt":1798000003000},
  {"id":"42","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","role":"ASSISTANT","content":"雨停以后、旧城时钟","createdAt":1798000004000}
]
```

同一任务可有多条 `USER` 消息，包含原始输入和每次追加的要求。助手在同一条 `ASSISTANT` 消息上更新正文。历史记录用消息 `id` 去重，流式临时气泡按 `taskId` 关联，切勿给每个增量创建一条历史消息。用户输入与模型输出均按不可信文本渲染。

<a id="tasks"></a>
## 6. 任务详情与操作

下表所有请求均需 `X-Agent-Id`。除详情与完整结果外，成功时均返回第 2 节的任务快照。

| 方法 | 路径 | 请求体 | 操作用途 |
|---|---|---|---|
| POST | `/api/conversations/{conversationId}/tasks` | `{"input":"给出两条标题。"}` | 可加本次 `model`、`reasoningEffort`，文件交付参数见下表 |
| GET | `/api/tasks/{taskId}` | 无 | 任务详情，驱动按钮、排位和耗时 |
| GET | `/api/tasks/{taskId}/result` | 无 | 任务原文、追加要求、当前已保存的输出 |
| POST | `/api/tasks/{taskId}/steer` | `{"input":"请保留雨景。"}` | 向正在执行的同一轮追加要求 |
| POST | `/api/tasks/{taskId}/interrupt` | 无 | 取消排队、取消待审批申请，或请求中断模型 |
| PUT | `/api/tasks/{taskId}/progress` | `{"progress":"已选定第二个标题。"}` | 保存本任务进度 |
| POST | `/api/tasks/{taskId}/resume` | 无 | 逐条恢复重启时暂停的队列项 |
| POST | `/api/tasks/{taskId}/review` | `{"result":"INTERRUPTED"}` | 用户核对不确定的执行结果 |

<a id="delivery"></a>
### 选择交付方式

`input` 是用户要求，`deliveryType` 控制平台产物交付。仅在对话框里输入“保存成文件”不会改变交付类型。绑定项目的 `TEXT` 任务还可能发起[项目操作审批](#project-approvals)，由本机后端在用户批准后执行。

| `deliveryType` | `fileName` | 完整请求体示例 |
|---|---|---|
| `TEXT`（默认） | 省略或 `null`，不能传空字符串 | `{"input":"给出两条标题。","deliveryType":"TEXT","fileName":null}` |
| `TEXT_FILE` | 必填，扩展名 `.txt` | `{"input":"写一句春日寄语。","deliveryType":"TEXT_FILE","fileName":"原文.txt"}` |
| `MARKDOWN_FILE` | 必填，扩展名 `.md` | `{"input":"用 Markdown 写会议摘要。","deliveryType":"MARKDOWN_FILE","fileName":"摘要.md"}` |

- 文件名最多 120 个 UTF-16 代码单元，扩展名忽略大小写。只传单个文件名。禁用绝对路径、目录分隔符、首尾空白、点开头、控制字符、Windows 非法字符及保留设备名（如 `CON.txt`、`LPT1.md`）。切回纯文本时清掉表单中的文件名。
- 文件任务正常顺序为 `QUEUED → RUNNING → WAITING_APPROVAL → SAVING → COMPLETED`。可能在生成或保存时失败、中断或进入待核对。页面按当前快照更新，不要求每个中间状态都收到 SSE。
- 生成结束后，任务的 `deliveryType`、`fileName` 会随最新审批范围更新。会话消息和结果中的 `output` 保留模型原文。原始任务目标 `goal` 也不因改版而变化。

### 按任务详情决定按钮

| 任务 `status` | 展示 | 可用操作与状态变化 |
|---|---|---|
| `QUEUED` | 排队中 | 可取消。仅 `restartPaused=true` 时可点“恢复排队”，恢复后仍需等待调度 |
| `RUNNING` | 启动中或生成中 | `turnId` 非空后允许“追加要求”和“停止生成”。刚领取任务时它可能仍为 `null` |
| `INTERRUPTING` | 正在中断 | 禁用重复操作，等结束回执。模型若已完成，最终也可能是 `COMPLETED` |
| `WAITING_APPROVAL` | 待审批 | 显示预览、批准、拒绝和取消。只对平台产物显示修改。先核对最新版本，不能追加要求或直接下载 |
| `SAVING` | 保存或执行中 | 禁用取消、修改和决策。等待结果，断线时查详情，不自动重写 |
| `COMPLETED` | 已完成 | 查看结果。有 `artifactId` 时查产物详情。存在 `reviewedAt` 时标注人工核对结论 |
| `INTERRUPTED` | 已中断 | 展示已保存的部分输出及进度 |
| `CANCELLED` | 已取消 | 可能是取消排队、退出授权取消排队、取消待审批任务或拒绝保存。拒绝保存时 `errorCode=APPROVAL_REJECTED`，原文仍可查看 |
| `FAILED` | 执行失败 | 展示 `errorCode` 和已有文本，先检查结果再由用户决定是否新建任务 |
| `PENDING_REVIEW` | 待人工核对 | 先查看结果和进度。纯文本可选 `COMPLETED` 或 `INTERRUPTED`，文件任务只能选 `INTERRUPTED`。不得自动核对或重发 |

**发送与追加**  提交和追加的 `input` 均为非空白字符串，最多 32000。普通发送创建新任务，同一角色忙时进入队列。追加保持原任务 ID 和 `goal`，新增一条用户消息。存在多个任务时，先按当前会话查 `RUNNING` 和 `INTERRUPTING` 任务，取对应详情确认 `turnId`。请求只传本地 ID，禁止用 `turnId` 或 `threadId` 拼接操作路径。

**保存文字进度**  `progress` 必填，最多 4000。传空字符串仅清空本任务记录。同会话的后续任务会取截至该任务最近的非空进度，较早的进度可能再次生效。新建空白会话不带入其他会话的任务进度。分项记录步骤、待决定事项和下一步使用[结构化进度](#checkpoints)。要把用户指定的材料带到新会话，使用[同角色续接](#continuations)。

**恢复与核对**  重启后，普通任务、续接任务和交接任务的排队项仍为 `QUEUED` 且 `restartPaused=true`。原执行中或中断中的任务变为 `PENDING_REVIEW`，常见原因是 `SERVICE_RESTART`。恢复、核对和保存进度要求角色启用且会话未归档。核对不调用模型，保留原 `errorCode` 与 `finishedAt`，另写入 `reviewResult`、`reviewedAt`。已核对任务即使保留错误码，也应按最新状态展示。

重启后，`WAITING_APPROVAL` 保留原申请和版本。项目操作在 `SAVING` 时重启会转为待核对，不会重放。平台文件交付处于 `SAVING` 时只核对已获批准的目标文件，字节数和摘要一致时补记产物并完成，其他情况转为 `PENDING_REVIEW`。前端不自动写文件或重新提交原决定。监控建议具有时效性，重启后既有待生成、生成中或有效的建议会失效。不要用“恢复排队”补发旧建议。

### 同一个任务在不同响应里的字段

| 数据来源 | 任务标识 | 应读取的内容 |
|---|---|---|
| 提交、控制接口及 `task.started` 等任务事件 | `id` | 第 2 节的任务快照，包含 `turnId`、`restartPaused`、核对信息、`deliveryType`、`fileName`、`modelFinishedAt`，不含审批或产物 ID |
| 详情 | `id` | 快照字段平铺在顶层，额外返回 `queueReason`、`agentQueuePosition`、`queuedAt`、`waitingDurationMs`、`durationMs`、`approvalId`、`artifactId` |
| 任务列表 | `items[].taskId` | 有交付类型、文件名和模型结束时间，无 `turnId`、`restartPaused`、`approvalId`、`artifactId`。先取详情再判断按钮 |
| 完整结果 | `task.id` | `task` 为嵌套快照。其余顶层字段见下方示例 |
| 历史消息和 `message.delta` | `taskId` | 消息的 `id` 属于消息本身。流式增量没有消息 ID |

### 通过任务来源定位关联记录

任务快照、详情、列表项和完整结果中的 `task` 都有 `sourceType` 与 `sourceId`。这两个字段由后端生成，普通提交不传。目前任务列表的筛选项仍为第 7 节的六项，不能直接按来源筛选。

| `sourceType` | `sourceId` | 交互 |
|---|---|---|
| `USER` | `null` | 普通对话，包含 P0～P2 的所有历史任务 |
| `USER` | 续接记录 ID | 本任务由[同角色续接](#continuations)创建。用任务 ID 查询续接记录并按 `sourceId` 定位来源 |
| `MONITOR` | 策略建议 ID | 用本任务的 `agentId` 查建议详情。任务即使完成，建议也可能过期或解析失败。不会推送策略原文的 `message.delta` |
| `HANDOFF` | 交接记录 ID | 本任务属于接收方。`goal` 为接收方指令，授权材料看交接详情。来源任务自身类型不随交接改变 |

**完整结果示例**

```json
{
  "task": {
    "id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5",
    "agentId":"writer",
    "conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352",
    "status":"COMPLETED",
    "turnId":"turn-example",
    "goal":"给出两条标题。",
    "progress":"已选定第二个标题。",
    "errorCode":null,
    "createdAt":1798000003000,
    "startedAt":1798000003050,
    "finishedAt":1798000008000,
    "restartPaused":false,
    "reviewedAt":null,
    "reviewResult":null,
    "deliveryType":"TEXT",
    "fileName":null,
    "modelFinishedAt":1798000008000,
    "sourceType":"USER",
    "sourceId":null,
    "projectId":null,
    "projectName":null,
    "model":"model-a",
    "reasoningEffort":"medium",
    "modelSource":"PLATFORM",
    "reasoningEffortSource":"MODEL_DEFAULT"
  },
  "agentName":"写作助手",
  "conversationTitle":"第一章大纲",
  "additionalInputs":["请保留雨景。"],
  "output":"雨停以后、旧城时钟",
  "durationMs":4950,
  "approvalId":null,
  "artifactId":null,
  "operations":[]
}
```

`additionalInputs` 仅包含按写入顺序排列的追加要求。没有追加时为 `[]`。尚无已保存输出时 `output` 为空字符串，执行中、失败或中断也可能有输出。用 `task.status` 判断最终结果。

详情和结果的顶层 `approvalId` 指向最新审批版本，`artifactId` 指向已登记产物，尚不存在时为 `null`。`operations` 仅在完整结果和审批详情里返回，覆盖同一任务的所有审批版本。若文件经过编辑，在“模型原文”显示 `output`，在“交付正文”显示对应审批详情的 `content`。

<a id="center"></a>
## 7. 任务中心与排队原因

| 方法 | 路径 | 参数 | 返回 |
|---|---|---|---|
| GET | `/api/tasks` | 下列六个筛选项，以及 `page`、`pageSize` | `items`、`page`、`pageSize`、`total` |
| GET | `/api/tasks/statistics` | 相同的六个筛选项，无分页参数 | 统计全部符合条件的任务 |

列表与统计均可跨角色查询，无需角色请求头。默认含已停用角色和已归档会话的历史，排除已逻辑删除角色。各类条件同时生效，不使用的参数直接省略。

| 查询参数 | 规则 |
|---|---|
| `agentId`、`conversationId` | 精确匹配本地 ID |
| `status` | 取第 6 节的 10 种状态，可重复传参或用英文逗号分隔，命中任一即可。多选时避免序列化成 `status[]` |
| `keyword` | 匹配原始目标全文，区分大小写，百分号和下划线为普通字符，不搜索回复和追加要求 |
| `startTime`、`endTime` | 按创建时间过滤，包含开始、不含结束。选整天时传当天零点到次日零点的毫秒时间戳 |
| `page`、`pageSize` | 仅列表使用。页码从 1 开始，默认 1。每页 1～100 条，默认 20。筛选变化时重置页码 |

例如查询写作助手正在执行或中断中的任务，可使用 `/api/tasks?agentId=writer&status=RUNNING&status=INTERRUPTING&page=1&pageSize=20`。列表按创建时间倒序，同毫秒内后入队的在前。越界页返回空数组并保留 `total`。

**按排队状态筛选的列表响应示例**

```json
{
  "items": [{
    "taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5",
    "agentId":"writer",
    "agentName":"写作助手",
    "conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352",
    "conversationTitle":"第一章大纲",
    "goal":"给出两条标题。",
    "status":"QUEUED",
    "progress":"",
    "queueReason":"AGENT_BUSY",
    "agentQueuePosition":1,
    "errorCode":null,
    "createdAt":1798000003000,
    "queuedAt":1798000003000,
    "startedAt":null,
    "finishedAt":null,
    "durationMs":null,
    "waitingDurationMs":2200,
    "deliveryType":"TEXT",
    "fileName":null,
    "modelFinishedAt":null,
    "sourceType":"USER",
    "sourceId":null,
    "projectId":null,
    "projectName":null,
    "model":"model-a",
    "reasoningEffort":"medium",
    "modelSource":"PLATFORM",
    "reasoningEffortSource":"MODEL_DEFAULT"
  }],
  "page":1,
  "pageSize":20,
  "total":1
}
```

列表 `goal` 只展示前 120 个字符，全文取详情或结果。`queuedAt` 与 `createdAt` 相同。`waitingDurationMs` 计算至启动、取消或当前时刻，`durationMs` 从 `startedAt` 算到 `modelFinishedAt`，该值为空时使用 `finishedAt` 或当前时刻。未开始时为 `null`。待审批、保存中，模型耗时已经固定，任务结束时间 `finishedAt` 仍可为空。若页面同时展示交付总耗时，应单独使用任务创建和结束时间。

**统计响应示例**

```json
{"total":1,"queued":1,"running":0,"interrupting":0,"completed":0,"failed":0,"interrupted":0,"cancelled":0,"pendingReview":0,"waitingApproval":0,"saving":0}
```

如果需要状态选项卡上的全量计数，统计请求保留其他条件并去掉 `status`。传入 `status` 后其他状态计数都会是 0。列表和统计是两次独立查询，任务切换状态时可短暂不一致。

### 等待原因与下一步

所有角色和验证请求共享 2 个执行名额，同角色跨会话串行。只有排队任务有 `agentQueuePosition`，从 1 开始，表示角色队列中的位置，包含暂停项，不随筛选或翻页改变。

| `queueReason` | 推荐文案或操作 |
|---|---|
| `RESTART_PAUSED` | 服务重启后已暂停，可恢复或取消 |
| `WAITING_APPROVAL` | 同角色有任务等待审批。跨会话查该角色的待审批任务，提供“去审批”入口 |
| `SAVING` | 同角色正在保存文件。等待保存结果，不提供取消保存按钮 |
| `AGENT_BUSY` | 该角色已有任务或前方还有排队项。检查同一角色的其他会话是否有暂停的队首 |
| `GLOBAL_LIMIT` | 执行名额已满，等待其他任务或模型验证结束 |
| `AUTH_REQUIRED` | 检查账号状态并按提示授权 |
| `USAGE_LIMIT` | 等待套餐用量恢复，再验证模型 |
| `MODEL_UNAVAILABLE` | 根据这条任务的 `model` 检查验证状态。用户可验证该模型，无需改动其他角色的设置 |
| `null` | 非排队或暂无明确阻塞原因。排队时可显示“等待调度” |

等待审批或保存期间释放模型名额，其他角色仍可占用两个名额。同角色仍允许新建排队任务。比如任务 B 的 `status=QUEUED`、`queueReason=WAITING_APPROVAL`，需要处理的是前面的任务 A。用 `GET /api/tasks?agentId=writer&status=WAITING_APPROVAL&status=SAVING` 定位 A，不要拿 B 的 ID 去审批。队列先报告重启暂停，再报告同角色交付阻塞，随后才是账号、角色忙和全局容量。

恢复后仍遵循原角色的入队顺序，恢复后面的任务无法跳过暂停的队首。授权或额度问题可能让尚未发给模型的任务从 `RUNNING` 回到 `QUEUED`，发生冲突时重查详情，避免用固定的状态大小比较来判断新旧。

<a id="approvals"></a>
## 8. 文件和命令审批中心

先按审批类型区分平台产物和[项目文件或命令](#project-approvals)。下文以平台产物举例。待办页按 `status=PENDING` 找待处理版本。进入详情后，只有 **`status=PENDING` 且 `taskStatus=WAITING_APPROVAL`** 才展示决策按钮。审批对象的 `id` 是本版本的审批 ID，关联任务使用 `taskId`。从任务或通知进入时取 `approvalId`。

| 方法 | 路径 | 查询或正文 | 返回 |
|---|---|---|---|
| GET | `/api/approvals` | 可选 `agentId`、`taskId`、`status`、`page`、`pageSize` | `{items, page, pageSize, total}` |
| GET | `/api/approvals/statistics` | 可选 `agentId`、`taskId`、`status` | 按审批版本统计 |
| GET | `/api/approvals/{approvalId}` | 无 | 当前版本的完整详情 |
| PUT | `/api/approvals/{approvalId}/scope` | 当前版本和新范围，见下方示例 | 新版本的完整详情 |
| POST | `/api/approvals/{approvalId}/approve` | 仅 `{"version":1}`，使用预览版本号 | 同一版本的最新详情，继续检查任务状态 |
| POST | `/api/approvals/{approvalId}/reject` | 仅 `{"version":1}`，使用预览版本号 | 被拒绝版本的详情 |

列表和统计可以跨角色查询，无需角色头。**后四项带申请所属角色的 `X-Agent-Id`**，不要用当前侧边栏选中的角色替代。筛选条件取交集，`status` 仅支持一个审批状态。按申请时间倒序，同毫秒后创建的在前。`page` 从 1 开始，默认 1，`pageSize` 默认 20，范围 1～100。已停用角色、已归档会话仍有历史记录，逻辑删除后隐藏。

| 审批 `status` | 前端处理 |
|---|---|
| `PENDING` | 等待用户决定，没有超时自动批准 |
| `SUPERSEDED` | 这个版本已被替换。可查看旧正文，通过任务详情定位最新版 |
| `APPROVED` | 已授权。继续检查 `taskStatus`、`artifactId`、`errorCode` |
| `REJECTED` | 用户拒绝保存，任务为 `CANCELLED`，原因是 `APPROVAL_REJECTED` |
| `CANCELLED` | 等待审批期间用户取消了任务，申请同时关闭 |

切换统计页签时，保留 `agentId` 和 `taskId`、省略 `status` 可得到各状态计数。下面是一个任务改版一次、尚未批准新版时的统计。一个任务有两个版本，因此 `total=2`、`pending=1`。

```json
{"total":2,"pending":1,"approved":0,"rejected":0,"superseded":1,"cancelled":0}
```

### 从列表打开预览

列表项含 `id`、`taskId`、`agentId`、`conversationId`、`version`、`status`、`taskStatus`、`deliveryType`、`fileName`、`sizeBytes`、`sha256`、`createdAt` 和 `decidedAt`。`version` 从 1 开始，待审批时 `decidedAt` 为 `null`。`taskStatus` 反映关联任务的当前状态，历史版本要另看自己的 `status`。

详情将列表字段和新增字段平铺在同一对象。以下对应第 2 节的 `原文.txt`。应展示角色、任务、版本、文件名、`relativePath`、完整 `content`、UTF-8 字节数、摘要、`impact` 和 `verification`。建议保留原始换行，Markdown 预览应禁用未过滤的 HTML，并提供原文视图。

```json
{
  "id": "4c5900ab-baff-47d8-8ff6-416a14e78f85",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "version": 1,
  "status": "PENDING",
  "taskStatus": "WAITING_APPROVAL",
  "deliveryType": "TEXT_FILE",
  "fileName": "原文.txt",
  "sizeBytes": 42,
  "sha256": "e38c4292d17cd484fb283404cd2862b5aafc0a96451ed05b8fd8a8963f3c8a5d",
  "createdAt": 1798012604674,
  "decidedAt": null,
  "content": "春风吹过山谷，溪水流向远方。",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/原文.txt",
  "action": "SAVE_TEXT_FILE",
  "impact": "仅新增一份文件，禁止覆盖已有文件。",
  "verification": "保存后核对文件大小和 SHA-256 内容摘要。",
  "artifactId": null,
  "errorCode": null,
  "projectOperation": null,
  "executionResult": null,
  "operations": [
    {
      "id": "3",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "4c5900ab-baff-47d8-8ff6-416a14e78f85",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798012604674
    }
  ]
}
```

`action=SAVE_TEXT_FILE` 表示本次授权仅用于新增一份文本文件。`operations` 是该任务所有版本的操作记录，按操作记录 ID 升序。操作的 `id`、`taskId`、`approvalId` 均为字符串。动作包括 `REQUEST` 申请、`REVISE` 旧版失效、`APPROVE` 批准、`REJECT` 拒绝、`CANCEL` 取消、`SAVE` 保存、`RECOVER` 重启核验。`result` 记录审批状态、保存结果或错误码，`createdAt` 是操作时间。

<a id="revise"></a>
### 修改平台产物范围后重新确认

用户把原文改为 Markdown，在正文前增加标题。提交时用刚才打开的审批 ID，**修改成功只产生新申请**。

```http
PUT /api/approvals/4c5900ab-baff-47d8-8ff6-416a14e78f85/scope HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"version":1,"deliveryType":"MARKDOWN_FILE","fileName":"定稿.md","content":"# 山谷\n\n春风吹过山谷，溪水流向远方。"}
```

- 必须传当前 `version`、`deliveryType` 和 `fileName`。交付类型只能为 `TEXT_FILE` 或 `MARKDOWN_FILE`，文件名规则与提交时一致。只改文件名时可省略 `content` 或传 `null`，沿用这个版本的正文。主动改正文时需为有效非空白文本，最多 32000 个 UTF-16 代码单元。
- 返回新详情，示例中 `id=b1384938-8b97-4a49-b31f-f349e821cc04`、`version=2`、`status=PENDING`、`sizeBytes=52`。旧版变为 `SUPERSEDED`。任务 ID 不变，模型不会再运行。重置之前的勾选或确认状态，让用户重新核对新正文、目标和摘要。
- 审批页若收到更新事件，不要在用户点击同意时悄悄换成最新 ID。固定用户已阅读的 `agentId + id + version`。发现版本变化时禁用旧操作，明确提示刷新和重新确认。

### 同意、拒绝或取消

只有在用户看过第二版并选择同意后，才发送以下请求。批准与拒绝的请求体都只允许 `version`，必须为正整数。`"2"`、`2.0`、额外的 `content` 或 `fileName`（即使是 `null`）都会导致 HTTP 400。不要把详情或编辑表单直接提交。

```http
POST /api/approvals/b1384938-8b97-4a49-b31f-f349e821cc04/approve HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"version":2}
```

| 场景 | 显示与下一步 |
|---|---|
| 同意返回 HTTP 200、`APPROVED`、`taskStatus=SAVING` | 显示“正在保存”，等事件或查询任务详情。此时不可取消 |
| `COMPLETED` 且当前版有 `artifactId` | 显示“已保存”，再查[产物详情](#artifacts)决定能否下载。示例模型原文为“春风吹过山谷，溪水流向远方。”，文件多了标题和换行 |
| `FAILED` | 显示失败原因。`FILE_EXISTS`、`UNSAFE_PATH`、`WRITE_FAILED` 分别提示文件已存在、路径不安全、写入失败。不要提示已交付 |
| `PENDING_REVIEW` | 文件可能已经写入。展示 `WRITE_UNCERTAIN` 或 `SERVICE_RESTART`，引导核对本机文件。不自动重写，不允许手动标记为文件已交付 |
| 用户选择拒绝 | 对同一待处理版本改调 `/reject`，请求体格式相同。与批准互斥，保留对话和原文，不新建文件 |
| 用户选择取消任务 | 等待期间调用 `POST /api/tasks/{taskId}/interrupt`，无请求体。取消按任务生效，不传审批版本。任务和申请均为 `CANCELLED` |

同一版本重复提交相同决定会返回当前详情。请求超时先重新查询详情和任务，避免在状态不明时重发。决定相反、旧版失效或版本冲突时返回 409。以下是对新版 ID 提交旧版本号的错误示例，**不要替用户换成新版本重试**。

```json
{"code":"APPROVAL_VERSION_MISMATCH","message":"审批版本不匹配，请重新核对"}
```

<a id="project-approvals"></a>
### 8.1 项目文件与命令的审批

只有已绑定项目的 `TEXT` 任务能提出项目操作。用户可在输入框中要求“请在现有的 docs 目录下新增 quickstart.md，内容为运行说明，先提交修改申请”或“申请运行 git --version 查看 Git 版本”。每条任务最多提出一项操作。模型输出中的代码块或命令字符串没有执行权限，前端不要解析文本生成审批，也不要直接调用本机终端。

1. 收到 `task.waiting_approval` 后按任务详情的 `approvalId` 加载审批。**用审批的 `deliveryType` 分流**，任务本身的 `deliveryType` 仍为 `TEXT`。审批列表的 `fileName` 仅用于展示文件相对路径或命令摘要。
2. 审批详情的 `projectOperation` 包含 `projectId`、`action`、`reason`、`impact`、`verification` 以及互斥的 `change` 和 `command`。按项目 ID 取名称与路径，一起展示角色、任务、用途、影响和验证方式。按普通文本转义显示全部代码和命令输出。顶层 `content` 为 `null`，顶层 `sizeBytes`、`sha256` 对应整份操作申请。
3. 禁止项目操作改版。需换文件、修改正文或命令时，先拒绝或取消原申请，再由用户提交新任务并重新预览。审批请求只带 `{"version":1}` 中的实际版本号，走第 8 节的批准或拒绝接口。每次授权仅绑定当前申请。不要提供“以后始终允许”。
4. 等待期间可取消任务。审批转为 `APPROVED` 后，按 `taskStatus` 展示正在执行、完成、失败或待核对。项目操作不会生成 `artifactId`，不要显示平台产物下载按钮。后续分析或下一项操作由用户另发任务。

**文件审批 `PROJECT_FILE`。** 展示 `change.path`、原文 `before`、完整目标内容 `after` 和行差异 `diff`。`change.sha256` 是原文件内容摘要。`before=null` 且 `sha256=null` 表示仅新增，`before=""` 表示修改已有空文件。一次只处理一个文件，父目录必须已存在，不支持删除或移动。审批前源文件已被改动时，执行可能返回 `taskStatus=FAILED` 和 `errorCode=PROJECT_FILE_CHANGED`。保留当前文件，要求用户重新发起任务。下方仅展示新增文件时的 `projectOperation` 对象。

```json
{
  "projectId":"614d0091-cb72-46f0-879c-9cdfc3439ddd",
  "action":"PROJECT_FILE",
  "reason":"补充示例项目的说明",
  "impact":"在已有 docs 目录新增 quickstart.md",
  "verification":"核对新文件正文",
  "change":{
    "path":"docs/quickstart.md",
    "before":null,
    "after":"# 运行说明\n",
    "diff":"@@ -0,0 +1,1 @@\n+# 运行说明\n",
    "sha256":null
  },
  "command":null
}
```

**命令审批 `PROJECT_COMMAND`。** 展示 `projectOperation.command` 里的 `projectRoot`、实际工作目录 `cwd`、程序 `executable`、参数数组 `command`、程序摘要 `sha256` 和适用时的 `indexSha256`。工作目录与项目目录可能不同。保留参数边界，不从命令摘要拼接可执行字符串。此版本只允许以下组合。

| `projectOperation.command.command` | 操作用途 |
|---|---|
| `["java","--version"]` | 查询后端使用的 Java 版本 |
| `["git","--version"]` | 查询本机受支持的 Git 版本 |
| `["git","ls-files","--cached"]` | 从隔离的项目 Git 索引副本读取已跟踪文件名，过滤受限路径 |

没有通用 shell、Maven 构建或任意参数入口。程序或索引在审批期间发生变化可能返回 `COMMAND_CHANGED`，原申请不得重放。实际执行后从**审批详情顶层**读取 `executionResult`。下方为命令成功的结构示例。

```json
{"exitCode":0,"timedOut":false,"output":"git version 2.48.1.windows.1\n","durationMs":52,"truncated":false}
```

命令执行时限 10 秒，输出上限 16 KiB，`truncated=true` 时标记输出不完整。`executionResult=null` 时不可推定已成功。非零退出码视为失败。`COMMAND_TIMEOUT`、`COMMAND_UNCERTAIN`、`WRITE_UNCERTAIN` 或执行中的服务重启可导致 `PENDING_REVIEW`。请先核对执行记录及本机状态，避免重放。仍待审批就重启的申请继续等待用户决定。

<a id="artifacts"></a>
## 9. 产物与下载

| 方法 | 路径 | 成功时读取 |
|---|---|---|
| GET | `/api/tasks/{taskId}/artifacts` | 产物数组。当前最多一个，纯文本、未批准或尚未核验的任务返回 `[]` |
| GET | `/api/artifacts/{artifactId}` | 产物对象和本次检查的 `integrity` |
| GET | `/api/artifacts/{artifactId}/download` | HTTP 200 附件，`application/octet-stream`，按二进制读取 |

三个接口都带所属角色的 `X-Agent-Id`，无请求体。可用任务详情、完整结果、获批版本或通知中的 `artifactId`，也可从产物列表的顶层数组取元素 `id`。停用和归档不影响历史查询。资源不存在、角色已删除或归属不符时返回 404。

**第 8 节完成交付后的产物详情**

```json
{
  "id": "65b8c750-3299-4e23-8e90-4372b1d88a74",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "fileName": "定稿.md",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/定稿.md",
  "sizeBytes": 52,
  "sha256": "c886499aba9bc95121e1d22f3b6af00632ae7b2571f45ca4dcadfbaecd88ce57",
  "createdAt": 1798012619161,
  "integrity": "VERIFIED"
}
```

`relativePath` 仅用于展示本机数据目录下的位置，不能拼成下载地址或提交任意磁盘路径。`sizeBytes` 和 `sha256` 描述保存时的原始 UTF-8 文件。文件后续可能被移走或修改，任务仍会保留 `COMPLETED`，产物详情仍可返回 200。

| `integrity` | 交互 | 直接下载时的结果 |
|---|---|---|
| `VERIFIED` | 可下载 | 再次校验通过才返回 200 |
| `MISSING` | 提示文件已移走或丢失 | 409 `ARTIFACT_MISSING` |
| `MODIFIED` | 提示文件大小或摘要已变化 | 409 `ARTIFACT_MODIFIED` |
| `UNAVAILABLE` | 提示路径、文件类型或读取权限异常 | 409 `ARTIFACT_UNAVAILABLE` |

### 浏览器下载步骤

1. 先查详情，再用 `fetch` 或已有请求客户端携带 `X-Agent-Id` 发起下载。普通链接跳转或直接打开后端 URL 无法附加角色头。
2. 先判 HTTP 状态。成功时读取 `Blob`，用对象 URL 触发保存，文件名取产物的 `fileName`。完成后释放对象 URL。后端会发 `Content-Disposition`，但当前跨域配置没有向页面脚本暴露该响应头。
3. 失败时读取错误 JSON，若客户端统一返回 Blob，先转为文本再解析。刷新产物详情，避免把错误正文另存为文件。即使点击前显示可下载，下载瞬间仍可能返回如下错误。

```json
{"code":"ARTIFACT_MODIFIED","message":"产物已丢失、变更或无法读取，请核对本地文件"}
```

<a id="notifications"></a>
## 10. 消息中心与 Windows 提醒

会话消息是用户和模型的对话，站内通知是可标记已读的任务、审批或账号提醒。通知接口均无需 `X-Agent-Id`。导航栏可同时显示“待审批”和“未读”，标记已读不会减少待审批数。

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| GET | `/api/notifications` | 可选 `agentId`、`type`、`read`、`page`、`pageSize` | `{items, page, pageSize, total}` |
| GET | `/api/notifications/statistics` | 可选 `agentId`、`type`，不传分页或 `read` | 如 `{"total":3,"unread":2,"read":1}`，这里的 `read` 是数量 |
| POST | `/api/notifications/{notificationId}/read` | 无 | 更新后的单条通知，重复调用保留首次 `readAt` |
| POST | `/api/notifications/read-all` | 无 | 如 `{"updated":2}`，表示本次实际更新数 |
| GET | `/api/notification-settings` | 无 | 本机账号的七个布尔开关 |
| PUT | `/api/notification-settings` | 七个开关全部提交 | 保存后的完整设置 |

- 列表按创建时间倒序，同一毫秒后写入的在前。`type` 单选，`read=false` 只查未读、`true` 只查已读，省略查全部。指定 `agentId` 会排除账号级提醒。页码从 1 开始，默认 `page=1&pageSize=20`，每页 1～100 条。无结果时 `items=[]`。
- 统计不传 `read` 和分页参数。全局角标用无筛选的 `GET /api/notifications/statistics` 取 `unread`，不要用当前页条数。待审批角标取 `GET /api/approvals/statistics` 的 `pending`。
- **“全部已读”对整个账号生效**，包括其他角色和账号提醒，不受筛选或页码限制。筛选页应明确提示范围。完成后刷新当前列表和全局统计，未读页已空时回到可用页码。已逻辑删除角色的通知不可见。
- 同一任务的结束提醒只记一次。待核对与核对结论分别记一次，新审批版本也有各自的提醒。持续的账号异常在状态切换时提醒，轮询不会不断产生新消息。不会给 P0、P1 历史完成任务补发通知。

### 按通知跳转

例如 `GET /api/notifications?agentId=writer&type=TASK_COMPLETED&read=false&page=1&pageSize=20` 返回的 `items` 中，以下一项指向刚才的文件任务。用通知本身的 `id` 标记已读。没有单独的通知详情接口。

```json
{
  "id": "dde5fc60-e365-4a58-8645-1afd63dc1257",
  "type": "TASK_COMPLETED",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "artifactId": "65b8c750-3299-4e23-8e90-4372b1d88a74",
  "title": "任务已完成",
  "content": "请在任务详情中查看结果。",
  "createdAt": 1798012619164,
  "read": false,
  "readAt": null,
  "desktopStatus": "DISABLED",
  "ruleId": null,
  "eventId": null,
  "adviceId": null,
  "handoffId": null
}
```

| `type` | 点击后执行 |
|---|---|
| `TASK_COMPLETED` | 打开任务结果，有 `artifactId` 时检查文件详情 |
| `TASK_FAILED` | 打开任务错误、已保存文本和进度 |
| `TASK_INTERRUPTED` | 查看中断前已保存内容 |
| `TASK_CANCELLED` | 查看任务取消原因，区分取消排队、取消申请和拒绝保存 |
| `APPROVAL_REQUIRED` | 按 `approvalId` 打开该版详情。若已失效，从任务详情取最新申请，禁止直接批准新版本 |
| `REVIEW_REQUIRED` | 按 `taskId` 读取结果，仍为 `PENDING_REVIEW` 时提供人工核对 |
| `AUTH_REQUIRED` | 重新查账号状态，按授权已过期或未取得套餐权限给出提示 |
| `USAGE_LIMIT` | 展示用量限制，恢复后由用户验证模型 |
| `MONITOR_WARNING`、`MONITOR_CRITICAL` | 按 `eventId` 查预警或升级时的数据，按 `ruleId` 查最新读数 |
| `MONITOR_RECOVERED`、`MONITOR_STALE` | 打开规则及事件记录，撤下失效的建议。断流时展示最后成功采样时间 |
| `ADVICE_READY`、`ADVICE_FAILED` | 打开 `adviceId` 关联的建议详情并检查状态，不从通知摘要猜测内容或时效 |
| `HANDOFF_CREATED` | `agentId`、`conversationId`、`taskId` 指向目标角色一侧。用 `handoffId` 查交接详情，随后按目标任务状态展示 |

资源跳转使用通知的 `agentId` 作为后续详情请求的角色头。`agentId`、`conversationId`、`taskId`、`approvalId`、`artifactId`、`ruleId`、`eventId`、`adviceId`、`handoffId` 均可能为空，账号提醒直接打开账号页。监控建议通过建议通知反馈，不额外发送同一任务的普通结果通知。提醒只描述产生时的情况，打开时重新读取实际状态。角色被删除时关闭失效详情并刷新列表。

<a id="desktop"></a>
### 桌面通知设置

先用 GET 读取设置，用户修改后用 PUT 提交全部七个布尔字段，不能传 `null` 或只提交变更字段。以下是默认值。

```json
{
  "desktopEnabled": false,
  "taskCompleted": true,
  "taskFailed": true,
  "taskInterrupted": false,
  "approvalRequired": true,
  "reviewRequired": true,
  "authRequired": true
}
```

| 设置项 | 控制的 Windows 提醒 |
|---|---|
| `desktopEnabled` | 总开关，关闭时不发送任何桌面提醒 |
| `taskCompleted`、`taskFailed` | 分别控制完成与失败 |
| `taskInterrupted` | 中断和取消，包含拒绝保存 |
| `approvalRequired`、`reviewRequired` | 分别控制待审批与待核对 |
| `authRequired` | 授权异常与用量受限 |

监控事件与建议提醒同时受账号总开关和规则 `desktopEnabled` 控制，不向这七项里添加新字段。`HANDOFF_CREATED` 只发站内通知，目标任务的结束通知仍按原设置处理。当前没有接入 Skydive，界面不要显示“已推送至 Skydive”。

这些设置由本机后端使用，无需申请浏览器通知权限。只影响之后的桌面提醒，站内通知和 SSE 仍正常工作，不补发旧消息。避免页面和后端重复发送系统通知。

`desktopStatus` 可能是 `DISABLED`（开关关闭）、`PENDING`（排队或结果未确认）、`SUBMITTED`（已提交 Windows）、`FAILED`（提交失败）或 `UNAVAILABLE`（桌面环境不可用）。`SUBMITTED` 无法证明用户看到或读过，已读只看 `read` 和 `readAt`。桌面投递异步进行，`notification.created` 可能先返回 `PENDING`，没有专门的投递完成事件。需要结果时刷新列表，不要等待第二次创建事件。

<a id="monitor-rules"></a>
## 11. 监控规则与数值上报

本机采集程序经 HTTP 推送数据，后端判断阈值、检查有效期并记录事件。前端负责配置规则、查看状态和处理提醒。部署后需有程序持续提供实际读数，单独创建规则不会自动采集屏幕或游戏状态。

**P3 各列表通用约定**  规则、事件、建议和交接列表均返回 `items`、`page`、`pageSize`、`total`。页码从 1 开始，默认 `page=1&pageSize=20`，每页 1～100 条。越界页返回空数组并保留总数。筛选项均可选，多个条件取交集，各状态、方向和类型均为单选。筛选变化后回到第一页。

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| GET | `/api/monitor-rules` | `agentId`、`status`、`state`、`page`、`pageSize` | 按创建时间倒序的规则摘要分页 |
| POST | `/api/monitor-rules` | 规则定义，创建时可指定 `enabled` | 新规则详情 |
| GET | `/api/monitor-rules/{ruleId}` | 无 | 定义、运行状态和最新采样 |
| PUT | `/api/monitor-rules/{ruleId}` | 全量提交定义，去掉 `enabled` | 更新后的详情 |
| POST | `/api/monitor-rules/{ruleId}/enable` | 无 | 启用或从暂停恢复后的详情 |
| POST | `/api/monitor-rules/{ruleId}/pause` | 无 | 暂停后的详情 |
| POST | `/api/monitor-rules/{ruleId}/disable` | 无 | 停用后的详情 |
| DELETE | `/api/monitor-rules/{ruleId}` | 无 | 204 空响应，关联历史与通知隐藏 |
| POST | `/api/monitor-rules/{ruleId}/samples` | 一次观测的数值和可选上下文 | 本地检测回执，不等待模型 |

除列表外，以上接口都必须带 `X-Agent-Id`。新建时选取已启用角色，保存后以响应中的 `agentId` 为准。删除规则不需要角色删除令牌，建议用户确认后操作。

### 编辑规则

从 `GET /api/agents?enabled=true` 加载角色选项。示例沿用 `writer`，实际可选择自建的策略助手。这里演示用户已主动开启自动分析的情况，上报异常时可能消耗套餐用量。

```http
POST /api/monitor-rules HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"name":"营地补给","source":"HTTP","target":"北侧营地","metric":"粮食","unit":"份","direction":"BELOW","warningThreshold":30,"criticalThreshold":10,"recoveryThreshold":40,"ttlSeconds":60,"autoAnalyze":true,"goal":"预估返程前是否需要补给","desktopEnabled":false,"stopAt":1893456000000,"enabled":true}
```

| 字段 | 表单校验及默认值 |
|---|---|
| `name`、`target`、`metric` | 分别为规则名、监控对象和指标名，必填非空白，最多 64、128、64 |
| `source`、`unit` | 来源可省略，目前仅 `HTTP`。单位可省略，默认空字符串，最多 32 |
| `direction` | 必填。`BELOW` 低于阈值预警，`ABOVE` 高于阈值预警 |
| `warningThreshold`、`criticalThreshold`、`recoveryThreshold` | 都是必填有限数值。低值预警时严重阈值 < 预警阈值 < 恢复阈值，高值预警时反向排列 |
| `ttlSeconds` | 读数有效期，整数 1～86400 秒，默认 15 秒。上报频率由采集程序决定，建议短于有效期 |
| `goal`、`autoAnalyze` | 目标可省略，默认空字符串，最多 2000。自动建议默认 `false`，开启后仅首次异常和风险升级自动请求分析 |
| `desktopEnabled` | 默认 `false`。与账号同名开关同时开启，才尝试向 Windows 提交该规则的提醒 |
| `stopAt` | 可选，未来的毫秒时间戳。省略或 `null` 表示不设停止时间 |
| `enabled` | 仅创建时可传，默认 `true`。编辑时不要提交，单独调启停接口 |

创建后用返回的 `id` 作为 `ruleId`。编辑前先拉详情，保留计划沿用的可选参数，省略会取默认值。PUT 成功时 `version` 增加，清空上个定义的读数、异常周期和当前建议关联，重新等待新数据。编辑已经到期的规则后还需主动启用。

### 分开显示运行状态和检测状态

| 运行状态 `status` | 页面操作 |
|---|---|
| `ENABLED` | 正在监控，可暂停、停用、编辑或删除 |
| `PAUSED` | 暂停接收。可恢复或停用 |
| `DISABLED` | 已停用。角色启用时可重新开启 |
| `EXPIRED` | 到达停止时间。先修改停止时间或清除到期限制，再启用 |

`state` 描述数据检测结果，包括 `WAITING_DATA` 等待新数据、`NORMAL` 正常、`WARNING` 预警、`CRITICAL` 严重、`STALE` 断流。先判断 `status`。暂停、停用和到期期间不接受新样本，历史读数仍可能存在，不得当作当前值。恢复启用后用新读数判断。

规则详情示例（已收到下方预警样本）。列表项不含 `goal` 和 `context`，其余结构相同。`updatedAt` 是规则修改时间，最近一次有效采集时间看 `observedAt`，接收时间看 `receivedAt`。还没有读数时，`sampleId`、`value`、`observedAt` 和 `receivedAt` 均为 `null`。

```json
{
  "id": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "agentId": "writer",
  "name": "营地补给",
  "source": "HTTP",
  "target": "北侧营地",
  "metric": "粮食",
  "unit": "份",
  "direction": "BELOW",
  "warningThreshold": 30,
  "criticalThreshold": 10,
  "recoveryThreshold": 40,
  "ttlSeconds": 60,
  "autoAnalyze": true,
  "desktopEnabled": false,
  "stopAt": 1893456000000,
  "version": 1,
  "status": "ENABLED",
  "createdAt": 1798000200000,
  "updatedAt": 1798000200000,
  "state": "WARNING",
  "cycleId": "83083d31-5cc2-4b07-97d5-327e5e881a59",
  "currentEventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "sampleId": "supply-0002",
  "value": 25,
  "observedAt": 1798000203000,
  "receivedAt": 1798000203030,
  "validUntil": 1798000263000,
  "goal": "预估返程前是否需要补给",
  "context": {
    "人数": 3,
    "距营地公里": 5,
    "可返程": true,
    "区域": "北侧"
  }
}
```

<a id="samples"></a>
### 上报读数并识别回执

上报通常由本机采集程序完成。联调时使用测试规则和真实的当前毫秒时间戳，**不要照抄示例时间**。同一读数重试沿用同一采集标识。

```http
POST /api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/samples HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"eventId":"supply-0002","value":25,"observedAt":1798000203000,"context":{"人数":3,"距营地公里":5,"可返程":true,"区域":"北侧"}}
```

- 请求 `eventId` 是采集端的样本 ID，必填非空白，最多 128。对应规则和事件响应里的 `sampleId`。`value` 必须为有限 JSON 数值，不能以字符串传输。
- `observedAt` 必填，正整数毫秒。必须晚于上一条有效数据，不早于当前定义的 `updatedAt`，不能晚于服务时间。`validUntil` 从采集时刻加有效期计算。启用后还未采到数据时，该字段给出等待首条数据的截止时间。
- `context` 可省略，传入时为最多 32 项的扁平对象。键非空白且最多 64，值只允许布尔、有限数字或最多 256 的字符串，序列化后总长度不超过 4096。内容可能参与模型分析，只提交相关指标，不含凭据。

**首次预警回执**

```json
{
  "accepted": true,
  "duplicate": false,
  "ruleId": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "state": "WARNING",
  "value": 25,
  "cycleId": "83083d31-5cc2-4b07-97d5-327e5e881a59",
  "currentEventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "eventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "observedAt": 1798000203000,
  "receivedAt": 1798000203030,
  "validUntil": 1798000263000
}
```

响应里的 `eventId` 是**本次新建的平台事件 ID**，未产生新事件时为 `null`。`currentEventId` 指向本周期当前风险事件，正常样本可能没有关联。后端保留最近 128 个采集 ID 用于去重，命中重复时 HTTP 200、`accepted=false`、`duplicate=true`，不延长有效期。更早的重复数据仍受时间顺序和有效期限制。采集端为每个新样本生成新 ID。

### 以低值预警示例核对实时状态

| 最新读数 | `state` | 新事件及自动分析 |
|---|---|---|
| 30 | `NORMAL` | 刚好等于预警阈值，未触发 |
| 25 | `WARNING` | 第一次进入异常，创建异常周期 `cycleId`，请求一次分析 |
| 20、10 | `WARNING` | 同周期不重复触发，等于严重阈值时仍未升级 |
| 9 | `CRITICAL` | 同一周期内升级，旧建议过期，请求新分析 |
| 8、35 | `CRITICAL` | 保留本周期最高风险等级，不重复请求 |
| 40 | `NORMAL` | 达到恢复阈值，生成 `RECOVERED`，关闭周期并撤下旧建议 |
| 25 | `WARNING` | 新周期，可再次分析 |

本地定时检查即使没有新样本也能发现断流。进入 `STALE` 后会提示采集中断，展示最后有效读数和时间，停止将旧建议显示为有效。断流不会自动关闭异常周期，恢复后同等级读数不重复告警。服务重启后先等新读数，已经过期的读数标为 `STALE`，不补发过往事件。

高频采样不逐条推送 SSE。详情页监听状态变化，需要显示连续变化的读数时可在页面可见期间按需刷新规则详情。接口保留最新状态和关键事件，不提供完整的逐秒采样曲线。


<a id="monitor-events"></a>
## 12. 监控事件与策略建议

| 方法 | 路径 | 查询 | 成功返回 |
|---|---|---|---|
| GET | `/api/monitor-rules/{ruleId}/events` | `type`、`page`、`pageSize` | 指定规则的事件摘要分页，需规则所属角色头 |
| GET | `/api/monitor-events` | `agentId`、`ruleId`、`type`、`page`、`pageSize` | 跨角色事件摘要分页 |
| GET | `/api/monitor-events/statistics` | `agentId`、`ruleId`、`type` | 相同筛选范围内的各类事件数 |
| GET | `/api/monitor-events/{eventId}` | 无 | 含上下文的事件详情，需事件所属角色头 |

从事件中心进入详情时使用列表项的 `id` 和 `agentId`。从规则页查看历史时可按 `cycleId` 归拢同一次异常的预警、升级和恢复。事件按生成时间倒序排列，列表项省略 `context`。历史跨越多版定义时，以 `ruleVersion` 标明当时的版本，避免用新阈值重新解释旧事件。

`type` 可选 `WARNING`、`CRITICAL`、`RECOVERED`、`STALE`。统计按事件条数计算，同一周期内的预警、升级、恢复各计一条。只筛选 `WARNING` 时其余项归零，例如 `{"total":1,"warning":1,"critical":0,"recovered":0,"stale":0}`。

**预警详情示例**

```json
{
  "id": "5013028f-ffc6-44e2-8c37-87437b837280",
  "ruleId": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "ruleVersion": 1,
  "agentId": "writer",
  "cycleId": "83083d31-5cc2-4b07-97d5-327e5e881a59",
  "type": "WARNING",
  "sampleId": "supply-0002",
  "value": 25,
  "observedAt": 1798000203000,
  "receivedAt": 1798000203030,
  "createdAt": 1798000203032,
  "detectionMs": 2,
  "context": {
    "人数": 3,
    "距营地公里": 5,
    "可返程": true,
    "区域": "北侧"
  }
}
```

`observedAt`、`receivedAt`、`createdAt` 分别表示采集时间、后端接收时间及生成事件的时间。`detectionMs` 是后两者之差，不包含采集传输、模型推理或消息显示的时间。断流事件的检测耗时为 `null`，没有收到过数据时读数和采样时间也可能为空。

<a id="monitor-advices"></a>
### 策略建议

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| POST | `/api/monitor-events/{eventId}/analyze` | 无，用事件所属角色头 | 本次登记或复用的建议，可能仍在等待 |
| GET | `/api/monitor-advices` | `agentId`、`ruleId`、`eventId`、`status`、`page`、`pageSize` | 每次分析尝试的建议记录，按创建时间倒序分页 |
| GET | `/api/monitor-advices/{adviceId}` | 无，用建议所属角色头 | 最新建议详情，字段同列表项 |

在规则页用 `currentEventId` 查建议。手动分析只适用于当前版本、当前周期仍有效的 `WARNING` 或 `CRITICAL` 事件。点击后临时禁用按钮，保存响应中的 `id` 作为 `adviceId`。等待中、生成中或有效时重复调用会复用当前建议。上次失败、跳过或过期后，如果风险事件仍有效，可由用户重新发起，`attempt` 在同一事件内递增。自动分析关闭时，首次手动请求通常为第 2 次尝试。

| 建议 `status` | 页面行为 |
|---|---|
| `PENDING` | 正在准备或排队，`taskId` 可能为空。等待事件刷新 |
| `GENERATING` | 模型正在分析，展示进度。监控任务不推送模型增量 |
| `VALID` | 展示摘要、建议、理由和备选方案，并标注触发风险等级与时间 |
| `EXPIRED` | 从当前建议区撤下。即使之后收到旧任务的完成事件，也不恢复展示 |
| `FAILED` | 根据 `errorCode` 提示失败原因。`INVALID_ADVICE` 表示回复未通过结构或风险等级校验，任务即使完成也不能用原文代替建议 |
| `SKIPPED` | `AUTO_DISABLED` 表示未启用自动分析。也可能是授权不可用、用户取消或中断，先核对原因 |

**建议详情示例**

```json
{
  "id": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "ruleId": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "eventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "agentId": "writer",
  "riskLevel": "WARNING",
  "attempt": 1,
  "taskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "status": "VALID",
  "summary": "当前粮食剩余 25 份，低于 30 份的预警线。",
  "recommendation": "先确认三人返程所需口粮，再决定是否继续前进。",
  "reason": "距离营地还有 5 公里，仍能返程。",
  "alternative": "若返程消耗无法确认，先返回北侧营地补给。",
  "errorCode": null,
  "createdAt": 1798000203033,
  "startedAt": 1798000203300,
  "finishedAt": 1798000207600,
  "expiredAt": null,
  "durationMs": 4300
}
```

- **展示时效。** 建议内容生成前可为空。只将 `VALID` 且 `eventId` 匹配当前风险事件的建议置顶。规则须为 `ENABLED`，读数仍有效，尚未到停止时间。收到升级、恢复、断流、规则修改或停用事件时及时重查，暂停、到期和重启也会使旧建议失效。
- **查看耗时。** `durationMs` 为 `finishedAt - startedAt`，不含授权检查和排队，缺少起止时间则为 `null`。`expiredAt` 为失效时间。原始模型回复保留在关联任务结果中。
- **区分分析和操作。** 分析使用该角色的独立会话及任务，结合触发值、最新读数、上下文、目标和同版本近期事件。建议只供用户判断，后端不执行建议中的操作。

<a id="handoffs"></a>
## 13. 角色交接

用户可以将一份指定摘要或一份已批准的产物交给另一个角色。源任务须为 `COMPLETED`。源角色和目标角色必须不同且均已启用。目标角色在自己的新会话中使用收到的指令和材料，不继承来源会话、角色记忆、线程、文件读取权或审批授权。

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| POST | `/api/tasks/{taskId}/handoff-preview` | 源角色头，正文见下文 | 本次交接范围、材料全文和有效期 |
| POST | `/api/tasks/{taskId}/handoffs` | 源角色头，正文只传 `handoffId` | 已确认的交接详情，含目标任务 |
| GET | `/api/handoffs` | `sourceAgentId`、`targetAgentId`、`page`、`pageSize` | 跨角色交接摘要分页 |
| GET | `/api/handoffs/{handoffId}` | 源或目标角色头 | 已确认的交接详情 |
| GET | `/api/tasks/{taskId}/handoffs` | 该任务所属角色头，`page`、`pageSize` | 当前任务发出与收到的交接摘要分页 |

### 选择要交接的材料

从已完成任务打开交接表单。选择目标角色 `targetAgentId` 并填写非空白指令 `instruction`。选择一种 `handoffType`，仅提交对应材料字段。指令与材料正文合计最多 32000 个字符。`deliveryType` 和 `fileName` 沿用[任务交付方式](#delivery)，默认 `TEXT` 且不传文件名。目标交付方式与源任务可以不同。

**方式一 · 指定摘要**  `SUMMARY` 提交用户确认的非空白 `summary`。前端不自动附带源任务的所有消息或结果。

```json
{"targetAgentId":"designer","handoffType":"SUMMARY","summary":"以山谷和溪流为主题。","instruction":"给出封面文字建议。"}
```

**方式二 · 已批准产物**  `ARTIFACT` 提交该源任务已批准的 `artifactId`。此处沿用[产物页](#artifacts)的《定稿.md》，请设计师生成新文件。预览时后端会检查产物归属和实际字节，提交时无需读取或上传文件。

```http
POST /api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoff-preview HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"targetAgentId":"designer","instruction":"为定稿设计一份封面文字方案。","handoffType":"ARTIFACT","artifactId":"65b8c750-3299-4e23-8e90-4372b1d88a74","deliveryType":"MARKDOWN_FILE","fileName":"封面方案.md"}
```

**预览响应**

```json
{
  "handoffId": "df103932-d404-4897-98b6-7ce5ecc1e2de",
  "sourceAgentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "targetAgentId": "designer",
  "instruction": "为定稿设计一份封面文字方案。",
  "handoffType": "ARTIFACT",
  "artifactId": "65b8c750-3299-4e23-8e90-4372b1d88a74",
  "content": "# 山谷\n\n春风吹过山谷，溪水流向远方。",
  "sizeBytes": 52,
  "sha256": "c886499aba9bc95121e1d22f3b6af00632ae7b2571f45ca4dcadfbaecd88ce57",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面方案.md",
  "impact": "仅将本次指令与指定材料交给目标角色，创建新会话和任务，可能消耗模型用量。目标任务保存文件前须独立审批。",
  "createdAt": 1798012630000,
  "expiresAt": 1798012930000
}
```

### 用户确认后创建目标任务

1. 展示来源、目标、实际指令与正文、目标交付格式、文件名及 `impact`。`sizeBytes` 和 `sha256` 都针对材料的 UTF-8 字节。预览不创建新会话或任务，不调用模型。
2. 每个源任务只保留最新一份未确认预览，有效 5 分钟。按 `expiresAt` 倒计时。修改任何字段都要重新预览。服务重启或另一个窗口重新预览会使旧预览失效。放弃时关闭弹窗即可。
3. 用户确认后用相同的源任务路径和源角色头发起请求。后端复核模型可用性、参与角色、源任务和产物。确认体不接收额外字段。

```http
POST /api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoffs HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"handoffId":"df103932-d404-4897-98b6-7ce5ecc1e2de"}
```

<a id="handoff-history"></a>
### 交接记录和目标任务

确认成功与详情查询使用相同结构，`id` 即原 `handoffId`。已确认后若因网络问题重复提交相同的源任务、角色和 `handoffId`，后端会返回原记录及最新目标任务状态，不会再创建任务。

```json
{
  "id": "df103932-d404-4897-98b6-7ce5ecc1e2de",
  "sourceAgentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "targetAgentId": "designer",
  "targetConversationId": "58984218-6671-4c32-8d57-bc88d6077078",
  "targetTaskId": "f918298d-d0ab-4d9d-975f-92ed6ac13f7e",
  "targetTaskStatus": "QUEUED",
  "handoffType": "ARTIFACT",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面方案.md",
  "createdAt": 1798012630000,
  "confirmedAt": 1798012635000,
  "instruction": "为定稿设计一份封面文字方案。",
  "sha256": "c886499aba9bc95121e1d22f3b6af00632ae7b2571f45ca4dcadfbaecd88ce57",
  "content": "# 山谷\n\n春风吹过山谷，溪水流向远方。",
  "artifactId": "65b8c750-3299-4e23-8e90-4372b1d88a74"
}
```

- **查看目标进度。** 用 `targetAgentId` 切换角色头，按 `targetConversationId` 和 `targetTaskId` 打开接收方的独立会话与任务。任务 `goal` 只有指令。执行时后端读取已确认的材料快照。接收方需要生成文件时，按[审批中心](#approvals)重新确认文件内容。
- **查看历史。** 列表按 `confirmedAt` 倒序，不含 `instruction`、`content`、`sha256`、`artifactId`。用当前任务 ID 和 `sourceTaskId`、`targetTaskId` 比对方向。记录里的 `deliveryType` 和 `fileName` 反映交接时的要求，后续改版以目标审批和产物为准。
- **处理删除。** 无关角色查详情返回 404。删除任一方后，另一方仍可读已确认的正文。已删除一方的标识和跳转目标会变成 `null`，源角色删除时也隐藏源产物 ID。两方都删除后列表不再显示此记录。

<a id="experiences"></a>
## 14. 长期经验

在已完成任务的结果页提供“记录经验”，在角色页提供“经验列表”。用户填写采纳情况、实际结果和结论，核对后确认。草稿只供查看和修改，确认后才可能供后续任务参考。偏好与已确认决定继续使用[长期记忆](#agents)。

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| GET | `/api/agents/{agentId}/experiences` | `status`、`page`、`pageSize` | 该角色的经验分页，按 `updatedAt` 倒序 |
| GET | `/api/tasks/{taskId}/experience` | 无 | 来源任务对应的一份经验 |
| PUT | `/api/tasks/{taskId}/experience` | 采纳情况、实际结果、结论。编辑时另传 `experienceId` 和 `version` | 已保存的草稿 |
| POST | `/api/tasks/{taskId}/experience/confirm` | 只传 `experienceId` 和 `version` | 已确认的同版记录 |
| DELETE | `/api/tasks/{taskId}/experience` | 无 | 204 空响应 |

列表用路径指定角色，无需角色头。`status` 可省略或传单个 `DRAFT`、`CONFIRMED`。默认 `page=1&pageSize=20`，每页最多 100 条，返回 `items`、`page`、`pageSize`、`total`。列表项与详情字段相同。其余四个请求均用来源任务的 `X-Agent-Id`。

### 从来源任务记录实际结果

- 来源任务须为 `COMPLETED`，每个任务只能保留一份经验。监控任务还要核对建议，允许 `VALID` 或曾经有效、随后过期的建议。模型回复未通过校验、生成前就已过期等情况不符合条件。监控规则删除后，既有经验仍可查看或删除，不能再据此创建、修改或首次确认经验。
- 从[策略建议](#monitor-advices)进入时，用建议的 `taskId` 请求经验。经验响应中的 `sourceTaskId` 指向该任务，`adviceId` 指向策略建议。普通任务的 `adviceId` 为 `null`。不能把平台事件 ID、建议 ID 或经验 ID 填进任务路径。
- 首次读取遇到 404 `EXPERIENCE_NOT_FOUND` 时可显示空表单。若错误码为 `TASK_NOT_FOUND`，先检查任务与角色归属。

**保存草稿**  `adoption` 必填，取 `ADOPTED`（采纳）、`PARTIALLY_ADOPTED`（部分采纳）或 `NOT_ADOPTED`（未采纳）。`actualResult` 和 `conclusion` 均为必填非空白文本，各最多 1000。新建不传经验 ID 与版本。示例承接第 12 节的监控任务。

```http
PUT /api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"adoption":"ADOPTED","actualResult":"确认营地补给后，三人按时返程。","conclusion":"从北侧返程前先核实补给点。"}
```

```json
{
  "id": "3074281d-94d6-4568-a697-b450955e8c71",
  "agentId": "writer",
  "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "adoption": "ADOPTED",
  "actualResult": "确认营地补给后，三人按时返程。",
  "conclusion": "从北侧返程前先核实补给点。",
  "status": "DRAFT",
  "version": 1,
  "createdAt": 1798001150000,
  "updatedAt": 1798001150000,
  "confirmedAt": null
}
```

### 确认、纠正和删除

1. **确认已展示的内容。** 用户核对当前记录后，向 `/experience/confirm` 提交 `{"experienceId":"3074281d-94d6-4568-a697-b450955e8c71","version":1}`。确认后 `status=CONFIRMED`，`confirmedAt` 为确认时间，版本号不变。同一版本重复确认安全。
2. **编辑会回到草稿。** 重新提交三项表单值，把原记录的 `id` 填入 `experienceId`，`version` 须为正整数，不能使用字符串或小数。示例中的第 1 版修改后返回 `version=2`、`status=DRAFT`、`confirmedAt=null`。新内容须重新确认。
3. **防止覆盖。** 收到 409 `EXPERIENCE_VERSION_CONFLICT` 时保留当前输入，重新读取详情，让用户比对后决定是否重提。不要自动套用新版本号。删除前核对所选任务与当前经验，成功后移除本地记录并刷新列表。删除不影响来源任务、建议或产物。后续重新记录会产生新的经验 ID。

**修改请求体示例**

```json
{
  "experienceId": "3074281d-94d6-4568-a697-b450955e8c71",
  "version": 1,
  "adoption": "ADOPTED",
  "actualResult": "确认营地补给后，三人按时返程。",
  "conclusion": "三人从北侧返程前先核实补给点和返程耗时。"
}
```

后端在任务出队执行时选取本角色最近确认的经验，每次最多 5 条，含提示及标注合计不超过 4000 字符，按完整记录选取。普通任务只用本角色同一项目下的非监控经验。无项目会话、交接任务和续接任务只用本角色未绑定项目的非监控经验。监控任务只用本角色同一规则及版本的监控经验。前端不必在消息里再次拼接经验。修改已确认记录或将其删除后，后端停止向新请求补充旧内容，历史会话仍可能保留此前的上下文。

<a id="checkpoints"></a>
## 15. 结构化进度

在任务详情页并列显示目标、文字进度、已完成步骤、待决定事项、下一步、相关产物及最近错误。使用所选任务的 ID 和 `X-Agent-Id`。没有结构化记录时，也可以读取已有目标与文字进度。保存要求角色启用且会话未归档。

| 方法 | 路径 | 请求体 | 成功返回 |
|---|---|---|---|
| GET | `/api/tasks/{taskId}/checkpoint` | 无 | 截至当前任务可用的进度和来源 |
| PUT | `/api/tasks/{taskId}/checkpoint` | `completedSteps`、`pendingDecisions`、`nextStep` | 当前任务保存后的进度 |

**保存示例**  沿用第 6 节的标题任务。三项均必传，按当前完整表单提交。两个列表各最多 20 条，每条非空白、最多 500 个字符。没有内容时传 `[]`。`nextStep` 最多 2000 个字符，允许空字符串。

```http
PUT /api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/checkpoint HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"completedSteps":["已比较两个备选标题","已确定标题为《旧城时钟》"],"pendingDecisions":["开篇是否从钟楼写起？"],"nextStep":"写一段保留雨景的开篇。"}
```

**读取或保存后的响应**

```json
{
  "taskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "agentId": "writer",
  "goal": "给出两条标题。",
  "progress": "已选定第二个标题。",
  "completedSteps": [
    "已比较两个备选标题",
    "已确定标题为《旧城时钟》"
  ],
  "pendingDecisions": [
    "开篇是否从钟楼写起？"
  ],
  "nextStep": "写一段保留雨景的开篇。",
  "artifacts": [],
  "errorCode": null,
  "updatedAt": 1798000018000,
  "checkpointTaskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5"
}
```

| 字段 | 展示与更新规则 |
|---|---|
| `taskId`、`agentId`、`goal`、`errorCode` | 指向当前查看的任务。保存时不回传目标或错误 |
| `progress` | 同一会话截至当前任务最近的非空文字进度。没有时为空字符串，仍用[文字进度接口](#tasks)维护 |
| `completedSteps`、`pendingDecisions`、`nextStep` | 按入队顺序，在同一会话中从当前任务向前查找第一份结构化记录。未保存过时为 `[]`、`[]`、`""` |
| `checkpointTaskId`、`updatedAt` | 结构化进度的来源任务和保存时间。没有记录时均为 `null` |
| `artifacts` | 仅含当前任务的产物和完整性状态，字段同[产物详情](#artifacts)。没有产物时为 `[]`，不会沿用旧任务的文件 |

当 `checkpointTaskId` 有值且与 `taskId` 不同，标注“沿用先前任务的步骤”，避免把旧任务保存的内容显示为本任务新填写的结果。用户决定在当前任务保存时，用当前 `taskId` 发起 PUT。文字进度和结构化进度各自保存，任一保存成功后重查当前进度。切换会话时不复用上一个会话的表单。

**清空与沿用。** 一次提交 `{"completedSteps":[],"pendingDecisions":[],"nextStep":""}` 表示明确清空，保留当前任务的这条空记录，不重新带出更早的步骤。同一会话后续的非监控任务可以参考保存的步骤、待决定事项和下一步。读取进度不会自动把产物正文交给模型。

若任务因 `RESUME_FAILED` 无法恢复原线程，展示最新文字和结构化进度、可用产物以及已保存的结果。用户可以选择下节的“在新会话继续”。不要自动启动新的模型任务。

<a id="continuations"></a>
## 16. 同角色任务续接

“在新会话继续”会保留原任务和结果，并在同一角色下新建会话、创建任务。与已有操作的选择关系如下。

| 用户希望 | 使用的入口 |
|---|---|
| 在原线程继续聊天 | 向原会话[提交任务](#tasks) |
| 让重启后暂停的排队项重新参加调度 | `POST /api/tasks/{taskId}/resume`，仅限 `QUEUED` 且 `restartPaused=true` |
| 指定另一角色接手 | [角色交接](#handoffs)，只允许已完成的源任务 |
| 让同一角色基于所选材料在新会话继续 | 本节的预览与确认。来源须为 `COMPLETED`、`FAILED` 或 `INTERRUPTED`，且 `sourceType` 不能是 `MONITOR` |

如果来源任务为 `PENDING_REVIEW`，先请用户核对，按核对后的真实状态决定可用操作。发起续接要求角色已启用。所有续接请求均带源角色的 `X-Agent-Id`，不用传目标角色或目标会话。

| 方法 | 路径 | 查询或正文 | 成功返回 |
|---|---|---|---|
| POST | `/api/tasks/{taskId}/continuation-preview` | 指令、材料选项和交付要求 | 选中材料、范围、影响及有效期 |
| POST | `/api/tasks/{taskId}/continuations` | 仅 `continuationId` | 已确认的续接记录和目标任务 ID |
| GET | `/api/tasks/{taskId}/continuations` | `page`、`pageSize` | 源任务或目标任务关联的续接记录分页 |

### 选择材料并预览

先读取[结构化进度](#checkpoints)并展示可选项。`instruction` 为用户给新任务的非空白指令，`include` 为非空数组，选项不能重复。只展示存在的材料，指令和所选材料序列化后的 JSON 字符串合计最多 32000 个字符。目标交付要求沿用[文件交付规则](#delivery)，不传 `deliveryType` 时默认 `TEXT`，不附带文件名。

| `include` 选项 | 携带的材料 |
|---|---|
| `GOAL` | 来源任务目标 `goal` |
| `PROGRESS` | `progress` 文字进度 |
| `COMPLETED_STEPS` | `completedSteps` 已完成步骤 |
| `PENDING_DECISIONS` | `pendingDecisions` 待决定事项 |
| `NEXT_STEP` | `nextStep` 下一步 |
| `ARTIFACT` | 源任务已批准且核验通过的产物正文 `artifact`。选中才传 `artifactId`，不传文件路径或完整文件对象 |

以下示例只选文字进度和下一步。新会话不会自动读到旧会话的所有消息，因此用户在指令中明确写出标题。

```http
POST /api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/continuation-preview HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"instruction":"以《旧城时钟》为题，写 100 字开篇。","include":["PROGRESS","NEXT_STEP"]}
```

如果需要基于第 9 节的文件撰写后记，改用文件对应的源任务 `cc976198-5985-4d82-9ae1-b913c419c021`，提交以下请求体。即使源文件已获批准，新文件也需要独立审批。

```json
{"instruction":"根据定稿写一段后记。","include":["ARTIFACT"],"artifactId":"65b8c750-3299-4e23-8e90-4372b1d88a74","deliveryType":"MARKDOWN_FILE","fileName":"后记.md"}
```

**首个示例的预览响应**

```json
{
  "continuationId": "8cb91694-589c-4e2e-b847-56c824ad6397",
  "agentId": "writer",
  "sourceTaskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "sourceTaskStatus": "COMPLETED",
  "instruction": "以《旧城时钟》为题，写 100 字开篇。",
  "include": [
    "PROGRESS",
    "NEXT_STEP"
  ],
  "artifactId": null,
  "content": "{\"progress\":\"已选定第二个标题。\",\"nextStep\":\"写一段保留雨景的开篇。\"}",
  "sizeBytes": 89,
  "sha256": "badcefafe56e8f8eda7ca48caa8f33a7e0c85f7e25eb84cda126d120a7598d1e",
  "deliveryType": "TEXT",
  "fileName": null,
  "impact": "将在当前角色下新建会话和任务，仅带入所选材料，可能消耗模型用量。新任务仅返回文本。",
  "createdAt": 1798000020000,
  "expiresAt": 1798000320000
}
```

`content` 是包含所选材料的 JSON 字符串。按字段展示实际内容，核对来源、指令、交付要求、`sizeBytes`、`sha256` 及 `impact`。字节数和摘要对应后端返回的原始字符串，不要先格式化再比对。预览不调用模型，不创建会话和任务。

### 确认续接

每个源任务只保留最近一次预览，5 分钟内有效。关闭弹窗可放弃。确认时后端复核来源状态和完整进度，包括产物状态。即使只选择部分材料，其他进度发生变化也可能使预览失效。指令、材料或交付方式变化，以及服务重启后都要重新预览。用户确认后，向同一源任务提交以下请求。不要附加其他字段。

```http
POST /api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/continuations HTTP/1.1
Host: 127.0.0.1:17860
Content-Type: application/json
X-Agent-Id: writer

{"continuationId":"8cb91694-589c-4e2e-b847-56c824ad6397"}
```

<a id="continuation-history"></a>
### 续接记录与目标任务

确认返回的记录与分页列表项结构一致。记录 `id` 等于预览的 `continuationId`。`createdAt` 和 `confirmedAt` 分别为预览、确认时间。

```json
{
  "id": "8cb91694-589c-4e2e-b847-56c824ad6397",
  "agentId": "writer",
  "sourceTaskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "targetConversationId": "f10a26f3-bff0-4f05-860d-67004d7c7f61",
  "targetTaskId": "474dfd37-eb10-4234-a9f2-404081532a58",
  "targetTaskStatus": "QUEUED",
  "instruction": "以《旧城时钟》为题，写 100 字开篇。",
  "deliveryType": "TEXT",
  "fileName": null,
  "artifactId": null,
  "sha256": "badcefafe56e8f8eda7ca48caa8f33a7e0c85f7e25eb84cda126d120a7598d1e",
  "createdAt": 1798000020000,
  "confirmedAt": 1798000025000
}
```

- **定位任务。** 用同一个 `agentId` 打开 `targetConversationId` 和 `targetTaskId`。目标任务的 `sourceType=USER`、`sourceId` 为续接记录 ID。`targetTaskStatus` 反映新任务的当前状态，后续执行按普通任务处理。新任务的 `goal` 为指令。已确认的材料快照仅附加到这一条任务，材料内容不代表用户授予执行权限。
- **查看来往记录。** 以当前任务与 `sourceTaskId`、`targetTaskId` 的关系标明方向。列表按 `confirmedAt` 倒序，默认 `page=1&pageSize=20`，每页最多 100 条，返回 `items`、`page`、`pageSize`、`total`。记录不包含预览的 `content` 或 `include`。`artifactId` 指向所选的源产物，`deliveryType` 和 `fileName` 反映目标任务当前的交付要求。
- **确认响应丢失。** 先查询来源任务的续接记录，按预览 ID 定位已确认记录。重复确认同一份已成功提交的预览不会再创建任务。不要直接生成新预览并重复确认。

<a id="events"></a>
## 17. SSE 实时事件与断线恢复

| 方法 | 路径 | 连接方式 | 范围 |
|---|---|---|---|
| GET | `/api/events` | 浏览器原生 `EventSource`，响应为 `text/event-stream` | 共享本机所有角色的事件，无需角色请求头 |

在应用外层建立连接，切换角色时保留连接，页面销毁时关闭。使用 `addEventListener` 为下表中的每个名称注册监听，再解析事件的 `data` JSON。仅监听 `onmessage` 会漏掉具名事件。连接建立后的 `:connected` 及约每 15 秒的 `:alive` 是注释，不会触发业务事件。

**传输格式示例**

```text
event:message.delta
data:{"agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","delta":"雨停以后"}

event:task.queue.changed
data:{"refresh":true}

event:approval.created
data:{"agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"cc976198-5985-4d82-9ae1-b913c419c021","approvalId":"b1384938-8b97-4a49-b31f-f349e821cc04","version":2,"status":"PENDING"}

event:notification.count.changed
data:{"refresh":true}

event:monitor.event.created
data:{"agentId":"writer","ruleId":"20c5e8f9-e231-4734-8714-e77ace7e0fe2","eventId":"5013028f-ffc6-44e2-8c37-87437b837280","type":"WARNING"}

event:handoff.created
data:{"handoffId":"df103932-d404-4897-98b6-7ce5ecc1e2de","agentId":"designer","taskId":"f918298d-d0ab-4d9d-975f-92ed6ac13f7e","status":"QUEUED"}

event:experience.changed
data:{"agentId":"writer","taskId":"6ff59d3e-82a2-419a-b716-cb27eccbd848","experienceId":"3074281d-94d6-4568-a697-b450955e8c71","version":1,"status":"DRAFT"}

event:task.checkpoint.changed
data:{"agentId":"writer","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","updatedAt":1798000018000}

event:continuation.created
data:{"continuationId":"8cb91694-589c-4e2e-b847-56c824ad6397","agentId":"writer","sourceTaskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","conversationId":"f10a26f3-bff0-4f05-860d-67004d7c7f61","taskId":"474dfd37-eb10-4234-a9f2-404081532a58"}

```

| 事件名 | 数据 | 收到后的处理 |
|---|---|---|
| `auth.changed` | 完整授权状态 | 更新账号提示和可用模型，重查队列、任务和通知。退出授权批量取消排队时不能依赖逐条中断事件 |
| `agent.created`、`agent.updated`、`agent.enabled`、`agent.disabled` | `agentId` | 刷新角色列表和当前角色详情 |
| `agent.deleted` | `agentId` | 移除对应缓存和选中态，关闭该角色的弹窗，刷新任务、审批、通知、监控、交接、经验、进度与续接视图及统计 |
| `agent.status` | `agentId`、`status` | 只更新该角色的状态，控制按钮仍看任务详情 |
| `project.created`、`project.updated`、`project.deleted` | `projectId` | 刷新项目和会话列表。移除后清空该项目的目录缓存，保留历史会话，禁止静默改绑 |
| `project.operation.finished` | `agentId`、`taskId`、`approvalId`、`status` | 按角色头重查审批、执行结果、任务详情和项目目录。根据任务状态判断是否成功 |
| `conversation.updated` | `agentId`、`conversationId` | 创建、改名、归档、取消归档都用此事件，重新读取对应会话列表 |
| `task.queued` | 任务快照 | 按 `id` 合并到任务列表，刷新所属会话的最近任务 |
| `task.started` | 任务快照 | 记录本轮任务与会话归属，检查 `turnId` 后启用控制 |
| `message.delta` | `agentId`、`conversationId`、`taskId`、`delta` | 仅将增量追加到匹配的任务气泡，不拼到“当前选中会话”的最后一条消息 |
| `task.queue.changed` | `{"refresh":true}` | 合并短时间内重复刷新，重读角色、队列、统计和选中任务详情 |
| `task.waiting_approval` | 任务快照 | 结束生成提示并补读消息，取详情的 `approvalId`。改版也会发送该事件 |
| `task.saving` | 任务快照 | 切换至保存或执行中，禁用取消与决策，等待任务终态 |
| `task.completed` | 任务快照 | 按任务 ID 获取最终结果，补读消息并刷新会话。结果含 `artifactId` 时刷新产物 |
| `task.interrupted` | 任务快照 | 按 `status` 区分 `INTERRUPTED` 和 `CANCELLED` |
| `task.failed` | 任务快照 | 按 `status` 区分 `FAILED` 和 `PENDING_REVIEW`，后者显示核对入口 |
| `task.reviewed` | 核对后的任务快照 | 刷新核对信息和统计，不再等待模型完成事件 |
| `approval.created`、`approval.updated` | `agentId`、`conversationId`、`taskId`、`approvalId`、`version`、`status` | 按审批 ID 同步版本，刷新详情、列表和统计。更新事件可能属于旧版 |
| `artifact.created` | `agentId`、`conversationId`、`taskId`、`artifactId` | 拉取产物详情，更新任务结果，按完整性显示下载按钮 |
| `notification.created` | 完整通知对象 | 按通知 `id` 去重，刷新符合当前筛选的列表 |
| `notification.read` | 单条为 `{"id":"消息ID"}`，全部为 `{"all":true}` | 按范围重查列表和统计，未读筛选下移除已读项 |
| `notification.count.changed` | `{"refresh":true}` | 重新取通知统计，避免按事件条数累加角标 |
| `monitor.rule.changed` | `agentId`、`ruleId`、`version`、`status`，删除时后两项换成 `deleted:true` | 更新规则列表。删除后移除相关缓存，刷新通知和统计 |
| `monitor.state.changed` | `agentId`、`ruleId`、`state` | 刷新对应规则和当前读数。相同状态下不逐条发送采样 |
| `monitor.event.created` | `agentId`、`ruleId`、`eventId`、`type` | 增量提示并刷新事件列表、统计和规则详情 |
| `monitor.advice.updated` | `agentId`、`ruleId`、`eventId`、`adviceId`、`status` | 以建议 ID 查详情。再次收到 `PENDING` 时可能已有 `taskId` |
| `handoff.created`、`handoff.updated` | `handoffId`、目标 `agentId`、`taskId`、`status` | 刷新交接记录和目标任务，正文需查交接详情 |
| `experience.changed` | `agentId`、`taskId`、`experienceId`、`version`、`status` | `DRAFT` 或 `CONFIRMED` 时重查经验，`DELETED` 时移除对应记录。确认前后版本可相同 |
| `task.checkpoint.changed` | `agentId`、`taskId`、`conversationId`、`updatedAt` | 重读同会话内当前查看任务的结构化进度。保留尚未提交的用户输入 |
| `continuation.created` | `continuationId`、`agentId`、`sourceTaskId`、目标 `conversationId` 和 `taskId` | 按源任务刷新续接记录，按目标标识刷新新会话和任务，之后监听常规任务状态 |

事件可能早于 HTTP 响应，也可能与其他事件交错。比如第 8 节的改版会使旧申请失效，同时产生新版本和新通知。按 `approvalId` 区分两版，最终以任务详情里的最新 `approvalId` 为准，不要用最后到达的事件直接覆盖当前预览。

追加、保存文字进度、修改记忆、恢复排队均没有专门的成功事件。使用接口响应更新本地状态，需要时补读详情、消息和队列。任务状态变化后也要刷新会话摘要，不要只等待 `conversation.updated`。

### 防止串流、漏字和重复气泡

1. **归属校验。** 每个流式气泡按 `agentId + conversationId + taskId` 定位。事件可能先于提交响应到达，先按事件中的 ID 建立临时记录。非当前会话的事件只更新对应缓存或标记待刷新。
2. **正常接收。** 连续连接时按到达顺序追加 `delta`。避免一边拼接实时增量一边拼接历史快照。消息和结果正文都是已保存的完整快照，回填时覆盖原正文。
3. **断线。** 显示“连接恢复中”，保留已显示内容。关闭 SSE 不会取消任务。原生 EventSource 会尝试重连，避免同时创建多条连接。长时间不可用时允许手动刷新或低频查询活动任务。
4. **重连或中途进入。** 事件没有可回放的序号，服务端不补发断线期间的数据。重读授权、角色、当前会话、活动任务和统计。对中途接入的任务，从提交前的游标重新取消息，同时读取任务详情和 `/result`。缺少旧游标时从 0 分页。持久化消息按消息 ID 覆盖，同一任务的助手消息替换临时气泡。
5. **避免快照与增量重叠。** 已断流的任务缺少准确的文本偏移量。建议该任务暂时只用低频查询的 `output` 整体更新，继续监听结束事件。新任务仍可正常拼接增量。收到结束事件或查询发现终态时，最后补读一次完整结果与消息，停止轮询，忽略晚到的旧响应。
6. **补齐文件和通知。** 重查待审批列表和统计、通知列表和未读数。对打开的审批弹窗重新核对任务的 `approvalId` 与审批 `version`。发现变更时要求重新预览。对 `SAVING` 查任务和结果，已生成产物时查 `integrity`。等待审批时停止模型输出轮询，保留事件监听。断线期间不重发决策。
7. **核对监控和交接。** 重查规则、事件及统计、最新建议和交接记录。依据当前规则重新判断读数与建议是否有效，过期立即撤下。确认交接后若响应丢失，先按 `handoffId` 读取已确认记录，不自动重建预览或发起分析。
8. **补齐经验、进度和续接。** 按角色更新经验列表，用来源任务读取当前版本。重查当前任务进度和续接记录，按记录 ID 匹配确认结果。重连后不自动确认草稿或续接预览。
9. **核对项目和模型选择。** 重新读取项目及可用状态，按当前授权读取模型目录和会话有效设置。查询待处理项目审批和已批准操作的实际结果，保留尚未发送的本次任务选项，不自动验证或重发。

**为什么要从提交前的游标补读**

| 时间 | 发生的事 | 数据变化 |
|---|---|---|
| 10:00:00 | 提交前的最后一条消息 | 游标为 `"40"` |
| 10:00:01 | 提交原始要求 | 新增用户消息 `"41"` |
| 10:00:02 | 开始回复 | 新增助手消息 `"42"`，当前内容为“雨停” |
| 10:00:03 | 追加“请保留雨景”后断线 | 新增用户消息 `"43"` |
| 10:00:05 | 后端继续生成 | 助手消息 `"42"` 原位更新为“雨停以后、旧城时钟” |

此时查询 `afterId=43` 可能得到空数组。查询 `afterId=40`，按 ID 覆盖 41、42、43，才会读到完整的 42。若只需要当前任务的回复，可以直接读取 `GET /api/tasks/{taskId}/result` 的 `output`。

<a id="errors"></a>
## 18. 错误处理与排障

HTTP 失败通常返回以下结构。程序按 HTTP 状态和 `code` 分支，`message` 作为提示。网络中断和跨域拦截可能没有可读取的响应体。

```json
{"code":"OAUTH_UNAVAILABLE","message":"暂时无法访问授权服务，请稍后重试"}
```

| HTTP | 常见错误码 | 建议交互 |
|---|---|---|
| 400 | `BAD_REQUEST` | 检查必填字段、长度、角色头、分页、日期和枚举。删除角色还要检查确认头 |
| 400 | `INVALID_PROJECT_PATH` | 请输入已存在的本机绝对目录，检查盘符、目录和读取权限 |
| 400 | `MODEL_NOT_FOUND`、`UNSUPPORTED_REASONING_EFFORT` | 保留草稿，重新获取模型及其支持的强度，提示重新选择 |
| 403 | `PROJECT_PATH_DENIED` | 提示路径或内容超出允许范围，禁止重定向到其他目录 |
| 404 | `PROJECT_NOT_FOUND` | 项目不存在或已解除关联，刷新项目列表，历史会话仍可查看 |
| 409 | `PROJECT_EXISTS`、`PROJECT_UNAVAILABLE` | 选择已登记的项目，或检查原目录是否移动、替换、失去访问权限 |
| 409 | `MODEL_MISMATCH` | 后端收到的模型与所选模型不一致，停止提交并重新核对目录和配置 |
| 502 | `MODEL_CATALOG_EMPTY`、`MODEL_CATALOG_INVALID` | 检查本机 Codex 版本及模型目录，用户可主动刷新 |
| 400 | `INVALID_FILE_NAME`、`INVALID_DELIVERY_TYPE`、`BAD_REQUEST` | 核对文件名与类型、审批版本的数据类型、决策请求额外字段、编辑正文及通知开关 |
| 400 | `BAD_REQUEST` | 另查阈值次序、停止时间、采样类型和上下文。交接检查目标、指令和两种材料的互斥约束 |
| 400 | `BAD_REQUEST` | 检查经验的采纳状态和版本、进度字段类型与长度、续接材料是否为空或重复，所选产物与 `artifactId` 是否匹配 |
| 400 | `INVALID_STATE`、`INVALID_CALLBACK` | 重新发起一次授权，不重试旧回调 |
| 401 | `NOT_LOGGED_IN`、`AUTH_EXPIRED`、`INVALID_IDENTITY` | 保留草稿，重查授权状态，引导重新登录 |
| 403 | `ORIGIN_DENIED` | 对照第 1 节核对前端来源、后端监听端口和代理转发的请求头 |
| 403 | `OAUTH_DENIED`、`PLAN_DENIED`、`ACCOUNT_MISMATCH` | 区分取消授权、无套餐权限、账号与原绑定不一致，重读原授权状态 |
| 404 | `AGENT_NOT_FOUND`、`CONVERSATION_NOT_FOUND`、`TASK_NOT_FOUND`、`MEMORY_NOT_FOUND` | 校验资源归属和删除状态，刷新当前列表，避免自动换角色重试 |
| 404 | `APPROVAL_NOT_FOUND`、`ARTIFACT_NOT_FOUND`、`NOTIFICATION_NOT_FOUND` | 核对所用 ID、角色和可见性。旧提醒失效时退出该详情，重查列表 |
| 404 | `MONITOR_RULE_NOT_FOUND`、`MONITOR_EVENT_NOT_FOUND`、`MONITOR_ADVICE_NOT_FOUND`、`HANDOFF_NOT_FOUND` | 检查资源 ID 和所属角色，已隐藏的资源移除详情入口 |
| 404 | `EXPERIENCE_NOT_FOUND` | 来源任务当前没有经验。新增前核对任务是否符合条件，编辑中遇到删除时保留输入并刷新 |
| 409 | `UNVERIFIED`、`AUTH_CHANGED`、`BUSY` | 刷新账号和队列。并发名额已满时等待空闲，再由用户验证 |
| 409 | `NOT_RUNNING`、`TURN_MISMATCH`、`NOT_PAUSED`、`NOT_PENDING_REVIEW` | 重查任务详情，按最新状态更新操作按钮 |
| 409 | `AGENT_DISABLED`、`CONVERSATION_ARCHIVED`、`ACTIVE_TASKS` | 提供启用、取消归档或查看相关活动任务入口。暂停的队列项也属于活动任务 |
| 409 | `DELETION_PREVIEW_INVALID`、`DELETION_SCOPE_CHANGED` | 丢弃旧令牌，获取新预览并再次等待确认 |
| 409 | `APPROVAL_VERSION_MISMATCH`、`APPROVAL_CLOSED` | 关闭旧版的决策入口，重查任务和关联申请，重新展示当前版 |
| 409 | `APPROVAL_SCOPE_CHANGED`、`APPROVAL_UNCHANGED` | 前者表示内容校验失败或尝试改版项目操作，停止批准并核对。后者表示没有改动，无需创建新版 |
| 409 | `ARTIFACT_UNVERIFIED` | 未核验的文件不能人工标记完成。重新查看核对选项 |
| 409 | `ARTIFACT_MISSING`、`ARTIFACT_MODIFIED`、`ARTIFACT_UNAVAILABLE` | 取消下载，显示文件现状并引导核对本机文件 |
| 409 | `MONITOR_INACTIVE`、`MONITOR_EXPIRED` | 停止上报并刷新规则状态。到期后先调整停止时间，再启用 |
| 409 | `SAMPLE_EXPIRED`、`SAMPLE_OUT_OF_ORDER` | 检查采集端时钟、有效期及最近样本时间。获取新读数，勿给旧数据换时间戳 |
| 409 | `MONITOR_EVENT_INACTIVE` | 事件已不适合分析，重查当前规则及最近事件，隐藏失效按钮 |
| 409 | `HANDOFF_NOT_READY`、`HANDOFF_PREVIEW_INVALID` | 核对源任务是否已完成、预览是否匹配且在有效期内。预览失效后重新展示范围并等待用户确认 |
| 409 | `EXPERIENCE_SOURCE_INVALID` | 核对来源任务是否完成。监控任务还需有效或曾有效的建议及未删除的规则 |
| 409 | `EXPERIENCE_VERSION_CONFLICT` | 新建时已有记录，或编辑与确认使用了旧 ID 或旧版本。重查详情，不自动覆盖或确认 |
| 409 | `CONTINUATION_NOT_READY` | 核对任务来源及状态，监控任务、未结束或已取消任务不能续接 |
| 409 | `CONTINUATION_PREVIEW_INVALID` | 核对预览与源任务是否匹配。到期、重启、重新预览或进度已变时，重新展示最新材料并等待用户确认 |
| 429 | `USAGE_LIMIT` | 提示用量限制，不循环重试。额度恢复后重新验证 |
| 500 | `CREDENTIAL_STORAGE_ERROR`、`INTERNAL_ERROR` | 保留用户输入，提示检查后端脱敏日志 |
| 502、503 | `OAUTH_UNAVAILABLE`、`OAUTH_REJECTED` | 核对授权服务连通性和后端 HTTPS 代理。浏览器能打开授权页仍可能发生后端换码失败 |
| 502、503 | `CODEX_START_FAILED`、`CODEX_FAILED`、`VERIFY_TIMEOUT`、`INVALID_MODEL_RESPONSE` | 检查本机 CLI、网络和验证结果，避免自动重复推理 |

任务被受理后仍可能异步失败。项目操作还需检查[审批详情中的执行结果](#project-approvals)，例如 `COMMAND_UNAVAILABLE`、`COMMAND_FAILED`、`PROJECT_FILE_UNAVAILABLE`。详情中的 `errorCode` 可用于补充提示，例如 `RESUME_FAILED` 表示原线程恢复失败，应展示最后保存的进度，由用户决定是否[在新会话继续](#continuations)。`CONTINUATION_MATERIAL_INVALID` 表示续接材料校验失败，提示用户回到来源任务重新核对。`EMPTY_OUTPUT` 表示没有有效文本。`SERVICE_RESTART` 或 `CODEX_DISCONNECTED` 伴随 `PENDING_REVIEW` 时，应先核对实际输出。

读请求可提供重试。创建、发送、追加、验证或删除操作出现网络超时时，先查询资源实际状态，避免无条件重放。保存进度或执行控制请求时，操作完成前禁用对应按钮。

<a id="checklist"></a>
## 19. 前端联调清单

以下为前端项目建议验收步骤。使用专门的测试角色与会话，涉及授权退出、后端重启或删除时先确认不会影响正在进行的个人任务。实际模型验证与推理会消耗套餐用量。

| 编号 | 联调操作 | 通过条件 |
|---|---|---|
| FE-01 | 从前端实际来源请求状态、角色列表、SSE，并发送带角色头的 JSON 请求 | REST 可读，跨域预检通过，SSE 持续连接且增量及时到达 |
| FE-02 | 完成浏览器授权并返回原页面 | 能区分已登录、已授权、已验证。仅 `READY` 且目标模型已验证时开放提交，刷新页面不重复验证 |
| FE-03 | 新建两个同名角色，分别维护记忆，切换后改名 | 角色按 ID 区分，记忆、会话、草稿均不串用 |
| FE-04 | 新建、改名、归档、查看历史、取消归档并续聊 | 归档列表独立，恢复后本地会话 ID 不变。使用错误角色头读取返回 404 |
| FE-05 | 两个角色同时执行，给其中一个角色再提交两项 | 正确展示并行输出、同角色队列和排位。最近提交任务不会取代正在运行的控制目标 |
| FE-06 | 向运行任务追加要求，再中断。另取消一条排队任务 | 追加归入原任务，中断和取消显示不同结果，另一个角色不受影响 |
| FE-07 | 输出过程中切换会话，断开再恢复 SSE | 原任务继续执行。最终正文与 `/result` 一致，历史消息无重复、漏字或跨角色串流 |
| FE-08 | 按角色、会话、状态、关键词和日期组合筛选，翻页后再改条件 | 页码重置，统计范围正确，可从摘要进入完整结果，空页不报错 |
| FE-09 | 在隔离环境模拟重启，查看暂停和待核对记录 | 能分别恢复排队和人工核对，重复操作触发 409 后会刷新，不自动重新提交 |
| FE-10 | 预览测试角色删除范围，修改资料后再用旧预览确认 | 旧令牌被拒绝。重新预览并经用户确认后返回 204，关联视图清空，不再解析空响应体 |
| FE-11 | 分别用旧版仅含 `input` 的请求、TXT 和 Markdown 请求提交任务 | 纯文本直接显示回复。两种文件都需预览确认，批准前不能下载，非法路径被拒绝 |
| FE-12 | 角色甲等待审批时再发一条任务，乙、丙各发一条 | 甲后续任务排队并能定位阻塞者，乙丙可并行。停用、删除甲或归档待审批会话返回 409 |
| FE-13 | 修改格式、文件名和正文。另一窗口仍持有旧版，尝试批准 | 新版 ID 和版本号更新，旧版返回 409。新版只能重新预览后确认，结果中的模型原文不变 |
| FE-14 | 两条待审批任务分别拒绝和取消 | 都保留原文且不生成文件。审批分别为 `REJECTED` 和 `CANCELLED`，同角色队列可继续 |
| FE-15 | 同一版重复同意，等待交付结束，跨域下载中文文件名 | 只产生一个产物及一条对应完成通知。文件名、UTF-8 字节和摘要与获批版本一致，跨角色访问返回 404 |
| FE-16 | 隔离环境中修改、移走已交付文件，或在检查后、下载前改动文件 | 详情显示当前完整性，下载返回 409，错误正文不会保存为文件 |
| FE-17 | 切换角色后从消息中心打开旧审批，单条已读，隔离环境再测试全部已读 | 跳转使用通知所属角色，旧审批不会被误批。未读计数和待审批数独立，全部已读影响所有可见通知 |
| FE-18 | 在隔离环境读取设置、开启桌面总开关并选择提醒类型，再恢复原设置 | PUT 包含七项。关闭某类桌面提醒不影响站内消息。桌面提交不改变已读状态 |
| FE-19 | 断开 SSE，在另一个页面改版和批准后再恢复 | 重连能补到最新审批、文件和未读数，旧弹窗失效，既不重复提交也不重复显示通知 |
| FE-20 | 隔离环境在待审批、保存中两种状态下重启 | 待审批仍需确认。保存中核验成功才可下载，否则进入待核对，文件任务不能人工标记完成 |
| FE-21 | 在原会话保存进度，重启后续聊，再新建会话 | 恢复原会话时显示已有进度和消息。新会话可复用角色记忆，不带入旧会话进度和历史 |
| FE-22 | 新建低值预警规则，按第 11 节依次上报样本，再用高值规则验证反向阈值 | 正常读数不写事件。预警、升级、恢复共用一个周期，恢复后再次触发开启新周期 |
| FE-23 | 重复上报同一采集 ID，再发送不同 ID 的过期、乱序样本和非法上下文 | 重复返回 200 且不延长有效期。过期、乱序返回 409，非法上下文返回 400，页面保留最后有效值 |
| FE-24 | 预警后中断采集超过有效期，恢复时仍为同级，再上报恢复值 | 只提示一次断流，同级不重复分析。断流期间旧建议失效，恢复后风险解除 |
| FE-25 | 关闭自动分析后触发预警，手动分析两次，在生成期间触发升级 | 首次跳过，可手动分析。等待或生成中重复请求复用记录，升级后旧建议不能成为当前提示 |
| FE-26 | 在未登录环境上报异常，再暂停、恢复、停用、编辑规则并设置停止时间 | 本地告警可见。停用或到期时拒绝上报，编辑后不显示旧读数，过期规则调整后由用户重新启用 |
| FE-27 | 停用无活动任务的测试角色后再启用，预览并确认删除 | 原启用规则保持暂停。删除预览含规则数，删除后规则、事件、建议及相关通知均不再显示 |
| FE-28 | 分别预览摘要和文件，取消预览，再用被替换、过期或重启前的未确认 ID 提交 | 预览无新会话及模型任务，旧 ID 返回 409。修改或移走产物后不能确认文件交接 |
| FE-29 | 确认交接后重复提交同一 ID，分别用双方和第三个角色查看详情 | 只有一个目标任务。双方可查，第三方返回 404。目标会话未附带源会话历史，目标文件另行审批 |
| FE-30 | 在监控变化、交接任务排队时断开 SSE，再重连或在隔离环境中重启 | 能补查事件、建议、通知及目标任务。重启后等待新样本，不重放旧告警、旧分析或确认请求 |
| FE-31 | 在已完成任务上创建经验，切换角色查看列表，再回原角色确认两次 | 草稿为第 1 版。各角色列表独立，确认后保持同一版本和确认时间 |
| FE-32 | 两个页面同时打开已确认经验，一处修改并保存，另一处用旧版本确认 | 修改后的经验回到草稿且版本递增。旧版本返回 409，保留输入并刷新。删除成功后详情返回 `EXPERIENCE_NOT_FOUND` |
| FE-33 | 分别从有效建议、曾有效后过期建议、校验失败建议及未完成任务记录经验 | 只有符合来源要求的任务可记录。监控经验能追溯到建议，普通任务经验不显示建议链接 |
| FE-34 | 同会话先保存文字进度，再分项保存步骤和待决定事项，另一个任务读取后主动清空分项 | 两种进度互不覆盖，来源任务 ID 正确。清空后不会带出旧步骤。查看早期任务不会读到更晚任务的进度 |
| FE-35 | 从失败或中断任务中选择部分进度预览，关闭弹窗后核对会话和任务 | 仅显示选择的材料，预览未新建会话或任务。待核对、取消、监控任务不开放续接 |
| FE-36 | 预览后修改来源进度，或在隔离环境改动已选文件，再确认旧预览 | 旧预览未创建任务。重新获取进度并向用户展示可用材料，文件异常时禁止选取 |
| FE-37 | 确认同角色续接，重复提交同一预览 ID，再从源任务和目标任务查续接列表 | 只产生一个独立会话和目标任务。双向能找到同一记录。目标来源为 `USER` 且 `sourceId` 对应记录 ID，文件仍需独立审批 |
| FE-38 | 断开 SSE 后在另一页面确认经验、保存步骤、发起续接，再重连 | 能恢复经验状态、最新进度和续接记录，不重复提交确认，不覆盖本地未保存输入 |
| FE-39 | 查看测试角色删除预览，编辑经验或进度后尝试使用旧令牌 | 同时展示经验、结构化进度与续接数量，过期令牌无法删除。重新确认删除后，相关记录不再可见 |

### P5 重点联调

请使用独立的临时项目，不要在真实业务目录试写。下面是建议验收步骤，不代表已经在前端执行。

| 编号 | 联调操作 | 通过条件 |
|---|---|---|
| FE-40 | 添加两个测试项目，尝试重复路径、无效目录、越界路径 | 合法目录可用，有问题的请求被拒绝，页面不会自动切换项目 |
| FE-41 | 同一角色在两个项目分别开会话，浏览目录、读取不同标记文件，再切回原会话 | 消息、文件和普通经验不串项目。无项目会话仍可对话 |
| FE-42 | 项目改名、移走、移除、重新登记 | 列表正确反映可用状态，有活动任务时禁止移除。移除不删除文件，新项目 ID 不会接管旧会话 |
| FE-43 | 查看模型目录，仅验证 A，再选择 B | B 仍需验证。成功验证 B 后保留 A 状态。仅改变支持的强度不会再次验证 |
| FE-44 | 设置平台、角色、会话默认值，单条任务覆盖模型及强度 | 任务快照中的值和来源符合预期，下一条恢复会话设置，无效组合保留草稿并提示 |
| FE-45 | 任务排队后改默认值，在隔离实例重启并恢复排队 | 已记录的模型与强度不变，暂停队首不能被同角色后续任务跳过 |
| FE-46 | 分别预览新增和修改文件，拒绝一次、批准一次，再核对重复批准 | 审批前和拒绝后原文件不变。批准只写指定版本一次，项目信息、差异可查，无下载按钮 |
| FE-47 | 待审批期间从外部编辑目标文件后批准 | 保留外部编辑，显示执行失败和原因，原审批不可重用 |
| FE-48 | 分两次申请 `java --version`，先拒绝再批准 | 拒绝不执行，批准后查看退出码、耗时及输出，重复批准不会再次运行 |
| FE-49 | 断开 SSE 后从另一窗口批准项目操作，再恢复连接 | 重查审批、任务和执行结果，不重复发送决定，项目目录和消息中心同步 |

独立前端项目可单独保存本指南。需要逐接口核对完整请求、响应与 cURL 时，参阅[后端接口契约](./api.md)。启动、数据迁移和回退见[后端运行说明](../README.md)。示例中的资源 ID 需替换，OAuth 回调、删除令牌、交接及续接预览 ID 须通过实际流程取得。
