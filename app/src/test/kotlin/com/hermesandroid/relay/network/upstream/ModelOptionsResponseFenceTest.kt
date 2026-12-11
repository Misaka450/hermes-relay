package com.hermesandroid.relay.network.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelOptionsResponseFenceTest {
    @Test
    fun acceptsOnlySameGenerationAndProfile() {
        assertTrue(isCurrentModelOptionsResponse(4, 4, "connection::alpha", "connection::alpha"))
        assertFalse(isCurrentModelOptionsResponse(3, 4, "connection::alpha", "connection::alpha"))
        assertFalse(isCurrentModelOptionsResponse(4, 4, "connection::alpha", "connection::beta"))
    }

    @Test
    fun catalogRefreshNeverPublishesDefaultIdentity() {
        val options = GatewayModelOptions(
            providers = emptyList(),
            currentModel = "server-default",
            currentProvider = "server",
        )

        assertNull(
            modelOptionsIdentityToPublish(
                catalogOnly = true,
                hasLiveSession = true,
                sessionIdentity = GatewayModelIdentity("session-model", "session-provider"),
                options = options,
            ),
        )
    }

    @Test
    fun normalRefreshKeepsCanonicalLiveSessionIdentity() {
        val sessionIdentity = GatewayModelIdentity("session-model", "session-provider")
        val options = GatewayModelOptions(
            providers = emptyList(),
            currentModel = "server-default",
            currentProvider = "server",
        )

        assertEquals(
            sessionIdentity,
            modelOptionsIdentityToPublish(
                catalogOnly = false,
                hasLiveSession = true,
                sessionIdentity = sessionIdentity,
                options = options,
            ),
        )
    }

    @Test
    fun pendingPickWinsOverStaleSessionSnapshot() {
        // A picker Refresh between the optimistic pick and the mutate receipt
        // must republish the pick, not the pre-mutation session snapshot.
        val pending = GatewayModelIdentity("picked-model", "picked-provider")
        val options = GatewayModelOptions(
            providers = emptyList(),
            currentModel = "server-default",
            currentProvider = "server",
        )

        assertEquals(
            pending,
            modelOptionsIdentityToPublish(
                catalogOnly = false,
                hasLiveSession = true,
                sessionIdentity = GatewayModelIdentity("session-model", "session-provider"),
                options = options,
                pendingOverride = pending,
            ),
        )
    }

    @Test
    fun catalogOnlyStillSuppressesPendingPick() {
        val pending = GatewayModelIdentity("picked-model", "picked-provider")
        val options = GatewayModelOptions(
            providers = emptyList(),
            currentModel = "server-default",
            currentProvider = "server",
        )

        assertNull(
            modelOptionsIdentityToPublish(
                catalogOnly = true,
                hasLiveSession = true,
                sessionIdentity = GatewayModelIdentity("session-model", "session-provider"),
                options = options,
                pendingOverride = pending,
            ),
        )
    }
}
