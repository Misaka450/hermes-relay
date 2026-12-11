# Hermes 1.0 真机验证清单 (v66–v72)

手动在真机上逐项验证，重点看「预期」栏。环境假设：手机上装的是最新 fork
构建（`appVersionCode ≥ 72`），后端连的是 Hermes 1.0 gateway（vanilla 路径，
无 relay 插件时也能走），桌面端（TUI/dashboard）可以同时操作。

记录格式：在每项下填 `☐/☑` + 实际现象；失败的项记下是「没出现」、
「出现了但行为不对」还是「崩溃/卡死」，并附 logcat 里 `GW ←` 相关行。

## v64–v65 基线（先确认没有回退）

| # | 操作 | 预期 |
|---|------|------|
| 0.1 | 切模型（会话内模型选择器选另一个模型） | 切换成功，新回合用新模型；Hermes 1.0 权威连接走 revision-fenced `session.mutate`，不报错、不掉线 |
| 0.2 | 侧边栏重命名 / 置顶 / 归档 / 删除会话 | 全部被服务端接受（v65 修复了 `expected_revision`/`expected_generation` 身份缺失导致的拒绝）；失败时定位文案明确，不静默 |
| 0.3 | 打开一个历史会话，断网后恢复 | 历史加载失败可恢复：重开会话重试（`retryHistoryLoad`），不再把最后一条消息当新消息重发 |
| 0.4 | 长思考回合滚动列表 | thinking 块滚出屏幕回收后状态不丢（v64） |

## v66 Phase A — 结构化回合错误 / todo / 实时用量 / notice / 变更信号

| # | 操作 | 预期 |
|---|------|------|
| 1.1 | 把额度用满（或在桌面端触发 usage_limit），发一轮 | 结构化错误卡（`ChatTurnErrorCard`）出现：建议动作、credits 入口（`billing.keep_going_on_credits`）可达；重试按钮只在 `retryable` 且回合未持久化完成时出现 |
| 1.2 | 看失败卡片的错误文案 | paused 回合显示为 paused 而不是 error；partial 失败有 warning 标记，不落到普通 error 状态 |
| 1.3 | 桌面端跑一个会建 todo 的 agent 任务，手机同一会话看 | 输入框上方 `ChatTodoCard` 出现并随 revision 更新；旧 revision 的迟到帧被丢弃，不回滚 |
| 1.4 | 发长回合，看上下文用量条 | `session.usage` tick 实时跳动（纯展示）；回合结束 `message.complete` 写回真实 `cost_usd` |
| 1.5 | 桌面端 `/background` 或 `/btw` 跑完，手机在**当前**会话 | 完成事件渲染为该会话的一行 system notice |
| 1.6 | 同上，但手机停在**另一个**会话 | 收到 turn-complete 通知（带未读回执）；切回原会话能看到完成记录，不丢事件 |
| 1.7 | 桌面端改 skills / pairing / cron | 手机端对应面板在去抖后自动刷新（不再需要手动下拉）；不认识的 profile 信号被忽略，不误刷别的会话 |

## v67 — 计划额度条 / 非当前会话通知 / 仪表盘失效

| # | 操作 | 预期 |
|---|------|------|
| 2.1 | 触发一次带 `plan_gauge` 的 usage（套餐额度） | 上下文用量条下方出现 `PlanGaugeBar`：服务端 label、已用 bp 百分比、本地化 reset 日期，满度颜色阶梯正确 |
| 2.2 | 切到另一个会话 | 额度条清空，不串到别的会话（每个 session-reset 点都清） |
| 2.3 | 桌面端 `/background` 在非当前会话完成 | 通知路径复用既有 turn-complete 管线（kind:task），用量/notice 仍只在 live 会话生效，不重复弹 |
| 2.4 | 仪表盘开着时，桌面端改 cron / platforms | 对应缓存被丢弃并强制重载可见区段；改 projects 触发会话列表重载 |

## v68 — 服务端准入队列 (Phase B)

前提：长回合进行中排队（多发几条消息），或桌面端排队。

| # | 操作 | 预期 |
|---|------|------|
| 3.1 | 回合进行中连发 2–3 条消息 | 排队面板出现，行与服务端 admission 一一绑定（不是纯本地队列）；当前回合结束后 owner FIFO 自动依次执行排队消息，不双发、不丢 |
| 3.2 | 删除排队行 | 走服务端 `prompt.cancel`；若该条已开始执行（`admission_started` 拒绝）行保留，不从 UI 消失但服务端已跑 |
| 3.3 | 清空队列 | 全部取消；已开始的那条不被误杀 |
| 3.4 | 编辑排队消息后等它发送 | cancel + 尾部原子重准入：结果只有一份，按新文本执行 |
| 3.5 | 暂停队列后恢复 | `prompt.resume_queue` 生效，恢复从下一条继续 |
| 3.6 | 杀进程重启 App，恢复会话 | checkpoint 里存的 admissionId/submissionId 恢复绑定；孤儿行经 `prompt.receipt` 对账：terminal/unknown/not_found 的行被丢弃并给 notice（宁丢勿双发） |
| 3.7 | 换一个不支持服务端队列的老 gateway | 退回纯本地队列行为（gate 关闭），上述操作语义不变 |

## v69 — 队列面板 steer 按钮

