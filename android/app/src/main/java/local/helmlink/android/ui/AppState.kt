package local.helmlink.android.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import local.helmlink.android.core.ApiClient
import local.helmlink.android.core.ApiException
import local.helmlink.android.core.AuthMode
import local.helmlink.android.core.BluetoothController
import local.helmlink.android.core.Caps
import local.helmlink.android.core.Device
import local.helmlink.android.core.DeviceIdentity
import local.helmlink.android.core.DiscoveredHost
import local.helmlink.android.core.HostPolicy
import local.helmlink.android.core.HostSession
import local.helmlink.android.core.LanDiscovery
import local.helmlink.android.core.LocalPolicy
import local.helmlink.android.core.PingResult
import local.helmlink.android.core.Roster
import local.helmlink.android.core.SecureVault
import local.helmlink.android.core.SecurityEvent
import local.helmlink.android.core.SharedScreenCapture
import local.helmlink.android.core.SignalClient
import local.helmlink.android.core.TrustStore
import local.helmlink.android.core.User
import local.helmlink.android.core.WebRtcRuntime
import local.helmlink.android.service.HostProjectionService
import local.helmlink.android.service.PhoneHostBridge
import local.helmlink.android.service.RemoteInputService
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.util.concurrent.ConcurrentHashMap

data class IncomingPrompt(
    val sessionId: String,
    val fromName: String,
    val fromPlatform: String,
    val mode: String,
    val decision: CompletableDeferred<Boolean>
)

