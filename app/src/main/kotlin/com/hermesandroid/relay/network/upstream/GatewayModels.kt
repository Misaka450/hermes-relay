package com.hermesandroid.relay.network.upstream

import com.hermesandroid.relay.network.upstream.models.MessageItem
import com.hermesandroid.relay.network.upstream.models.UsageInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared types for the Gateway chat transport — upstream hermes-agent's
 * `tui_gateway` JSON-RPC-over-WebSocket surface at the dashboard's `/api/ws`.
 *
 * This is the same wire protocol the official hermes-desktop client and the
 * Ink TUI speak (reference shapes vendored in `desktop/src/gatewayTypes.ts`).
 * It is the only upstream surface that streams reasoning live
 * (`reasoning.delta` / `thinking.delta`) — the api_server SSE paths only
 * deliver reasoning after generation completes.
 */

/**
 * Why the Gateway chat transport is or isn't usable right now. Mirrors
 * [com.hermesandroid.relay.viewmodel.StandardVoiceAvailability] — both ride
 * the dashboard surface and share the same probe — minus the audio-route
 * requirement (`/api/ws` ships with every embedded-chat dashboard build).
 */
enum class GatewayAvailability {
    /** No probe has completed yet (startup, connection switch). */
    Unknown,

    /** The `/api/ws` socket completed `gateway.ready` for the active route. */
    Ready,

    /** Dashboard reachable and gated, but no signed-in session — Manage sign-in unlocks it. */
    SignInRequired,

    /** Dashboard URL configured but `/api/status` did not answer. */
    Unreachable,

    /**
     * Runtime sticky downgrade: the WS upgrade or ticket mint was rejected in
     * a way that says this server build has no usable `/api/ws` (404 on the
     * route, dashboard build predating the embedded chat). Cleared on
     * connection switch / fresh probe cycle.
     */
    Unsupported,
}

/** Lifecycle of the gateway WebSocket, exposed for diagnostics. */
enum class GatewayConnectionState {
    Idle,
    MintingTicket,
    Connecting,
    AwaitingReady,
    Ready,
}

/** Whether an idle Gateway may be retried automatically by a visible Chat surface. */
enum class GatewayReconnectDisposition {
    None,
    Retryable,
    Terminal,
}

/** Profile-persisted approval policy introduced by upstream gateway contract v3. */
enum class GatewayApprovalMode(val wireValue: String) {
    Manual("manual"),
    Smart("smart"),
    Off("off");

    companion object {
        fun fromWire(value: String?): GatewayApprovalMode? = when (value?.trim()?.lowercase()) {
            "manual" -> Manual
            "smart" -> Smart
            "off" -> Off
            else -> null
        }
    }
}

/** Whether this gateway exposes the contract-v3 profile approval-mode RPCs. */
enum class GatewayApprovalModeCapability {
    Unknown,
    Supported,
    Unsupported,
}

/**
 * Streaming-endpoint resolution with the gateway tier — pure so the matrix
 * is unit-testable without an AndroidViewModel. ConnectionViewModel
 * delegates here with its live state.
 *
 * Manual picks pass through untouched. "auto" follows the saved connection's
 * stable owner: Dashboard/Gateway for a standard connection, or the
 * capability-preferred SSE surface for a true API-only compatibility record.
 * Live reachability and sign-in state never change the owner of an open chat.
 */
fun resolveStreamingEndpointPreference(
    preference: String,
    gateway: GatewayAvailability,
    capabilities: ServerCapabilities,
    gatewayOwned: Boolean = true,
): String = when (preference) {
    "sessions", "completions", "runs", "gateway" -> preference
    else -> if (gatewayOwned) "gateway" else capabilities.preferredChatEndpoint()
}

/**
 * Cancellable handle for one in-flight chat turn, regardless of transport.
 * SSE turns wrap their [okhttp3.sse.EventSource]; gateway turns wrap a
 * `session.interrupt` dispatch. Replaces the raw `EventSource?` field in
 * ChatViewModel so both transports share the cancel/teardown sites.
 */
fun interface ActiveTurnHandle {
    fun cancel()

    /**
     * Release this client's callbacks without interrupting server-side work.
     * Gateway turns override this for process/UI teardown; transports that
     * cannot be reattached retain their existing cancel behavior.
     */
    fun detach() = cancel()
}

/** Partial text checkpoint returned by current upstream Hermes on live resume. */
data class GatewayInflightTurn(
    val user: String,
    val assistant: String,
    val streaming: Boolean,
    /** Accepted active-turn redirects in display order; additive on newer Hermes. */
    val corrections: List<String> = emptyList(),
    val status: String? = null,
    val error: String? = null,
    val recoverable: Boolean = false,
)

/**
 * Admission receipt (`AdmissionStatus`, contracts/canonical.py): the handle
 * the Hermes 1.0 authority returns for every submitted prompt, accepted or
 * merely queued behind a running turn. [admissionId] is the stable identity
 * of one submission; cancelling / steering / replacing / receipt-checking a
 * queued prompt all address it, never the text.
 */
data class GatewayAdmissionStatus(
    val admissionId: String,
    /** `queued` | `started` | `unknown` | `terminal`. */
    val status: String,
    /** FIFO position among admissions of this session, when the owner sends one. */
    val sequence: Int? = null,
    /** Terminal outcome (`cancelled`/`steered`/`interrupted`/…); null while live. */
    val outcome: String? = null,
    val authorityEpoch: Int? = null,
    val executionGeneration: Int? = null,
    /** Owning profile id from the canonical ref, when present. */
    val profileId: String? = null,
)

/**
 * One pending (queued) admission as published by the owner (`CanonicalPendingAdmission`):
 * an [GatewayAdmissionStatus] plus the submitted text and the control verbs this
 * owner serves for the row. [controls] is null on owners that predate the queued
 * verbs — clients must then fall back to local queue behaviour; `steer`/`replace`
 * presence is the Phase-B capability gate together with `queue_held`.
 */
data class GatewayPendingAdmission(
    val admissionStatus: GatewayAdmissionStatus,
    /** The request id the submitter bound (`input_id`; equals `submission_id` for our sends). */
    val inputId: String? = null,
    val text: String = "",
    /** Subset of `steer`/`replace`; null when the owner predates queued controls. */
    val controls: List<String>? = null,
    /** True while this row is in transfer into the running turn via `prompt.steer_queued`. */
    val steering: Boolean = false,
    /** Announced submitting client label (attribution only), when sent. */
    val clientLabel: String? = null,
    val automation: Boolean = false,
    /** `hidden` rows are model-facing only and never render as user bubbles. */
    val hidden: Boolean = false,
) {
    val admissionId: String get() = admissionStatus.admissionId
    val status: String get() = admissionStatus.status
}

/**
 * Latest owner-published queue snapshot for the bound session
 * (`CanonicalSnapshot.pending` + `queue_held`). [queueHeld] is
 * null on owners predating the hold; clients must NOT send `hold_queue`
 * then. [seq] is a local monotonic stamp so collectors can tell successive
 * publications apart even when the content is unchanged.
 */
