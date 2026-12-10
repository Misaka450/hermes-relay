# Hermes 1.0 第二波功能适配计划（Misaka fork）

> 前置：`PLAN.md` 的 P0/P1 兼容修复已完成至 v65（`source=gui`、`reasoning/service_tier`、
> generation-fenced 控制 RPC、`message.delta` 去重、`approval.cancelled`、session.mutate 模型切换）。
> 本计划处理剩余的 1.0 新能力：服务端队列、结构化错误、todo/usage/control 事件、
> free-tier/billing 恢复链路、`client.hello` 水位线重放、编辑重生成回归。
>
> 权威契约来源（服务器 `/usr/local/lib/hermes-agent/tui_gateway/contracts/`）：
> `canonical_sessions.py`（snapshot/queue/submit）、`canonical.py`（admission/mutate）、
> `canonical_hello.py`（hello）、`events.py`（全部事件 payload）、
> `config_free_tier_control.py`（free-tier/session.control）、
> `billing_delegation_pets.py`（billing.*）、`server_requests.py`（device/vault 请求）、
> `common.py`（Usage/PlanGauge）、`sessions.py`（TodoState）。
>
> 代码根：`app/src/main/kotlin/com/hermesandroid/relay/`，
> 下文行号以 v65（HEAD `17c1822f`）为准。

## 总原则

1. **能力探测，不靠版本号**：一切新线协议只在快照字段在场时启用——
   `pending[].controls`、`queue_held != null`、`gateway.ready.resumed_handshake`。
   老网关走现有本地路径，行为不变（回滚即关闸）。
2. **未知键即 4001**：1.0 authority 对 params 严格校验。新 RPC 的每个键必须先对契约，
   宁可少传不可多传。
3. **新回调必须进 `dispatchOn` 包裹名单**：`GatewayModels.kt` 的 `GatewayTurnCallbacks`
   注释明言——漏包裹的回调会跑在 OkHttp 读线程上。每个新增回调同步审计
   `GatewayChatClient.dispatchOn`。
4. **每阶段独立发版 + 真机验收**：v66 起逐阶段推进，每阶段附回归清单；下一阶段不动上一阶段已验证路径。

## 代码落点地图（v65）

| 位置 | 现状 |
|---|---|
| `network/upstream/GatewayEventMapper.kt:301` | `message.complete` 只读 `text/status/error/recoverable/usage` |
| `network/upstream/GatewayEventMapper.kt:714` | `parseGatewayUsage` 解析 usage |
| `network/upstream/models/SessionModels.kt:578` | `UsageInfo` 模型 |
| `network/upstream/GatewayModels.kt:697` | `GatewayTurnFailure(error, recoverable)`，无结构化错误 |
| `network/upstream/GatewayModels.kt:142` | `GatewayQueuedTurn(user)`——resume 快照的旧单条 queued 形状 |
| `network/upstream/GatewayChatClient.kt:813` | `prompt.submit`：每调生成新 `submission_id`，剥离 `truncate_*` 并打 WARN |
| `network/upstream/GatewayChatClient.kt:1649` | `steer()` = redirect/steer 带 generation |
| `network/upstream/GatewayChatClient.kt:3614` | `applySessionResultInfo` 只捕获 `execution_generation` |
| `network/upstream/GatewayChatClient.kt:4132` | `gateway.ready` 后 fire-and-forget 发 `client.capabilities{server_requests}` |
| `network/upstream/GatewayChatClient.kt:5305` | `interruptServerSide()` 无 `hold_queue` |
| `viewmodel/ChatViewModel.kt:965` | `QueuedMessage(id,text,contextKey,sessionId,transport,ownerRunId,attachments,interfaceContextPrompt)` 本地队列 |
| `viewmodel/ChatViewModel.kt:8922/9042/9104/9117/9133` | `enqueueMessage/resumeQueue/removeQueuedAt/takeQueuedForEdit/drainQueue` 本地链 |
| `ui/screens/ChatScreen.kt:4291` | 队列列表 UI（已完整：resume/clear/remove/edit 入口都在） |

---

## Phase A（v66）— 事件补齐 + 错误卡：零线协议变更，高频小胜