class AppState(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val vault = SecureVault(context.applicationContext)
    val api = ApiClient(vault)
    val trust = TrustStore(vault)
    val localPolicy = LocalPolicy(vault)

    var identity: DeviceIdentity = DeviceIdentity.load(vault)
        private set

    var signal: SignalClient? = null
        private set

    var signedIn by mutableStateOf(api.isSignedIn)
    var user by mutableStateOf<User?>(api.currentUser)
    var serverUrl by mutableStateOf(api.serverUrl)
    var connectionState by mutableStateOf("idle")
    var roster by mutableStateOf(Roster.empty())
    var me by mutableStateOf<Device?>(api.currentDevice)
    var policy by mutableStateOf(localPolicy.get())
    var statusBanner by mutableStateOf<String?>(null)
    var sharing by mutableStateOf(false)
    var accessibilityEnabled by mutableStateOf(RemoteInputService.instance != null)
    var activeTarget by mutableStateOf<Device?>(null)
    var showSettings by mutableStateOf(false)
    var incomingPrompt by mutableStateOf<IncomingPrompt?>(null)
    var activeHostCount by mutableStateOf(0)
    var events by mutableStateOf<List<SecurityEvent>>(emptyList())
    var discoveredHosts by mutableStateOf<List<DiscoveredHost>>(emptyList())
    var discovering by mutableStateOf(false)
    var lastPing by mutableStateOf<PingResult?>(null)
    var wolMacs by mutableStateOf<Set<String>>(loadSavedMacs())
    var homeUrl by mutableStateOf(vault.get(KEY_HOME_URL) ?: "")
    var remoteUrl by mutableStateOf(vault.get(KEY_REMOTE_URL) ?: "")
    var wakeWebhookUrl by mutableStateOf(vault.get(KEY_WAKE_WEBHOOK) ?: "")
    var showDiagnostics by mutableStateOf(false)
    var showBluetooth by mutableStateOf(false)

    val bluetooth = BluetoothController()

    private var sharedCapture: SharedScreenCapture? = null
    private val hostSessions = ConcurrentHashMap<String, HostSession>()
    private var signalCollectJob: Job? = null
    private var stateCollectJob: Job? = null
    private var booted = false
    private var lastAutoScanAt = 0L

    private fun isTailscaleAddr(url: String): Boolean =
        Regex("^https?://100\\.(6[4-9]|[7-9]\\d|1[0-1]\\d|12[0-7])\\.").containsMatchIn(url)

    fun saveRemoteUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        remoteUrl = clean
        vault.put(KEY_REMOTE_URL, clean.ifEmpty { null })
    }

    fun saveWakeWebhookUrl(url: String) {
        val clean = url.trim()
        wakeWebhookUrl = clean
        vault.put(KEY_WAKE_WEBHOOK, clean.ifEmpty { null })
    }

    fun switchToUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        if (clean.isEmpty()) return
        updateServerUrl(clean)
        statusBanner = "Switched to $clean"
        if (api.isSignedIn && api.deviceToken != null) connectSignal()
    }

    private fun loadSavedMacs(): Set<String> {
        val raw = vault.get(KEY_WOL_MACS) ?: return emptySet()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun saveMacs(macs: Collection<String>) {
        if (macs.isEmpty()) return
        val merged = (wolMacs + macs.map { it.trim().lowercase() }.filter { it.isNotEmpty() }).toSet()
        wolMacs = merged
        val arr = JSONArray()
        merged.forEach { arr.put(it) }
        vault.put(KEY_WOL_MACS, arr.toString())
    }

    fun scanLan(autoSwitchIfOffline: Boolean = false) {
        if (discovering) return
        discovering = true
        scope.launch {
            try {
                val hosts = LanDiscovery.discover()
                discoveredHosts = hosts
                hosts.forEach {
                    saveMacs(it.macs)
                    it.tailscaleUrl?.let { ts -> saveRemoteUrl(ts) }
                }
                if (autoSwitchIfOffline) {
                    if (hosts.size == 1 && hosts[0].url != api.serverUrl) {
                        val found = hosts[0]
                        updateServerUrl(found.url)
                        statusBanner = "Auto-discovered ${found.name} on Home Wi-Fi — reconnecting..."
                        if (api.isSignedIn && api.deviceToken != null) connectSignal()
                    } else if (hosts.isEmpty() && remoteUrl.isNotBlank() && remoteUrl != api.serverUrl) {
                        updateServerUrl(remoteUrl)
                        statusBanner = "Away from home Wi-Fi — switching to Tailscale ($remoteUrl)..."
                        if (api.isSignedIn && api.deviceToken != null) connectSignal()
                    }
                }
            } finally {
                discovering = false
            }
        }
    }

    fun runPingCheck() {
        scope.launch {
            val res = LanDiscovery.pingHealth(api.serverUrl, api.http)
            lastPing = res
            if (res.ok) {
                if (res.macs.isNotEmpty()) saveMacs(res.macs)
                res.tailscaleUrl?.let { saveRemoteUrl(it) }
            }
        }
    }

    fun wakeSavedPc() {
        val macs = wolMacs
        val webhook = wakeWebhookUrl.trim()
        if (macs.isEmpty() && webhook.isEmpty()) {
            statusBanner = "Connect once on Wi-Fi (to save MAC) or add a Wake Webhook URL in Diagnostics."
            return
        }
        scope.launch {
            val notes = mutableListOf<String>()
            if (macs.isNotEmpty()) {
                val count = LanDiscovery.sendWakeOnLan(macs)
                notes.add(if (count > 0) "LAN WoL sent" else "LAN WoL failed")
            }
            if (webhook.isNotEmpty()) {
                val (_, msg) = LanDiscovery.triggerWakeWebhook(webhook, api.http)
                notes.add(msg)
            }
            statusBanner = notes.joinToString(" • ")
        }
    }

    fun ensureBooted() {
        accessibilityEnabled = RemoteInputService.instance != null
        if (booted) {
            signal?.nudge()
            return
        }
        booted = true
        if (!api.isSignedIn) return
        scope.launch {
            try {
                ensureDevice()
                connectSignal()
            } catch (e: Exception) {
                booted = false
                statusBanner = e.message
            }
        }
    }

    fun updateServerUrl(url: String, trimSlash: Boolean = true) {
        val clean = if (trimSlash) url.trim().trimEnd('/') else url
        serverUrl = clean
        val saved = clean.trim().trimEnd('/')
        if (saved.isNotEmpty()) {
            api.serverUrl = saved
            if (saved.startsWith("http://") || saved.startsWith("https://")) {
                if (isTailscaleAddr(saved)) {
                    saveRemoteUrl(saved)
                } else {
                    homeUrl = saved
                    vault.put(KEY_HOME_URL, saved)
                }
            }
        }
    }

    fun refreshAccessibility() {
        accessibilityEnabled = RemoteInputService.instance != null
    }

    private fun androidCaps(): Caps = Caps(
        host = true,
        control = true,
        input = if (RemoteInputService.instance != null) "touch" else "none",
        clipboard = true,
        files = true,
        apps = true
    )

    suspend fun signIn(email: String, password: String, totp: String? = null) {
        val u = api.login(email, password, totp)
        user = u
        statusBanner = null
        ensureDevice()
        signedIn = true
        connectSignal()
    }

    suspend fun signUp(email: String, password: String, name: String?) {
        val u = api.signup(email, password, name)
        user = u
        statusBanner = null
        ensureDevice()
        signedIn = true
        connectSignal()
    }

    fun retryConnect() {
        statusBanner = null
        scope.launch {
            try {
                ensureDevice()
                connectSignal()
            } catch (e: Exception) {
                statusBanner = e.message ?: "Could not connect to HelmLink server"
            }
        }
    }

    private suspend fun ensureDevice() {
        val stored = api.currentDevice
        if (api.deviceToken != null && stored?.publicKey == identity.publicKey) {
            me = stored
            return
        }
        val rawModel = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
            .trim()
            .replace(Regex("\\s+"), " ")
            .take(55)
        val res = api.call(
            "POST",
            "/devices",
            JSONObject()
                .put("name", rawModel.ifBlank { "Android Phone" })
                .put("platform", "android")
                .put("caps", androidCaps().toJson())
                .put("publicKey", identity.publicKey)
                .put("requireApproval", policy.requireApproval),
            AuthMode.USER
        )
        val devJson = res.getJSONObject("device")
        val token = res.getString("deviceToken")
        api.saveDevice(devJson, token)
        val dev = Device.fromJson(devJson)
        me = dev
        // Hardened C-1: lock local rootId immediately if registered as first device on account
        trust.pinSelf(dev.id, identity.publicKey, isRoot = dev.trusted && dev.endorsedBy == null)
    }

    private fun connectSignal() {
        val token = api.deviceToken ?: return
        signalCollectJob?.cancel()
        stateCollectJob?.cancel()
        signal?.close()

        val client = SignalClient(api.http, { api.serverUrl }, token)
        signal = client

        stateCollectJob = scope.launch {
            client.state.collect { st ->
                connectionState = st
                // Hardened H-1: NEVER wipe local trust pins (hl.pins) on server 4001/4003 disconnect!
                if (st == "revoked") {
                    stopSharing()
                    api.saveDevice(null, null)
                    statusBanner = "This phone was removed from the account. Local trust pins were preserved."
                } else if (st == "unauthorized") {
                    statusBanner = "Device token rejected by server. Sign out and sign back in if removed."
                } else if (st == "offline") {
                    val now = System.currentTimeMillis()
                    if (now - lastAutoScanAt > 30_000L) {
                        lastAutoScanAt = now
                        scanLan(autoSwitchIfOffline = true)
                    }
                }
            }
        }

        signalCollectJob = scope.launch {
            client.messages.collect { msg -> onSignalMessage(msg) }
        }

        client.connect()
    }

    private suspend fun onSignalMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "hello" -> {
                roster = Roster.fromJson(msg)
                me = msg.optJSONObject("device")?.let { Device.fromJson(it) } ?: me
                syncLocalPolicyMirror()
                runPingCheck()
            }
            "presence" -> {
                val id = msg.optString("deviceId")
                val online = msg.optBoolean("online")
                roster = roster.copy(
                    devices = roster.devices.map {
                        if (it.id == id) it.copy(online = online, lastSeenAt = if (!online) System.currentTimeMillis() else it.lastSeenAt)
                        else it
                    }
                )
            }
            "devices.changed", "device.trusted" -> refreshRoster()
            "device.pending" -> {
                refreshRoster()
                val name = msg.optJSONObject("device")?.optString("name").orEmpty()
                if (me?.trusted == true && name.isNotBlank()) {
                    statusBanner = "$name is waiting for approval."
                }
            }
            "session.incoming" -> onIncomingSession(msg)
            "session.end" -> {
                val sid = msg.optString("sessionId")
                if (incomingPrompt?.sessionId == sid) {
                    incomingPrompt?.decision?.complete(false)
                    incomingPrompt = null
                }
            }
        }
    }

    suspend fun refreshRoster() {
        try {
            val res = api.call("GET", "/devices", mode = AuthMode.DEVICE)
            roster = Roster.fromJson(res)
            val myId = api.currentDevice?.id
            me = roster.devices.firstOrNull { it.id == myId } ?: me
        } catch (_: Exception) {}
    }

    fun setLocalPolicy(allowControl: Boolean? = null, requireApproval: Boolean? = null) {
        policy = localPolicy.set(allowControl, requireApproval)
        if (!policy.allowControl) stopSharing()
        scope.launch { syncLocalPolicyMirror() }
    }

    private suspend fun syncLocalPolicyMirror() {
        try {
            api.call(
                "PATCH",
                "/devices/self",
                JSONObject()
                    .put("platform", "android")
                    .put("caps", androidCaps().toJson())
                    .put("allowControl", policy.allowControl)
                    .put("requireApproval", policy.requireApproval),
                AuthMode.DEVICE
            )
        } catch (_: Exception) {}
    }

    suspend fun approveDevice(target: Device) {
        val sig = identity.sign(DeviceIdentity.endorsementMessage(target.id, target.publicKey))
        api.call("POST", "/devices/${target.id}/approve", JSONObject().put("signature", sig), AuthMode.DEVICE)
        trust.pin(target.id, target.publicKey)
        statusBanner = "${target.name} approved and pinned."
        refreshRoster()
    }

    suspend fun removeDevice(target: Device) {
        api.call("DELETE", "/devices/${target.id}", mode = AuthMode.DEVICE)
        statusBanner = "${target.name} removed."
        refreshRoster()
    }

    suspend fun fetchIceServers(): List<PeerConnection.IceServer> {
        val arr: JSONArray? = try {
            api.call("GET", "/ice", mode = AuthMode.DEVICE).optJSONArray("iceServers")
        } catch (_: Exception) {
            signal?.lastHello?.optJSONArray("iceServers")
        }
        return WebRtcRuntime.parseIceServers(arr)
    }

    // ---------- Android Screen Hosting (Android 14+ safe: foreground service ready BEFORE MediaProjection) ----------
    fun startSharing(mediaProjectionIntent: Intent) {
        scope.launch {
            try {
                stopSharing()
                ContextCompat.startForegroundService(context, Intent(context, HostProjectionService::class.java))
                withTimeout(5_000L) {
                    HostProjectionService.isForegroundReady.first { it }
                }
                val (w, h) = RemoteInputService.screenSize(context)
                sharedCapture = SharedScreenCapture(
                    context = context,
                    projectionData = mediaProjectionIntent,
                    screenWidth = w,
                    screenHeight = h,
                    onSystemStopped = { scope.launch { stopSharing() } }
                )
                sharing = true
                refreshAccessibility()
                statusBanner = "Sharing active — verified devices can now request to view/control this phone."
                syncLocalPolicyMirror()
            } catch (e: Exception) {
                stopSharing()
                statusBanner = "Could not start screen sharing: ${e.message ?: "error"}"
            }
        }
    }

    fun stopSharing() {
        for (h in hostSessions.values.toList()) h.end("host-stopped")
        hostSessions.clear()
        activeHostCount = 0
        sharedCapture?.dispose()
        sharedCapture = null
        sharing = false
        try { context.stopService(Intent(context, HostProjectionService::class.java)) } catch (_: Exception) {}
    }

    private suspend fun onIncomingSession(msg: JSONObject) {
        val sid = msg.optString("sessionId")
        val from = msg.optJSONObject("from") ?: return
        val fromId = from.optString("id")
        val fromName = from.optString("name", "Device")
        val fromPlatform = from.optString("platform", "unknown")
        val mode = msg.optString("mode", "control")

        fun reject(reason: String) {
            signal?.send(JSONObject().put("type", "session.reject").put("sessionId", sid).put("reason", reason))
        }

        // Hardened C-2: enforce local Keystore policy & explicit sharing toggle ONLY!
        if (!sharing || sharedCapture == null) return reject("not-sharing")
        if (!localPolicy.canAcceptIncoming()) return reject("disabled")

        refreshRoster()

        // Hardened C-1: verify controller cryptographically against local root-locked pins BEFORE prompting!
        val peerKey = try {
            trust.keyFor(fromId, roster)
        } catch (_: Exception) {
            return reject("security-check-failed")
        }

        if (localPolicy.mustPromptUser()) {
            val def = CompletableDeferred<Boolean>()
            incomingPrompt = IncomingPrompt(sid, fromName, fromPlatform, mode, def)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            } catch (_: Exception) {}
            val accepted = try { def.await() } catch (_: Exception) { false }
            incomingPrompt = null
            if (!accepted) return reject("declined")
        }

        val sigClient = signal ?: return reject("offline")
        val capture = sharedCapture ?: return reject("not-sharing")
        sigClient.send(JSONObject().put("type", "session.accept").put("sessionId", sid))

        val host = HostSession(
            context = context,
            signal = sigClient,
            identity = identity,
            iceServers = fetchIceServers(),
            sessionId = sid,
            peerName = fromName,
            peerKey = peerKey,
            mode = mode,
            sharedVideoTrack = capture.videoTrack,
            handler = PhoneHostBridge(context, me?.name ?: "Android", mode == "control"),
            onQualityChange = { fps -> sharedCapture?.setCaptureFps(fps) },
            onEnded = {
                hostSessions.remove(sid)
                scope.launch { activeHostCount = hostSessions.size }
            }
        )
        hostSessions[sid] = host
        activeHostCount = hostSessions.size
        try {
            host.start()
        } catch (_: Exception) {
            host.end("host-error")
        }
    }

    suspend fun loadSecurityEvents() {
        try {
            val res = api.call("GET", "/me/events", mode = AuthMode.USER)
            val arr = res.optJSONArray("events") ?: JSONArray()
            events = (0 until arr.length()).map { SecurityEvent.fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) {}
    }

    suspend fun changePassword(current: String, next: String, revokeOthers: Boolean) {
        val body = JSONObject()
            .put("currentPassword", current)
            .put("newPassword", next)
            .put("revokeOtherDevices", revokeOthers)
        me?.id?.let { body.put("keepDeviceId", it) }
        val res = api.call("PATCH", "/me", body, AuthMode.USER)
        res.optJSONObject("user")?.let {
            api.updateStoredUser(it, res)
            user = User.fromJson(it)
        }
        statusBanner = "Password changed and previous access tokens revoked."
    }

    suspend fun signOut() {
        stopSharing()
        activeTarget = null
        showSettings = false
        signalCollectJob?.cancel()
        stateCollectJob?.cancel()
        signal?.close()
        signal = null
        api.logout(removeDevice = true)
        trust.clear()
        identity = DeviceIdentity.reset(vault)
        roster = Roster.empty()
        me = null
        user = null
        signedIn = false
        booted = false
    }

    suspend fun deleteAccount(password: String, totp: String?) {
        val body = JSONObject().put("password", password)
        if (!totp.isNullOrBlank()) body.put("totp", totp)
        api.call("DELETE", "/me", body, AuthMode.USER)
        signOut()
    }

    companion object {
        private const val KEY_WOL_MACS = "hl.wol_macs"
        private const val KEY_HOME_URL = "hl.home_url"
        private const val KEY_REMOTE_URL = "hl.remote_url"
        private const val KEY_WAKE_WEBHOOK = "hl.wake_webhook"
    }
}
