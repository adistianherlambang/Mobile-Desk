package id.mobiledesk.app.network

import android.os.Handler
import android.os.Looper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class IceConfigResult(
    val iceServers: List<PeerConnection.IceServer>,
    val turnEnabled: Boolean,
)

class SignalingClient(
    private val onConnected: () -> Unit,
    private val onDisconnected: (String?) -> Unit,
    private val onMessage: (JSONObject) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    private var activeServerUrl: String = ""
    private var activeDeviceId: String = ""
    private var activeDeviceName: String = ""
    private var shouldReconnect = false
    private var reconnectDelayMs = 1_500L

    private val reconnectRunnable = Runnable {
        if (shouldReconnect && activeServerUrl.isNotBlank()) {
            openSocket()
        }
    }

    private val pingRunnable = object : Runnable {
        override fun run() {
            if (webSocket != null) {
                send(JSONObject().put("type", "ping"))
                mainHandler.postDelayed(this, 25_000L)
            }
        }
    }

    fun connect(serverUrl: String, deviceId: String, deviceName: String) {
        activeServerUrl = serverUrl.trim().trimEnd('/')
        activeDeviceId = deviceId
        activeDeviceName = deviceName
        shouldReconnect = true
        reconnectDelayMs = 1_500L
        mainHandler.removeCallbacks(reconnectRunnable)
        closeSocketOnly()
        openSocket()
    }

    fun disconnect() {
        shouldReconnect = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(pingRunnable)
        closeSocketOnly()
    }

    fun send(payload: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return ws.send(payload.toString())
    }

    fun fetchIceServers(serverUrl: String, deviceId: String): IceConfigResult {
        val fallback = listOf(
            PeerConnection.IceServer.builder(
                listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"),
            ).createIceServer(),
        )
        return try {
            val body = JSONObject()
                .put("deviceId", deviceId)
                .toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("${serverUrl.trimEnd('/')}/api/ice-servers")
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return IceConfigResult(fallback, false)
                val raw = res.body?.string().orEmpty()
                val json = JSONObject(raw)
                val arr = json.optJSONArray("iceServers") ?: JSONArray()
                val servers = mutableListOf<PeerConnection.IceServer>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val urls = mutableListOf<String>()
                    val urlsField = item.opt("urls")
                    if (urlsField is JSONArray) {
                        for (j in 0 until urlsField.length()) {
                            urlsField.optString(j).takeIf { it.isNotBlank() }?.let(urls::add)
                        }
                    } else if (urlsField is String && urlsField.isNotBlank()) {
                        urls.add(urlsField)
                    }
                    if (urls.isEmpty()) continue
                    val builder = PeerConnection.IceServer.builder(urls)
                    val user = item.optString("username", "")
                    val cred = item.optString("credential", "")
                    if (user.isNotBlank()) builder.setUsername(user)
                    if (cred.isNotBlank()) builder.setPassword(cred)
                    servers.add(builder.createIceServer())
                }
                if (servers.isEmpty()) {
                    IceConfigResult(fallback, false)
                } else {
                    IceConfigResult(servers, json.optBoolean("turnEnabled", false))
                }
            }
        } catch (_: Exception) {
            IceConfigResult(fallback, false)
        }
    }

    private fun openSocket() {
        val wsScheme = if (activeServerUrl.startsWith("http://")) {
            activeServerUrl.replaceFirst("http://", "ws://")
        } else {
            activeServerUrl.replaceFirst("https://", "wss://")
        }
        val encodedName = URLEncoder.encode(activeDeviceName, Charsets.UTF_8.name())
        val req = Request.Builder()
            .url("$wsScheme/ws?id=$activeDeviceId&name=$encodedName")
            .build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectDelayMs = 1_500L
                mainHandler.post {
                    onConnected()
                    mainHandler.removeCallbacks(pingRunnable)
                    mainHandler.postDelayed(pingRunnable, 25_000L)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                if (json.optString("type") == "pong") return
                mainHandler.post { onMessage(json) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.post {
                    mainHandler.removeCallbacks(pingRunnable)
                    if (this@SignalingClient.webSocket === webSocket) {
                        this@SignalingClient.webSocket = null
                    }
                    onDisconnected(reason.takeIf { it.isNotBlank() && code != 1000 })
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post {
                    mainHandler.removeCallbacks(pingRunnable)
                    if (this@SignalingClient.webSocket === webSocket) {
                        this@SignalingClient.webSocket = null
                    }
                    onDisconnected(t.message ?: "Koneksi ke server terputus")
                    scheduleReconnect()
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, reconnectDelayMs)
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15_000L)
    }

    private fun closeSocketOnly() {
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "client_close")
    }
}
