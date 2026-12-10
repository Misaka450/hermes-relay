package com.hermesandroid.relay.network.upstream

import com.hermesandroid.relay.network.upstream.models.UsageInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mapping-table tests for [GatewayEventMapper] — one fixture per row of the
 * event→callback contract, plus the backfill, synthetic-id, and
 * forward-compat (unknown event type) behaviours.
 */
class GatewayEventMapperTest {

    @Test
    fun `acknowledgement before reclaim remains in the shared request snapshot`() {
        val original = mapperWith(Recorder())
        original.onEvent("clarify.request", obj("""{"request_id":"batch","questions":[
            {"qid":"q0","question":"First?"},{"qid":"q1","question":"Second?"}]}"""))
        val detachedSnapshot = requireNotNull(original.currentInteraction)
        original.acknowledgeClarify("batch", "q0", "first", false)
        val recovered = mapperWith(Recorder())
        recovered.restoreInteraction(detachedSnapshot)
        assertEquals(mapOf("q0" to "first"), recovered.currentInteraction?.answers)
        recovered.onEvent("message.complete", obj("""{"text":"done"}"""))
        recovered.acknowledgeClarify("batch", "q1", "second", false)
        assertTrue(recovered.turnEnded)
    }

    @Test
    fun `expired detached snapshot cannot become pending again`() {
        val original = mapperWith(Recorder())
        original.onEvent("clarify.request", obj("""{"request_id":"batch","questions":[{"qid":"q0","question":"First?"}]}"""))
        val snapshot = requireNotNull(original.currentInteraction)
        original.acknowledgeClarify("batch", "q0", "ignored", true)
        val r = Recorder()
        val recovered = mapperWith(r)
        recovered.restoreInteraction(snapshot)
        assertNull(recovered.currentInteraction)
        assertTrue(r.interactions.isEmpty())
        assertEquals("batch", r.interactionExpiries.single().requestId)
    }

    @Test
    fun `forwarded acknowledgement cannot touch a newer request incarnation`() {
        val mapper = mapperWith(Recorder())
        val request = obj("""{"request_id":"batch","questions":[{"qid":"q0","question":"First?"}]}""")
        mapper.onEvent("clarify.request", request)
        val oldOwner = requireNotNull(mapper.currentInteraction).ownershipToken
        mapper.onEvent("clarify.expire", obj("""{"request_id":"batch"}"""))
        mapper.onEvent("clarify.request", request)
        mapper.acknowledgeClarifyOwner("batch", "q0", "stale", true, oldOwner)
        assertTrue(requireNotNull(mapper.currentInteraction).answers.isEmpty())
        assertFalse(mapper.turnEnded)
    }

