package local.helmlink.android.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiException(val status: Int, val code: String, message: String) : Exception(message)

enum class AuthMode { USER, DEVICE, NONE }

class ApiClient(private val store: KeyValueStore) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val refreshMutex = Mutex()

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    var serverUrl: String
        get() = (store.get(KEY_SERVER) ?: "http://192.168.1.100:8080").trimEnd('/')
        set(value) = store.put(KEY_SERVER, value.trim().trimEnd('/'))

    private var authObj: JSONObject? = loadJson(KEY_AUTH)
    private var deviceObj: JSONObject? = loadJson(KEY_DEVICE)

    val isSignedIn: Boolean get() = !authObj?.optString("refreshToken").isNullOrEmpty()
    val currentUser: User? get() = authObj?.optJSONObject("user")?.let { User.fromJson(it) }
    val deviceToken: String? get() = deviceObj?.optString("deviceToken")?.ifEmpty { null }
    val currentDevice: Device? get() = deviceObj?.optJSONObject("device")?.let { Device.fromJson(it) }

    private fun loadJson(key: String): JSONObject? = try {
        store.get(key)?.let { JSONObject(it) }
    } catch (_: Exception) {
        null
    }

    private fun saveAuth(obj: JSONObject?) {
        authObj = if (obj == null) null else JSONObject()
            .put("accessToken", obj.optString("accessToken"))
            .put("refreshToken", obj.optString("refreshToken"))
            .put("accessExp", System.currentTimeMillis() + obj.optLong("accessExpiresIn", 900L) * 1000L - 30_000L)
            .put("user", obj.optJSONObject("user"))
        store.put(KEY_AUTH, authObj?.toString())
    }

    fun saveDevice(device: JSONObject?, token: String?) {
        deviceObj = if (device == null || token == null) null else JSONObject()
            .put("device", device)
            .put("deviceToken", token)
        store.put(KEY_DEVICE, deviceObj?.toString())
    }

    fun updateStoredUser(userObj: JSONObject, tokens: JSONObject? = null) {
        if (tokens != null && !tokens.optString("refreshToken").isNullOrEmpty()) {
            saveAuth(JSONObject(tokens.toString()).put("user", userObj))
        } else if (authObj != null) {
            authObj!!.put("user", userObj)
            store.put(KEY_AUTH, authObj.toString())
        }
    }

    private suspend fun raw(
        method: String,
        path: String,
        body: JSONObject? = null,
        authHeader: String? = null
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = "${serverUrl}/api$path"
        val reqBuilder = Request.Builder().url(url)
        if (authHeader != null) reqBuilder.header("Authorization", authHeader)

        val reqBody = body?.toString()?.toRequestBody(jsonType)
        when (method) {
            "GET" -> reqBuilder.get()
            "POST" -> reqBuilder.post(reqBody ?: "{}".toRequestBody(jsonType))
            "PATCH" -> reqBuilder.patch(reqBody ?: "{}".toRequestBody(jsonType))
            "DELETE" -> if (reqBody != null) reqBuilder.delete(reqBody) else reqBuilder.delete()
            else -> reqBuilder.method(method, reqBody)
        }

        val resp = try {
            http.newCall(reqBuilder.build()).execute()
        } catch (e: Exception) {
            throw ApiException(0, "offline", "Cannot reach HelmLink server at $serverUrl (${e.message ?: "network error"})")
        }

        resp.use { r ->
            val text = r.body?.string().orEmpty()
            val json = try {
                if (text.isNotBlank()) JSONObject(text) else JSONObject()
            } catch (_: Exception) {
                JSONObject()
            }
            if (!r.isSuccessful) {
                throw ApiException(
                    r.code,
                    json.optString("error", "error"),
                    json.optString("message", "Request failed (${r.code})")
                )
            }
            json
        }
    }

    private suspend fun refreshTokenLocked() {
        refreshMutex.withLock {
            val rt = authObj?.optString("refreshToken")?.ifEmpty { null }
                ?: throw ApiException(401, "unauthorized", "Sign in again")
            try {
                val res = raw("POST", "/auth/refresh", JSONObject().put("refreshToken", rt))
                saveAuth(res)
            } catch (e: ApiException) {
                if (e.status == 401) saveAuth(null)
                throw e
            }
        }
    }

    suspend fun call(
        method: String,
        path: String,
        body: JSONObject? = null,
        mode: AuthMode = AuthMode.USER
    ): JSONObject {
        return when (mode) {
            AuthMode.NONE -> raw(method, path, body)
            AuthMode.DEVICE -> {
                val tok = deviceToken ?: throw ApiException(401, "no_device", "Device is not registered")
                raw(method, path, body, "Device $tok")
            }
            AuthMode.USER -> {
                val cur = authObj ?: throw ApiException(401, "unauthorized", "Sign in again")
                if (System.currentTimeMillis() > cur.optLong("accessExp", 0L)) refreshTokenLocked()
                val at = authObj?.optString("accessToken") ?: throw ApiException(401, "unauthorized", "Sign in again")
                try {
                    raw(method, path, body, "Bearer $at")
                } catch (e: ApiException) {
                    if (e.status != 401 || e.code == "bad_credentials" || e.code == "bad_totp") throw e
                    refreshTokenLocked()
                    val at2 = authObj?.optString("accessToken") ?: throw e
                    raw(method, path, body, "Bearer $at2")
                }
            }
        }
    }

    suspend fun signup(email: String, password: String, name: String?): User {
        val body = JSONObject().put("email", email).put("password", password)
        if (!name.isNullOrBlank()) body.put("name", name)
        val res = raw("POST", "/auth/signup", body)
        saveAuth(res)
        return currentUser!!
    }

    suspend fun login(email: String, password: String, totp: String? = null): User {
        val body = JSONObject().put("email", email).put("password", password)
        if (!totp.isNullOrBlank()) body.put("totp", totp)
        val res = raw("POST", "/auth/login", body)
        saveAuth(res)
        return currentUser!!
    }

    suspend fun logout(removeDevice: Boolean = true) {
        if (removeDevice) {
            currentDevice?.id?.let { id ->
                try { call("DELETE", "/devices/$id", mode = AuthMode.DEVICE) } catch (_: Exception) {}
            }
        }
        authObj?.optString("refreshToken")?.takeIf { it.isNotEmpty() }?.let { rt ->
            try { raw("POST", "/auth/logout", JSONObject().put("refreshToken", rt)) } catch (_: Exception) {}
        }
        saveAuth(null)
        if (removeDevice) saveDevice(null, null)
    }

    companion object {
        private const val KEY_SERVER = "hl.server_url"
        private const val KEY_AUTH = "hl.auth"
        private const val KEY_DEVICE = "hl.device"
    }
}
