package com.hermesandroid.relay.network.upstream

import com.hermesandroid.relay.network.upstream.models.PlanGaugeInfo
import com.hermesandroid.relay.network.upstream.models.UsageInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull

/**
 * Maps tui_gateway events for ONE chat turn onto [GatewayTurnCallbacks].
 *
 * Pure JVM (no Android deps) so the whole mapping table is unit-testable.
 * The caller (GatewayChatClient) filters events by live session id and
 * invokes [onEvent] in arrival order; this class owns per-turn state
 * (backfill guards, synthetic tool ids, turn-end detection).
 *
 * Forward-compat contract: unknown event types MUST be ignored — upstream
 * adds event types freely and old clients are expected to skip them. That is
 * why dispatch is a manual `when (type)` over [JsonObject] rather than a
 * sealed polymorphic hierarchy (which throws on unknown discriminators).
 */
class GatewayEventMapper(
    private val callbacks: GatewayTurnCallbacks,
    private val dedupeAdjacentMessageStarts: Boolean = false,
) {

    /** True once `message.complete` or `error` has been seen — the turn is over. */
    var turnEnded: Boolean = false
        private set

    @get:Synchronized
    internal val currentInteraction: GatewayAsk?
        get() = pendingInteraction
    @Volatile internal var interactionGeneration: Long = 0
        private set

    @Synchronized internal fun restoreInteraction(ask: GatewayAsk) {
        val previous = pendingInteraction
        val duplicate = previous?.sameRequestAs(ask) == true
        if (!duplicate) interactionGeneration++
        val merged = if (duplicate && ask.questions.isNotEmpty()) {
            ask.withAnswers(previous.answers + ask.answers, previous)
        } else if (ask.questions.isNotEmpty()) ask.withAnswers(emptyMap()) else ask
        if (merged.ownershipToken.retired.get() && !merged.clarifyComplete) {
            if (duplicate) pendingInteraction = null
            callbacks.onInteractionExpired(GatewayAskExpiry(merged.kind, merged.requestId))
            if (pendingInteraction == null) drainDeferredTerminalEvent()
            return
        }
        pendingInteraction = merged
        if (!duplicate || previous != merged) callbacks.onInteractionRequest(merged)
        if (merged.clarifyComplete) {
            pendingInteraction = null
            drainDeferredTerminalEvent()
        }
    }

    @Synchronized internal fun acknowledgeClarify(
        requestId: String,
        questionId: String?,
        answer: String,
        expired: Boolean,
        generation: Long = interactionGeneration,
    ) {
        if (generation != interactionGeneration) return
        val pending = pendingInteraction ?: return
        if (pending.kind != GatewayAsk.Kind.CLARIFY || pending.requestId != requestId) return
        if (!expired && questionId != null && pending.questions.none { it.qid == questionId }) return
        if (!expired && questionId != null && pending.questions.any { it.qid == questionId }) {
            val updated = pending.withAnswers(pending.answers + (questionId to answer))
            if (updated.questions.any { it.qid !in updated.answers }) {
                pendingInteraction = updated
                return
            }
        }
        acknowledgeInteraction(GatewayAskExpiry(GatewayAsk.Kind.CLARIFY, requestId))
    }

    @Synchronized internal fun acknowledgeClarifyOwner(
        requestId: String, questionId: String?, answer: String, expired: Boolean, owner: GatewayAskOwnership,
    ) {
        if (pendingInteraction?.ownershipToken !== owner) return
        acknowledgeClarify(requestId, questionId, answer, expired)
    }

    /** Retire only the ask whose explicit respond RPC reached server truth. */
    @Synchronized internal fun acknowledgeInteraction(expiry: GatewayAskExpiry) {
        val pending = pendingInteraction ?: return
        if (pending.matches(expiry)) {
            pending.ownershipToken.retired.set(true)
            pendingInteraction = null
            drainDeferredTerminalEvent()
        }
    }

    private var sawMessageStart = false
    private var previousEventType: String? = null
    private var sawTextDelta = false
    private var sawThinkingDelta = false
    private var previewedText: String? = null
    private var syntheticToolCounter = 0
    private var providerWaitStatusActive = false
    private var compactionStatusActive = false
    private var moaStatusActive = false
    private var pendingInteraction: GatewayAsk? = null
    private var deferredTerminalEvent: Pair<String, JsonObject?>? = null

    /**
     * `tool.complete` events match their `tool.start` by `tool_id`; when a
     * server omits the id we synthesize one per start and match completes by
     * tool name, FIFO.
     */
    private val openSyntheticIdsByName = mutableMapOf<String, ArrayDeque<String>>()

    /**
     * `tool.generating` pre-registrations awaiting their `tool.start`, per
     * name FIFO — the start adopts the pre-minted id (unless the server
     * supplied a real `tool_id`) so the "preparing" placeholder and the
     * running card stay one ToolCall.
     */
    private val generatingIdsByName = mutableMapOf<String, ArrayDeque<String>>()

    @Synchronized fun onEvent(type: String, payload: JsonObject?) {
        if (turnEnded) return

        interactionRequest(type, payload)?.let { ask ->
            restoreInteraction(ask)
            previousEventType = type
            return
        }
        interactionExpiry(type, payload)?.let { expiry ->
            val pending = pendingInteraction
            if (pending != null && pending.matches(expiry)) {
                pending.ownershipToken.retired.set(true)
                pendingInteraction = null
            }
            callbacks.onInteractionExpired(expiry)
            previousEventType = type
            if (pendingInteraction == null) drainDeferredTerminalEvent()
            return
        }
        if (type == "approval.cancelled") {
            val pending = pendingInteraction
            val expiries = approvalCancelledExpiries(payload)
            for (expiry in expiries) {
                if (pending != null && pending.matches(expiry)) {
                    pending.ownershipToken.retired.set(true)
                    pendingInteraction = null
                }
                callbacks.onInteractionExpired(expiry)
            }
            previousEventType = type
            if (pendingInteraction == null) drainDeferredTerminalEvent()
            return
        }
        if (pendingInteraction != null && type in TERMINAL_EVENTS) {
            // A buffered/late terminal frame is not consent. Upstream blocks
            // the turn on an interaction, so hold the first terminal until an
            // explicit response acknowledgement or authoritative expiry.
            if (deferredTerminalEvent == null) deferredTerminalEvent = type to payload
            previousEventType = type
            return
        }
        when (type) {
            "reasoning.delta" -> {
                val text = payload.string("text")
                if (!text.isNullOrEmpty()) {
                    clearActivityStatuses()
                    sawThinkingDelta = true
                    callbacks.onThinkingDelta(text)
                }
            }

            "thinking.delta" -> {
                val text = payload.string("text")
                if (!text.isNullOrEmpty()) {
                    if (isProviderWaitNotice(text)) {
                        providerWaitStatusActive = true
                        callbacks.onStatusUpdate(PROVIDER_WAIT_STATUS_KIND, text)
                    } else {
                        clearActivityStatuses()
                        sawThinkingDelta = true
                        callbacks.onThinkingDelta(text)
                    }
                }
            }

            // Post-hoc reasoning (providers that don't stream it) — only
            // useful when nothing streamed live.
            "reasoning.available" -> {
                val text = payload.string("text")
                if (!text.isNullOrEmpty()) {
                    clearActivityStatuses()
                    if (!sawThinkingDelta) {
                        sawThinkingDelta = true
                        callbacks.onThinkingDelta(text)
                    }
                }
            }

            "message.delta" -> {
                val text = payload.string("text")
                if (!text.isNullOrEmpty() && !isIntentionalSilenceMarker(text)) {
                    clearActivityStatuses()
                    sawTextDelta = true
                    previewedText = null
                    callbacks.onTextDelta(text)
                }
            }

            "message.interim" -> {
                val text = payload.string("text") ?: payload.string("message")
                    ?: payload.string("preview") ?: payload.string("rendered")
                val alreadyStreamed = payload.boolean("already_streamed") == true
                if (!text.isNullOrBlank() || alreadyStreamed) {
                    clearActivityStatuses()
                    if (!sawMessageStart) {
                        sawMessageStart = true
                        callbacks.onStart()
                    }
                    callbacks.onInterimMessage(text.orEmpty(), alreadyStreamed)
                    previewedText = text
                    sawTextDelta = alreadyStreamed
                }
            }

            "message.start" -> {
                // The upstream background-completion poller currently emits
                // message.start immediately before _run_prompt_submit(), which
                // emits the same start again. Treat an adjacent pair as one
                // boundary; a later start after any other event still closes
                // the previous assistant message as before.
                if (dedupeAdjacentMessageStarts && previousEventType == "message.start") return
                // Gateway has no server-side message id (placeholder UUID
                // stays). A second start inside one turn means a new
                // assistant message began — close out the previous one.
                if (sawMessageStart) callbacks.onTurnComplete()
                sawMessageStart = true
                previewedText = null
                callbacks.onStart()
            }

            "tool.generating" -> {
                clearActivityStatuses()
                // `{name?}` with NO tool_id — the model is still streaming
                // this tool's arguments.
                val name = payload.string("name")
                if (name != null) {
                    generatingIdsByName.getOrPut(name) { ArrayDeque() }
                        .addLast("gateway-tool-$name-${syntheticToolCounter++}")
                }
                callbacks.onToolGenerating(name)
            }

            "tool.start" -> {
                clearActivityStatuses()
                val identity = payload.effectiveToolIdentity()
                val name = identity.name
                // A pending generating placeholder for this name is adopted
                // (consumed FIFO) whether or not the server sent a real id.
                val adopted = generatingIdsByName[name]?.removeFirstOrNull()
                val serverId = payload.string("tool_id")
                val toolId = when {
                    serverId != null -> serverId
                    adopted != null -> adopted.also {
                        openSyntheticIdsByName.getOrPut(name) { ArrayDeque() }.addLast(it)
                    }
                    else -> syntheticToolId(name)
                }
                val argsPreview = identity.argsPreview ?: payload?.get("args")
                    ?.takeUnless { it is JsonPrimitive && it.contentOrNull.isNullOrBlank() }
                    ?.toString()
                    ?.takeIf { it.isNotBlank() && it != "null" }
                    ?: payload.string("args_text")
                    ?.takeIf { it.isNotBlank() }
                    ?: payload.string("context")?.takeIf { it.isNotBlank() }
                callbacks.onToolCallStart(toolId, name, argsPreview)
            }

            "tool.complete" -> {
                clearActivityStatuses()
                // The todo tools merge their full snapshot into this frame
                // (ToolCompletePayload.todos/revision); the dedicated
                // todo.updated frame carries the same snapshot, so merge
                // defensively — the revision guard drops the duplicate.
                parseTodoState(payload)?.let(callbacks.onTodoUpdated)
                val name = payload.effectiveToolIdentity().name
                val toolId = payload.string("tool_id")
                    ?: openSyntheticIdsByName[name]?.removeFirstOrNull()
                    ?: return
                val error = payload.string("error")
                if (!error.isNullOrEmpty()) {
                    callbacks.onToolCallFailed(toolId, error)
                } else {
                    val resultPreview = payload.string("result_text")
                        ?.takeIf { it.isNotBlank() }
                        ?: payload.string("summary")?.takeIf { it.isNotBlank() }
                    callbacks.onToolCallDone(toolId, resultPreview)
                }
            }

            "message.complete" -> {
                // Non-streaming servers (or error turns) deliver everything
                // here; backfill whatever never streamed.
                val failed = payload.string("status").equals(ERROR_STATUS_KIND, ignoreCase = true)
                val error = payload.string("error")
                val text = payload.string("text")
                    ?: error?.takeIf { failed }?.let { "Error: $it" }
                val reconcilesInterim = !text.isNullOrEmpty() &&
                    previewedText?.let { preview ->
                        preview.isNotEmpty() &&
                            (text.startsWith(preview) || preview.startsWith(text))
                    } == true
                if (reconcilesInterim) {
                    callbacks.onInterimReconciled(text)
                } else if (!text.isNullOrEmpty() &&
                    !isIntentionalSilenceMarker(text) &&
                    (!sawTextDelta || previewedText != null)
                ) {
                    callbacks.onTextDelta(text)
                }
                val reasoning = payload.string("reasoning")
                if (!sawThinkingDelta && !reasoning.isNullOrEmpty()) {
                    callbacks.onThinkingDelta(reasoning)
                }
                callbacks.onUsage(parseGatewayUsage(payload?.get("usage") as? JsonObject))
                val paused = payload.boolean("paused") == true
                if (failed || paused) {
                    // Structured failure detail (events.py `ErrorSurface` /
                    // `BillingBlock` / `PersistedTurn`): parsed defensively so
                    // older servers that omit them keep the plain failure.
                    // A paused turn is not a failure to retry or report — it
                    // surfaces so the UI can show the paused row instead.
                    val errorSurface = payload.errorSurface()
                    callbacks.onFailure(
                        GatewayTurnFailure(
                            error = error?.takeIf { it.isNotBlank() }
                                ?: text.orEmpty().ifBlank { "Turn failed" },
                            recoverable = payload.boolean("recoverable") == true ||
                                errorSurface?.retryable == true,
                            errorSurface = errorSurface,
                            billing = payload.billingBlock(),
                            persistedTurn = payload.persistedTurn(),
                            partial = payload.boolean("partial"),
                            paused = if (paused) true else null,
                            failureReason = payload.string("failure_reason")
                                ?.trim()?.takeIf { it.isNotEmpty() },
                            warning = payload.string("warning")
                                ?.trim()?.takeIf { it.isNotEmpty() },
                        ),
                    )
                    if (failed) {
                        callbacks.onStatusUpdate(
                            ERROR_STATUS_KIND,
                            error?.takeIf { it.isNotBlank() } ?: text.orEmpty().ifBlank { "Turn failed" },
                        )
                    }
                }
                turnEnded = true
                callbacks.onComplete()
            }

            "error" -> {
                turnEnded = true
                val message = payload.string("message") ?: "Gateway error"
                if (isSessionOwnershipRejection(message)) {
                    callbacks.onSubmitRejected(message)
                } else {
                    val errorSurface = payload.errorSurface()
                    if (errorSurface != null) {
                        // Structured failure (events.py `ErrorPayload.error_surface`):
                        // route through onFailure so the error card gets the
                        // classification, and still fire onError for the plain
                        // chat-error notice legacy consumers show.
                        callbacks.onFailure(
                            GatewayTurnFailure(
                                error = message,
                                recoverable = errorSurface.retryable,
                                errorSurface = errorSurface,
                                billing = payload.billingBlock(),
                                persistedTurn = payload.persistedTurn(),
                                partial = payload.boolean("partial"),
                                paused = payload.boolean("paused")?.takeIf { it },
                                failureReason = payload.string("failure_reason")
                                    ?.trim()?.takeIf { it.isNotEmpty() },
                                warning = payload.string("warning")
                                    ?.trim()?.takeIf { it.isNotEmpty() },
                            ),
                        )
                    }
                    callbacks.onError(message)
                }
            }

            "subagent.spawn_requested", "subagent.start", "subagent.thinking", "subagent.tool",
            "subagent.progress", "subagent.complete",
            -> {
                clearActivityStatuses()
                parseSubagentEvent(type, payload)?.let(callbacks.onSubagentEvent)
            }

            "tool.output_risk" -> {
                val toolId = payload.string("tool_id")
                val risk = payload.string("risk")?.lowercase() ?: return
                if (!toolId.isNullOrBlank() && risk in OUTPUT_RISK_LEVELS && risk != "low") {
                    callbacks.onToolOutputRisk(
                        GatewayToolOutputRisk(
                            toolCallId = toolId,
                            toolName = payload.string("name").orEmpty(),
                            risk = risk,
                            findings = (payload?.get("findings") as? JsonArray)
                                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                                ?.filter { it.isNotEmpty() }
                                ?.distinct()
                                .orEmpty(),
                            redacted = payload.boolean("redacted") == true,
                        ),
                    )
                }
            }

            "moa.reference" -> {
                clearProviderWaitAndCompaction()
                val text = payload.string("text")?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val available = !isFailedMoaReference(text)
                    callbacks.onMoaReference(
                        GatewayMoaReference(
                            index = payload.int("index")?.takeIf { it > 0 },
                            count = payload.int("count")
                                ?.takeIf { it > 0 },
                            label = payload.string("label")?.trim()?.take(MAX_MOA_LABEL_CHARS).orEmpty()
                                .ifBlank { "Advisor" },
                            text = if (available) text.take(MAX_MOA_REFERENCE_CHARS) else "",
                            available = available,
                        ),
                    )
                }
            }

            "moa.progress" -> {
                clearProviderWaitAndCompaction()
                val total = payload.int("refs_total")
                    ?.takeIf { it > 0 }
                val done = payload.int("refs_done")
                if (total != null && done != null) {
                    setMoaStatus("MoA: ${done.coerceIn(0, total)}/$total advisors complete")
                }
            }

            "moa.phase" -> {
                clearProviderWaitAndCompaction()
                when (payload.string("phase")?.lowercase()) {
                    "aggregator", "aggregating" -> setMoaStatus("MoA: aggregating…")
                    "reference", "references" -> {
                        val total = payload.int("refs_total")
                            ?.takeIf { it > 0 }
                        val done = payload.int("refs_done")
                        if (total != null && done != null) {
                            setMoaStatus("MoA: ${done.coerceIn(0, total)}/$total advisors complete")
                        }
                    }
                }
            }

            // Legacy phase marker retained by upstream for older consumers.
            "moa.aggregating" -> {
                clearProviderWaitAndCompaction()
                setMoaStatus("MoA: aggregating…")
            }

            "tool.progress" -> clearActivityStatuses()

            "status.update" -> {
                val text = payload.string("text")
                if (!text.isNullOrBlank()) {
                    providerWaitStatusActive = false
                    val kind = payload.string("kind")
                    compactionStatusActive = kind == COMPACTION_STATUS_KIND
                    callbacks.onStatusUpdate(kind, text)
                }
            }

            "notification.show" -> {
                val text = payload.string("text")?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    callbacks.onNoticeShow(
                        GatewayAgentNotice(
                            text = text,
                            level = payload.string("level"),
                            kind = payload.string("kind"),
                            ttlMs = payload.long("ttl_ms"),
                            key = payload.string("key"),
                            id = payload.string("id"),
                        ),
                    )
                }
            }

            "notification.clear" ->
                payload.string("key")?.trim()?.takeIf(String::isNotEmpty)?.let(callbacks.onNoticeClear)

            "todo.updated" -> parseTodoState(payload)?.let(callbacks.onTodoUpdated)

            // Persisted goal/loop/heartbeat snapshot changed (any client).
            "session.control.update" -> parseSessionControlSnapshot(
                payload?.get("control") as? JsonObject,
            )?.let(callbacks.onSessionControl)

            // Profile-global verification signals (Phase D): a browser
            // challenge the account service is waiting on, and the billing
            // step-up device flow. Both arrive outside any turn.
            "free_tier.challenge" -> parseFreeTierChallenge(payload)
                ?.let(callbacks.onFreeTierChallenge)

            "billing.step_up.verification" -> parseBillingStepUpVerification(payload)
                ?.let(callbacks.onBillingStepUpVerification)

            // Hermes 1.0 mid-turn usage tick: same `usage` object
            // `message.complete` carries, sent after every API call.
            "session.usage" -> callbacks.onSessionUsage(
                parseGatewayUsage(payload?.get("usage") as? JsonObject),
            )

            // Unkeyed one-liner (capability-refresh hint), unlike the sticky
            // keyed `notification.show` channel above.
            "notice" -> payload.string("message")?.trim()
                ?.takeIf(String::isNotEmpty)?.let(callbacks.onNotice)

            "background.complete" -> parseSideAgentComplete(
                GatewaySideAgentComplete.KIND_BACKGROUND, payload,
            )?.let(callbacks.onSideAgentComplete)

            "btw.complete" -> parseSideAgentComplete(
                GatewaySideAgentComplete.KIND_BTW, payload,
            )?.let(callbacks.onSideAgentComplete)

            // `preview.restart.complete` shares the shape but belongs to the
            // desktop preview pipeline — deliberately ignored here.

            // Unknown event types remain forward-compatible no-ops.
            else -> Unit
        }
        previousEventType = type
    }

    private fun drainDeferredTerminalEvent() {
        val deferred = deferredTerminalEvent ?: return
        deferredTerminalEvent = null
        onEvent(deferred.first, deferred.second)
    }

    private fun syntheticToolId(name: String): String {
        val id = "gateway-tool-$name-${syntheticToolCounter++}"
        openSyntheticIdsByName.getOrPut(name) { ArrayDeque() }.addLast(id)
        return id
    }

    private fun clearProviderWaitStatus() {
        if (!providerWaitStatusActive) return
        providerWaitStatusActive = false
        callbacks.onStatusClear(PROVIDER_WAIT_STATUS_KIND)
    }

    private fun clearActivityStatuses() {
        clearProviderWaitAndCompaction()
        if (!moaStatusActive) return
        moaStatusActive = false
        callbacks.onStatusClear(MOA_STATUS_KIND)
    }

    private fun clearProviderWaitAndCompaction() {
        clearProviderWaitStatus()
        if (!compactionStatusActive) return
        compactionStatusActive = false
        callbacks.onStatusClear(COMPACTION_STATUS_KIND)
    }

    private fun setMoaStatus(text: String) {
        moaStatusActive = true
        callbacks.onStatusUpdate(MOA_STATUS_KIND, text)
    }

    companion object {
        /** Shared by turn transcripts and the session-owned activity stream. */
        fun parseSubagentEvent(type: String, payload: JsonObject?): GatewaySubagentEvent? {
            if (type !in setOf(
                    "subagent.spawn_requested", "subagent.start", "subagent.thinking",
                    "subagent.tool", "subagent.progress", "subagent.complete",
                )) return null
            val phase = when (type) {
                "subagent.spawn_requested" -> GatewaySubagentEvent.Phase.SPAWN_REQUESTED
                "subagent.start" -> GatewaySubagentEvent.Phase.START
                "subagent.thinking" -> GatewaySubagentEvent.Phase.THINKING
                "subagent.tool" -> GatewaySubagentEvent.Phase.TOOL
                "subagent.progress" -> GatewaySubagentEvent.Phase.PROGRESS
                else -> GatewaySubagentEvent.Phase.COMPLETE
            }

            return GatewaySubagentEvent(
                phase = phase,
                taskIndex = payload.int("task_index") ?: 0,
                taskCount = payload.int("task_count") ?: 1,
                goal = payload.string("goal") ?: "",
                status = payload.string("status"),
                summary = payload.string("summary"),
                toolName = payload.string("tool_name"),
                // subagent.tool sets tool_preview AND mirrors it into
                // text; thinking/progress carry text only.
                preview = payload.string("tool_preview") ?: payload.string("text"),
                durationSeconds = payload.double("duration_seconds"),
                subagentId = payload.string("subagent_id"),
                childSessionId = payload.string("child_session_id"),
                parentId = payload.string("parent_id"),
                depth = payload.int("depth"),
                model = payload.string("model"),
                delegationId = payload.string("delegation_id"),
            )
        }

        const val PROVIDER_WAIT_STATUS_KIND = "provider_wait"
        const val COMPACTION_STATUS_KIND = "compacting"
        const val ERROR_STATUS_KIND = "error"
        const val MOA_STATUS_KIND = "moa"
        private const val MAX_MOA_LABEL_CHARS = 120
        private const val MAX_MOA_REFERENCE_CHARS = 16_000
        private val OUTPUT_RISK_LEVELS = setOf("low", "medium", "high", "critical")
        private val TERMINAL_EVENTS = setOf("message.complete", "error")

        /**
         * Isolated-turn paths can acknowledge `prompt.submit` and then emit
         * the ownership refusal as a plain terminal `error` event. That event
         * has no JSON-RPC code or structured reason, so match both stable
         * clauses from upstream's canonical message.
         */
        internal fun isSessionOwnershipRejection(message: String): Boolean {
            val normalized = message.lowercase()
            return "already has a live owner (" in normalized &&
                "only one surface at a time may run a session" in normalized
        }

        internal fun isFailedMoaReference(text: String): Boolean {
            val normalized = text.trimStart().lowercase()
            return normalized.startsWith("[failed:") || normalized.startsWith("[skipped:")
        }

        /**
         * Decide how a replay window (`client.hello` per-session result or a
         * legacy `session.events.since` result) must be applied. Mirrors the
         * official client's window grading:
         *
         * - `error == "not_found"` → drop the durable cursor (the server has
         *   forgotten the session; resuming from it is meaningless).
         * - any other window `error` → keep the cursor untouched (retry next
         *   reconnect; dropping would lose ground permanently).
         * - `snapshot_required` → authoritative history must resync the
         *   session; the window carries no usable frames.
         * - `truncated` (without snapshot) → the frames are not a contiguous
         *   suffix, so skip dispatch and jump the cursor forward.
         * - otherwise → dispatch every frame in order, seq-gated against
         *   [currentSeq] so a stale/overlapping window can't double-apply.
         */
        internal fun planGatewayReplayWindow(
            window: JsonObject?,
            currentSeq: Long,
            currentEpoch: String?,
        ): GatewayReplayWindowPlan = when {
            window == null -> GatewayReplayWindowPlan.KeepCursor
            window.string("error") == "not_found" -> GatewayReplayWindowPlan.DropCursor
            !window.string("error").isNullOrBlank() -> GatewayReplayWindowPlan.KeepCursor
            window.boolean("snapshot_required") == true -> GatewayReplayWindowPlan.SnapshotRequired
            window.boolean("truncated") == true -> GatewayReplayWindowPlan.SkipTo(
                targetSeq = maxOf(
                    currentSeq,
                    window.long("latest_seq") ?: 0L,
                    window.long("last_sequence") ?: 0L,
                ),
                epoch = window.string("replay_epoch") ?: window.string("epoch"),
            )
            else -> {
                val frames = (window["events"] as? JsonArray).orEmpty()
                val ordered = frames
                    .mapNotNull { it as? JsonObject }
                    .sortedBy { it.long("seq") ?: Long.MIN_VALUE }
                val fresh = ordered.filter { frame ->
                    val seq = frame.long("seq")
                    seq == null || seq > currentSeq
                }
                val lastSeq = fresh.lastOrNull()?.long("seq")
                    ?: ordered.lastOrNull()?.long("seq")
                    ?: window.long("last_sequence") ?: window.long("latest_seq")
                    ?: currentSeq
                val epoch = window.string("replay_epoch") ?: window.string("epoch")
                    ?: fresh.lastOrNull()?.string("replay_epoch")
                GatewayReplayWindowPlan.Dispatch(
                    frames = fresh,
                    advanceToSeq = maxOf(currentSeq, lastSeq),
                    epoch = epoch,
                    lastSequence = window.long("last_sequence") ?: window.long("latest_seq"),
                )
            }
        }

        fun interactionRequest(type: String, payload: JsonObject?): GatewayAsk? = when (type) {
            "clarify.request" -> clarifyRequest(payload)

            "approval.request" -> GatewayAsk(
                kind = GatewayAsk.Kind.APPROVAL,
                // Legacy approvals correlate per session. Only an admitted native
                // frame supplies the typed request key through this internal marker.
                // Hermes 1.0 event channel carries `prompt_id` instead of
                // `request_id`; fall back to it so the canonical ask stays
                // addressable (responds go down the generation-fenced path).
                requestId = payload.string("request_id").takeIf { payload.boolean("_server_request") == true }
                    ?: payload.string("prompt_id"),
                serverRequest = payload.boolean("_server_request") == true,
                promptId = payload.string("prompt_id"),
                executionGeneration = payload.int("execution_generation"),
                text = listOfNotNull(payload.string("command"), payload.string("description"))
                    .joinToString(" — ")
                    .ifBlank { "a command approval" },
                choices = payload.approvalChoices(),
                smartDenied = payload.boolean("smart_denied") == true,
                timeoutSeconds = payload.int("timeout_seconds") ?: 0,
            )

            "sudo.request" -> GatewayAsk(
                kind = GatewayAsk.Kind.SUDO,
                requestId = payload.string("request_id"),
                serverRequest = payload.boolean("_server_request") == true,
                text = payload.string("command")?.takeIf(String::isNotBlank) ?: "Elevated permissions requested",
                timeoutSeconds = if (payload.boolean("_server_request") == true) 0 else SUDO_TIMEOUT_SECONDS,
            )

            "secret.request" -> GatewayAsk(
                kind = GatewayAsk.Kind.SECRET,
                requestId = payload.string("request_id"),
                serverRequest = payload.boolean("_server_request") == true,
                text = payload.string("prompt") ?: "The agent needs a secret value",
                envVar = payload.string("env_var"),
                timeoutSeconds = if (payload.boolean("_server_request") == true) 0 else SECRET_TIMEOUT_SECONDS,
            )

            else -> null
        }

        private fun clarifyRequest(payload: JsonObject?): GatewayAsk? {
            val rawQuestions = payload?.get("questions")
            if (rawQuestions != null && rawQuestions !is JsonArray) return null
            val questions = rawQuestions?.map { value ->
                val row = value as? JsonObject ?: return null
                val qid = (row["qid"] as? JsonPrimitive)?.takeIf { it.isString }
                    ?.contentOrNull?.takeIf(String::isNotBlank) ?: return null
                val text = row.string("question")?.takeIf(String::isNotBlank) ?: return null
                val choices = (row["choices"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { option -> option.isString }
                        ?.contentOrNull?.takeIf(String::isNotBlank)
                }.orEmpty().take(MAX_CLARIFY_CHOICES)
                GatewayClarifyQuestion(qid, text, choices, row.boolean("multi_select") == true && choices.isNotEmpty())
            }.orEmpty()
            if (questions.size > MAX_CLARIFY_QUESTIONS || questions.map { it.qid }.distinct().size != questions.size) return null
            val choices = (payload?.get("choices") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.filter(String::isNotEmpty)?.distinct()?.take(MAX_CLARIFY_CHOICES)
                ?.takeIf { it.isNotEmpty() }
            return GatewayAsk(
                kind = GatewayAsk.Kind.CLARIFY,
                requestId = payload.string("request_id"),
                serverRequest = payload.boolean("_server_request") == true,
                text = payload.string("question") ?: "The agent needs clarification",
                choices = choices,
                multiSelect = payload.boolean("multi_select") == true && choices != null,
                // Upstream owns its configurable deadline; only consume advertised metadata.
                timeoutSeconds = payload.int("timeout_seconds")?.coerceAtLeast(0) ?: 0,
                questions = questions,
                answers = (payload?.get("answers") as? JsonObject)?.mapNotNull { (qid, value) ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                        ?.takeIf { questions.any { q -> q.qid == qid } }?.let { qid to it }
                }?.toMap().orEmpty(),
            )
        }

        fun interactionExpiry(type: String, payload: JsonObject?): GatewayAskExpiry? = when (type) {
            "clarify.expire" -> GatewayAskExpiry(
                kind = GatewayAsk.Kind.CLARIFY,
                requestId = payload.string("request_id"),
            )

            "sudo.expire" -> GatewayAskExpiry(
                kind = GatewayAsk.Kind.SUDO,
                requestId = payload.string("request_id"),
            )

            "secret.expire" -> GatewayAskExpiry(
                kind = GatewayAsk.Kind.SECRET,
                requestId = payload.string("request_id"),
            )

            // Legacy approval expiry is session-scoped; native cancellation is exact-id.
            "approval.expire" -> GatewayAskExpiry(
                kind = GatewayAsk.Kind.APPROVAL,
                requestId = payload.string("request_id").takeIf { payload.boolean("_server_request") == true },
            )

            else -> null
        }

        /**
         * Hermes 1.0 `approval.cancelled` carries `request_ids` (prompt ids)
         * and a `reason`: retire exactly those pending approvals silently —
         * a system cancellation is never a user denial. Without ids, fall
         * back to one session-scoped expiry when `cancelled_count > 0`.
         */
        fun approvalCancelledExpiries(payload: JsonObject?): List<GatewayAskExpiry> {
            val ids = (payload?.get("request_ids") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { id -> id.isNotBlank() } }
                ?.distinct()
                .orEmpty()
            if (ids.isNotEmpty()) {
                return ids.map { GatewayAskExpiry(GatewayAsk.Kind.APPROVAL, it) }
            }
            val count = payload?.int("cancelled_count") ?: 0
            return if (count > 0) listOf(GatewayAskExpiry(GatewayAsk.Kind.APPROVAL, null)) else emptyList()
        }

        /**
         * Hermes 2026-07-15 emits these operational wait lines through the
         * legacy `thinking.delta` display callback. Match the deliberately
         * narrow canonical prefixes so genuine legacy model thinking still
         * remains durable reasoning.
         */
        fun isProviderWaitNotice(text: String): Boolean {
            val normalized = text.trimStart()
            return normalized.startsWith("⏳ waiting on ") ||
                normalized.startsWith("⚠ no response from provider in ") ||
                normalized.startsWith("⚠ no output from provider for ") ||
                normalized.startsWith("↻ model returned reasoning with no final answer — asking it to continue")
        }

        /**
         * `message.complete.usage` uses tui_gateway's own key names
         * (`input`/`output`/`total`, with `prompt`/`completion` as the raw
         * counterparts — see upstream `_get_usage()`), NOT the
         * `input_tokens`/`prompt_tokens` schemes [UsageInfo] decodes from the
         * SSE paths. Translate explicitly. Values are session-cumulative.
         *
         * The context-window block (`context_used`/`context_max`/
         * `context_percent`) exists only when the server's context compressor
         * is active — absent fields stay null and the meter stays hidden.
         */
        fun parseGatewayUsage(usage: JsonObject?): UsageInfo? {
            if (usage == null) return null
            val input = usage.int("input") ?: usage.int("prompt")
            val output = usage.int("output") ?: usage.int("completion")
            val total = usage.int("total")
            val contextUsed = usage.int("context_used")
            val contextMax = usage.int("context_max")
            val contextPercent = usage.int("context_percent")
            val costUsd = usage.double("cost_usd")
            val costStatus = usage.string("cost_status")?.trim()?.takeIf(String::isNotEmpty)
            val planGauge = (usage["plan_gauge"] as? JsonObject)?.let { gauge ->
                PlanGaugeInfo(
                    id = gauge.string("id")?.trim().orEmpty(),
                    label = gauge.string("label")?.trim().orEmpty(),
                    usedBp = gauge.int("used_bp"),
                    resetsAtMs = gauge.long("resets_at_ms"),
                )
            }
            val cacheWarmUntil = usage.double("cache_warm_until")
            if (input == null && output == null && total == null &&
                contextUsed == null && contextMax == null && contextPercent == null &&
                costUsd == null && planGauge == null
            ) {
                return null
            }
            return UsageInfo(
                inputTokens = input,
                outputTokens = output,
                totalTokens = total,
                contextUsed = contextUsed,
                contextMax = contextMax,
                contextPercent = contextPercent,
                costUsd = costUsd,
                costStatus = costStatus,
                planGauge = planGauge,
                cacheWarmUntil = cacheWarmUntil,
            )
        }

        /**
         * Parses a `SideAgentCompletePayload` (`background.complete` /
         * `btw.complete`): `{task_id, text, question?}`. A blank text is
         * still a completion (empty result), so only the task id gates.
         */
        fun parseSideAgentComplete(kind: String, payload: JsonObject?): GatewaySideAgentComplete? {
            if (payload == null) return null
            val taskId = payload.string("task_id")?.trim()?.takeIf(String::isNotEmpty) ?: return null
            return GatewaySideAgentComplete(
                kind = kind,
                taskId = taskId,
                text = payload.string("text") ?: payload.string("result") ?: "",
                question = payload.string("question")?.trim()?.takeIf(String::isNotEmpty),
            )
        }

        /**
         * Parses a `*.changed` watcher signal (`ChangeSignalPayload` — `{}` on
         * legacy gateways, `{profiles[], profile_seqs{}, full_refresh}` on
         * `projects.changed`). Unknown kinds yield null.
         */
        fun parseChangeSignal(type: String, payload: JsonObject?): GatewayChangeSignal? {
            val kind = when (type) {
                "cron.changed" -> GatewayChangeKind.CRON
                "projects.changed" -> GatewayChangeKind.PROJECTS
                "platforms.changed" -> GatewayChangeKind.PLATFORMS
                "pairing.changed" -> GatewayChangeKind.PAIRING
                "skills.changed" -> GatewayChangeKind.SKILLS
                else -> return null
            }
            val profiles = (payload?.get("profiles") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val seqs = (payload?.get("profile_seqs") as? JsonObject)
                ?.mapNotNull { (name, value) ->
                    (value as? JsonPrimitive)?.longOrNull?.let { name to it }
                }
                ?.toMap()
                .orEmpty()
            val fullRefresh = payload?.boolean("full_refresh") == true || profiles.isEmpty()
            return GatewayChangeSignal(
                kind = kind,
                profiles = profiles,
                profileSeqs = seqs,
                fullRefresh = fullRefresh,
            )
        }

        /**
         * Parses a todo snapshot from a `todo.updated` frame, the
         * `todos`/`revision` pair merged into `tool.complete`, or a session
         * result's `todo_state` (`TodoState`). Mirrors the server's
         * `_normalize_todo_state`: malformed shapes (non-list `todos`,
         * unparseable `revision`) yield null, and an empty list at
         * revision 0 is the server's unused-store marker, not a real clear.
         * Individual items are tolerant — unknown keys are ignored, `text`
         * falls back to `content`, unknown statuses fall back to `pending`.
         */
        fun parseTodoState(payload: JsonObject?): GatewayTodoState? {
            if (payload == null) return null
            val items = payload["todos"] as? JsonArray ?: return null
            val revision = (payload["revision"] as? JsonPrimitive)?.intOrNull ?: return null
            if (revision < 0) return null
            if (items.isEmpty() && revision == 0) return null
            val todos = items.mapNotNull { item ->
                (item as? JsonObject)?.let { parseTodoItem(it) }
            }
            return GatewayTodoState(todos = todos, revision = revision)
        }

        /**
         * Flat `AdmissionStatus` (contracts/canonical.py): admission fields sit
         * at the top level of the wire object, with the owning profile nested
         * under `ref`. Returns null without an `admission_id` + `status`.
         */
        fun parseAdmissionStatus(payload: JsonObject?): GatewayAdmissionStatus? {
            if (payload == null) return null
            val admissionId = payload.string("admission_id")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val status = payload.string("status")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val profileId = (payload["ref"] as? JsonObject)?.string("profile_id")
                ?.trim()?.takeIf { it.isNotEmpty() }
            return GatewayAdmissionStatus(
                admissionId = admissionId,
                status = status,
                sequence = payload.int("sequence"),
                outcome = payload.string("outcome")?.trim()?.takeIf { it.isNotEmpty() },
                authorityEpoch = payload.int("authority_epoch"),
                executionGeneration = payload.int("execution_generation"),
                profileId = profileId,
            )
        }

        /**
         * One `CanonicalPendingAdmission` row: an [GatewayAdmissionStatus] plus
         * `input_id`/`text`/`controls`/`steering`/`client`/`automation`/
         * `display_kind`. `controls` stays null when the key is absent (owner
         * predates the queued verbs) — the Phase-B gate depends on that.
         */
        fun parsePendingAdmission(payload: JsonObject?): GatewayPendingAdmission? {
            val status = parseAdmissionStatus(payload ?: return null) ?: return null
            val controls = payload["controls"]?.let { raw ->
                (raw as? JsonArray)?.mapNotNull { el ->
                    (el as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                        ?.takeIf { it.isNotEmpty() }
                }?.distinct().orEmpty()
            }
            val clientLabel = (payload["client"] as? JsonObject)?.string("name")
                ?.trim()?.takeIf { it.isNotEmpty() }
            return GatewayPendingAdmission(
                admissionStatus = status,
                inputId = payload.string("input_id")?.trim()?.takeIf { it.isNotEmpty() },
                text = payload.string("text").orEmpty(),
                controls = controls,
                steering = payload.boolean("steering") == true,
                clientLabel = clientLabel,
                automation = payload.boolean("automation") == true,
                hidden = payload.string("display_kind") == "hidden",
            )
        }

        /**
         * `pending` + `queue_held` from a `CanonicalSnapshot`-shaped result.
         * Null when neither key is present (legacy owners) so callers keep the
         * previous snapshot instead of wiping the server-queue capability.
         */
        fun parseQueueSnapshot(
            payload: JsonObject?,
            seq: Long,
        ): GatewayQueueSnapshot? {
            if (payload == null) return null
            val hasPending = payload.containsKey("pending")
            val hasHeld = payload.containsKey("queue_held")
            if (!hasPending && !hasHeld) return null
            val pending = (payload["pending"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(::parsePendingAdmission) }
                .orEmpty()
            // queue_held is bool|null: absent/null = owner predates the hold.
            val queueHeld = (payload["queue_held"] as? JsonPrimitive)?.booleanOrNull
            return GatewayQueueSnapshot(pending = pending, queueHeld = queueHeld, seq = seq)
        }

        /**
         * `SessionControlSnapshot` (contracts/config_free_tier_control.py):
         * `goal`/`loop`/`heartbeat` sections plus a hash `revision` (`""` when
         * empty). Tolerant throughout — a malformed section parses to null
         * instead of failing the whole snapshot, and an object with no
         * recognizable keys yields null so callers keep the previous state.
         * `control` may arrive nested (event payload / action result) or as
         * a session result's top-level `control` key.
         */
        fun parseSessionControlSnapshot(payload: JsonObject?): GatewaySessionControlSnapshot? {
            if (payload == null) return null
            val goal = (payload["goal"] as? JsonObject)?.let(::parseGoalSnapshot)
            val loop = (payload["loop"] as? JsonObject)?.let(::parseLoopSnapshot)
            val heartbeat = (payload["heartbeat"] as? JsonObject)?.let(::parseHeartbeatSnapshot)
            val revision = payload.string("revision")?.trim().orEmpty()
            if (goal == null && loop == null && heartbeat == null && !payload.containsKey("revision")) {
                return null
            }
            return GatewaySessionControlSnapshot(
                goal = goal,
                loop = loop,
                heartbeat = heartbeat,
                revision = revision,
                updatedAt = payload.double("updated_at") ?: 0.0,
            )
        }

        /**
         * `SessionControlResult` (`session.control` action reply): the exact
         * resulting `control` snapshot plus the dispatch envelope text. Null
         * without a parseable snapshot.
         */
        fun parseSessionControlActionResult(
            payload: JsonObject?,
        ): GatewaySessionControlActionResult? {
            val control = parseSessionControlSnapshot(
                payload?.get("control") as? JsonObject,
            ) ?: return null
            val dispatch = payload?.get("dispatch") as? JsonObject
            return GatewaySessionControlActionResult(
                control = control,
                dispatchMessage = dispatch?.string("message")?.trim()?.takeIf(String::isNotEmpty),
                dispatchOutput = dispatch?.string("output")?.trim()?.takeIf(String::isNotEmpty),
                dispatchNotice = dispatch?.string("notice")?.trim()?.takeIf(String::isNotEmpty),
                dispatchDisplay = dispatch?.string("display")?.trim()?.takeIf(String::isNotEmpty),
            )
        }

        private fun parseGoalSnapshot(payload: JsonObject): GatewayGoalSnapshot? {
            val title = payload.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val status = payload.string("status")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val contract = payload["contract"] as? JsonObject
            val subgoals = (payload["subgoals"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val waitBarrier = payload["wait_barrier"] as? JsonObject
            return GatewayGoalSnapshot(
                title = title,
                status = status,
                turnsUsed = payload.int("turns_used") ?: 0,
                maxTurns = payload.int("max_turns") ?: 0,
                contractOutcome = contract.string("outcome").orEmpty(),
                contractVerification = contract.string("verification").orEmpty(),
                contractConstraints = contract.string("constraints").orEmpty(),
                contractBoundaries = contract.string("boundaries").orEmpty(),
                contractStopWhen = contract.string("stop_when").orEmpty(),
                subgoals = subgoals,
                createdAt = payload.double("created_at"),
                updatedAt = payload.double("updated_at"),
                pausedReason = payload.string("paused_reason")?.trim()?.takeIf(String::isNotEmpty),
                lastVerdict = payload.string("last_verdict")?.trim()?.takeIf(String::isNotEmpty),
                lastReason = payload.string("last_reason")?.trim()?.takeIf(String::isNotEmpty),
                waitBarrierType = waitBarrier.string("type")?.trim()?.takeIf(String::isNotEmpty),
            )
        }

        private fun parseLoopSnapshot(payload: JsonObject): GatewayLoopSnapshot? {
            val prompt = payload.string("prompt")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val status = payload.string("status")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return GatewayLoopSnapshot(
                prompt = prompt,
                status = status,
                mode = payload.string("mode").orEmpty(),
                intervalSeconds = payload.double("interval_seconds") ?: 0.0,
                currentDelay = payload.double("current_delay") ?: 0.0,
                times = payload.int("times") ?: 0,
                until = payload.string("until").orEmpty(),
                maxTicks = payload.int("max_ticks") ?: 0,
                ticksFired = payload.int("ticks_fired") ?: 0,
                createdAt = payload.double("created_at") ?: 0.0,
                lastFiredAt = payload.double("last_fired_at") ?: 0.0,
                nextDueAt = payload.double("next_due_at") ?: 0.0,
                awaitingResponse = payload.boolean("awaiting_response") == true,
                deferredByGoal = payload.boolean("deferred_by_goal") == true,
                pausedReason = payload.string("paused_reason")?.trim()?.takeIf(String::isNotEmpty),
                lastStopReason = payload.string("last_stop_reason")?.trim()?.takeIf(String::isNotEmpty),
            )
        }

        private fun parseHeartbeatSnapshot(payload: JsonObject): GatewayHeartbeatSnapshot? {
            val prompt = payload.string("prompt")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val status = payload.string("status")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return GatewayHeartbeatSnapshot(
                prompt = prompt,
                status = status,
                intervalSeconds = payload.int("interval_seconds") ?: 0,
                createdAt = payload.double("created_at") ?: 0.0,
                lastFiredAt = payload.double("last_fired_at") ?: 0.0,
                fireCount = payload.int("fire_count") ?: 0,
            )
        }

        /**
         * `FreeTierChallengePayload` (contracts/config_free_tier_control.py):
         * the `free_tier.challenge` event payload, and the same object nested
         * as `free_tier.status`'s `challenge` field. Null without a usable
         * URL; `required=false` marks the hidden metering probe.
         */
        fun parseFreeTierChallenge(payload: JsonObject?): GatewayFreeTierChallenge? {
            if (payload == null) return null
            val url = payload.string("url")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return GatewayFreeTierChallenge(
                url = url,
                required = payload.boolean("required") == true,
                expiresIn = payload.int("expires_in") ?: 0,
                message = payload.string("message").orEmpty(),
                attempt = payload.int("attempt") ?: 0,
            )
        }

        /** `free_tier.status` result: identity state + optional pending challenge. */
        fun parseFreeTierStatus(payload: JsonObject?): GatewayFreeTierStatus? {
            if (payload == null) return null
            return GatewayFreeTierStatus(
                hasGuest = payload.boolean("has_guest") == true,
                enabled = payload.boolean("enabled") == true,
                available = payload.boolean("available") == true,
                noticePending = payload.boolean("notice_pending") == true,
                model = payload.string("model").orEmpty(),
                label = payload.string("label").orEmpty(),
                error = payload.string("error")?.trim()?.takeIf(String::isNotEmpty),
                challenge = parseFreeTierChallenge(payload["challenge"] as? JsonObject),
            )
        }

        /**
         * `BillingStepUpVerificationPayload` (contracts/events.py): the
         * device-flow URL + user code for a `billing.step_up` in flight.
         * Null unless both parts are present.
         */
        fun parseBillingStepUpVerification(
            payload: JsonObject?,
        ): GatewayBillingStepUpVerification? {
            if (payload == null) return null
            val url = payload.string("verification_url")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val code = payload.string("user_code")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            return GatewayBillingStepUpVerification(verificationUrl = url, userCode = code)
        }

        private fun parseTodoItem(item: JsonObject): GatewayTodo? {
            val text = item.string("text")?.takeIf { it.isNotBlank() }
                ?: item.string("content")?.takeIf { it.isNotBlank() }
                ?: return null
            val status = item.string("status")?.trim()?.lowercase()
                ?.takeIf { it in GatewayTodo.VALID_STATUSES }
                ?: GatewayTodo.STATUS_PENDING
            return GatewayTodo(
                id = item.string("id")?.trim()?.takeIf { it.isNotEmpty() },
                text = text,
                status = status,
                parent = item.string("parent")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

// Upstream clarify tool accepts at most four choices. Sudo/secret retain fixed
// `_block()` timeouts; clarify is configurable and expires authoritatively.
private const val MAX_CLARIFY_CHOICES = 4
private const val MAX_CLARIFY_QUESTIONS = 5
private const val SUDO_TIMEOUT_SECONDS = 120
private const val SECRET_TIMEOUT_SECONDS = 300

private data class GatewayToolIdentity(
    val name: String,
    val argsPreview: String?,
)

/**
 * Older Tool Search gateways can expose the model-visible `tool_call` bridge
 * instead of the effective tool identity that current upstream callbacks use.
 * Unwrap only the bridge's explicit structured `{name, arguments}` envelope;
 * never infer a tool from prompt text or result content.
 */
private fun JsonObject?.effectiveToolIdentity(): GatewayToolIdentity {
    val outerName = string("name") ?: "unknown"
    val outerArgs = this?.get("args") as? JsonObject
    if (outerName != "tool_call" || outerArgs == null) {
        return GatewayToolIdentity(outerName, null)
    }
    val effectiveName = outerArgs.string("name")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return GatewayToolIdentity(outerName, null)
    val effectiveArgs = outerArgs["arguments"]
        ?.takeUnless { it is JsonPrimitive && it.contentOrNull.isNullOrBlank() }
        ?.toString()
        ?.takeIf { it.isNotBlank() && it != "null" }
    return GatewayToolIdentity(effectiveName, effectiveArgs)
}

/**
 * Parses `error_surface` (events.py `ErrorSurface`) including the nested
 * `usage_limit` with its `suggestions`/`credits`. Returns null when the frame
 * carries no surface or the required `layer`/`code`/`retryable` trio is
 * absent/malformed — older servers send plain failures without it.
 */
private fun JsonObject?.errorSurface(): GatewayErrorSurface? {
    val surface = this?.get("error_surface") as? JsonObject ?: return null
    val layer = surface.string("layer")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val code = surface.string("code")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val retryable = surface.boolean("retryable") ?: return null
    return GatewayErrorSurface(
        layer = layer,
        code = code,
        retryable = retryable,
        provider = surface.string("provider")?.trim()?.takeIf { it.isNotEmpty() },
        model = surface.string("model")?.trim()?.takeIf { it.isNotEmpty() },
        resetsAt = surface.double("resets_at"),
        billingUrl = surface.string("billing_url")?.trim()?.takeIf { it.isNotEmpty() },
        orgId = surface.string("org_id")?.trim()?.takeIf { it.isNotEmpty() },
        usageLimit = surface.usageLimit(),
    )
}

private fun JsonObject?.usageLimit(): GatewayUsageLimit? {
    val limit = this?.get("usage_limit") as? JsonObject ?: return null
    val gaugeId = limit.string("gauge_id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val suggestions = (limit["suggestions"] as? JsonArray)?.mapNotNull { item ->
        val suggestion = item as? JsonObject ?: return@mapNotNull null
        val model = suggestion.string("model")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        GatewayUsageLimitSuggestion(
            model = model,
            label = suggestion.string("label")?.trim()?.takeIf { it.isNotEmpty() } ?: model,
            note = suggestion.string("note")?.trim().orEmpty(),
            provider = suggestion.string("provider")?.trim()?.takeIf { it.isNotEmpty() } ?: "nous",
        )
    }.orEmpty()
    val creditsAction = (limit["credits"] as? JsonObject)?.string("action")
        ?.trim()?.takeIf { it.isNotEmpty() }
    return GatewayUsageLimit(
        gaugeId = gaugeId,
        scope = limit.string("scope").orEmpty(),
        limitName = limit.string("limit_name").orEmpty(),
        resetsAtMs = limit.long("resets_at_ms"),
        message = limit.string("message").orEmpty(),
        suggestions = suggestions,
        credits = creditsAction?.let { GatewayUsageLimitCredits(action = it) },
        currentModel = limit.string("current_model").orEmpty(),
    )
}

/** Parses `billing` (events.py `BillingBlock`); null when absent/malformed. */
private fun JsonObject?.billingBlock(): GatewayBillingBlock? {
    val billing = this?.get("billing") as? JsonObject ?: return null
    val provider = billing.string("provider")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return GatewayBillingBlock(
        provider = provider,
        providerLabel = billing.string("provider_label")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: provider,
        model = billing.string("model").orEmpty(),
        billingUrl = billing.string("billing_url")?.trim()?.takeIf { it.isNotEmpty() },
        message = billing.string("message").orEmpty(),
        isNous = billing.boolean("is_nous") == true,
        unverified = billing.boolean("unverified"),
    )
}

/** Parses `persisted_turn` (events.py `PersistedTurn`); null when absent. */
private fun JsonObject?.persistedTurn(): GatewayPersistedTurn? {
    val persisted = this?.get("persisted_turn") as? JsonObject ?: return null
    val complete = persisted.boolean("complete") ?: return null
    fun JsonObject?.intList(key: String): List<Int>? =
        (this?.get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
    return GatewayPersistedTurn(
        rowIds = persisted.intList("row_ids").orEmpty(),
        complete = complete,
        userRowId = persisted.int("user_row_id"),
        finalAssistantRowId = persisted.int("final_assistant_row_id"),
        userRowIds = persisted.intList("user_row_ids"),
        submissionId = persisted.string("submission_id")?.trim()?.takeIf { it.isNotEmpty() },
    )
}

private fun JsonObject?.string(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject?.int(key: String): Int? =
    (this?.get(key) as? JsonPrimitive)?.intOrNull

private fun JsonObject?.long(key: String): Long? =
    (this?.get(key) as? JsonPrimitive)?.longOrNull

private fun JsonObject?.double(key: String): Double? =
    (this?.get(key) as? JsonPrimitive)?.doubleOrNull

private fun JsonObject?.boolean(key: String): Boolean? =
    (this?.get(key) as? JsonPrimitive)?.booleanOrNull

private fun JsonObject?.approvalChoices(): List<String>? =
    (this?.get("choices") as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
        ?.filter { it in setOf("once", "session", "always", "deny") }
        // Scope-denial flags are authoritative. Current upstream protected-
        // instruction requests set both flags false, but gateway event builders
        // can still include the broader session choice in `choices`.
        // Never offer a scope the request explicitly forbids.
        ?.filterNot { it == "session" && this.boolean("allow_session") == false }
        ?.filterNot { it == "always" && this.boolean("allow_permanent") == false }
        ?.distinct()
        ?.takeIf { it.isNotEmpty() }

private fun GatewayAsk.sameRequestAs(other: GatewayAsk): Boolean =
    kind == other.kind && requestId == other.requestId

private fun GatewayAsk.matches(expiry: GatewayAskExpiry): Boolean =
    kind == expiry.kind &&
        requestId == expiry.requestId
