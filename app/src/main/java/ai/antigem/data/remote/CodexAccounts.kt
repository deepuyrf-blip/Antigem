package ai.antigem.data.remote

import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Codex account switcher (Settings > Codex > Accounts), the same idea as [AgyAccounts]: the bridge keeps a copy of
 * ~/.codex/auth.json per account and swaps it in. The app only gets emails and dates, never tokens. Switching
 * restarts the Codex app-server, so it happens between replies.
 */
object CodexAccounts {

    data class Account(
        val name: String,
        val email: String,
        val savedAt: Long,
        val usedAt: Long,
        val active: Boolean,
    )

    data class Current(val signedIn: Boolean, val email: String, val saved: Boolean, val error: String?)

    data class State(val current: Current, val accounts: List<Account>)

    class NotSavedException(val email: String) : Exception("$email is not saved")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonType = "application/json".toMediaType()

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Quota ran out on the signed-in account: move to the next saved one. Off until the user turns it on. */
    val autoSwitchOnQuota = MutableStateFlow(false)

    private var prefs: android.content.SharedPreferences? = null

    fun attach(context: android.content.Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences("codex_accounts", android.content.Context.MODE_PRIVATE)
        prefs = sp
        autoSwitchOnQuota.value = sp.getBoolean("auto_switch_on_quota", false)
    }

    fun setAutoSwitch(on: Boolean) {
        autoSwitchOnQuota.value = on
        prefs?.edit()?.putBoolean("auto_switch_on_quota", on)?.apply()
    }

    fun hasOtherAccount(): Boolean {
        val st = _state.value ?: return false
        return st.accounts.any { !it.active }
    }

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun parse(o: JSONObject): State {
        val cur = o.optJSONObject("current") ?: JSONObject()
        val arr = o.optJSONArray("accounts")
        val list = buildList {
            if (arr != null) for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                list@ run {
                    add(
                        Account(
                            name = a.optString("name"),
                            email = a.optString("email"),
                            savedAt = a.optLong("savedAt"),
                            usedAt = a.optLong("usedAt"),
                            active = a.optBoolean("active"),
                        )
                    )
                }
            }
        }
        return State(
            current = Current(
                signedIn = cur.optBoolean("signedIn"),
                email = cur.optString("email"),
                saved = cur.optBoolean("saved"),
                error = cur.optString("error").takeIf { it.isNotBlank() },
            ),
            accounts = list,
        )
    }

    private fun call(action: String?, body: JSONObject? = null): State {
        val url = if (action == null) "${base()}/api/codex/accounts" else "${base()}/api/codex/accounts/$action"
        val req = Request.Builder().url(url).apply {
            if (body != null) post(body.toString().toRequestBody(jsonType)) else get()
        }.build()
        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val o = runCatching { JSONObject(text) }.getOrElse { error("The bridge answered HTTP ${r.code}") }
            if (r.code == 409 && o.optString("error") == "current_not_saved") throw NotSavedException(o.optString("email"))
            if (!r.isSuccessful || !o.optBoolean("success")) error(o.optString("error").ifBlank { "The bridge answered HTTP ${r.code}" })
            return parse(o)
        }
    }

    fun refresh() {
        scope.launch {
            runCatching { call(null) }
                .onSuccess { _state.value = it; _error.value = null }
                .onFailure { _error.value = it.message ?: it.javaClass.simpleName }
        }
    }

    private fun perform(action: String, body: JSONObject, onDone: (Throwable?) -> Unit) {
        if (_busy.value) return
        _busy.value = true
        scope.launch {
            val res = runCatching { call(action, body) }
            res.onSuccess { _state.value = it; _error.value = null }
            _busy.value = false
            val err = res.exceptionOrNull()
            if (err != null && err !is NotSavedException) _error.value = err.message ?: err.javaClass.simpleName
            kotlinx.coroutines.withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    fun saveCurrent(onDone: (Throwable?) -> Unit = {}) = perform("save", JSONObject(), onDone)

    fun switchTo(email: String, saveCurrent: Boolean = false, force: Boolean = false, onDone: (Throwable?) -> Unit = {}) =
        perform("switch", JSONObject().put("email", email).put("saveCurrent", saveCurrent).put("force", force), onDone)

    fun clearForNewSignIn(saveCurrent: Boolean = false, force: Boolean = false, onDone: (Throwable?) -> Unit = {}) =
        perform("clear", JSONObject().put("saveCurrent", saveCurrent).put("force", force), onDone)

    fun delete(email: String, onDone: (Throwable?) -> Unit = {}) =
        perform("delete", JSONObject().put("email", email), onDone)

    /** Moves to the next saved account. Returns the account it moved to, or null. */
    fun switchToNextOnQuota(onDone: (Account?, Throwable?) -> Unit) {
        val st = _state.value
        if (st == null || _busy.value) { onDone(null, null); return }
        val next = st.accounts.firstOrNull { !it.active } ?: run { onDone(null, null); return }
        perform("switch", JSONObject().put("email", next.email).put("saveCurrent", true).put("force", true)) { err ->
            onDone(if (err == null) next else null, err)
        }
    }
}
