package com.hermesandroid.relay.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.hermesandroid.relay.R
import com.hermesandroid.relay.network.upstream.GatewayTodo
import com.hermesandroid.relay.network.upstream.GatewayTodoState

/**
 * PLAN A2 task-list card: the gateway's current todo snapshot above the
 * composer. Collapsed shows only the `x/y` header; expanded lists every item
 * with its status marker. An empty snapshot renders nothing at all.
 */
@Composable
fun ChatTodoCard(
    state: GatewayTodoState?,
    modifier: Modifier = Modifier,
) {
    if (state == null || state.todos.isEmpty()) return
    var expanded by remember(state.revision) { mutableStateOf(false) }
    val done = state.completedCount
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("chat-todo-card"),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.chat_todo_progress, done, state.todos.size),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.chat_todo_collapse else R.string.chat_todo_expand,
                    ),
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    state.todos.forEach { todo -> ChatTodoRow(todo) }
                }
            }
        }
    }
}

@Composable
private fun ChatTodoRow(todo: GatewayTodo) {
    val isDone = todo.status == GatewayTodo.STATUS_COMPLETED ||
        todo.status == GatewayTodo.STATUS_CANCELLED
    val textStyle = if (isDone) {
        MaterialTheme.typography.bodyMedium.copy(
            textDecoration = TextDecoration.LineThrough,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        MaterialTheme.typography.bodyMedium
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = when (todo.status) {
                GatewayTodo.STATUS_COMPLETED -> Icons.Filled.CheckCircle
                GatewayTodo.STATUS_IN_PROGRESS -> Icons.Filled.StarBorder
                else -> Icons.Filled.RadioButtonUnchecked
            },
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (todo.status == GatewayTodo.STATUS_IN_PROGRESS) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = todo.text,
            style = textStyle,
            modifier = Modifier
                .padding(start = 8.dp)
                .weight(1f),
        )
    }
}
