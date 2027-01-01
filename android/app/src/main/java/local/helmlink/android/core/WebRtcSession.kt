package local.helmlink.android.core

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.random.Random

class SessionException(message: String, val code: String) : Exception(message)

/**
 * Shared WebRTC factory & EglBase singleton for the Android app.
 */
object WebRtcRuntime {
    @Volatile
    private var initialized = false

    val eglBase: EglBase by lazy { EglBase.create() }
    lateinit var factory: PeerConnectionFactory
        private set

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val encoder = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoder = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()
        initialized = true
    }

    fun parseIceServers(arr: JSONArray?): List<PeerConnection.IceServer> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urls = mutableListOf<String>()
            val uArr = o.optJSONArray("urls")
            if (uArr != null) {
                for (j in 0 until uArr.length()) urls.add(uArr.getString(j))
            } else {
                val uStr = o.optString("urls")
                if (uStr.isNotBlank()) urls.add(uStr)
            }
            if (urls.isEmpty()) continue
            val b = PeerConnection.IceServer.builder(urls)
            val user = o.optString("username")
            val cred = o.optString("credential")
            if (user.isNotBlank()) b.setUsername(user)
            if (cred.isNotBlank()) b.setPassword(cred)
            out.add(b.createIceServer())
        }
        return out
    }
}

/**
 * Owns a single MediaProjection capture pipeline while sharing is enabled.
 * Android 14+ (API 34+) forbids reusing a MediaProjection Intent token across sessions,
 * so AppState creates ONE SharedScreenCapture after HostProjectionService is foreground,
 * and attaches its VideoTrack to each verified HostSession.
 */
/**
 * Reorders H.264 payload types to the front of the m=video line so both Android
 * MediaCodec and Windows desktop GPUs prefer hardware-accelerated H.264 while
 * keeping VP8/VP9/AV1 intact as automatic fallbacks.
 */
fun preferH264Sdp(sdp: String): String {
    val lines = sdp.split("\r\n").toMutableList()
    val h264Pts = linkedSetOf<String>()
    val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+H264/", RegexOption.IGNORE_CASE)
    for (line in lines) {
        val m = rtpmapRegex.find(line) ?: continue
        h264Pts.add(m.groupValues[1])
    }
    if (h264Pts.isEmpty()) return sdp
    for (i in lines.indices) {
        if (!lines[i].startsWith("m=video ")) continue
        val parts = lines[i].split(" ")
        if (parts.size <= 3) continue
        val header = parts.subList(0, 3)
        val pts = parts.subList(3, parts.size)
        val preferred = pts.filter { it in h264Pts }
        val others = pts.filter { it !in h264Pts }
        if (preferred.isNotEmpty()) {
            lines[i] = (header + preferred + others).joinToString(" ")
        }
        break
    }
    return lines.joinToString("\r\n")
}

class SharedScreenCapture(
    context: Context,
    projectionData: Intent,
    screenWidth: Int,
    screenHeight: Int,
    private val onSystemStopped: () -> Unit
) {
    private val surfaceHelper: SurfaceTextureHelper
    private val videoSource: VideoSource
    private val capturer: ScreenCapturerAndroid
    private val capW: Int
    private val capH: Int
    val videoTrack: VideoTrack

    @Volatile
    private var disposed = false

    init {
        WebRtcRuntime.ensureInitialized(context)
        // Default 720p-class @ 60 fps capture for ultra-smooth low-latency PC viewing
        capW = (screenWidth / 2).coerceIn(480, 720)
        capH = (screenHeight / 2).coerceIn(854, 1280)
        surfaceHelper = SurfaceTextureHelper.create("HelmLinkCapture", WebRtcRuntime.eglBase.eglBaseContext)
        videoSource = WebRtcRuntime.factory.createVideoSource(true)
        capturer = ScreenCapturerAndroid(projectionData, object : MediaProjection.Callback() {
            override fun onStop() {
                if (!disposed) onSystemStopped()
            }
        })
        capturer.initialize(surfaceHelper, context.applicationContext, videoSource.capturerObserver)
        capturer.startCapture(capW, capH, 60)
        videoTrack = WebRtcRuntime.factory.createVideoTrack("helmlink-screen", videoSource)
        videoTrack.setEnabled(true)
    }

    fun setCaptureFps(fps: Int) {
        if (disposed) return
        try {
            capturer.changeCaptureFormat(capW, capH, fps.coerceIn(10, 60))
        } catch (_: Exception) {}
    }

    @Synchronized
    fun dispose() {
        if (disposed) return
        disposed = true
        try { capturer.stopCapture() } catch (_: Exception) {}
        try { capturer.dispose() } catch (_: Exception) {}
        try { videoTrack.dispose() } catch (_: Exception) {}
        try { videoSource.dispose() } catch (_: Exception) {}
        try { surfaceHelper.dispose() } catch (_: Exception) {}
    }
}

