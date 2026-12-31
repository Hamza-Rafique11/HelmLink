package local.helmlink.android.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Native WebSocket signaling client.
 * Security hardening (L-1): sends device token strictly inside the first JSON auth frame, never in URL query params.
 */
class SignalClient(
    private val http: OkHttpClient,
    private val serverUrlProvider: () -> String,
    private val deviceToken: String
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ws: WebSocket? = null
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var retryCount = 0
    private var closedByUser = false

    private val _state = MutableStateFlow("idle")
    val state: StateFlow<String> = _state

    private val _messages = MutableSharedFlow<JSONObject>(extraBufferCapacity = 128)
    val messages: SharedFlow<JSONObject> = _messages

    @Volatile
    var lastHello: JSONObject? = null
        private set

    fun connect() {
        closedByUser = false
        reconnectJob?.cancel()
        openSocket()
    }

    fun nudge() {
        if (!closedByUser && _state.value != "online") {
            reconnectJob?.cancel()
            retryCount = 0
            openSocket()
        }
    }

    private fun openSocket() {
        if (closedByUser) return
        _state.value = "connecting"
        val base = serverUrlProvider().trimEnd('/')
        val wsUrl = base.replaceFirst(Regex("^http"), "ws") + "/ws"
        val req = try {
            Request.Builder().url(wsUrl).build()
        } catch (_: Exception) {
            _state.value = "offline"
            return
        }

        ws?.cancel()
        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "auth").put("token", deviceToken).toString())
                startPinger()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = try { JSONObject(text) } catch (_: Exception) { return }
                if (msg.optString("type") == "hello") {
                    lastHello = msg
                    retryCount = 0
                    _state.value = "online"
                }
                _messages.tryEmit(msg)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleDisconnect(webSocket, code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleDisconnect(webSocket, -1)
            }
        })
        ws = socket
    }

    private fun startPinger() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (!closedByUser) {
                delay(20_000)
                send(JSONObject().put("type", "ping").put("t", System.currentTimeMillis()))
            }
        }
    }

    private fun handleDisconnect(socket: WebSocket, code: Int) {
        if (ws !== socket) return
        ws = null
        pingJob?.cancel()
        when (code) {
            4003 -> { _state.value = "revoked"; return }
            4001 -> { _state.value = "unauthorized"; return }
            4002 -> { _state.value = "replaced"; return }
        }
        if (closedByUser) {
            _state.value = "idle"
            return
        }
        _state.value = "offline"
        val exp = min(30_000.0, 500.0 * 2.0.pow(retryCount++.coerceAtMost(8)))
        val jitter = (exp * (0.75 + Random.nextDouble() * 0.5)).toLong()
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(jitter)
            openSocket()
        }
    }

    fun send(msg: JSONObject): Boolean {
        val s = ws ?: return false
        return s.send(msg.toString())
    }

    suspend fun waitFor(timeoutMs: Long = 30_000L, predicate: (JSONObject) -> Boolean): JSONObject {
        return withTimeout(timeoutMs) {
            messages.first(predicate)
        }
    }

    fun close() {
        closedByUser = true
        reconnectJob?.cancel()
        pingJob?.cancel()
        ws?.close(1000, "closed")
        ws = null
        _state.value = "idle"
        scope.cancel()
    }
}
