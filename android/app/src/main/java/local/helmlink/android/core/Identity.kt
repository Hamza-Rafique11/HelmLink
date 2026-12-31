package local.helmlink.android.core

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure native Ed25519 device identity (BouncyCastle) stored in Android Keystore vault.
 * Works identically on LAN HTTP and HTTPS with zero browser WebCrypto limitations.
 * Message formats, pairCode, and linkCode match HelmLink Server & Desktop byte-for-byte.
 */
class DeviceIdentity private constructor(
    private val privateKey: Ed25519PrivateKeyParameters,
    val publicKey: String
) {
    fun sign(message: String): String {
        require(SIGNABLE_REGEX.containsMatchIn(message)) {
            "Refusing to sign unrecognized message format"
        }
        val signer = Ed25519Signer()
        signer.init(true, privateKey)
        val bytes = message.toByteArray(Charsets.UTF_8)
        signer.update(bytes, 0, bytes.size)
        return b64uEncode(signer.generateSignature())
    }

    companion object {
        private const val SEED_KEY = "hl.identity.seed"
        private val SIGNABLE_REGEX = Regex("^helmlink/(endorse|dtls)/v1\\|")

        fun load(store: KeyValueStore): DeviceIdentity {
            val seedBytes = store.get(SEED_KEY)?.let { b64uDecode(it) }?.takeIf { it.size == 32 }
                ?: ByteArray(32).also {
                    SecureRandom().nextBytes(it)
                    store.put(SEED_KEY, b64uEncode(it))
                }
            val priv = Ed25519PrivateKeyParameters(seedBytes, 0)
            val pub = priv.generatePublicKey()
            return DeviceIdentity(priv, b64uEncode(pub.encoded))
        }

        fun reset(store: KeyValueStore): DeviceIdentity {
            store.put(SEED_KEY, null)
            return load(store)
        }

        fun verify(publicKeyB64u: String, message: String, signatureB64u: String?): Boolean {
            if (signatureB64u.isNullOrBlank()) return false
            return try {
                val pubBytes = b64uDecode(publicKeyB64u)
                val sigBytes = b64uDecode(signatureB64u)
                if (pubBytes.size != 32 || sigBytes.size != 64) return false
                val pub = Ed25519PublicKeyParameters(pubBytes, 0)
                val verifier = Ed25519Signer()
                verifier.init(false, pub)
                val msgBytes = message.toByteArray(Charsets.UTF_8)
                verifier.update(msgBytes, 0, msgBytes.size)
                verifier.verifySignature(sigBytes)
            } catch (_: Exception) {
                false
            }
        }

        fun endorsementMessage(deviceId: String, publicKey: String): String =
            "helmlink/endorse/v1|$deviceId|$publicKey"

        fun sdpFingerprints(sdp: String): String {
            val fps = sortedSetOf<String>()
            val regex = Regex("^a=fingerprint:(\\S+)\\s+(\\S+)")
            for (line in sdp.split(Regex("\\r?\\n"))) {
                val m = regex.find(line.trim()) ?: continue
                fps.add("${m.groupValues[1].lowercase()} ${m.groupValues[2].uppercase()}")
            }
            return fps.joinToString(",")
        }

        fun handshakeMessage(sessionId: String, role: String, sdp: String): String =
            "helmlink/dtls/v1|$sessionId|$role|${sdpFingerprints(sdp)}"

        fun pairCode(publicKeyB64u: String): String {
            val n = firstUint32Sha256(b64uDecode(publicKeyB64u))
            val s = (n % 100_000_000L).toString().padStart(8, '0')
            return "${s.substring(0, 4)} ${s.substring(4)}"
        }

        fun linkCode(offerSdp: String, answerSdp: String): String {
            val input = "${sdpFingerprints(offerSdp)}|${sdpFingerprints(answerSdp)}".toByteArray(Charsets.UTF_8)
            val n = firstUint32Sha256(input)
            val s = (n % 1_000_000L).toString().padStart(6, '0')
            return "${s.substring(0, 3)} ${s.substring(3)}"
        }

        private fun firstUint32Sha256(data: ByteArray): Long {
            val h = MessageDigest.getInstance("SHA-256").digest(data)
            return ((h[0].toLong() and 0xFF) shl 24) or
                ((h[1].toLong() and 0xFF) shl 16) or
                ((h[2].toLong() and 0xFF) shl 8) or
                (h[3].toLong() and 0xFF)
        }

        fun b64uEncode(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun b64uDecode(str: String): ByteArray =
            Base64.getUrlDecoder().decode(str)
    }
}
