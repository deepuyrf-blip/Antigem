package ai.antigem.ui.codex

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.remote.CodexAccounts
import ai.antigem.ui.claude.ClaudeCard
import kotlinx.coroutines.launch

/**
 * Saved Codex accounts: sign in once per account with `codex login`, save the login here, then switch between
 * them from this card. The bridge keeps the copies on the server (~/.codex/accounts); the app never sees a token.
 */
@Composable
fun CodexAccountsCard() {
    val state by CodexAccounts.state.collectAsState()
    val error by CodexAccounts.error.collectAsState()
    val busy by CodexAccounts.busy.collectAsState()
    val scope = rememberCoroutineScope()
    var label by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    LaunchedEffect(Unit) { CodexAccounts.refresh() }

    ClaudeCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.AccountCircle, null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Saved accounts", fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                    Text(
                        "Keep several Codex logins and switch between them. Codex uses the new one right away.",
                        fontSize = 11.5.sp, color = subtle
                    )
                }
                if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }

            Spacer(Modifier.height(10.dp))
            val st = state
            when {
                st == null -> Text("Loading…", fontSize = 12.5.sp, color = subtle)
                !st.supported -> Text(
                    "The bridge is older than the app (no account switching).",
                    fontSize = 12.5.sp, color = subtle
                )
                else -> {
                    Text(
                        if (st.current.signedIn) "Signed in: ${st.current.email}" else "Not signed in on the server",
                        fontSize = 12.5.sp, color = subtle, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    if (st.accounts.isEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text("No saved accounts yet.", fontSize = 12.5.sp, color = subtle)
                    }
                    st.accounts.forEach { acc ->
                        Row(
                            Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    acc.email, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                if (acc.plan.isNotBlank()) Text(acc.plan, fontSize = 11.sp, color = subtle)
                            }
                            TextButton(
                                onClick = { scope.launch { CodexAccounts.switchTo(acc.id) } },
                                enabled = !busy
                            ) { Text("Switch", fontSize = 12.sp) }
                            IconButton(
                                onClick = { scope.launch { CodexAccounts.delete(acc.id) } },
                                enabled = !busy
                            ) {
                                Icon(Icons.Outlined.Delete, null, modifier = Modifier.size(17.dp), tint = subtle)
                            }
                        }
                    }
                }
            }

            error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }

            Spacer(Modifier.height(10.dp))
            if (showAdd) {
                OutlinedTextField(
                    value = label, onValueChange = { label = it },
                    label = { Text("Name for this account") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                CodexAccounts.saveCurrent(label.ifBlank { "account" }) { err ->
                                    if (err == null) {
                                        label = ""
                                        showAdd = false
                                    }
                                }
                            }
                        },
                        enabled = !busy
                    ) { Text("Save current", fontSize = 12.sp) }
                    OutlinedButton(onClick = { showAdd = false; label = "" }) {
                        Text("Cancel", fontSize = 12.sp)
                    }
                }
            } else {
                OutlinedButton(onClick = { showAdd = true }, enabled = !busy) {
                    Text("Add account", fontSize = 12.sp)
                }
            }
        }
    }
}