| # | 操作 | 预期 |
|---|------|------|
| 4.1 | 排队中到队列面板看行 | 服务端支持 steer + control 已广播 + admission 已绑定 + 回合运行中 + 未暂停时，每行出现「Steer now」按钮 |
| 4.2 | 点某行「Steer now」 | `prompt.steer_queued` 发出，该行变「Steering…」禁用态；steer 成功后该消息被注入当前回合（不另起一轮） |
| 4.3 | gate 不满足的任一条件（无 steer 广播 / admission 未绑定 / 已暂停） | 按钮不出现；BotChatScreen 同样遵循 |

## v70 — session.control goal / loop / heartbeat

前提：桌面端 `/goal`、`/loop` 或 heartbeat 已 armed 的会话。

| # | 操作 | 预期 |
|---|------|------|
| 5.1 | 打开有 goal 的会话 | 输入框上方 `ChatSessionControlCard` Goal 区：进度、子目标列表、waiting 状态；卡片不跨会话串（切会话重置） |
| 5.2 | 桌面端推进 goal（子目标完成、加/删子目标） | 卡片实时更新；`revision` 未变的重复帧是 no-op，不闪烁。手机端也可加/删子目标 |
| 5.3 | 对 goal 点 pause / resume / clear / unwait | 按钮可用（busy 时禁用防连点），结果 banner 显示服务端 envelope 文案 |
| 5.4 | 打开 loop 会话 | Loop 区显示 next-run 时间与 ticks；pause/resume/stop 行为同上 |
| 5.5 | heartbeat 触发 | Heartbeat 区显示最近一次 fire；行 ID 不存在时静默跳过不报错 |
| 5.6 | 在没有 control 的普通会话 | 卡片区不出现假数据；`session.control.read` 无 key 时只读一次，不轮询风暴 |

## v71 — free-tier 挑战 + billing step-up 验证表 (Phase D)

前提：账号处于 free tier 且被要求浏览器验证，或 billing 权限被降级。

| # | 操作 | 预期 |
|---|------|------|
| 6.1 | 触发 free-tier challenge（额度墙/挑战帧） | 底部弹出 `ChatVerificationSheet`（FreeTier 形态）：标题 + 浏览器链接行（Open / Copy link）；复制后显示 Copied |
| 6.2 | 浏览器里完成验证，回 App 点 Done | 上报结果；客户端轮询 `free_tier.status`（3s 间隔），挑战清除后表自动关闭 — mint 为准，不是点了 Done 就强关 |
| 6.3 | 点 Not now | 上报 `closed` 后关闭；被挤掉的 step-up（见 6.6）恢复显示 |
| 6.4 | 断网时触发挑战，重连后 | `free_tier.status` 在重连时重报 pending 挑战，表重新出现（socket 掉线清本地状态，重连 seed 补回） |
| 6.5 | 在错误卡上用 credits 入口需要更高 billing 权限时点 Verify | 先读 billing 状态刷新 gauge，再发起 `billing.step_up`（5 分钟长超时）；浏览器里确认设备码后，granted → 关表 + 成功 banner；未授予 → 表保留 + 内联错误文案 |
| 6.6 | 同时有 free-tier 挑战和 billing step-up | 挑战优先：step-up 被 hold，挑战清除后自动恢复弹出，不丢 |
| 6.7 | step-up 进行中杀掉 socket / 超时 | 表保留并显示 `Step-up failed: …`；浏览器侧仍可完成则下次 seed 能续上 |
| 6.8 | 非 required 的 metering 探针帧 | 不弹表（客户端直接报 `unsupported`），不打扰用户 |

## v72 — client.hello 重放水位 (Phase E)

前提：Hermes 1.0 gateway 广播 `resumed_handshake`。桌面端先产生回合，
手机端不要打开该会话。

| # | 操作 | 预期 |
|---|------|------|
| 7.1 | 产生若干回合后，手机重连/冷启动该会话 | 连接 `gateway.ready` 后发出 `client.hello`，窗口事件按顺序补放，消息不重、不缺、不乱序 |
| 7.2 | 补放期间在桌面端继续发消息 | live 帧在握手 settle 前被 park，握手后 drain；顺序仍是窗口在前、live 在后 |
| 7.3 | 会话已在手机上打开时，桌面端发新回合 | live 会话收到 unsolicited turn，走既有未读/通知路径；水位逐帧推进 |
| 7.4 | 窗口超过服务端保留期（大量回合后） | `snapshot_required` 或截断信号出现，走既有 history reconcile 补权威历史，不留空洞 |
| 7.5 | 换一个 pre-hello 的老 gateway（无 `resumed_handshake`） | 完全走旧路径（裸 capabilities 发送），无回归；hello 返回 `-32601` 时同样回退 |
| 7.6 | 同一账号切 profile / 换后端地址 | 水位按 normalized base URL 隔离：A 的水位不喂给 B 的 hello |
| 7.7 | 重复重连 3 次 | 水位只进不退（epoch 变化除外）；不重复补放已读窗口 |

## 回归抽查（每次发版前）

- [ ] 冷启动进最近会话、发消息、流式输出、tool 调用卡片、图片附件、语音输入各一次
- [ ] 断网 → 切后台 → 回前台 → 网络恢复，消息不丢不重发
- [ ] approval / clarify / confirm 弹窗在新旧两条路径（server_request）各走一次
- [ ] 模型切换后 identity 与服务端一致（不被 options 刷新覆盖回旧模型）

## 已知未做（本轮不验证）

- Phase F：真机 spike 专有项，以真机行为为准回填上面各预期。
- Phase G：per-turn `model_override`（每轮单独指定模型），未实现。
- v66–v72 全部条目都还没上真机跑过；上面「预期」来自单元测试与契约，
  真机发现不符以实际日志（`GW ← …`）为准回改此清单。
