package local.helmlink.android.core

import org.json.JSONObject

data class HostPolicy(
    val allowControl: Boolean = true,
    val requireApproval: Boolean = true // Safe-by-default: require explicit prompt on phone
)

/**
 * Local OS-Vault Host Security Policy (closes Audit Finding C-2 on Android).
 * Server-returned allowControl / requireApproval values are never trusted for enforcement.
 */
class LocalPolicy(private val store: KeyValueStore) {
    private val key = "hl.local_policy"

    fun get(): HostPolicy {
        val raw = store.get(key) ?: return HostPolicy()
        return try {
            val o = JSONObject(raw)
            HostPolicy(
                allowControl = o.optBoolean("allowControl", true),
                requireApproval = o.optBoolean("requireApproval", true)
            )
        } catch (_: Exception) {
            HostPolicy()
        }
    }

    fun set(allowControl: Boolean? = null, requireApproval: Boolean? = null): HostPolicy {
        val cur = get()
        val next = HostPolicy(
            allowControl = allowControl ?: cur.allowControl,
            requireApproval = requireApproval ?: cur.requireApproval
        )
        store.put(
            key,
            JSONObject()
                .put("allowControl", next.allowControl)
                .put("requireApproval", next.requireApproval)
                .toString()
        )
        return next
    }

    fun canAcceptIncoming(): Boolean = get().allowControl
    fun mustPromptUser(): Boolean = get().requireApproval
}
