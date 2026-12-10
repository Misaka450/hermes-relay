package com.hermesandroid.relay.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hermesandroid.relay.R
import com.hermesandroid.relay.network.upstream.GatewayVerificationRequest

/**
 * PLAN Phase D shared verification sheet: one surface for both profile-global
 * verification flows.
 *
 * - Free-tier browser challenge: the user opens [url] in the browser, clears
 *   the challenge, then taps Done — the outcome is reported back and the
 *   server-side poll clears the sheet. The server's own [message] rides
 *   along when present.
 * - Billing step-up: the device-flow URL + user code for the
 *   `billing:manage` elevation. The RPC's `granted` flag is the authority;
 *   [error] carries the not-granted copy inline.
 *
 * The sheet is swipe-dismissible through [onDismiss] (a free-tier challenge
 * reports `closed`; a step-up just drops locally). Nothing here renders for
 * a hidden metering probe — those never reach the state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatVerificationSheet(
    request: GatewayVerificationRequest?,
    busy: Boolean,
    onFreeTierDone: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    uriHandler: UriHandler = LocalUriHandler.current,
) {
    if (request == null) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier.testTag("chat-verification-sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (request) {
                is GatewayVerificationRequest.FreeTier -> FreeTierContent(
                    url = request.challenge.url,
                    message = request.challenge.message,
                    busy = busy,
                    uriHandler = uriHandler,
                    onDone = onFreeTierDone,
                    onDismiss = onDismiss,
                )
                is GatewayVerificationRequest.BillingStepUp -> BillingContent(
                    verificationUrl = request.verification.verificationUrl,
                    userCode = request.verification.userCode,
                    error = request.error,
                    busy = busy,
                    uriHandler = uriHandler,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun FreeTierContent(
    url: String,
    message: String,
    busy: Boolean,
    uriHandler: UriHandler,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.chat_verification_freetier_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.chat_verification_freetier_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (message.isNotBlank()) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    VerificationUrlRow(url = url, uriHandler = uriHandler)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(onClick = onDismiss, enabled = !busy) {
            Text(stringResource(R.string.chat_verification_not_now))
        }
        Button(onClick = onDone, enabled = !busy) {
            Text(stringResource(R.string.chat_verification_done))
        }
    }
}

@Composable
private fun BillingContent(
    verificationUrl: String,
    userCode: String,
    error: String?,
    busy: Boolean,
    uriHandler: UriHandler,
    onDismiss: () -> Unit,
) {
    Text(
        text = stringResource(R.string.chat_verification_billing_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.chat_verification_billing_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        text = userCode,
        style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
        fontWeight = FontWeight.Bold,
        modifier = Modifier.testTag("chat-verification-user-code"),
    )
    if (!error.isNullOrBlank()) {
        Text(
            text = error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("chat-verification-error"),
        )
    }
    VerificationUrlRow(url = verificationUrl, uriHandler = uriHandler)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(onClick = onDismiss, enabled = !busy) {
            Text(stringResource(R.string.chat_verification_not_now))
        }
    }
}

/**
 * The verification link plus Open / Copy actions. Opening goes through the
 * ambient [UriHandler] (external browser on Android); copying uses the
 * Compose clipboard so the code/link can be pasted into whatever browser the
 * user prefers.
 */
@Composable
private fun VerificationUrlRow(url: String, uriHandler: UriHandler) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val copiedLabel = stringResource(R.string.chat_verification_copied)
    // Rebuilt per composition so the action always copies the current URL.
    val openAction = remember(url, uriHandler) {
        {
            runCatching { uriHandler.openUri(url) }
            Unit
        }
    }
    val copyAction = remember(url, clipboard, copiedLabel) {
        {
            clipboard.setText(androidx.compose.ui.text.AnnotatedString(url))
            copiedLabel
        }
    }
    var copied by remember(url) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = url,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.testTag("chat-verification-url"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = openAction) {
                Icon(
                    imageVector = Icons.Default.OpenInBrowser,
                    contentDescription = null,
                )
                Text(
                    text = stringResource(R.string.chat_verification_open),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            OutlinedButton(
                onClick = {
                    copyAction()
                    copied = true
                },
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = null,
                )
                Text(
                    text = stringResource(
                        if (copied) R.string.chat_verification_copied
                        else R.string.chat_verification_copy,
                    ),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}