data class GatewayQueueSnapshot(
    val pending: List<GatewayPendingAdmission> = emptyList(),
    val queueHeld: Boolean? = null,
    val seq: Long = 0L,
) {
    /** Phase-B gate: queued control verbs advertised, or the hold field present. */
    val serverQueueSupported: Boolean
        get() = queueHeld != null || pending.any { !it.controls.isNullOrEmpty() }
}

/** A next-turn prompt accepted by upstream while the current turn was busy. */
data class GatewayQueuedTurn(
    val user: String,
    /** Full pending list (Hermes 1.0); empty on legacy single-`user` snapshots. */
    val pending: List<GatewayPendingAdmission> = emptyList(),
    val queueHeld: Boolean? = null,
)

/** A fresh crash marker caused `session.resume` to schedule one continuation. */
data class GatewayAutoContinue(
    val attempt: Int,
    val interruptedAt: Double?,
)

/** Optional project identity attached to newer upstream session metadata. */
data class GatewaySessionProject(
    val id: String?,
    val slug: String?,
    val name: String,
    val primaryPath: String?,
)

/**
 * One upstream todo item (`tools.todo_tool`): the server emits these as open
 * `{id, content, status, parent?}` dictionaries, so the client model stays
 * tolerant — unknown keys are ignored and missing ones fall back to the same
 * defaults the server uses (`pending` status, synthesized content).
 */
data class GatewayTodo(
    val id: String?,
    val text: String,
    val status: String,
    /** Parent todo id, when the server groups nested items. */
    val parent: String? = null,
) {
    /** True once this item is finished (completed or cancelled). */
    val isDone: Boolean get() = status == STATUS_COMPLETED || status == STATUS_CANCELLED

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_IN_PROGRESS = "in_progress"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_CANCELLED = "cancelled"
        val VALID_STATUSES = setOf(STATUS_PENDING, STATUS_IN_PROGRESS, STATUS_COMPLETED, STATUS_CANCELLED)
    }
}

/**
 * Full todo snapshot (`TodoState` in contracts/sessions.py, `TodoUpdatedPayload`
 * in contracts/events.py). [revision] is the server's monotonic counter —
 * clients use it to drop late/out-of-order frames.
 */
data class GatewayTodoState(
    val todos: List<GatewayTodo>,
    val revision: Int,
) {
    /** Items the user can count as finished for the `x/y` header. */
    val completedCount: Int get() = todos.count { it.status == GatewayTodo.STATUS_COMPLETED }
}

/** Result of reattaching Android to an existing durable Gateway session. */
data class GatewaySessionRecovery(
    val storedSessionId: String,
    val liveSessionId: String,
    val running: Boolean,
    val status: String?,
    val inflight: GatewayInflightTurn?,
    val queued: GatewayQueuedTurn?,
    /** Non-null only when subsequent turn events are bound to [GatewayTurnCallbacks]. */
    val handle: ActiveTurnHandle?,
    val autoContinue: GatewayAutoContinue? = null,
    /** Authoritative todo snapshot attached to the resume payload, when present. */
    val todoState: GatewayTodoState? = null,
    /** Session-control snapshot seeded from the resume payload (`control` key), when present. */
    val sessionControl: GatewaySessionControlSnapshot? = null,
    /** Owner-published pending admissions (Hermes 1.0), when the snapshot carries them. */
    val pending: List<GatewayPendingAdmission> = emptyList(),
    /** Stop-held queue flag; null on owners predating the hold. */
    val queueHeld: Boolean? = null,
) {
    /** Whether upstream still owes this client live turn events. */
    val hasPendingWork: Boolean
        get() = running || queued != null || pending.isNotEmpty() || autoContinue != null

    /** Phase-B gate for this snapshot (see [GatewayQueueSnapshot.serverQueueSupported]). */
    val serverQueueSupported: Boolean
        get() = queueHeld != null || pending.any { !it.controls.isNullOrEmpty() }
}

/**
 * Window-plan allowance gauge (`PlanGauge` in contracts/common.py): the
 * fraction of a plan window already used, in basis points, plus when the
 * window resets. Shown as a quota meter when present.
 */
data class GatewayPlanGauge(
    val id: String = "",
    val label: String = "",
    val usedBp: Int? = null,
    val resetsAtMs: Long? = null,
)

/** One `/background` or `/btw` side-agent completion (contracts/events.py). */
data class GatewaySideAgentComplete(
    /** Wire kind: `background` or `btw`. */
    val kind: String,
    val taskId: String,
    val text: String,
    /** The original side question (`btw` only; `/background` leaves it null). */
    val question: String? = null,
    /** Owning stored session, stamped by the client on the idle path. */
    val storedSessionId: String? = null,
    val profile: String? = null,
) {
    companion object {
        const val KIND_BACKGROUND = "background"
        const val KIND_BTW = "btw"
    }
}

/** Which server-owned catalog a `*.changed` watcher signal invalidates. */
enum class GatewayChangeKind { CRON, PROJECTS, PLATFORMS, PAIRING, SKILLS }

/**
 * `cron.changed` / `projects.changed` / `platforms.changed` /
 * `pairing.changed` / `skills.changed` watcher signal (contracts/events.py
 * `ChangeSignalPayload` — `{}` on legacy gateways). [profiles] /
 * [profileSeqs] carry the incremental shape for `projects.changed`; an empty
 * [profiles] with [fullRefresh] means "re-read everything".
 */
data class GatewayChangeSignal(
    val kind: GatewayChangeKind,
    val profiles: List<String> = emptyList(),
    val profileSeqs: Map<String, Long> = emptyMap(),
    val fullRefresh: Boolean = false,
)

/** Idle-session events that arrive between turns on the exact live session. */
sealed interface GatewaySessionNoticeEvent {
    data class Usage(val usageInfo: UsageInfo?) : GatewaySessionNoticeEvent
    data class Notice(val message: String) : GatewaySessionNoticeEvent
    data class SideAgent(val complete: GatewaySideAgentComplete) : GatewaySessionNoticeEvent
    data class SessionControl(val control: GatewaySessionControlSnapshot) : GatewaySessionNoticeEvent
}

/**
 * Persisted goal/loop/heartbeat state for one live session
 * (`SessionControlSnapshot` in contracts/config_free_tier_control.py). All
 * three sections are null (and [revision] is `""`) when the server has no
 * control state — the UI treats that as "nothing to show". [revision] is a
 * hash of the visible state, so equality means "same snapshot".
 */
data class GatewaySessionControlSnapshot(
    val goal: GatewayGoalSnapshot? = null,
    val loop: GatewayLoopSnapshot? = null,
    val heartbeat: GatewayHeartbeatSnapshot? = null,
    val revision: String = "",
    val updatedAt: Double = 0.0,
) {
    /** True when any section is present — the only state worth rendering. */
    val hasAnyControl: Boolean get() = goal != null || loop != null || heartbeat != null
}