纯消费端：解析已有事件帧 + 渲染。不发任何新 RPC（除 A1 的 billing 动作外）。

### A1 `error_surface` + `billing` 结构化错误卡

契约 `events.py`：
- `MessageCompletePayload.error_surface: ErrorSurface{layer, code, retryable, provider?, model?, resets_at? (epoch s), billing_url?, org_id?, usage_limit?}`
- `usage_limit: UsageLimit{gauge_id, scope, limit_name, resets_at_ms?, message, suggestions: [{model, label, note: free|included, provider=nous}], credits?: {action}, current_model}`
  - `credits.action ∈ {use_credits, add_credits, add_credits_and_keep_going}`
- `MessageCompletePayload.billing: BillingBlock{provider, provider_label, model, billing_url?, is_nous, message, unverified?}`
- 同帧还有：`failure_reason, warning, renderable/rendered, partial, paused, persisted_turn{PersistedTurn{row_ids, complete, user_row_id?, final_assistant_row_id?, user_row_ids?, submission_id?}}`
- `error` 事件（turn 外失败）同样带 `error_surface`：`ErrorPayload{message, code?, error_surface?}`

实施：
1. `GatewayModels.kt`：新增 `GatewayErrorSurface`、`GatewayUsageLimit`、
   `GatewayUsageLimitSuggestion`、`GatewayBillingBlock`、`GatewayPersistedTurn`；
   `GatewayTurnFailure` 增 `errorSurface/billing/persistedTurn/partial/paused` 可选字段
   （默认 null，老构造不破）。
2. `GatewayEventMapper.kt` message.complete 分支（:301）与 `error` 分支解析上述字段；
   `persisted_turn.submission_id` 是服务端给乐观气泡对账的锚点，一并透出。
3. `ChatViewModel`：收敛 ~10 处 `onFailure` 构造点中的 gateway 分支到一个
   `handleGatewayTurnFailure(failure)`，置 `_turnErrorState: StateFlow<GatewayTurnFailure?>`。
4. `ChatScreen` 错误卡（替换现有纯文本错误气泡的失败态）：
   - `retryable=true` → 「重试」按钮（重发原用户文本；注意：`status=terminal` 且
     `persisted_turn.complete=true` 时禁止重试，防双发——这正是 `persisted_turn` 的用途）。
   - `usage_limit.suggestions[]` → 「改用 {label}」按钮 → 复用 v64 的
     `session.mutate{operation:model}` 切换本会话默认模型。
   - `credits.action=use_credits` → 「用额度继续」→ `billing.keep_going_on_credits{enabled:true}`
     （`ProfileParams`，见 `billing_delegation_pets.py:355`；发送前以真机抓包确认 profile 键名）。
   - `add_credits*` / `billing.billing_url` / `error_surface.billing_url` → 打开浏览器。
   - `resets_at/resets_at_ms` → 「{时间} 重置」格式化文案。
5. `paused=true`（interrupt 后将继续的回合）不渲染错误卡，只渲染「已暂停」状态行。

测试：`GatewayEventMapperTest` 加 usage_limit/credits/billing/persisted_turn 四组帧夹具；
`ChatViewModel` 层测 retryable 与 persisted complete 的互斥。

### A2 `todo.updated` + Snapshot `todo_state`

契约：`TodoUpdatedPayload{todos: list[dict], revision: int}`（`events.py:513`）；
`TodoState{todos, revision}`（`sessions.py:50`）；快照 `CanonicalSnapshot.todo_state`
（todo 工具的最新结果快照，null 无）。
todo 字典是 `JsonValue` 开放形状（`_normalize_todo_state` 归一化），客户端按
`content/status` 等常见键宽容解析，未知键忽略。

实施：
1. `GatewayModels`：`GatewayTodoState(todos: List<GatewayTodo>, revision: Int)`，
   `GatewayTodo(id?, text/content, status)` 宽容模型。
2. mapper 新增 `todo.updated` 分支 → 新回调 `onTodoUpdated(state)`（默认 no-op，进 dispatchOn 名单）。
3. `GatewayChatClient.applySessionResultInfo`（:3614）解析 `todo_state` 同路径播种。
4. `ChatViewModel._todoState: StateFlow<GatewayTodoState?>`，**revision 单调护栏**：
   `revision < 当前` 的迟到帧丢弃（重连重放场景）。
