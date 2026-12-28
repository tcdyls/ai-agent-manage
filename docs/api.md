# P5 后端接口

本机默认地址为 `http://127.0.0.1:17860`。建议先订阅 [SSE](#events)，再查授权状态、选择角色和会话，最后提交任务。角色管理、手工记忆和本地历史可以离线使用。验证模型和发起推理会使用本人的 ChatGPT 套餐额度。

P5 兼容原有纯文本调用。本机文件交付流程为 [提交任务](#提交任务) → [审批中心](#approvals) → [查看与下载产物](#artifacts)。用户可在[消息中心](#notifications)查询待审批、结束与异常提醒。P3 新增[监控规则与采样](#monitor-rules)、[事件](#monitor-events)、[策略建议](#monitor-advices)和[角色交接](#handoffs)。P4 新增[角色经验](#experiences)、[结构化进度](#checkpoints)和[同角色续接](#continuations)。

P5 增加[本机项目](#projects)、[模型与推理强度](#models)和[项目操作审批](#project-approvals)，共 95 个接口。以下示例按独立场景编写，修改范围、批准和拒绝不能依次对同一版申请执行。确认连接的后端已部署 P5 后再调用新增接口。

## 请求约定

- 以下为**全字段契约示例**。实际调用记录另存于测试报告。每个 `curl` 块可单独复制。示例中的资源 ID 需要替换为本机创建时返回的 ID。授权回调含脱敏占位值，真实流程由浏览器完成。没有要求客户端填写 OpenAI API Key 的接口。
- `agentId` 为 `writer`、`designer` 或平台创建角色时返回的 UUID。所有 `/api/conversations/{id}`、`/api/tasks/{id}`、`/api/approvals/{id}`、`/api/artifacts/{id}`、`/api/monitor-rules/{id}`、`/api/monitor-events/{id}`、`/api/monitor-advices/{id}`、`/api/handoffs/{id}` 及其子路径都必须带 `X-Agent-Id`，值与资源所属角色一致。列表和统计中的 `/statistics` 是固定路径，不是资源 ID。新建监控规则也要带角色头。任务、审批、消息、监控规则、事件、建议和交接的全局列表可跨角色查询。角色头仅核对资源归属，P5 只适用于可信的单用户本机环境，不应对公网开放。
- 浏览器默认同源。前端单独部署时，用 `platform.allowed-origin` 指定前端的完整来源，含协议、主机和端口。浏览器自动发送 `Origin`，无需在下面的直接请求中手填。
- 有请求体的接口均使用 UTF-8 JSON。除明确标注可选或有默认值的参数外，示例中的业务字段均必填。无请求体时省略请求体。字符串长度上限按 Java UTF-16 代码单元计算。要求非空白的字段不能全是空白字符。
- 除回调、删除、文件下载和 SSE 外，成功均返回 HTTP 200 和 JSON。任务、审批、通知、监控规则、事件、建议、交接、经验和续接列表返回分页对象，项目目录返回 `items` 和 `truncated`，其余列表返回数组。无记录时数组为 `[]`。时间字段均为 Unix 毫秒数。资源 ID 为字符串。底层线程和轮次 ID 只读，不由客户端指定。

## 1. 账号授权

### 查询当前状态

```text
curl --request GET 'http://127.0.0.1:17860/api/auth/status'
```

```json
{"status":"NOT_LOGGED_IN","loggedIn":false,"planAuthorized":false,"modelVerified":false}
```

`loggedIn` 表示身份登录状态，`planAuthorized` 表示套餐授权状态，`modelVerified` 表示当前授权下已有模型通过验证且账号处于 `READY`。三个字段都是布尔值。提交任务前还要核对[模型列表](#models)中目标模型的 `verified`，不能将账号就绪视作所有模型均可用。

| status | 客户端处理 |
|---|---|
| `NOT_LOGGED_IN` | 提供连接 ChatGPT 入口 |
| `PLAN_DENIED` | 当前账号未授权套餐，保留输入，重新发起授权 |
| `UNVERIFIED` | 获得套餐权限后调用验证接口 |
| `READY` | 可以使用已验证的模型提交任务 |
| `AUTH_EXPIRED` | 检查续期结果，需要重新授权时引导用户登录 |
| `USAGE_LIMIT` | 暂停提交，提示检查套餐或应用用量，恢复后重新验证 |

### 获取授权入口

```text
curl --request POST 'http://127.0.0.1:17860/api/auth/login'
```

```json
{"authorizationUrl":"https://auth.openai.com/api/accounts/authorize?state=REDACTED","expiresInSeconds":600}
```

上面的链接已脱敏。用系统浏览器打开接口实际返回的完整 `authorizationUrl`，有效期由 `expiresInSeconds` 指定，单位为秒。每次重新请求会使前一个尚未完成的入口失效。不要记录完整链接、回调查询串或授权码。

### 浏览器回调

`GET /auth/callback` 由授权方重定向到本机。`state` 必须与当前登录尝试一致。成功时返回一次性 `code`，首次注册还必须返回签发的 `client_id`，再次登录可省略该字段。若带 `iss`，其值必须是 `https://auth.openai.com`。授权方可能返回 `scope`，最终权限以后端换取凭据时取得的授权范围为准。拒绝授权时返回 `error`。回调中同名参数不能重复。

以下三条仅展示参数组合，脱敏值不能用来完成登录，也不能重放已消费的回调。

**首次成功**

```text
curl --request GET 'http://127.0.0.1:17860/auth/callback?state=REDACTED_STATE&code=REDACTED_CODE&client_id=REDACTED_CLIENT_ID&iss=https%3A%2F%2Fauth.openai.com&scope=openid%20profile%20email%20offline_access%20resource.invoke%20chatgpt.tokens.use.direct'
```

**再次登录，沿用已经保存的客户端标识**

```text
curl --request GET 'http://127.0.0.1:17860/auth/callback?state=REDACTED_STATE&code=REDACTED_CODE'
```

成功后返回 HTTP 303，`Location` 为 `/api/auth/status`。前端可重新查询授权状态或监听 `auth.changed`。成功回调并不保证套餐已授权。

**拒绝授权**

```text
curl --request GET 'http://127.0.0.1:17860/auth/callback?state=REDACTED_STATE&error=access_denied'
```

有效的拒绝回调返回 HTTP 403。无效或过期的 `state` 优先返回 HTTP 400。

```json
{"code":"OAUTH_DENIED","message":"未完成授权，已保留此前账号和任务"}
```

### 验证真实模型调用

```text
curl --request POST 'http://127.0.0.1:17860/api/auth/verify'
```

此无参接口验证平台默认模型。验证其他模型用 [`POST /api/models/verify`](#verify-model)。服务使用独立临时会话发起真实请求，验证应答包含本次随机标记且轮次成功结束。验证占用一个执行名额，不向任何角色的会话写入消息。验证成功后，符合条件的队列会继续调度，重启暂停的任务仍需逐条恢复。启动轮次后最多等待 120 秒，另需预留进程启动和授权续期时间。两个执行名额都在用时返回 HTTP 409 和 `BUSY`。查询状态时请使用 `GET /api/auth/status`，避免重复消耗额度。

```json
{"status":"READY","loggedIn":true,"planAuthorized":true,"modelVerified":true}
```

### 退出授权

```text
curl --request POST 'http://127.0.0.1:17860/api/auth/logout'
```

```json
{"status":"NOT_LOGGED_IN","revocation":"CONFIRMED"}
```

退出会清除本机凭据，保留本地历史及同一账号的注册绑定。主动退出会停止旧进程并取消排队任务，包括重启暂停的任务。等待本地审批的任务仍保留，未确认不会写文件或执行命令。直接重新授权同一账号会停止旧进程并保留排队任务，待重新验证。收到授权状态变化后，应重新查询受影响的任务。`revocation` 为 `CONFIRMED` 表示已确认远端撤销，`NOT_REQUIRED` 表示没有需撤销的刷新凭据，`UNCONFIRMED` 表示本地已退出但远端撤销未确认，可在 ChatGPT 设置中核查。退出账号后本地采样、阈值判断和站内告警仍可用。交接确认和模型分析需要有效授权。

## 2. 角色

### 查询角色列表

所有筛选项均可省略，不分页。多个条件同时满足才返回结果。按创建顺序展示，已删除的角色不出现在结果中。新建角色使用服务端分配的 UUID，已有的 `writer` 和 `designer` 继续使用原 ID。名称允许重复，选择和切换角色时请使用 `id`。

| 查询参数 | 说明 |
|---|---|
| `keyword` | 最多 512，按名称或描述包含匹配，忽略大小写，百分号和下划线按普通字符匹配 |
| `enabled` | `true` 只查启用角色，`false` 只查停用角色 |
| `status` | `IDLE`、`QUEUED`、`RUNNING`、`INTERRUPTING`、`WAITING_APPROVAL`、`SAVING`、`DISABLED` |

```text
curl --request GET 'http://127.0.0.1:17860/api/agents?keyword=%E5%86%99%E4%BD%9C&status=IDLE&enabled=true'
```

```json
[{"id":"writer","name":"写作助手","description":"写作、润色和内容规划","prompt":"根据用户给出的读者、风格和大纲撰写或润色文字。","status":"IDLE","enabled":true,"createdAt":1798000000000,"updatedAt":1798000000000}]
```

`enabled` 表示角色是否启用。停用时 `status` 固定为 `DISABLED`，启用时显示运行状态。有任务执行且另有任务排队时，优先显示正在执行的状态。`createdAt` 和 `updatedAt` 对应角色创建时间和最后修改时间，旧版角色首次迁移时补齐这两个时间。

### 新建角色

`name` 为非空白名称，最多 64。`prompt` 为非空白角色提示词，最多 8000。创建时 `description` 可省略，默认空串，最多 512。`enabled` 可省略，默认 `true`。创建不会启动模型，也不会继承同名角色的记忆或目录。

```text
curl --request POST 'http://127.0.0.1:17860/api/agents' --header 'Content-Type: application/json' --data-raw '{"name":"校对助手","description":"终稿校对","prompt":"核对文中人名和时间线。","enabled":true}'
```

```json
{"id":"43dd2220-2864-4570-a3b2-a33f692acdec","name":"校对助手","description":"终稿校对","prompt":"核对文中人名和时间线。","status":"IDLE","enabled":true,"createdAt":1798000005000,"updatedAt":1798000005000}
```

### 查询单个角色

```text
curl --request GET 'http://127.0.0.1:17860/api/agents/writer'
```

```json
{"id":"writer","name":"写作助手","description":"写作、润色和内容规划","prompt":"根据用户给出的读者、风格和大纲撰写或润色文字。","status":"IDLE","enabled":true,"createdAt":1798000000000,"updatedAt":1798000000000}
```

### 全量修改角色资料

`name`、`description` 和 `prompt` 必填，长度要求与创建时相同，描述允许空串。改名保留 `id`、会话和记忆归属。启停使用独立接口。

```text
curl --request PUT 'http://127.0.0.1:17860/api/agents/writer' --header 'Content-Type: application/json' --data-raw '{"name":"故事编辑","description":"整理小说大纲","prompt":"保留用户已确认的情节。"}'
```

```json
{"id":"writer","name":"故事编辑","description":"整理小说大纲","prompt":"保留用户已确认的情节。","status":"IDLE","enabled":true,"createdAt":1798000000000,"updatedAt":1798000006000}
```

### 停用角色

有 `QUEUED`、`RUNNING`、`INTERRUPTING`、`WAITING_APPROVAL` 或 `SAVING` 任务时返回 HTTP 409 和 `ACTIVE_TASKS`，提示中包含相关任务 ID。重启后暂停的排队任务以及项目中的 `PENDING_REVIEW` 任务也属于活动任务。停用后可以查看历史和调整资料，新建会话或提交任务会返回 HTTP 409 和 `AGENT_DISABLED`。成功停用时，一并暂停仍在运行的监控规则，已到停止时间的规则转为 `EXPIRED`。

```text
curl --request POST 'http://127.0.0.1:17860/api/agents/43dd2220-2864-4570-a3b2-a33f692acdec/disable'
```

```json
{"id":"43dd2220-2864-4570-a3b2-a33f692acdec","name":"校对助手","description":"终稿校对","prompt":"核对文中人名和时间线。","status":"DISABLED","enabled":false,"createdAt":1798000005000,"updatedAt":1798000007000}
```

### 启用角色

角色恢复接收新任务的能力，历史任务不自动重放。如要继续监控，须单独启用相应规则。

```text
curl --request POST 'http://127.0.0.1:17860/api/agents/43dd2220-2864-4570-a3b2-a33f692acdec/enable'
```

```json
{"id":"43dd2220-2864-4570-a3b2-a33f692acdec","name":"校对助手","description":"终稿校对","prompt":"核对文中人名和时间线。","status":"IDLE","enabled":true,"createdAt":1798000005000,"updatedAt":1798000008000}
```

### 删除前预览

```text
curl --request POST 'http://127.0.0.1:17860/api/agents/43dd2220-2864-4570-a3b2-a33f692acdec/deletion-preview'
```

```json
{"agentId":"43dd2220-2864-4570-a3b2-a33f692acdec","name":"校对助手","conversationCount":2,"messageCount":4,"memoryCount":1,"taskCount":2,"monitorRuleCount":1,"experienceCount":0,"checkpointCount":1,"continuationCount":0,"activeTaskCount":0,"activeTaskIds":[],"directory":"agents/43dd2220-2864-4570-a3b2-a33f692acdec","impact":"隐藏角色及其会话、消息、记忆、任务、监控规则、经验、结构化进度和续接记录，保留本地记录、文件及对方已接收的交接材料。","deletionToken":"REDACTED","expiresAt":1798000309000}
```

向用户展示角色名和 ID、会话数（含归档）、消息数、记忆数、任务数、未删除的监控规则数 `monitorRuleCount`、经验数 `experienceCount`、结构化进度数 `checkpointCount`、续接数 `continuationCount`、活动任务数与 ID、角色目录和 `impact`。`directory` 相对于 `platform.data-dir`，即使目录尚未创建也会给出预定位置。预览不会删除任何内容。有活动任务时仍能预览，应先处理活动任务，再重新预览。

### 确认逻辑删除

仅在用户确认当前预览后，用本次 `deletionToken` 替换示例中的脱敏值。标识只对指定角色及本次范围有效，一次使用，5 分钟后过期，`expiresAt` 为绝对时间。重新预览、重启、修改相关资料或影响范围变化均可能要求重新确认。不要将确认标识写入日志或 URL。

```text
curl --request DELETE 'http://127.0.0.1:17860/api/agents/43dd2220-2864-4570-a3b2-a33f692acdec' --header 'X-Deletion-Token: REDACTED'
```

成功返回 HTTP 204，无响应体。返回列表并清除当前选择。数据库记录和文件仍保留，隐藏该角色的会话、任务、监控规则及关联事件、建议与消息。已被其他角色接收的交接快照仍可使用。缺少请求头返回 400，角色不存在或已删除返回 404。`ACTIVE_TASKS`、`DELETION_PREVIEW_INVALID`、`DELETION_SCOPE_CHANGED` 均返回 409，应刷新预览并等待用户重新确认。

## 3. 角色长期记忆

只有用户主动保存的偏好和决定进入长期记忆。`kind` 取 `PREFERENCE`（偏好）或 `DECISION`（已确认决定）。`content` 为记忆原文，非空白，最多 4000。返回对象含所属角色、创建和最后更新时间。

### 列出记忆

```text
curl --request GET 'http://127.0.0.1:17860/api/agents/writer/memories'
```

按创建时间升序返回，初始为空。

```json
[]
```

### 新增记忆

```text
curl --request POST 'http://127.0.0.1:17860/api/agents/writer/memories' --header 'Content-Type: application/json' --data-raw '{"kind":"PREFERENCE","content":"使用第一人称。"}'
```

```json
{"id":"c2577012-b1d8-4afc-8ab2-067664a23725","agentId":"writer","kind":"PREFERENCE","content":"使用第一人称。","createdAt":1798000000000,"updatedAt":1798000000000}
```

### 纠正记忆

路径末段使用新增或查询返回的记忆 ID。`kind` 和 `content` 同时提交。

```text
curl --request PUT 'http://127.0.0.1:17860/api/agents/writer/memories/c2577012-b1d8-4afc-8ab2-067664a23725' --header 'Content-Type: application/json' --data-raw '{"kind":"DECISION","content":"第一章采用第一人称。"}'
```

```json
{"id":"c2577012-b1d8-4afc-8ab2-067664a23725","agentId":"writer","kind":"DECISION","content":"第一章采用第一人称。","createdAt":1798000000000,"updatedAt":1798000001000}
```

### 删除指定记忆

```text
curl --request DELETE 'http://127.0.0.1:17860/api/agents/writer/memories/c2577012-b1d8-4afc-8ab2-067664a23725'
```

成功返回 HTTP 204，无响应体。删除会停止把该条目注入后续任务，旧会话历史中仍可能包含原文。需要排除旧线程历史时可新建会话。

## 4. 会话与消息

### 创建本地会话

`title` 必填，非空白，最多 120。`projectId` 可选，最多 64，传入[已登记项目](#projects)的 ID。省略或传 null 保留无项目模式。创建后项目绑定固定，切换项目须新建会话。`model`、`reasoningEffort` 均可选，分别最多 128、32，用于设置[会话默认值](#model-settings)。两项均未设置时可以离线创建，否则需要读取模型目录并校验组合。创建会话不会发起推理，`threadId` 和 `lastTaskId` 均为 null。

示例使用的 `example-model`、`medium` 和 `high` 仅演示字段格式，导入后请换成当前目录返回的模型与强度。项目目录和所有 ID 也需替换。

```text
curl --request POST 'http://127.0.0.1:17860/api/agents/writer/conversations' --header 'Content-Type: application/json' --data-raw '{"title":"第一章大纲","projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","model":"example-model","reasoningEffort":"medium"}'
```

```json
{"id":"232ac137-12dd-4eb7-bf15-1203d5749352","agentId":"writer","title":"第一章大纲","threadId":null,"lastTaskId":null,"lastTaskStatus":null,"createdAt":1798000002000,"updatedAt":1798000002000,"archived":false,"archivedAt":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程"}
```

### 查询角色历史会话

查询参数均可省略。`projectId` 用于精确筛选项目，不传时包含所有项目和无项目会话。返回的 `projectId`、`projectName` 在无项目会话中均为 null。`archived` 默认 `false`，仅查未归档会话。传 `true` 仅查已归档会话。`limit` 为每页记录数，1～100，默认 50。`offset` 为跳过的记录数，从 0 开始，默认 0。按最近更新时间 `updatedAt` 降序排列，同一毫秒按后创建的在前。`lastTaskId` 和 `lastTaskStatus` 是最近提交的任务 ID 和当前状态，无任务时均为 null。续聊时提交本地会话 `id`。

```text
curl --request GET 'http://127.0.0.1:17860/api/agents/writer/conversations?archived=false&projectId=ae969390-93ba-454b-90b1-d4bbaeb9d7d5&limit=50&offset=0'
```

```json
[{"id":"232ac137-12dd-4eb7-bf15-1203d5749352","agentId":"writer","title":"第一章大纲","threadId":"thread-example","lastTaskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","lastTaskStatus":"COMPLETED","createdAt":1798000002000,"updatedAt":1798000008000,"archived":false,"archivedAt":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程"}]
```

### 修改会话标题

`title` 与创建会话时要求相同。返回更新后的会话。只修改本地标题，保留原线程和历史。归档后请先取消归档再修改标题。

```text
curl --request PUT 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/title' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"title":"第一章定稿"}'
```

```json
{"id":"232ac137-12dd-4eb7-bf15-1203d5749352","agentId":"writer","title":"第一章定稿","threadId":"thread-example","lastTaskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","lastTaskStatus":"COMPLETED","createdAt":1798000002000,"updatedAt":1798000009000,"archived":false,"archivedAt":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程"}
```

### 归档会话

本会话存在排队、执行中、中断中、等待审批或保存中的任务时返回 HTTP 409 和 `ACTIVE_TASKS`。同一角色其他会话的任务不影响归档。归档后可查看消息和任务结果，提交新任务、修改标题、保存进度或核对任务前需先取消归档。

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/archive' --header 'X-Agent-Id: writer'
```

```json
{"id":"232ac137-12dd-4eb7-bf15-1203d5749352","agentId":"writer","title":"第一章定稿","threadId":"thread-example","lastTaskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","lastTaskStatus":"COMPLETED","createdAt":1798000002000,"updatedAt":1798000010000,"archived":true,"archivedAt":1798000010000,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程"}
```

### 取消归档

恢复到默认列表，不启动模型或重放任务。重复归档或重复取消归档均返回当前会话。

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/unarchive' --header 'X-Agent-Id: writer'
```

```json
{"id":"232ac137-12dd-4eb7-bf15-1203d5749352","agentId":"writer","title":"第一章定稿","threadId":"thread-example","lastTaskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","lastTaskStatus":"COMPLETED","createdAt":1798000002000,"updatedAt":1798000011000,"archived":false,"archivedAt":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程"}
```

### 查询历史消息

`limit` 的范围和默认值与会话列表一致。可选 `afterId` 默认 0，非负，排除游标本身。按消息 ID 升序返回。下一页使用上一页最后一项的 `id`，不必转换成 JavaScript 的浮点数。`role` 为 `USER` 或 `ASSISTANT`。

```text
curl --request GET 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/messages?limit=50&afterId=0' --header 'X-Agent-Id: writer'
```

```json
[
  {"id":"1","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","role":"USER","content":"给出两条标题。","createdAt":1798000003000},
  {"id":"2","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","role":"ASSISTANT","content":"雨停以后、旧城时钟","createdAt":1798000008000}
]
```

## 5. 文本任务

同一角色跨会话串行，所有角色与验证请求共享两个执行名额。每次选择可以执行的角色队首中最早入队的任务。若角色 A 的队首暂停，角色 B 仍可执行。等待期间授权失效或额度不足时，普通任务与交接任务保留排位，恢复权限并重新验证后继续调度。监控分析任务在出队时遇到授权阻断会取消，避免稍后根据旧数据补发建议。已向模型发出的请求不会自动重试。进入 `WAITING_APPROVAL` 后释放模型名额，同一角色的后续任务仍需等当前交付结束。审批、写文件、下载均由本机后端完成，不重新请求模型。

以下操作都返回任务快照，查询详情还会返回排队原因和耗时。示例各自展示一种情况，不必按顺序对同一任务执行。

| 字段 | 类型 | 含义 |
|---|---|---|
| `id`、`agentId`、`conversationId` | 字符串 | 本地任务、角色、会话标识 |
| `status` | 字符串 | 任务状态，见下表 |
| `turnId` | 字符串或 null | 底层模型轮次，启动前可能还未分配 |
| `goal` | 字符串 | 首次提交的要求。交接任务仅含目标指令，策略任务使用固定分析目标 |
| `sourceType`、`sourceId` | 字符串、字符串或 null | `USER` 手工提交时 ID 为 null，用户确认续接时 ID 为续接 ID，`MONITOR` 指向策略建议 ID，`HANDOFF` 指向交接 ID。创建普通任务无需传入 |
| `progress` | 字符串 | 该任务保存的进度 |
| `deliveryType` | 字符串 | `TEXT`、`MARKDOWN_FILE` 或 `TEXT_FILE`，范围调整后取当前版本 |
| `fileName` | 字符串或 null | 文件交付时的文件名，纯文本为 null |
| `projectId`、`projectName` | 字符串或 null | 入队时绑定的项目和当时的显示名，无项目则为 null |
| `model`、`reasoningEffort` | 字符串或 null | 入队时确定的模型和推理强度。历史任务未记录的值可为空 |
| `modelSource`、`reasoningEffortSource` | 字符串或 null | [选择来源](#model-settings)，旧记录可为空 |
| `modelFinishedAt` | 整数或 null | 模型阶段结束时间，尚未结束或没有模型回执时可能为空。文件任务以 `finishedAt` 判断交付是否结束 |
| `errorCode` | 字符串或 null | 失败、取消或待核对原因 |
| `createdAt` | 整数 | 提交时间 |
| `startedAt`、`finishedAt` | 整数或 null | 实际开始与结束时间 |
| `restartPaused` | 布尔值 | 重启后是否仍需人工恢复排队 |
| `reviewedAt` | 整数或 null | 人工核对时间 |
| `reviewResult` | 字符串或 null | 人工结论 `COMPLETED` 或 `INTERRUPTED`，未人工核对时为空 |

| 状态 | 处理方式 |
|---|---|
| `QUEUED` | 等待执行，可取消。重启后仍保持排队，标记 `restartPaused=true`，逐条恢复 |
| `RUNNING` | 接收增量文本，轮次就绪后可追加要求或请求中断 |
| `INTERRUPTING` | 等待轮次结束，不能提前当成已中断 |
| `WAITING_APPROVAL` | 等待用户核对文件交付或项目操作。可查看、同意、拒绝或取消，仅平台文本产物允许修改范围。重启后继续等待 |
| `SAVING` | 已批准且正在保存文件或执行命令，等待结果。禁止取消或重复执行 |
| `INTERRUPTED` | 已确认中断 |
| `CANCELLED` | 排队或等待审批时取消、拒绝操作，或监控分析在请求模型前失效或被阻断。检查 `errorCode` 及关联建议 |
| `COMPLETED` | 已完成，通过结果接口查看产物，并根据 `reviewResult` 区分有无人工核对 |
| `FAILED` | 执行失败，检查 `errorCode` |
| `PENDING_REVIEW` | 结果未确认，先核对消息和进度，避免重复执行。重启时的 `RUNNING` 和 `INTERRUPTING` 任务进入该状态，`errorCode` 为 `SERVICE_RESTART` |

服务重启后，处于 `SAVING` 的平台产物任务只核对文件大小和内容摘要，匹配则补记产物并完成，其余转为 `PENDING_REVIEW`。处于 `SAVING` 的项目操作直接转为 `PENDING_REVIEW`。两类操作都不会自动重放。交接任务已经保存了授权材料，可以按普通任务恢复。监控建议任务重启时撤销旧建议并取消关联排队项，不能靠恢复旧任务重新分析。

### 提交任务

路径中的 ID 为本地会话 ID。角色必须已启用，会话须未归档，授权状态需为 `READY`，目标模型须已验证。`model`（最多 128）和 `reasoningEffort`（最多 32）可选，仅覆盖本次任务，[取值规则](#model-settings)与会话设置一致。项目从会话取得，不能在任务中切换目录。`input` 为用户文本，非空白，最多 32000。HTTP 200 返回入队时的 `QUEUED` 快照，任务可能已开始，最终结果由任务状态决定。网络超时时先检查会话下的最近任务，避免重复提交。

| `deliveryType` | `fileName` | 用户收到的结果 |
|---|---|---|
| `TEXT` | 省略或 null | 默认模式。无项目时只返回文本，绑定项目时还可提交一项[项目操作申请](#project-approvals) |
| `MARKDOWN_FILE` | 必填，扩展名 `.md` | 模型输出后申请保存一份 Markdown 文件 |
| `TEXT_FILE` | 必填，扩展名 `.txt` | 模型输出后申请保存一份纯文本文件 |

文件名最多 120 个 UTF-16 代码单元，扩展名忽略大小写。仅接受单个合法名称，禁止绝对路径、目录分隔符、首尾空白、以点开头的名称、控制字符、Windows 非法字符和保留设备名。只在角色独立目录新增文件，不覆盖现有文件。正文由模型生成，不能通过提交请求预先批准。

**请求文本回复**

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"给出两条标题。","deliveryType":"TEXT","fileName":null,"model":"example-model","reasoningEffort":"high"}'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"QUEUED","turnId":null,"goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":null,"finishedAt":null,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

**生成 Markdown 并等待确认**

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"只输出标题“雨停以后”。","deliveryType":"MARKDOWN_FILE","fileName":"标题.md","model":"example-model","reasoningEffort":"medium"}'
```

```json
{"id":"cc976198-5985-4d82-9ae1-b913c419c021","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"QUEUED","turnId":null,"goal":"只输出标题“雨停以后”。","progress":"","errorCode":null,"createdAt":1798000100000,"startedAt":null,"finishedAt":null,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"MARKDOWN_FILE","fileName":"标题.md","modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"medium","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

**生成 TXT 并等待确认**

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"请写一段天气摘要。","deliveryType":"TEXT_FILE","fileName":"天气摘要.txt","model":"example-model","reasoningEffort":"medium"}'
```

返回相同结构的入队快照，`deliveryType` 为 `TEXT_FILE`，`fileName` 为 `天气摘要.txt`。用户在无项目会话中提及文件但未指定文件交付类型时，后端只生成文本。项目会话中的 `MARKDOWN_FILE` 和 `TEXT_FILE` 仍交付到角色产物目录，不能借此覆盖项目文件。

### 查询任务

使用提交返回的任务 ID，或者会话列表中的 `lastTaskId`。响应顶层的 `queueReason`、`agentQueuePosition`、`queuedAt`、`waitingDurationMs` 和 `durationMs` 的含义与[任务列表](#任务列表)一致。 顶层 `approvalId` 指向该任务最新审批版本，`artifactId` 指向校验通过的产物，尚无关联时分别为 null。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5' --header 'X-Agent-Id: writer'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"COMPLETED","turnId":"turn-example","goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":1798000008000,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":1798000008000,"sourceType":"USER","sourceId":null,"queueReason":null,"agentQueuePosition":null,"queuedAt":1798000003000,"waitingDurationMs":50,"durationMs":4950,"approvalId":null,"artifactId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

### 追加要求

仅在 `status=RUNNING` 且 `turnId` 非空时可追加。轮次尚未就绪或已经结束会返回 HTTP 409。`input` 与提交任务的约束相同。追加会写入一条用户消息，任务 ID 和原目标保持不变。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/steer' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"请保留雨景。"}'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"RUNNING","turnId":"turn-example","goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":null,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

### 中断或取消

排队时直接返回 `CANCELLED`。等待审批时取消会同时关闭申请，保留已生成的消息。进入 `SAVING` 后不可取消。执行中需等到 `turnId` 非空再请求中断。中断请求返回的任务可能仍处于 `INTERRUPTING`，也可能已收到最终回执。若任务先一步完成，以实际结束状态为准。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/interrupt' --header 'X-Agent-Id: writer'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"INTERRUPTING","turnId":"turn-example","goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":null,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

### 保存任务进度

`progress` 为本任务进度，最多 4000，传 `""` 表示清空本任务的记录。在同一会话继续时，平台按任务创建时间从新到旧取第一条非空进度。清空最近任务的进度后，可能仍有较早任务的进度。新会话不会自动继承这些记录。

```text
curl --request PUT 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/progress' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"progress":"已选定第二个标题。"}'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"COMPLETED","turnId":"turn-example","goal":"给出两条标题。","progress":"已选定第二个标题。","errorCode":null,"createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":1798000008000,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":1798000008000,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

### 恢复重启暂停的排队任务

仅适用于 `QUEUED` 且 `restartPaused=true` 的任务。恢复保留原入队顺序、用户消息和已有模型设置。升级前未记录模型的任务将在首次恢复时确定模型和强度，需要该模型已通过验证。前面有同角色的暂停任务时，须先恢复或取消队首。重复恢复或状态不符返回 HTTP 409 和 `NOT_PAUSED`。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/resume' --header 'X-Agent-Id: writer'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"QUEUED","turnId":null,"goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":null,"finishedAt":null,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

### 人工核对待确认任务

先查询任务完整结果和进度，再由用户核对。仅允许处理 `PENDING_REVIEW`。字段 `result` 必填，纯文本任务取 `COMPLETED` 或 `INTERRUPTED`。尚未核验文件的交付任务只允许 `INTERRUPTED`，不能用人工核对替代文件校验。核对后 `status` 更新为结论，保留原输出、错误码和结束时间，不会重发模型请求。重复核对或状态不符返回 HTTP 409 和 `NOT_PENDING_REVIEW`。保存进度、恢复和核对均要求角色启用且会话未归档。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/review' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"result":"INTERRUPTED"}'
```

```json
{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"INTERRUPTED","turnId":"turn-example","goal":"给出两条标题。","progress":"","errorCode":"SERVICE_RESTART","createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":1798000008000,"restartPaused":false,"reviewedAt":1798000100000,"reviewResult":"INTERRUPTED","deliveryType":"TEXT","fileName":null,"modelFinishedAt":null,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}
```

<a id="events"></a>
## 6. SSE 实时事件

```text
curl --request GET 'http://127.0.0.1:17860/api/events' --header 'Accept: text/event-stream' --no-buffer
```

请求成功后返回 HTTP 200 和 `text/event-stream`，保持长连接。首次发送 `connected` 注释，之后约每 15 秒发送一次 `alive` 注释。浏览器可使用 `EventSource` 并按事件名添加监听。每个 `data` 行是一个 JSON 对象，空行分隔事件。

```text
:connected

event:agent.status
data:{"agentId":"writer","status":"RUNNING"}

event:message.delta
data:{"taskId":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","delta":"雨停以后"}

event:task.completed
data:{"id":"57071e1c-c63e-4d7e-bca2-b2f36113bac5","agentId":"writer","conversationId":"232ac137-12dd-4eb7-bf15-1203d5749352","status":"COMPLETED","turnId":"turn-example","goal":"给出两条标题。","progress":"","errorCode":null,"createdAt":1798000003000,"startedAt":1798000003050,"finishedAt":1798000008000,"restartPaused":false,"reviewedAt":null,"reviewResult":null,"deliveryType":"TEXT","fileName":null,"modelFinishedAt":1798000008000,"sourceType":"USER","sourceId":null,"projectId":"ae969390-93ba-454b-90b1-d4bbaeb9d7d5","projectName":"示例工程","model":"example-model","reasoningEffort":"high","modelSource":"TASK","reasoningEffortSource":"TASK"}

```

| 事件 | 数据及处理 |
|---|---|
| `auth.changed` | 与授权状态接口返回对象一致 |
| `agent.created`、`agent.updated`、`agent.enabled`、`agent.disabled`、`agent.deleted` | `agentId`，刷新列表，已删除时清除对应选择 |
| `conversation.updated` | `agentId`、`conversationId`，在创建、修改标题或切换归档状态后刷新会话列表 |
| `agent.status` | `agentId` 和 `status`，更新对应角色 |
| `message.delta` | 按 `agentId`、`conversationId`、`taskId` 归属追加 `delta`，防止切换角色后混入另一段回复。`MONITOR` 任务不推送模型增量，建议以校验后的详情为准 |
| `task.queued`、`task.started`、`task.completed` | 任务对象，分别对应入队、轮次启动、完成 |
| `task.interrupted` | 任务对象，区分排队时取消的 `CANCELLED` 和已执行后中断的 `INTERRUPTED` |
| `task.queue.changed` | `{"refresh":true}`，重新查询队列和角色状态，可合并短时间内的多次刷新 |
| `task.reviewed` | 用户核对后的任务对象，检查 `reviewResult` 和 `reviewedAt` |
| `task.failed` | 任务对象，区分 `FAILED` 和尚待核对的 `PENDING_REVIEW` |
| `approval.created`、`approval.updated` | `agentId`、`conversationId`、`taskId`、`approvalId`、`version`、`status`。用事件中的审批 ID 和所属角色重新取详情 |
| `task.waiting_approval`、`task.saving` | 任务快照，分别表示等待审批和已进入保存或执行阶段 |
| `project.created`、`project.updated`、`project.deleted` | 只返回 `projectId`，重查本机项目列表 |
| `project.operation.finished` | `agentId`、`taskId`、`approvalId` 和 `status`，据此重新读取审批详情和任务状态 |
| `artifact.created` | `agentId`、`conversationId`、`taskId`、`artifactId`，打开产物详情时核对当前文件状态 |
| `notification.created` | 完整通知对象。按 `id` 去重，桌面投递状态可能仍为 `PENDING` |
| `notification.read` | 单条已读为 `{"id":"消息ID"}`，全部已读为 `{"all":true}` |
| `notification.count.changed` | `{"refresh":true}`，重新读取通知统计，不要用事件次数累加未读数 |
| `monitor.rule.changed` | `agentId`、`ruleId`，新建、更新或切换状态时带 `version`、`status`，删除时改为 `deleted:true` |
| `monitor.state.changed` | `agentId`、`ruleId`、`state`。状态变化时刷新规则，普通同状态采样不逐条推送 |
| `monitor.event.created` | `agentId`、`ruleId`、`eventId`、`type`，提示刷新关键事件及其统计 |
| `monitor.advice.updated` | `agentId`、`ruleId`、`eventId`、`adviceId`、`status`。即使仍是 `PENDING`，也可能新关联了分析任务 |
| `handoff.created`、`handoff.updated` | `handoffId`、目标 `agentId`、`taskId` 和目标任务 `status`。需要交接正文时另取详情 |
| `experience.changed` | `agentId`、`taskId`、`experienceId`、`version`、`status`，删除时状态为 `DELETED` |
| `task.checkpoint.changed` | `agentId`、`conversationId`、`taskId`、`updatedAt`，更新同会话的进度，已有续接预览需要重新核对 |
| `continuation.created` | `continuationId`、`agentId`、`sourceTaskId`、新 `conversationId` 和新 `taskId`，重查关联任务 |

该连接接收本机所有角色的事件，没有历史回放。断开连接不会主动中断任务。重连后重新读取角色状态、任务详情和消息。运行中的助手回复在同一条消息上分批更新，追加要求后它可能已不是最后一条消息。请从该任务开始前的游标重新读取，按消息 ID 覆盖，再以终态后的完整消息为准。 文件交付时补查最新审批和产物，通知变化以持久化列表和未读统计为准，避免重连时遗漏提醒。监控和交接页面重连后重新查询正在关注的规则、事件、建议和目标任务状态。

## 7. 错误与恢复

HTTP 接口失败时通常返回 `code` 和 `message`。前者用于程序判断，后者用于提示用户。例如，跨角色读取会话时返回 HTTP 404。

```json
{"code":"CONVERSATION_NOT_FOUND","message":"会话不存在"}
```

| 常见 HTTP 状态 | 示例 code | 建议处理 |
|---|---|---|
| 400 | `BAD_REQUEST`、`INVALID_STATE`、`INVALID_CALLBACK` | 检查路径、参数、请求头及正文，回调过期时重新登录 |
| 401 | `NOT_LOGGED_IN`、`AUTH_EXPIRED`、`INVALID_IDENTITY` | 登录或重新完成授权 |
| 403 | `ORIGIN_DENIED`、`OAUTH_DENIED`、`PLAN_DENIED`、`ACCOUNT_MISMATCH` | 核对浏览器来源、已绑定账号和套餐授权 |
| 404 | `AGENT_NOT_FOUND`、`MEMORY_NOT_FOUND`、`CONVERSATION_NOT_FOUND`、`TASK_NOT_FOUND` | 核对资源 ID 和角色归属 |
| 409 | `UNVERIFIED`、`AUTH_CHANGED`、`BUSY`、`NOT_RUNNING`、`TURN_MISMATCH` | 重新读取授权和任务状态，必要时验证模型或等待可用轮次 |
| 409 | `AGENT_DISABLED`、`CONVERSATION_ARCHIVED`、`ACTIVE_TASKS` | 先启用角色、取消归档或处理相关活动任务 |
| 409 | `DELETION_PREVIEW_INVALID`、`DELETION_SCOPE_CHANGED` | 重新预览删除影响并等待用户确认 |
| 409 | `NOT_PAUSED`、`NOT_PENDING_REVIEW` | 读取任务详情，避免重复恢复或核对 |
| 400 | `INVALID_FILE_NAME`、`INVALID_DELIVERY_TYPE`、`BAD_REQUEST` | 检查交付类型、文件名、版本和修改后的正文 |
| 404 | `APPROVAL_NOT_FOUND`、`ARTIFACT_NOT_FOUND`、`NOTIFICATION_NOT_FOUND` | 核对 ID、角色和可见性 |
| 409 | `APPROVAL_VERSION_MISMATCH`、`APPROVAL_CLOSED`、`APPROVAL_SCOPE_CHANGED`、`APPROVAL_UNCHANGED` | 刷新最新版本和影响范围，出现冲突时不要自动批准 |
| 409 | `ARTIFACT_UNVERIFIED` | 文件结果未核实，禁止人工标记完成 |
| 409 | `ARTIFACT_MISSING`、`ARTIFACT_MODIFIED`、`ARTIFACT_UNAVAILABLE` | 暂停下载，检查实际文件，不能按历史完成状态推断文件仍可用 |
| 404 | `MONITOR_RULE_NOT_FOUND`、`MONITOR_EVENT_NOT_FOUND`、`MONITOR_ADVICE_NOT_FOUND`、`HANDOFF_NOT_FOUND` | 检查资源 ID、角色头和逻辑删除情况 |
| 409 | `MONITOR_INACTIVE`、`MONITOR_EXPIRED` | 先核对规则状态。已到期须更新停止时间，再启用 |
| 409 | `SAMPLE_EXPIRED`、`SAMPLE_OUT_OF_ORDER` | 核对采集时间、有效期及最近样本，重新采集新数据 |
| 409 | `MONITOR_EVENT_INACTIVE` | 只允许分析当前有效的预警或严重事件，重查规则与最近事件 |
| 409 | `HANDOFF_NOT_READY`、`HANDOFF_PREVIEW_INVALID` | 检查源任务完成状态、预览归属和有效期。范围变更或预览失效须重新预览并让用户确认 |
| 429 | `USAGE_LIMIT` | 检查额度，恢复后重新验证，不自动切换计费方式 |
| 500 | `CREDENTIAL_STORAGE_ERROR`、`INTERNAL_ERROR` | 检查本机凭据保护能力和脱敏日志 |
| 502、503 | `OAUTH_UNAVAILABLE`、`OAUTH_REJECTED`、`CODEX_START_FAILED`、`CODEX_FAILED`、`VERIFY_TIMEOUT`、`INVALID_MODEL_RESPONSE` | 检查网络、授权状态及本机可执行文件，核对原操作结果后再尝试 |

模型验证遇到 `AUTH_EXPIRED`、`PLAN_DENIED` 或 `USAGE_LIMIT` 时分别返回 HTTP 401、403 或 429。建议重新读取授权状态，按提示处理。

异步任务已被受理后发生的错误通过任务 `status` 和 `errorCode` 反馈。例如，`RESUME_FAILED` 表示未恢复原线程，先展示最后保存的进度，由用户决定是否新建会话。`EMPTY_OUTPUT` 表示任务没有生成有效文本。SSE 断流、请求超时或一次 HTTP 成功都不能单独证明模型执行结果。

## 8. 任务中心

列表和统计可跨角色查看，均无需 `X-Agent-Id`。查询完整结果时必须携带该请求头。三个接口均保留已停用角色和已归档会话的历史记录，排除已删除角色。查询只读取本机数据，不调用模型。

### 任务列表

`GET /api/tasks` 按创建时间倒序返回。创建时间相同时，后入队的任务排在前面。以下参数全部可选，各筛选条件同时生效。

| 参数 | 类型 | 筛选规则 |
|---|---|---|
| `agentId` | 字符串 | 角色 ID，精确匹配 |
| `conversationId` | 字符串 | 本地会话 ID，精确匹配 |
| `status` | 字符串，可多选 | 使用“文本任务”中的状态值。可重复传入或用英文逗号分隔，命中任一状态即可 |
| `keyword` | 字符串 | 仅在原始任务目标全文内查找，区分大小写，百分号和下划线按原字符匹配 |
| `startTime` | 整数 | 任务创建时间下限，Unix 毫秒时间戳，包含边界 |
| `endTime` | 整数 | 任务创建时间上限，Unix 毫秒时间戳，不含边界。两端都指定时须晚于 `startTime` |
| `page` | 整数 | 页码，从 1 开始，默认 1 |
| `pageSize` | 整数 | 每页 1～100 条，默认 20 |

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks?agentId=writer&conversationId=232ac137-12dd-4eb7-bf15-1203d5749352&status=COMPLETED&status=INTERRUPTED&keyword=%E6%A0%87%E9%A2%98&startTime=1798000000000&endTime=1798000010000&page=1&pageSize=20'
```

```json
{
  "items": [
    {
      "taskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
      "agentId": "writer",
      "agentName": "写作助手",
      "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
      "conversationTitle": "第一章大纲",
      "goal": "给出两条标题。",
      "status": "COMPLETED",
      "progress": "已选定第二个标题。",
      "queueReason": null,
      "agentQueuePosition": null,
      "errorCode": null,
      "createdAt": 1798000003000,
      "queuedAt": 1798000003000,
      "startedAt": 1798000003050,
      "finishedAt": 1798000008000,
      "durationMs": 4950,
      "waitingDurationMs": 50,
      "deliveryType": "TEXT",
      "fileName": null,
      "modelFinishedAt": 1798000008000,
      "sourceType": "USER",
      "sourceId": null,
      "projectId": "ae969390-93ba-454b-90b1-d4bbaeb9d7d5",
      "projectName": "示例工程",
      "model": "example-model",
      "reasoningEffort": "high",
      "modelSource": "TASK",
      "reasoningEffortSource": "TASK"
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

- `total` 是筛选后总数，超过最后一页时 `items` 为空数组，保留总数。无效状态、时间区间或分页参数返回 HTTP 400。
- `goal` 最多展示前 120 个字符。查看全文使用结果接口。`sourceType`、`sourceId`、`projectId`、`projectName`、`model`、`reasoningEffort`、`modelSource`、`reasoningEffortSource` 在列表项、任务快照及完整结果的 `task` 中含义相同。检索目标不会搜索交接材料。
- `queuedAt` 与 `createdAt` 相同。`waitingDurationMs` 从入队计算到实际开始，仍在排队时计算到当前时间，未开始就终止的任务计算到终止时刻。`durationMs` 不含排队时间，未开始时为 null，开始后优先计算到 `modelFinishedAt`，该字段为空时取 `finishedAt` 或当前时刻。文件任务的审批与保存耗时不计入模型时长。两种耗时均以毫秒计，最小值为 0。
- 仅 `QUEUED` 任务有 `agentQueuePosition`，从 1 开始，按同角色完整队列计算，包含重启后暂停的任务。分页和筛选不改变排位。
- `queueReason` 可能为 `RESTART_PAUSED`（重启后待确认）、`WAITING_APPROVAL`（同角色前一任务等待审批）、`SAVING`（同角色前一任务正在保存）、`AUTH_REQUIRED`（需授权）、`USAGE_LIMIT`（用量受限）、`MODEL_UNAVAILABLE`（模型待验证或暂不可用）、`AGENT_BUSY`（同角色执行中或前方还有任务）、`GLOBAL_LIMIT`（全局并发已满）。非排队任务或暂时没有阻塞原因时为 null。

### 任务统计

`GET /api/tasks/statistics` 接受列表中的六个筛选参数，统计所有匹配记录，不按页截取。若指定了 `status`，其余状态计数为 0。没有匹配时所有计数均为 0。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/statistics?agentId=writer&conversationId=232ac137-12dd-4eb7-bf15-1203d5749352&status=COMPLETED&status=INTERRUPTED&keyword=%E6%A0%87%E9%A2%98&startTime=1798000000000&endTime=1798000010000'
```

```json
{"total":1,"queued":0,"running":0,"interrupting":0,"completed":1,"failed":0,"interrupted":0,"cancelled":0,"pendingReview":0,"waitingApproval":0,"saving":0}
```

### 任务完整结果

`GET /api/tasks/{id}/result` 使用本地任务 ID 和所属角色的 `X-Agent-Id`。未传请求头返回 HTTP 400。任务不存在、角色归属不匹配或角色已删除时返回 HTTP 404。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/result' --header 'X-Agent-Id: writer'
```

```json
{
  "task": {
    "id": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
    "agentId": "writer",
    "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
    "status": "COMPLETED",
    "turnId": "turn-example",
    "goal": "给出两条标题。",
    "progress": "已选定第二个标题。",
    "errorCode": null,
    "createdAt": 1798000003000,
    "startedAt": 1798000003050,
    "finishedAt": 1798000008000,
    "restartPaused": false,
    "reviewedAt": null,
    "reviewResult": null,
    "deliveryType": "TEXT",
    "fileName": null,
    "modelFinishedAt": 1798000008000,
    "sourceType": "USER",
    "sourceId": null,
    "projectId": "ae969390-93ba-454b-90b1-d4bbaeb9d7d5",
    "projectName": "示例工程",
    "model": "example-model",
    "reasoningEffort": "high",
    "modelSource": "TASK",
    "reasoningEffortSource": "TASK"
  },
  "agentName": "写作助手",
  "conversationTitle": "第一章大纲",
  "additionalInputs": [
    "请保留雨景。"
  ],
  "output": "雨停以后、旧城时钟",
  "durationMs": 4950,
  "approvalId": null,
  "artifactId": null,
  "operations": []
}
```

`task.goal` 保留完整初始目标。`additionalInputs` 按写入顺序列出追加的用户要求，无追加时为空数组。`output` 是该任务已保存的模型文本，尚无回复时为空字符串。运行中、失败或中断的任务也可查看已有部分内容，是否完成以 `task.status` 为准。 `approvalId`、`artifactId` 与任务详情含义一致，`operations` 是该任务全部审批版本的操作记录。修改交付正文不会改写模型的原始 `output`，当前文件内容以审批详情中的 `content` 为准。

<a id="approvals"></a>
## 9. 文件与命令审批中心

本节的查询、批准和拒绝接口也适用于[项目文件及命令申请](#project-approvals)。请按审批记录的 `deliveryType` 区分操作。项目操作不得调用调整范围接口，不产生可下载的角色产物。以下文件示例展示原有的平台文本产物流程。

用户提交 `MARKDOWN_FILE` 或 `TEXT_FILE` 任务，模型完成文本生成后，任务进入 `WAITING_APPROVAL`。平台保存待确认的正文快照和审批记录，用户明确同意前不会创建目标文件。没有超时自动批准。原有的 `/review` 用于事后核对不确定的执行结果，不能授权保存。

### 审批列表

跨角色查询，无需角色请求头。查询条件均可省略，多个条件同时生效。保留已停用、已归档的历史和每个审批版本，排除已删除角色。按申请时间倒序，同毫秒内后创建的在前。分页无结果时 `items` 为 `[]`。

| 参数 | 说明 |
|---|---|
| `agentId`、`taskId` | 按角色 ID、任务 ID 精确筛选 |
| `status` | 单个审批状态，见下表。不要传任务状态 |
| `page`、`pageSize` | 页码从 1 开始，默认 1。每页 1～100 条，默认 20 |

| 审批 `status` | 当前版本的含义 |
|---|---|
| `PENDING` | 等待用户确认，允许批准或拒绝，平台文本产物还可修改范围 |
| `APPROVED` | 已授权本次操作，具体执行结果取 `taskStatus` 和 `errorCode` |
| `REJECTED` | 用户拒绝本次操作，任务取消 |
| `SUPERSEDED` | 用户修改范围，生成了新版本，旧版不可再批准 |
| `CANCELLED` | 等待期间用户通过任务中断接口取消，审批同时关闭 |

```text
curl --request GET 'http://127.0.0.1:17860/api/approvals?agentId=writer&taskId=cc976198-5985-4d82-9ae1-b913c419c021&status=PENDING&page=1&pageSize=20'
```

```json
{
  "items": [
    {
      "id": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "agentId": "writer",
      "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
      "version": 1,
      "status": "PENDING",
      "taskStatus": "WAITING_APPROVAL",
      "deliveryType": "MARKDOWN_FILE",
      "fileName": "标题.md",
      "sizeBytes": 12,
      "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
      "createdAt": 1798000105000,
      "decidedAt": null
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

`id` 是本次审批 ID。`version` 从 1 开始，`taskStatus` 取关联任务的当前状态。`sizeBytes`、`sha256` 对应审批内容的 UTF-8 字节数和 SHA-256 十六进制摘要。项目文件的原文摘要另见 `projectOperation.change.sha256`。`createdAt` 为申请时刻，`decidedAt` 为决策或失效时刻，待审批时为 null。

### 审批统计

跨角色查询，接受与列表相同的可选 `agentId`、`taskId` 和单选 `status`，不传分页参数。统计单位为审批版本。状态筛选同样影响计数，未命中时各项均为 0。

```text
curl --request GET 'http://127.0.0.1:17860/api/approvals/statistics?agentId=writer&taskId=cc976198-5985-4d82-9ae1-b913c419c021&status=PENDING'
```

```json
{"total":1,"pending":1,"approved":0,"rejected":0,"superseded":0,"cancelled":0}
```

### 审批详情与操作记录

以下审批详情、决策和调整范围接口均要求 `X-Agent-Id` 为所属角色。缺失返回 400，审批不存在、角色不匹配或已删除返回 404。详情包含列表字段，并将以下信息返回给用户核对。

| 字段 | 含义 |
|---|---|
| `projectOperation`、`executionResult` | [项目操作范围和命令结果](#project-approvals)，平台产物审批中两者均为 null |
| `content`、`relativePath` | 平台产物审批下，本版本待保存的完整正文及相对平台数据目录的路径。不可自行拼接绝对路径提交 |
| `action`、`impact`、`verification` | 平台产物操作类型为 `SAVE_TEXT_FILE`，同时返回影响说明和校验方法。批准前应展示角色、任务、文件名、正文和上述信息 |
| `artifactId`、`errorCode` | 当前审批版本的已验证产物 ID 和关联任务的错误码，无值时分别为 null |
| `operations` | 该任务所有审批版本的历史操作，按记录 ID 升序。包含字符串 `id`、`taskId`、`approvalId`、动作 `action`、处理结果 `result` 和毫秒时间 `createdAt` |

审计动作包括 `REQUEST`（申请）、`REVISE`（原版本失效）、`APPROVE`（批准）、`REJECT`（拒绝）、`CANCEL`（取消）、`SAVE`（保存平台产物）、`PROJECT_FILE`（写项目文件）、`PROJECT_COMMAND`（执行命令）和 `RECOVER`（重启核验）。决策记录的 `result` 是审批状态，保存和恢复记录的值可为 `COMPLETED` 或具体错误码。详情中的 `operations` 与任务完整结果的同名字段使用相同结构。

```text
curl --request GET 'http://127.0.0.1:17860/api/approvals/b1384938-8b97-4a49-b31f-f349e821cc04' --header 'X-Agent-Id: writer'
```

```json
{
  "id": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "version": 1,
  "status": "PENDING",
  "taskStatus": "WAITING_APPROVAL",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "标题.md",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "createdAt": 1798000105000,
  "decidedAt": null,
  "content": "雨停以后",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/标题.md",
  "action": "SAVE_TEXT_FILE",
  "impact": "仅新增一份文件，禁止覆盖已有文件。",
  "verification": "保存后核对文件大小和 SHA-256 内容摘要。",
  "artifactId": null,
  "errorCode": null,
  "operations": [
    {
      "id": "1",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798000105000
    }
  ],
  "projectOperation": null,
  "executionResult": null
}
```

### 同意保存

请求体仅包含必填正整数 `version`，使用用户实际查看的审批版本。目标、正文和摘要由服务端读取。平台产物的一次授权只新增这一个文件。保存成功后可按 `artifactId` 获取产物。

```text
curl --request POST 'http://127.0.0.1:17860/api/approvals/b1384938-8b97-4a49-b31f-f349e821cc04/approve' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"version":1}'
```

```json
{
  "id": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "version": 1,
  "status": "APPROVED",
  "taskStatus": "COMPLETED",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "标题.md",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "createdAt": 1798000105000,
  "decidedAt": 1798000110000,
  "content": "雨停以后",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/标题.md",
  "action": "SAVE_TEXT_FILE",
  "impact": "仅新增一份文件，禁止覆盖已有文件。",
  "verification": "保存后核对文件大小和 SHA-256 内容摘要。",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "errorCode": null,
  "operations": [
    {
      "id": "1",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798000105000
    },
    {
      "id": "2",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "APPROVE",
      "result": "APPROVED",
      "createdAt": 1798000110000
    },
    {
      "id": "3",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "SAVE",
      "result": "COMPLETED",
      "createdAt": 1798000110100
    }
  ],
  "projectOperation": null,
  "executionResult": null
}
```

同一审批 ID 和版本重复批准返回当前详情，不重复写入。并发请求可能先看到 `taskStatus=SAVING`，此时等待任务最终回执。若用户已同意但落盘失败，HTTP 200 仍可返回 `status=APPROVED`，须继续核对 `taskStatus` 和 `errorCode`。

- `COMPLETED` 且有 `artifactId` 时说明本次文件已完成保存校验。
- `FAILED` 时检查 `FILE_EXISTS`、`UNSAFE_PATH` 或 `WRITE_FAILED` 等原因，不覆盖原文件。
- `PENDING_REVIEW` 时可能已写入，检查 `WRITE_UNCERTAIN` 或 `SERVICE_RESTART`，不要自动重写。

### 拒绝保存

与批准互斥。请求体必填正整数 `version`。拒绝后保留原始对话和已生成文本，目标文件不会创建。重复拒绝同一版本可取得已拒绝的详情，反向更改已生效的决定返回 409。

```text
curl --request POST 'http://127.0.0.1:17860/api/approvals/b1384938-8b97-4a49-b31f-f349e821cc04/reject' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"version":1}'
```

```json
{
  "id": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "version": 1,
  "status": "REJECTED",
  "taskStatus": "CANCELLED",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "标题.md",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "createdAt": 1798000105000,
  "decidedAt": 1798000110000,
  "content": "雨停以后",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/标题.md",
  "action": "SAVE_TEXT_FILE",
  "impact": "仅新增一份文件，禁止覆盖已有文件。",
  "verification": "保存后核对文件大小和 SHA-256 内容摘要。",
  "artifactId": null,
  "errorCode": "APPROVAL_REJECTED",
  "operations": [
    {
      "id": "1",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798000105000
    },
    {
      "id": "2",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REJECT",
      "result": "REJECTED",
      "createdAt": 1798000110000
    }
  ],
  "projectOperation": null,
  "executionResult": null
}
```

### 调整保存范围

仅处理平台文本产物的待审批版本。`version` 为当前正整数版本，`deliveryType` 必须为 `MARKDOWN_FILE` 或 `TEXT_FILE`，`fileName` 必须按所选类型重新提交。`content` 可选，省略或传 null 时沿用当前审批正文。若修改则须为有效非空白文本，最多 32000。修改文件名、交付格式或正文均产生新审批 ID 和新版本，不重新调用模型。

```text
curl --request PUT 'http://127.0.0.1:17860/api/approvals/b1384938-8b97-4a49-b31f-f349e821cc04/scope' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"version":1,"deliveryType":"TEXT_FILE","fileName":"新版标题.txt","content":"天晴了"}'
```

```json
{
  "id": "4c5900ab-baff-47d8-8ff6-416a14e78f85",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "version": 2,
  "status": "PENDING",
  "taskStatus": "WAITING_APPROVAL",
  "deliveryType": "TEXT_FILE",
  "fileName": "新版标题.txt",
  "sizeBytes": 9,
  "sha256": "d9a977af7c65c02f4881e1259aa6f527cdb0b1624144adfaecf42e3b72c8dcc8",
  "createdAt": 1798000110100,
  "decidedAt": null,
  "content": "天晴了",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/新版标题.txt",
  "action": "SAVE_TEXT_FILE",
  "impact": "仅新增一份文件，禁止覆盖已有文件。",
  "verification": "保存后核对文件大小和 SHA-256 内容摘要。",
  "artifactId": null,
  "errorCode": null,
  "operations": [
    {
      "id": "1",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798000105000
    },
    {
      "id": "2",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "action": "REVISE",
      "result": "SUPERSEDED",
      "createdAt": 1798000110000
    },
    {
      "id": "3",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "4c5900ab-baff-47d8-8ff6-416a14e78f85",
      "action": "REQUEST",
      "result": "PENDING",
      "createdAt": 1798000110100
    }
  ],
  "projectOperation": null,
  "executionResult": null
}
```

前端应以响应中的新 `id`、`version` 和最新正文重新展示并等待明确确认。旧版变为 `SUPERSEDED`，继续批准旧 ID 返回 409。范围未变返回 `APPROVAL_UNCHANGED`。版本不一致返回 `APPROVAL_VERSION_MISMATCH`，不可自动改用新版本批准。

<a id="artifacts"></a>
## 10. 文本产物

三个接口均要求 `X-Agent-Id` 与所属角色一致。已停用或已归档的历史文件仍可查询。角色不匹配、已删除或资源不存在时返回 404。客户端只传本地资源 ID，不传文件路径。

### 任务产物列表

指定任务 ID。当前每项文件交付任务最多生成一条产物记录。纯文本任务、未批准或尚未核验时返回空数组。任务不存在或不属于该角色时返回 `TASK_NOT_FOUND`。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/artifacts' --header 'X-Agent-Id: writer'
```

```json
[
  {
    "id": "e99d1cbf-b84e-41d4-910b-5742f1124409",
    "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
    "agentId": "writer",
    "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
    "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
    "fileName": "标题.md",
    "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/标题.md",
    "sizeBytes": 12,
    "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
    "createdAt": 1798000110100,
    "integrity": "VERIFIED"
  }
]
```

### 产物详情

指定产物 ID。文件被移走或修改时仍返回数据库保存的原始信息，另用 `integrity` 说明这次检查的结果。`relativePath` 是相对平台数据目录的位置，`sizeBytes`、`sha256` 是保存时的字节数与内容摘要，`createdAt` 为产物记录创建时间。

```text
curl --request GET 'http://127.0.0.1:17860/api/artifacts/e99d1cbf-b84e-41d4-910b-5742f1124409' --header 'X-Agent-Id: writer'
```

```json
{
  "id": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "fileName": "标题.md",
  "relativePath": "agents/writer/artifacts/cc976198-5985-4d82-9ae1-b913c419c021/标题.md",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "createdAt": 1798000110100,
  "integrity": "VERIFIED"
}
```

| `integrity` | 含义 | 下载结果 |
|---|---|---|
| `VERIFIED` | 文件可读，大小和摘要匹配 | 重新校验通过后返回 200 |
| `MISSING` | 找不到目标文件 | 409 `ARTIFACT_MISSING` |
| `MODIFIED` | 文件大小或内容已改变 | 409 `ARTIFACT_MODIFIED` |
| `UNAVAILABLE` | 路径不安全、文件类型不符或无法读取 | 409 `ARTIFACT_UNAVAILABLE` |

### 下载产物

```text
curl --request GET 'http://127.0.0.1:17860/api/artifacts/e99d1cbf-b84e-41d4-910b-5742f1124409/download' --header 'X-Agent-Id: writer'
```

HTTP 200 返回附件，`Content-Type` 为 `application/octet-stream`，`Content-Disposition` 含 UTF-8 文件名，`Content-Length` 为字节数。示例文件下载后按 UTF-8 解码得到 `雨停以后`，共 12 字节，无尾随换行。前端按二进制读取成功响应，失败时按 HTTP 状态读取 JSON 错误，切勿把错误正文保存成文件。由于必须携带角色头，建议用已有的请求客户端发起下载。跨域页面通常读不到 `Content-Disposition`，用产物详情的 `fileName` 命名附件。

<a id="notifications"></a>
## 11. 消息中心与桌面提醒

消息中心面向本机单一账号，以下六个接口均不要求 `X-Agent-Id`。站内消息写入数据库，SSE 只用于提示刷新。任务通知使用固定摘要，正文和审批决定需通过对应资源接口查询。已删除角色或规则关联的记录不会出现在列表、统计及已读处理中。当前渠道为站内消息和可选 Windows 桌面提醒。未接入 Skydive。

### 通知列表

按创建时间倒序，同一毫秒按后写入的在前。可选参数同时生效，无记录时 `items` 为 `[]`。每项已含消息正文和跳转标识，不需要单独查询通知详情。

| 参数 | 说明 |
|---|---|
| `agentId` | 精确筛选所属角色，指定角色时不包含账号级提醒 |
| `type` | 单个通知类型，见下表 |
| `read` | `false` 只查未读，`true` 只查已读，省略查全部 |
| `page`、`pageSize` | 页码从 1 开始，默认 1。每页 1～100 条，默认 20 |

| 通知类型 | 触发条件和跳转目标 |
|---|---|
| `TASK_COMPLETED` | 任务完成，查看任务结果，有 `artifactId` 时可查看产物 |
| `TASK_FAILED` | 任务失败，查看任务错误和已保存进度 |
| `TASK_INTERRUPTED` | 已确认中断，查看已有回复 |
| `TASK_CANCELLED` | 排队取消、待审批取消或拒绝保存，查看任务原因 |
| `APPROVAL_REQUIRED` | 新审批产生，按 `approvalId` 打开该版详情，再核对是否仍在等待 |
| `REVIEW_REQUIRED` | 执行结果不确定，按 `taskId` 查看已有输出并人工核对 |
| `AUTH_REQUIRED` | 授权失效或未取得套餐权限，重新查询账号状态 |
| `USAGE_LIMIT` | 用量受限，额度恢复后再验证模型 |
| `MONITOR_WARNING`、`MONITOR_CRITICAL` | 首次预警、首次严重或预警升级，按 `eventId` 查看事件及当前规则 |
| `MONITOR_RECOVERED`、`MONITOR_STALE` | 恢复或数据中断，查看规则和最后读数 |
| `ADVICE_READY`、`ADVICE_FAILED` | 策略建议已生成或分析失败，按 `adviceId` 查看详情并核对有效性 |
| `HANDOFF_CREATED` | 交接目标任务已创建，按 `handoffId` 或目标 `taskId` 查看进度 |

```text
curl --request GET 'http://127.0.0.1:17860/api/notifications?agentId=writer&type=TASK_COMPLETED&read=false&page=1&pageSize=20'
```

```json
{
  "items": [
    {
      "id": "9c141aac-3851-41da-b569-d5daa9cea12c",
      "type": "TASK_COMPLETED",
      "agentId": "writer",
      "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
      "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
      "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
      "title": "任务已完成",
      "content": "请在任务详情中查看结果。",
      "createdAt": 1798000110100,
      "read": false,
      "readAt": null,
      "desktopStatus": "DISABLED",
      "ruleId": null,
      "eventId": null,
      "adviceId": null,
      "handoffId": null
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

`id` 是通知 ID。`title` 和 `content` 为通知标题及摘要。`agentId`、`conversationId`、`taskId`、`approvalId`、`artifactId`、`ruleId`、`eventId`、`adviceId`、`handoffId` 按关联情况返回，缺失为 null，账号提醒可能没有任何资源 ID。跳转到任务、审批和产物时使用该条通知的 `agentId` 作为请求头。`read` 表示是否已读，未读时 `readAt` 为 null。监控消息使用规则所属角色，交接创建消息使用目标角色。

任务的同一结束事件只保存一条消息。等待核对和核对后的最终结论分开记录。每个新审批版本各有一次待确认提醒。历史提醒不会替代最新业务状态，打开后仍应检查对应申请是否已处理。持续的账号异常按授权状态变化提醒，不根据轮询次数重复生成。监控分析按建议结果提醒，避免同一分析再发普通任务结束提醒。交接创建仅发站内消息，后续目标任务按常规任务规则通知。

### 通知统计

可选查询参数为 `agentId` 和单选 `type`。统计同时返回总数、未读数和已读数，不传 `read` 或分页参数。没有命中时三项均为 0。

```text
curl --request GET 'http://127.0.0.1:17860/api/notifications/statistics?agentId=writer&type=TASK_COMPLETED'
```

```json
{"total":1,"unread":1,"read":0}
```

### 单条标记已读

传通知 ID，无请求体。重复调用保留首次已读时间，不存在或已隐藏返回 404 和 `NOTIFICATION_NOT_FOUND`。标记已读不会批准操作或核对任务。

```text
curl --request POST 'http://127.0.0.1:17860/api/notifications/9c141aac-3851-41da-b569-d5daa9cea12c/read'
```

```json
{
  "id": "9c141aac-3851-41da-b569-d5daa9cea12c",
  "type": "TASK_COMPLETED",
  "agentId": "writer",
  "conversationId": "232ac137-12dd-4eb7-bf15-1203d5749352",
  "taskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "approvalId": "b1384938-8b97-4a49-b31f-f349e821cc04",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "title": "任务已完成",
  "content": "请在任务详情中查看结果。",
  "createdAt": 1798000110100,
  "read": true,
  "readAt": 1798000115000,
  "desktopStatus": "DISABLED",
  "ruleId": null,
  "eventId": null,
  "adviceId": null,
  "handoffId": null
}
```

### 全部标记已读

无参数、无请求体。作用于当前账号所有可见的未读消息，包括账号提醒和其他角色的通知，不受当前列表筛选或页码限制。`updated` 为本次实际更新条数，重复调用可能为 0。

```text
curl --request POST 'http://127.0.0.1:17860/api/notifications/read-all'
```

```json
{"updated":3}
```

### 查看通知设置

本机账号共用一份设置。所有开关只影响后续 Windows 桌面投递，不影响站内消息和 SSE，不补发历史提醒。默认设置如下。

```text
curl --request GET 'http://127.0.0.1:17860/api/notification-settings'
```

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

| 开关 | 生效范围 |
|---|---|
| `desktopEnabled` | Windows 桌面提醒总开关。关闭时忽略各项开关 |
| `taskCompleted`、`taskFailed` | 分别控制任务完成、任务失败 |
| `taskInterrupted` | 任务中断与取消 |
| `approvalRequired`、`reviewRequired` | 分别控制操作待审批、执行结果待核对 |
| `authRequired` | 授权异常与套餐用量受限 |

监控事件和建议消息的桌面投递要求账号总开关与该监控规则的 `desktopEnabled` 均开启。`HANDOFF_CREATED` 的 `desktopStatus` 固定为 `DISABLED`。

### 更新通知设置

全量更新，七个布尔字段均必填，不接受 null。下面的请求启用桌面提醒，执行前需确认用户意愿。

```text
curl --request PUT 'http://127.0.0.1:17860/api/notification-settings' --header 'Content-Type: application/json' --data-raw '{"desktopEnabled":true,"taskCompleted":true,"taskFailed":true,"taskInterrupted":false,"approvalRequired":true,"reviewRequired":true,"authRequired":true}'
```

```json
{
  "desktopEnabled": true,
  "taskCompleted": true,
  "taskFailed": true,
  "taskInterrupted": false,
  "approvalRequired": true,
  "reviewRequired": true,
  "authRequired": true
}
```

通知列表的 `desktopStatus` 记录实际投递阶段。系统调用异步处理，SSE 收到的初始状态可能落后于列表，必要时刷新列表。

| `desktopStatus` | 含义 |
|---|---|
| `DISABLED` | 总开关、分类或规则提醒未开启，仅站内提醒，或建议在桌面投递前已失效 |
| `PENDING` | 已安排投递或结果未确认。重启后不会盲目重复发送 |
| `SUBMITTED` | 已提交给系统通知渠道，不能推断用户已看到或已读 |
| `FAILED` | 投递失败，站内消息仍然保留 |
| `UNAVAILABLE` | 当前桌面环境不支持系统提醒，仍可在消息中心查看 |

<a id="monitor-rules"></a>
## 12. 监控规则与采样

采集程序主动向本机后端上报数值。后端按规则在本地判断、保存最新读数及关键事件，未登录也可检测和发送站内提醒。采集频率由上报端控制，`ttlSeconds` 表示读数有效期。后端不主动请求外部地址，不采集屏幕，不执行建议动作。

监控规则、事件、建议和交接列表均使用 `page`（默认 1，最小 1）及 `pageSize`（默认 20，范围 1～100）。所有筛选项可选，同时传入时须全部匹配。状态和类型参数只接受单个枚举值。结果超出最后一页时返回空 `items` 并保留 `total`。

### 创建监控规则

`X-Agent-Id` 指定已启用角色。首次启用时等待新数据，自动分析将创建该角色的模型任务，可能消耗套餐额度。确认希望自动分析后再开启 `autoAnalyze`。

| 字段 | 创建及全量修改时的约定 |
|---|---|
| `name`、`target`、`metric` | 必填非空白文本。规则名称、监控对象和指标，分别最多 64、128、64 个字符 |
| `source`、`unit` | 可选。来源仅支持 `HTTP`，省略即使用该值。单位最多 32 个字符，默认空串 |
| `direction` | 必填。`BELOW` 监测低值，`ABOVE` 监测高值 |
| `warningThreshold`、`criticalThreshold`、`recoveryThreshold` | 必填有限数字。低值规则要求严重阈值 < 预警阈值 < 恢复阈值，高值规则顺序相反 |
| `ttlSeconds` | 可选整数，1～86400，默认 15。从启用或重置时起等待首条数据，此后按采集时刻计算有效期 |
| `autoAnalyze`、`goal` | 可选。是否在新预警或严重事件时自动分析，默认 false。分析目标最多 2000 个字符，默认空串 |
| `desktopEnabled` | 可选，默认 false。与账号桌面提醒总开关共同生效 |
| `stopAt` | 可选，未来的 Unix 毫秒时间戳，省略或 null 表示不设结束时间 |
| `enabled` | 仅创建可传，默认 true。false 时初始状态为 `DISABLED`。编辑时用独立动作切换状态 |

低值场景。读数低于 30 预警，低于 10 进入严重，恢复到 40 或以上解除。刚好为 30 时不会从正常进入预警，刚好为 10 时不会从预警升级。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"name":"营地补给","source":"HTTP","target":"北侧营地","metric":"粮食","unit":"份","direction":"BELOW","warningThreshold":30,"criticalThreshold":10,"recoveryThreshold":40,"ttlSeconds":60,"autoAnalyze":true,"goal":"预估返程前是否需要补给","desktopEnabled":false,"stopAt":1893456000000,"enabled":true}'
```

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
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": 1798000260000,
  "goal": "预估返程前是否需要补给",
  "context": {}
}
```

高值场景。温度高于 75 预警，高于 85 严重，降到 65 或以下恢复。示例先创建停用的规则，启用后才接收数据。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"name":"机房温度","source":"HTTP","target":"一号机柜","metric":"温度","unit":"℃","direction":"ABOVE","warningThreshold":75,"criticalThreshold":85,"recoveryThreshold":65,"ttlSeconds":60,"autoAnalyze":false,"goal":"给出降温建议","desktopEnabled":false,"stopAt":1893456000000,"enabled":false}'
```

```json
{
  "id": "f83a7c32-dc3e-4162-a750-860a12f226ce",
  "agentId": "writer",
  "name": "机房温度",
  "source": "HTTP",
  "target": "一号机柜",
  "metric": "温度",
  "unit": "℃",
  "direction": "ABOVE",
  "warningThreshold": 75,
  "criticalThreshold": 85,
  "recoveryThreshold": 65,
  "ttlSeconds": 60,
  "autoAnalyze": false,
  "desktopEnabled": false,
  "stopAt": 1893456000000,
  "version": 1,
  "status": "DISABLED",
  "createdAt": 1798000200000,
  "updatedAt": 1798000200000,
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": null,
  "goal": "给出降温建议",
  "context": {}
}
```

### 查询监控规则列表

可跨角色查询，按创建时间倒序，同毫秒后建的在前。筛选项包括 `agentId`、`status` 和 `state`。列表只展示配置摘要和最近读数，`goal` 和采集 `context` 需要从详情获取。

| 字段 | 取值及含义 |
|---|---|
| `status` | 规则运行状态，`ENABLED` 已启用、`PAUSED` 已暂停、`DISABLED` 已停用、`EXPIRED` 已到停止时间 |
| `state` | 检测结果，`WAITING_DATA` 等待新数据、`NORMAL` 正常、`WARNING` 预警、`CRITICAL` 严重、`STALE` 数据中断 |
| `version` | 规则定义版本，从 1 开始。全量编辑递增，切换状态不递增 |
| `cycleId`、`currentEventId` | 当前异常周期及关联风险事件，恢复后清空。数据中断时可能保留旧 ID，不能仅凭 ID 判断风险有效 |
| `sampleId`、`value` | 最近接收的采集方样本标识及读数，尚未收到时均可为 null |
| `observedAt`、`receivedAt`、`validUntil` | 采集时间、后端接收时间和有效期截止时间。仅在启用且数据新鲜时把读数视为当前值 |

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-rules?agentId=writer&status=ENABLED&state=WARNING&page=1&pageSize=20'
```

```json
{
  "items": [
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
      "validUntil": 1798000263000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 查询监控规则详情

需要规则所属角色头。返回最近样本的上下文和分析目标，字段与规则摘要平铺。关注实时数值时按需刷新本接口，同一检测状态内的每条采样不会单独触发 SSE。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2' --header 'X-Agent-Id: writer'
```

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

### 全量修改监控规则

提交完整定义，省略的可选配置恢复为默认值。请勿提交 `enabled` 或从详情复制运行状态。修改将清空当前读数及上下文，结束当前异常周期，使旧建议失效并等待新样本。通常保留原运行状态，已到停止时间的规则修改后为 `DISABLED`，需要显式启用。

```text
curl --request PUT 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"name":"营地补给","source":"HTTP","target":"北侧营地","metric":"粮食","unit":"份","direction":"BELOW","warningThreshold":30,"criticalThreshold":10,"recoveryThreshold":40,"ttlSeconds":90,"autoAnalyze":false,"goal":"预估返程前是否需要补给","desktopEnabled":false,"stopAt":1893456000000}'
```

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
  "ttlSeconds": 90,
  "autoAnalyze": false,
  "desktopEnabled": false,
  "stopAt": 1893456000000,
  "version": 2,
  "status": "ENABLED",
  "createdAt": 1798000200000,
  "updatedAt": 1798000210000,
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": 1798000300000,
  "goal": "预估返程前是否需要补给",
  "context": {}
}
```

### 启用或恢复监控

无请求体。角色须启用，规则尚未到期。暂停、停用或恢复操作按独立场景展示。切换运行状态会回到 `WAITING_DATA`，最近一次历史读数仍可能存在。重复设置当前状态不会重新开始计时。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/enable' --header 'X-Agent-Id: writer'
```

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
  "updatedAt": 1798000215000,
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": 1798000275000,
  "goal": "预估返程前是否需要补给",
  "context": {}
}
```

### 暂停监控

无请求体。运行中可暂停，重复暂停返回当前详情。停止接受新采样并令旧建议过期，保留历史。停用状态不能直接改为暂停。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/pause' --header 'X-Agent-Id: writer'
```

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
  "status": "PAUSED",
  "createdAt": 1798000200000,
  "updatedAt": 1798000215000,
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": null,
  "goal": "预估返程前是否需要补给",
  "context": {}
}
```

### 停用监控

无请求体。停用后保留历史并停止接收采样。超过 `stopAt` 时后端会将规则标为 `EXPIRED`，需先更新停止时间或清空这一字段，再启用。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/disable' --header 'X-Agent-Id: writer'
```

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
  "status": "DISABLED",
  "createdAt": 1798000200000,
  "updatedAt": 1798000215000,
  "state": "WAITING_DATA",
  "cycleId": null,
  "currentEventId": null,
  "sampleId": null,
  "value": null,
  "observedAt": null,
  "receivedAt": null,
  "validUntil": null,
  "goal": "预估返程前是否需要补给",
  "context": {}
}
```

### 逻辑删除监控规则

无请求体。成功返回 HTTP 204，无响应体。停止接收数据，隐藏规则、对应事件、策略建议及相关通知。删除后访问原规则返回 404。操作前请确认要删除的角色和规则。

```text
curl --request DELETE 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2' --header 'X-Agent-Id: writer'
```

### 上报单个样本

只有未到期的 `ENABLED` 规则接收样本。替换示例中的规则 ID 和采集时间，使用采集端实际测量时刻，确保后台收到时样本仍在有效期内。每个新样本生成新标识，同一次采样的网络重试沿用原标识。

| 请求字段 | 约定 |
|---|---|
| `eventId` | 必填，采集方提供的非空白样本标识，最多 128 个字符。返回的规则和事件中称为 `sampleId` |
| `value` | 必填有限 JSON 数字，不能用字符串代替 |
| `observedAt` | 必填正整数毫秒时间戳。不得晚于服务器时间，不早于规则最近更新时间，并严格晚于上次已接受的采集时间 |
| `context` | 可选平铺对象，默认 `{}`。最多 32 个键值，键非空白且不超过 64 个字符。值限布尔值、有限数字或最多 256 个字符的字符串。整个对象重新序列化后最多 4096 个字符，禁止嵌套、数组和 null 值 |

采样上下文可能用于策略分析，只发送本次判断需要的信息。示例中读数首次降至预警线以下。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/samples' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"eventId":"supply-0002","value":25,"observedAt":1798000203000,"context":{"人数":3,"距营地公里":5,"可返程":true,"区域":"北侧"}}'
```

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

- **区分两种 ID。** 请求的 `eventId` 是采集端样本标识。响应的 `eventId` 是这次新生成的平台事件 ID，未产生关键变化时为 null。查询事件和发起分析均使用平台事件 ID。
- **去重与有效期。** 每条规则保留最近 128 个已接受样本标识。重复上报返回 HTTP 200、`accepted=false`、`duplicate=true`、`eventId=null` 以及当前读数，不延长有效期。新标识若已超时或乱序则返回 409。有效期截止时间为 `observedAt + ttlSeconds × 1000`。
- **同一异常周期。** 首次越过严重阈值时可直接产生 `CRITICAL`。重复同级样本只更新读数。预警升级会在同一 `cycleId` 下生成新的严重事件，并使旧建议过期。恢复前保持已触发的最高等级。达到恢复阈值生成 `RECOVERED`，回到 `NORMAL`，清空当前周期和风险事件。
- **中断与重启。** 启用后迟迟没有首条样本或最近读数失效时，后台约每秒检查一次，进入 `STALE` 并使旧建议过期。持续中断期间不反复提醒。恢复采集后按新值判断，原异常周期内同级读数不会重复预警。重启后已过期的读数显示中断，其他启用规则等待新读数，不补发历史告警或自动分析旧数据。

重复同一采样时，若尚无其他样本，返回示例如下。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/samples' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"eventId":"supply-0002","value":25,"observedAt":1798000203000,"context":{"人数":3,"距营地公里":5,"可返程":true,"区域":"北侧"}}'
```

```json
{
  "accepted": false,
  "duplicate": true,
  "ruleId": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "state": "WARNING",
  "value": 25,
  "cycleId": "83083d31-5cc2-4b07-97d5-327e5e881a59",
  "currentEventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "eventId": null,
  "observedAt": 1798000203000,
  "receivedAt": 1798000203030,
  "validUntil": 1798000263000
}
```

<a id="monitor-events"></a>
## 13. 监控事件

仅保存关键变化及其发生时的样本快照。事件类型 `type` 为 `WARNING`、`CRITICAL`、`RECOVERED` 或 `STALE`。普通采样可从规则详情查看最近一次读数。

### 查询单条规则的事件

带规则所属角色头。支持按 `type` 筛选，按事件生成时间倒序。历史中可能有多版规则，`ruleVersion` 标明事件发生时的版本。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-rules/20c5e8f9-e231-4734-8714-e77ace7e0fe2/events?type=WARNING&page=1&pageSize=20' --header 'X-Agent-Id: writer'
```

```json
{
  "items": [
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
      "detectionMs": 2
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 查询监控事件列表

跨角色查询，支持 `agentId`、`ruleId`、`type` 及分页参数。记录按生成时间倒序。列表不返回采集上下文。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-events?agentId=writer&ruleId=20c5e8f9-e231-4734-8714-e77ace7e0fe2&type=WARNING&page=1&pageSize=20'
```

```json
{
  "items": [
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
      "detectionMs": 2
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 统计监控事件

可选筛选项与跨角色事件列表相同，不传分页参数。按事件计数，同一周期内的预警、升级和恢复分别计数。筛选单一类型后其余类型计数为 0。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-events/statistics?agentId=writer&ruleId=20c5e8f9-e231-4734-8714-e77ace7e0fe2&type=WARNING'
```

```json
{
  "total": 1,
  "warning": 1,
  "critical": 0,
  "recovered": 0,
  "stale": 0
}
```

### 查询监控事件详情

`X-Agent-Id` 必须匹配规则所属角色。详情增加发生时的 `context`。本地检测耗时 `detectionMs` 从接收采样到生成事件计算，单位毫秒，不含模型分析。中断事件的该字段为 null，读数和采集、接收时间可能取自最后有效样本，尚无样本时均可为空。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-events/5013028f-ffc6-44e2-8c37-87437b837280' --header 'X-Agent-Id: writer'
```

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

<a id="monitor-advices"></a>
## 14. 策略建议

预警或严重事件独立触发建议流程。先落库本地告警，再异步检查授权并创建该角色的新会话和文本任务。仅提供建议，平台不自动执行其中的操作。正常、恢复、中断和同级重复样本不自动创建分析任务。

| `status` | 含义与处理方式 |
|---|---|
| `PENDING` | 已登记，可能正在检查授权或等待执行，`taskId` 可暂时为 null |
| `GENERATING` | 模型正在分析，等待最终结果 |
| `VALID` | 结构和风险等级通过校验。使用前核对规则仍启用、读数有效且当前风险事件仍匹配 |
| `EXPIRED` | 规则更新、暂停、停用、到期、风险升级、恢复、断流或重启等已使建议失效。历史正文可能保留，迟到的回复不能恢复有效状态。查询时会检查有效期，后台尚未记录失效时间时 `expiredAt` 可能为 null |
| `FAILED` | 调度、执行或校验失败。若 `errorCode=INVALID_ADVICE`，模型回复未通过结构或风险等级校验，即便任务本身为 `COMPLETED` 也不可作为建议使用 |
| `SKIPPED` | 未开启自动分析（`AUTO_DISABLED`）、授权不可用、用户取消或中断等。核对 `errorCode`，有效事件允许手动分析 |

### 手动分析当前风险事件

仅接受平台事件 ID 和所属角色头，无请求体。要求角色、规则及当前数据有效，且事件匹配最新规则版本、异常周期与风险等级。若已恢复、过期或发生升级，原事件返回 409 和 `MONITOR_EVENT_INACTIVE`。

已有等待中、生成中或有效建议时，重复调用返回同一条记录。其他情况下可为仍有效的事件创建新尝试，`attempt` 按事件递增。关闭自动分析时已有一条 `SKIPPED` 记录，后续手动分析从第 2 次开始。示例复用刚登记的首次分析，HTTP 200 不表示模型已经生成建议。

```text
curl --request POST 'http://127.0.0.1:17860/api/monitor-events/5013028f-ffc6-44e2-8c37-87437b837280/analyze' --header 'X-Agent-Id: writer'
```

```json
{
  "id": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "ruleId": "20c5e8f9-e231-4734-8714-e77ace7e0fe2",
  "eventId": "5013028f-ffc6-44e2-8c37-87437b837280",
  "agentId": "writer",
  "riskLevel": "WARNING",
  "attempt": 1,
  "taskId": null,
  "status": "PENDING",
  "summary": null,
  "recommendation": null,
  "reason": null,
  "alternative": null,
  "errorCode": null,
  "createdAt": 1798000203033,
  "startedAt": null,
  "finishedAt": null,
  "expiredAt": null,
  "durationMs": null
}
```

### 查询策略建议列表

可选 `agentId`、`ruleId`、平台 `eventId`、建议 `status` 和分页参数，按创建时间倒序。列表以一次分析尝试为单位，保留各次结果。建议字段包含 `summary` 摘要、`recommendation` 建议、`reason` 理由、`alternative` 备选方案，生成前可能均为 null。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-advices?agentId=writer&ruleId=20c5e8f9-e231-4734-8714-e77ace7e0fe2&eventId=5013028f-ffc6-44e2-8c37-87437b837280&status=VALID&page=1&pageSize=20'
```

```json
{
  "items": [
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
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 查询策略建议详情

需要规则所属角色头。分析使用触发值、当前有效读数与上下文、规则目标及同一版本近期关键事件。以详情 `status` 判断有效性，`riskLevel` 为触发时的 `WARNING` 或 `CRITICAL`，`durationMs` 为 `finishedAt - startedAt`，不含授权与排队时间，缺少起止时间则为 null。原始模型输出留在关联任务结果中。

```text
curl --request GET 'http://127.0.0.1:17860/api/monitor-advices/777c9688-ff32-4537-88a3-e66ce8a3e197' --header 'X-Agent-Id: writer'
```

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

<a id="handoffs"></a>
## 15. 角色交接

交接分为预览和确认。源任务须为 `COMPLETED`，源角色与目标角色均启用且不能相同。目标角色得到用户指定的指令和一份已确认的材料，使用自己的新会话、角色设定和已确认记忆。不会传递源角色的完整对话、长期记忆、线程、文件路径、凭据或操作权限。

### 预览交接范围

在路径中填写源任务 ID，`X-Agent-Id` 指定源角色。预览只核对材料，不创建目标会话或任务，不调用模型。只接受下表字段。

| 请求字段 | 约定 |
|---|---|
| `targetAgentId` | 必填，接收角色 ID |
| `instruction` | 必填，目标任务指令，非空白。指令和实际交接正文合计最多 32000 个 UTF-16 代码单元，超限请改用精简摘要 |
| `handoffType` | 必填，`SUMMARY` 表示指定摘要，`ARTIFACT` 表示本次任务的已批准文本产物 |
| `summary`、`artifactId` | 二选一。`SUMMARY` 仅传用户指定的非空白摘要，`ARTIFACT` 仅传源任务的产物 ID。后端核对归属、保存审批和文件实际内容，使用审批后的定稿 |
| `deliveryType`、`fileName` | 目标任务的交付要求。默认 `TEXT` 且不传文件名。`TEXT_FILE` 和 `MARKDOWN_FILE` 分别要求合法的 `.txt` 和 `.md` 文件名，遵守[提交任务](#提交任务)的命名约束 |

**指定摘要，目标返回文本。** 下面只将已选标题交给下一角色，不发送另一个备选标题。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"给出标题的封面设计建议。","handoffType":"SUMMARY","summary":"雨停以后","deliveryType":"TEXT"}'
```

```json
{
  "handoffId": "df103932-d404-4897-98b6-7ce5ecc1e2d1",
  "sourceAgentId": "writer",
  "sourceTaskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "targetAgentId": "designer",
  "instruction": "给出标题的封面设计建议。",
  "handoffType": "SUMMARY",
  "artifactId": null,
  "content": "雨停以后",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "deliveryType": "TEXT",
  "fileName": null,
  "impact": "仅将本次指令与指定材料交给目标角色，创建新会话和任务，可能消耗模型用量。目标任务仅返回文本。",
  "createdAt": 1798000270000,
  "expiresAt": 1798000570000
}
```

指定摘要也可要求目标交付纯文本文件或 Markdown 文件。以下为两个独立预览请求，响应结构相同。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"给出标题的封面设计建议。","handoffType":"SUMMARY","summary":"雨停以后","deliveryType":"TEXT_FILE","fileName":"封面方案.txt"}'
```

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"给出标题的封面设计建议。","handoffType":"SUMMARY","summary":"雨停以后","deliveryType":"MARKDOWN_FILE","fileName":"封面方案.md"}'
```

**交接已批准产物。** 目标可直接回复，也可要求生成新文件。下面依次展示文本回复、纯文本文件和 Markdown 文件三种独立预览。第三个示例的预览 ID 用于后续确认。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"为定稿标题写一份封面文字方案。","handoffType":"ARTIFACT","artifactId":"e99d1cbf-b84e-41d4-910b-5742f1124409","deliveryType":"TEXT"}'
```

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"为定稿标题写一份封面文字方案。","handoffType":"ARTIFACT","artifactId":"e99d1cbf-b84e-41d4-910b-5742f1124409","deliveryType":"TEXT_FILE","fileName":"封面方案.txt"}'
```

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoff-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"targetAgentId":"designer","instruction":"为定稿标题写一份封面文字方案。","handoffType":"ARTIFACT","artifactId":"e99d1cbf-b84e-41d4-910b-5742f1124409","deliveryType":"MARKDOWN_FILE","fileName":"封面方案.md"}'
```

```json
{
  "handoffId": "df103932-d404-4897-98b6-7ce5ecc1e2de",
  "sourceAgentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "targetAgentId": "designer",
  "instruction": "为定稿标题写一份封面文字方案。",
  "handoffType": "ARTIFACT",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "content": "雨停以后",
  "sizeBytes": 12,
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面方案.md",
  "impact": "仅将本次指令与指定材料交给目标角色，创建新会话和任务，可能消耗模型用量。目标任务保存文件前须独立审批。",
  "createdAt": 1798000270000,
  "expiresAt": 1798000570000
}
```

向用户展示源任务、目标角色、`instruction`、`content`、`deliveryType`、文件名及 `impact`。正文的 `sizeBytes` 和 `sha256` 按 UTF-8 计算。每个源任务只保留最新一份未确认预览，5 分钟后过期，`expiresAt` 是绝对时间。重新预览会替换旧预览，服务重启也会使未确认的标识失效。用户放弃时无需调用确认接口。

### 确认交接并创建任务

使用相同的源任务 ID 和源角色头。用户确认当前预览后，仅发送 `handoffId`。附带新参数会返回 400，改变指令、材料、目标或交付方式均须重新预览。确认时检查模型授权、源任务和双方角色，文件还会重新核验，缺失或被修改时不会创建交接任务。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoffs' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"handoffId":"df103932-d404-4897-98b6-7ce5ecc1e2de"}'
```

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
  "createdAt": 1798000270000,
  "confirmedAt": 1798000275000,
  "instruction": "为定稿标题写一份封面文字方案。",
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "content": "雨停以后",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409"
}
```

`id` 等于确认时的 `handoffId`。一次成功确认只会创建一个新会话和一个目标任务。请求超时或重启后重试相同标识，将返回原记录及目标任务当前状态，不会再次入队。新建另一份预览并确认属于新的交接。确认后执行的是已保存的快照，不再读取源文件。

### 查询交接列表

允许跨角色查询，可按 `sourceAgentId`、`targetAgentId` 和分页参数筛选。按确认时间倒序。列表不含指令、正文、内容摘要值或源产物 ID。记录中的 `deliveryType` 和 `fileName` 是用户确认交接时的要求，后续调整目标保存范围请查看目标任务及其最新审批。

```text
curl --request GET 'http://127.0.0.1:17860/api/handoffs?sourceAgentId=writer&targetAgentId=designer&page=1&pageSize=20'
```

```json
{
  "items": [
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
      "createdAt": 1798000270000,
      "confirmedAt": 1798000275000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 查询交接详情

用交接 ID 和源或目标角色的 `X-Agent-Id` 读取，第三方角色返回 404。若一方已删除，另一方可继续读取已确认的材料，已删除一方的资源标识隐藏。两方都删除后不再出现在列表。读取交接详情不会授予目标角色访问源文件接口的权限。

```text
curl --request GET 'http://127.0.0.1:17860/api/handoffs/df103932-d404-4897-98b6-7ce5ecc1e2de' --header 'X-Agent-Id: designer'
```

```json
{
  "id": "df103932-d404-4897-98b6-7ce5ecc1e2de",
  "sourceAgentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "targetAgentId": "designer",
  "targetConversationId": "58984218-6671-4c32-8d57-bc88d6077078",
  "targetTaskId": "f918298d-d0ab-4d9d-975f-92ed6ac13f7e",
  "targetTaskStatus": "WAITING_APPROVAL",
  "handoffType": "ARTIFACT",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面方案.md",
  "createdAt": 1798000270000,
  "confirmedAt": 1798000275000,
  "instruction": "为定稿标题写一份封面文字方案。",
  "sha256": "b86e815f490200dfd4cb51f8844e159f19e855413919ae0b3d81d2358a88d3cf",
  "content": "雨停以后",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409"
}
```

`targetTaskStatus` 跟随目标任务。此处为 `WAITING_APPROVAL`，用目标 `targetAgentId` 和 `targetTaskId` 查询最新目标任务，取得其独立的 `approvalId`。源产物已经获批和交接成功，均不能替代目标文件的审批。

### 查询指定任务的交接记录

路径使用本地任务 ID，角色头必须与该任务一致。既包含此任务发出的交接，也包含创建此任务的交接，返回与全局列表相同的分页摘要。用 `sourceTaskId` 和 `targetTaskId` 判断方向。

按源任务查询。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/handoffs?page=1&pageSize=20' --header 'X-Agent-Id: writer'
```

```json
{
  "items": [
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
      "createdAt": 1798000270000,
      "confirmedAt": 1798000275000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

按接收任务查询。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/f918298d-d0ab-4d9d-975f-92ed6ac13f7e/handoffs?page=1&pageSize=20' --header 'X-Agent-Id: designer'
```

```json
{
  "items": [
    {
      "id": "df103932-d404-4897-98b6-7ce5ecc1e2de",
      "sourceAgentId": "writer",
      "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "targetAgentId": "designer",
      "targetConversationId": "58984218-6671-4c32-8d57-bc88d6077078",
      "targetTaskId": "f918298d-d0ab-4d9d-975f-92ed6ac13f7e",
      "targetTaskStatus": "WAITING_APPROVAL",
      "handoffType": "ARTIFACT",
      "deliveryType": "MARKDOWN_FILE",
      "fileName": "封面方案.md",
      "createdAt": 1798000270000,
      "confirmedAt": 1798000275000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

<a id="experiences"></a>
## 16. 角色经验

用户为已完成的任务记录实际结果和结论。每个任务最多保留一条经验，用户确认后才用于后续推理。保存、确认和删除均在本机完成，不触发模型请求，也不会自动改写角色的偏好或决定。

普通任务只使用同一角色、同一项目已确认的非监控经验。无项目任务、交接和续接只使用本角色无项目的非监控经验。策略分析只使用本角色同一规则、同一版本的已确认监控经验。每次按确认时间从新到旧选取最多 5 条，总计不超过 4000 个 UTF-16 代码单元，放不下完整一条时停止追加。删除监控规则后，相关经验仍可查阅、删除，不再用于策略分析。

### 查询角色经验列表

路径使用角色 ID，无需额外角色头。可选 `status` 取 `DRAFT` 或 `CONFIRMED`，省略时包含两种状态。`page` 从 1 开始，`pageSize` 默认 20，范围 1～100。按最后更新时间倒序排列，越界返回空数组并保留 `total`。

```text
curl --request GET 'http://127.0.0.1:17860/api/agents/writer/experiences?status=CONFIRMED&page=1&pageSize=20'
```

```json
{
  "items": [
    {
      "id": "3074281d-94d6-4568-a697-b450955e8c71",
      "agentId": "writer",
      "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
      "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
      "adoption": "ADOPTED",
      "actualResult": "补给后按时返程。",
      "conclusion": "北侧返程前先核实补给点。",
      "status": "CONFIRMED",
      "version": 1,
      "createdAt": 1798000320000,
      "updatedAt": 1798000330000,
      "confirmedAt": 1798000330000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

### 查询任务经验

以下四个接口均使用来源任务 ID 和该任务所属角色的 `X-Agent-Id`。返回的 `id` 是经验标识，编辑和确认时作为 `experienceId` 提交。`sourceTaskId` 是来源任务，`adviceId` 仅监控任务有值。未记录或已删除经验时返回 HTTP 404 和 `EXPERIENCE_NOT_FOUND`。任务不存在或角色不匹配返回 HTTP 404 和 `TASK_NOT_FOUND`。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience' --header 'X-Agent-Id: writer'
```

```json
{
  "id": "3074281d-94d6-4568-a697-b450955e8c71",
  "agentId": "writer",
  "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "adoption": "ADOPTED",
  "actualResult": "补给后按时返程。",
  "conclusion": "北侧返程前先核实补给点。",
  "status": "DRAFT",
  "version": 1,
  "createdAt": 1798000320000,
  "updatedAt": 1798000320000,
  "confirmedAt": null
}
```

### 新建或修改经验草稿

来源任务须为 `COMPLETED`。监控任务还须有与该任务实际关联的有效建议，允许记录曾有效、后来过期且保留完整正文的建议。迟到的无效回复、校验失败或已删除规则不能作为新增、修改或首次确认的依据，不符合条件返回 HTTP 409 和 `EXPERIENCE_SOURCE_INVALID`。系统不会根据资源恢复推断用户采纳了建议。

| 字段 | 约定 |
|---|---|
| `adoption` | 必填，`ADOPTED` 已采纳、`PARTIALLY_ADOPTED` 部分采纳、`NOT_ADOPTED` 未采纳 |
| `actualResult`、`conclusion` | 必填，分别为实际结果和经验结论，均为非空白文本，各最多 1000 个 UTF-16 代码单元 |
| `experienceId`、`version` | 新建时均省略或均为 null。修改时同时提交当前经验 ID 和正整数版本号 |

**新建草稿。** 版本从 1 开始。来源建议由后端根据任务关联，客户端不能传入 `adviceId`、`status` 或替换来源任务。

```text
curl --request PUT 'http://127.0.0.1:17860/api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"adoption":"ADOPTED","actualResult":"补给后按时返程。","conclusion":"北侧返程前先核实补给点。","experienceId":null,"version":null}'
```

```json
{
  "id": "3074281d-94d6-4568-a697-b450955e8c71",
  "agentId": "writer",
  "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "adoption": "ADOPTED",
  "actualResult": "补给后按时返程。",
  "conclusion": "北侧返程前先核实补给点。",
  "status": "DRAFT",
  "version": 1,
  "createdAt": 1798000320000,
  "updatedAt": 1798000320000,
  "confirmedAt": null
}
```

**修改草稿或纠正已确认经验。** 提交完整的新内容。保存后版本加 1，状态回到 `DRAFT`，`confirmedAt` 清空，原结论停止用于新请求。重新确认时必须使用新版本。

```text
curl --request PUT 'http://127.0.0.1:17860/api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"adoption":"PARTIALLY_ADOPTED","actualResult":"只补充了饮用水，按时返程。","conclusion":"人数和路线不变时，优先核对饮用水。","experienceId":"3074281d-94d6-4568-a697-b450955e8c71","version":1}'
```

```json
{
  "id": "3074281d-94d6-4568-a697-b450955e8c71",
  "agentId": "writer",
  "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "adoption": "PARTIALLY_ADOPTED",
  "actualResult": "只补充了饮用水，按时返程。",
  "conclusion": "人数和路线不变时，优先核对饮用水。",
  "status": "DRAFT",
  "version": 2,
  "createdAt": 1798000320000,
  "updatedAt": 1798000340000,
  "confirmedAt": null
}
```

### 确认经验

先让用户核对当前经验的采纳情况、实际结果和结论。确认请求只接受 `experienceId` 和正整数 `version`，不得附带新正文。下例确认尚未修改的第 1 版。若已执行上面的修改示例，请使用第 2 版。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience/confirm' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"experienceId":"3074281d-94d6-4568-a697-b450955e8c71","version":1}'
```

```json
{
  "id": "3074281d-94d6-4568-a697-b450955e8c71",
  "agentId": "writer",
  "sourceTaskId": "6ff59d3e-82a2-419a-b716-cb27eccbd848",
  "adviceId": "777c9688-ff32-4537-88a3-e66ce8a3e197",
  "adoption": "ADOPTED",
  "actualResult": "补给后按时返程。",
  "conclusion": "北侧返程前先核实补给点。",
  "status": "CONFIRMED",
  "version": 1,
  "createdAt": 1798000320000,
  "updatedAt": 1798000330000,
  "confirmedAt": 1798000330000
}
```

同一版本重复确认返回原记录，保留首次确认时间，不重复推送事件。重复新建、编辑或确认旧版本，以及删除重建后沿用旧 ID，均返回 HTTP 409 和 `EXPERIENCE_VERSION_CONFLICT`。请重新获取最新记录，由用户核对后再操作。

### 删除任务经验

无请求体，成功返回 HTTP 204。草稿和已确认经验都可以删除。仅删除该条经验，来源任务、监控建议和产物保持不变。删除后停止向后续请求追加该记录，原模型线程仍可能保留曾经使用的内容。

```text
curl --request DELETE 'http://127.0.0.1:17860/api/tasks/6ff59d3e-82a2-419a-b716-cb27eccbd848/experience' --header 'X-Agent-Id: writer'
```

每次变更提交成功后，`experience.changed` 仅通知 `agentId`、`taskId`、`experienceId`、`version` 和 `status`。删除事件的 `status` 为 `DELETED`，不能作为列表查询条件。变更后如需删除角色，应重新预览删除范围。

<a id="checkpoints"></a>
## 17. 结构化任务进度

使用 `X-Agent-Id` 声明任务所属角色。保存结构化进度不调用模型、不创建任务。原版 `PUT /api/tasks/{id}/progress` 仍保存进度摘要。两个接口彼此独立。

### 查询当前任务可用的进度

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/checkpoint' --header 'X-Agent-Id: writer'
```

### 保存或替换步骤

```text
curl --request PUT 'http://127.0.0.1:17860/api/tasks/57071e1c-c63e-4d7e-bca2-b2f36113bac5/checkpoint' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"completedSteps":["整理了标题方案"],"pendingDecisions":["是否保留副标题"],"nextStep":"等待确认后完善正文"}'
```

三项均必填。`completedSteps`、`pendingDecisions` 各最多 20 个非空白字符串，每项最多 500 个字符。`nextStep` 最多 2000 个字符。传两个空数组和空字符串表示明确清空，不再回退到更早的步骤。已停用角色或已归档会话的任务只读，修改返回 409。无角色头返回 400，角色不匹配返回 404。

两个接口返回相同结构。

```json
{
  "taskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5",
  "agentId": "writer",
  "goal": "给出两条标题。",
  "progress": "已生成备选标题",
  "completedSteps": ["整理了标题方案"],
  "pendingDecisions": ["是否保留副标题"],
  "nextStep": "等待确认后完善正文",
  "artifacts": [],
  "errorCode": null,
  "updatedAt": 1798000305000,
  "checkpointTaskId": "57071e1c-c63e-4d7e-bca2-b2f36113bac5"
}
```

- `goal`、`errorCode` 和 `artifacts` 只取所查任务，产物字段和实时完整性检查见[文本产物](#artifacts)。
- `progress` 取同角色同会话中截至该任务最近的非空摘要。`checkpointTaskId` 和 `updatedAt` 则来自截至本任务最近一次有结构化进度的任务，按任务创建时间和入队顺序确定先后。无进度时两者为 null、步骤列表为空、下一步为空字符串。
- 查询到 `RESUME_FAILED` 时可用这些字段预览新会话的续接范围。更新进度后应重新预览。

<a id="continuations"></a>
## 18. 任务续接

续接会在同一角色下新建会话和任务。适用于继续已完成的工作，或在旧线程失败、中断后使用已保存的进度。原会话、原任务及其审批保持原状。新任务使用当前角色的设定和已确认资料，只额外读取用户此次选中的材料。不会自动复制旧会话消息、模型回复或文件操作权限。

以下三个接口均要求 `X-Agent-Id` 与路径中的任务所属角色一致。跨角色查询或确认返回 404 和 `TASK_NOT_FOUND`。预览和确认要求角色启用。源任务的 `status` 须为 `COMPLETED`、`FAILED` 或 `INTERRUPTED`，且 `sourceType` 不能是 `MONITOR`，否则返回 409 和 `CONTINUATION_NOT_READY`。

### 预览续接材料

先查询[任务进度](#checkpoints)，由用户选择要带入的字段。预览只读本机数据，不创建会话或任务，不请求模型。下表为完整请求约定。

| 字段 | 约定 |
|---|---|
| `instruction` | 必填非空白字符串，说明新任务需要完成什么。与生成的 `content` 字符串合计最多 32000 个 UTF-16 代码单元 |
| `include` | 必填数组，选择 1～6 项，不重复。仅可选择已有的非空白文本、非空列表或已核验产物 |
| `artifactId` | 选择 `ARTIFACT` 时必填，使用源任务的产物 ID。未选择时省略 |
| `deliveryType` | 可选，默认 `TEXT`。也可选择 `TEXT_FILE` 或 `MARKDOWN_FILE` |
| `fileName` | 纯文本回复省略。文件任务必填，与[提交任务](#提交任务)的文件名和扩展名约束相同 |

| `include` 取值 | 生成的材料字段 | 内容来源 |
|---|---|---|
| `GOAL` | `goal` | 被续接任务的目标 |
| `PROGRESS` | `progress` | 该任务或之前同会话任务最近的非空进度摘要 |
| `COMPLETED_STEPS` | `completedSteps` | 已完成步骤数组 |
| `PENDING_DECISIONS` | `pendingDecisions` | 尚待决定的事项数组 |
| `NEXT_STEP` | `nextStep` | 已保存的下一步 |
| `ARTIFACT` | `artifact` | 源任务已批准且实际文件核验通过的正文。只传文字，不授予文件访问权 |

预览 `content` 是按选择顺序生成的 JSON 字符串，展示时可解析一次。`sizeBytes` 和 `sha256` 按该字符串的原始 UTF-8 字节计算。不要自行重新排版或把正文提交给确认接口。以下是三种独立场景。

**恢复失败后选择进度摘要和下一步，目标直接返回文本。** 示例选取的内容来自同会话已经保存的进度。若旧任务没有自己的结构化进度，请先查看进度接口的 `checkpointTaskId`，核对实际来源。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/3af64cbb-2046-47d9-a7b8-654ff1ee4415/continuation-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"instruction":"继续确认章节顺序。","include":["PROGRESS","NEXT_STEP"],"deliveryType":"TEXT"}'
```

```json
{
  "continuationId": "4f077020-f4a2-4cf7-92b8-e267c8a53cfa",
  "agentId": "writer",
  "sourceTaskId": "3af64cbb-2046-47d9-a7b8-654ff1ee4415",
  "sourceTaskStatus": "FAILED",
  "instruction": "继续确认章节顺序。",
  "include": [
    "PROGRESS",
    "NEXT_STEP"
  ],
  "artifactId": null,
  "content": "{\"progress\":\"第一章已定稿\",\"nextStep\":\"确认第二章顺序\"}",
  "sizeBytes": 68,
  "sha256": "7d0c489fdfed07fa73479e63b33ea901caa5f232625c300c819a640046a8ae88",
  "deliveryType": "TEXT",
  "fileName": null,
  "impact": "将在当前角色下新建会话和任务，仅带入所选材料，可能消耗模型用量。新任务仅返回文本。",
  "createdAt": 1798000500000,
  "expiresAt": 1798000800000
}
```

**选择已完成步骤和下一步，目标交付文本文件。** 源任务有产物时仍可只选进度。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/continuation-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"instruction":"整理一份制作清单。","include":["COMPLETED_STEPS","NEXT_STEP"],"deliveryType":"TEXT_FILE","fileName":"清单.txt"}'
```

```json
{
  "continuationId": "a59bee2a-f614-404b-82b7-6706d8875dc4",
  "agentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "sourceTaskStatus": "COMPLETED",
  "instruction": "整理一份制作清单。",
  "include": [
    "COMPLETED_STEPS",
    "NEXT_STEP"
  ],
  "artifactId": null,
  "content": "{\"completedSteps\":[\"确定标题\"],\"nextStep\":\"写封面设计要求\"}",
  "sizeBytes": 70,
  "sha256": "873523f3136f2b1d79306e8f47bb6dbc2b0697a214807cedddafbe52fba3bf5d",
  "deliveryType": "TEXT_FILE",
  "fileName": "清单.txt",
  "impact": "将在当前角色下新建会话和任务，仅带入所选材料，可能消耗模型用量。新任务保存文件前须独立审批。",
  "createdAt": 1798000500000,
  "expiresAt": 1798000800000
}
```

**选择所有材料，目标交付 Markdown 文件。** 以下使用[文本产物](#artifacts)中的定稿标题，并假设已保存示例中的进度。后续确认使用本次 `continuationId`。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/continuation-preview' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"instruction":"根据定稿标题写封面设计要求。","include":["GOAL","PROGRESS","COMPLETED_STEPS","PENDING_DECISIONS","NEXT_STEP","ARTIFACT"],"artifactId":"e99d1cbf-b84e-41d4-910b-5742f1124409","deliveryType":"MARKDOWN_FILE","fileName":"封面需求.md"}'
```

```json
{
  "continuationId": "8cb91694-589c-4e2e-b847-56c824ad6397",
  "agentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "sourceTaskStatus": "COMPLETED",
  "instruction": "根据定稿标题写封面设计要求。",
  "include": [
    "GOAL",
    "PROGRESS",
    "COMPLETED_STEPS",
    "PENDING_DECISIONS",
    "NEXT_STEP",
    "ARTIFACT"
  ],
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "content": "{\"goal\":\"只输出标题“雨停以后”。\",\"progress\":\"标题已定稿\",\"completedSteps\":[\"确定标题\"],\"pendingDecisions\":[\"封面配色\"],\"nextStep\":\"写封面设计要求\",\"artifact\":\"雨停以后\"}",
  "sizeBytes": 207,
  "sha256": "8876bdf6523f74adf34f975d6f6398931b4728882d343711bed1dd5e70df4c3d",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面需求.md",
  "impact": "将在当前角色下新建会话和任务，仅带入所选材料，可能消耗模型用量。新任务保存文件前须独立审批。",
  "createdAt": 1798000515000,
  "expiresAt": 1798000815000
}
```

每个源任务只保留最新一份待确认预览。预览有效期为 5 分钟，`expiresAt` 为绝对时间。核对源任务、`instruction`、所选材料、目标交付要求和 `impact` 后，再由用户决定是否继续。放弃无需发送请求。

### 确认并新建续接任务

路径仍使用源任务 ID。请求体只允许包含当前的 `continuationId`，追加指令、角色、文件名或正文等字段返回 400 和 `BAD_REQUEST`。确认时需要有效模型授权，创建后按角色队列调度，可能消耗套餐额度。

```text
curl --request POST 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/continuations' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"continuationId":"8cb91694-589c-4e2e-b847-56c824ad6397"}'
```

```json
{
  "id": "8cb91694-589c-4e2e-b847-56c824ad6397",
  "agentId": "writer",
  "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
  "targetConversationId": "52ebc280-ae39-4765-8217-48ade713e5a5",
  "targetTaskId": "1c25e9d1-e54e-478a-95b1-9231da0daec3",
  "targetTaskStatus": "QUEUED",
  "instruction": "根据定稿标题写封面设计要求。",
  "deliveryType": "MARKDOWN_FILE",
  "fileName": "封面需求.md",
  "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
  "sha256": "8876bdf6523f74adf34f975d6f6398931b4728882d343711bed1dd5e70df4c3d",
  "createdAt": 1798000515000,
  "confirmedAt": 1798000522000
}
```

- 确认响应的 `id` 与预览的 `continuationId` 相同。`targetConversationId`、`targetTaskId` 指向新会话、新任务。目标任务的 `sourceType=USER`，`sourceId` 为该续接 ID。后端只在这个任务上附加授权材料，同会话后续任务不再自动附加该快照。
- 源任务状态或进度快照改变，包括重新保存、回退使用的历史步骤变更、产物完整性变化，或预览被替换、过期、服务重启，未确认请求均返回 409 和 `CONTINUATION_PREVIEW_INVALID`。重新预览并让用户核对。预览时产物归属错误返回 404 和 `ARTIFACT_NOT_FOUND`，文件丢失、变更或不可用返回对应的 `ARTIFACT_*` 冲突。
- 发生超时后使用相同源任务、角色与标识重试。已经确认的记录即使重启后也能返回相同目标任务和最新状态，不会重复入队。再次预览并确认会创建另一个任务。
- `continuation.created` 在记录提交后发送，包含 `continuationId`、`agentId`、`sourceTaskId`、目标 `conversationId` 和目标 `taskId`。后续按普通任务事件刷新。若目标任务执行时快照校验失败，检查其 `errorCode=CONTINUATION_MATERIAL_INVALID`。

### 查询任务的续接记录

源任务和新任务都可查询各自直接关联的记录。按 `confirmedAt` 倒序，创建和确认时间分别为 `createdAt` 和 `confirmedAt`。可选 `page` 从 1 开始、默认 1，`pageSize` 取 1～100、默认 20。只返回已确认记录，不返回授权材料正文。

```text
curl --request GET 'http://127.0.0.1:17860/api/tasks/cc976198-5985-4d82-9ae1-b913c419c021/continuations?page=1&pageSize=20' --header 'X-Agent-Id: writer'
```

```json
{
  "items": [
    {
      "id": "8cb91694-589c-4e2e-b847-56c824ad6397",
      "agentId": "writer",
      "sourceTaskId": "cc976198-5985-4d82-9ae1-b913c419c021",
      "targetConversationId": "52ebc280-ae39-4765-8217-48ade713e5a5",
      "targetTaskId": "1c25e9d1-e54e-478a-95b1-9231da0daec3",
      "targetTaskStatus": "WAITING_APPROVAL",
      "instruction": "根据定稿标题写封面设计要求。",
      "deliveryType": "MARKDOWN_FILE",
      "fileName": "封面需求.md",
      "artifactId": "e99d1cbf-b84e-41d4-910b-5742f1124409",
      "sha256": "8876bdf6523f74adf34f975d6f6398931b4728882d343711bed1dd5e70df4c3d",
      "createdAt": 1798000515000,
      "confirmedAt": 1798000522000
    }
  ],
  "page": 1,
  "pageSize": 20,
  "total": 1
}
```

用 `sourceTaskId` 和 `targetTaskId` 判断续接方向。记录的 `artifactId` 指向源材料，`deliveryType` 和 `fileName` 反映目标任务当前的交付范围。目标处于 `WAITING_APPROVAL` 时，用 `targetTaskId` 查询其独立的 `approvalId`。新文件须另行批准，交付成功后从新任务查询产物。

<a id="projects"></a>
## 19. 本机项目与目录

项目属于本机平台，可以被多个角色选择。项目管理接口无需 `X-Agent-Id`。项目登记不会扫描并上传全部源代码。创建绑定项目的会话后，模型可按任务需要查看目录、按名称搜索和读取项目文本，读取的内容可能发给当前授权模型。选择项目前应确认有权向模型提供这些文件。目录和凭据过滤不能保证发现所有敏感内容。

### 添加项目

`name` 和 `rootPath` 必填且非空白，分别最多 120 和 2048。`rootPath` 使用运行后端的 Windows 电脑上已经存在且可读的本机绝对目录。登记不会创建目录。拒绝盘符根、网络路径、路径跳转和与平台数据目录重叠的路径。请确保项目目录和示例 ID 已替换。

```text
curl --request POST 'http://127.0.0.1:17860/api/projects' --header 'Content-Type: application/json' --data-raw '{"name":"示例工程","rootPath":"D:\\Work\\demo"}'
```

```json
{
  "id": "ae969390-93ba-454b-90b1-d4bbaeb9d7d5",
  "name": "示例工程",
  "rootPath": "D:\\Work\\demo",
  "available": true,
  "createdAt": 1798000001000,
  "updatedAt": 1798000001000,
  "lastUsedAt": null
}
```

`id` 用作[创建会话](#创建本地会话)时的 `projectId`。`available` 反映查询时目录是否仍能访问且与原登记目录一致。`lastUsedAt` 在尚未使用时为 null。创建项目会话和执行项目任务都会更新最后使用时间。

### 项目列表

无参数，返回上述项目对象数组，按最近使用、最近创建倒序排列，不含已移除的项目。不可用项目仍可查看或解除关联。

```text
curl --request GET 'http://127.0.0.1:17860/api/projects'
```

### 项目详情

返回单个项目对象。路径失效或目录被替换时，`available=false`，客户端应暂停目录操作。恢复使用前应重新检查项目或另行登记。

```text
curl --request GET 'http://127.0.0.1:17860/api/projects/ae969390-93ba-454b-90b1-d4bbaeb9d7d5'
```

### 修改项目名称

仅接受必填 `name`，规则同创建。返回更新后的项目对象。不能通过改名把已有会话指向另一个目录。

```text
curl --request PUT 'http://127.0.0.1:17860/api/projects/ae969390-93ba-454b-90b1-d4bbaeb9d7d5' --header 'Content-Type: application/json' --data-raw '{"name":"示例工程第二版"}'
```

### 浏览项目目录

`path` 是项目内相对目录，最多 1024。省略或传 `.` 浏览根目录，子目录用 `/` 分隔，中文和特殊字符须按 URL 查询参数编码。每次只列出指定目录的直接子项，最多扫描 5000 项、返回 200 项。`truncated=true` 表示结果不完整。`items[].path` 一律相对项目根，`directory` 表示是否为目录，目录的 `sizeBytes` 为 0。列表不含文件正文，展示文件名不代表允许读取其内容。

```text
curl --request GET 'http://127.0.0.1:17860/api/projects/ae969390-93ba-454b-90b1-d4bbaeb9d7d5/files?path=src'
```

```json
{"items":[{"path":"src/main","directory":true,"sizeBytes":0},{"path":"src/Example.java","directory":false,"sizeBytes":134}],"truncated":false}
```

后端只允许在登记目录内访问受支持的文件。拒绝越界路径、链接、联接点和受限路径，目录列表会过滤 `.git`、`.env`、密钥文件以及 `target`、`node_modules` 等条目。读取或变更单个文件限 128 KiB 以内的 UTF-8 文本。包含明显凭据的内容也可能被拒绝。项目资料只在当前项目关联的会话内按需读取，角色通用设定和长期记忆仍按角色共享。[角色经验](#experiences)另按项目隔离。

### 解除项目关联

无请求体，成功返回 HTTP 204。保留本机源文件与会话历史，旧会话不会自动切换到无项目模式。重新登记同一路径后使用新的 `projectId` 新建会话。项目内仍有排队、运行、中断中、待审批、保存中或待核对任务时返回 409 和 `ACTIVE_TASKS`。

```text
curl --request DELETE 'http://127.0.0.1:17860/api/projects/ae969390-93ba-454b-90b1-d4bbaeb9d7d5'
```

| HTTP 状态 | `code` | 客户端处理 |
|---|---|---|
| 400 | `INVALID_PROJECT_PATH` | 改用有效本机绝对目录 |
| 403 | `PROJECT_PATH_DENIED` | 停止访问被限制的路径或内容 |
| 404 | `PROJECT_NOT_FOUND` | 刷新项目列表，确认项目仍在登记中 |
| 409 | `PROJECT_EXISTS` | 选择已登记项目，避免重复添加 |
| 409 | `PROJECT_UNAVAILABLE`、`PROJECT_FILE_UNAVAILABLE` | 检查目录或文件是否被替换，以及当前用户权限 |

<a id="models"></a>
## 20. 模型与推理强度

获取目录和设置需要可用的套餐授权，不触发文本推理。模型目录由本机 Codex 提供。是否可用按账号和具体模型验证，不能只看目录是否列出、是否为默认模型，也不能根据另一个模型的验证结果推断。下列 `example-model`、`medium`、`high` 是示例值，导入前请按目录中的 `model`、`defaultReasoningEffort` 和 `supportedReasoningEfforts[].reasoningEffort` 替换。

### 获取模型目录

无参数，返回数组。`id` 为目录条目标识，验证、设置和提交任务使用 `model` 字段。`isDefault` 为 Codex 目录默认标志，平台默认设置另查 `/api/model-settings`。`inputModalities` 仅描述目录能力，当前任务接口仍接受文本输入。

```text
curl --request GET 'http://127.0.0.1:17860/api/models'
```

```json
[
  {
    "id": "example-entry",
    "model": "example-model",
    "displayName": "示例模型",
    "description": "演示模型目录的数据结构",
    "isDefault": true,
    "defaultReasoningEffort": "medium",
    "supportedReasoningEfforts": [
      {"reasoningEffort": "medium", "description": "常规任务"},
      {"reasoningEffort": "high", "description": "复杂分析"}
    ],
    "inputModalities": ["text"],
    "verified": false
  }
]
```

### 主动刷新目录

无请求体。返回结构与获取模型目录相同。刷新重读目录，不调用验证、不改变已入队任务选择，也不会用目录结果替代验证。

```text
curl --request POST 'http://127.0.0.1:17860/api/models/refresh'
```

<a id="verify-model"></a>
### 验证指定模型

`model` 必填，非空白，最多 128。`reasoningEffort` 可选，最多 32。验证会消耗套餐额度，使用独立临时会话，不写入角色历史。成功仅将该模型标为已验证，之后切换至同一模型支持的其他强度无需逐档重新验证。未通过验证时不得代替用户切换其他模型。账号失效、套餐权限不足或额度受限时按[授权状态](#查询当前状态)处理。

```text
curl --request POST 'http://127.0.0.1:17860/api/models/verify' --header 'Content-Type: application/json' --data-raw '{"model":"example-model","reasoningEffort":"high"}'
```

```json
{"status":"READY","loggedIn":true,"planAuthorized":true,"modelVerified":true,"model":"example-model","reasoningEffort":"high","verified":true}
```

<a id="model-settings"></a>
### 默认设置、继承和单次覆盖

三个设置接口均使用 GET 读取和 PUT 全量替换本层设置。PUT 的 `model`（最多 128）和 `reasoningEffort`（最多 32）都可选。省略字段与传 null 均表示清除该字段的本层覆盖。提交 `{}` 清空整层。只改强度并保留本层模型时，要把本层 `model` 一起提交。空字符串不能用来清除覆盖。

后端按平台、角色、会话、单次任务的顺序依次覆盖。平台未设置模型时先看启动项 `platform.model`，留空时取目录中 `isDefault=true` 的模型。切换为不同的模型会清除上一模型继承来的强度，未指定新强度时采用新模型默认值。同一模型可继承上层强度。显式指定不受支持的组合将被拒绝。

GET 和 PUT 的响应均包含本层原始值与 `effective`。前两项为 null 时仍可能存在有效的继承值。

```json
{
  "model": null,
  "reasoningEffort": "high",
  "effective": {
    "model": "example-model",
    "reasoningEffort": "high",
    "modelSource": "AGENT",
    "reasoningEffortSource": "CONVERSATION"
  }
}
```

`modelSource` 和 `reasoningEffortSource` 分别表示各自的来源，取值为 `PLATFORM`、`AGENT`、`CONVERSATION` 或 `TASK`。`TASK` 只出现在任务的最终配置中。强度来源还可取 `MODEL_DEFAULT`，表示使用选定模型自身的默认档位。

#### 平台设置

```text
curl --request GET 'http://127.0.0.1:17860/api/model-settings'
```

```text
curl --request PUT 'http://127.0.0.1:17860/api/model-settings' --header 'Content-Type: application/json' --data-raw '{"model":"example-model","reasoningEffort":"medium"}'
```

#### 角色设置

角色由路径指定。对尚未显式设置的会话，角色设置会影响下一条新任务。

```text
curl --request GET 'http://127.0.0.1:17860/api/agents/writer/model-settings'
```

```text
curl --request PUT 'http://127.0.0.1:17860/api/agents/writer/model-settings' --header 'Content-Type: application/json' --data-raw '{"model":"example-model","reasoningEffort":"high"}'
```

#### 会话设置

必须带会话所属角色头。已归档会话允许读取，需取消归档后才能修改。创建会话时也可直接提交这两个字段。

```text
curl --request GET 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/model-settings' --header 'X-Agent-Id: writer'
```

```text
curl --request PUT 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/model-settings' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"model":null,"reasoningEffort":"high"}'
```

单次覆盖使用[提交任务](#提交任务)中的同名字段。服务在入队时记录项目、模型、推理强度和来源。后续修改设置、排队等待或重启恢复不会改变已记录的值。升级前没有选择记录的暂停任务，在用户首次手动恢复时按当时配置确定。追加要求只补充正在执行的轮次，不支持中途换模型。交接、续接和策略分析新建无项目会话，使用执行角色的默认设置，不会自动获得源项目权限。

| HTTP 状态 | `code` | 客户端处理 |
|---|---|---|
| 400 | `MODEL_NOT_FOUND` | 刷新目录，使用可见模型的 `model` 值 |
| 400 | `UNSUPPORTED_REASONING_EFFORT` | 按当前模型支持列表重新选档 |
| 409 | `UNVERIFIED` | 验证目标模型后再提交任务 |
| 409 | `AUTH_CHANGED` | 重新获取授权状态、模型列表和设置 |
| 409 | `MODEL_MISMATCH` | 检查请求与返回的模型。若已入队，查任务 `errorCode` |
| 502 | `MODEL_CATALOG_EMPTY`、`MODEL_CATALOG_INVALID` | 检查本机 Codex 目录，保留用户输入并稍后刷新 |

<a id="project-approvals"></a>
## 21. 项目文件与命令审批

绑定项目的 `TEXT` 任务可以请求**一项**项目操作。模型可读取项目文本、提交操作建议。只有当本轮成功结束且生成了结构化提案，服务才生成一条 `PENDING` 审批。文本中的代码块或命令不会自行执行。未批准、被拒绝或中断的任务都不能据此改文件或运行命令。

### 申请与核对

以下是两个独立的[任务提交](#提交任务)示例。任务 `deliveryType` 保持 `TEXT`。客户端从 `approval.created` 或任务详情的 `approvalId` 查找审批，按**审批记录**的 `deliveryType` 区分 `PROJECT_FILE` 和 `PROJECT_COMMAND`。未收到审批 ID 时不要依据模型回复显示“已修改”或“已执行”。

**请求新增项目文件**

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"请申请在项目根目录新增 NOTES.md，内容为一行“用法说明”，保留末尾换行。","deliveryType":"TEXT","fileName":null,"model":"example-model","reasoningEffort":"medium"}'
```

**请求执行命令**

```text
curl --request POST 'http://127.0.0.1:17860/api/conversations/232ac137-12dd-4eb7-bf15-1203d5749352/tasks' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"input":"请申请执行 java --version，检查当前 Java 版本。","deliveryType":"TEXT","fileName":null,"model":"example-model","reasoningEffort":"medium"}'
```

**按本次审批 ID 获取详情**

```text
curl --request GET 'http://127.0.0.1:17860/api/approvals/efbc828b-090c-4ce8-ac74-61a627f77508' --header 'X-Agent-Id: writer'
```

[审批详情](#审批详情与操作记录)中的 `projectOperation` 保存审批快照。客户端应展示角色、任务、项目、`reason`（原因）、`impact`（影响）、`verification`（验证方式）和下表对应内容。`action` 与审批记录的 `deliveryType` 一致。顶层 `content` 和 `artifactId` 为 null，`sizeBytes` 和 `sha256` 对应后端保存的整个提案 JSON，不应作为项目文件的长度或摘要。审批快照可能包含源代码和本机路径，请勿发往公共日志。

| 操作 | 核对字段 | 执行范围 |
|---|---|---|
| `PROJECT_FILE` | `change.path`、`before`、`after`、`diff`、`sha256`，`command=null` | 对比完整原文与拟写入内容。`before` 和原文摘要 `sha256` 同为 null 表示只新增，已有空文件的 `before` 是空串。父目录须存在，不支持删除或移动 |
| `PROJECT_COMMAND` | `command.projectRoot`、`cwd`、`command` 参数数组、`executable`、`sha256`、`indexSha256`，`change=null` | 展示项目根、实际工作目录、完整程序路径及参数。程序和 Git 索引在执行前按摘要复核。无需索引的命令 `indexSha256=null` |

文件审批的 `fileName` 与 `relativePath` 都是项目内相对路径。以下为新增文件时 `projectOperation` 字段的示例值。

```json
{
  "projectId": "ae969390-93ba-454b-90b1-d4bbaeb9d7d5",
  "action": "PROJECT_FILE",
  "reason": "记录项目用法",
  "impact": "在项目根目录新增 NOTES.md",
  "verification": "回读并比对正文和末尾换行",
  "change": {
    "path": "NOTES.md",
    "before": null,
    "after": "用法说明\n",
    "diff": "@@ -0,0 +1,1 @@\n+用法说明\n",
    "sha256": null
  },
  "command": null
}
```

命令审批的 `fileName` 是展示用的命令文本，`relativePath=null`。只支持以下三组精确参数，不能追加选项、拼接其他命令或运行项目脚本。`cwd` 为实际程序所在目录，与所选项目根目录分别显示。

| `projectOperation.command.command` | 读取范围 |
|---|---|
| `["java","--version"]` | 后端使用的 Java 版本 |
| `["git","--version"]` | 本机系统安装的 Git 版本 |
| `["git","ls-files","--cached"]` | 从所选项目的 Git 索引快照列出允许展示的已跟踪路径。需要普通 `.git/index` 文件，最大 8 MiB。执行时使用隔离的 Git 元数据，不加载项目脚本 |

### 本次批准或拒绝

沿用同一组审批接口，请求体只传用户刚核对过的正整数 `version`。请按用户的明确决定选择其中一个请求，严禁自动提交。项目操作不允许通过 `PUT /api/approvals/{id}/scope` 改写。需更改范围时先拒绝原提案，再通过新任务发起新的审批。

```text
curl --request POST 'http://127.0.0.1:17860/api/approvals/efbc828b-090c-4ce8-ac74-61a627f77508/approve' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"version":1}'
```

```text
curl --request POST 'http://127.0.0.1:17860/api/approvals/efbc828b-090c-4ce8-ac74-61a627f77508/reject' --header 'X-Agent-Id: writer' --header 'Content-Type: application/json' --data-raw '{"version":1}'
```

批准、拒绝均返回当前审批详情。审批 `status=APPROVED` 只说明用户同意了本次操作，执行结果以 `taskStatus`、`errorCode` 和 `executionResult` 为准。重复批准同一版本只返回现状。请求超时或 SSE 中断时先查审批详情。项目文件和命令的执行记录分别使用审计动作 `PROJECT_FILE` 和 `PROJECT_COMMAND`。拒绝后审批为 `REJECTED`、任务为 `CANCELLED`，该版本不再允许执行。

命令有执行结果时返回 `executionResult`，其余情况为 null。执行时间上限 10 秒，最多保留约 16 KiB 输出，`truncated` 标记截断，非零退出码时隐藏原始错误输出。以下为 `executionResult` 示例值。

```json
{"exitCode":0,"timedOut":false,"output":"openjdk 21.0.11\n","durationMs":82,"truncated":false}
```

| `taskStatus` | 示例 `errorCode` | 客户端处理 |
|---|---|---|
| `COMPLETED` | null | 已核验文件或命令成功。项目操作不产生 `artifactId` |
| `FAILED` | `PROJECT_FILE_CHANGED`、`COMMAND_CHANGED` | 原审批范围已不适用，先查看最新文件或程序，再发起独立审批 |
| `FAILED` | `COMMAND_UNAVAILABLE`、`COMMAND_FAILED`、`PROJECT_FILE_UNAVAILABLE` | 检查本机环境、文件权限或命令结果，不能自动重试 |
| `PENDING_REVIEW` | `COMMAND_TIMEOUT`、`COMMAND_UNCERTAIN`、`WRITE_UNCERTAIN`、`OPERATION_UNCERTAIN`、`SERVICE_RESTART` | 先核查是否已执行和实际结果，再决定如何[人工核对](#人工核对待确认任务)。服务不会重放这次操作 |