    @Test
    fun `partial acknowledgement holds terminal and merges replay without resurrecting an answer`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        val request = obj("""{"request_id":"batch","questions":[
            {"qid":"q0","question":"First?"},{"qid":"q1","question":"Second?"}]}""")
        mapper.onEvent("clarify.request", request)
        mapper.onEvent("message.complete", obj("""{"text":"done"}"""))
        mapper.acknowledgeClarify("batch", "q0", "first", false)
        assertFalse(mapper.turnEnded)
        assertEquals(mapOf("q0" to "first"), mapper.currentInteraction?.answers)
        mapper.onEvent("clarify.request", request)
        assertEquals(mapOf("q0" to "first"), mapper.currentInteraction?.answers)
        mapper.acknowledgeClarify("old-batch", "q1", "stale", true)
        assertFalse(mapper.turnEnded)
        mapper.acknowledgeClarify("batch", "q1", "second", false)
        assertNull(mapper.currentInteraction)
        assertTrue(mapper.turnEnded)
    }

    @Test
    fun `batch expiry retires partial progress only for exact request`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("clarify.request", obj("""{"request_id":"batch","questions":[
            {"qid":"q0","question":"First?"},{"qid":"q1","question":"Second?"}],"answers":{"q0":"done"}}"""))
        mapper.onEvent("clarify.expire", obj("""{"request_id":"other"}"""))
        assertEquals("done", mapper.currentInteraction?.answers?.get("q0"))
        mapper.onEvent("clarify.expire", obj("""{"request_id":"batch"}"""))
        assertNull(mapper.currentInteraction)
    }

    @Test
    fun `batch clarify preserves exact qids question order choices and replayed answers`() {
        val ask = GatewayEventMapper.interactionRequest("clarify.request", obj("""
            {"request_id":"batch","questions":[
              {"qid":"choice/a","question":"Which deployment?","choices":["Canary","Immediate"],"multi_select":false},
              {"qid":"env:b","question":"Which environments?","choices":["Stage","Production"],"multi_select":true}
            ],"answers":{"choice/a":"Canary","foreign":"ignored"}}
        """))!!
        assertEquals(listOf("choice/a", "env:b"), ask.questions.map { it.qid })
        assertEquals("Which deployment?", ask.questions[0].question)
        assertEquals(listOf("Stage", "Production"), ask.questions[1].choices)
        assertTrue(ask.questions[1].multiSelect)
        assertEquals(mapOf("choice/a" to "Canary"), ask.answers)
    }

    @Test
    fun `one entry normalized clarify keeps its qid`() {
        val ask = GatewayEventMapper.interactionRequest("clarify.request", obj("""
            {"request_id":"one","questions":[{"qid":"q0","question":"Which file?","choices":null}]}
        """))!!
        assertEquals(listOf("q0"), ask.questions.map { it.qid })
    }

    private class Recorder {
        val textDeltas = mutableListOf<String>()
        val interimMessages = mutableListOf<Pair<String, Boolean>>()
        val reconciledInterims = mutableListOf<String>()
        val thinkingDeltas = mutableListOf<String>()
        val toolStarts = mutableListOf<Pair<String, String>>()
        val toolStartArgs = mutableListOf<Pair<String, String?>>()
        val toolDones = mutableListOf<Pair<String, String?>>()
        val toolFails = mutableListOf<Pair<String, String?>>()
        val toolOutputRisks = mutableListOf<GatewayToolOutputRisk>()
        val toolGenerating = mutableListOf<String?>()
        val subagentEvents = mutableListOf<GatewaySubagentEvent>()
        val moaReferences = mutableListOf<GatewayMoaReference>()
        val interactions = mutableListOf<GatewayAsk>()
        val interactionExpiries = mutableListOf<GatewayAskExpiry>()
        val failures = mutableListOf<GatewayTurnFailure>()
        val statusUpdates = mutableListOf<Pair<String?, String>>()
        val statusClears = mutableListOf<String>()
        val notices = mutableListOf<GatewayAgentNotice>()
        val noticeClears = mutableListOf<String>()
        val todoStates = mutableListOf<GatewayTodoState>()
        val sessionControls = mutableListOf<GatewaySessionControlSnapshot>()
        val freeTierChallenges = mutableListOf<GatewayFreeTierChallenge>()
        val billingStepUps = mutableListOf<GatewayBillingStepUpVerification>()
        val sessionUsages = mutableListOf<UsageInfo?>()
        val noticeLines = mutableListOf<String>()
        val sideAgentCompletes = mutableListOf<GatewaySideAgentComplete>()
        val sessionIds = mutableListOf<String>()
        var starts = 0
        var turnCompletes = 0
        var reconcileRequests = 0
        var completes = 0
        var usage: UsageInfo? = null
        var usageCalls = 0
        val errors = mutableListOf<String>()
        val submitRejections = mutableListOf<String>()

        val callbacks = GatewayTurnCallbacks(
            onSessionId = { sessionIds += it },
            onStart = { starts++ },
            onTextDelta = { textDeltas += it },
            onInterimMessage = { text, alreadyStreamed -> interimMessages += text to alreadyStreamed },
            onInterimReconciled = { text -> reconciledInterims += text },
            onThinkingDelta = { thinkingDeltas += it },
            onToolCallStart = { id, name, args ->
                toolStarts += id to name
                toolStartArgs += id to args
            },
            onToolCallDone = { id, preview -> toolDones += id to preview },
            onToolCallFailed = { id, err -> toolFails += id to err },
            onToolOutputRisk = { toolOutputRisks += it },
            onTurnComplete = { turnCompletes++ },
            onReconcileRequired = { reconcileRequests++ },
            onComplete = { completes++ },
            onUsage = { usage = it; usageCalls++ },
            onError = { errors += it },
            onToolGenerating = { toolGenerating += it },
            onSubagentEvent = { subagentEvents += it },
            onMoaReference = { moaReferences += it },
            onInteractionRequest = { interactions += it },
            onInteractionExpired = { interactionExpiries += it },
            onFailure = { failures += it },
            onStatusUpdate = { kind, text -> statusUpdates += kind to text },
            onStatusClear = { statusClears += it },
            onNoticeShow = { notices += it },
            onNoticeClear = { noticeClears += it },
            onTodoUpdated = { todoStates += it },
            onSessionControl = { sessionControls += it },
            onFreeTierChallenge = { freeTierChallenges += it },
            onBillingStepUpVerification = { billingStepUps += it },
            onSessionUsage = { sessionUsages += it },
            onNotice = { noticeLines += it },
            onSideAgentComplete = { sideAgentCompletes += it },
            onSubmitRejected = { submitRejections += it },
        )
    }

    private fun obj(jsonText: String): JsonObject =
        Json.parseToJsonElement(jsonText) as JsonObject

    private fun mapperWith(
        recorder: Recorder,
        dedupeAdjacentMessageStarts: Boolean = false,
    ) = GatewayEventMapper(recorder.callbacks, dedupeAdjacentMessageStarts)

    // --- The feature: live thinking ---

    @Test
    fun `reasoning delta streams to onThinkingDelta`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("reasoning.delta", obj("""{"text":"pondering"}"""))
        mapper.onEvent("thinking.delta", obj("""{"text":" more"}"""))
        assertEquals(listOf("pondering", " more"), r.thinkingDeltas)
        assertFalse(mapper.turnEnded)
    }

    @Test
    fun `canonical provider wait thinking is transient status not reasoning`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "thinking.delta",
            obj("""{"text":"⏳ waiting on gpt-5 — 30s with no output yet (provider may be slow)"}"""),
        )
        mapper.onEvent(
            "thinking.delta",
            obj("""{"text":"⚠ no output from provider for 60s — reconnecting..."}"""),
        )

        assertTrue(r.thinkingDeltas.isEmpty())
        assertEquals(2, r.statusUpdates.size)
        assertEquals(GatewayEventMapper.PROVIDER_WAIT_STATUS_KIND, r.statusUpdates.last().first)
        assertTrue(r.statusClears.isEmpty())

        mapper.onEvent("message.delta", obj("""{"text":"Back now"}"""))
        assertEquals(listOf(GatewayEventMapper.PROVIDER_WAIT_STATUS_KIND), r.statusClears)
    }

    @Test
    fun `legacy model thinking remains durable reasoning`() {
        val r = Recorder()
        mapperWith(r).onEvent("thinking.delta", obj("""{"text":"considering the tradeoffs"}"""))
        assertEquals(listOf("considering the tradeoffs"), r.thinkingDeltas)
        assertTrue(r.statusUpdates.isEmpty())
    }

    @Test
    fun `official notice show and clear preserve exact keyed contract`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "notification.show",
            obj(
                """{"text":"⚠ Credits depleted","level":"warn","kind":"sticky","ttl_ms":null,"key":"credits.depleted","id":"notice-1"}""",
            ),
        )
        mapper.onEvent("notification.clear", obj("""{"key":"credits.depleted"}"""))

        assertEquals(
            GatewayAgentNotice(
                text = "⚠ Credits depleted",
                level = "warn",
                kind = "sticky",
                ttlMs = null,
                key = "credits.depleted",
                id = "notice-1",
            ),
            r.notices.single(),
        )
        assertEquals(listOf("credits.depleted"), r.noticeClears)
    }

    @Test
    fun `malformed official notices remain forward compatible no ops`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("notification.show", obj("""{"level":"info"}"""))
        mapper.onEvent("notification.clear", obj("""{"key":"   "}"""))

        assertTrue(r.notices.isEmpty())
        assertTrue(r.noticeClears.isEmpty())
    }

    @Test
    fun `session usage tick maps nested usage with cost and plan gauge`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "session.usage",
            obj(
                """{"usage":{"input":1200,"output":300,"total":1500,""" +
                    """"cost_usd":0.042,"cost_status":"estimated",""" +
                    """"plan_gauge":{"id":"nous","label":"Nous allowance","used_bp":3750,"resets_at_ms":1893456000000},""" +
                    """"cache_warm_until":1893456000.0,"context_used":1500,"context_max":200000}}""",
            ),
        )

        val usage = r.sessionUsages.single()
        assertEquals(1200, usage?.resolvedInputTokens)
        assertEquals(300, usage?.resolvedOutputTokens)
        assertEquals(1500, usage?.resolvedTotalTokens)
        assertEquals(0.042, usage?.costUsd)
        assertEquals("estimated", usage?.costStatus)
        assertEquals("nous", usage?.planGauge?.id)
        assertEquals(3750, usage?.planGauge?.usedBp)
        assertEquals(1893456000000L, usage?.planGauge?.resetsAtMs)
        assertEquals(1893456000.0, usage?.cacheWarmUntil)
        assertEquals(1500, usage?.contextUsed)
        assertEquals(200000, usage?.contextMax)
    }

    @Test
    fun `session usage tick without usage object stays null tick`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("session.usage", obj("""{"input":5}"""))

        assertEquals(listOf<UsageInfo?>(null), r.sessionUsages)
    }

    @Test
    fun `unkeyed notice trims and drops blanks`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("notice", obj("""{"message":"  Capabilities refreshed  "}"""))
        mapper.onEvent("notice", obj("""{"message":"   "}"""))
        mapper.onEvent("notice", obj("""{}"""))

        assertEquals(listOf("Capabilities refreshed"), r.noticeLines)
    }

    @Test
    fun `background and btw completes map kind task and question`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "background.complete",
            obj("""{"task_id":"bg-1","text":"Research done"}"""),
        )
        mapper.onEvent(
            "btw.complete",
            obj("""{"task_id":"btw-2","text":"Short answer","question":"What about X?"}"""),
        )
        mapper.onEvent("btw.complete", obj("""{"text":"no task id"}"""))

        assertEquals(2, r.sideAgentCompletes.size)
        assertEquals(GatewaySideAgentComplete.KIND_BACKGROUND, r.sideAgentCompletes[0].kind)
        assertEquals("bg-1", r.sideAgentCompletes[0].taskId)
        assertEquals("Research done", r.sideAgentCompletes[0].text)
        assertNull(r.sideAgentCompletes[0].question)
        assertEquals(GatewaySideAgentComplete.KIND_BTW, r.sideAgentCompletes[1].kind)
        assertEquals("What about X?", r.sideAgentCompletes[1].question)
    }

    @Test
    fun `change signals parse kinds profiles and seqs`() {
        assertEquals(
            GatewayChangeKind.CRON,
            GatewayEventMapper.parseChangeSignal("cron.changed", obj("{}"))?.kind,
        )
        val projects = GatewayEventMapper.parseChangeSignal(
            "projects.changed",
            obj("""{"profiles":["work"],"profile_seqs":{"work":7}}"""),
        )
        assertEquals(GatewayChangeKind.PROJECTS, projects?.kind)
        assertEquals(listOf("work"), projects?.profiles)
        assertEquals(mapOf("work" to 7L), projects?.profileSeqs)
        assertEquals(false, projects?.fullRefresh)
        assertNull(GatewayEventMapper.parseChangeSignal("groups.changed", obj("{}")))
    }

    @Test
    fun `compaction status clears on resumed model tool and MoA activity only`() {
        listOf(
            "message.delta" to obj("""{"text":"resumed"}"""),
            "reasoning.delta" to obj("""{"text":"resumed"}"""),
            "thinking.delta" to obj("""{"text":"resumed"}"""),
            "tool.start" to obj("""{"tool_id":"t1","name":"terminal"}"""),
            "tool.progress" to obj("""{"tool_id":"t1","preview":"working"}"""),
            "moa.aggregating" to obj("""{"aggregator":"main"}"""),
        ).forEach { (type, payload) ->
            val r = Recorder()
            val mapper = mapperWith(r)
            mapper.onEvent(
                "status.update",
                obj("""{"kind":"compacting","text":"Compacting context…"}"""),
            )
            mapper.onEvent(type, payload)
            assertEquals(type, listOf(GatewayEventMapper.COMPACTION_STATUS_KIND), r.statusClears)
        }

        val unrelated = Recorder()
        val mapper = mapperWith(unrelated)
        mapper.onEvent("status.update", obj("""{"kind":"process","text":"Running terminal"}"""))
        mapper.onEvent("message.delta", obj("""{"text":"still running"}"""))
        assertTrue(unrelated.statusClears.isEmpty())
    }

    @Test
    fun `reasoning available backfills only when nothing streamed`() {
        val streamed = Recorder()
        val m1 = mapperWith(streamed)
        m1.onEvent("reasoning.delta", obj("""{"text":"live"}"""))
        m1.onEvent("reasoning.available", obj("""{"text":"post-hoc"}"""))
        assertEquals(listOf("live"), streamed.thinkingDeltas)

        val quiet = Recorder()
        val m2 = mapperWith(quiet)
        m2.onEvent("reasoning.available", obj("""{"text":"post-hoc"}"""))
        assertEquals(listOf("post-hoc"), quiet.thinkingDeltas)
    }

    // --- Text + turn lifecycle ---

    @Test
    fun `message delta streams text and complete ends turn`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.start", null)
        mapper.onEvent("message.delta", obj("""{"text":"Hel"}"""))
        mapper.onEvent("message.delta", obj("""{"text":"lo"}"""))
        mapper.onEvent("message.complete", obj("""{"text":"Hello","status":"complete"}"""))
        assertEquals(listOf("Hel", "lo"), r.textDeltas)
        assertEquals(1, r.completes)
        assertTrue(mapper.turnEnded)
        // Text already streamed — complete must NOT re-append it.
        assertEquals(2, r.textDeltas.size)
    }

    @Test
    fun `message complete backfills text when response was not previewed`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("message.complete", obj("""{"text":"Final answer","response_previewed":false}"""))

        assertEquals(listOf("Final answer"), r.textDeltas)
        assertEquals(1, r.completes)
    }

    @Test
    fun `message complete backfills text and reasoning when nothing streamed`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"Full answer","reasoning":"the hidden why","status":"complete"}"""),
        )
        assertEquals(listOf("Full answer"), r.textDeltas)
        assertEquals(listOf("the hidden why"), r.thinkingDeltas)
        assertEquals(1, r.completes)
    }

    @Test
    fun `message interim seals preview and previewed complete does not duplicate`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":false}"""),
        )
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate answer","response_previewed":true}"""),
        )

        assertEquals(listOf("candidate answer" to false), r.interimMessages)
        assertTrue(r.textDeltas.isEmpty())
        assertEquals(1, r.starts)
        assertEquals(1, r.completes)
    }

    @Test
    fun `message complete after interim backfills distinct final when not previewed`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":false}"""),
        )
        mapper.onEvent("message.complete", obj("""{"text":"final answer"}"""))

        assertEquals(listOf("candidate answer" to false), r.interimMessages)
        assertEquals(listOf("final answer"), r.textDeltas)
        assertEquals(1, r.completes)
    }

    @Test
    fun `non-previewed complete equal to interim reconciles one bubble`() {
        val r = Recorder()
        val mapper = GatewayEventMapper(r.callbacks)

        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":false}"""),
        )
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate answer"}"""),
        )

        assertEquals(listOf("candidate answer"), r.reconciledInterims)
        assertTrue(r.textDeltas.isEmpty())
    }

    @Test
    fun `non-previewed complete extending interim replaces it with full final`() {
        val r = Recorder()
        val mapper = GatewayEventMapper(r.callbacks)

        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate","already_streamed":false}"""),
        )
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate answer"}"""),
        )

        assertEquals(listOf("candidate answer"), r.reconciledInterims)
        assertTrue(r.textDeltas.isEmpty())
    }

    @Test
    fun `non-previewed truncated final replaces longer interim`() {
        val r = Recorder()
        val mapper = GatewayEventMapper(r.callbacks)

        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":false}"""),
        )
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate"}"""),
        )

        assertEquals(listOf("candidate"), r.reconciledInterims)
        assertTrue(r.textDeltas.isEmpty())
    }

    @Test
    fun `terminal error complete preserves partial and reports failed status`() {
        val r = Recorder()
        val mapper = GatewayEventMapper(r.callbacks)

        mapper.onEvent(
            "message.complete",
            obj(
                """{"text":"partial answer","status":"error","error":"provider failed","partial":true,"recoverable":true}""",
            ),
        )

        assertEquals(listOf("partial answer"), r.textDeltas)
        assertEquals(listOf("error" to "provider failed"), r.statusUpdates)
        assertEquals(
            listOf(GatewayTurnFailure("provider failed", recoverable = true, partial = true)),
            r.failures,
        )
        assertEquals(1, r.completes)
        assertTrue(mapper.turnEnded)
    }

    @Test
    fun `terminal error complete without text renders error fallback`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "message.complete",
            obj("""{"status":"error","error":"agent build failed","recoverable":true}"""),
        )

        assertEquals(listOf("Error: agent build failed"), r.textDeltas)
        assertEquals(listOf("error" to "agent build failed"), r.statusUpdates)
        assertEquals(listOf(GatewayTurnFailure("agent build failed", recoverable = true)), r.failures)
        assertEquals(1, r.completes)
    }

    @Test
    fun `usage limit complete parses error surface suggestions and credits`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj(
                """{"status":"error","error":"Usage limit reached","recoverable":false,
                "error_surface":{"layer":"provider","code":"usage_limit","retryable":false,
                  "provider":"nous","model":"gpt-5","resets_at":1893456000.0,
                  "billing_url":"https://example.com/billing","org_id":"org-1",
                  "usage_limit":{"gauge_id":"g1","scope":"daily","limit_name":"requests",
                    "resets_at_ms":1893456000000,"message":"Daily limit",
                    "suggestions":[{"model":"deepseek-chat","label":"DeepSeek Chat","note":"free"}],
                    "credits":{"action":"use_credits"},"current_model":"gpt-5"}},
                "persisted_turn":{"row_ids":[1,2],"complete":true,"user_row_id":1,
                  "final_assistant_row_id":2,"submission_id":"sub-1"},
                "partial":true,"failure_reason":"usage_limit","warning":"heads up"}""",
            ),
        )
        val failure = r.failures.single()
        assertEquals("Usage limit reached", failure.error)
        assertFalse(failure.recoverable)
        val surface = requireNotNull(failure.errorSurface)
        assertEquals("provider", surface.layer)
        assertEquals("usage_limit", surface.code)
        assertFalse(surface.retryable)
        assertEquals("nous", surface.provider)
        assertEquals("gpt-5", surface.model)
        assertEquals(1893456000.0, surface.resetsAt)
        assertEquals("https://example.com/billing", surface.billingUrl)
        assertEquals("org-1", surface.orgId)
        val limit = requireNotNull(surface.usageLimit)
        assertEquals("g1", limit.gaugeId)
        assertEquals("daily", limit.scope)
        assertEquals("requests", limit.limitName)
        assertEquals(1893456000000L, limit.resetsAtMs)
        assertEquals("Daily limit", limit.message)
        assertEquals("gpt-5", limit.currentModel)
        assertEquals(
            listOf(GatewayUsageLimitSuggestion("deepseek-chat", "DeepSeek Chat", "free", "nous")),
            limit.suggestions,
        )
        assertEquals(GatewayUsageLimitCredits("use_credits"), limit.credits)
        val persisted = requireNotNull(failure.persistedTurn)
        assertEquals(listOf(1, 2), persisted.rowIds)
        assertTrue(persisted.complete)
        assertEquals(1, persisted.userRowId)
        assertEquals(2, persisted.finalAssistantRowId)
        assertEquals("sub-1", persisted.submissionId)
        assertEquals(true, failure.partial)
        assertEquals(null, failure.paused)
        assertEquals("usage_limit", failure.failureReason)
        assertEquals("heads up", failure.warning)
    }

    @Test
    fun `credits add action surfaces on usage limit`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj(
                """{"status":"error","error":"Out of credits",
                "error_surface":{"layer":"provider","code":"usage_limit","retryable":false,
                  "billing_url":"https://example.com/add-credits",
                  "usage_limit":{"gauge_id":"g2","scope":"all","limit_name":"credits",
                    "resets_at_ms":null,"message":"No credits left","suggestions":[],
                    "credits":{"action":"add_credits_and_keep_going"}}}}""",
            ),
        )
        val failure = r.failures.single()
        val limit = requireNotNull(failure.errorSurface?.usageLimit)
        assertEquals("add_credits_and_keep_going", limit.credits?.action)
        assertEquals("https://example.com/add-credits", failure.errorSurface?.billingUrl)
        assertNull(limit.resetsAtMs)
    }

    @Test
    fun `billing block complete parses typed billing failure`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj(
                """{"status":"error","error":"Billing declined",
                "billing":{"provider":"nous","provider_label":"Nous Portal","model":"gpt-5",
                  "billing_url":"https://example.com/billing","is_nous":true,
                  "message":"Card declined","unverified":false}}""",
            ),
        )
        val billing = requireNotNull(r.failures.single().billing)
        assertEquals("nous", billing.provider)
        assertEquals("Nous Portal", billing.providerLabel)
        assertEquals("gpt-5", billing.model)
        assertEquals("https://example.com/billing", billing.billingUrl)
        assertTrue(billing.isNous)
        assertEquals(false, billing.unverified)
        assertEquals("Card declined", billing.message)
    }

    @Test
    fun `persisted turn incomplete keeps failure retryable surface`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj(
                """{"status":"error","error":"provider dropped","recoverable":true,
                "error_surface":{"layer":"provider","code":"unavailable","retryable":true},
                "persisted_turn":{"row_ids":[],"complete":false}}""",
            ),
        )
        val failure = r.failures.single()
        assertTrue(failure.recoverable)
        assertEquals(true, failure.errorSurface?.retryable)
        assertEquals(false, failure.persistedTurn?.complete)
    }

    @Test
    fun `error event with surface routes structured failure and plain error`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "error",
            obj(
                """{"message":"rate limited","code":"usage_limit",
                "error_surface":{"layer":"provider","code":"usage_limit","retryable":true,
                  "usage_limit":{"gauge_id":"g3","scope":"daily","limit_name":"requests",
                    "resets_at_ms":null,"message":"Slow down","suggestions":[
                      {"model":"kimi","label":"Kimi","note":"included","provider":"moonshot"}]}}}""",
            ),
        )
        assertEquals(listOf("rate limited"), r.errors)
        val failure = r.failures.single()
        assertEquals("rate limited", failure.error)
        assertTrue(failure.recoverable)
        assertEquals(
            listOf(GatewayUsageLimitSuggestion("kimi", "Kimi", "included", "moonshot")),
            failure.errorSurface?.usageLimit?.suggestions,
        )
    }

    @Test
    fun `paused complete surfaces failure without error status`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj("""{"status":"complete","text":"working","paused":true}"""),
        )
        assertTrue(r.statusUpdates.isEmpty())
        val failure = r.failures.single()
        assertEquals(true, failure.paused)
    }

    @Test
    fun `already streamed interim seals without replaying text`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.delta", obj("""{"text":"candidate answer"}"""))
        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":true}"""),
        )

        assertEquals(listOf("candidate answer" to true), r.interimMessages)
        assertEquals(listOf("candidate answer"), r.textDeltas)
    }

    @Test
    fun `message complete suppresses exact intentional silence marker`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("message.complete", obj("""{"text":"[SILENT]"}"""))

        assertTrue(r.textDeltas.isEmpty())
        assertEquals(1, r.completes)
    }

    @Test
    fun `message delta suppresses exact intentional silence marker`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("message.delta", obj("""{"text":"NO_REPLY"}"""))
        mapper.onEvent("message.delta", obj("""{"text":"The profile said NO_REPLY for context."}"""))

        assertEquals(listOf("The profile said NO_REPLY for context."), r.textDeltas)
    }

    @Test
    fun `message interim already streamed seals without replaying text`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.delta", obj("""{"text":"candidate "}"""))
        mapper.onEvent(
            "message.interim",
            obj("""{"text":"candidate answer","already_streamed":true}"""),
        )
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate answer","response_previewed":true}"""),
        )

        assertEquals(listOf("candidate "), r.textDeltas)
        assertEquals(listOf("candidate answer" to true), r.interimMessages)
        assertEquals(1, r.completes)
    }

    @Test
    fun `message interim already streamed without text does not backfill previewed complete`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.delta", obj("""{"text":"candidate"}"""))
        mapper.onEvent("message.interim", obj("""{"already_streamed":true}"""))
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"candidate","response_previewed":true}"""),
        )

        assertEquals(listOf("candidate"), r.textDeltas)
        assertEquals(listOf("" to true), r.interimMessages)
        assertEquals(1, r.completes)
    }

    @Test
    fun `second message start signals turn boundary`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.start", null)
        assertEquals(0, r.turnCompletes)
        mapper.onEvent("message.start", null)
        assertEquals(1, r.turnCompletes)
        assertEquals(2, r.starts)
    }

    @Test
    fun `adjacent duplicate message starts are one boundary`() {
        val r = Recorder()
        val mapper = mapperWith(r, dedupeAdjacentMessageStarts = true)

        mapper.onEvent("message.start", null)
        mapper.onEvent("message.start", null)

        assertEquals(1, r.starts)
        assertEquals(0, r.turnCompletes)
    }

    @Test
    fun `events after turn end are ignored`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("message.complete", obj("""{"text":"done"}"""))
        mapper.onEvent("message.delta", obj("""{"text":"straggler"}"""))
        mapper.onEvent("error", obj("""{"message":"late"}"""))
        assertEquals(listOf("done"), r.textDeltas)
        assertEquals(1, r.completes)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun `error event surfaces message and ends turn`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("error", obj("""{"message":"model exploded"}"""))
        assertEquals(listOf("model exploded"), r.errors)
        assertTrue(r.submitRejections.isEmpty())
        assertTrue(mapper.turnEnded)
        assertEquals(0, r.completes)
    }

    @Test
    fun `session ownership error is an authoritative submit rejection`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        val message =
            "Session fresh-1 already has a live owner (webui, pid 42, running 0m). " +
                "Only one surface at a time may run a session, because a second one would reason from stale history."

        mapper.onEvent(
            "error",
            obj(
                """{"message":"Session fresh-1 already has a live owner (webui, pid 42, running 0m). Only one surface at a time may run a session, because a second one would reason from stale history."}""",
            ),
        )

        assertEquals(listOf(message), r.submitRejections)
        assertTrue(r.errors.isEmpty())
        assertTrue(mapper.turnEnded)
    }

    // --- Tools ---

    @Test
    fun `tool start and complete route by tool_id`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.start", obj("""{"tool_id":"t1","name":"execute_code"}"""))
        mapper.onEvent("tool.complete", obj("""{"tool_id":"t1","name":"execute_code","summary":"ran fine"}"""))
        assertEquals(listOf("t1" to "execute_code"), r.toolStarts)
        assertEquals(listOf("t1" to "ran fine"), r.toolDones)
    }

    @Test
    fun `tool cards retain live arguments and results for expansion`() {
        val verbose = Recorder()
        val verboseMapper = mapperWith(verbose)
        verboseMapper.onEvent(
            "tool.start",
            obj("""{"tool_id":"t1","name":"terminal","context":"echo fallback","args_text":"{\"command\":\"echo live\"}"}"""),
        )
        verboseMapper.onEvent(
            "tool.complete",
            obj("""{"tool_id":"t1","name":"terminal","summary":"finished","result_text":"live output"}"""),
        )

        assertEquals(listOf("t1" to "{\"command\":\"echo live\"}"), verbose.toolStartArgs)
        assertEquals(listOf("t1" to "live output"), verbose.toolDones)

        val standard = Recorder()
        val standardMapper = mapperWith(standard)
        standardMapper.onEvent(
            "tool.start",
            obj("""{"tool_id":"t2","name":"skill","context":"review repository"}"""),
        )
        standardMapper.onEvent(
            "tool.complete",
            obj("""{"tool_id":"t2","name":"skill","summary":"completed skill"}"""),
        )

        assertEquals(listOf("t2" to "review repository"), standard.toolStartArgs)
        assertEquals(listOf("t2" to "completed skill"), standard.toolDones)
    }

    @Test
    fun `structured tool arguments win over legacy previews`() {
        val recorder = Recorder()
        val mapper = mapperWith(recorder)
        mapper.onEvent(
            "tool.start",
            obj(
                """{"tool_id":"t3","name":"terminal","args":{"command":"echo live","timeout":30},"args_text":"stale","context":"older"}""",
            ),
        )

        assertEquals(
            listOf("t3" to "{\"command\":\"echo live\",\"timeout\":30}"),
            recorder.toolStartArgs,
        )
    }

    @Test
    fun `wrapped image generation start exposes the effective tool identity`() {
        val recorder = Recorder()
        val mapper = mapperWith(recorder)
        mapper.onEvent(
            "tool.start",
            obj(
                """{"tool_id":"img-1","name":"tool_call","args":{"name":"image_generate","arguments":{"prompt":"test","aspect_ratio":"landscape"}}}""",
            ),
        )

        assertEquals(listOf("img-1" to "image_generate"), recorder.toolStarts)
        assertEquals(
            listOf("img-1" to "{\"prompt\":\"test\",\"aspect_ratio\":\"landscape\"}"),
            recorder.toolStartArgs,
        )
    }

    @Test
    fun `tool complete with error routes to failed`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.start", obj("""{"tool_id":"t2","name":"web_search"}"""))
        mapper.onEvent("tool.complete", obj("""{"tool_id":"t2","name":"web_search","error":"timeout"}"""))
        assertEquals(listOf("t2" to "timeout"), r.toolFails)
        assertTrue(r.toolDones.isEmpty())
    }

    @Test
    fun `missing tool ids get synthesized and matched FIFO by name`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.start", obj("""{"name":"read_file"}"""))
        mapper.onEvent("tool.start", obj("""{"name":"read_file"}"""))
        mapper.onEvent("tool.complete", obj("""{"name":"read_file","summary":"first"}"""))
        mapper.onEvent("tool.complete", obj("""{"name":"read_file","summary":"second"}"""))
        assertEquals(2, r.toolStarts.size)
        val (firstId, secondId) = r.toolStarts.map { it.first }
        assertEquals(listOf(firstId to "first", secondId to "second"), r.toolDones)
    }

    @Test
    fun `tool complete with no id and no open start is dropped`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.complete", obj("""{"name":"mystery"}"""))
        assertTrue(r.toolDones.isEmpty())
        assertTrue(r.toolFails.isEmpty())
    }

    // --- tool.generating (args still being written) ---

    @Test
    fun `tool generating fires callback and its id is adopted through to complete`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.generating", obj("""{"name":"write_file"}"""))
        assertEquals(listOf<String?>("write_file"), r.toolGenerating)
        assertTrue(r.toolStarts.isEmpty())

        mapper.onEvent("tool.start", obj("""{"name":"write_file"}"""))
        mapper.onEvent("tool.complete", obj("""{"name":"write_file","summary":"wrote"}"""))
        val startId = r.toolStarts.single().first
        assertEquals(listOf(startId to "wrote"), r.toolDones)
    }

    @Test
    fun `generating pre-registrations are adopted FIFO per name`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.generating", obj("""{"name":"read_file"}"""))
        mapper.onEvent("tool.generating", obj("""{"name":"read_file"}"""))
        mapper.onEvent("tool.start", obj("""{"name":"read_file"}"""))
        mapper.onEvent("tool.start", obj("""{"name":"read_file"}"""))
        assertEquals(2, r.toolStarts.size)
        assertEquals(2, r.toolStarts.map { it.first }.distinct().size)

        mapper.onEvent("tool.complete", obj("""{"name":"read_file","summary":"first"}"""))
        mapper.onEvent("tool.complete", obj("""{"name":"read_file","summary":"second"}"""))
        // Completes match the started ids in start order — FIFO held end to end.
        assertEquals(r.toolStarts.map { it.first }, r.toolDones.map { it.first })
        assertEquals(listOf("first", "second"), r.toolDones.map { it.second })
    }

    @Test
    fun `server tool id wins over a pending generating pre-registration`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("tool.generating", obj("""{"name":"web_search"}"""))
        mapper.onEvent("tool.start", obj("""{"tool_id":"t9","name":"web_search"}"""))
        assertEquals(listOf("t9" to "web_search"), r.toolStarts)
        // The pre-registration was consumed — a later id-less start mints fresh.
        mapper.onEvent("tool.start", obj("""{"name":"web_search"}"""))
        assertTrue(r.toolStarts[1].first != "t9")
    }

    @Test
    fun `tool generating without a name still fires the callback`() {
        val r = Recorder()
        mapperWith(r).onEvent("tool.generating", obj("""{}"""))
        assertEquals(listOf<String?>(null), r.toolGenerating)
    }

    // --- Subagent lifecycle ---

    @Test
    fun `subagent lifecycle maps phases and fields`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "subagent.spawn_requested",
            obj("""{"goal":"research topic","task_index":1,"task_count":3,"subagent_id":"child-17","child_session_id":"session-17","parent_id":"parent-child","depth":2,"model":"hermes-4"}"""),
        )
        mapper.onEvent("subagent.start", obj("""{"goal":"research topic","task_index":1,"task_count":3,"subagent_id":"child-17"}"""))
        mapper.onEvent("subagent.thinking", obj("""{"goal":"research topic","task_index":1,"task_count":3,"text":"hmm"}"""))
        mapper.onEvent(
            "subagent.tool",
            obj("""{"goal":"research topic","task_index":1,"task_count":3,"tool_name":"web_search","tool_preview":"searching docs","text":"searching docs"}"""),
        )
        mapper.onEvent("subagent.progress", obj("""{"goal":"research topic","task_index":1,"task_count":3,"text":"halfway"}"""))
        mapper.onEvent(
            "subagent.complete",
            obj("""{"goal":"research topic","task_index":1,"task_count":3,"status":"completed","summary":"found it","duration_seconds":12.5}"""),
        )

        assertEquals(
            listOf(
                GatewaySubagentEvent.Phase.SPAWN_REQUESTED,
                GatewaySubagentEvent.Phase.START,
                GatewaySubagentEvent.Phase.THINKING,
                GatewaySubagentEvent.Phase.TOOL,
                GatewaySubagentEvent.Phase.PROGRESS,
                GatewaySubagentEvent.Phase.COMPLETE,
            ),
            r.subagentEvents.map { it.phase },
        )
        val spawn = r.subagentEvents[0]
        assertEquals("session-17", spawn.childSessionId)
        assertEquals("parent-child", spawn.parentId)
        assertEquals(2, spawn.depth)
        assertEquals("hermes-4", spawn.model)
        val start = r.subagentEvents[1]
        assertEquals(1, start.taskIndex)
        assertEquals(3, start.taskCount)
        assertEquals("research topic", start.goal)
        assertEquals("child-17", start.subagentId)
        assertEquals("hmm", r.subagentEvents[2].preview)
        val tool = r.subagentEvents[3]
        assertEquals("web_search", tool.toolName)
        assertEquals("searching docs", tool.preview)
        assertEquals("halfway", r.subagentEvents[4].preview)
        val complete = r.subagentEvents[5]
        assertEquals("completed", complete.status)
        assertEquals("found it", complete.summary)
        assertEquals(12.5, complete.durationSeconds!!, 0.001)
        assertFalse(mapper.turnEnded)
    }

    @Test
    fun `subagent payload defaults when older emitters omit fields`() {
        val r = Recorder()
        mapperWith(r).onEvent("subagent.start", obj("""{}"""))
        val event = r.subagentEvents.single()
        assertEquals(0, event.taskIndex)
        assertEquals(1, event.taskCount)
        assertEquals("", event.goal)
        assertNull(event.status)
        assertNull(event.toolName)
        assertNull(event.durationSeconds)
    }

    @Test
    fun `subagent events preserve delegation identity independently of child identity`() {
        val phases = listOf("spawn_requested", "start", "thinking", "tool", "progress", "complete")
        phases.forEach { phase ->
            val event = GatewayEventMapper.parseSubagentEvent(
                "subagent.$phase",
                obj("""{"delegation_id":"delegation-9","subagent_id":"child-17","child_session_id":"session-17"}"""),
            )!!
            assertEquals("delegation-9", event.delegationId)
            assertEquals("child-17", event.subagentId)
            assertEquals("session-17", event.childSessionId)
        }
    }

    @Test
    fun `older subagent emitters do not invent a delegation identity`() {
        val event = GatewayEventMapper.parseSubagentEvent(
            "subagent.complete",
            obj("""{"subagent_id":"child-17","task_index":0,"task_count":1}"""),
        )!!
        assertNull(event.delegationId)
    }

    // --- Usage translation (tui_gateway key names, not SSE names) ---

    @Test
    fun `gateway usage keys translate to UsageInfo`() {
        val usage = GatewayEventMapper.parseGatewayUsage(
            obj("""{"input":120,"output":45,"total":165,"model":"hermes-4"}"""),
        )
        assertEquals(120, usage?.resolvedInputTokens)
        assertEquals(45, usage?.resolvedOutputTokens)
        assertEquals(165, usage?.resolvedTotalTokens)
    }

    @Test
    fun `gateway usage falls back to prompt and completion keys`() {
        val usage = GatewayEventMapper.parseGatewayUsage(
            obj("""{"prompt":10,"completion":5}"""),
        )
        assertEquals(10, usage?.resolvedInputTokens)
        assertEquals(5, usage?.resolvedOutputTokens)
    }

    @Test
    fun `empty or missing usage maps to null`() {
        assertNull(GatewayEventMapper.parseGatewayUsage(null))
        assertNull(GatewayEventMapper.parseGatewayUsage(obj("""{"model":"x"}""")))
    }

    @Test
    fun `gateway usage lifts context window fields`() {
        val usage = GatewayEventMapper.parseGatewayUsage(
            obj("""{"input":120,"output":45,"total":165,"context_used":41200,"context_max":48000,"context_percent":86}"""),
        )
        assertEquals(41200, usage?.contextUsed)
        assertEquals(48000, usage?.contextMax)
        assertEquals(86, usage?.contextPercent)
        assertEquals(120, usage?.resolvedInputTokens)
    }

    @Test
    fun `context fields stay null when the compressor block is absent`() {
        val usage = GatewayEventMapper.parseGatewayUsage(obj("""{"input":1,"output":1,"total":2}"""))
        assertNull(usage?.contextUsed)
        assertNull(usage?.contextMax)
        assertNull(usage?.contextPercent)
    }

    @Test
    fun `message complete forwards usage`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "message.complete",
            obj("""{"text":"hi","usage":{"input":7,"output":3,"total":10}}"""),
        )
        assertEquals(7, r.usage?.resolvedInputTokens)
        assertEquals(3, r.usage?.resolvedOutputTokens)
    }

    // --- Interactive asks (structured GatewayAsk) ---

    @Test
    fun `clarify request maps to structured ask with request id and choices`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "clarify.request",
            obj("""{"request_id":"r1","question":"Which file?","choices":["a.txt","b.txt"]}"""),
        )
        val ask = r.interactions.single()
        assertEquals(GatewayAsk.Kind.CLARIFY, ask.kind)
        assertEquals("r1", ask.requestId)
        assertEquals("Which file?", ask.text)
        assertEquals(listOf("a.txt", "b.txt"), ask.choices)
        assertFalse(ask.multiSelect)
        assertNull(ask.envVar)
        assertEquals(0, ask.timeoutSeconds)
    }

    @Test
    fun `clarify request carries multi select only with bounded usable choices`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "clarify.request",
            obj(
                """{"request_id":"r1","question":"Where?","multi_select":true,"choices":""" +
                    """[" dev ","prod","dev","","stage","canary","extra"]}""",
            ),
        )

        val ask = r.interactions.single()
        assertTrue(ask.multiSelect)
        assertEquals(listOf("dev", "prod", "stage", "canary"), ask.choices)
        assertEquals(0, ask.timeoutSeconds)
    }

    @Test
    fun `clarify ignores malformed multi select and consumes additive timeout metadata`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "clarify.request",
            obj("""{"request_id":"r1","multi_select":true,"choices":null,"timeout_seconds":42}"""),
        )
        mapper.onEvent(
            "clarify.request",
            obj("""{"request_id":"r2","multi_select":false,"choices":["a"]}"""),
        )

        assertFalse(r.interactions[0].multiSelect)
        assertEquals(42, r.interactions[0].timeoutSeconds)
        assertFalse(r.interactions[1].multiSelect)
    }

    @Test
    fun `clarify request without choices maps null choices`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "clarify.request",
            obj("""{"request_id":"r1","question":"Why?","choices":null}"""),
        )
        assertNull(r.interactions.single().choices)
    }

    @Test
    fun `approval request has no request id by contract`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj("""{"command":"rm -rf build","description":"clean the build tree"}"""),
        )
        val ask = r.interactions.single()
        assertEquals(GatewayAsk.Kind.APPROVAL, ask.kind)
        assertNull(ask.requestId)
        assertEquals("rm -rf build — clean the build tree", ask.text)
        // Session-scoped — no countdown.
        assertEquals(0, ask.timeoutSeconds)
    }

    @Test
    fun `approval request preserves safe choices and smart deny context`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj(
                """{"command":"deploy","choices":["once","session","always","deny","view","once"],"smart_denied":true}""",
            ),
        )
        val ask = r.interactions.single()
        assertEquals(listOf("once", "session", "always", "deny"), ask.choices)
        assertTrue(ask.smartDenied)
    }

    @Test
    fun `approval request removes explicitly forbidden persistent scopes`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj(
                """{"command":"<write to AGENTS.md>","choices":["once","session","always","deny"],"allow_session":false,"allow_permanent":false}""",
            ),
        )

        assertEquals(listOf("once", "deny"), r.interactions.single().choices)
    }

    @Test
    fun `approval request retains session while permanent scope is forbidden`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj(
                """{"command":"guarded command","choices":["once","session","always","deny"],"allow_session":true,"allow_permanent":false}""",
            ),
        )

        assertEquals(listOf("once", "session", "deny"), r.interactions.single().choices)
    }

    @Test
    fun `tool output risk maps deterministic non-low metadata only`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "tool.output_risk",
            obj(
                """{"tool_id":"t1","name":"browser","risk":"HIGH","findings":["prompt injection","prompt injection"," sensitive data "],"redacted":true}""",
            ),
        )
        mapper.onEvent(
            "tool.output_risk",
            obj("""{"tool_id":"t2","name":"read_file","risk":"low","findings":["safe"]}"""),
        )
        mapper.onEvent("tool.output_risk", obj("""{"name":"browser","risk":"critical"}"""))

        val risk = r.toolOutputRisks.single()
        assertEquals("t1", risk.toolCallId)
        assertEquals("browser", risk.toolName)
        assertEquals("high", risk.risk)
        assertEquals(listOf("prompt injection", "sensitive data"), risk.findings)
        assertTrue(risk.redacted)
    }

    @Test
    fun `approval request honors future explicit timeout metadata`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj("""{"command":"ls","timeout_seconds":45}"""),
        )
        assertEquals(45, r.interactions.single().timeoutSeconds)
    }

    @Test
    fun `approval request ignores a stray request id`() {
        // Upstream approvals correlate per-session; even if some build sends
        // a request_id it must not be adopted (approval.respond has no slot for it).
        val r = Recorder()
        mapperWith(r).onEvent(
            "approval.request",
            obj("""{"command":"ls","request_id":"bogus"}"""),
        )
        assertNull(r.interactions.single().requestId)
    }

    @Test
    fun `sudo and secret requests carry request ids and timeouts`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("sudo.request", obj("""{"request_id":"r2"}"""))
        mapper.onEvent("secret.request", obj("""{"request_id":"r3","env_var":"API_KEY","prompt":"Enter API key"}"""))
        assertEquals(2, r.interactions.size)

        val sudo = r.interactions[0]
        assertEquals(GatewayAsk.Kind.SUDO, sudo.kind)
        assertEquals("r2", sudo.requestId)
        assertEquals(120, sudo.timeoutSeconds)

        val secret = r.interactions[1]
        assertEquals(GatewayAsk.Kind.SECRET, secret.kind)
        assertEquals("r3", secret.requestId)
        assertEquals("Enter API key", secret.text)
        assertEquals("API_KEY", secret.envVar)
        assertEquals(300, secret.timeoutSeconds)
    }

    @Test
    fun `interaction expiry events preserve correlation contract`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("clarify.expire", obj("""{"request_id":"r1"}"""))
        mapper.onEvent("sudo.expire", obj("""{"request_id":"r2"}"""))
        mapper.onEvent("secret.expire", obj("""{"request_id":"r3"}"""))
        mapper.onEvent("approval.expire", obj("""{"request_id":"ignored"}"""))

        assertEquals(
            listOf(
                GatewayAsk.Kind.CLARIFY,
                GatewayAsk.Kind.SUDO,
                GatewayAsk.Kind.SECRET,
                GatewayAsk.Kind.APPROVAL,
            ),
            r.interactionExpiries.map { it.kind },
        )
        assertEquals(listOf("r1", "r2", "r3", null), r.interactionExpiries.map { it.requestId })
    }

    @Test
    fun `duplicate request and later turn activity keep decision pending`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        val request = obj("""{"request_id":"r1","question":"Choose","choices":["A","B"]}""")

        mapper.onEvent("clarify.request", request)
        mapper.onEvent("clarify.request", request)
        mapper.onEvent("message.delta", obj("""{"text":"Continuing"}"""))
        mapper.onEvent("tool.complete", obj("""{"tool_id":"other","name":"read_file"}"""))
        mapper.onEvent("message.complete", obj("""{"text":"Continuing"}"""))

        assertEquals(1, r.interactions.size)
        assertEquals(r.interactions.single(), mapper.currentInteraction)
        assertFalse(mapper.turnEnded)

        mapper.onEvent("clarify.expire", obj("""{"request_id":"r1"}"""))
        assertNull(mapper.currentInteraction)
        assertEquals(GatewayAskExpiry(GatewayAsk.Kind.CLARIFY, "r1"), r.interactionExpiries.single())
        assertTrue(mapper.turnEnded)
    }

    @Test
    fun `terminal read request is renderer plumbing not an actionable interaction`() {
        val r = Recorder()
        mapperWith(r).onEvent(
            "terminal.read.request",
            obj("""{"request_id":"terminal-1","start":0,"count":20}"""),
        )

        assertTrue(r.interactions.isEmpty())
    }

    @Test
    fun `moa progress uses one transient slot and transitions to aggregating`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent("moa.progress", obj("""{"refs_done":2,"refs_total":3,"label":"advisor-b"}"""))
        mapper.onEvent("moa.phase", obj("""{"phase":"aggregator","refs_done":3,"refs_total":3}"""))

        assertEquals(
            listOf(
                GatewayEventMapper.MOA_STATUS_KIND to "MoA: 2/3 advisors complete",
                GatewayEventMapper.MOA_STATUS_KIND to "MoA: aggregating…",
            ),
            r.statusUpdates,
        )
    }

    @Test
    fun `legacy moa aggregating maps to the same transient phase`() {
        val r = Recorder()
        mapperWith(r).onEvent("moa.aggregating", obj("""{"aggregator":"local:aggregate"}"""))

        assertEquals(
            GatewayEventMapper.MOA_STATUS_KIND to "MoA: aggregating…",
            r.statusUpdates.single(),
        )
    }

    @Test
    fun `moa references retain safe blocks and neutralize failure sentinels`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "moa.reference",
            obj("""{"index":2,"count":3,"label":"advisor-b","text":"Useful second opinion"}"""),
        )
        mapper.onEvent(
            "moa.reference",
            obj("""{"index":1,"count":3,"label":"advisor-a","text":" [failed: private provider detail]"}"""),
        )
        mapper.onEvent(
            "moa.reference",
            obj("""{"index":3,"count":3,"label":"advisor-c","text":"[skipped: interrupted by user]"}"""),
        )

        assertEquals(
            listOf(
                GatewayMoaReference(2, 3, "advisor-b", "Useful second opinion"),
                GatewayMoaReference(1, 3, "advisor-a", "", available = false),
                GatewayMoaReference(3, 3, "advisor-c", "", available = false),
            ),
            r.moaReferences,
        )
        assertTrue(r.moaReferences.filterNot { it.available }.all { it.text.isEmpty() })
    }

    @Test
    fun `all failed moa references surface only neutral unavailable state`() {
        val r = Recorder()
        val mapper = mapperWith(r)

        mapper.onEvent(
            "moa.reference",
            obj("""{"index":1,"count":2,"label":"advisor-a","text":"[failed: secret detail]"}"""),
        )
        mapper.onEvent(
            "moa.reference",
            obj("""{"index":2,"count":2,"label":"advisor-b","text":"[skipped: recursive preset]"}"""),
        )

        assertEquals(listOf(1, 2), r.moaReferences.mapNotNull { it.index })
        assertTrue(r.moaReferences.all { !it.available && it.text.isEmpty() })
    }

    @Test
    fun `message output clears active moa status`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("moa.progress", obj("""{"refs_done":1,"refs_total":2}"""))
        mapper.onEvent("message.delta", obj("""{"text":"Final answer"}"""))

        assertEquals(listOf(GatewayEventMapper.MOA_STATUS_KIND), r.statusClears)
    }

    // --- Forward compat ---

    @Test
    fun `unknown event types are silently ignored`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent("hologram.delta", obj("""{"text":"future"}"""))
        mapper.onEvent("session.info", obj("""{"model":"x"}"""))
        mapper.onEvent("status.update", obj("""{"kind":"busy"}"""))
        mapper.onEvent("tool.progress", obj("""{"name":"write_file","preview":"..."}"""))
        assertTrue(r.textDeltas.isEmpty())
        assertTrue(r.thinkingDeltas.isEmpty())
        assertTrue(r.errors.isEmpty())
        assertTrue(r.subagentEvents.isEmpty())
        assertTrue(r.toolGenerating.isEmpty())
        assertFalse(mapper.turnEnded)
    }

    @Test
    fun `null payloads do not crash`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        listOf(
            "reasoning.delta", "thinking.delta", "message.delta", "message.interim", "message.start",
            "message.complete", "error", "clarify.request", "approval.request",
            "sudo.request", "secret.request", "reasoning.available",
            "clarify.expire", "sudo.expire", "secret.expire", "approval.expire",
            "tool.generating", "subagent.spawn_requested", "subagent.start", "subagent.thinking",
            "subagent.tool", "subagent.progress", "subagent.complete",
            "tool.output_risk", "moa.reference", "moa.progress", "moa.phase", "moa.aggregating",
        ).forEach { type ->
            // message.complete/error end the turn; use a fresh mapper for each
            mapperWith(Recorder()).onEvent(type, null)
        }
        // tool events with null payload on a shared mapper
        mapper.onEvent("tool.start", null)
        mapper.onEvent("tool.complete", null)
    }

    // --- PLAN A2: todo.updated + tool.complete merged todos ---

    @Test
    fun `todo updated frame parses items with text fallback and status normalization`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "todo.updated",
            obj(
                """{"todos":[
                  {"id":"t1","content":"first task","status":"in_progress","parent":"p1"},
                  {"id":"t2","text":"second task","status":"completed"},
                  {"id":" t3 ","text":"third task","status":"weird"},
                  {"text":"  ","content":"fourth task"},
                  "not-an-object"
                ],"revision":7,"unknown_key":"ignored"}""",
            ),
        )
        val state = r.todoStates.single()
        assertEquals(7, state.revision)
        assertEquals(
            listOf(
                GatewayTodo(id = "t1", text = "first task", status = "in_progress", parent = "p1"),
                GatewayTodo(id = "t2", text = "second task", status = "completed"),
                GatewayTodo(id = "t3", text = "third task", status = "pending"),
                GatewayTodo(id = null, text = "fourth task", status = "pending"),
            ),
            state.todos,
        )
        assertEquals(1, state.completedCount)
    }

    @Test
    fun `todo updated ignores malformed payloads and unused store marker`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        // Server's unused-store marker: empty list at revision 0.
        mapper.onEvent("todo.updated", obj("""{"todos":[],"revision":0}"""))
        // Missing or unparseable revision.
        mapper.onEvent("todo.updated", obj("""{"todos":[{"text":"x"}]}"""))
        mapper.onEvent("todo.updated", obj("""{"todos":[{"text":"x"}],"revision":"soon"}"""))
        // Negative revision and non-array todos.
        mapper.onEvent("todo.updated", obj("""{"todos":[{"text":"x"}],"revision":-1}"""))
        mapper.onEvent("todo.updated", obj("""{"todos":{},"revision":1}"""))
        // Null payload.
        mapper.onEvent("todo.updated", null)
        assertTrue(r.todoStates.isEmpty())
        // A real clear: empty list at revision >= 1 still parses.
        mapper.onEvent("todo.updated", obj("""{"todos":[],"revision":3}"""))
        assertEquals(3, r.todoStates.single().revision)
        assertTrue(r.todoStates.single().todos.isEmpty())
    }

    @Test
    fun `tool complete merges its todos even without a resolvable tool id`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "tool.complete",
            obj(
                """{"tool_id":"todo-1","name":"todo","todos":[
                  {"id":"t1","content":"task one","status":"pending"}
                ],"revision":2}""",
            ),
        )
        val state = r.todoStates.single()
        assertEquals(2, state.revision)
        assertEquals(
            listOf(GatewayTodo(id = "t1", text = "task one", status = "pending")),
            state.todos,
        )
        // No todos on the frame: no todo callback (tool lifecycle untouched).
        mapper.onEvent("tool.complete", obj("""{"tool_id":"todo-2","name":"todo"}"""))
        assertEquals(1, r.todoStates.size)
        assertEquals(listOf("todo-1" to null, "todo-2" to null), r.toolDones)
    }

    @Test
    fun `parseTodoState seeds the snapshot todo_state shape`() {
        // Snapshot/resume results carry todo_state with the same todos/revision
        // shape; applySessionResultInfo seeds from it via this parser.
        val parsed = GatewayEventMapper.parseTodoState(
            obj("""{"todos":[{"content":"seeded","status":"in_progress"}],"revision":5}"""),
        )
        assertEquals(5, parsed?.revision)
        assertEquals("seeded", parsed?.todos?.single()?.text)
        assertNull(GatewayEventMapper.parseTodoState(null))
        assertNull(GatewayEventMapper.parseTodoState(obj("""{"todos":[],"revision":0}""")))
        assertNull(GatewayEventMapper.parseTodoState(obj("""{"revision":2}""")))
    }

    @Test
    fun `session control update maps the full snapshot`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "session.control.update",
            obj(
                """{"control":{"goal":{"title":"Ship it","status":"active","turns_used":3,"max_turns":10,""" +
                    """"contract":{"outcome":"done"},"subgoals":["write tests","ship"],"wait_barrier":{"type":"until","until_at":1.5}},""" +
                    """"loop":{"prompt":"check CI","status":"active","mode":"interval","interval_seconds":60.0,""" +
                    """"current_delay":60.0,"times":-1,"until":"","max_ticks":0,"ticks_fired":2,"created_at":1.0,""" +
                    """"last_fired_at":2.0,"next_due_at":3.0,"awaiting_response":false,"deferred_by_goal":true},""" +
                    """"heartbeat":{"prompt":"ping","status":"paused","interval_seconds":30,"created_at":1.0,"last_fired_at":2.0,"fire_count":4},""" +
                    """"revision":"abc123","updated_at":9.0}}""",
            ),
        )
        val snapshot = r.sessionControls.single()
        assertEquals("abc123", snapshot.revision)
        val goal = snapshot.goal
        assertEquals("Ship it", goal?.title)
        assertEquals(listOf("write tests", "ship"), goal?.subgoals)
        assertEquals("done", goal?.contractOutcome)
        assertEquals("until", goal?.waitBarrierType)
        assertEquals(true, snapshot.loop?.deferredByGoal)
        assertEquals(2, snapshot.loop?.ticksFired)
        assertEquals(4, snapshot.heartbeat?.fireCount)
        assertEquals(9.0, snapshot.updatedAt, 0.0)
        assertTrue(snapshot.hasAnyControl)
    }

    @Test
    fun `session control parse tolerates empty and malformed shapes`() {
        // Cleared state: revision "" with no sections — a real snapshot the
        // VM collapses to null (mergeSessionControl), not a parse failure.
        val cleared = GatewayEventMapper.parseSessionControlSnapshot(
            obj("""{"goal":null,"loop":null,"heartbeat":null,"revision":"","updated_at":0.0}"""),
        )
        assertEquals("", cleared?.revision)
        assertFalse(cleared!!.hasAnyControl)
        // No recognizable keys at all: callers keep the previous state.
        assertNull(GatewayEventMapper.parseSessionControlSnapshot(obj("""{"nope":1}""")))
        assertNull(GatewayEventMapper.parseSessionControlSnapshot(null))
        // A malformed goal section (no title) drops only that section.
        val partial = GatewayEventMapper.parseSessionControlSnapshot(
            obj("""{"goal":{"status":"active"},"heartbeat":{"prompt":"p","status":"active","interval_seconds":5,"created_at":0.0,"last_fired_at":0.0,"fire_count":1},"revision":"r1"}"""),
        )
        assertNull(partial?.goal)
        assertEquals("p", partial?.heartbeat?.prompt)
    }

    @Test
    fun `free tier challenge event and status parse`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "free_tier.challenge",
            obj("""{"type":"browser","url":"https://example.test/challenge","required":true,"expires_in":600,"message":"check","attempt":3}"""),
        )
        assertEquals(1, r.freeTierChallenges.size)
        val ch = r.freeTierChallenges.single()
        assertEquals("https://example.test/challenge", ch.url)
        assertTrue(ch.required)
        assertEquals(600, ch.expiresIn)
        assertEquals("check", ch.message)
        assertEquals(3, ch.attempt)

        // Same object nested in a free_tier.status result (late-connect path).
        val status = GatewayEventMapper.parseFreeTierStatus(
            obj("""{"has_guest":true,"enabled":true,"available":true,"notice_pending":false,"model":"m","label":"Free","challenge":{"type":"browser","url":"https://example.test/c2","required":false,"expires_in":60,"message":"","attempt":1}}"""),
        )
        assertEquals(true, status?.hasGuest)
        assertEquals("https://example.test/c2", status?.challenge?.url)
        assertEquals(false, status?.challenge?.required)
        assertNull(status?.error)
    }

    @Test
    fun `free tier challenge parse tolerates malformed shapes`() {
        assertNull(GatewayEventMapper.parseFreeTierChallenge(null))
        assertNull(GatewayEventMapper.parseFreeTierChallenge(obj("""{"required":true}""")))
        assertNull(GatewayEventMapper.parseFreeTierChallenge(obj("""{"url":"  "}""")))
        // Defaults: missing optional fields become empty/zero, required=false
        // is carried faithfully (the hidden-probe discriminator).
        val minimal = GatewayEventMapper.parseFreeTierChallenge(obj("""{"url":"https://example.test/x"}"""))
        assertEquals(false, minimal?.required)
        assertEquals(0, minimal?.expiresIn)
        assertEquals("", minimal?.message)
        assertEquals(0, minimal?.attempt)
    }

    @Test
    fun `billing step up verification event parses url and code`() {
        val r = Recorder()
        val mapper = mapperWith(r)
        mapper.onEvent(
            "billing.step_up.verification",
            obj("""{"verification_url":"https://example.test/device","user_code":"ABCD-1234"}"""),
        )
        assertEquals(1, r.billingStepUps.size)
        val v = r.billingStepUps.single()
        assertEquals("https://example.test/device", v.verificationUrl)
        assertEquals("ABCD-1234", v.userCode)
        // Either part missing → no callback (can't show a half-built flow).
        mapper.onEvent("billing.step_up.verification", obj("""{"verification_url":"https://example.test/d"}"""))
        mapper.onEvent("billing.step_up.verification", obj("""{"user_code":"X"}"""))
        assertEquals(1, r.billingStepUps.size)
        assertNull(GatewayEventMapper.parseBillingStepUpVerification(null))
    }

    // ---------------------------------------------------------------------
    // Phase E: planGatewayReplayWindow grading
    // ---------------------------------------------------------------------

    private fun plan(window: String?, seq: Long = 5L, epoch: String? = "e1") =
        GatewayEventMapper.planGatewayReplayWindow(
            window = window?.let(::obj),
            currentSeq = seq,
            currentEpoch = epoch,
        )

    @Test
    fun `replay plan keeps cursor for missing window`() {
        assertEquals(GatewayReplayWindowPlan.KeepCursor, plan(null))
    }

    @Test
    fun `replay plan drops cursor only for not_found error`() {
        assertEquals(
            GatewayReplayWindowPlan.DropCursor,
            plan("""{"error":"not_found"}"""),
        )
        // Any other non-blank error keeps the cursor (retry next reconnect).
        assertEquals(
            GatewayReplayWindowPlan.KeepCursor,
            plan("""{"error":"temporarily_unavailable"}"""),
        )
        assertEquals(
            GatewayReplayWindowPlan.KeepCursor,
            plan("""{"error":"snapshot_expired"}"""),
        )
        // Blank error string is not an error.
        val blank = plan("""{"error":"  ","events":[]}""") as GatewayReplayWindowPlan.Dispatch
        assertEquals(5L, blank.advanceToSeq)
    }

    @Test
    fun `replay plan snapshot required beats truncated`() {
        assertEquals(
            GatewayReplayWindowPlan.SnapshotRequired,
            plan("""{"snapshot_required":true,"truncated":true,"latest_seq":99}"""),
        )
    }

    @Test
    fun `replay plan truncated skips to max cursor`() {
        val skip = plan(
            """{"truncated":true,"latest_seq":20,"last_sequence":30,"replay_epoch":"e2"}""",
        ) as GatewayReplayWindowPlan.SkipTo
        assertEquals(30L, skip.targetSeq)
        assertEquals("e2", skip.epoch)
        // Falls back to `epoch` key and never moves the cursor backwards.
        val back = plan("""{"truncated":true,"latest_seq":3,"epoch":"e3"}""") as GatewayReplayWindowPlan.SkipTo
        assertEquals(5L, back.targetSeq)
        assertEquals("e3", back.epoch)
    }

    @Test
    fun `replay plan dispatch filters stale sorts and advances`() {
        val dispatch = plan(
            """
            {"replay_epoch":"e1","events":[
              {"type":"message.delta","seq":7},
              {"type":"message.start","seq":6},
              {"type":"message.delta","seq":4},
              {"type":"message.complete","seq":8}
            ]}
            """.trimIndent(),
        ) as GatewayReplayWindowPlan.Dispatch
        assertEquals(listOf(6L, 7L, 8L), dispatch.frames.map { it["seq"]!!.toString().toLong() })
        assertEquals(8L, dispatch.advanceToSeq)
        assertEquals("e1", dispatch.epoch)
        assertNull(dispatch.lastSequence)
    }

    @Test
    fun `replay plan dispatch empty window advances to last_sequence`() {
        val dispatch = plan(
            """{"events":[],"last_sequence":12}""",
        ) as GatewayReplayWindowPlan.Dispatch
        assertTrue(dispatch.frames.isEmpty())
        assertEquals(12L, dispatch.advanceToSeq)
        assertEquals(12L, dispatch.lastSequence)
    }

    @Test
    fun `replay plan dispatch epoch precedence window then frame`() {
        val windowEpoch = plan(
            """{"replay_epoch":"win","epoch":"alt","events":[{"type":"message.delta","seq":9,"replay_epoch":"frame"}]}""",
        ) as GatewayReplayWindowPlan.Dispatch
        assertEquals("win", windowEpoch.epoch)
        val frameEpoch = plan(
            """{"events":[{"type":"message.delta","seq":9,"replay_epoch":"frame"}]}""",
        ) as GatewayReplayWindowPlan.Dispatch
        assertEquals("frame", frameEpoch.epoch)
    }

    @Test
    fun `replay plan dispatch keeps frameless advancing on null seq`() {
        // A frame without seq is always fresh (server-sent catch-up frames
        // may omit seq on legacy windows); frames with seq are gated.
        val dispatch = plan(
            """{"events":[{"type":"message.delta"},{"type":"message.start","seq":6}]}""",
        ) as GatewayReplayWindowPlan.Dispatch
        assertEquals(2, dispatch.frames.size)
        assertEquals(6L, dispatch.advanceToSeq)
    }
}