fun rejectMessage(reason: String?): String = when {
    reason == null -> "Session ended."
    reason.startsWith("security-check-failed") -> "Security check failed: device identity could not be verified ($reason)."
    else -> when (reason) {
        "declined" -> "The request was declined on the host device."
        "timeout" -> "No response from the host device."
        "offline" -> "That device is offline."
        "disabled" -> "Remote access is turned off locally on that device."
        "untrusted_source" -> "Approve this phone from a trusted device first."
        "untrusted_target" -> "That device is still awaiting approval."
        "not_host" -> "That device cannot host sessions."
        "busy" -> "Too many pending requests on that device."
        "peer-disconnected" -> "The remote device disconnected."
        "connection-failed" -> "Peer-to-peer connection failed."
        "connect-timeout" -> "Timed out establishing encrypted WebRTC link."
        "host-stopped" -> "The session was ended on the host."
        "not-sharing" -> "Screen sharing is turned off on that phone."
        else -> "Session ended ($reason)."
    }
}

private const val FILE_CHUNK = 16 * 1024
private const val HIGH_WATER = 1024L * 1024L

private fun frameChunk(xid: Int, data: ByteArray, offset: Int, len: Int): ByteBuffer {
    val buf = ByteBuffer.allocate(4 + len).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(xid)
    buf.put(data, offset, len)
    buf.flip()
    return buf
}

private suspend fun PeerConnection.createOfferSuspend(): SessionDescription {
    val def = CompletableDeferred<SessionDescription>()
    createOffer(object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) { def.complete(sdp) }
        override fun onCreateFailure(err: String?) { def.completeExceptionally(Exception(err ?: "createOffer failed")) }
        override fun onSetSuccess() {}
        override fun onSetFailure(err: String?) {}
    }, MediaConstraints())
    return def.await()
}

private suspend fun PeerConnection.createAnswerSuspend(): SessionDescription {
    val def = CompletableDeferred<SessionDescription>()
    createAnswer(object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) { def.complete(sdp) }
        override fun onCreateFailure(err: String?) { def.completeExceptionally(Exception(err ?: "createAnswer failed")) }
        override fun onSetSuccess() {}
        override fun onSetFailure(err: String?) {}
    }, MediaConstraints())
    return def.await()
}

private suspend fun PeerConnection.setLocalDescriptionSuspend(sdp: SessionDescription) {
    val def = CompletableDeferred<Unit>()
    setLocalDescription(object : SdpObserver {
        override fun onSetSuccess() { def.complete(Unit) }
        override fun onSetFailure(err: String?) { def.completeExceptionally(Exception(err ?: "setLocalDescription failed")) }
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onCreateFailure(p0: String?) {}
    }, sdp)
    def.await()
}

private suspend fun PeerConnection.setRemoteDescriptionSuspend(sdp: SessionDescription) {
    val def = CompletableDeferred<Unit>()
    setRemoteDescription(object : SdpObserver {
        override fun onSetSuccess() { def.complete(Unit) }
        override fun onSetFailure(err: String?) { def.completeExceptionally(Exception(err ?: "setRemoteDescription failed")) }
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onCreateFailure(p0: String?) {}
    }, sdp)
    def.await()
}

/**
 * ControllerSession: controls a remote Desktop PC or Android phone from this Android phone.
 */
