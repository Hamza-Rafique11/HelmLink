package local.helmlink.android.core

import org.json.JSONObject

class TrustException(message: String, val code: String) : Exception(message)

data class TrustState(
    var rootId: String?,
    val pins: MutableMap<String, String>
)

/**
 * Hardened Ed25519 Chain-of-Trust verifier (mirrors web/js/trust.js, closing Audit Finding C-1 & H-1).
 *
 * Security invariants:
 * 1. Persists { rootId, pins } locally in Android Keystore vault.
 * 2. Once ANY local rootId is locked, no other unendorsed device (endorsedBy == null) is ever accepted,
 *    regardless of server-reported endorsedBy fields or omitted devices.
 * 3. For a secondary device whose rootId is not yet locked, an unendorsed root R is ONLY accepted
 *    by walking valid Ed25519 endorsements upward from our already-pinned key.
 * 4. Local pins are NEVER wiped on server WebSocket 4001/4003 disconnect codes.
 */
class TrustStore(private val store: KeyValueStore) {
    private val key = "hl.pins"

    fun load(): TrustState {
        val raw = store.get(key) ?: return TrustState(null, mutableMapOf())
        return try {
            val obj = JSONObject(raw)
            val root = if (obj.isNull("rootId")) null else obj.optString("rootId").ifEmpty { null }
            val pinsObj = obj.optJSONObject("pins") ?: JSONObject()
            val map = mutableMapOf<String, String>()
            val it = pinsObj.keys()
            while (it.hasNext()) {
                val k = it.next()
                map[k] = pinsObj.getString(k)
            }
            TrustState(root, map)
        } catch (_: Exception) {
            TrustState(null, mutableMapOf())
        }
    }

    private fun save(state: TrustState) {
        val pinsObj = JSONObject()
        for ((k, v) in state.pins) pinsObj.put(k, v)
        val out = JSONObject()
            .put("rootId", state.rootId ?: JSONObject.NULL)
            .put("pins", pinsObj)
        store.put(key, out.toString())
    }

    fun pinSelf(deviceId: String, publicKey: String, isRoot: Boolean) {
        val state = load()
        state.pins[deviceId] = publicKey
        if (isRoot && state.rootId == null) state.rootId = deviceId
        save(state)
    }

    fun pin(deviceId: String, publicKey: String) {
        val state = load()
        state.pins[deviceId] = publicKey
        save(state)
    }

    fun isPinned(deviceId: String): Boolean = load().pins.containsKey(deviceId)

    fun clear() {
        store.put(key, null)
    }

    private fun bootstrapRootFromPinned(all: List<Device>, state: TrustState) {
        if (state.rootId != null || state.pins.isEmpty()) return

        for (startId in state.pins.keys.toList()) {
            val startDev = all.firstOrNull { it.id == startId } ?: continue
            if (startDev.publicKey != state.pins[startId]) continue
            if (startDev.endorsedBy == null) {
                state.rootId = startDev.id
                return
            }

            val chain = mutableListOf<Device>()
            val seen = mutableSetOf(startDev.id)
            var cur = startDev
            var valid = true
            while (cur.endorsedBy != null) {
                val parentId = cur.endorsedBy!!
                if (!seen.add(parentId)) {
                    valid = false
                    break
                }
                val parent = all.firstOrNull { it.id == parentId }
                if (parent == null || !parent.trusted) {
                    valid = false
                    break
                }
                val pinnedParent = state.pins[parent.id]
                if (pinnedParent != null && pinnedParent != parent.publicKey) {
                    valid = false
                    break
                }
                val ok = DeviceIdentity.verify(
                    parent.publicKey,
                    DeviceIdentity.endorsementMessage(cur.id, cur.publicKey),
                    cur.endorsement
                )
                if (!ok) {
                    valid = false
                    break
                }
                chain.add(parent)
                cur = parent
            }

            if (valid && chain.isNotEmpty() && cur.endorsedBy == null) {
                for (ancestor in chain) state.pins[ancestor.id] = ancestor.publicKey
                state.rootId = cur.id
                return
            }
        }
    }

    private fun verifyChain(
        deviceId: String,
        all: List<Device>,
        state: TrustState,
        seen: MutableSet<String>
    ): String {
        val dev = all.firstOrNull { it.id == deviceId }
            ?: throw TrustException("Device is not on this account", "unknown")

        val pinned = state.pins[deviceId]
        if (pinned != null) {
            if (pinned != dev.publicKey) {
                throw TrustException(
                    "The security key for \"${dev.name}\" has changed. Remove and re-approve it if reinstalled.",
                    "key_changed"
                )
            }
            return dev.publicKey
        }

        if (!dev.trusted) throw TrustException("\"${dev.name}\" is awaiting approval", "untrusted")
        if (!seen.add(deviceId)) throw TrustException("Approval chain loops back on itself", "loop")

        if (dev.endorsedBy != null) {
            val approverKey = verifyChain(dev.endorsedBy, all, state, seen)
            val ok = DeviceIdentity.verify(
                approverKey,
                DeviceIdentity.endorsementMessage(dev.id, dev.publicKey),
                dev.endorsement
            )
            if (!ok) {
                throw TrustException("The approval signature for \"${dev.name}\" is invalid", "bad_endorsement")
            }
        } else {
            val hasAnyPin = state.pins.isNotEmpty()
            if (state.rootId != null && state.rootId != deviceId) {
                throw TrustException("\"${dev.name}\" has no valid approval from a trusted device", "no_endorsement")
            }
            if (state.rootId == null && hasAnyPin) {
                throw TrustException("\"${dev.name}\" has no valid approval from a trusted device", "no_endorsement")
            }
            state.rootId = deviceId
        }

        state.pins[deviceId] = dev.publicKey
        return dev.publicKey
    }

    fun keyFor(deviceId: String, roster: Roster): String {
        if (roster.devices.none { it.id == deviceId }) {
            throw TrustException("That device has been removed", "unknown")
        }
        val state = load()
        val all = roster.devices + roster.revokedKeys
        bootstrapRootFromPinned(all, state)
        val pub = verifyChain(deviceId, all, state, mutableSetOf())
        save(state)
        return pub
    }
}