/** `GoalSnapshot` — frontend-safe goal subset incl. contract, gates, subgoals. */
data class GatewayGoalSnapshot(
    val title: String,
    val status: String,
    val turnsUsed: Int,
    val maxTurns: Int,
    val contractOutcome: String = "",
    val contractVerification: String = "",
    val contractConstraints: String = "",
    val contractBoundaries: String = "",
    val contractStopWhen: String = "",
    val subgoals: List<String> = emptyList(),
    val createdAt: Double? = null,
    val updatedAt: Double? = null,
    val pausedReason: String? = null,
    val lastVerdict: String? = null,
    val lastReason: String? = null,
    /** Non-null while the goal is waiting on a barrier (`wait_barrier` key). */
    val waitBarrierType: String? = null,
) {
    /** True while the goal is actively pursuing its outcome. */
    val isActive: Boolean get() = status == STATUS_ACTIVE
    /** True while the goal is paused (manual stop or a gate failure). */
    val isPaused: Boolean get() = status == STATUS_PAUSED

    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_PAUSED = "paused"
        const val STATUS_DONE = "done"
        const val STATUS_CLEARED = "cleared"
    }
}

/** `LoopSnapshot` — persisted recurring-prompt loop state (route never sent). */
data class GatewayLoopSnapshot(
    val prompt: String,
    val status: String,
    val mode: String,
    val intervalSeconds: Double,
    val currentDelay: Double,
    val times: Int,
    val until: String,
    val maxTicks: Int,
    val ticksFired: Int,
    val createdAt: Double,
    val lastFiredAt: Double,
    val nextDueAt: Double,
    val awaitingResponse: Boolean,
    val deferredByGoal: Boolean,
    val pausedReason: String? = null,
    val lastStopReason: String? = null,
) {
    val isActive: Boolean get() = status == STATUS_ACTIVE
    val isPaused: Boolean get() = status == STATUS_PAUSED

    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_PAUSED = "paused"
        const val STATUS_STOPPED = "stopped"
    }
}

/** `HeartbeatSnapshot` — persisted periodic check-in state. */
data class GatewayHeartbeatSnapshot(
    val prompt: String,
    val status: String,
    val intervalSeconds: Int,
    val createdAt: Double,
    val lastFiredAt: Double,
    val fireCount: Int,
) {
    val isActive: Boolean get() = status == STATUS_ACTIVE
    val isPaused: Boolean get() = status == STATUS_PAUSED

    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_PAUSED = "paused"
    }
}

/**
 * `free_tier.challenge` payload (`FreeTierChallengePayload`, contracts/
 * config_free_tier_control.py:181) — also the `challenge` field of a
 * `free_tier.status` result, which is how a client that connected late
 * learns about a pending challenge. [required] is false for the account
 * service's hidden metering probe: the server runs that one itself and the
 * client must never surface it. [attempt] binds the
 * `free_tier.challenge_result` report to this exact challenge; [expiresIn]
 * is relative seconds from arrival.
 */
data class GatewayFreeTierChallenge(
    val url: String,
    val required: Boolean,
    val expiresIn: Int,
    val message: String = "",
    val attempt: Int = 0,
)

/**
 * `free_tier.status` result (contracts/config_free_tier_control.py:194):
 * the pure-read identity state. Only [challenge] is consumed by the
 * challenge state machine (late-connect re-report + post-open polls); the
 * rest rides along for diagnostics.
 */
data class GatewayFreeTierStatus(
    val hasGuest: Boolean = false,
    val enabled: Boolean = false,
    val available: Boolean = false,
    val noticePending: Boolean = false,
    val model: String = "",
    val label: String = "",
    val error: String? = null,
    val challenge: GatewayFreeTierChallenge? = null,
)

/**
 * `billing.step_up.verification` payload (`BillingStepUpVerificationPayload`,
 * contracts/events.py:632): the device-flow URL + user code for the
 * `billing:manage` scope step-up started by `billing.step_up`. The client
 * shows [userCode] and opens [verificationUrl]; the RPC result's `granted`
 * flag is the authority on whether the elevated scope actually landed.
 */
data class GatewayBillingStepUpVerification(
    val verificationUrl: String,
    val userCode: String,
)

/**
 * Connection-scoped verification signals (Phase D): a browser challenge the
 * account service is waiting on, or a billing step-up device flow. Both are
 * profile-global (not session-tagged), so they travel on their own listener
 * instead of the per-session notice channel.
 */
sealed interface GatewayVerificationEvent {
    data class FreeTierChallenge(val challenge: GatewayFreeTierChallenge) : GatewayVerificationEvent
    data class BillingStepUp(val verification: GatewayBillingStepUpVerification) : GatewayVerificationEvent
}

/**
 * UI state for the shared verification sheet (Phase D). Unlike
 * [GatewayVerificationEvent] this is a *state*, not an event: it survives
 * recomposition / rotation and is cleared explicitly when the server clears
 * the challenge or the user finishes. When both kinds are pending the
 * free-tier challenge (token exchange is blocked on it) outranks the
 * billing step-up; the displaced step-up is kept by the ViewModel and
 * re-surfaced once the challenge clears.
 */
sealed interface GatewayVerificationRequest {
    data class FreeTier(
        val challenge: GatewayFreeTierChallenge,
        val receivedAtMs: Long,
    ) : GatewayVerificationRequest

    data class BillingStepUp(
        val verification: GatewayBillingStepUpVerification,
        val requestedAtMs: Long,
        /** Inline failure line; non-null = the step-up did NOT grant (yet). */
        val error: String? = null,
    ) : GatewayVerificationRequest
}

/**
 * Result of one `session.control` action (`SessionControlResult`): the exact
 * resulting snapshot plus the command's user-visible dispatch envelope
 * (message/output/notice/display may all be absent strings).
 */
data class GatewaySessionControlActionResult(
    val control: GatewaySessionControlSnapshot,
    val dispatchMessage: String? = null,
    val dispatchOutput: String? = null,
    val dispatchNotice: String? = null,
    val dispatchDisplay: String? = null,
)

/** A detached sibling turn reached its terminal event on the shared Gateway socket. */
data class GatewayBackgroundTurnCompletion(
    val storedSessionId: String,
    val liveSessionId: String,
    val profile: String?,
    val expectedAssistantText: String?,
    val successful: Boolean = false,
)

/** Input lifecycle from a deliberately detached Gateway turn. */
sealed interface GatewayBackgroundInteractionEvent {
    val storedSessionId: String
    val profile: String?
    val ask: GatewayAsk

    data class Requested(
        override val storedSessionId: String,
        override val profile: String?,
        override val ask: GatewayAsk,
    ) : GatewayBackgroundInteractionEvent

    /** An authoritative upstream `*.expire` event ended this request. */
    data class Expired(
        override val storedSessionId: String,
        override val profile: String?,
        override val ask: GatewayAsk,
    ) : GatewayBackgroundInteractionEvent
}

