package local.helmlink.android.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import local.helmlink.android.HelmLinkApplication

class MainActivity : ComponentActivity() {
    private val appState: AppState
        get() = (application as HelmLinkApplication).appState

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim()
        if (raw.isNullOrEmpty()) return@registerForActivityResult
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            appState.updateServerUrl(raw)
            Toast.makeText(this, "Server URL set: ${appState.serverUrl}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Invalid QR code (expected http:// or https:// URL)", Toast.LENGTH_LONG).show()
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openQrCapture()
        else Toast.makeText(this, "Camera permission is required to scan the QR code.", Toast.LENGTH_LONG).show()
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            appState.startSharing(data)
        } else {
            appState.statusBanner = "Screen sharing permission was cancelled."
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestMediaProjection()
    }

    private val bluetoothPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val granted = results.values.all { it }
        if (!granted) Toast.makeText(this, "Bluetooth permission is needed to connect via Bluetooth.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appState.ensureBooted()

        setContent {
            HelmLinkTheme {
                when {
                    !appState.signedIn -> AuthScreen(
                        state = appState,
                        onScanQr = { launchQrScanner() }
                    )
                    appState.activeTarget != null -> ViewerScreen(
                        state = appState,
                        target = appState.activeTarget!!,
                        onExit = { appState.activeTarget = null }
                    )
                    appState.showSettings -> SettingsScreen(
                        state = appState,
                        onBack = { appState.showSettings = false }
                    )
                    else -> DevicesScreen(
                        state = appState,
                        onRequestShare = { beginShareFlow() },
                        onOpenAccessibilitySettings = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onRequestBatteryOptimization = { requestBatteryExemption() },
                        onRequestBluetoothPermission = { requestBluetoothPermission() }
                    )
                }

                // Incoming connection approval dialog (local Keystore policy prompt)
                appState.incomingPrompt?.let { prompt ->
                    AlertDialog(
                        onDismissRequest = { prompt.decision.complete(false) },
                        containerColor = HlSurface,
                        title = { Text("${prompt.fromName} wants to connect", color = HlInk) },
                        text = {
                            Text(
                                "Verified device \"${prompt.fromName}\" (${prompt.fromPlatform}) requests ${prompt.mode} access to this phone.",
                                color = HlMuted
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = { prompt.decision.complete(true) },
                                colors = ButtonDefaults.buttonColors(containerColor = HlAccent, contentColor = HlAccentInk)
                            ) { Text("Allow") }
                        },
                        dismissButton = {
                            TextButton(onClick = { prompt.decision.complete(false) }) {
                                Text("Decline", color = HlDanger)
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        appState.refreshAccessibility()
        appState.signal?.nudge()
    }

    private fun launchQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openQrCapture()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun openQrCapture() {
        val opts = ScanOptions().apply {
            setPrompt("Scan the QR code from HelmLink Control Center on your PC")
            setBeepEnabled(false)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
        }
        qrLauncher.launch(opts)
    }

    private fun beginShareFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestMediaProjection()
        }
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun requestBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothPermLauncher.launch(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            )
        }
    }
}
