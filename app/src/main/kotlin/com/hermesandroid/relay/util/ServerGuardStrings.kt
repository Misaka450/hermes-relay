package com.hermesandroid.relay.util

import android.content.res.Resources
import com.hermesandroid.relay.R
import java.util.Locale

/**
 * Localizes server-generated model-selection guard messages.
 *
 * The Hermes gateway builds `confirm_message` / `warning` text in English
 * (large-context switch, expensive-model, and data-training guards) regardless
 * of the phone's language, because the server has no knowledge of the Android
 * UI locale. The Android client therefore re-renders those three known
 * templates from their English source text whenever the active locale is
 * Chinese (zh-Hans / zh-CN / zh-HK / zh-TW …). Messages that do not match a
 * known template — and every message when the locale is not Chinese — are
 * returned verbatim, so upstream wording changes never silently drop content.
 *
 * The English templates mirror hermes_cli/model_selection_guards.py,
 * model_cost_guard.py and model_data_policy_guard.py in hermes-agent.
 */
object ServerGuardStrings {

    private val LARGE_CONTEXT_HEADER = Regex("""^!!! LARGE CONTEXT MODEL SWITCH !!!""")
    private val EXPENSIVE_HEADER = Regex("""^!!! EXPENSIVE MODEL WARNING !!!""")
    private val DATA_POLICY_HEADER = Regex("""^!!! CONTRIBUTOR TIER""")

    private val LARGE_SESSION = Regex("""^This session holds ~([\d,]+) tokens of context\.$""")
    private val LARGE_SWITCH = Regex(
        """^Switching to (.+) makes the next reply re-read all of it uncached \(providers key prompt caches per model\) — a one-time full-price input cost\.$""",
    )
    private val LARGE_THRESHOLD = Regex(
        """^Threshold: model\.switch_context_confirm_tokens \(currently ([\d,]+); 0 disables this check\)\.$""",
    )
    private val LARGE_CONFIRM = "Confirm only if you intend to switch now."

    private val EXPENSIVE_PRICING = Regex("""^(.+) has known pricing above Hermes' safety threshold\.$""")
    private val EXPENSIVE_INPUT = Regex("""^Input tokens: (.+)$""")
    private val EXPENSIVE_OUTPUT = Regex("""^Output tokens: (.+)$""")
    private val EXPENSIVE_THRESHOLD =
        "Threshold: more than $20/M input tokens or more than $100/M output tokens."
    private val EXPENSIVE_SOURCE = Regex("""^Pricing source: (.+)\.$""")
    private val EXPENSIVE_SUGGESTION = Regex("""^did you mean to select (.+)\?$""")
    private val EXPENSIVE_CONFIRM = "Confirm only if you intend to use this model."

    private val DATA_POLICY_CONFIRM =
        "Confirm only if training on your prompts and completions is acceptable."
    private val META_PRICING_URL = "https://dev.meta.ai/docs/pricing-rate-limits/"

    /** True when [locale] resolves to a Chinese-language resource set. */
    fun isChinese(locale: Locale): Boolean = locale.language == "zh"

    /**
     * Returns a localized rendering of [message] for Chinese locales, or the
     * original text unchanged when the locale is not Chinese or the message
     * does not match a known guard template.
     */
    fun localize(resources: Resources, message: String, locale: Locale): String {
        if (!isChinese(locale)) return message
        return localizeLargeContext(resources, message)
            ?: localizeExpensive(resources, message)
            ?: localizeDataPolicy(resources, message)
            ?: message
    }