5. UI：输入框上方一张可折叠清单卡（header 显示 `x/y 完成`），空清单不渲染。
6. 附带：`tool.complete` 契约里也合并了 `todos/revision`（`events.py` ToolCompletePayload），
   同一护栏下顺手合并，天上掉的免费一致性。

测试：mapper 帧解析、revision 护栏、快照播种。

### A3 `session.usage` 实时用量

契约 `SessionUsagePayload`（`events.py:340`）：新读者用 `usage: Usage` 一个对象即可，
顶层散字段（`input_tokens` 等）是 deprecated 的兼容层，只读 `usage`；
字段全集见 `common.py:28 Usage`（含 `cost_usd/cost_status/plan_gauge{used_bp,resets_at_ms}/cache_warm_until` 等）。

实施：
1. mapper 新增 `session.usage` 分支，复用现有 `parseGatewayUsage`（:714）解析同一 `usage` 对象；
   `SessionModels.UsageInfo`（:578）补 `costUsd/costStatus/planGauge/cacheWarmUntil` 可选字段。
2. `GatewayTurnCallbacks.onSessionUsage(UsageInfo?)` 默认 no-op，进 dispatchOn。
3. `ChatViewModel` 汇入现有 usage 状态（与 `message.complete` 的权威终值同一通道，
   终值覆盖中途值即可）；StatsForNerds 与用量条自动变实时。
4. 注意频率：服务端每 API 调用后/回合结束各发一帧，量级可接受，不在客户端额外节流。

### A4 `notice` 一行通知

契约 `NoticePayload{message}`（`events.py:138`，模型切换后的能力刷新提示）。
实施：mapper `notice` 分支 → 复用现有一行 transient notice 通道（Snackbar/状态行），
不落气泡、不持久化。与已实现的 `notification.show/clear`（`onNoticeShow/onNoticeClear`）分工：
那是带 key 的粘性通知，这是无 key 的单行字。

### A5 `background.complete` / `btw.complete`

契约 `SideAgentCompletePayload{task_id, text, question?}`（`events.py:646`）：
`/background` 派活与 `/btw` 侧问的完成帧。
实施：
1. mapper 两分支 → `onSideAgentComplete(kind, taskId, text, question)`（进 dispatchOn）。
2. `ChatViewModel`：当前会话 → 渲染一张结果卡（可展开全文）；非当前会话 →
   走现有后台完成通知通道（`GatewayBackgroundTurnCompletion` 同路）。
3. `preview.restart.complete` 同形状但属桌面预览管线，继续忽略。

### A6 变更信号补齐

现状：`sessions.changed` 已在 `GatewayChatClient:4155` 接 `sessionDirectoryInvalidationListener`。
契约 `events.py:903`：`cron.changed / projects.changed / platforms.changed / pairing.changed /
skills.changed / bot_relay.outbox.pending`，payload 为 `ChangeSignalPayload{}`，
`projects/sessions` 带 `{profiles[], profile_seqs{}}` 的增量形状，空 `{}` = 旧网关全量刷新。
实施：五信号各加一个失效回调（cron 列表 / 项目 / 平台状态 / 配对 / 技能目录），
`profile_seqs` 增量校验后 300ms 去抖再失效；不认识的 profile 忽略。
收益：少轮询、列表实时、省电。`groups.changed` 桌面群聊管线，忽略。

### Phase A 验收（真机）
额度撞墙见卡片且按钮可达 → 桌面端建 todo 手机可见且随 revision 更新 →
长回合 Stats 用量实时跳动 → 桌面 `/background` 完成手机弹卡 → 桌面改 cron 手机列表自动刷新。

---

## Phase B（v67）— 服务端队列：唯一的结构性短板

### 现状差距
本地队列（`ChatViewModel`）的问题：进程被杀/断线靠 checkpoint 勉强续命且带附件的项直接丢弃；
桌面端与手机端看不到彼此的排队；点停止后本地链靠 `pausedQueueDestinations` 模拟，
与服务端真实状态脱节。1.0 服务端已有完整 admission 队列，桌面端在用同一套。