/**
 * One server-side interactive ask. The agent thread upstream is BLOCKED
 * until the matching respond RPC arrives, the ask times out (resolves to ""
 * server-side), or the turn is cancelled (`session.interrupt` force-releases
 * pending asks and force-denies approvals). Built by [GatewayEventMapper]
 * from admitted native JSON-RPC requests or legacy `*.request` events;
 * answered through [GatewayChatClient.respondAsk].
 */
data class GatewayAsk(
    val kind: Kind,
    /**
     * Correlates the answer with the blocked server thread. Null ONLY for
     * legacy [Kind.APPROVAL], whose response correlates per session. Native
     * requests use an internal key retaining the frame id's JSON type.
     */
    val requestId: String?,
    /** Question / command / prompt — whatever the ask wants the user to read. */
    val text: String,
    /** Server-advertised answers for clarify and approval requests. */
    val choices: List<String>? = null,
    /** Clarify-only: several advertised choices may be returned together. */
    val multiSelect: Boolean = false,
    /** Approval-only: the smart observer denied and the owner may override once. */
    val smartDenied: Boolean = false,
    /** Secret-only: the env var the value will be stored under. */
    val envVar: String? = null,
    /**
     * Server-advertised blocking timeout. 0 means no client countdown; the
     * authoritative `*.expire` event still retires the interaction.
     */
    val timeoutSeconds: Int,
    val questions: List<GatewayClarifyQuestion> = emptyList(),
    val answers: Map<String, String> = emptyMap(),
    val serverRequest: Boolean = false,
    /**
     * Hermes 1.0 canonical prompt identity (`prompt_id`) from the event
     * channel or a CanonicalSnapshot `prompts[]` entry. When present together
     * with [executionGeneration], responses must use the canonical
     * generation-fenced params (`session_id` + `execution_generation` +
     * `prompt_id` + `choice`/`answer`); the legacy shapes are refused.
     */
    val promptId: String? = null,
    /** Execution generation fence paired with [promptId]; null on legacy asks. */
    val executionGeneration: Int? = null,
) {
    enum class Kind { CLARIFY, APPROVAL, SUDO, SECRET }
    val clarifyComplete: Boolean get() = questions.isNotEmpty() && questions.all { it.qid in answers }

    /** In-memory request incarnation shared when a live ask moves between turn mappers. */
    internal var ownershipToken = GatewayAskOwnership(answers)
        private set

    internal fun withAnswers(answers: Map<String, String>, owner: GatewayAsk = this): GatewayAsk =
        copy(answers = owner.ownershipToken.answers.updateAndGet { it + answers })
            .also { it.ownershipToken = owner.ownershipToken }
}

/** A detached/reclaimed mapper shares confirmed progress with an RPC still owned by its predecessor. */
internal class GatewayAskOwnership(answers: Map<String, String>) {
    val answers = AtomicReference(answers.toMap())
    val retired = AtomicBoolean(false)
}

@Serializable
data class GatewayClarifyQuestion(
    val qid: String,
    val question: String,
    val choices: List<String> = emptyList(),
    val multiSelect: Boolean = false,
)

/**
 * Server-side expiry of one blocking gateway interaction. Sudo/secret asks
 * correlate by [requestId]; approvals remain session-scoped and therefore
 * carry no request id.
 */
data class GatewayAskExpiry(
    val kind: GatewayAsk.Kind,
    val requestId: String?,
)

/** Outcome returned by the gateway's `*.respond` RPCs. */
enum class GatewayAskResponse { ACCEPTED, EXPIRED }

/** Deterministic, non-low risk metadata emitted after a tool returns output. */
data class GatewayToolOutputRisk(
    val toolCallId: String,
    val toolName: String,
    val risk: String,
    val findings: List<String>,
    val redacted: Boolean,
)

/** Official upstream `notification.show` AgentNotice payload. */
data class GatewayAgentNotice(
    val text: String,
    val level: String? = null,
    val kind: String? = null,
    val ttlMs: Long? = null,
    val key: String? = null,
    val id: String? = null,
)

/**
 * One `subagent.*` lifecycle event, emitted on the PARENT session. Lifecycle
 * per task: SPAWN_REQUESTED → START → (THINKING | TOOL | PROGRESS)* →
 * COMPLETE. Field
 * availability varies by phase — [toolName]/[preview] ride TOOL,
 * [status]/[summary]/[durationSeconds] ride COMPLETE — and older emitters
 * omit everything beyond the three defaults-bearing fields.
 */
data class GatewaySubagentEvent(
    val phase: Phase,
    val taskIndex: Int,
    val taskCount: Int,
    val goal: String,
    val status: String? = null,
    val summary: String? = null,
    val toolName: String? = null,
    val preview: String? = null,
    val durationSeconds: Double? = null,
    val subagentId: String? = null,
    /** Durable child session id accepted by `session.resume {lazy:true}`. */
    val childSessionId: String? = null,
    /** Owning subagent id for nested delegation; null for first-level children. */
    val parentId: String? = null,
    /** Zero-based depth used by the upstream spawn-tree renderer. */
    val depth: Int? = null,
    /** Effective child model, when the emitter exposes it. */
    val model: String? = null,
    /** Exact delegation group id shared with persisted async completion metadata. */
    val delegationId: String? = null,
) {
    enum class Phase { SPAWN_REQUESTED, START, THINKING, TOOL, PROGRESS, COMPLETE }
}

/**
 * One profile-pinned, read-only child-session watch opened through the vanilla
 * upstream Gateway. [storedSessionId] is the durable child id from
 * `subagent.*`; [liveSessionId] is the short runtime id that tags subsequent
 * mirror events on this socket. The bounded [messages] snapshot is child-only.
 */
data class GatewayChildWatch(
    val storedSessionId: String,
    val liveSessionId: String,
    val profile: String?,
    val generation: Long,
    val messages: List<MessageItem>,
    /** True when Android retained only a bounded recent tail of the response. */
    val historyTruncated: Boolean,
    val running: Boolean,
    val status: String?,
)

/**
 * One session-owned background process returned by the upstream gateway's
 * `process.list` RPC. The registry calls its process id `session_id`; Android
 * exposes it as [id] so it cannot be confused with either the stored chat id or
 * the gateway's live, per-connection session id.
 *
 * [outputPreview] is the registry's short preview, while [outputTail] is the
 * gateway's larger (currently 4,000-character) snapshot used to recover output
 * missed while the WebSocket was unavailable. Unknown/new fields are ignored
 * by the parser so this remains compatible with older and newer gateways.
 */
data class GatewayProcess(
    val id: String,
    val command: String,
    val cwd: String? = null,
    val pid: Long? = null,
    val startedAt: String? = null,
    val uptimeSeconds: Long = 0L,
    val status: String,
    val outputPreview: String? = null,
    val outputTail: String? = null,
    val exitCode: Int? = null,
    val detached: Boolean = false,
    val notifyOnComplete: Boolean = false,
    val sessionScoped: Boolean = false,
    val watchPatterns: List<String> = emptyList(),
    val watchHit: Boolean = false,
) {
    val isRunning: Boolean get() = status.equals("running", ignoreCase = true)
}

