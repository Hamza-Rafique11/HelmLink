package local.helmlink.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.TouchApp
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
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

@Composable
fun ViewerScreen(
    state: AppState,
    target: Device,
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var session by remember { mutableStateOf<ControllerSession?>(null) }
    var phaseText by remember { mutableStateOf("Verifying ${target.name}’s cryptographic trust chain...") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var ready by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(true) }
    var cursorX by remember { mutableFloatStateOf(0.5f) }
    var cursorY by remember { mutableFloatStateOf(0.5f) }
    var stageSize by remember { mutableStateOf(IntSize(1, 1)) }
    var activeModal by remember { mutableStateOf<String?>(null) }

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

    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF05080C))) {
        // Top status bar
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
                        Text("E2EE verified • $linkCode", color = HlOk, fontSize = 11.sp)
                    } else {
                        Text(liveStatus, color = HlMuted, fontSize = 11.sp)
                    }
                }
            }
            IconButton(onClick = { session?.end("ended"); onExit() }) {
                Icon(Icons.Default.PowerSettingsNew, contentDescription = "End session", tint = HlDanger)
            }
        }

        // Video stage + native touch/trackpad surface
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { stageSize = it }
                .pointerInput(ready, trackpadMode, stageSize) {
                    if (!ready) return@pointerInput
                    detectTapGestures(
                        onTap = { offset ->
                            val s = session ?: return@detectTapGestures
                            val isTouchHost = target.caps.input == "touch"
                            if (isTouchHost) {
                                val nx = (offset.x / stageSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val ny = (offset.y / stageSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                s.sendInput(JSONObject().put("t", "tap").put("x", nx).put("y", ny))
                            } else {
                                if (!trackpadMode) {
                                    cursorX = (offset.x / stageSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                    cursorY = (offset.y / stageSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                }
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                s.sendInput(JSONObject().put("t", "md").put("b", 0))
                                s.sendInput(JSONObject().put("t", "mu").put("b", 0))
                            }
                        },
                        onLongPress = { offset ->
                            val s = session ?: return@detectTapGestures
                            val isTouchHost = target.caps.input == "touch"
                            val nx = (offset.x / stageSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val ny = (offset.y / stageSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            if (isTouchHost) {
                                s.sendInput(JSONObject().put("t", "long").put("x", nx).put("y", ny))
                            } else {
                                if (!trackpadMode) { cursorX = nx; cursorY = ny }
                                s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
                                s.sendInput(JSONObject().put("t", "md").put("b", 2))
                                s.sendInput(JSONObject().put("t", "mu").put("b", 2))
                            }
                        }
                    )
                }
                .pointerInput(ready, trackpadMode, stageSize) {
                    if (!ready) return@pointerInput
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val s = session ?: return@detectDragGestures
                        if (target.caps.input == "desktop") {
                            if (trackpadMode) {
                                cursorX = (cursorX + (dragAmount.x * 1.6f) / stageSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                cursorY = (cursorY + (dragAmount.y * 1.6f) / stageSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            } else {
                                cursorX = (change.position.x / stageSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                cursorY = (change.position.y / stageSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            }
                            s.sendInput(JSONObject().put("t", "mm").put("x", cursorX).put("y", cursorY))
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
                    },
                    onRelease = { view ->
                        boundTrack?.removeSink(view)
                        view.release()
                    }
                )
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

        // Bottom native tool bar
        if (ready) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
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
            }
        }
    }

    // ---------- Native Tool Modals ----------
    val s = session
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
            title = { Text("Special Keys", color = HlInk) },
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
                }
            },
            confirmButton = { TextButton(onClick = { activeModal = null }) { Text("Close") } }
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

        LaunchedEffect(Unit) { loadRoots() }

        AlertDialog(
            onDismissRequest = { activeModal = null },
            containerColor = HlSurface,
            title = { Text(currentPath?.substringAfterLast('\\')?.ifBlank { currentPath } ?: "Files on ${target.name}", color = HlInk, fontSize = 16.sp) },
            text = {
                Column(modifier = Modifier.height(340.dp)) {
                    fileMsg?.let { Text(it, color = HlAccent, fontSize = 12.sp) }
                    if (currentPath != null) {
                        TextButton(onClick = { parentPath?.let { openDir(it) } ?: loadRoots() }) {
                            Text("← Up one level")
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