### 契约（`canonical_sessions.py` / `canonical.py`）
- 提交：`prompt.submit{queued:true}` → `CanonicalSubmitResult` =
  `AdmissionStatus{admission_id, ref{profile_id, session_id}, sequence, status: queued|started|unknown|terminal, outcome?, authority_epoch, execution_generation?}`
  或 `{voice_stopped:true}`。
- 快照：`CanonicalSnapshot.pending: list[CanonicalPendingAdmission]`，条目 =
  `AdmissionStatus + {input_id, text, controls?: [steer|replace], steering?: bool, client?: CanonicalClientLabel, automation?: bool, display_kind?: hidden}`
  + 顶层 `queue_held?: bool`（null = owner 不支持 hold，**禁止发送 `hold_queue`**）。
- 插话队首项：`prompt.steer_queued{session_id, admission_id}` → AdmissionStatus；
  期间该行 `steering=true` 仍在 pending 快照里（status 读 `started`），回合吃下文本后
  以 `steered` 终结，没吃下则退回原排位。拒因：`admission_started / session_idle / steer_unavailable / unsupported_control / not_found`。
- 编辑队内项：`prompt.replace_queued{session_id, admission_id, submission_id(新), text, attachments?, display_kind?, title_preview?}`
  —— 以**新 admission 入队尾**（不是原地编辑，UI 必须把该行移到队尾并提示）；原 admission 同一写内取消。
  拒因：`admission_started / admission_conflict / queue_full / unsupported_control / not_found`。
- 删除：`prompt.cancel{session_id, admission_id}` —— 排队中退队，**已 started 的同调用即中断**。
- 停止保持：`session.interrupt{execution_generation, hold_queue:true}`（仅 `queue_held` 在场时）；
  恢复：`prompt.resume_queue{session_id}` → `CanonicalSessionHandle`（无所持时 no-op）。
- 对账：`prompt.receipt{session_id, admission_id, include_result?}` → AdmissionStatus（+终结的 result/usage）；
  `prompt.resolve_unknown{session_id, admission_id, execution_generation}` —— owner 重启丢掉的
  回合点确认后 FIFO 才继续走，**永不重排队**。

### 实施（闸门：pending 条目 `controls` 非空或 `queue_held != null` 才切服务端路径）
1. **模型层**：`GatewayPendingAdmission`（mirror 上述全部字段）；
   `GatewayQueuedTurn` 扩展为携带整个 pending 列表（旧 `user` 单条形状保留兼容解析）；
   `GatewaySessionRecovery` 增 `pending/queueHeld/todoState` 字段。
2. **提交改造**：`sendTurn` 增 `submissionId: String` 入参（调用方生成并在重试时复用同一值，
   取代 :824 的每调随机）；忙时且闸门开 → `queued:true` + 解析 AdmissionStatus 回执，
   把 `admissionId` 绑回 `QueuedMessage`（新增 `admissionId/submissionId/sequence/status/controls/steering` 字段，
   `id` 保留本地 UUID 只做 UI key）。乐观气泡靠 A1 的 `persisted_turn.submission_id/user_row_ids` 对账销号。
   **B1 仅文本项入服务端队列**；带附件项（现有上传走 `image.attach_bytes` 等会话级暂存 +
   文本前缀引用）继续走本地队列——服务端 `attachments[]{path,mime}` 的路径模型与手机暂存模型不同，
   混用会串回合，已知限制写进发版说明。
3. **队列操作映射**（`ChatViewModel` 四函数改为闸门分发，`ChatScreen` UI 不动）：
   - `removeQueuedAt` → `prompt.cancel`；`admission_started` 拒因 → notice「已开始执行」并刷新快照。
   - `takeQueuedForEdit` → `prompt.replace_queued`（entry.controls 含 `replace` 时）：
     回执的新 admission 追加队尾，UI 列表重排并提示「已移到队尾」；无 `replace` 时维持现行为
     （取出填输入框，发送时普通提交）。
   - 忙时插话当前走 `session.steer/redirect`（改当前回合）**不变**；新增「对队首项插话」入口
     → `prompt.steer_queued`（controls 含 `steer` 时显示），文案与前者区分。
   - `clearQueue` → 逐项 `prompt.cancel`（仅 queued 中的；started 项跳过并提示）。
   - `resumeQueue` → `prompt.resume_queue`；成功后以回执 Handle 刷 revision/generation。