class ControllerSession(
    context: Context,
    private val signal: SignalClient,
    private val identity: DeviceIdentity,
    private val iceServers: List<PeerConnection.IceServer>,
    val target: Device,
    private val peerKey: String,
    val mode: String = "control"
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pc: PeerConnection? = null
    private val channels = ConcurrentHashMap<String, DataChannel>()
    private val pendingCandidates = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private var signalJob: Job? = null

    private val rpcCounter = AtomicInteger(1)
    private val pendingRpcs = ConcurrentHashMap<Int, CompletableDeferred<Any?>>()
    private val downloads = ConcurrentHashMap<Int, DownloadTask>()

    @Volatile var sessionId: String = ""
        private set
    @Volatile var closed: Boolean = false
        private set

    private val _status = MutableStateFlow("Starting")
    val status: StateFlow<String> = _status

    private val _linkCode = MutableStateFlow<String?>(null)
    val linkCode: StateFlow<String?> = _linkCode

    private val _videoTrack = MutableStateFlow<VideoTrack?>(null)
    val videoTrack: StateFlow<VideoTrack?> = _videoTrack

    private val _hostInfo = MutableStateFlow<JSONObject?>(null)
    val hostInfo: StateFlow<JSONObject?> = _hostInfo

    private val _endedReason = MutableStateFlow<String?>(null)
    val endedReason: StateFlow<String?> = _endedReason

    private val _events = MutableSharedFlow<Pair<String, JSONObject?>>(extraBufferCapacity = 32)
    val events: SharedFlow<Pair<String, JSONObject?>> = _events

    private val readyDeferred = CompletableDeferred<JSONObject>()

    suspend fun start(): JSONObject {
        WebRtcRuntime.ensureInitialized(appContext)
        val ref = Random.nextInt(1, Int.MAX_VALUE).toString(36)
        val sent = signal.send(
            JSONObject()
                .put("type", "session.request")
                .put("to", target.id)
                .put("mode", mode)
                .put("ref", ref)
        )
        if (!sent) throw SessionException("Not connected to HelmLink server", "offline")
        _status.value = "Calling ${target.name}..."

        val first = try {
            signal.waitFor(15_000L) { m ->
                m.optString("ref") == ref && (m.optString("type") == "session.pending" || m.optString("type") == "session.rejected")
            }
        } catch (_: Exception) {
            throw SessionException("Server did not respond in time.", "timeout")
        }

        if (first.optString("type") == "session.rejected") {
            val r = first.optString("reason", "rejected")
            throw SessionException(first.optString("message").ifBlank { rejectMessage(r) }, r)
        }

        sessionId = first.optString("sessionId")
        _status.value = if (target.requireApproval) "Waiting for approval on ${target.name}..." else "Waiting on ${target.name}..."
        listenSignals()

        val decided = try {
            signal.waitFor(60_000L) { m ->
                m.optString("sessionId") == sessionId &&
                    m.optString("type") in setOf("session.accepted", "session.rejected", "session.end")
            }
        } catch (_: Exception) {
            JSONObject().put("type", "session.rejected").put("reason", "timeout")
        }

        if (decided.optString("type") != "session.accepted") {
            val r = decided.optString("reason", "rejected")
            end(r, remote = true)
            throw SessionException(rejectMessage(r), r)
        }

        _status.value = "Securing peer link..."
        createPeerConnection()

        return try {
            withTimeout(45_000L) { readyDeferred.await() }
        } catch (e: Exception) {
            if (!closed) end("connect-timeout")
            throw (e as? SessionException) ?: SessionException(rejectMessage(_endedReason.value ?: "connect-timeout"), "connect-timeout")
        }
    }

    private fun createPeerConnection() {
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        pc = WebRtcRuntime.factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                signal.send(
                    JSONObject()
                        .put("type", "signal")
                        .put("sessionId", sessionId)
                        .put(
                            "data",
                            JSONObject().put(
                                "candidate",
                                JSONObject()
                                    .put("candidate", candidate.sdp)
                                    .put("sdpMid", candidate.sdpMid)
                                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                            )
                        )
                )
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (newState == PeerConnection.PeerConnectionState.FAILED) end("connection-failed")
            }

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track() as? VideoTrack ?: return
                track.setEnabled(true)
                _videoTrack.value = track
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() as? VideoTrack ?: return
                track.setEnabled(true)
                _videoTrack.value = track
            }

            override fun onDataChannel(dc: DataChannel) {
                bindChannel(dc)
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        })
    }

    private fun listenSignals() {
        signalJob = scope.launch {
            signal.messages.collect { m ->
                if (m.optString("sessionId") != sessionId) return@collect
                when (m.optString("type")) {
                    "signal" -> m.optJSONObject("data")?.let { onSignal(it) }
                    "session.end" -> end(m.optString("reason", "ended"), remote = true)
                }
            }
        }
    }

    private suspend fun onSignal(data: JSONObject) {
        try {
            val sdpObj = data.optJSONObject("sdp")
            if (sdpObj != null && sdpObj.optString("type") == "offer") {
                val offerSdp = sdpObj.optString("sdp")
                val sig = data.optString("sig")
                val ok = DeviceIdentity.verify(peerKey, DeviceIdentity.handshakeMessage(sessionId, "offer", offerSdp), sig)
                if (!ok) {
                    end("security-check-failed:offer:bad-sig")
                    return
                }
                val peer = pc ?: return
                peer.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                flushCandidates()
                val answer = peer.createAnswerSuspend()
                val preferredAnswer = SessionDescription(answer.type, preferH264Sdp(answer.description))
                try {
                    peer.setLocalDescriptionSuspend(preferredAnswer)
                } catch (_: Exception) {
                    peer.setLocalDescriptionSuspend(answer)
                }
                val localSdp = peer.localDescription.description
                val mySig = identity.sign(DeviceIdentity.handshakeMessage(sessionId, "answer", localSdp))
                signal.send(
                    JSONObject()
                        .put("type", "signal")
                        .put("sessionId", sessionId)
                        .put(
                            "data",
                            JSONObject()
                                .put("sdp", JSONObject().put("type", "answer").put("sdp", localSdp))
                                .put("sig", mySig)
                        )
                )
                _linkCode.value = DeviceIdentity.linkCode(offerSdp, localSdp)
            } else {
                val c = data.optJSONObject("candidate") ?: return
                val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
                if (!remoteSet) {
                    synchronized(pendingCandidates) { pendingCandidates.add(cand) }
                } else {
                    pc?.addIceCandidate(cand)
                }
            }
        } catch (_: Exception) {
            if (!closed) end("signal-error")
        }
    }

    private fun flushCandidates() {
        remoteSet = true
        val copy = synchronized(pendingCandidates) {
            val list = pendingCandidates.toList()
            pendingCandidates.clear()
            list
        }
        for (c in copy) pc?.addIceCandidate(c)
    }

    private fun bindChannel(dc: DataChannel) {
        val label = dc.label()
        channels[label] = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) maybeReady()
                if (dc.state() == DataChannel.State.CLOSED && label == "ctl" && !closed) {
                    end("channel-closed", remote = true)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                if (label == "file" && buffer.binary) {
                    onFileFrame(bytes)
                    return
                }
                if (label != "ctl") return
                val m = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { return }
                when (m.optString("t")) {
                    "hello" -> {
                        _hostInfo.value = m
                        maybeReady()
                    }
                    "res" -> {
                        val def = pendingRpcs.remove(m.optInt("id")) ?: return
                        if (m.optBoolean("ok")) def.complete(m.opt("r"))
                        else def.completeExceptionally(SessionException(m.optString("e", "Request failed"), "remote"))
                    }
                    "evt" -> {
                        val ev = m.optString("e")
                        val payload = m.optJSONObject("r")
                        if (ev == "fx.error" && payload != null) {
                            downloads.remove(payload.optInt("xid"))?.abort(payload.optString("e", "Download failed"))
                        }
                        _events.tryEmit(ev to payload)
                    }
                }
            }
        })
        if (dc.state() == DataChannel.State.OPEN) maybeReady()
    }

    private fun maybeReady() {
        val openAll = listOf("ctl", "input", "file").all { channels[it]?.state() == DataChannel.State.OPEN }
        val info = _hostInfo.value
        if (openAll && info != null && !readyDeferred.isCompleted) {
            readyDeferred.complete(info)
        }
    }

    fun sendInput(event: JSONObject) {
        val dc = channels["input"] ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = event.toString().toByteArray(Charsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    suspend fun callRpc(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 30_000L): Any? {
        val dc = channels["ctl"] ?: throw SessionException("Control channel not open", "closed")
        val id = rpcCounter.getAndIncrement()
        val def = CompletableDeferred<Any?>()
        pendingRpcs[id] = def
        val msg = JSONObject().put("t", "req").put("id", id).put("m", method).put("p", params)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(msg.toString().toByteArray(Charsets.UTF_8)), false))
        return try {
            withTimeout(timeoutMs) { def.await() }
        } catch (e: Exception) {
            pendingRpcs.remove(id)
            throw if (e is SessionException) e else SessionException("$method timed out", "timeout")
        }
    }

    /**
     * Streams a remote file directly to disk inside destDir (no RAM buffering, path-traversal safe).
     */
    suspend fun downloadFile(
        remotePath: String,
        destDir: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File {
        val meta = callRpc("fs.download", JSONObject().put("path", remotePath)) as? JSONObject
            ?: throw SessionException("Invalid download response", "remote")
        val xid = meta.getInt("xid")
        val name = SafePaths.sanitizeFileName(meta.optString("name", "download.bin"))
        val size = meta.optLong("size", 0L)
        if (size < 0L || size > SafePaths.MAX_TRANSFER_BYTES) {
            throw SessionException("File exceeds ${SafePaths.MAX_TRANSFER_BYTES / (1024 * 1024)} MB safety cap", "too_large")
        }
        if (!destDir.exists()) destDir.mkdirs()
        if (size == 0L) {
            val emptyFile = SafePaths.resolveUniqueChild(destDir, name)
            emptyFile.createNewFile()
            return emptyFile
        }
        val partFile = File.createTempFile("hl-dl-", ".part", destDir)
        val task = DownloadTask(name, size, destDir, partFile, onProgress)
        downloads[xid] = task
        return try {
            task.done.await()
        } catch (e: Exception) {
            downloads.remove(xid)?.abort(e.message ?: "Download cancelled")
            throw e
        }
    }

    private fun onFileFrame(bytes: ByteArray) {
        if (bytes.size < 4) return
        val xid = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val task = downloads[xid] ?: return
        val payloadLen = bytes.size - 4
        if (task.written + payloadLen > SafePaths.MAX_TRANSFER_BYTES || task.written + payloadLen > task.size + FILE_CHUNK) {
            downloads.remove(xid)?.abort("Remote peer exceeded declared file size")
            return
        }
        try {
            task.out.write(bytes, 4, payloadLen)
            task.written += payloadLen
            task.onProgress(task.written, task.size)
            if (task.written >= task.size) {
                downloads.remove(xid)
                task.finish()
            }
        } catch (e: Exception) {
            downloads.remove(xid)?.abort(e.message ?: "Disk write error")
        }
    }

    private var lastBytesReceived: Long = -1L
    private var lastStatsMs: Long = -1L

    data class SessionStats(val rttMs: Int?, val fps: Int?, val kbps: Int?, val relay: Boolean)

    suspend fun readStats(): SessionStats? {
        val peer = pc ?: return null
        val def = CompletableDeferred<SessionStats?>()
        peer.getStats { report ->
            try {
                var rttMs: Int? = null
                var fps: Int? = null
                var kbps: Int? = null
                var relay = false
                var selectedPairId: String? = null
                for (s in report.statsMap.values) {
                    if (s.type == "transport") {
                        selectedPairId = s.members["selectedCandidatePairId"] as? String
                    }
                }
                for (s in report.statsMap.values) {
                    if (s.type == "candidate-pair") {
                        val state = s.members["state"] as? String
                        val nominated = s.members["nominated"] as? Boolean ?: false
                        if (s.id == selectedPairId || (selectedPairId == null && nominated && state == "succeeded")) {
                            val rtt = (s.members["currentRoundTripTime"] as? Number)?.toDouble()
                            if (rtt != null) rttMs = (rtt * 1000.0).toInt()
                            val localId = s.members["localCandidateId"] as? String
                            val remoteId = s.members["remoteCandidateId"] as? String
                            val lt = localId?.let { report.statsMap[it]?.members?.get("candidateType") as? String }
                            val rt = remoteId?.let { report.statsMap[it]?.members?.get("candidateType") as? String }
                            relay = lt == "relay" || rt == "relay"
                        }
                    }
                    if (s.type == "inbound-rtp" && s.members["kind"] == "video") {
                        fps = (s.members["framesPerSecond"] as? Number)?.toInt()
                        val bytes = (s.members["bytesReceived"] as? Number)?.toLong()
                        val now = System.currentTimeMillis()
                        if (bytes != null) {
                            if (lastBytesReceived >= 0L && lastStatsMs > 0L && now > lastStatsMs) {
                                val dtSec = (now - lastStatsMs) / 1000.0
                                kbps = (((bytes - lastBytesReceived) * 8.0) / dtSec / 1000.0).toInt()
                            }
                            lastBytesReceived = bytes
                            lastStatsMs = now
                        }
                    }
                }
                def.complete(SessionStats(rttMs, fps, kbps, relay))
            } catch (_: Exception) {
                def.complete(null)
            }
        }
        return try {
            withTimeout(2_000L) { def.await() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Streams a local InputStream straight over the file DataChannel without loading the whole file into RAM.
     */
    suspend fun uploadStream(
        dir: String?,
        name: String,
        size: Long,
        inputStream: InputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): String {
        if (size < 0L || size > SafePaths.MAX_TRANSFER_BYTES) {
            throw SessionException("File exceeds ${SafePaths.MAX_TRANSFER_BYTES / (1024 * 1024)} MB limit", "too_large")
        }
        val res = callRpc(
            "fs.upload",
            JSONObject().put("dir", dir ?: JSONObject.NULL).put("name", SafePaths.sanitizeFileName(name)).put("size", size)
        ) as? JSONObject ?: throw SessionException("Invalid upload response", "remote")
        val xid = res.getInt("xid")
        val savedDef = CompletableDeferred<String>()
        val sub = scope.launch {
            events.collect { (ev, payload) ->
                if (payload?.optInt("xid") != xid) return@collect
                if (ev == "fx.saved") savedDef.complete(payload.optString("path"))
                if (ev == "fx.error") savedDef.completeExceptionally(SessionException(payload.optString("e", "Upload failed"), "remote"))
            }
        }
        try {
            val dc = channels["file"] ?: throw SessionException("File channel closed", "closed")
            val buf = ByteArray(FILE_CHUNK)
            var sent = 0L
            BufferedInputStream(inputStream, 32 * 1024).use { inp ->
                while (sent < size) {
                    if (dc.state() != DataChannel.State.OPEN) throw SessionException("Connection closed during upload", "closed")
                    val toRead = min(FILE_CHUNK.toLong(), size - sent).toInt()
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) throw SessionException("File ended early", "short_read")
                    while (dc.bufferedAmount() > HIGH_WATER) delay(8)
                    dc.send(DataChannel.Buffer(frameChunk(xid, buf, 0, n), true))
                    sent += n
                    onProgress(sent, size)
                }
            }
            return withTimeout(120_000L) { savedDef.await() }
        } finally {
            sub.cancel()
        }
    }

    suspend fun uploadFile(dir: String?, name: String, data: ByteArray, onProgress: (Int, Int) -> Unit = { _, _ -> }): String {
        if (data.size.toLong() > SafePaths.MAX_TRANSFER_BYTES) {
            throw SessionException("File exceeds safety limit", "too_large")
        }
        val res = callRpc(
            "fs.upload",
            JSONObject().put("dir", dir ?: JSONObject.NULL).put("name", SafePaths.sanitizeFileName(name)).put("size", data.size)
        ) as? JSONObject ?: throw SessionException("Invalid upload response", "remote")
        val xid = res.getInt("xid")
        val savedDef = CompletableDeferred<String>()
        val sub = scope.launch {
            events.collect { (ev, payload) ->
                if (payload?.optInt("xid") != xid) return@collect
                if (ev == "fx.saved") savedDef.complete(payload.optString("path"))
                if (ev == "fx.error") savedDef.completeExceptionally(SessionException(payload.optString("e", "Upload failed"), "remote"))
            }
        }
        try {
            val dc = channels["file"] ?: throw SessionException("File channel closed", "closed")
            var off = 0
            while (off < data.size) {
                if (dc.state() != DataChannel.State.OPEN) throw SessionException("Connection closed during upload", "closed")
                while (dc.bufferedAmount() > HIGH_WATER) delay(10)
                val len = min(FILE_CHUNK, data.size - off)
                dc.send(DataChannel.Buffer(frameChunk(xid, data, off, len), true))
                off += len
                onProgress(off, data.size)
            }
            return withTimeout(120_000L) { savedDef.await() }
        } finally {
            sub.cancel()
        }
    }

    fun end(reason: String = "ended", remote: Boolean = false) {
        if (closed) return
        closed = true
        _endedReason.value = reason
        if (!remote && sessionId.isNotEmpty()) {
            signal.send(JSONObject().put("type", "session.end").put("sessionId", sessionId).put("reason", reason))
        }
        signalJob?.cancel()
        if (!readyDeferred.isCompleted) {
            readyDeferred.completeExceptionally(SessionException(rejectMessage(reason), reason))
        }
        for (d in pendingRpcs.values) d.completeExceptionally(SessionException("Session ended", "closed"))
        pendingRpcs.clear()
        for (d in downloads.values) d.abort("Session ended")
        downloads.clear()
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
        scope.cancel()
    }

    private class DownloadTask(
        val name: String,
        val size: Long,
        val destDir: File,
        val partFile: File,
        val onProgress: (Long, Long) -> Unit
    ) {
        val out = BufferedOutputStream(FileOutputStream(partFile), 32 * 1024)
        var written: Long = 0L
        val done = CompletableDeferred<File>()

        fun finish() {
            try {
                out.flush()
                out.close()
                val target = SafePaths.resolveUniqueChild(destDir, name)
                if (!partFile.renameTo(target)) {
                    partFile.copyTo(target, overwrite = false)
                    partFile.delete()
                }
                done.complete(target)
            } catch (e: Exception) {
                try { partFile.delete() } catch (_: Exception) {}
                done.completeExceptionally(e)
            }
        }

        fun abort(reason: String) {
            try { out.close() } catch (_: Exception) {}
            try { partFile.delete() } catch (_: Exception) {}
            if (!done.isCompleted) done.completeExceptionally(SessionException(reason, "closed"))
        }
    }
}

interface PhoneHostHandler {
    fun hello(): JSONObject
    fun onInput(ev: JSONObject)
    suspend fun onRpc(method: String, params: JSONObject): Any?
    fun openRead(path: String): Pair<JSONObject, File>
    fun saveUpload(dir: String?, name: String, stagedFile: File): String
}

/**
 * HostSession: attaches the shared MediaProjection VideoTrack and serves verified input/RPCs.
 * Does NOT own or dispose the shared VideoTrack (owned by AppState's SharedScreenCapture).
 */
class HostSession(
    context: Context,
    private val signal: SignalClient,
    private val identity: DeviceIdentity,
    private val iceServers: List<PeerConnection.IceServer>,
    val sessionId: String,
    val peerName: String,
    private val peerKey: String,
    val mode: String,
    private val sharedVideoTrack: VideoTrack,
    private val handler: PhoneHostHandler,
    private val onQualityChange: (Int) -> Unit = {},
    private val onEnded: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pc: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private val channels = ConcurrentHashMap<String, DataChannel>()
    private val pendingCandidates = mutableListOf<IceCandidate>()
    private val uploads = ConcurrentHashMap<Int, IncomingUpload>()
    private val nextXid = AtomicInteger(1)
    private var offerSdp: String = ""
    private var remoteSet = false
    private var signalJob: Job? = null

    @Volatile var closed = false
        private set

    private val _linkCode = MutableStateFlow<String?>(null)
    val linkCode: StateFlow<String?> = _linkCode

    suspend fun start() {
        WebRtcRuntime.ensureInitialized(appContext)
        listenSignals()

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val peer = WebRtcRuntime.factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                signal.send(
                    JSONObject()
                        .put("type", "signal")
                        .put("sessionId", sessionId)
                        .put(
                            "data",
                            JSONObject().put(
                                "candidate",
                                JSONObject()
                                    .put("candidate", candidate.sdp)
                                    .put("sdpMid", candidate.sdpMid)
                                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                            )
                        )
                )
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (newState == PeerConnection.PeerConnectionState.FAILED) end("connection-failed")
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: throw SessionException("Could not create WebRTC PeerConnection", "host-error")
        pc = peer

        videoSender = peer.addTrack(sharedVideoTrack, listOf("helmlink-stream"))
        applyQuality(3_500_000, 60, 1.0)

        for (label in listOf("ctl", "input", "file")) {
            val dc = peer.createDataChannel(label, DataChannel.Init().apply { ordered = true })
            channels[label] = dc
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(prev: Long) {}
                override fun onStateChange() {
                    if (label == "ctl" && dc.state() == DataChannel.State.OPEN) {
                        sendCtl(JSONObject(handler.hello().toString()).put("t", "hello"))
                    }
                    if (label == "ctl" && dc.state() == DataChannel.State.CLOSED && !closed) {
                        end("channel-closed", remote = true)
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    when (label) {
                        "input" -> if (mode == "control") {
                            try { handler.onInput(JSONObject(String(bytes, Charsets.UTF_8))) } catch (_: Exception) {}
                        }
                        "ctl" -> scope.launch { onCtl(String(bytes, Charsets.UTF_8)) }
                        "file" -> if (buffer.binary) onFileFrame(bytes)
                    }
                }
            })
        }

        val offer = peer.createOfferSuspend()
        val preferredOffer = SessionDescription(offer.type, preferH264Sdp(offer.description))
        try {
            peer.setLocalDescriptionSuspend(preferredOffer)
        } catch (_: Exception) {
            peer.setLocalDescriptionSuspend(offer)
        }
        offerSdp = peer.localDescription.description
        val sig = identity.sign(DeviceIdentity.handshakeMessage(sessionId, "offer", offerSdp))
        signal.send(
            JSONObject()
                .put("type", "signal")
                .put("sessionId", sessionId)
                .put(
                    "data",
                    JSONObject()
                        .put("sdp", JSONObject().put("type", "offer").put("sdp", offerSdp))
                        .put("sig", sig)
                )
        )
    }

    private fun listenSignals() {
        signalJob = scope.launch {
            signal.messages.collect { m ->
                if (m.optString("sessionId") != sessionId) return@collect
                when (m.optString("type")) {
                    "signal" -> m.optJSONObject("data")?.let { onSignal(it) }
                    "session.end" -> end(m.optString("reason", "ended"), remote = true)
                }
            }
        }
    }

    private suspend fun onSignal(data: JSONObject) {
        try {
            val sdpObj = data.optJSONObject("sdp")
            if (sdpObj != null && sdpObj.optString("type") == "answer") {
                val answerSdp = sdpObj.optString("sdp")
                val sig = data.optString("sig")
                val ok = DeviceIdentity.verify(peerKey, DeviceIdentity.handshakeMessage(sessionId, "answer", answerSdp), sig)
                if (!ok) {
                    end("security-check-failed:answer:bad-sig")
                    return
                }
                pc?.setRemoteDescriptionSuspend(SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
                remoteSet = true
                val copy = synchronized(pendingCandidates) {
                    val l = pendingCandidates.toList()
                    pendingCandidates.clear()
                    l
                }
                for (c in copy) pc?.addIceCandidate(c)
                _linkCode.value = DeviceIdentity.linkCode(offerSdp, answerSdp)
            } else {
                val c = data.optJSONObject("candidate") ?: return
                val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
                if (!remoteSet) synchronized(pendingCandidates) { pendingCandidates.add(cand) }
                else pc?.addIceCandidate(cand)
            }
        } catch (_: Exception) {
            if (!closed) end("signal-error")
        }
    }

    private fun applyQuality(maxBitrate: Int, maxFps: Int, scaleDown: Double = 1.0) {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            val enc = params.encodings.firstOrNull()
            if (enc != null) {
                if (maxBitrate > 0) enc.maxBitrateBps = maxBitrate
                if (maxFps > 0) enc.maxFramerate = maxFps.coerceIn(10, 60)
                enc.scaleResolutionDownBy = scaleDown.coerceAtLeast(1.0)
            }
            sender.parameters = params
        } catch (_: Exception) {}
        if (maxFps > 0) onQualityChange(maxFps.coerceIn(10, 60))
    }

    private fun sendCtl(obj: JSONObject) {
        val dc = channels["ctl"] ?: return
        if (dc.state() == DataChannel.State.OPEN) {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(obj.toString().toByteArray(Charsets.UTF_8)), false))
        }
    }

    private suspend fun onCtl(text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        if (m.optString("t") != "req") return
        val id = m.optInt("id")
        val method = m.optString("m")
        val p = m.optJSONObject("p") ?: JSONObject()
        fun reply(ok: Boolean, r: Any? = null, e: String? = null) {
            val out = JSONObject().put("t", "res").put("id", id).put("ok", ok)
            if (r != null) out.put("r", r)
            if (e != null) out.put("e", e)
            sendCtl(out)
        }
        try {
            if (mode != "control" && method !in setOf("quality.set", "screen.list")) {
                throw SessionException("This is a view-only session", "view")
            }
            when (method) {
                "quality.set" -> {
                    val br = p.optInt("maxBitrate", 3_500_000)
                    val fps = p.optInt("maxFps", 60)
                    val sd = p.optDouble("scaleDown", 1.0)
                    applyQuality(br, fps, if (sd.isNaN()) 1.0 else sd)
                    reply(true, JSONObject())
                }
                "fs.download" -> {
                    val (meta, file) = handler.openRead(p.optString("path"))
                    val xid = nextXid.getAndIncrement()
                    reply(true, meta.put("xid", xid))
                    scope.launch {
                        try {
                            val dc = channels["file"] ?: return@launch
                            BufferedInputStream(FileInputStream(file), 32 * 1024).use { inp ->
                                val buf = ByteArray(FILE_CHUNK)
                                while (!closed) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    while (dc.bufferedAmount() > HIGH_WATER && !closed) delay(10)
                                    if (dc.state() != DataChannel.State.OPEN) break
                                    dc.send(DataChannel.Buffer(frameChunk(xid, buf, 0, n), true))
                                }
                            }
                        } catch (e: Exception) {
                            sendCtl(JSONObject().put("t", "evt").put("e", "fx.error").put("r", JSONObject().put("xid", xid).put("e", e.message)))
                        }
                    }
                }
                "fs.upload" -> {
                    val size = p.optLong("size", 0L)
                    if (size < 0L || size > SafePaths.MAX_TRANSFER_BYTES) {
                        throw SessionException("Upload exceeds ${SafePaths.MAX_TRANSFER_BYTES / (1024 * 1024)} MB cap", "too_large")
                    }
                    val xid = nextXid.getAndIncrement()
                    val part = File.createTempFile("hl-up-", ".part", appContext.cacheDir)
                    val up = IncomingUpload(p.optString("dir").ifBlank { null }, p.optString("name", "upload.bin"), size, part)
                    uploads[xid] = up
                    reply(true, JSONObject().put("xid", xid))
                    if (size == 0L) finishUpload(xid)
                }
                else -> reply(true, handler.onRpc(method, p))
            }
        } catch (e: Exception) {
            reply(false, null, e.message ?: "Error")
        }
    }

    private fun onFileFrame(bytes: ByteArray) {
        if (bytes.size < 4) return
        val xid = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val up = uploads[xid] ?: return
        val payloadLen = bytes.size - 4
        if (up.written + payloadLen > SafePaths.MAX_TRANSFER_BYTES || up.written + payloadLen > up.size + FILE_CHUNK) {
            uploads.remove(xid)?.cleanup()
            sendCtl(JSONObject().put("t", "evt").put("e", "fx.error").put("r", JSONObject().put("xid", xid).put("e", "Upload size exceeded")))
            return
        }
        try {
            up.out.write(bytes, 4, payloadLen)
            up.written += payloadLen
            if (up.written >= up.size) finishUpload(xid)
        } catch (e: Exception) {
            uploads.remove(xid)?.cleanup()
            sendCtl(JSONObject().put("t", "evt").put("e", "fx.error").put("r", JSONObject().put("xid", xid).put("e", e.message)))
        }
    }

    private fun finishUpload(xid: Int) {
        val up = uploads.remove(xid) ?: return
        scope.launch {
            try {
                up.out.flush()
                up.out.close()
                val path = handler.saveUpload(up.dir, up.name, up.partFile)
                sendCtl(JSONObject().put("t", "evt").put("e", "fx.saved").put("r", JSONObject().put("xid", xid).put("path", path)))
            } catch (e: Exception) {
                up.cleanup()
                sendCtl(JSONObject().put("t", "evt").put("e", "fx.error").put("r", JSONObject().put("xid", xid).put("e", e.message)))
            }
        }
    }

    fun end(reason: String = "ended", remote: Boolean = false) {
        if (closed) return
        closed = true
        if (!remote) signal.send(JSONObject().put("type", "session.end").put("sessionId", sessionId).put("reason", reason))
        signalJob?.cancel()
        for (up in uploads.values) up.cleanup()
        uploads.clear()
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
        scope.cancel()
        onEnded(reason)
    }

    private class IncomingUpload(val dir: String?, val name: String, val size: Long, val partFile: File) {
        val out = BufferedOutputStream(FileOutputStream(partFile), 32 * 1024)
        var written: Long = 0L

        fun cleanup() {
            try { out.close() } catch (_: Exception) {}
            try { partFile.delete() } catch (_: Exception) {}
        }
    }
}
