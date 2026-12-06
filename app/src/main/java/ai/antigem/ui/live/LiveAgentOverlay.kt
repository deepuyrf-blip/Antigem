package ai.antigem.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.sp
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * A small floating window that shows what the agent is doing right now.
 *
 * The bridge keeps every agent chat inside a tmux session, so the app can read that session's screen over
 * `/api/live/capture` and show it here without opening the terminal. It is a read-only mirror: nothing typed here
 * reaches the agent.
 */
@Composable
fun LiveAgentOverlay() {
    val cfg = LocalConfiguration.current
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var sessions by remember { mutableStateOf(listOf<String>()) }
    var session by remember { mutableStateOf("") }
    var dx by remember { mutableFloatStateOf(0f) }
    var dy by remember { mutableFloatStateOf(0f) }

    // pick a sensible default session once the bridge answers
    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        while (true) {
            val list = fetchSessions()
            if (list.isNotEmpty()) {
                sessions = list
                if (session.isEmpty() || session !in list) {
                    session = list.firstOrNull { it.startsWith("antigem") } ?: list.first()
                }
            }
            text = fetchCapture(session)
            delay(1500)
        }
    }

    Box(modifier = Modifier.fillMaxWidth().zIndex(100f)) {
        if (!open) {
            Surface(
                color = Color(0xFF111827),
                contentColor = Color(0xFF34D399),
                shape = CircleShape,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .offset { IntOffset(dx.roundToInt(), dy.roundToInt()) }
                    .padding(12.dp)
                    .size(52.dp)
                    .clickable { open = true }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        } else {
            Surface(
                color = Color(0xFF0B1220),
                contentColor = Color(0xFFE5E7EB),
                shape = RoundedCornerShape(14.dp),
                shadowElevation = 12.dp,
                modifier = Modifier
                    .offset { IntOffset(dx.roundToInt(), dy.roundToInt()) }
                    .padding(10.dp)
                    .fillMaxWidth(0.92f)
                    .heightIn(min = 180.dp, max = (cfg.screenHeightDp * 0.6f).dp)
            ) {
                Column(Modifier.padding(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "LIVE · " + (session.ifEmpty { "agent" }),
                            color = Color(0xFF34D399),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "switch",
                                fontSize = 11.sp,
                                color = Color(0xFF93C5FD),
                                modifier = Modifier
                                    .clickable {
                                        if (sessions.size > 1) {
                                            val i = sessions.indexOf(session)
                                            session = sessions[(i + 1) % sessions.size]
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            Text(
                                "close",
                                fontSize = 11.sp,
                                color = Color(0xFFFCA5A5),
                                modifier = Modifier
                                    .clickable { open = false }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(top = 6.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text.ifEmpty { "Waiting for the agent…" },
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF9CA3AF)
                        )
                    }
                }
            }
        }
    }
}

private suspend fun fetchSessions(): List<String> = withContext(Dispatchers.IO) {
    runCatching {
        val conn = openLive("/api/live/sessions")
        val body = conn.inputStream.bufferedReader().readText()
        val arr = JSONObject(body).optJSONArray("sessions") ?: return@runCatching emptyList()
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}

private suspend fun fetchCapture(session: String): String = withContext(Dispatchers.IO) {
    if (session.isBlank()) return@withContext ""
    runCatching {
        val conn = openLive(
            "/api/live/capture?session=" + URLEncoder.encode(session, "UTF-8") + "&lines=60"
        )
        val body = conn.inputStream.bufferedReader().readText()
        JSONObject(body).optString("text", "")
    }.getOrDefault("")
}

private fun openLive(path: String): HttpURLConnection {
    val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val conn = URL(base + path).openConnection() as HttpURLConnection
    conn.requestMethod = "GET"
    conn.setRequestProperty(AuthPreferences.currentFramedHeader, "1")
    conn.connectTimeout = 4000
    conn.readTimeout = 6000
    return conn
}