4. **停止保持**：`interruptServerSide`（:5305）闸门开时带 `hold_queue:true`；
   `_queuePaused` 的权威来源切到快照 `queue_held`（本地 `pausedQueueDestinations` 仅作闸门关闭时的回退）。
5. **`drainQueue` 闸门开时变 no-op**（服务端 FIFO 自行推进）；下一回合事件经
   现有 `queuedTurnProvider` 路径进来，但要改成消费 `pending[0]` 而不是旧单条 `queued.user`。
6. **恢复对账**：`session.resume` 返回 pending 后，本地队列项按 `input_id/submissionId` 与服务端行合并；
   本地孤儿项（服务端无此 admission）→ `prompt.receipt` 查一次，查不到则丢弃并 notice（不重发，宁丢勿双发）。
7. **checkpoint**：`ChatQueuedMessageCheckpoint` 增 `admissionId/submissionId` 两段，
   老 checkpoint 缺字段时按本地路径恢复（兼容 v65 存档）。

### Phase B 测试与验收
- 单测：`prompt.submit` 带稳定 `submission_id` 且重试复用、`replace_queued/cancel/resume_queue` 参数形状、
  interrupt 在 `queue_held=null` 时**不带** `hold_queue`、pending 快照解析（controls/steering/client 标签）、
  `ChatViewModel` 假网关队列操作。
- 真机：忙时排 2 条 → 桌面端可见同一 pending → 强杀 APP 重开，resume 恢复队序与文本 →
  点停止见「队列已暂停」横幅 → 继续后按序执行 → 编辑队内消息确认移至队尾 →
  删除排队项确认不再执行 → 老网关（或闸门关）本地队列回归一遍。

---

## Phase C（v68 上）— `session.control`：goal/loop/heartbeat

契约 `config_free_tier_control.py:792/811/862`：
- 事件 `session.control.update{control: SessionControlSnapshot}`；
- `session.control.read{session_id}` → `{control}`；
- `session.control{session_id, action, args?{text?, index?}}` → `{control, dispatch}`，
  action 全集：`goal.pause/resume/clear/unwait`、`loop.pause/resume/stop`、
  `subgoal.add/remove/clear`、`heartbeat.pause/resume/clear`（未知 action 回 4004）。
- `SessionControlSnapshot{goal?, loop?, heartbeat?, revision: str(hash), updated_at}`；
  `GoalSnapshot{title, status, turns_used, max_turns, contract{outcome,verification,constraints,boundaries,stop_when}, subgoals[], gates[], paused_reason?, last_verdict?, wait_barrier?}`；
  `LoopSnapshot{prompt, status, mode, interval_seconds, current_delay, times, until, max_ticks, ticks_fired, next_due_at, awaiting_response, deferred_by_goal, ...}`；
  `HeartbeatSnapshot{prompt, status, interval_seconds, fire_count, ...}`。

实施：mapper `session.control.update` → `onSessionControl`；
`applySessionResultInfo` 不带 control 时 resume 后发一次 `session.control.read` 播种；
`ChatViewModel._sessionControl`（revision 变化才更新，hash 比对）；UI 只在任一非空时
渲染状态卡（goal 进度条 + 暂停/恢复/清除按钮；loop 显示下次触发 + 暂停/停止；
heartbeat 只显示+暂停/恢复/清除）；动作发 `session.control` 后以回执快照为准刷新。
subgoal 编辑入口留卡片内「+ / 删除」小交互（`args.text/index`）。

---

## Phase D（v68 下）— free-tier 挑战 + billing 恢复链路

契约 `config_free_tier_control.py:182-264`、`events.py:632`：
- 事件 `free_tier.challenge{fresh: FreeTierChallengePayload{type:browser, url, required, expires_in, message, attempt}}`；
  `free_tier.status` 结果里也带同一 `challenge`（迟到连接补报）。
- **`required=false` 是服务端计量探测不是拦截：绝不打扰用户**（契约明言 run hidden, never reveal）。
- `required=true`：底部弹窗打开 `url`（Custom Tab）→ 返回后报
  `free_tier.challenge_result{url, attempt, outcome: done|failed|closed|timeout|refused|error|unsupported}`
  → 轮询 `free_tier.status` 直到 challenge 清空或 `expires_in` 到期（mint 权威，本地 outcome 只是上报）。
