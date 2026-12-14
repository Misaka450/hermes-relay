package com.hermesandroid.relay.network.upstream

import com.hermesandroid.relay.data.ChatMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The publication boundary for Chat and Voice transcript rows.
 *
 * [ChatMessage.id] may change when the server adopts a client-created row,
 * while [ChatMessage.uiKey] is that row's stable render identity. Every value
 * emitted from this state therefore has exactly one row per render identity.
 */
internal class RenderedMessageState(initialValue: List<ChatMessage>) {
    private val mutable = MutableStateFlow(normalizeRenderedMessages(initialValue))
    val flow: StateFlow<List<ChatMessage>> = mutable.asStateFlow()

    var value: List<ChatMessage>
        get() = mutable.value
        set(value) {
            mutable.value = normalizeRenderedMessages(value)
        }

    fun update(transform: (List<ChatMessage>) -> List<ChatMessage>) {
        mutable.update { current -> normalizeRenderedMessages(transform(current)) }
    }

    /** Replace one already-rendered row without rescanning the transcript. */
    fun replaceByIndex(index: Int, message: ChatMessage) {
        mutable.update { current ->
            if (index !in current.indices || current[index].uiKey != message.uiKey) {
                current
            } else {
                current.toMutableList().also { it[index] = message }
            }
        }
    }

    /**
     * Atomically replace the suffix-matched assistant row, building the new
     * content from the list handed to [transform] — i.e. the current list at
     * publish time, not a snapshot taken earlier. This is the streaming hot
     * path: deltas are O(1) when the target row is the transcript tail (the
     * common case — [resolveIndex] is trusted to check the tail first) and
     * fall back to the caller's full scan otherwise, but the transform is
     * always applied to the live list inside [MutableStateFlow.update], so a
     * concurrent delta can never be overwritten by a stale snapshot copy.
     *
     * Returns true when a row was replaced. When [resolveIndex] reports -1
     * (no matching row yet), returns false and publishes nothing; the caller
     * owns row creation via the normalizing [update] path.
     */
    fun replaceAssistantRow(
        resolveIndex: (List<ChatMessage>) -> Int,
        transform: (ChatMessage) -> ChatMessage,
    ): Boolean {
        var replaced = false
        mutable.update { current ->
            val index = resolveIndex(current)
            if (index !in current.indices) {
                replaced = false
                current
            } else {
                replaced = true
                current.toMutableList().also { it[index] = transform(current[index]) }
            }
        }
        return replaced
    }
}

/**
 * Coalesce aliases before they can escape to keyed Compose consumers.
 *
 * The first slot owns transcript position and the latest snapshot owns row
 * state. This is the same ordering contract used for replayed server history.
 */
internal fun normalizeRenderedMessages(messages: List<ChatMessage>): List<ChatMessage> {
    if (messages.size < 2) return messages

    val firstSlotByUiKey = HashMap<String, Int>()
    val normalized = ArrayList<ChatMessage>(messages.size)
    for (message in messages) {
        val existingSlot = firstSlotByUiKey[message.uiKey]
        if (existingSlot == null) {
            firstSlotByUiKey[message.uiKey] = normalized.size
            normalized += message
        } else {
            normalized[existingSlot] = message
        }
    }
    return if (normalized.size == messages.size) messages else normalized
}
