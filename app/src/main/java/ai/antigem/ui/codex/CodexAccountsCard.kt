package ai.antigem.ui.codex

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.remote.CodexAccounts
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType

/**
 * Settings > Codex > Accounts: saved ChatGPT logins and switching between them. The bridge keeps a copy of
 * ~/.codex/auth.json per account and swaps it in; the app only sees emails and dates.
 */
@Composable
fun CodexAccountsCard(modifier: Modifier = Modifier) {
    val state by CodexAccounts.state.collectAsState()
    val busy by CodexAccounts.busy.collectAsState()
    val error by CodexAccounts.error.collectAsState()
    val autoSwitch by CodexAccounts.autoSwitchOnQuota.collectAsState()

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Codex accounts", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Keep several ChatGPT logins and switch between them. Switching restarts the Codex server.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val st = state
            if (st == null) {
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { CodexAccounts.refresh() }) { Text("Load accounts") }
                error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                return@Column
            }

            // signed in but not saved
            if (st.current.signedIn && !st.current.saved) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(st.current.email.ifBlank { "Signed-in account" }, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Signed in now, not saved", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.tertiary)
                    }
                    TextButton(enabled = !busy, onClick = {
                        CodexAccounts.saveCurrent { err ->
                            if (err == null) AppToastHelper.showToast("Saved", ChatToastType.SUCCESS)
                            else AppToastHelper.showToast(err.message ?: "Save failed", ChatToastType.ERROR)
                        }
                    }) { Text("Save") }
                }
            }

            st.accounts.forEach { acc ->
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(acc.name.ifBlank { acc.email }, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (acc.active) "Signed in now" else "Saved",
                            fontSize = 11.5.sp,
                            color = if (acc.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!acc.active) {
                        TextButton(enabled = !busy, onClick = {
                            CodexAccounts.switchTo(acc.email, saveCurrent = true, force = true) { err ->
                                if (err == null) AppToastHelper.showToast("Switched to ${acc.name}", ChatToastType.SUCCESS)
                                else AppToastHelper.showToast(err.message ?: "Switch failed", ChatToastType.ERROR)
                            }
                        }) { Text("Switch") }
                    } else {
                        Text("Active", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp))
                    }
                    TextButton(enabled = !busy, onClick = { CodexAccounts.delete(acc.email) { err ->
                        if (err != null) AppToastHelper.showToast(err.message ?: "Delete failed", ChatToastType.ERROR)
                    } }) { Text("Delete") }
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-switch on quota", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    Text(
                        if (autoSwitch) "Rate limit hit → next account" else "Off — replies fail when the limit ends",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(enabled = !busy, onClick = { CodexAccounts.setAutoSwitch(!autoSwitch) }) {
                    Text(if (autoSwitch) "ON" else "OFF", fontWeight = FontWeight.Bold)
                }
            }

            Row {
                TextButton(enabled = !busy, onClick = {
                    CodexAccounts.clearForNewSignIn(saveCurrent = true, force = true) { err ->
                        if (err != null) AppToastHelper.showToast(err.message ?: "Sign out failed", ChatToastType.ERROR)
                        else AppToastHelper.showToast("Signed out — sign in with the other account", ChatToastType.INFO)
                    }
                }) { Text("Add account") }
                TextButton(enabled = !busy, onClick = { CodexAccounts.refresh() }) { Text("Refresh") }
            }
            error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        }
    }
}
