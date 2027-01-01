package local.helmlink.android.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

/**
 * Rock-solid Bluetooth SPP (RFCOMM) companion client for HelmLink v2.1.0.
 *
 * Fixes over v2.0:
 * - Standard SPP UUID (00001101-...) matching Windows Winsock SDP advertising.
 * - 3-tier RFCOMM connection fallback (secure SPP -> insecure SPP -> reflection channel 1).
 * - Dedicated background reader coroutine (prevents clipboard deadlocks/hangs).
 * - Dedicated 60 Hz coalescing mouse-move buffer (eliminates drag stutter).
 * - Remembers last MAC + exposes lastError & 1-tap reconnect().
 */
class BluetoothController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: BluetoothSocket? = null
    private var outStream: OutputStream? = null
    private var reader: BufferedReader? = null
    private var readerJob: Job? = null
    private var moveFlushJob: Job? = null
    private var pendingClipboard: CompletableDeferred<String?>? = null

    private val moveLock = Any()
    private var pendingDx = 0f
    private var pendingDy = 0f

    private var lastMac: String? = null
    private var lastToken: String? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _peerName = MutableStateFlow<String?>(null)
    val peerName: StateFlow<String?> = _peerName

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    val canReconnect: Boolean get() = !lastMac.isNullOrBlank() && !lastToken.isNullOrBlank()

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
    private fun openSocketWithFallback(device: BluetoothDevice): BluetoothSocket {
        var lastEx: Exception? = null

        // Attempt 1: Standard secure SPP UUID
        try {
            val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            return s
        } catch (e: IOException) {
            lastEx = e
        }

        // Attempt 2: Insecure SPP UUID (fixes some Samsung/Xiaomi SDP quirks)
        try {
            val s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            return s
        } catch (e: IOException) {
            lastEx = e
        }

        // Attempt 3: Reflection fallback on RFCOMM channel 1
        try {
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(device, 1) as BluetoothSocket
            s.connect()
            return s
        } catch (e: Exception) {
            lastEx = e
        }

        throw IOException(
            "Could not open Bluetooth link to PC. Make sure HelmLink Launcher is running on your PC and both devices are paired. (${lastEx?.message ?: "RFCOMM error"})"
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(
        context: Context,
        macAddress: String,
        deviceToken: String
    ): JSONObject = withContext(Dispatchers.IO) {
        if (!hasPermission(context)) throw SecurityException("Bluetooth permission not granted")
        _lastError.value = null
        lastMac = macAddress
        lastToken = deviceToken
        disconnect(clearError = false)

        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw IllegalStateException("Bluetooth not supported on this device")
        val adapter = bm.adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        if (!adapter.isEnabled) throw IllegalStateException("Turn on Bluetooth first")

        val device = adapter.getRemoteDevice(macAddress)
        try { adapter.cancelDiscovery() } catch (_: Exception) {}

        val s = try {
            openSocketWithFallback(device)
        } catch (e: Exception) {
            _lastError.value = e.message
            throw e
        }

        val out = s.outputStream
        val r = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))

        val authMsg = JSONObject().put("t", "bt_auth").put("token", deviceToken).toString() + "\n"
        out.write(authMsg.toByteArray(Charsets.UTF_8))
        out.flush()

        val line = withTimeout(10_000L) { r.readLine() }
            ?: run {
                try { s.close() } catch (_: Exception) {}
                val err = "PC closed Bluetooth connection during sign-in"
                _lastError.value = err
                throw IllegalStateException(err)
            }
        val reply = JSONObject(line)
        if (reply.optString("t") != "bt_hello") {
            try { s.close() } catch (_: Exception) {}
            val err = reply.optString("e", "Bluetooth authentication failed")
            _lastError.value = err
            throw SecurityException(err)
        }

        socket = s
        outStream = out
        reader = r
        _peerName.value = reply.optString("name", device.name ?: macAddress)
        _connected.value = true
        _lastError.value = null

        startReaderLoop(r)
        startMoveFlushLoop()
        reply
    }

    suspend fun reconnect(context: Context): JSONObject {
        val mac = lastMac ?: throw IllegalStateException("No previous Bluetooth PC saved")
        val token = lastToken ?: throw IllegalStateException("Sign in first")
        return connect(context, mac, token)
    }

    private fun startReaderLoop(r: BufferedReader) {
        readerJob?.cancel()
        readerJob = scope.launch {
            try {
                while (_connected.value) {
                    val line = r.readLine() ?: break
                    val msg = try { JSONObject(line) } catch (_: Exception) { continue }
                    when (msg.optString("t")) {
                        "clip" -> {
                            val def = pendingClipboard
                            pendingClipboard = null
                            def?.complete(msg.optString("text"))
                        }
                    }
                }
            } catch (e: Exception) {
                if (_connected.value) _lastError.value = "Bluetooth disconnected: ${e.message ?: "link lost"}"
            } finally {
                pendingClipboard?.complete(null)
                pendingClipboard = null
                if (_connected.value) disconnect(clearError = false)
            }
        }
    }

    private fun startMoveFlushLoop() {
        moveFlushJob?.cancel()
        moveFlushJob = scope.launch {
            while (_connected.value) {
                delay(16L) // 60 Hz smooth coalesced Bluetooth mouse moves
                val dx: Float
                val dy: Float
                synchronized(moveLock) {
                    dx = pendingDx
                    dy = pendingDy
                    pendingDx = 0f
                    pendingDy = 0f
                }
                if (dx != 0f || dy != 0f) {
                    writeRaw(JSONObject().put("t", "mm").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
                }
            }
        }
    }

    /**
     * Thread-safe, zero-allocation queue for touchpad drag deltas (flushed at 60 Hz).
     */
    fun queueMove(dx: Float, dy: Float) {
        synchronized(moveLock) {
            pendingDx += dx
            pendingDy += dy
        }
    }

    private fun writeRaw(obj: JSONObject): Boolean {
        val out = outStream ?: return false
        return try {
            val bytes = (obj.toString() + "\n").toByteArray(Charsets.UTF_8)
            synchronized(this) {
                out.write(bytes)
                out.flush()
            }
            true
        } catch (e: Exception) {
            _lastError.value = "Bluetooth write failed: ${e.message ?: "link lost"}"
            disconnect(clearError = false)
            false
        }
    }

    suspend fun send(obj: JSONObject): Boolean = withContext(Dispatchers.IO) {
        writeRaw(obj)
    }

    suspend fun requestClipboard(timeoutMs: Long = 3_000L): String? = withContext(Dispatchers.IO) {
        val def = CompletableDeferred<String?>()
        pendingClipboard?.cancel()
        pendingClipboard = def
        if (!writeRaw(JSONObject().put("t", "clip.get"))) {
            pendingClipboard = null
            return@withContext null
        }
        return@withContext try {
            withTimeout(timeoutMs) { def.await() }
        } catch (_: Exception) {
            if (pendingClipboard === def) pendingClipboard = null
            null
        }
    }

    fun disconnect(clearError: Boolean = true) {
        _connected.value = false
        _peerName.value = null
        if (clearError) _lastError.value = null
        readerJob?.cancel()
        moveFlushJob?.cancel()
        readerJob = null
        moveFlushJob = null
        pendingClipboard?.complete(null)
        pendingClipboard = null
        synchronized(moveLock) {
            pendingDx = 0f
            pendingDy = 0f
        }
        try { outStream?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        outStream = null
        reader = null
        socket = null
    }

    companion object {
        // Standard Bluetooth Serial Port Profile (SPP) UUID — universally supported on Windows + Android
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