    private fun localizeLargeContext(resources: Resources, message: String): String? {
        val lines = message.lines()
        if (lines.isEmpty() || !LARGE_CONTEXT_HEADER.containsMatchIn(lines.first())) return null
        val out = mutableListOf(resources.getString(R.string.server_guard_large_context_title))
        var matchedBody = false
        for (line in lines.drop(1)) {
            when {
                line.isBlank() -> out += ""
                line == "This session holds" -> Unit // never happens; kept for clarity
                LARGE_SESSION.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_large_context_session,
                        LARGE_SESSION.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                LARGE_SWITCH.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_large_context_switch,
                        LARGE_SWITCH.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                LARGE_THRESHOLD.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_large_context_threshold,
                        LARGE_THRESHOLD.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                line == LARGE_CONFIRM -> {
                    out += resources.getString(R.string.server_guard_confirm_switch_now)
                    matchedBody = true
                }
                else -> out += line
            }
        }
        // Only replace when the substantive lines actually matched — otherwise
        // the server changed the template and verbatim text is safer.
        return if (matchedBody) out.joinToString("\n") else null
    }

    private fun localizeExpensive(resources: Resources, message: String): String? {
        val lines = message.lines()
        if (lines.isEmpty() || !EXPENSIVE_HEADER.containsMatchIn(lines.first())) return null
        val out = mutableListOf(resources.getString(R.string.server_guard_expensive_title))
        var matchedBody = false
        for (line in lines.drop(1)) {
            when {
                line.isBlank() -> out += ""
                EXPENSIVE_PRICING.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_expensive_pricing,
                        EXPENSIVE_PRICING.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                EXPENSIVE_INPUT.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_expensive_input,
                        EXPENSIVE_INPUT.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                EXPENSIVE_OUTPUT.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_expensive_output,
                        EXPENSIVE_OUTPUT.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                line == EXPENSIVE_THRESHOLD -> {
                    out += resources.getString(R.string.server_guard_expensive_threshold)
                    matchedBody = true
                }
                EXPENSIVE_SOURCE.matchEntire(line) != null -> {
                    out += resources.getString(
                        R.string.server_guard_expensive_source,
                        EXPENSIVE_SOURCE.matchEntire(line)!!.groupValues[1],
                    )
                    matchedBody = true
                }
                EXPENSIVE_SUGGESTION.matchEntire(line) != null -> {
                    out += line // contains a model id suggestion; keep verbatim
                    matchedBody = true
                }
                line == EXPENSIVE_CONFIRM -> {
                    out += resources.getString(R.string.server_guard_confirm_use)
                    matchedBody = true
                }
                else -> out += line
            }
        }
        return if (matchedBody) out.joinToString("\n") else null
    }

    private fun localizeDataPolicy(resources: Resources, message: String): String? {
        if (!DATA_POLICY_HEADER.containsMatchIn(message.lines().firstOrNull().orEmpty())) return null
        val out = mutableListOf(resources.getString(R.string.server_guard_data_policy_title))
        var matchedBody = false
        for (line in message.lines().drop(1)) {
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> out += ""
                trimmed.startsWith("This is Meta's contributor tier.") -> {
                    out += resources.getString(R.string.server_guard_data_policy_intro)
                    matchedBody = true
                }
                trimmed.startsWith("See current pricing and rate limits for the Meta Model API here:") -> {
                    out += resources.getString(R.string.server_guard_data_policy_pricing_link) +
                        "\n  " + META_PRICING_URL
                    matchedBody = true
                }
                trimmed == META_PRICING_URL -> Unit // already appended above
                trimmed.startsWith("It lowers the barrier to entry for prototyping") ||
                    trimmed.startsWith("same model with no training on your data") -> {
                    out += resources.getString(R.string.server_guard_data_policy_body)
                    matchedBody = true
                }
                trimmed == DATA_POLICY_CONFIRM -> {
                    out += resources.getString(R.string.server_guard_data_policy_confirm)
                    matchedBody = true
                }
                // Continuation lines of the wrapped server paragraphs: the
                // whole paragraph is replaced by the localized resource above,
                // so skip trailing wrapped lines that belong to it.
                trimmed.startsWith("prompts and completions to train") ||
                    trimmed.startsWith("scaling experiments") ||
                    trimmed.startsWith("for confidential") ||
                    trimmed.startsWith("(without the -contributor suffix).") -> Unit
                trimmed == "acceptable." -> Unit
                else -> out += line
            }
        }
        return if (matchedBody) out.joinToString("\n") else null
    }
}
