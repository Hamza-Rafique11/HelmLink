package local.helmlink.android.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class DiscoveredHost(
    val name: String,
    val ip: String,
    val port: Int,
    val url: String,
    val macs: List<String>,
    val version: String
)

data class PingResult(
    val ok: Boolean,
    val latencyMs: Long,
    val hostName: String? = null,
    val macs: List<String> = emptyList(),
    val error: String? = null
)

/**
 * Zero-config LAN auto-discovery (UDP broadcast on port 48080), Wake-on-LAN magic packet
 * sender (UDP port 9), and live /healthz diagnostics helper.
 */
object LanDiscovery {
    const val DISCOVERY_PORT = 48080
    private const val PROBE_MESSAGE = "HELMLINK_DISCOVER_V1"
    private const val WOL_PORT = 9

    private fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out.toList()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast
                    if (b is Inet4Address) out.add(b)
                }
            }
        } catch (_: Exception) {}
        return out.toList()
    }

    private fun parseMacList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val m = arr.optString(i).trim().lowercase()
            if (m.isNotEmpty()) out.add(m)
        }
        return out
    }

    suspend fun discover(timeoutMs: Long = 1600L): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredHost>()
        val probe = PROBE_MESSAGE.toByteArray(Charsets.UTF_8)
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 350
            }
            for (addr in broadcastAddresses()) {
                try {
                    socket.send(DatagramPacket(probe, probe.size, addr, DISCOVERY_PORT))
                } catch (_: Exception) {}
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val json = try { JSONObject(text) } catch (_: Exception) { continue }
                if (json.optString("service") != "helmlink") continue
                val ip = packet.address.hostAddress ?: continue
                val port = json.optInt("port", 8080)
                val url = "http://$ip:$port"
                found[url] = DiscoveredHost(
                    name = json.optString("name", ip).ifBlank { ip },
                    ip = ip,
                    port = port,
                    url = url,
                    macs = parseMacList(json.optJSONArray("macs")),
                    version = json.optString("version", "2.0.0")
                )
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        found.values.toList()
    }

    /**
     * Builds a standard 102-byte Wake-on-LAN magic packet (6x 0xFF + 16x MAC bytes).
     */
    fun buildWolMagicPacket(mac: String): ByteArray {
        val hex = mac.replace(Regex("[:\\-.]"), "").trim()
        require(hex.length == 12 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Invalid MAC address: $mac"
        }
        val macBytes = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (r in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + r * 6, 6)
        }
        return packet
    }

    suspend fun sendWakeOnLan(macs: Collection<String>): Int = withContext(Dispatchers.IO) {
        var sentCount = 0
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true }
            val targets = broadcastAddresses()
            for (mac in macs) {
                val payload = try { buildWolMagicPacket(mac) } catch (_: Exception) { continue }
                for (addr in targets) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, addr, WOL_PORT))
                        sentCount++
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        sentCount
    }

    suspend fun pingHealth(serverUrl: String, http: OkHttpClient): PingResult = withContext(Dispatchers.IO) {
        val clean = serverUrl.trim().trimEnd('/')
        val start = System.currentTimeMillis()
        try {
            val req = Request.Builder().url("$clean/healthz").get().build()
            http.newCall(req).execute().use { resp ->
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PingResult(false, elapsed, error = "HTTP ${resp.code}")
                }
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                PingResult(
                    ok = json.optBoolean("ok", true),
                    latencyMs = elapsed,
                    hostName = json.optString("name").ifBlank { null },
                    macs = parseMacList(json.optJSONArray("macs"))
                )
            }
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            PingResult(false, elapsed, error = e.message ?: "Unreachable")
        }
    }
}
