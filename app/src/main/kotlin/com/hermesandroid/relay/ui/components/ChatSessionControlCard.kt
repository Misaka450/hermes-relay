package com.hermesandroid.relay.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hermesandroid.relay.R
import com.hermesandroid.relay.network.upstream.GatewayGoalSnapshot
import com.hermesandroid.relay.network.upstream.GatewayHeartbeatSnapshot
import com.hermesandroid.relay.network.upstream.GatewayLoopSnapshot
import com.hermesandroid.relay.network.upstream.GatewaySessionControlSnapshot
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToLong

/**
 * PLAN Phase C session-control card: the session's persisted goal / loop /
 * heartbeat state above the composer, mirroring the `todo_state` snapshot
 * the desktop and TUI clients show. Every action round-trips through the
 * `session.control` RPC and the returned snapshot re-renders the card; a
 * cleared snapshot (no sections) unmounts the card entirely.
 */
@Composable
fun ChatSessionControlCard(
    snapshot: GatewaySessionControlSnapshot?,
    busy: Boolean,
    onAction: (action: String, text: String?, index: Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (snapshot == null || !snapshot.hasAnyControl) return
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("chat-session-control-card"),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            snapshot.goal?.let { goal ->
                GoalSection(goal = goal, busy = busy, onAction = onAction)
            }
            snapshot.loop?.let { loop ->
                LoopSection(loop = loop, busy = busy, onAction = onAction)
            }
            snapshot.heartbeat?.let { heartbeat ->
                HeartbeatSection(heartbeat = heartbeat, busy = busy, onAction = onAction)
            }
        }
    }
}

