package local.helmlink.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: AppState, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var curPw by remember { mutableStateOf("") }
    var newPw by remember { mutableStateOf("") }
    var revokeOthers by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { state.loadSecurityEvents() }

    val trustState = remember(state.roster) { state.trust.load() }

    Scaffold(
        containerColor = HlBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = HlSurface),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = HlInk)
                    }
                },
                title = { Text("Account & Security", fontWeight = FontWeight.Bold, color = HlInk) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            msg?.let {
                Text(
                    it,
                    color = HlAccent,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(HlSurface2, RoundedCornerShape(8.dp))
                        .padding(10.dp)
                )
            }

            // Account & Server card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface, RoundedCornerShape(14.dp))
                    .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                    .padding(16.dp)
            ) {
                Text("Account", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text("${state.user?.name ?: ""} (${state.user?.email ?: ""})", color = HlMuted, fontSize = 13.sp)
                Text("Server: ${state.serverUrl}", color = HlMuted, fontSize = 12.sp)
            }

            // Hardened Trust Store status card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface, RoundedCornerShape(14.dp))
                    .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                    .padding(16.dp)
            ) {
                Text("Cryptographic Trust Store (Android Keystore)", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text("Pinned device keys: ${trustState.pins.size}", color = HlOk, fontSize = 13.sp)
                Text(
                    "Locked root ID: ${trustState.rootId?.take(10)?.plus("…") ?: "pending"}",
                    color = HlMuted,
                    fontSize = 12.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Root key pinning prevents a compromised signaling server from injecting unendorsed devices or wiping your local pins.",
                    color = HlMuted,
                    fontSize = 12.sp
                )
            }

            // Password rotation card (M-1 fix)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface, RoundedCornerShape(14.dp))
                    .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                    .padding(16.dp)
            ) {
                Text("Change Password", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 15.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = curPw,
                    onValueChange = { curPw = it },
                    label = { Text("Current password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = newPw,
                    onValueChange = { newPw = it },
                    label = { Text("New password (10+ chars)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = revokeOthers, onCheckedChange = { revokeOthers = it })
                    Text("Also revoke all other devices", color = HlMuted, fontSize = 13.sp)
                }
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                state.changePassword(curPw, newPw, revokeOthers)
                                curPw = ""
                                newPw = ""
                                msg = "Password updated; previous tokens revoked."
                            } catch (e: Exception) {
                                msg = e.message
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                ) { Text("Update Password", fontWeight = FontWeight.Bold) }
            }

            // Recent security activity
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HlSurface, RoundedCornerShape(14.dp))
                    .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                    .padding(16.dp)
            ) {
                Text("Recent Security Activity", fontWeight = FontWeight.Bold, color = HlInk, fontSize = 15.sp)
                Spacer(Modifier.height(8.dp))
                if (state.events.isEmpty()) {
                    Text("No events loaded.", color = HlMuted, fontSize = 12.sp)
                } else {
                    for (ev in state.events.take(15)) {
                        Text(
                            "${ev.kind}${ev.detail?.let { ": $it" } ?: ""}${ev.ip?.let { " ($it)" } ?: ""}",
                            color = HlMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 3.dp)
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = { scope.launch { state.signOut() } },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Sign out of this phone", color = HlDanger)
            }
        }
    }
}
