package local.helmlink.android.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

/**
 * Bluetooth RFCOMM (SPP) companion client for HelmLink.
 * - Discovers the paired PC's live Wi-Fi URL & MAC addresses even if UDP broadcast is blocked.
 * - Provides fallback trackpad, keyboard, and clipboard control when Wi-Fi is completely offline.
 */
class BluetoothController {
    private var socket: BluetoothSocket? = null
    private var outStream: OutputStream? = null
    private var reader: BufferedReader? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _peerName = MutableStateFlow<String?>(null)
    val peerName: StateFlow<String?> = _peerName

    fun hasPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun pairedDevices(context: Context): List<Pair<String, String>> {
        if (!hasPermission(context)) return emptyList()
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter ?: return emptyList()
            if (!adapter.isEnabled) return emptyList()
            adapter.bondedDevices
                ?.map { (it.name ?: it.address) to it.address }
                ?.sortedBy { it.first.lowercase() }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(
        context: Context,
        macAddress: String,
        deviceToken: String
    ): JSONObject = withContext(Dispatchers.IO) {
        if (!hasPermission(context)) throw SecurityException("Bluetooth permission not granted")
        disconnect()
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw IllegalStateException("Bluetooth not supported on this device")
        val adapter = bm.adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) throw IllegalStateException("Turn on Bluetooth first")

        val device = adapter.getRemoteDevice(macAddress)
        try { adapter.cancelDiscovery() } catch (_: Exception) {}

        val s = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
        s.connect()
        val out = s.outputStream
        val r = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))

        val authMsg = JSONObject().put("t", "bt_auth").put("token", deviceToken).toString() + "\n"
        out.write(authMsg.toByteArray(Charsets.UTF_8))
        out.flush()

        val line = r.readLine() ?: throw IllegalStateException("PC closed Bluetooth connection")
        val reply = JSONObject(line)
        if (reply.optString("t") != "bt_hello") {
            s.close()
            throw SecurityException(reply.optString("e", "Bluetooth authentication failed"))
        }

        socket = s
        outStream = out
        reader = r
        _peerName.value = reply.optString("name", device.name ?: macAddress)
        _connected.value = true
        reply
    }

    suspend fun send(obj: JSONObject): Boolean = withContext(Dispatchers.IO) {
        val out = outStream ?: return@withContext false
        try {
            val bytes = (obj.toString() + "\n").toByteArray(Charsets.UTF_8)
            synchronized(this@BluetoothController) {
                out.write(bytes)
                out.flush()
            }
            true
        } catch (_: Exception) {
            disconnect()
            false
        }
    }

    suspend fun requestClipboard(): String? = withContext(Dispatchers.IO) {
        val r = reader ?: return@withContext null
        if (!send(JSONObject().put("t", "clip.get"))) return@withContext null
        return@withContext try {
            val line = r.readLine() ?: return@withContext null
            JSONObject(line).optString("text")
        } catch (_: Exception) {
            null
        }
    }

    fun disconnect() {
        _connected.value = false
        _peerName.value = null
        try { outStream?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        outStream = null
        reader = null
        socket = null
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7c8a4f20-6b3e-4c91-a8d2-5f1e9c0b3a4d")
    }
}