/** Whether this gateway socket supports the session-scoped process RPCs. */
enum class GatewayProcessCapability {
    /** Not probed on this socket yet (or no socket is currently connected). */
    Unknown,

    /** A `process.list` / `process.kill` call succeeded. */
    Supported,

    /** The gateway returned JSON-RPC method-not-found for the process surface. */
    Unsupported,
}

/** Authoritative execution state reported by upstream `session.active_list`. */
enum class GatewayActiveSessionStatus(val wireValue: String) {
    Idle("idle"),
    Starting("starting"),
    Working("working"),
    Waiting("waiting");

    companion object {
        fun fromWire(value: String?): GatewayActiveSessionStatus? = when (value?.trim()?.lowercase()) {
            "idle" -> Idle
            "starting" -> Starting
            "working" -> Working
            "waiting" -> Waiting
            else -> null
        }
    }
}

/**
 * One in-memory runtime returned by upstream `session.active_list`.
 *
 * The RPC is process-wide in current upstream Hermes. Its rows do not normally
 * identify their profile, so [profile] stays null unless a future gateway
 * explicitly sends one. Callers must resolve [storedSessionId] against their
 * own profile-scoped session registry and fail closed when ownership is
 * ambiguous; the transport never synthesizes profile attribution.
 */
data class GatewayActiveSession(
    /** Per-process runtime id used by live Gateway events and session RPCs. */
    val runtimeSessionId: String,
    /** Durable history id (`session_key`) used by the REST/session database. */
    val storedSessionId: String,
    val status: GatewayActiveSessionStatus,
    /** Unix epoch seconds from upstream's in-memory runtime record. */
    val lastActiveEpochSeconds: Double,
    /** Future-compatible only; null for the current upstream contract. */
    val profile: String? = null,
)

/** Exact owner already known by this client for a foreground or detached runtime. */
data class GatewayKnownSessionOwner(
    val storedSessionId: String,
    val profile: String?,
)

/** Whether the current Gateway socket exposes `session.active_list`. */
enum class GatewayActiveSessionCapability {
    Unknown,
    Supported,
    Unsupported,
}

/**
 * Result of one process-wide live-session snapshot request. Unsupported is
 * intentionally distinct from transport/protocol failure so callers can use
 * another source only for older gateways, while failures remain Unknown.
 */
sealed interface GatewayActiveSessionsResult {
    data class Success(val sessions: List<GatewayActiveSession>) : GatewayActiveSessionsResult
    data object Unsupported : GatewayActiveSessionsResult
    data class TransientFailure(val error: Throwable) : GatewayActiveSessionsResult
}

/**
 * Connection-level background-process events. These are deliberately separate
 * from [GatewayTurnCallbacks]: output and completion notifications can arrive
 * while no app-initiated turn is active.
 */
sealed interface GatewayProcessEvent {
    enum class Trigger { TOOL_COMPLETE, STATUS_UPDATE, MESSAGE_COMPLETE }

    /** The process snapshot may have changed and should be refreshed. */
    data class Invalidated(val trigger: Trigger) : GatewayProcessEvent

    /** Live output from `agent.terminal.output`. */
    data class Output(val processId: String, val chunk: String) : GatewayProcessEvent

    /** The agent requested that its read-only terminal view be closed. */
    data class TerminalClosed(val processId: String) : GatewayProcessEvent
}

/**
 * One provider from the gateway `model.options` RPC — the curated, authenticated
 * provider/model list the upstream desktop + TUI model picker uses (NOT the
 * api_server `/v1/models`, which collapses to a single generic agent alias).
 */
data class GatewayModelProvider(
    val name: String,
    val slug: String,
    val models: List<String>,
    val isCurrent: Boolean,
    val warning: String?,
    // Picker hints from upstream `model.options` (build_models_payload,
    // picker_hints=True). Default to "usable" so older servers that omit them
    // don't gray everything out.
    val authenticated: Boolean = true,
    /** Paid models the current account can't pick (free-tier / no credits). */
    val unavailableModels: List<String> = emptyList(),
    val freeTier: Boolean = false,
    val totalModels: Int = 0,
    /** Per-model capability rows keyed by the exact model id. */
    val capabilities: Map<String, GatewayModelCapabilities> = emptyMap(),
)

