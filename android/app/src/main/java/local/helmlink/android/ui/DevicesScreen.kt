package local.helmlink.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import local.helmlink.android.core.Device
import local.helmlink.android.core.DeviceIdentity

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    state: AppState,
    onRequestShare: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var approveTarget by remember { mutableStateOf<Device?>(null) }

    val me = state.me

    Scaffold(
        containerColor = HlBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = HlSurface),
                title = {
                    Column {
                        Text("HelmLink", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 18.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val dotColor = when (state.connectionState) {
                                "online" -> HlOk
                                "connecting" -> HlWarn
                                else -> HlDanger
                            }
                            Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "${state.connectionState.replaceFirstChar { it.uppercase() }} • ${state.serverUrl.removePrefix("http://").removePrefix("https://")}",
                                fontSize = 11.sp,
                                color = HlMuted
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { state.refreshRoster(); state.refreshAccessibility() } }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = HlInk)
                    }
                    IconButton(onClick = { state.showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings", tint = HlInk)
                    }
                }
            )
        }
    ) { padding ->
        if (me == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    if (state.statusBanner == null) "Connecting to HelmLink server..." else "Could not register this phone",
                    color = if (state.statusBanner == null) HlInk else HlDanger,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    state.serverUrl,
                    color = HlMuted,
                    fontSize = 12.sp
                )
                state.statusBanner?.let { err ->
                    Spacer(Modifier.height(14.dp))
                    Text(
                        err,
                        color = HlDanger,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(HlDanger.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    )
                }
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = { state.retryConnect() },
                    colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                ) { Text("Retry connection", fontWeight = FontWeight.Bold) }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { scope.launch { state.signOut() } }) {
                    Text("Sign out & change server URL")
                }
            }
            return@Scaffold
        }

        // Unapproved device screen (shows 8-digit code for trusted device approval)
        if (!me.trusted) {
            val myCode = remember(state.identity.publicKey) { DeviceIdentity.pairCode(state.identity.publicKey) }
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(HlSurface, RoundedCornerShape(16.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(16.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Approve this phone", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = HlInk)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Open HelmLink on your PC and confirm this exact 8-digit security code:",
                        color = HlMuted,
                        textAlign = TextAlign.Center,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(18.dp))
                    Text(
                        myCode,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 3.sp,
                        color = HlAccent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(HlBg, RoundedCornerShape(12.dp))
                            .border(1.dp, HlBorder, RoundedCornerShape(12.dp))
                            .padding(vertical = 18.dp),
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(14.dp))
                    Text("This screen updates automatically once approved.", color = HlMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { scope.launch { state.signOut() } }) { Text("Sign out") }
                }
            }
            return@Scaffold
        }

        val waiting = state.roster.devices.filter { !it.trusted }
        val fleet = state.roster.devices.filter { it.trusted }
            .sortedWith(compareByDescending<Device> { it.online }.thenBy { it.id == me.id }.thenBy { it.name })

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            state.statusBanner?.let { msg ->
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(HlSurface2, RoundedCornerShape(10.dp))
                            .border(1.dp, HlAccent.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(msg, color = HlInk, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { state.statusBanner = null }) { Text("OK") }
                    }
                }
            }

            // Local Phone Host Control Card (Hardened C-2: Keystore-enforced local policy!)
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(HlSurface, RoundedCornerShape(14.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                        .padding(16.dp)
                ) {
                    Text("Share this phone (PC → Android)", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 15.sp)
                    Text(
                        "Stored locally in Android Keystore. Your PC can view/control this phone only while sharing is ON.",
                        color = HlMuted,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (state.sharing) "Sharing ON (${state.activeHostCount} active)" else "Share this phone",
                            color = if (state.sharing) HlOk else HlInk,
                            fontWeight = FontWeight.SemiBold
                        )
                        Switch(
                            checked = state.sharing,
                            onCheckedChange = { on -> if (on) onRequestShare() else state.stopSharing() }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Ask before each connection", color = HlInk, fontSize = 14.sp)
                        Switch(
                            checked = state.policy.requireApproval,
                            onCheckedChange = { state.setLocalPolicy(requireApproval = it) }
                        )
                    }
                    if (!state.accessibilityEnabled) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(onClick = onOpenAccessibilitySettings, modifier = Modifier.fillMaxWidth()) {
                            Text("Enable Remote Touch (Accessibility) for PC control", fontSize = 12.sp)
                        }
                    }
                }
            }

            // Yellow pending approvals banner
            if (waiting.isNotEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(HlWarn.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
                            .border(1.dp, HlWarn.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                            .padding(14.dp)
                    ) {
                        Text(
                            "${waiting.size} device(s) awaiting approval",
                            color = HlWarn,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        for (d in waiting) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(d.name, color = HlInk, fontWeight = FontWeight.SemiBold)
                                    Text(d.platform, color = HlMuted, fontSize = 12.sp)
                                }
                                Button(
                                    onClick = { approveTarget = d },
                                    colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                                ) {
                                    Text("Review")
                                }
                            }
                        }
                    }
                }
            }

            item {
                Text("Your devices", color = HlMuted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }

            items(fleet, key = { it.id }) { dev ->
                val isMe = dev.id == me.id
                val pinned = state.trust.isPinned(dev.id)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(HlSurface, RoundedCornerShape(14.dp))
                        .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (dev.platform in setOf("android", "ios")) Icons.Default.PhoneAndroid else Icons.Default.Computer,
                        contentDescription = null,
                        tint = HlAccent,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(dev.name, color = HlInk, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(7.dp).background(if (dev.online) HlOk else HlMuted, CircleShape))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                buildString {
                                    append(if (dev.online) "Online" else "Offline")
                                    append(" • ")
                                    append(dev.platform)
                                    if (isMe) append(" • This phone")
                                },
                                color = HlMuted,
                                fontSize = 12.sp
                            )
                        }
                        if (pinned) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.VerifiedUser, null, tint = HlOk, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Key pinned", color = HlOk, fontSize = 11.sp)
                            }
                        }
                    }
                    if (!isMe && dev.caps.host) {
                        Button(
                            enabled = dev.online && dev.allowControl,
                            onClick = { state.activeTarget = dev },
                            colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                        ) {
                            Text("Connect", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    // 8-digit pairing code approval modal
    approveTarget?.let { target ->
        val code = remember(target.publicKey) { DeviceIdentity.pairCode(target.publicKey) }
        AlertDialog(
            onDismissRequest = { approveTarget = null },
            containerColor = HlSurface,
            title = { Text("Approve ${target.name}?", color = HlInk) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Verify this 8-digit code matches ${target.name}:", color = HlMuted, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        code,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = HlAccent
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val d = target
                        approveTarget = null
                        scope.launch {
                            try { state.approveDevice(d) }
                            catch (e: Exception) { state.statusBanner = e.message }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                ) { Text("Codes match — approve") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val d = target
                    approveTarget = null
                    scope.launch { try { state.removeDevice(d) } catch (_: Exception) {} }
                }) { Text("Remove", color = HlDanger) }
            }
        )
    }
}
