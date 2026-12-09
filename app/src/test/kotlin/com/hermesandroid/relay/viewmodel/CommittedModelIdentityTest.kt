package com.hermesandroid.relay.viewmodel

import com.hermesandroid.relay.network.upstream.GatewayModelIdentity
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #849: a committed model pick publishes the mutate receipt's identity
 * (top-level `model`/`provider`), falling back to the picked override —
 * never to a lagging `model.options` snapshot.
 */
class CommittedModelIdentityTest {
    @Test
    fun mutateReceiptWinsOverFallback() {
        val result = buildJsonObject {
            put("session_id", "s-1")
            put("operation", "model")
            put("revision", JsonPrimitive(7))
            put("model", "gpt-5.5")
            put("provider", "openai-codex")
        }

        assertEquals(
            GatewayModelIdentity("gpt-5.5", "openai-codex"),
            committedModelIdentity(result, fallbackModel = "old-model", fallbackProvider = "old-provider"),
        )
    }

    @Test
    fun legacyValueReceiptUsesFirstToken() {
        val result = buildJsonObject {
            put("value", "gpt-5.5 --provider openai-codex")
        }

        assertEquals(
            GatewayModelIdentity("gpt-5.5", "openai-codex"),
            committedModelIdentity(result, fallbackModel = null, fallbackProvider = "openai-codex"),
        )
    }

    @Test
    fun emptyReceiptFallsBackToPickedOverride() {
        val result = buildJsonObject {}

        assertEquals(
            GatewayModelIdentity("picked-model", "picked-provider"),
            committedModelIdentity(
                result,
                fallbackModel = "picked-model",
                fallbackProvider = "picked-provider",
            ),
        )
    }
}
