package com.hermesandroid.relay.network.upstream

import com.hermesandroid.relay.data.ChatMessage
import com.hermesandroid.relay.data.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

class RenderedMessageStateTest {

    @Test
    fun publicationBoundary_keepsFirstPositionAndLatestSnapshotForEachUiIdentity() {
        val state = RenderedMessageState(emptyList())
        val first = message(id = "client-a", uiKey = "row-a", content = "partial")
        val middle = message(id = "server-b", uiKey = "row-b", content = "other")
        val replay = message(id = "server-a", uiKey = "row-a", content = "final")

        state.update { listOf(first, middle, replay) }

        assertEquals(listOf("row-a", "row-b"), state.value.map(ChatMessage::uiKey))
        assertEquals(listOf("server-a", "server-b"), state.value.map(ChatMessage::id))
        assertEquals("final", state.value.first().content)
    }

    @Test
    fun publicationBoundary_normalizesEveryMutationApi() {
        val first = message(id = "client", uiKey = "stable", content = "partial")
        val latest = message(id = "server", uiKey = "stable", content = "final")
        val state = RenderedMessageState(listOf(first, latest))
        assertEquals(1, state.value.size)

        state.value = listOf(first, latest)
        assertEquals(1, state.value.size)

        state.update { listOf(first, latest) }
        assertEquals(1, state.value.size)
    }

    @Test
    fun replaceByIndex_preservesIdentityAndOrderWhileUpdatingContent() {
        val first = message(id = "first", uiKey = "row-a", content = "before")
        val second = message(id = "second", uiKey = "row-b", content = "steady")
        val state = RenderedMessageState(listOf(first, second))

        state.replaceByIndex(0, first.copy(content = "after"))

        assertEquals(listOf("row-a", "row-b"), state.value.map(ChatMessage::uiKey))
        assertEquals(listOf("after", "steady"), state.value.map(ChatMessage::content))
    }

    @Test
    fun replaceByIndex_mismatchedIdentityIsIgnored() {
        val original = message(id = "first", uiKey = "row-a", content = "before")
        val state = RenderedMessageState(listOf(original))

        state.replaceByIndex(0, message(id = "other", uiKey = "row-b", content = "wrong"))

        assertEquals(listOf(original), state.value)
    }

    @Test
    fun replaceByIndex_doesNotChangeOtherSlots() {
        val first = message(id = "first", uiKey = "row-a", content = "before")
        val second = message(id = "second", uiKey = "row-b", content = "steady")
        val state = RenderedMessageState(listOf(first, second))

        state.replaceByIndex(0, first.copy(content = "after"))

        // The public update boundary normalizes duplicate uiKeys, so this
        // verifies the fast path preserves the other slot and list ordering.
        assertEquals(listOf("row-a", "row-b"), state.value.map(ChatMessage::uiKey))
        assertEquals(second, state.value[1])
    }

    @Test
    fun replaceAssistantRow_buildsNewContentFromLiveListAtPublishTime() {
        val first = message(id = "first", uiKey = "row-a", content = "A")
        val state = RenderedMessageState(listOf(first))

        // Simulate a concurrent delta landing between snapshot and publish:
        // the second append must build on top of "B", not overwrite it.
        val replacedFirst = state.replaceAssistantRow(
            resolveIndex = { it.lastIndex },
            transform = { it.copy(content = it.content + "B") },
        )
        val replacedSecond = state.replaceAssistantRow(
            resolveIndex = { it.lastIndex },
            transform = { it.copy(content = it.content + "C") },
        )

        assertEquals(true, replacedFirst)
        assertEquals(true, replacedSecond)
        assertEquals("ABC", state.value.single().content)
    }

    @Test
    fun replaceAssistantRow_noMatchPublishesNothing() {
        val state = RenderedMessageState(emptyList())

        val replaced = state.replaceAssistantRow(
            resolveIndex = { -1 },
            transform = { it.copy(content = it.content + "x") },
        )

        assertEquals(false, replaced)
        assertEquals(emptyList<ChatMessage>(), state.value)
    }

    private fun message(id: String, uiKey: String, content: String) = ChatMessage(
        id = id,
        uiKey = uiKey,
        role = MessageRole.ASSISTANT,
        content = content,
        timestamp = 1L,
    )
}
