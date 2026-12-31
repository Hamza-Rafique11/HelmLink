package local.helmlink.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import local.helmlink.android.core.ApiException

@Composable
fun AuthScreen(
    state: AppState,
    onScanQr: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var isSignUp by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totp by remember { mutableStateOf("") }
    var needsTotp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { state.scanLan() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HlBg)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text("HelmLink", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = HlAccent)
        Text(
            "Standalone E2EE Remote Control • Native Ed25519",
            fontSize = 13.sp,
            color = HlMuted
        )
        Spacer(Modifier.height(20.dp))

        // Server connection card (works over local Wi-Fi HTTP or remote HTTPS — zero browser flags!)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(HlSurface, RoundedCornerShape(14.dp))
                .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                .padding(16.dp)
        ) {
            Text("HelmLink Server URL", fontWeight = FontWeight.SemiBold, color = HlInk, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = state.serverUrl,
                onValueChange = { state.updateServerUrl(it, trimSlash = false) },
                placeholder = { Text("http://192.168.1.15:8080") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { state.scanLan() },
                    enabled = !state.discovering,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.WifiFind, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.discovering) "Scanning..." else "Find PC")
                }
                OutlinedButton(
                    onClick = onScanQr,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Scan QR")
                }
            }
            if (state.discoveredHosts.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Found on Wi-Fi (tap to use):", color = HlOk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                for (host in state.discoveredHosts) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .background(HlSurface2, RoundedCornerShape(10.dp))
                            .border(1.dp, HlOk.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .clickable { state.updateServerUrl(host.url) }
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(host.name, color = HlInk, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(host.url, color = HlAccent, fontSize = 12.sp)
                        }
                        Text("Use", color = HlOk, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Credentials card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(HlSurface, RoundedCornerShape(14.dp))
                .border(1.dp, HlBorder, RoundedCornerShape(14.dp))
                .padding(16.dp)
        ) {
            Text(
                when {
                    needsTotp -> "Two-Step Verification"
                    isSignUp -> "Create Account"
                    else -> "Sign In"
                },
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = HlInk
            )

            error?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    it,
                    color = HlDanger,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(HlDanger.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                )
            }

            Spacer(Modifier.height(12.dp))

            if (!needsTotp) {
                if (isSignUp) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                }

                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password (10+ chars)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                OutlinedTextField(
                    value = totp,
                    onValueChange = { totp = it },
                    label = { Text("6-digit Authenticator Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(16.dp))

            Button(
                enabled = !busy,
                onClick = {
                    error = null
                    val url = state.serverUrl.trim()
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        error = "Server URL must start with http:// or https://"
                        return@Button
                    }
                    state.updateServerUrl(url)
                    busy = true
                    scope.launch {
                        try {
                            if (isSignUp) state.signUp(email.trim(), password, name.trim().ifBlank { null })
                            else state.signIn(email.trim(), password, totp.trim().ifBlank { null })
                        } catch (e: ApiException) {
                            if (e.code == "totp_required") needsTotp = true
                            else error = e.message
                        } catch (e: Exception) {
                            error = e.message ?: "Connection failed"
                        } finally {
                            busy = false
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text(
                    when {
                        busy -> "Connecting..."
                        needsTotp -> "Verify Code"
                        isSignUp -> "Create Account"
                        else -> "Sign In"
                    },
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                if (needsTotp) {
                    TextButton(onClick = { needsTotp = false; totp = "" }) { Text("Back to password") }
                } else {
                    TextButton(onClick = { isSignUp = !isSignUp; error = null }) {
                        Text(if (isSignUp) "Already have an account? Sign in" else "Need an account? Create one")
                    }
                }
            }
        }
    }
}
