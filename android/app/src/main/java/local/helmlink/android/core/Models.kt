package local.helmlink.android.core

import org.json.JSONArray
import org.json.JSONObject

data class User(
    val id: String,
    val email: String,
    val name: String,
    val twoFactor: Boolean
) {
    companion object {
        fun fromJson(o: JSONObject): User = User(
            id = o.optString("id"),
            email = o.optString("email"),
            name = o.optString("name"),
            twoFactor = o.optBoolean("twoFactor", false)
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("email", email)
        .put("name", name)
        .put("twoFactor", twoFactor)
}

data class Caps(
    val host: Boolean = false,
    val control: Boolean = true,
    val input: String = "none",
    val clipboard: Boolean = false,
    val files: Boolean = false,
    val apps: Boolean = false
) {
    companion object {
        fun fromJson(o: JSONObject?): Caps = if (o == null) Caps() else Caps(
            host = o.optBoolean("host", false),
            control = o.optBoolean("control", true),
            input = o.optString("input", "none"),
            clipboard = o.optBoolean("clipboard", false),
            files = o.optBoolean("files", false),
            apps = o.optBoolean("apps", false)
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("host", host)
        .put("control", control)
        .put("input", input)
        .put("clipboard", clipboard)
        .put("files", files)
        .put("apps", apps)
}

data class Device(
    val id: String,
    val name: String,
    val platform: String,
    val caps: Caps,
    val publicKey: String,
    val trusted: Boolean,
    val endorsedBy: String?,
    val endorsement: String?,
    val requireApproval: Boolean,
    val allowControl: Boolean,
    val recoveryUntil: Long?,
    val createdAt: Long,
    val lastSeenAt: Long?,
    val online: Boolean,
    val revoked: Boolean = false
) {
    companion object {
        fun fromJson(o: JSONObject): Device = Device(
            id = o.optString("id"),
            name = o.optString("name"),
            platform = o.optString("platform", "unknown"),
            caps = Caps.fromJson(o.optJSONObject("caps")),
            publicKey = o.optString("publicKey"),
            trusted = o.optBoolean("trusted", false),
            endorsedBy = if (o.isNull("endorsedBy")) null else o.optString("endorsedBy").ifEmpty { null },
            endorsement = if (o.isNull("endorsement")) null else o.optString("endorsement").ifEmpty { null },
            requireApproval = o.optBoolean("requireApproval", true),
            allowControl = o.optBoolean("allowControl", true),
            recoveryUntil = if (o.isNull("recoveryUntil")) null else o.optLong("recoveryUntil"),
            createdAt = o.optLong("createdAt", 0L),
            lastSeenAt = if (o.isNull("lastSeenAt")) null else o.optLong("lastSeenAt"),
            online = o.optBoolean("online", false),
            revoked = o.optBoolean("revoked", false)
        )
    }
}

data class Roster(
    val devices: List<Device>,
    val revokedKeys: List<Device>
) {
    companion object {
        fun empty() = Roster(emptyList(), emptyList())

        fun fromJson(o: JSONObject): Roster {
            fun parseList(arr: JSONArray?): List<Device> {
                if (arr == null) return emptyList()
                return (0 until arr.length()).map { Device.fromJson(arr.getJSONObject(it)) }
            }
            return Roster(
                devices = parseList(o.optJSONArray("devices")),
                revokedKeys = parseList(o.optJSONArray("revokedKeys"))
            )
        }
    }
}

data class SecurityEvent(
    val kind: String,
    val detail: String?,
    val ip: String?,
    val createdAt: Long
) {
    companion object {
        fun fromJson(o: JSONObject) = SecurityEvent(
            kind = o.optString("kind"),
            detail = if (o.isNull("detail")) null else o.optString("detail"),
            ip = if (o.isNull("ip")) null else o.optString("ip"),
            createdAt = o.optLong("created_at", 0L)
        )
    }
}
