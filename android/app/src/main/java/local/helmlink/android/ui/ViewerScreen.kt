package local.helmlink.android.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.helmlink.android.core.ControllerSession
import local.helmlink.android.core.Device
import local.helmlink.android.core.WebRtcRuntime
import local.helmlink.android.core.rejectMessage
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.io.File
import kotlin.math.hypot

@Composable
fun ViewerScreen(
    state: AppState,
    target: Device,
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    var session by remember { mutableStateOf<ControllerSession?>(null) }
    var phaseText by remember { mutableStateOf("Verifying ${target.name}’s cryptographic trust chain...") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var ready by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(true) }
    var fullScreen by remember { mutableStateOf(false) }
    var cursorX by remember { mutableFloatStateOf(0.5f) }
    var cursorY by remember { mutableFloatStateOf(0.5f) }
    var stageSize by remember { mutableStateOf(IntSize(1, 1)) }
    var activeModal by remember { mutableStateOf<String?>(null) }
    var qualityPreset by remember { mutableStateOf("smooth") }
    var confirmPowerAction by remember { mutableStateOf<String?>(null) }

    // True immersive full-screen: hides Android status bar & navigation bar cleanly
    DisposableEffect(fullScreen) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (controller != null) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (fullScreen) controller.hide(WindowInsetsCompat.Type.systemBars())
            else controller.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Pinch-to-zoom state applied natively to SurfaceViewRenderer
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var lastTapUpMs by remember { mutableLongStateOf(0L) }

    // Live WebRTC latency & FPS stats
    var liveStats by remember { mutableStateOf<ControllerSession.SessionStats?>(null) }

    val videoTrack by (session?.videoTrack?.collectAsState() ?: remember { mutableStateOf(null) })
    val linkCode by (session?.linkCode?.collectAsState() ?: remember { mutableStateOf(null) })
    val endedReason by (session?.endedReason?.collectAsState() ?: remember { mutableStateOf(null) })
    val liveStatus by (session?.status?.collectAsState() ?: remember { mutableStateOf("Starting...") })

    LaunchedEffect(target.id) {
        try {
            val peerKey = state.trust.keyFor(target.id, state.roster)
            val sig = state.signal ?: throw IllegalStateException("Not connected to server")
            val ice = state.fetchIceServers()
            val mode = if (target.caps.input == "none") "view" else "control"
            val s = ControllerSession(context, sig, state.identity, ice, target, peerKey, mode)
            session = s
            s.start()
            ready = true
        } catch (e: Exception) {
            errorText = e.message ?: "Could not connect"
        }
    }

    LaunchedEffect(ready, session) {
        val s = session ?: return@LaunchedEffect
        while (ready && !s.closed) {
            liveStats = s.readStats()
            delay(2_000L)
        }
    }

    LaunchedEffect(endedReason) {
        val r = endedReason
        if (r != null && errorText == null) {
            ready = false
            errorText = rejectMessage(r)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            session?.end("ended")
        }
    }

    fun clampPan(px: Float, py: Float, scale: Float): Pair<Float, Float> {
        val maxX = ((scale - 1f) * stageSize.width) / 2f
        val maxY = ((scale - 1f) * stageSize.height) / 2f
        return px.coerceIn(-maxX, maxX) to py.coerceIn(-maxY, maxY)
    }

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF05080C))) {
        // Top status bar (hidden in immersive full-screen)
        if (!fullScreen) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { session?.end("ended"); onExit() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = HlInk)
                }
                Column(Modifier.weight(1f)) {
                    Text(target.name, color = HlInk, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (linkCode != null) {
                            Icon(Icons.Default.VerifiedUser, null, tint = HlOk, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            val statsSuffix = liveStats?.let { st ->
                                buildString {
                                    if (st.rttMs != null) append(" • ${st.rttMs} ms")
                                    if (st.fps != null) append(" • ${st.fps} fps")
                                }
                            }.orEmpty()
                            Text("E2EE • $linkCode$statsSuffix", color = HlOk, fontSize = 11.sp)
                        } else {
                            Text(liveStatus, color = HlMuted, fontSize = 11.sp)
                        }
                    }
                }
                IconButton(onClick = { fullScreen = true }) {
                    Icon(Icons.Default.Fullscreen, contentDescription = "Full screen", tint = HlAccent)
                }
                IconButton(onClick = { session?.end("ended"); onExit() }) {
                    Icon(Icons.Default.PowerSettingsNew, contentDescription = "End session", tint = HlDanger)
                }
            }
        }

        // Video stage + Unified Trackpad v2 gesture engine (60 Hz throttle, pinch-zoom, 2-finger scroll, double-tap drag)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { stageSize = it }
                .pointerInput(ready, trackpadMode, stageSize) {
                    if (!ready) return@pointerInput
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val downTime = System.currentTimeMillis()
                        val startPos = firstDown.position
                        var lastSinglePos = firstDown.position
                        var maxPointers = 1
                        var totalMove = 0f
                        var isDragging = false
                        var lastMoveSendMs = 0L
                        var lastPinchDist = 0f
                        var lastMid: Offset? = null
                        val isTouchHost = target.caps.input == "touch"
                        val isDesktopHost = target.caps.input == "desktop"
                        val s = session ?: return@awaitEachGesture

                        // Double-tap + hold starts left-button drag on desktop hosts
                        if (isDesktopHost && trackpadMode && downTime - lastTapUpMs < 260L) {
                            isDragging = true
                            s.sendInput(JSONObject().put("t", "md").put("b", 0))
                        }

                        var releasedAll = false
                        while (!releasedAll) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                releasedAll = true
                                break
                            }
                            if (pressed.size > maxPointers) maxPointers = pressed.size

                            if (pressed.size >= 2) {
                                val p0 = pressed[0].position
                                val p1 = pressed[1].position
                                val mid = Offset((p0.x + p1.x) / 2f, (p0.y + p1.y) / 2f)
                                val dist = hypot(p1.x - p0.x, p1.y - p0.y)

                                if (lastPinchDist > 10f && dist > 10f) {
                                    val ratio = dist / lastPinchDist
                                    if (ratio < 0.96f || ratio > 1.04f) {
                                        val nextZoom = (zoomScale * ratio).coerceIn(1f, 3f)
                                        zoomScale = nextZoom
                                        val (cx, cy) = clampPan(panX, panY, nextZoom)
                                        panX = cx
                                        panY = cy
                                    }
                                }
                                lastMid?.let { prev ->
                                    val dx = mid.x - prev.x
                                    val dy = mid.y - prev.y
                                    totalMove += hypot(dx, dy)
                                    if (zoomScale > 1.05f) {
                                        val (cx, cy) = clampPan(panX + dx, panY + dy, zoomScale)
                                        panX = cx
                                        panY = cy
                                    } else if (isDesktopHost) {
                                        val now = System.currentTimeMillis()
                                        if (now - lastMoveSendMs >= 16L) {
                                            s.sendInput(JSONObject().put("t", "wh").put("dx", -dx * 2.2).put("dy", -dy * 2.2))
                                            lastMoveSendMs = now
                                        }
                                    }
                                }
                                lastPinchDist = dist
                                lastMid = mid
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else {
                                lastPinchDist = 0f
                                lastMid = null
                                val cur = pressed[0]
                                val delta = cur.position - lastSinglePos
                                lastSinglePos = cur.position
                                val dLen = hypot(delta.x, delta.y)
                                totalMove += dLen

                                if (isDesktopHost && cur.positionChanged()) {
                                    val w = stageSize.width.coerceAtLeast(1).toFloat()
                                    val h = stageSize.height.coerceAtLeast(1).toFloat()
                                    if (trackpadMode) {
                                        val gain = 1.35f + (dLen / 18f).coerceAtMost(2.2f)
                                        cursorX = (cursorX + (delta.x * gain) / w).coerceIn(0f, 1f)
                                        cursorY = (cursorY + (delta.y * gain) / h).coerceIn(0f, 1f)
                                    } else {
                                        cursorX = (cur.position.x / w).coerceIn(0f, 1f)
                                        cursorY = (cur.position.y / h).coerceIn(0f, 1f)
                                    }
                                    val now = System.currentTimeMillis()
                                    if (now - lastMoveSendMs >= 16L) {
                                        s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                        lastMoveSendMs = now
                                    }
                                    cur.consume()
                                }
                            }
                        }

                        val elapsed = System.currentTimeMillis() - downTime
                        val w = stageSize.width.coerceAtLeast(1).toFloat()
                        val h = stageSize.height.coerceAtLeast(1).toFloat()

                        if (isDragging) {
                            s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                            s.sendInput(JSONObject().put("t", "mu").put("b", 0))
                            lastTapUpMs = 0L
                        } else if (isTouchHost) {
                            val sx = (startPos.x / w).coerceIn(0f, 1f)
                            val sy = (startPos.y / h).coerceIn(0f, 1f)
                            val ex = (lastSinglePos.x / w).coerceIn(0f, 1f)
                            val ey = (lastSinglePos.y / h).coerceIn(0f, 1f)
                            if (totalMove < 18f) {
                                val kind = if (elapsed > 500L) "long" else "tap"
                                s.sendInput(JSONObject().put("t", kind).put("x", sx).put("y", sy))
                            } else {
                                s.sendInput(
                                    JSONObject()
                                        .put("t", "swipe")
                                        .put("x1", sx).put("y1", sy)
                                        .put("x2", ex).put("y2", ey)
                                        .put("ms", elapsed.coerceIn(60L, 1500L))
                                )
                            }
                        } else if (isDesktopHost) {
                            if (totalMove < 16f && elapsed < 500L) {
                                val btn = if (maxPointers >= 2) 2 else 0
                                if (!trackpadMode) {
                                    cursorX = (startPos.x / w).coerceIn(0f, 1f)
                                    cursorY = (startPos.y / h).coerceIn(0f, 1f)
                                }
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                s.sendInput(JSONObject().put("t", "md").put("b", btn))
                                s.sendInput(JSONObject().put("t", "mu").put("b", btn))
                                lastTapUpMs = if (btn == 0) System.currentTimeMillis() else 0L
                            } else if (totalMove < 16f && elapsed >= 500L && maxPointers == 1) {
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                s.sendInput(JSONObject().put("t", "md").put("b", 2))
                                s.sendInput(JSONObject().put("t", "mu").put("b", 2))
                                lastTapUpMs = 0L
                            } else {
                                // Flush final cursor position immediately on gesture end
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                lastTapUpMs = 0L
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (videoTrack != null) {
                var boundTrack by remember { mutableStateOf<org.webrtc.VideoTrack?>(null) }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        SurfaceViewRenderer(ctx).apply {
                            init(WebRtcRuntime.eglBase.eglBaseContext, null)
                            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                            setEnableHardwareScaler(true)
                        }
                    },
                    update = { view ->
                        if (boundTrack !== videoTrack) {
                            boundTrack?.removeSink(view)
                            videoTrack?.addSink(view)
                            boundTrack = videoTrack
                        }
                        view.scaleX = zoomScale
                        view.scaleY = zoomScale
                        view.translationX = panX
                        view.translationY = panY
                    },
                    onRelease = { view ->
                        boundTrack?.removeSink(view)
                        view.release()
                    }
                )
            }

            // Floating Exit Full-Screen pill when in immersive mode
            if (fullScreen) {
                IconButton(
                    onClick = { fullScreen = false },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .background(HlSurface.copy(alpha = 0.72f), RoundedCornerShape(12.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(12.dp))
                ) {
                    Icon(Icons.Default.FullscreenExit, contentDescription = "Exit full screen", tint = HlAccent)
                }
            }

            // Floating quick-action pill for desktop hosts (right-click, scroll, reset zoom)
            if (ready && target.caps.input == "desktop") {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .background(HlSurface.copy(alpha = 0.82f), RoundedCornerShape(14.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TextButton(
                        onClick = {
                            session?.let { s ->
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                s.sendInput(JSONObject().put("t", "md").put("b", 2))
                                s.sendInput(JSONObject().put("t", "mu").put("b", 2))
                            }
                        }
                    ) { Text("R-Clk", fontSize = 11.sp, color = HlAccent) }
                    TextButton(
                        onClick = { session?.sendInput(JSONObject().put("t", "wh").put("dx", 0).put("dy", -120)) }
                    ) { Text("▲", fontSize = 12.sp, color = HlInk) }
                    TextButton(
                        onClick = { session?.sendInput(JSONObject().put("t", "wh").put("dx", 0).put("dy", 120)) }
                    ) { Text("▼", fontSize = 12.sp, color = HlInk) }
                    if (zoomScale > 1.05f) {
                        TextButton(onClick = { zoomScale = 1f; panX = 0f; panY = 0f }) {
                            Text("1x", fontSize = 11.sp, color = HlOk)
                        }
                    }
                }
            }

            if (!ready) {
                Column(
                    modifier = Modifier
                        .padding(24.dp)
                        .background(HlSurface, RoundedCornerShape(14.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                        .padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (errorText == null) {
                        CircularProgressIndicator(color = HlAccent)
                        Spacer(Modifier.height(14.dp))
                        Text(liveStatus.ifBlank { phaseText }, color = HlInk, fontWeight = FontWeight.SemiBold)
                    } else {
                        Text("Session ended", color = HlDanger, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Spacer(Modifier.height(8.dp))
                        Text(errorText!!, color = HlMuted, fontSize = 13.sp)
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = { session?.end("ended"); onExit() },
                            colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                        ) { Text("Back to devices") }
                    }
                }
            }
        }

        // Bottom native tool bar (hidden in immersive full-screen)
        if (ready && !fullScreen) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                if (target.caps.input == "desktop") {
                    IconButton(onClick = {
                        trackpadMode = !trackpadMode
                        Toast.makeText(context, if (trackpadMode) "Trackpad mode" else "Direct touch mode", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(if (trackpadMode) Icons.Default.Mouse else Icons.Default.TouchApp, "Mode", tint = HlAccent)
                    }
                }
                IconButton(onClick = { activeModal = "type" }) {
                    Icon(Icons.Default.Keyboard, "Type", tint = HlInk)
                }
                if (target.caps.input == "desktop") {
                    IconButton(onClick = { activeModal = "keys" }) {
                        Icon(Icons.Default.Lock, "Special keys", tint = HlInk)
                    }
                }
                if (target.caps.clipboard) {
                    IconButton(onClick = { activeModal = "clipboard" }) {
                        Icon(Icons.Default.ContentPaste, "Clipboard", tint = HlInk)
                    }
                }
                if (target.caps.files) {
                    IconButton(onClick = { activeModal = "files" }) {
                        Icon(Icons.Default.Folder, "Files", tint = HlInk)
                    }
                }
                if (target.caps.apps) {
                    IconButton(onClick = { activeModal = "apps" }) {
                        Icon(Icons.Default.Apps, "Apps", tint = HlInk)
                    }
                }
                IconButton(onClick = { activeModal = "quality" }) {
                    Icon(Icons.Default.Speed, "Quality", tint = HlInk)
                }
                IconButton(onClick = { fullScreen = true }) {
                    Icon(Icons.Default.Fullscreen, "Full screen", tint = HlAccent)
                }
            }
        }
    }

    // ---------- Native Tool Modals ----------
    val s = session
    if (activeModal == "quality" && s != null) {
        fun selectPreset(key: String, label: String, bitrate: Int, fps: Int, scaleDown: Double) {
            qualityPreset = key
            scope.launch {
                try {
                    s.callRpc(
                        "quality.set",
                        JSONObject().put("maxBitrate", bitrate).put("maxFps", fps).put("scaleDown", scaleDown)
                    )
                    Toast.makeText(context, "Quality: $label", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
            activeModal = null
        }
        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text("Stream Smoothness & FPS", color = HlInk) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    liveStats?.let { st ->
                        Text(
                            "Live: ${st.rttMs ?: "–"} ms • ${st.fps ?: "–"} fps • ${st.kbps?.let { "${it / 1000.0} Mbps" } ?: "–"} • ${if (st.relay) "relay" else "direct"}",
                            color = HlOk,
                            fontSize = 12.sp
                        )
                    }
                    OutlinedButton(
                        onClick = { selectPreset("smooth", "Smooth 720p (60 fps)", 3_500_000, 60, 1.5) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (qualityPreset == "smooth") "● Smooth 720p (3.5 Mbps / 60 fps)" else "Smooth 720p (3.5 Mbps / 60 fps)") }
                    OutlinedButton(
                        onClick = { selectPreset("sharp", "Sharp 1080p (60 fps)", 8_000_000, 60, 1.0) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (qualityPreset == "sharp") "● Sharp 1080p (8 Mbps / 60 fps)" else "Sharp 1080p (8 Mbps / 60 fps)") }
                    OutlinedButton(
                        onClick = { selectPreset("fast", "Fast 480p (60 fps)", 1_200_000, 60, 2.25) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (qualityPreset == "fast") "● Fast 480p (1.2 Mbps / 60 fps)" else "Fast 480p (1.2 Mbps / 60 fps)") }
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }

    if (activeModal == "type" && s != null) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text("Type on ${target.name}", color = HlInk) },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("Text to send") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            if (target.caps.input == "desktop") {
                                s.sendInput(JSONObject().put("t", "kd").put("code", "Backspace").put("key", "Backspace"))
                                s.sendInput(JSONObject().put("t", "ku").put("code", "Backspace").put("key", "Backspace"))
                            } else s.sendInput(JSONObject().put("t", "key").put("code", "Backspace"))
                        }) { Text("Backspace") }
                        OutlinedButton(onClick = {
                            if (target.caps.input == "desktop") {
                                s.sendInput(JSONObject().put("t", "kd").put("code", "Enter").put("key", "Enter"))
                                s.sendInput(JSONObject().put("t", "ku").put("code", "Enter").put("key", "Enter"))
                            } else s.sendInput(JSONObject().put("t", "key").put("code", "Enter"))
                        }) { Text("Enter") }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (text.isNotEmpty()) {
                            s.sendInput(JSONObject().put("t", "text").put("s", text))
                            text = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                ) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }

    if (activeModal == "keys" && s != null) {
        fun combo(vararg codes: String) {
            for (c in codes) s.sendInput(JSONObject().put("t", "kd").put("code", c).put("key", ""))
            for (c in codes.reversed()) s.sendInput(JSONObject().put("t", "ku").put("code", c).put("key", ""))
        }
        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text("Special Keys & Power", color = HlInk) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { combo("MetaLeft") }, modifier = Modifier.weight(1f)) { Text("Start") }
                        OutlinedButton(onClick = { combo("AltLeft", "Tab") }, modifier = Modifier.weight(1f)) { Text("Alt+Tab") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { combo("Escape") }, modifier = Modifier.weight(1f)) { Text("Esc") }
                        OutlinedButton(onClick = { combo("AltLeft", "F4") }, modifier = Modifier.weight(1f)) { Text("Alt+F4") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { combo("ControlLeft", "ShiftLeft", "Escape") }, modifier = Modifier.weight(1f)) { Text("Task Mgr") }
                        OutlinedButton(onClick = {
                            scope.launch { try { s.callRpc("power.lock") } catch (_: Exception) {} }
                            activeModal = null
                        }, modifier = Modifier.weight(1f)) { Text("Lock PC") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { confirmPowerAction = "sleep" }, modifier = Modifier.weight(1f)) {
                            Text("Sleep PC")
                        }
                        OutlinedButton(onClick = { confirmPowerAction = "restart" }, modifier = Modifier.weight(1f)) {
                            Text("Restart PC", color = HlDanger)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }

    confirmPowerAction?.let { action ->
        val label = if (action == "sleep") "Sleep" else "Restart"
        AlertDialog(
            onDismissRequest = { confirmPowerAction = null },
            containerColor = HlSurface,
            title = { Text("$label ${target.name}?", color = HlInk) },
            text = {
                Text(
                    if (action == "sleep") "Your PC will enter sleep mode and disconnect this session."
                    else "Your PC will restart in 2 seconds. Any unsaved work on it may be lost.",
                    color = HlMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmPowerAction = null
                        activeModal = null
                        scope.launch {
                            try {
                                s?.callRpc("power.$action")
                                Toast.makeText(context, "$label command sent", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, e.message ?: "Failed", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (action == "restart") HlDanger else HlAccent,
                        contentColor = HlAccentInk
                    )
                ) { Text(label) }
            },
            dismissButton = { TextButton(onClick = { confirmPowerAction = null }) { Text("Cancel") } }
        )
    }

    if (activeModal == "clipboard" && s != null) {
        var clipText by remember { mutableStateOf("") }
        var statusMsg by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text("Clipboard Sync", color = HlInk) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = clipText,
                        onValueChange = { clipText = it },
                        label = { Text("Text") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    statusMsg?.let { Text(it, color = HlOk, fontSize = 12.sp) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    try {
                                        s.callRpc("clip.set", JSONObject().put("text", clipText))
                                        statusMsg = "Sent to ${target.name}"
                                    } catch (e: Exception) { statusMsg = e.message }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                        ) { Text("Send") }
                        if (target.caps.input == "desktop") {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    try {
                                        s.callRpc("clip.set", JSONObject().put("text", clipText))
                                        val mod = if (target.platform == "macos") "MetaLeft" else "ControlLeft"
                                        s.sendInput(JSONObject().put("t", "kd").put("code", mod).put("key", ""))
                                        s.sendInput(JSONObject().put("t", "kd").put("code", "KeyV").put("key", "v"))
                                        s.sendInput(JSONObject().put("t", "ku").put("code", "KeyV").put("key", "v"))
                                        s.sendInput(JSONObject().put("t", "ku").put("code", mod).put("key", ""))
                                        activeModal = null
                                    } catch (e: Exception) { statusMsg = e.message }
                                }
                            }) { Text("Paste") }
                        }
                        OutlinedButton(onClick = {
                            scope.launch {
                                try {
                                    val r = s.callRpc("clip.get") as? JSONObject
                                    val got = r?.optString("text").orEmpty()
                                    clipText = got
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("HelmLink", got))
                                    statusMsg = "Copied from ${target.name}"
                                } catch (e: Exception) { statusMsg = e.message }
                            }
                        }) { Text("Fetch") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }

    if (activeModal == "files" && s != null) {
        var itemsList by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
        var parentPath by remember { mutableStateOf<String?>(null) }
        var currentPath by remember { mutableStateOf<String?>(null) }
        var fileMsg by remember { mutableStateOf<String?>(null) }

        fun loadRoots() {
            scope.launch {
                try {
                    val arr = s.callRpc("fs.roots") as? JSONArray ?: JSONArray()
                    currentPath = null
                    parentPath = null
                    itemsList = (0 until arr.length()).map { arr.getJSONObject(it).put("dir", true) }
                } catch (e: Exception) { fileMsg = e.message }
            }
        }

        fun openDir(path: String) {
            scope.launch {
                try {
                    val res = s.callRpc("fs.list", JSONObject().put("path", path)) as? JSONObject ?: return@launch
                    currentPath = res.optString("path")
                    parentPath = if (res.isNull("parent")) null else res.optString("parent")
                    val arr = res.optJSONArray("entries") ?: JSONArray()
                    itemsList = (0 until arr.length()).map { arr.getJSONObject(it) }
                } catch (e: Exception) { fileMsg = e.message }
            }
        }

        val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            val destDir = currentPath ?: return@rememberLauncherForActivityResult
            scope.launch {
                try {
                    val (uName, uSize) = withContext(Dispatchers.IO) { queryUriMeta(context, uri) }
                    if (uSize < 0L) {
                        fileMsg = "Could not determine file size"
                        return@launch
                    }
                    fileMsg = "Uploading $uName..."
                    val savedPath = withContext(Dispatchers.IO) {
                        val inp = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Cannot read selected file")
                        s.uploadStream(destDir, uName, uSize, inp) { sent, total ->
                            val pct = if (total > 0) ((sent * 100L) / total).toInt() else 100
                            fileMsg = "Uploading $uName ($pct%)"
                        }
                    }
                    fileMsg = "Uploaded: $savedPath"
                    openDir(destDir)
                } catch (e: Exception) {
                    fileMsg = "Upload error: ${e.message}"
                }
            }
        }

        LaunchedEffect(Unit) { loadRoots() }

        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text(currentPath?.substringAfterLast('\\')?.ifBlank { currentPath } ?: "Files on ${target.name}", color = HlInk, fontSize = 16.sp) },
            text = {
                Column(modifier = Modifier.height(360.dp)) {
                    fileMsg?.let { Text(it, color = HlAccent, fontSize = 12.sp) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (currentPath != null) {
                            TextButton(onClick = { parentPath?.let { openDir(it) } ?: loadRoots() }) {
                                Text("← Up")
                            }
                            OutlinedButton(onClick = { uploadPicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.Default.UploadFile, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Upload", fontSize = 12.sp)
                            }
                        }
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(itemsList) { item ->
                            val isDir = item.optBoolean("dir", false)
                            val name = item.optString("name")
                            val path = item.optString("path")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(HlSurface2, RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (isDir) openDir(path)
                                        else scope.launch {
                                            fileMsg = "Downloading $name..."
                                            try {
                                                val destDir = File(
                                                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                                                    "HelmLink"
                                                ).apply { mkdirs() }
                                                val savedFile = withContext(Dispatchers.IO) {
                                                    s.downloadFile(path, destDir)
                                                }
                                                fileMsg = "Saved: ${savedFile.absolutePath}"
                                            } catch (e: Exception) { fileMsg = "Error: ${e.message}" }
                                        }
                                    }
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(if (isDir) "📁 $name" else "📄 $name", color = HlInk, fontSize = 13.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }

    if (activeModal == "apps" && s != null) {
        var apps by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
        LaunchedEffect(Unit) {
            try {
                val arr = s.callRpc("apps.list") as? JSONArray ?: JSONArray()
                apps = (0 until arr.length()).map { arr.getJSONObject(it) }
            } catch (_: Exception) {}
        }
        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text("Apps on ${target.name}", color = HlInk) },
            text = {
                LazyColumn(modifier = Modifier.height(320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(apps) { app ->
                        val id = app.optString("id")
                        val name = app.optString("name")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(HlSurface2, RoundedCornerShape(8.dp))
                                .clickable {
                                    scope.launch {
                                        try {
                                            s.callRpc("apps.open", JSONObject().put("id", id))
                                            Toast.makeText(context, "Opening $name", Toast.LENGTH_SHORT).show()
                                            activeModal = null
                                        } catch (_: Exception) {}
                                    }
                                }
                                .padding(10.dp)
                        ) {
                            Text(name, color = HlInk, fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
        )
    }
}

private fun queryUriMeta(context: Context, uri: Uri): Pair<String, Long> {
    var name = "upload-${System.currentTimeMillis()}"
    var size = -1L
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
            val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
            if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
        }
    }
    return name to size
}
