# Hermes 1.0 × Relay 兼容升级计划（Misaka fork）

> 背景：服务器 Hermes 已切到 1.0（Webapp session authority 路由），手机 Relay 无法发消息。
> 已隔离复现：Android 登录成功、WebSocket 成功，但 `session.create` 被新校验以
> `4001 invalid_params` 拒绝，根本未到模型。权威契约：服务器
> `tui_gateway/contracts/canonical_sessions.py` / `canonical.py` /
> `canonical_hello.py` / `events.py` / `server_requests.py`。

## 1.0 客户端可见变更（摘要）
- `session.create`：`source ∈ {cli,tui,gui,acp,tool,oneshot}`（`webui` 被拒）；`cols` 未知键；
  `reasoning_effort`→`reasoning`，`fast:bool`→`service_tier:"priority"|"normal"`。
- `session.resume`：允许 `cols/source:str/defer_history/omit_messages`；`lazy`、
  `close_on_disconnect` 未知键被拒。
- `prompt.submit`：`CanonicalSubmitParams` 无任何 `truncate_*` 键；须带非空
  `submission_id`（或 `input_id`）去重。
- 控制类 RPC 均 generation-fenced：`session.interrupt`/`session.steer`/
  `session.redirect` 需 `execution_generation:int`；`approval.respond` 需
  `session_id+execution_generation+prompt_id+choice`；`clarify.respond` 需
  `session_id+execution_generation+prompt_id+answer`。值来自 Snapshot 顶层 /
  `CanonicalPendingPrompt{kind,prompt_id,execution_generation}`。
- 事件增量：`message.delta{turn_id,segment,offset,text(str|null)}`，null=段边界，
  重发帧按 `(turn_id,segment,offset)` 去重；`message.start/message.interim` 同
  `turn_id` 重发不得误判新回合；新增 `approval.cancelled{request_ids,reason}`。
- 握手：`gateway.ready{session_authority,resumed_handshake,skin_etag}`；authority
  模式首帧宜发 `client.hello`（fold 了 `client.capabilities`+会话重放）。
- `terminal.read` 在 1.0 是 server→client 请求（`ValueResult{value}`），
  `terminal.read.respond` RPC 不存在；`sudo/secret.respond` 同理走 server-request 应答帧。

## 范围分档
### P0 必修（不修不能发消息）
1. `sessionSource: webui → gui`（创建校验字面量）。
2. 三处 `session.create`：删 `cols`；`reasoning_effort→reasoning`；`fast→service_tier`。
3. 子会话 resume 删 `lazy/close_on_disconnect`。
4. `prompt.submit`：加 `submission_id=UUID.randomUUID()`（每发一次新 UUID，
   重试沿用同一值防双发由调用层保证）；**剥离全部 `truncate_*` 键**并打 WARN 日志
   （1.0 authority 无 truncate 语义，编辑重生成在本路由降级为普通发送，
   已知回归，MANUAL 验收时标注）。
5. 捕获 `execution_generation`：`applySessionResultInfo` 读 Snapshot 顶层与
   `prompts[]` 条目，存 `@Volatile var executionGeneration: Int?`；
   `GatewayAsk` 增 `promptId/executionGeneration`（默认 null，不破坏旧构造）。
6. 控制 RPC 带 generation（已知时）：`session.interrupt`、`session.steer/redirect`
   （保留旧网关 fallback：无 generation 时不带，旧服保持兼容；官方注释明言
   `CanonicalControlParams` 在 standalone 宽放行、authority 严校验）。

### P1 顺带升级（1.0 特性）
7. `message.delta` 去重 `(turn_id,segment,offset)` + null 边界 no-op；
   `message.start` 同 `turn_id` no-op。
8. `approval.cancelled`：按 `request_ids` 退休挂起审批（静默 deny，非用户拒绝）。
9. `gateway.ready` 带 `resumed_handshake=true` 时：Relay 不持有 per-session
   seq 水位线，发空水位线 `client.hello` 只会重放 open_requests（快照已恢复），
   故只发 `client.capabilities{server_requests:true}`（两类后端均合法）；
   `client.hello` 深集成留待后续（见“本期不做”）。
10. `terminal.read`：保持现状——服务端请求通道下被 -32601 优雅拒绝
    （空答复，agent 不阻塞），事件通道 `terminal.read.request` 已空答复；
    现有测试明确断言此行为，不改。

### 本期不做（需真机/产品决策）
- `prompt.steer_queued/replace_queued/resume_queue` 新队列控制（现有 UI 无入口）。
- `client.hello` 的会话重放恢复（`resumed_handshake` 深度集成）。
- `session.events.since` 增量重放游标（现有 replay 路径已够用）。

## 身份与构建
- 命名空间不动（`com.hermesandroid.relay`，130+ 文件）；`applicationId`
  `com.axiomlabs.hermesrelay → com.hermes980823.relay`（与原版并装、不覆盖），
  sideload 后缀保留 → 实际 `com.hermes980823.relay.sideload`。
- `appVersionCode 60 → 61`，`appVersionName 1.19.0 → 1.19.1-hermes1`。
- 自有 keystore：服务器 `/root/.hermes-relay-fork/hermes-release.keystore`
  （Actions 以 secret 注入 `HERMES_KEYSTORE_*`；release 构建缺 keystore 会回退
  debug 签名——CI 中用 secret 保证正式签名一致，更新包不报签名冲突）。
- 构建：GitHub Actions 公开 fork 标准 runner（公共仓库免费）；只跑
  `assembleSideloadRelease`（或 sideloadDebug 兜底），`concurrency` 取消重复运行，
  产物 APK 供真机侧载。侧载需用户在系统设置允许一次“安装未知应用”。

## 测试与验收
- 同步 `GatewayChatClientTest`：`webui→gui`、`reasoning_effort/fast→reasoning/service_tier`、
  resume 无 `lazy/close_on_disconnect`、create 无 `cols`、submit 含 `submission_id` 且无 truncate 键。
- 新增单测：delta 去重、approval.cancelled 退休、generation 捕获与回填。
- 验收清单（真机）：登录原地址 → 新建会话发一条（无 4001）→ 续聊再发一条 →
  流式回复正常 → 历史落库可见 → 审批卡可答（若触发）→ 断线重连续聊。
