package ai.antigem.data.remote

import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject

/**
 * Codex account switcher (Settings > Codex > Account & CLI).
 *
 * The bridge does the work: `codex login` writes ~/.codex/auth.json, and the bridge keeps copies of it in
 * ~/.codex/accounts, swapping one in when you switch (see codex_accounts.go). The app only ever sees the
 * account email (or the last four characters of an API key) and dates, never the token itself.
 */
object CodexAccounts {

    data class Account(val id: String, val email: String, val plan: String, val savedAt: Long, val usedAt: Long)
    data class Current(val signedIn: Boolean, val email: String, val plan: String)
    data class State(val supported: Boolean, val current: Current, val accounts: List<Account>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun parse(o: JSONObject): State {
        val cur = o.optJSONObject("current")
        val arr = o.optJSONArray("accounts")
        val list = buildList {
            if (arr != null) for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                add(
                    Account(
                        id = a.optString("id"),
                        email = a.optString("email"),
                        plan = a.optString("plan"),
                        savedAt = a.optLong("savedAt"),
                        usedAt = a.optLong("usedAt")
                    )
                )
            }
        }
        return State(
            supported = o.optBoolean("supported", true),
            current = Current(
                signedIn = cur?.optBoolean("signedIn") ?: false,
                email = cur?.optString("email").orEmpty(),
                plan = cur?.optString("plan").orEmpty()
            ),
            accounts = list
        )
    }

    private fun call(query: String): State {
        val url = "${base()}/api/codex/accounts$query"
        val req = Request.Builder().url(url).build()
        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code == 404) error("The bridge is older than the app (no Codex account switching). Update the bridge.")
            val o = runCatching { JSONObject(text) }.getOrElse { error("The bridge answered HTTP ${r.code}") }
            if (!r.isSuccessful) error(o.optString("error").ifBlank { "The bridge answered HTTP ${r.code}" })
            return parse(o)
        }
    }

    fun refresh() {
        scope.launch {
            runCatching { call("") }
                .onSuccess { _state.value = it; _error.value = null }
                .onFailure { _error.value = it.message ?: it.javaClass.simpleName }
        }
    }

    private fun perform(query: String, onDone: (Throwable?) -> Unit) {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            val res = runCatching { call(query) }
            res.onSuccess { _state.value = it; _error.value = null }
            _busy.value = false
            val err = res.exceptionOrNull()
            if (err != null) _error.value = err.message ?: err.javaClass.simpleName
            kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    /** Keeps a copy of the login the server has right now. */
    fun saveCurrent(label: String, onDone: (Throwable?) -> Unit = {}) =
        perform("?action=save&label=" + java.net.URLEncoder.encode(label, "UTF-8"), onDone)

    /** Makes a saved account the one Codex uses from now on. */
    fun switchTo(id: String, onDone: (Throwable?) -> Unit = {}) =
        perform("?action=switch&id=" + java.net.URLEncoder.encode(id, "UTF-8"), onDone)

    fun delete(id: String, onDone: (Throwable?) -> Unit = {}) =
        perform("?action=delete&id=" + java.net.URLEncoder.encode(id, "UTF-8"), onDone)
}