@Composable
private fun GoalSection(
    goal: GatewayGoalSnapshot,
    busy: Boolean,
    onAction: (String, String?, Int?) -> Unit,
) {
    var subgoalDraft by remember(goal.revisionKey()) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.chat_control_goal_header),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = goal.status.replaceFirstChar { it.titlecase(Locale.ROOT) },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = goal.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
        if (goal.maxTurns > 0) {
            LinearProgressIndicator(
                progress = { (goal.turnsUsed.toFloat() / goal.maxTurns.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.chat_control_goal_turns, goal.turnsUsed, goal.maxTurns),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        goal.pausedReason?.let { reason ->
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        goal.lastReason?.takeIf { it.isNotBlank() }?.let { reason ->
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (goal.waitBarrierType != null) {
            Text(
                text = stringResource(R.string.chat_control_goal_waiting),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (goal.subgoals.isNotEmpty()) {
            goal.subgoals.forEachIndexed { idx, subgoal ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = subgoal,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { onAction("subgoal.remove", null, idx + 1) },
                        enabled = !busy,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.chat_control_subgoal_remove),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = subgoalDraft,
                onValueChange = { subgoalDraft = it },
                placeholder = { Text(stringResource(R.string.chat_control_subgoal_hint)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    val text = subgoalDraft.trim()
                    if (text.isNotEmpty()) {
                        onAction("subgoal.add", text, null)
                        subgoalDraft = ""
                    }
                },
                enabled = !busy && subgoalDraft.isNotBlank(),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.chat_control_subgoal_add),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                goal.isActive -> ControlActionButton(
                    label = stringResource(R.string.chat_control_pause),
                    icon = { PauseIcon() },
                    enabled = !busy,
                    onClick = { onAction("goal.pause", null, null) },
                )
                goal.isPaused -> ControlActionButton(
                    label = stringResource(R.string.chat_control_resume),
                    icon = { PlayIcon() },
                    enabled = !busy,
                    onClick = { onAction("goal.resume", null, null) },
                )
            }
            if (goal.waitBarrierType != null) {
                ControlActionButton(
                    label = stringResource(R.string.chat_control_unwait),
                    icon = { PlayIcon() },
                    enabled = !busy,
                    onClick = { onAction("goal.unwait", null, null) },
                )
            }
            ControlActionButton(
                label = stringResource(R.string.chat_control_clear),
                icon = { CancelIcon() },
                enabled = !busy,
                onClick = { onAction("goal.clear", null, null) },
            )
            if (goal.subgoals.isNotEmpty()) {
                ControlActionButton(
                    label = stringResource(R.string.chat_control_subgoals_clear),
                    icon = { CancelIcon() },
                    enabled = !busy,
                    onClick = { onAction("subgoal.clear", null, null) },
                )
            }
        }
    }
}

@Composable
private fun LoopSection(
    loop: GatewayLoopSnapshot,
    busy: Boolean,
    onAction: (String, String?, Int?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.chat_control_loop_header),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = loop.status.replaceFirstChar { it.titlecase(Locale.ROOT) },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = loop.prompt,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
        )
        if (loop.nextDueAt > 0.0 && loop.isActive) {
            Text(
                text = stringResource(
                    R.string.chat_control_loop_next,
                    formatEpochSeconds(loop.nextDueAt),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(
                R.string.chat_control_loop_ticks,
                loop.ticksFired,
                if (loop.maxTicks > 0) loop.maxTicks.toString() else "∞",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (loop.deferredByGoal) {
            Text(
                text = stringResource(R.string.chat_control_loop_deferred),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        loop.pausedReason?.let { reason ->
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        loop.lastStopReason?.let { reason ->
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                loop.isActive -> ControlActionButton(
                    label = stringResource(R.string.chat_control_pause),
                    icon = { PauseIcon() },
                    enabled = !busy,
                    onClick = { onAction("loop.pause", null, null) },
                )
                loop.isPaused -> ControlActionButton(
                    label = stringResource(R.string.chat_control_resume),
                    icon = { PlayIcon() },
                    enabled = !busy,
                    onClick = { onAction("loop.resume", null, null) },
                )
            }
            if (loop.status != GatewayLoopSnapshot.STATUS_STOPPED) {
                ControlActionButton(
                    label = stringResource(R.string.chat_control_stop),
                    icon = { CancelIcon() },
                    enabled = !busy,
                    onClick = { onAction("loop.stop", null, null) },
                )
            }
        }
    }
}

@Composable
private fun HeartbeatSection(
    heartbeat: GatewayHeartbeatSnapshot,
    busy: Boolean,
    onAction: (String, String?, Int?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.chat_control_heartbeat_header),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = heartbeat.status.replaceFirstChar { it.titlecase(Locale.ROOT) },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = heartbeat.prompt,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
        )
        Text(
            text = stringResource(
                R.string.chat_control_heartbeat_fires,
                heartbeat.fireCount,
                heartbeat.intervalSeconds,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                heartbeat.isActive -> ControlActionButton(
                    label = stringResource(R.string.chat_control_pause),
                    icon = { PauseIcon() },
                    enabled = !busy,
                    onClick = { onAction("heartbeat.pause", null, null) },
                )
                heartbeat.isPaused -> ControlActionButton(
                    label = stringResource(R.string.chat_control_resume),
                    icon = { PlayIcon() },
                    enabled = !busy,
                    onClick = { onAction("heartbeat.resume", null, null) },
                )
            }
            ControlActionButton(
                label = stringResource(R.string.chat_control_clear),
                icon = { CancelIcon() },
                enabled = !busy,
                onClick = { onAction("heartbeat.clear", null, null) },
            )
        }
    }
}

@Composable
private fun ControlActionButton(
    label: String,
    icon: @Composable () -> Unit,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled) {
        icon()
        Text(text = label, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun PauseIcon() {
    Icon(
        imageVector = Icons.Filled.Pause,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
    )
}

@Composable
private fun PlayIcon() {
    Icon(
        imageVector = Icons.Filled.PlayArrow,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
    )
}

@Composable
private fun CancelIcon() {
    Icon(
        imageVector = Icons.Filled.Cancel,
        contentDescription = null,
        modifier = Modifier.size(16.dp),
    )
}

/** Stable remember key so the subgoal draft survives unrelated recompositions. */
private fun GatewayGoalSnapshot.revisionKey(): String =
    "$title|$status|$turnsUsed|$maxTurns|${subgoals.joinToString(",")}"

/** `next_due_at` (epoch seconds) → local `HH:mm` (or date+time when not today). */
private fun formatEpochSeconds(epochSeconds: Double): String {
    val ms = (epochSeconds * 1000.0).roundToLong()
    val cal = Calendar.getInstance().apply { timeInMillis = ms }
    val now = Calendar.getInstance()
    val sameDay = cal.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        cal.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        String.format(Locale.ROOT, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    } else {
        String.format(
            Locale.ROOT,
            "%04d-%02d-%02d %02d:%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
    }
}