- `billing.step_up{session_id?}` → 事件 `billing.step_up.verification{verification_url, user_code}`：
  弹窗展示验证码 + 打开 URL，`granted=false` 即降权失败，明确提示文案。
- 读侧：`billing.state`（余额/portal_url/keep_going_on_credits 状态）供 A1 卡片打开前刷新一次。

实施：`GatewayChatClient` 层挑战状态机（attempt 绑定，过期自动作废）；
UI 一张通用「需要你完成验证」Sheet（挑战与 step-up 共用）；free_tier 非 Relay 主力用户群，
排在 C 之后但赶在付费墙类工单积压前。

---

## Phase E（v69）— `client.hello` + per-session seq 水位线

### 现状
`gateway.ready`（:4132）只发 fire-and-forget `client.capabilities{server_requests:true}`，
不持有任何 per-session 水位线；断线恢复走 resume 快照 + 既有 `session.events.since` 路径（:4105 一带）。

### 契约 `canonical_hello.py`
- 仅当 `gateway.ready{session_authority:true, resumed_handshake:true, skin_etag}` 广告了
  resumed_handshake 时，首帧应发 `client.hello`（且只能在该连接上）。
- `ClientHelloParams{capabilities?, replay_epoch?, watermarks: {session_id: lastSeq} (≤256), session_epochs: {session_id: epoch}, session_profiles: {session_id: profile}}`
- 结果 `SessionResumedResult{capabilities_result, skin_etag, per_session_replay: [CanonicalEventsResult + {session_id, error?}], open_requests: [...]}`
  —— 每会话窗口即 `session.events.since` 的原样答案（`truncated/snapshot_required` 语义不变），
  单会话失败以 `error` 字段局部返回（not_found 丢游标；permission_denied/profile_mismatch/invalid_params 留游标下次再问），
  永不整调用失败。无 authority 的后端回 `-32601`，**同 socket 走旧路，禁止重拨**（契约明文）。
- 坑：旧 endpoint 拒绝 `session.events.since` 路径上的其他键——`replay_epoch` 只在持有 epoch 时带。

### 实施
1. **水位线存储**：`(profile, session_id) → (lastSeq, replayEpoch)` 有界表（256，LRU 淘汰），
   DataStore 持久化。更新点：每帧投递给 mapper 的 `seq`、`CanonicalSnapshot.last_sequence`、
   `CanonicalReplayEvent.seq`。
2. **握手改造**：ready 且 `resumed_handshake` → 发 `client.hello`（带 capabilities，两项对齐现行
   `client.capabilities` 内容）并 **await 回执**；`-32601/4001` → 立刻回退现行
   capabilities + 逐会话 `session.events.since`（同 socket）。
3. **重放应用**：`per_session_replay` 窗口走现有 events.since 的同一套分发（mapper 路由 + open_requests 去重重投）；
   `truncated||snapshot_required` → 触发该会话 resume 对账；窗口内事件推进水位线。
4. **互斥**：hello 已覆盖的会话本轮不再单独发 events.since；无水位线的会话不进 watermarks（服务端语义：没水位线即不补）。
5. 副带：`skin_etag` 只存不用（桌面渲染面）；`session_profiles` 对多 profile 连接必带，
   否则条目被路由到连接 launch profile 造成 profile_mismatch 误报。

### Phase E 测试与验收
假 ready+hello 回执的窗口重放顺序/局部错误分级、-32601 同 socket 回退、水位线跨 Client 重建恢复、
真机：断网 2 分钟期间桌面端推进新回合 → 重连手机端补齐增量不重发整历史、不串 profile。

---

## Phase F（v70，立项前先 spike）— 编辑重生成（truncate 回归修复）

