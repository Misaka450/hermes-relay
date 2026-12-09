package com.hermesandroid.relay.network.upstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Hermes 1.0 `session.mutate {operation:"model"}` payload derivation:
 * [parseModelSwitchFlag] turns the legacy `/model` flag string into the
 * payload's `model`/`provider` fields. Reset and `--global` must never
 * leak a provider (mutate model picks are always session-scoped).
 */
class ModelSwitchFlagTest {
    @Test
    fun plainModelHasNoProvider() {
        val flagged = parseModelSwitchFlag("gpt-5.5")
        assertEquals("gpt-5.5", flagged.model)
        assertNull(flagged.provider)
    }

    @Test
    fun providerFlagIsBound() {
        val flagged = parseModelSwitchFlag("gpt-5.5 --provider openai-codex")
        assertEquals("gpt-5.5", flagged.model)
        assertEquals("openai-codex", flagged.provider)
    }

    @Test
    fun globalFlagIsDropped() {
        val flagged = parseModelSwitchFlag("gpt-5.5 --global")
        assertEquals("gpt-5.5", flagged.model)
        assertNull(flagged.provider)
    }

    @Test
    fun resetSentinelNeverCarriesProvider() {
        val flagged = parseModelSwitchFlag("reset --provider openai-codex")
        assertEquals("reset", flagged.model)
        assertNull(flagged.provider)
    }

    @Test
    fun blankValueParsesToEmptyModel() {
        val flagged = parseModelSwitchFlag("   ")
        assertEquals("", flagged.model)
        assertNull(flagged.provider)
    }
}