/** Shared tolerant parser for the gateway RPC and API-server REST twins. */
internal fun parseGatewayModelProvider(obj: JsonObject): GatewayModelProvider? {
    val slug = (obj["slug"] as? JsonPrimitive)?.contentOrNull
        ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val capabilities = (obj["capabilities"] as? JsonObject).orEmpty().mapNotNull { (model, raw) ->
        val row = raw as? JsonObject ?: return@mapNotNull null
        val effortsElement = row["reasoning_efforts"]
        val efforts = if (effortsElement is JsonArray) {
            effortsElement
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
        } else {
            null
        }
        val modelId = model.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        modelId to GatewayModelCapabilities(
            reasoning = (row["reasoning"] as? JsonPrimitive)?.booleanOrNull,
            reasoningEfforts = efforts,
            reasoningEffortsExact =
                (row["reasoning_efforts_exact"] as? JsonPrimitive)?.booleanOrNull,
        )
    }.toMap()
    return GatewayModelProvider(
        name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: slug,
        slug = slug,
        models = (obj["models"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .distinct(),
        isCurrent = (obj["is_current"] as? JsonPrimitive)?.booleanOrNull ?: false,
        warning = (obj["warning"] as? JsonPrimitive)?.contentOrNull,
        authenticated = (obj["authenticated"] as? JsonPrimitive)?.booleanOrNull ?: true,
        unavailableModels = (obj["unavailable_models"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .distinct(),
        freeTier = (obj["free_tier"] as? JsonPrimitive)?.booleanOrNull ?: false,
        totalModels = (obj["total_models"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
        capabilities = capabilities,
    )
}

/**
 * Publish one coherent row per provider identity.
 *
 * Dynamic catalogs and compatibility payloads can repeat a provider row or a
 * model inside that row. Provider slugs are case-insensitive upstream, while
 * model ids remain exact request values. Merge only equal provider slugs so a
 * model intentionally offered by two different providers stays selectable.
 */
internal fun normalizeGatewayModelProviders(
    providers: List<GatewayModelProvider>,
): List<GatewayModelProvider> {
    val normalized = linkedMapOf<String, GatewayModelProvider>()
    providers.forEach { raw ->
        val slug = raw.slug.trim()
        if (slug.isEmpty()) return@forEach
        val models = raw.models.map(String::trim).filter(String::isNotEmpty).distinct()
        val unavailable = raw.unavailableModels
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
        val capabilities = raw.capabilities.mapNotNull { (model, capability) ->
            model.trim().takeIf(String::isNotEmpty)?.let { it to capability }
        }.toMap()
        val row = raw.copy(
            name = raw.name.trim().ifEmpty { slug },
            slug = slug,
            models = models,
            unavailableModels = unavailable,
            totalModels = maxOf(raw.totalModels, models.size),
            capabilities = capabilities,
        )
        val identity = slug.lowercase()
        val existing = normalized[identity]
        normalized[identity] = if (existing == null) {
            row
        } else {
            val mergedModels = (existing.models + row.models).distinct()
            existing.copy(
                models = mergedModels,
                isCurrent = existing.isCurrent || row.isCurrent,
                warning = existing.warning ?: row.warning,
                authenticated = existing.authenticated || row.authenticated,
                unavailableModels = (existing.unavailableModels + row.unavailableModels).distinct(),
                freeTier = existing.freeTier || row.freeTier,
                totalModels = maxOf(existing.totalModels, row.totalModels, mergedModels.size),
                capabilities = mergeGatewayModelCapabilities(existing.capabilities, row.capabilities),
            )
        }
    }
    return normalized.values.toList()
}

private fun mergeGatewayModelCapabilities(
    existing: Map<String, GatewayModelCapabilities>,
    incoming: Map<String, GatewayModelCapabilities>,
): Map<String, GatewayModelCapabilities> {
    val merged = existing.toMutableMap()
    incoming.forEach { (model, next) ->
        val current = merged[model]
        merged[model] = if (current == null) {
            next
        } else {
            GatewayModelCapabilities(
                reasoning = next.reasoning ?: current.reasoning,
                reasoningEfforts = next.reasoningEfforts ?: current.reasoningEfforts,
                reasoningEffortsExact = next.reasoningEffortsExact ?: current.reasoningEffortsExact,
            )
        }
    }
    return merged
}

data class GatewayMoaReference(
    val index: Int?,
    val count: Int?,
    val label: String,
    val text: String,
    val available: Boolean = true,
)

/** Result of the gateway `model.options` RPC. */
data class GatewayModelOptions(
    val providers: List<GatewayModelProvider>,
    val currentModel: String,
    val currentProvider: String,
)

/** Coherent model identity from a single `session.info` payload. */
data class GatewayModelIdentity(val model: String, val provider: String)

/** Model identity and effort observed together in one `session.info` payload. */
data class GatewayReasoningIdentity(
    val identity: GatewayModelIdentity,
    val effort: String,
)

/** Reject provider catalogs that completed after a profile/context switch. */
internal fun isCurrentModelOptionsResponse(
    requestGeneration: Long,
    currentGeneration: Long,
    requestProfileKey: String,
    currentProfileKey: String,
): Boolean =
    requestGeneration == currentGeneration && requestProfileKey == currentProfileKey

/**
 * Selects the identity a model-options response may publish into chat UI state.
 * Catalog-only requests populate picker choices without changing session identity.
 */
internal fun modelOptionsIdentityToPublish(
    catalogOnly: Boolean,
    hasLiveSession: Boolean,
    sessionIdentity: GatewayModelIdentity?,
    options: GatewayModelOptions,
    pendingOverride: GatewayModelIdentity? = null,
): GatewayModelIdentity? = when {
    catalogOnly -> null
    // A user's just-committed (or still-pending) pick wins over the client's
    // cached session identity: the gateway may not have echoed the new model
    // via session.info yet, and republishing the stale identity here is what
    // reverted the picker to the previous model after a Refresh.
    pendingOverride != null -> pendingOverride
    hasLiveSession && sessionIdentity != null -> sessionIdentity
    else -> GatewayModelIdentity(options.currentModel, options.currentProvider)
}

/**
 * The explicit in-chat overrides to bind onto a gateway `session.create` as the
 * new session's PER-SESSION overrides. Matches the upstream desktop client,
 * whose `session.create` carries `model`/`provider`/`reasoning_effort`/`fast`
 * (tui_gateway honors them → `session_model_override` / `create_reasoning_override`
 * / `create_service_tier_override`; verified `tui_gateway/server.py:4175-4191`).
 * Supplied live by ChatViewModel from the picker + safety/speed controls.
 *
 * Every field is nullable = "no explicit override for this new chat", so the
 * fresh session inherits the profile / server default rather than the picker
 * (or a stale local value) silently clobbering it. Crucially this keeps these
 * picks OFF the sessionless `config.set` path, which upstream applies as GLOBAL
 * writes (and `yolo` even leaks to other sessions via `os.environ`).
 *
 * [model] is the model id (e.g. `grok-4.3`); [provider] is the authenticated
 * provider slug (e.g. `xai`). [reasoningEffort] is the upstream effort string
 * (`low`/`medium`/`high`/…). [fast] follows the contract-v4 tri-state: `true`
 * pins priority, `false` explicitly pins normal, and `null` omits the field so
 * the profile's service tier is inherited.
 * Note `yolo` is intentionally absent — upstream `session.create` does NOT
 * accept it as a per-session override, so it is applied post-create instead.
 */
data class GatewaySessionModel(
    val model: String?,
    val provider: String?,
    val reasoningEffort: String? = null,
    val fast: Boolean? = null,
)

/**
 * One usage-limit escape hatch from the server `UsageLimit.suggestions`
 * contract (events.py `UsageLimitSuggestion`): an alternate model the user
 * can switch to. [note] is the server's pricing note (`free`/`included`).
 */
data class GatewayUsageLimitSuggestion(
    val model: String,
    val label: String,
    val note: String,
    /** Authenticated provider slug; the server defaults this to `nous`. */
    val provider: String = "nous",
)

/**
 * `UsageLimit.credits` (events.py `UsageLimitCredits`): the `action` drives
 * the credits branch of the error card — `use_credits`,
 * `add_credits`, or `add_credits_and_keep_going`.
 */
data class GatewayUsageLimitCredits(
    val action: String,
)

/**
 * `ErrorSurface.usage_limit` (events.py `UsageLimit`): the quota window that
 * produced the failure. [resetsAtMs] is epoch milliseconds (nullable).
 */
data class GatewayUsageLimit(
    val gaugeId: String,
    val scope: String,
    val limitName: String,
    val resetsAtMs: Long?,
    val message: String,
    val suggestions: List<GatewayUsageLimitSuggestion> = emptyList(),
    val credits: GatewayUsageLimitCredits? = null,
    val currentModel: String = "",
)

/**
 * `ErrorSurface` (events.py): the layered, classified failure the server puts
 * on `message.complete` / `error` frames. [resetsAt] is epoch seconds
 * (nullable); [usageLimit] carries the quota detail when present.
 */
data class GatewayErrorSurface(
    val layer: String,
    val code: String,
    val retryable: Boolean,
    val provider: String? = null,
    val model: String? = null,
    val resetsAt: Double? = null,
    val billingUrl: String? = null,
    val orgId: String? = null,
    val usageLimit: GatewayUsageLimit? = null,
)

/**
 * `BillingBlock` (events.py): typed billing failure delivered on
 * `message.complete` when the provider refuses for billing reasons.
 */
data class GatewayBillingBlock(
    val provider: String,
    val providerLabel: String,
    val model: String,
    val billingUrl: String?,
    val message: String,
    val isNous: Boolean = false,
    val unverified: Boolean? = null,
)

/**
 * `PersistedTurn` (events.py): server acknowledgement of durable transcript
 * rows. `complete == true` means the turn was fully persisted and must never
 * be retried (that would double-deliver the user message); a missing or
 * partial acknowledgement is not proof of non-persistence.
 */
data class GatewayPersistedTurn(
    val rowIds: List<Int> = emptyList(),
    val complete: Boolean,
    val userRowId: Int? = null,
    val finalAssistantRowId: Int? = null,
    val userRowIds: List<Int>? = null,
    val submissionId: String? = null,
)

/** Structured terminal failure carried by Gateway `message.complete`. */
data class GatewayTurnFailure(
    val error: String,
    val recoverable: Boolean,
    /** Classified failure detail (`error_surface`); null on plain failures. */
    val errorSurface: GatewayErrorSurface? = null,
    /** Typed billing refusal (`billing`); null unless the server sent one. */
    val billing: GatewayBillingBlock? = null,
    /** Durable-persistence acknowledgement (`persisted_turn`); null when absent. */
    val persistedTurn: GatewayPersistedTurn? = null,
    /** Server `admission_id` envelope sibling for this turn, when present. */
    val admissionId: String? = null,
    /** Server flagged this as a partial (incomplete-text) failure. */
    val partial: Boolean? = null,
    /** Turn was interrupted but will resume; the UI shows a paused row, not an error card. */
    val paused: Boolean? = null,
    /** Server `failure_reason` classification, when sent. */
    val failureReason: String? = null,
    /** Server `warning` text, when sent. */
    val warning: String? = null,
)

/** Result of the gateway `config.get {key:"reasoning"}` RPC. */
data class GatewayReasoningSettings(
    val effort: String,
    val display: String?,
)

/**
 * Callback set for one gateway turn. Shapes intentionally mirror the SSE
 * callback lambdas in ChatViewModel.startStream() so the gateway branch can
 * forward to the exact same ChatHandler mutations.
 *
 * Every member is a REQUIRED constructor param on purpose: GatewayChatClient
 * `dispatchOn` must wrap each one onto the main thread, and a defaulted
 * member would compile unwrapped — running on the OkHttp reader thread.
 */
class GatewayTurnCallbacks(
    /** Stored (DB) session id — fired on session create/rotate so the drawer + persistence stay correct. */
    val onSessionId: (String) -> Unit,
    /** A gateway `message.start` opened an assistant response for this turn. */
    val onStart: () -> Unit,
    val onTextDelta: (String) -> Unit,
    /**
     * Gateway `message.interim` sealed an attempted assistant message before
     * the terminal `message.complete`. When [alreadyStreamed] is false, [text]
     * has not arrived through `message.delta` and should be rendered before
     * sealing the current assistant segment.
     */
    val onInterimMessage: (text: String, alreadyStreamed: Boolean) -> Unit = { _, _ -> },
    /**
     * The terminal text is equal/prefix-related to the sealed interim, so the
     * existing segment should be replaced in place instead of opening a second
     * assistant bubble.
     */
    val onInterimReconciled: (text: String) -> Unit = { _ -> },
    val onThinkingDelta: (String) -> Unit,
    val onToolCallStart: (toolCallId: String, toolName: String, argsPreview: String?) -> Unit,
    val onToolCallDone: (toolCallId: String, resultPreview: String?) -> Unit,
    val onToolCallFailed: (toolCallId: String, errorMsg: String?) -> Unit,
    /** Attach deterministic output-risk metadata to the matching tool card. */
    val onToolOutputRisk: (GatewayToolOutputRisk) -> Unit = { _ -> },
    val onTurnComplete: () -> Unit,
    /**
     * Fired before [onComplete] when this turn rejoined after a socket gap.
     * Events emitted while the socket was unavailable are not replayed, so
     * the caller must reconcile the durable transcript after completion.
     * [authoritativeSettlement] is true when server state replaced a missing
     * terminal frame: the live text is partial, and no final-text match is known.
     */
    val onReconcileRequired: (authoritativeSettlement: Boolean) -> Unit,
    val onComplete: () -> Unit,
    val onUsage: (UsageInfo?) -> Unit,
    val onError: (String) -> Unit,
    /**
     * `tool.generating` — the model is still writing this tool's arguments.
     * Carries the tool name when upstream sent one. The next `tool.start`
     * for the same name adopts the "preparing" placeholder (per name, FIFO).
     */
    val onToolGenerating: (toolName: String?) -> Unit,
    /** `subagent.*` lifecycle on the parent session — feeds the subagent lanes. */
    val onSubagentEvent: (GatewaySubagentEvent) -> Unit,
    /** Successful MoA advisor output for a transient labelled reference block. */
    val onMoaReference: (GatewayMoaReference) -> Unit,
    /**
     * Server-side interactive ask (clarify/approval/sudo/secret) that blocks
     * the turn until answered via the matching respond RPC or the turn is
     * cancelled.
     */
    val onInteractionRequest: (GatewayAsk) -> Unit,
    /** Server declared a pending interaction expired; clear only the matching card. */
    val onInteractionExpired: (GatewayAskExpiry) -> Unit,
    /** Existing durable session could not be rebound; no prompt was submitted. */
    val onResumeFailure: (String) -> Unit = { _ -> },
    /** Terminal `message.complete {status:"error"}` without prose inspection. */
    val onFailure: (GatewayTurnFailure) -> Unit = { _ -> },
    /**
     * Gateway `status.update` lifecycle line — model fallback, retries, and
     * errors (often emoji-prefixed: 🔄 fallback, ⏳ retry, ❌ error). Default
     * no-op so non-gateway/legacy constructors don't need to provide it.
     */
    val onStatusUpdate: (kind: String?, text: String) -> Unit = { _, _ -> },
    /** Clear a transient status only when [kind] still owns the visible status slot. */
    val onStatusClear: (kind: String) -> Unit = { _ -> },
    /** Official upstream account/agent notice; distinct from Relay proactive messages. */
    val onNoticeShow: (GatewayAgentNotice) -> Unit = { _ -> },
    /** Exact-key dismissal for an upstream notice. */
    val onNoticeClear: (key: String) -> Unit = { _ -> },
    /**
     * `todo.updated` (and the `todos`/`revision` merged into `tool.complete`):
     * a full task-list snapshot after a todo tool ran. Default no-op so
     * non-gateway/legacy constructors don't need to provide it; the gateway
     * client `dispatchOn` still wraps it onto the main thread.
     */
    val onTodoUpdated: (GatewayTodoState) -> Unit = { _ -> },
    /**
     * `session.control.update`: persisted goal/loop/heartbeat snapshot after
     * a control action ran (from any client). [GatewaySessionControlSnapshot.revision]
     * is a hash of the visible state — equal revisions repeat the same
     * snapshot, so re-applying is idempotent. Default no-op.
     */
    val onSessionControl: (GatewaySessionControlSnapshot) -> Unit = { _ -> },
    /**
     * `free_tier.challenge`: profile-global browser challenge from the
     * account service (also re-reported through `free_tier.status` polls).
     * [GatewayFreeTierChallenge.required] == false is the hidden metering
     * probe — the callback still fires so the client can report it, but no
     * UI may surface it. Default no-op.
     */
    val onFreeTierChallenge: (GatewayFreeTierChallenge) -> Unit = { _ -> },
    /**
     * `billing.step_up.verification`: device-flow URL + user code for the
     * `billing:manage` step-up started by `billing.step_up`. Default no-op.
     */
    val onBillingStepUpVerification: (GatewayBillingStepUpVerification) -> Unit = { _ -> },
    /**
     * Mid-turn `session.usage` tick (contracts/events.py `SessionUsagePayload`):
     * the same `usage` object `message.complete` carries, sent after every API
     * call and at turn end. Feeds the live usage/context meters; the final
     * `message.complete` value stays authoritative. Default no-op.
     */
    val onSessionUsage: (UsageInfo?) -> Unit = { _ -> },
    /**
     * `notice` one-liner (contracts/events.py `NoticePayload{message}` —
     * capability-refresh hint after a model switch). Unkeyed and transient,
     * unlike the sticky `notification.show` channel. Default no-op.
     */
    val onNotice: (message: String) -> Unit = { _ -> },
    /**
     * `/background` or `/btw` side-agent completion on this turn's session
     * (`SideAgentCompletePayload`). Default no-op.
     */
    val onSideAgentComplete: (GatewaySideAgentComplete) -> Unit = { _ -> },
    /**
     * The Gateway authoritatively refused `prompt.submit` before a model turn
     * began. The composed user row remains local and retryable; callers must
     * not treat this as a dropped stream or reconcile it from history.
     */
    val onSubmitRejected: (String) -> Unit = onError,
    /**
     * `prompt.submit` admitted this turn (Hermes 1.0 `AdmissionStatus` receipt):
     * carries the stable `admission_id` (+ FIFO status/sequence) so queued
     * follow-ups can bind their server-side handle at submit time. Default
     * no-op; the gateway client still wraps it onto the main thread.
     */
    val onAdmission: (GatewayAdmissionStatus) -> Unit = { _ -> },
)

/**
 * UI registration for one server-initiated gateway turn.
 *
 * Background-process completion is converted upstream into a normal assistant
 * turn on the originating session. It has no matching client [GatewayChatClient.sendTurn]
 * call, so the client asks the active conversation for callbacks when the first
 * `message.start` arrives. [onHandle] binds the resulting cancellable turn into
 * the same Stop/steer lifecycle as a locally submitted turn.
 */
class GatewayInboundTurnRegistration(
    val callbacks: GatewayTurnCallbacks,
    /** Main-thread admission. False leaves the server turn unbound for history recovery. */
    val onHandle: (ActiveTurnHandle) -> Boolean,
)

/**
 * Durable per-session replay watermark for the Hermes 1.0 `client.hello`
 * handshake: the highest canonical event `seq` the client has applied for
 * [sessionId], under the server's [epoch] (process-scoped replay epoch;
 * null meaning unknown/legacy). Keyed by normalized backend + profile so
 * the same server reached over LAN and Tailscale shares one cursor, and a
 * different backend never inherits another backend's sequence space.
 */
@Serializable
data class GatewayReplayWatermark(
    val backendKey: String,
    val profile: String = "",
    val sessionId: String,
    val lastSeq: Long,
    val epoch: String? = null,
    val updatedAt: Long = 0L,
) {
    val key: GatewayReplayWatermarkKey
        get() = GatewayReplayWatermarkKey(backendKey, profile, sessionId)
}

@Serializable
data class GatewayReplayWatermarkKey(
    val backendKey: String,
    val profile: String,
    val sessionId: String,
)

/**
 * Normalizes a dashboard base URL into the stable backend identity used by
 * [GatewayReplayWatermark.backendKey]: scheme/host lowercased, default or
 * trailing slashes stripped, and any query/fragment (ticket tokens etc.)
 * dropped so a refreshed ticket never forks the cursor.
 */
internal fun gatewayBackendKey(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
    val schemeEnd = withoutQuery.indexOf("://")
    if (schemeEnd < 0) return withoutQuery.lowercase()
    val scheme = withoutQuery.substring(0, schemeEnd).lowercase()
    val rest = withoutQuery.substring(schemeEnd + 3)
    val hostEnd = rest.indexOf('/')
    val (host, path) = if (hostEnd >= 0) {
        rest.substring(0, hostEnd).lowercase() to rest.substring(hostEnd).trimEnd('/')
    } else {
        rest.lowercase() to ""
    }
    return "$scheme://$host$path"
}

/**
 * How one replay window must be applied — see
 * [GatewayEventMapper.planGatewayReplayWindow]. The client executes the
 * plan; this type carries no side effects so the grading is unit-testable.
 */
sealed interface GatewayReplayWindowPlan {
    /** Drop the durable cursor for this session (server forgot it). */
    data object DropCursor : GatewayReplayWindowPlan

    /** Keep the cursor untouched (transient window error / missing window). */
    data object KeepCursor : GatewayReplayWindowPlan

    /** Authoritative history must resync this session; frames unusable. */
    data object SnapshotRequired : GatewayReplayWindowPlan

    /** Non-contiguous window: skip dispatch, jump the cursor forward. */
    data class SkipTo(val targetSeq: Long, val epoch: String?) : GatewayReplayWindowPlan

    /** Dispatch [frames] in order, then advance the cursor to [advanceToSeq]. */
    data class Dispatch(
        val frames: List<JsonObject>,
        val advanceToSeq: Long,
        val epoch: String?,
        val lastSequence: Long?,
    ) : GatewayReplayWindowPlan
}

/**
 * Pure seq merge for one watermark: seq is monotonic within an epoch; when
 * the epoch changes the incoming seq wins outright (the old epoch's counter
 * is meaningless). A null [current] mints a fresh entry from the parts.
 */
internal fun mergeGatewayReplayWatermark(
    current: GatewayReplayWatermark?,
    seq: Long,
    epoch: String?,
    nowMs: Long,
): GatewayReplayWatermark {
    requireNotNull(current) { "mergeGatewayReplayWatermark requires a current entry; mint one at the call site" }
    val epochChanged = epoch != null && current.epoch != null && epoch != current.epoch
    return when {
        epochChanged -> current.copy(lastSeq = seq, epoch = epoch, updatedAt = nowMs)
        seq > current.lastSeq -> current.copy(lastSeq = seq, epoch = epoch ?: current.epoch, updatedAt = nowMs)
        else -> current.copy(
            epoch = epoch ?: current.epoch,
            updatedAt = maxOf(current.updatedAt, nowMs),
        )
    }
}
