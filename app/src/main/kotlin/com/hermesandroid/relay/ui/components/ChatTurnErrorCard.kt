package com.hermesandroid.relay.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hermesandroid.relay.R
import com.hermesandroid.relay.network.upstream.GatewayTurnFailure
import com.hermesandroid.relay.network.upstream.GatewayUsageLimitSuggestion
import com.hermesandroid.relay.viewmodel.isTurnFailureRetryable
import java.text.DateFormat
import java.util.Date

/**
 * PLAN A1 structured error card: renders a [GatewayTurnFailure] with its
 * server classification — error text, quota reset time, model suggestions,
 * credits/billing escapes, and (only when safe) a retry. A paused failure
 * renders just the paused row; the card is never shown for it.
 */
@Composable
fun ChatTurnErrorCard(
    failure: GatewayTurnFailure,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onSwitchModel: (GatewayUsageLimitSuggestion) -> Unit,
    onUseCredits: () -> Unit,
    onOpenBillingUrl: (String) -> Unit,
    /**
     * Phase D: run the `billing:manage` device-flow step-up in-app instead
     * of (or alongside) the portal link. Default no-op so supervised/other
     * call sites keep compiling; only the add-credits branch shows it.
     */
    onBillingStepUp: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val surface = failure.errorSurface
    val usageLimit = surface?.usageLimit
    val creditsAction = usageLimit?.credits?.action
    val billingUrl = failure.billing?.billingUrl ?: surface?.billingUrl
    val resetsLabel = formatTurnErrorReset(surface?.resetsAt, usageLimit?.resetsAtMs)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, top = 12.dp, end = 8.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_failure_title),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = failure.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (!resetsLabel.isNullOrBlank()) {
                        Text(
                            text = resetsLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.78f),
                        )
                    }
                    failure.billing?.message?.takeIf { it.isNotBlank() }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.78f),
                        )
                    }
                }
            }

            usageLimit?.suggestions?.forEach { suggestion ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { onSwitchModel(suggestion) }) {
                        Text(
                            text = stringResource(
                                R.string.chat_turn_switch_model,
                                suggestion.label.ifBlank { suggestion.model },
                            ),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (creditsAction) {
                    "use_credits" -> {
                        TextButton(onClick = onUseCredits) {
                            Text(stringResource(R.string.chat_turn_use_credits))
                        }
                    }

                    "add_credits", "add_credits_and_keep_going" -> {
                        TextButton(onClick = onBillingStepUp) {
                            Text(stringResource(R.string.chat_turn_verify_billing))
                        }
                        billingUrl?.takeIf { it.isNotBlank() }?.let { url ->
                            TextButton(onClick = { onOpenBillingUrl(url) }) {
                                Text(stringResource(R.string.chat_turn_add_credits))
                            }
                        }
                    }
                }
                if (creditsAction != "use_credits" &&
                    creditsAction !in setOf("add_credits", "add_credits_and_keep_going")
                ) {
                    billingUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        TextButton(onClick = { onOpenBillingUrl(url) }) {
                            Text(stringResource(R.string.chat_turn_view_billing))
                        }
                    }
                }
                if (isTurnFailureRetryable(failure)) {
                    TextButton(onClick = onRetry) {
                        Text(stringResource(R.string.chat_retry))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.chat_dismiss))
                }
            }
        }
    }
}

/** Paused-row stand-in for a `paused=true` failure: no error card, no retry. */
@Composable
fun ChatTurnPausedRow(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.PauseCircleOutline,
                contentDescription = null,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.chat_turn_paused),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * Formats the quota reset instant: prefers the usage-limit `resets_at_ms`,
 * falls back to the error-surface `resets_at` epoch seconds.
 */
internal fun formatTurnErrorReset(resetsAtEpochSeconds: Double?, resetsAtMs: Long?): String? {
    val epochMs = resetsAtMs?.takeIf { it > 0 }
        ?: resetsAtEpochSeconds?.takeIf { it > 0 }?.let { (it * 1000).toLong() }
        ?: return null
    val formatted = DateFormat.getDateTimeInstance(
        DateFormat.MEDIUM,
        DateFormat.SHORT,
    ).format(Date(epochMs))
    return "$formatted reset"
}
