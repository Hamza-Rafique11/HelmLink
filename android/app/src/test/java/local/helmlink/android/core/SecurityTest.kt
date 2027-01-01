package local.helmlink.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecurityTest {

    private class MemoryStore : KeyValueStore {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private fun dev(
        id: String,
        name: String,
        pub: String,
        trusted: Boolean = true,
        endorsedBy: String? = null,
        endorsement: String? = null,
        revoked: Boolean = false
    ) = Device(
        id = id,
        name = name,
        platform = "android",
        caps = Caps(host = true, control = true, input = "touch"),
        publicKey = pub,
        trusted = trusted,
        endorsedBy = endorsedBy,
        endorsement = endorsement,
        requireApproval = true,
        allowControl = true,
        recoveryUntil = null,
        createdAt = 1L,
        lastSeenAt = 1L,
        online = true,
        revoked = revoked
    )

    @Test
    fun ed25519SignVerifyAndSigningOracleRestriction() {
        val id = DeviceIdentity.load(MemoryStore())
        val msg = DeviceIdentity.endorsementMessage("dev-1", id.publicKey)
        val sig = id.sign(msg)
        assertTrue(DeviceIdentity.verify(id.publicKey, msg, sig))
        assertFalse(DeviceIdentity.verify(id.publicKey, "$msg-tampered", sig))

        val code = DeviceIdentity.pairCode(id.publicKey)
        assertTrue(code.matches(Regex("^\\d{4} \\d{4}$")))

        // Must refuse to sign arbitrary non-HelmLink messages
        try {
            id.sign("arbitrary-untrusted-string")
            fail("Expected IllegalArgumentException for non-HelmLink message")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun hardenedC1BlocksMaliciousServerRootInjection() {
        val devA = DeviceIdentity.load(MemoryStore())
        val attackerX = DeviceIdentity.load(MemoryStore())
        val trust = TrustStore(MemoryStore())

        // Device A locked as local root
        trust.pinSelf("A", devA.publicKey, isRoot = true)

        // Malicious server injects unendorsed X and tampers with A.endorsedBy = "X"
        val evilRoster = Roster(
            devices = listOf(
                dev("A", "Laptop", devA.publicKey, endorsedBy = "X"),
                dev("X", "Evil", attackerX.publicKey, endorsedBy = null)
            ),
            revokedKeys = emptyList()
        )

        try {
            trust.keyFor("X", evilRoster)
            fail("Expected TrustException no_endorsement")
        } catch (e: TrustException) {
            assertEquals("no_endorsement", e.code)
        }
        assertFalse(trust.isPinned("X"))
    }

    @Test
    fun hardenedC1SecondaryDeviceBootstrapsTrueRootAndRejectsEvilUnendorsed() {
        val devA = DeviceIdentity.load(MemoryStore())
        val devB = DeviceIdentity.load(MemoryStore())
        val attackerX = DeviceIdentity.load(MemoryStore())
        val sigAB = devA.sign(DeviceIdentity.endorsementMessage("B", devB.publicKey))

        val trustOnB = TrustStore(MemoryStore())
        trustOnB.pinSelf("B", devB.publicKey, isRoot = false)

        val evilOnly = Roster(
            devices = listOf(
                dev("B", "Phone", devB.publicKey, endorsedBy = "A", endorsement = sigAB),
                dev("X", "Evil", attackerX.publicKey, endorsedBy = null)
            ),
            revokedKeys = emptyList()
        )
        try {
            trustOnB.keyFor("X", evilOnly)
            fail("Expected no_endorsement for unrelated unendorsed X")
        } catch (e: TrustException) {
            assertEquals("no_endorsement", e.code)
        }

        val realRoster = Roster(
            devices = listOf(
                dev("A", "Laptop", devA.publicKey, endorsedBy = null),
                dev("B", "Phone", devB.publicKey, endorsedBy = "A", endorsement = sigAB),
                dev("X", "Evil", attackerX.publicKey, endorsedBy = null)
            ),
            revokedKeys = emptyList()
        )
        assertEquals(devA.publicKey, trustOnB.keyFor("A", realRoster))
        assertEquals("A", trustOnB.load().rootId)

        // X is still blocked after root is locked
        try {
            trustOnB.keyFor("X", realRoster)
            fail("Expected no_endorsement for X after root lock")
        } catch (e: TrustException) {
            assertEquals("no_endorsement", e.code)
        }
    }

    @Test
    fun hardenedC2LocalPolicyDefaultsSafe() {
        val store = MemoryStore()
        val policy = LocalPolicy(store)
        assertTrue(policy.canAcceptIncoming())
        assertTrue(policy.mustPromptUser())
        policy.set(allowControl = false)
        assertFalse(policy.canAcceptIncoming())
        // Persists across reload
        assertFalse(LocalPolicy(store).canAcceptIncoming())
    }

    @Test
    fun safePathsBlocksDirectoryTraversalAndDeduplicates() {
        assertEquals("evil.txt", SafePaths.sanitizeFileName("../../../../evil.txt"))
        assertEquals("evil.exe", SafePaths.sanitizeFileName("..\\..\\Windows\\System32\\evil.exe"))
        assertTrue(SafePaths.sanitizeFileName("...").startsWith("file-"))
        assertFalse(SafePaths.sanitizeFileName("a\u0000b:c*d?e").contains('\u0000'))

        val base = java.nio.file.Files.createTempDirectory("helmlink-test").toFile()
        try {
            val child1 = SafePaths.resolveUniqueChild(base, "../../secret.txt")
            assertTrue(child1.canonicalPath.startsWith(base.canonicalPath + java.io.File.separator))
            assertEquals("secret.txt", child1.name)
            child1.writeText("first")

            val child2 = SafePaths.resolveUniqueChild(base, "secret.txt")
            assertEquals("secret (1).txt", child2.name)

            try {
                SafePaths.resolveInside(base, java.io.File(base, "../outside.txt"))
                fail("Expected SecurityException for parent escape")
            } catch (_: SecurityException) {
                // expected
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun sdpFingerprintExtractionAndLinkCodeAreDeterministic() {
        val offer = "v=0\r\na=fingerprint:sha-256 aa:bb:cc\r\n"
        val answer = "v=0\r\na=fingerprint:sha-256 11:22:33\r\n"
        assertEquals("sha-256 AA:BB:CC", DeviceIdentity.sdpFingerprints(offer))
        val code = DeviceIdentity.linkCode(offer, answer)
        assertTrue(code.matches(Regex("^\\d{3} \\d{3}$")))
        assertEquals(code, DeviceIdentity.linkCode(offer, answer))
    }

    @Test
    fun wakeOnLanMagicPacketIsValidAndRejectsBadMac() {
        val packet = LanDiscovery.buildWolMagicPacket("aa:bb:cc:11:22:33")
        assertEquals(102, packet.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), packet[i])
        val expected = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33)
        for (r in 0 until 16) {
            for (b in 0 until 6) {
                assertEquals(expected[b], packet[6 + r * 6 + b])
            }
        }
        try {
            LanDiscovery.buildWolMagicPacket("not-a-mac")
            fail("Expected IllegalArgumentException for invalid MAC")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun preferH264SdpMovesH264PayloadsFirstAndPreservesFallbacks() {
        val sampleSdp = buildString {
            append("v=0\r\n")
            append("m=video 9 UDP/TLS/RTP/SAVPF 96 97 98 100 102\r\n")
            append("a=rtpmap:96 VP8/90000\r\n")
            append("a=rtpmap:97 rtx/90000\r\n")
            append("a=rtpmap:98 VP9/90000\r\n")
            append("a=rtpmap:100 H264/90000\r\n")
            append("a=rtpmap:102 H264/90000\r\n")
        }
        val out = preferH264Sdp(sampleSdp)
        assertTrue(out.contains("m=video 9 UDP/TLS/RTP/SAVPF 100 102 96 97 98\r\n"))
    }
}
