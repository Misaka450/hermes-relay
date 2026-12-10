package com.hermesandroid.relay.viewmodel

import com.hermesandroid.relay.diagnostics.DiagnosticCategory
import com.hermesandroid.relay.diagnostics.DiagnosticSeverity
import com.hermesandroid.relay.diagnostics.DiagnosticsLog
import com.hermesandroid.relay.network.upstream.GatewayBillingStepUpVerification
import com.hermesandroid.relay.network.upstream.GatewayErrorSurface
import com.hermesandroid.relay.network.upstream.GatewayFreeTierChallenge
import com.hermesandroid.relay.network.upstream.GatewayVerificationRequest
import com.hermesandroid.relay.network.upstream.GatewayGoalSnapshot
import com.hermesandroid.relay.network.upstream.GatewaySessionControlSnapshot
import com.hermesandroid.relay.network.upstream.GatewayPersistedTurn
import com.hermesandroid.relay.network.upstream.GatewayTodo
import com.hermesandroid.relay.network.upstream.GatewayTodoState
import com.hermesandroid.relay.network.upstream.GatewayTurnFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFailureStateTest {
    private val failure = ChatFailureNotice(
        sessionId = "session-a",
        turnId = "turn-a",
        rawError = "provider failed",
        route = ChatFailureRoute.GATEWAY,
    )

    @Test
    fun `failure is visible only in its owning session`() {
        assertEquals(failure, scopedChatFailure(failure, "session-a"))
        assertNull(scopedChatFailure(failure, "session-b"))
        assertNull(scopedChatFailure(failure, null))
    }

    @Test
    fun `draft failure stays scoped to the draft`() {
        val draft = failure.copy(sessionId = null)
        assertEquals(draft, scopedChatFailure(draft, null))
        assertNull(scopedChatFailure(draft, "created-session"))
    }

    @Test
    fun `history load failure is distinguishable from a failed turn`() {
        // #809: publishHistoryLoadFailure stamps turnId "history-<id>" and
        // must stay recoverable so the panel can offer a retry that
        // re-opens the conversation instead of re-sending a message.
        val historyFailure = failure.copy(turnId = "history-session-a", recoverable = true)
        assertTrue(isHistoryLoadFailureNotice(historyFailure))
        assertFalse(isHistoryLoadFailureNotice(failure))
    }

    private fun turnFailure(
        retryable: Boolean = true,
        persistedComplete: Boolean? = null,
        paused: Boolean? = null,
    ) = GatewayTurnFailure(
        error = "provider failed",
        recoverable = retryable,
        errorSurface = GatewayErrorSurface(
            layer = "provider",
            code = "unavailable",
            retryable = retryable,
        ),
        persistedTurn = persistedComplete?.let {
            GatewayPersistedTurn(complete = it)
        },
        paused = paused,
    )

    @Test
    fun `retryable surface without persisted complete allows retry`() {
        assertTrue(isTurnFailureRetryable(turnFailure(retryable = true)))
        assertTrue(
            isTurnFailureRetryable(turnFailure(retryable = true, persistedComplete = false)),
        )
    }

    @Test
    fun `persisted complete blocks retry even when surface is retryable`() {
        // Retrying a durably persisted turn would double-deliver the user
        // message — the mutual exclusion is the whole point of the gate.
        assertFalse(
            isTurnFailureRetryable(turnFailure(retryable = true, persistedComplete = true)),
        )
    }

    @Test
    fun `non retryable surface never allows retry`() {
        assertFalse(isTurnFailureRetryable(turnFailure(retryable = false)))
        assertFalse(
            isTurnFailureRetryable(turnFailure(retryable = false, persistedComplete = false)),
        )
    }

    @Test
    fun `paused failure never allows retry`() {
        assertFalse(
            isTurnFailureRetryable(turnFailure(retryable = true, paused = true)),
        )
    }

    @Test
    fun `structured failure records reviewable redacted route identity`() {
        DiagnosticsLog.clear()
        recordChatFailureDiagnostic(
            failure.copy(
                rawError = "HTTP 404 from endpoint api_key=secret-value",
                model = "agnes-2",
                provider = "openrouter",
            ),
            liveSessionId = "live-a",
        )

        val entry = DiagnosticsLog.recent(setOf(DiagnosticCategory.Session), 1).single()
        assertEquals(DiagnosticSeverity.Error, entry.severity)
        assertEquals("gateway", entry.endpointRole)
        assertTrue(entry.detail.orEmpty().contains("model=agnes-2"))
        assertTrue(entry.detail.orEmpty().contains("provider=openrouter"))
        assertTrue(entry.detail.orEmpty().contains("stored_session=session-a"))
        assertTrue(entry.detail.orEmpty().contains("live_session=live-a"))
        assertTrue(entry.detail.orEmpty().contains("HTTP 404"))
        assertFalse(entry.detail.orEmpty().contains("secret-value"))
    }

    // PLAN A2: monotonic todo snapshot merge (revision guard).

    private fun todoState(revision: Int) = GatewayTodoState(
        todos = listOf(
            GatewayTodo(id = "t1", text = "task", status = GatewayTodo.STATUS_PENDING),
        ),
        revision = revision,
    )

    @Test
    fun `todo merge accepts first and newer revisions`() {
        val seeded = todoState(2)
        assertEquals(seeded, mergeTodoState(null, seeded))
        val newer = todoState(5)
        assertEquals(newer, mergeTodoState(seeded, newer))
    }

    @Test
    fun `todo merge drops late frames with older revision`() {
        val current = todoState(5)
        assertEquals(current, mergeTodoState(current, todoState(3)))
        assertEquals(current, mergeTodoState(current, todoState(0)))
    }

    @Test
    fun `todo merge re-applies equal revision idempotently`() {
        // tool.complete and the following todo.updated carry the same snapshot.
        val current = todoState(4)
        assertEquals(current, mergeTodoState(current, todoState(4)))
    }

    @Test
    fun `todo merge clears on null and next frame wins after clear`() {
        assertNull(mergeTodoState(todoState(9), null))
        val afterClear = todoState(1)
        assertEquals(afterClear, mergeTodoState(null, afterClear))
        assertNull(mergeTodoState(null, null))
    }

    private fun controlSnapshot(revision: String) = GatewaySessionControlSnapshot(
        goal = GatewayGoalSnapshot(title = "Ship it", status = "active", turnsUsed = 1, maxTurns = 5),
        revision = revision,
    )

    @Test
    fun `session control merge accepts first snapshot and new hashes`() {
        val seeded = controlSnapshot("aaa")
        assertEquals(seeded, mergeSessionControl(null, seeded))
        val newer = controlSnapshot("bbb")
        assertEquals(newer, mergeSessionControl(seeded, newer))
    }

    @Test
    fun `session control merge keeps current on equal hash`() {
        // Seed read racing the first update frame repeats the same state.
        val current = controlSnapshot("aaa")
        assertEquals(current, mergeSessionControl(current, controlSnapshot("aaa")))
    }

    @Test
    fun `session control merge collapses cleared snapshot to null`() {
        val cleared = GatewaySessionControlSnapshot(revision = "")
        assertNull(mergeSessionControl(controlSnapshot("aaa"), cleared))
        assertNull(mergeSessionControl(null, cleared))
        assertNull(mergeSessionControl(controlSnapshot("aaa"), null))
        assertNull(mergeSessionControl(null, null))
    }

    private fun challenge(
        url: String = "https://example.test/c",
        required: Boolean = true,
        attempt: Int = 1,
    ) = GatewayFreeTierChallenge(
        url = url,
        required = required,
        expiresIn = 600,
        message = "",
        attempt = attempt,
    )

    private fun billingRequest() = GatewayVerificationRequest.BillingStepUp(
        verification = GatewayBillingStepUpVerification(
            verificationUrl = "https://example.test/device",
            userCode = "ABCD-1234",
        ),
        requestedAtMs = 42L,
    )

    @Test
    fun `verification merge surfaces required challenge`() {
        val merged = mergeVerificationRequest(null, null, challenge(), nowMs = 100L)
        assertEquals(
            GatewayVerificationRequest.FreeTier(challenge(), receivedAtMs = 100L),
            merged,
        )
    }

    @Test
    fun `verification merge never surfaces hidden metering probe`() {
        val probe = challenge(required = false)
        assertNull(mergeVerificationRequest(null, null, probe, nowMs = 100L))
        val billing = billingRequest()
        assertEquals(
            billing,
            mergeVerificationRequest(billing, null, probe, nowMs = 100L),
        )
    }

    @Test
    fun `verification merge challenge outranks and restores held billing`() {
        val billing = billingRequest()
        // Challenge arrives while a step-up is showing: challenge wins.
        val shown = mergeVerificationRequest(billing, null, challenge(), nowMs = 100L)
        assertTrue(shown is GatewayVerificationRequest.FreeTier)
        // Challenge clears: held step-up is restored.
        val restored = mergeVerificationRequest(shown, billing, null, nowMs = 200L)
        assertEquals(billing, restored)
        // No held step-up → clears to null.
        assertNull(mergeVerificationRequest(shown, null, null, nowMs = 200L))
        // Clearing with no challenge showing leaves a step-up untouched.
        assertEquals(billing, mergeVerificationRequest(billing, null, null, nowMs = 200L))
    }

    @Test
    fun `verification merge dedupes same challenge`() {
        val first = GatewayVerificationRequest.FreeTier(challenge(), receivedAtMs = 100L)
        // Re-report (reconnect seed) of the same url+attempt keeps the
        // original receipt time rather than resetting the sheet.
        assertEquals(
            first,
            mergeVerificationRequest(first, null, challenge(), nowMs = 999L),
        )
    }
}