现状：`prompt.submit` 参数里 `truncate_*` 已剥离（:813），编辑发送降级普通发送是明确回归。
1.0 路径候选：`session.mutate{session_id, request_id, expected_revision, operation, payload, expected_generation?}`
（`canonical.py:86`，rewind/model/reasoning 等需 `expected_generation`；结果 `{session_id, operation, revision?}`），
外加文件回滚族 `rollback.list/restore/diff`（`tools_commands.py:374`）。
复用资产：`GatewayChatClient:3012 SessionCasFence(revision, executionGeneration)`
（v64 模型切换已在用）、4028/4029 确认码分类（:5568）。
**前置 spike（不猜 payload）**：真机抓一轮桌面端编辑重生成，确认 operation 名与 payload 字段
（疑似 `rewind{target_message}`）、revision 冲突（4xxx）时的重试策略、以及与 `rollback.*` 的分工；
确认后再定 UI 确认流（破坏性操作必须二次确认，文案点明影响的回合数）。
验收：编辑历史消息 → 会话树在该点截断 → 新回合从编辑点续跑 → 桌面端可见同一截断点。

## Phase G（v70，可与 F 并行）— 每回合模型覆盖

`prompt.submit` 的 `CanonicalModelOverride{model, provider?, reasoning?}`
（`/model B --once --reasoning X` 同源）。实施：composer 长按发送键菜单加
「本条用其他模型…」→ 复用现有模型清单选择 UI → 本条 submit 带 `model_override`，不落任何持久化；
默认模型偏好不变。纯增量线协议键（authority 已在契约内），风险低。

---

## 明确不做 / 维持现状

| 项 | 理由 |
|---|---|
| `device.*`（authorize/exec/cancel/release） | 只发给声明了 `client.capabilities{device}` 的桌面连接，执行体是用户电脑上的 Electron，手机既不是执行方也不该是审批方；Relay 不声明 device，继续回 `-32601`。要做远程审批须先有「桌面端推送审批到手机」的新架构决策，单独立项评审 |
| `vault.unlock_prompt / vault.code / vault.save_login` 及 `vault.*` 管理 RPC | 桌面密码管理器管线。手机侧若未来要接，须生物识别门（`unlock_prompt`）+ Threat Model 评审后另立项；本期不接，维持拒绝 |
| `preview.* / window.read / pane.reveal / theme.* / display.* / pet.* / skin.changed / tip.show / tour / onboarding/setup.*` | 桌面渲染面；回 `-32601` 弹「请在桌面端操作」是现有正解（可顺手把文案对齐） |
| `session.worktrees / session.export / session.prune / session.stats / inbox.* / groups.*` | 桌面管理面，手机价值低；stats 以 A3 的 `session.usage` 流式替代 |
| `preview.restart.*` | 同 A5 的桌面预览管线 |

## 发版与验收节奏

| 版本 | 内容 | 验收门 |
|---|---|---|
| v66 | Phase A（A1–A6） | 单测全绿 + 真机五场景（见 A 验收）；老网关回归 |
| v67 | Phase B 服务端队列 | 强杀恢复/停止保持/编辑队尾/桌面互通四场景 |
| v68 | Phase C+D（control 与 free-tier/billing 链路） | goal 暂停联动、挑战弹窗走通 |
| v69 | Phase E（hello 水位线） | 断线增量补齐、多 profile 不串话、旧后端回退 |
| v70 | Phase F+G（spike 后定案） | 编辑截断点桌面互通；每回合换模型不改偏好 |

每版照常：`assembleSideloadRelease` CI 产物 + 同版本号递增规则
（`appVersionCode`、`appVersionName 1.19.x-hermes1`）。闸门字段缺失一律回退旧路径，
保证任意一版出问题可直接关闸回滚而不丢现有可用性。

## 风险登记

1. **新回调漏 dispatchOn 包裹**（线程模型暗坑）——每个新回调随码审计，单测里加主线程断言。
2. **服务端队列与 checkpoint 双写不一致**——以服务端 snapshot 为唯一权威，本地仅作乐观层（B §6 对账）。
3. **带附件项双轨**（B1 限制）——UI 对含附件排队项明确标识「此条在本机排队」，避免用户困惑。
4. **hello 水位线写放大**——事件帧级落盘太频；进程内内存表为权威、节流批量落盘（秒级合并），杀进程至多丢秒级水位（重放幂等可接受）。
5. **billing 写操作**（keep_going/charge）属花钱动作——A1 只在用户显式点击后发，charge 本身本期不做 UI，只做跳转。
