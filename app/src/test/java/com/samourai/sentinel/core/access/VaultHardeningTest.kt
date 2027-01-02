package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.Argon2Kdf
import com.samourai.wallet.crypto.AuthTagException
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.crypto.BackupCorruptException
import com.samourai.wallet.crypto.BackupDecryptException
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.cancellation.CancellationException

/**
 * #793: vault hardening tests covering:
 * - AEAD AAD binding and backward compatibility for payloads, PIN wraps, and backups
 * - Allow-listed KDF profiles (coordinated with #609) and pre-allocation bounds
 * - Narrowed catches on the unlock path
 * - Narrowed FileProvider roots in provider_paths.xml
 */
class VaultHardeningTest {

    private val access = AccessFactory.getInstance(null)
    private val random = SecureRandom()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        AccessFactory.setClockForTest { 0L }
        clearAccess()
        tempDir = Files.createTempDirectory("vault-hardening-test").toFile()
    }

    @After
    fun tearDown() {
        clearAccess()
        AccessFactory.setClockForTest(null)
        PinVault.beforePinDeriveForTest = null
        PinAttemptThrottle.setBootCountForTest(null)
        tempDir.deleteRecursively()
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    // --- 1. Payload AAD & v1/v2 compatibility ---

    @Test
    fun payloadV2BindsFileNameAndRejectsSlotSwapOrPrefixDowngrade() {
        val key = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val plain = """{"collections":[{"id":"synthetic-1"}]}"""
        val encrypted = PayloadCipher.encrypt(plain, key, "collections.payload")

        assertTrue(encrypted.startsWith(PayloadCipher.PREFIX))
        assertTrue(PayloadCipher.isModern(encrypted))
        assertTrue(PayloadCipher.isV2(encrypted))
        assertEquals(plain, PayloadCipher.decrypt(encrypted, key, "collections.payload"))

        // Swapping the ciphertext into a different payload slot must fail authentication.
        try {
            PayloadCipher.decrypt(encrypted, key, "dojo.payload")
            fail("swapped payload slot authenticated")
        } catch (_: AuthTagException) {
            // expected
        }

        // Prefix downgrade from v2 to v1 must also fail because the v2 tag includes AAD.
        val downgraded = PayloadCipher.PREFIX_V1 + encrypted.removePrefix(PayloadCipher.PREFIX)
        try {
            PayloadCipher.decrypt(downgraded, key, "collections.payload")
            fail("prefix-downgraded payload authenticated")
        } catch (_: AuthTagException) {
            // expected
        }
    }

    @Test
    fun payloadV1WithoutAadRemainsReadable() {
        val key = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val plain = """{"collections":[{"id":"synthetic-legacy"}]}"""
        val v1Blob = AesGcm.encrypt(key, plain.toByteArray(Charsets.UTF_8))
        val v1Payload = PayloadCipher.PREFIX_V1 + Base64.toBase64String(v1Blob)

        assertTrue(PayloadCipher.isModern(v1Payload))
        assertFalse(PayloadCipher.isV2(v1Payload))
        assertEquals(plain, PayloadCipher.decrypt(v1Payload, key, "collections.payload"))

        // Also readable through PayloadRecord with an unlocked key.
        access.dataKey = key.copyOf()
        access.setPinProtected(true)
        val record = PayloadRecord(tempDir.absolutePath, "collections.payload")
        record.file.writeText(v1Payload)
        assertEquals(plain, record.decrypt(record.file.readText()))
    }

    // --- 2. PIN wrap AAD, v1/v2 compatibility, and KDF allow-list ---

    @Test
    fun pinWrapV2BindsMetadataAndRejectsTampering() {
        val store = MemoryPinMaterialStore()
        val sealer = FakeWorkingSealer()
        val marker = MemorySealMarker()
        PinVault(store, access, sealer, marker).enable(SYNTHETIC_PIN)

        val json = JSONObject(store.pinKeyMaterial!!)
        assertEquals(PinVault.WRAP_VERSION_V2, json.getInt("v"))
        assertTrue(json.getBoolean("sealed"))

        // Flipping sealed=true to false (even with a fresh marker and raw inner wrap) must fail AAD.
        val sealedBytes = Base64.decode(json.getString("wrap"))
        val rawInner = sealer.open(sealedBytes)
        val flippedStore = MemoryPinMaterialStore().apply {
            pinEnabled = true
            pinKeyMaterial = JSONObject(json.toString())
                .put("sealed", false)
                .put("wrap", Base64.toBase64String(rawInner))
                .toString()
        }
        clearAccess()
        assertEquals(
            UnlockResult.WrongPin,
            PinVault(flippedStore, access, NoAtRestSealer, MemorySealMarker()).unlock(SYNTHETIC_PIN),
        )

        // Downgrading v=2 to v=1 must fail AAD.
        val downgradedStore = MemoryPinMaterialStore().apply {
            pinEnabled = true
            pinKeyMaterial = JSONObject(json.toString()).put("v", 1).toString()
        }
        clearAccess()
        assertEquals(
            UnlockResult.WrongPin,
            PinVault(downgradedStore, access, sealer, MemorySealMarker()).unlock(SYNTHETIC_PIN),
        )
    }

    @Test
    fun pinWrapV1WithoutAadRemainsReadable() {
        val dek = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val kek = Argon2Kdf.derive(
            SYNTHETIC_PIN.toCharArray(),
            salt,
            Argon2Kdf.PIN_MEMORY_KIB,
            Argon2Kdf.PIN_ITERATIONS,
            Argon2Kdf.PIN_PARALLELISM,
            AesGcm.KEY_LEN,
        )
        val inner = AesGcm.encrypt(kek, dek)
        kek.fill(0)
        val v1Wrap = JSONObject()
            .put("v", 1)
            .put("kdf", "argon2id")
            .put("salt", Base64.toBase64String(salt))
            .put("memoryKiB", Argon2Kdf.PIN_MEMORY_KIB)
            .put("iterations", Argon2Kdf.PIN_ITERATIONS)
            .put("parallelism", Argon2Kdf.PIN_PARALLELISM)
            .put("sealed", false)
            .put("wrap", Base64.toBase64String(inner))
            .toString()

        val store = MemoryPinMaterialStore().apply {
            pinEnabled = true
            pinKeyMaterial = v1Wrap
        }
        assertEquals(
            UnlockResult.Success,
            PinVault(store, access, NoAtRestSealer, MemorySealMarker()).unlock(SYNTHETIC_PIN),
        )
        assertTrue(access.dataKey!!.contentEquals(dek))
    }

    @Test
    fun pinWrapRejectsNonAllowListedKdfProfileBeforeAllocation() {
        val badProfiles = listOf(
            Triple(256 * 1024, 8, 1), // old upper bound: DoS risk
            Triple(8 * 1024, 1, 1),   // old lower bound: not shipped
            Triple(32 * 1024, 2, 1),  // arbitrary intermediate value
            Triple(Argon2Kdf.PIN_MEMORY_KIB, Argon2Kdf.PIN_ITERATIONS, 2),
        )
        for ((mem, iter, par) in badProfiles) {
            val store = MemoryPinMaterialStore().apply {
                pinEnabled = true
                pinKeyMaterial = JSONObject()
                    .put("v", 2)
                    .put("kdf", "argon2id")
                    .put("salt", Base64.toBase64String(ByteArray(16) { 1 }))
                    .put("memoryKiB", mem)
                    .put("iterations", iter)
                    .put("parallelism", par)
                    .put("sealed", false)
                    .put("wrap", Base64.toBase64String(ByteArray(60) { 2 }))
                    .toString()
            }
            val result = PinVault(store, access, NoAtRestSealer, MemorySealMarker()).verify(SYNTHETIC_PIN)
            assertTrue(
                "profile ($mem, $iter, $par) must be refused as Unavailable, got $result",
                result is UnlockResult.Unavailable,
            )
        }
    }

    @Test
    fun pinWrapAcceptsFutureP4ProfileForIssue609() {
        val dek = ByteArray(AesGcm.KEY_LEN).also { random.nextBytes(it) }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val kek = Argon2Kdf.derive(
            SYNTHETIC_PIN.toCharArray(),
            salt,
            Argon2Kdf.PIN_MEMORY_KIB,
            Argon2Kdf.PIN_ITERATIONS,
            4,
            AesGcm.KEY_LEN,
        )
        val aad = PinVault.pinWrapAad(
            version = PinVault.WRAP_VERSION_V2,
            kdf = "argon2id",
            memoryKiB = Argon2Kdf.PIN_MEMORY_KIB,
            iterations = Argon2Kdf.PIN_ITERATIONS,
            parallelism = 4,
            sealed = false,
        )
        val inner = AesGcm.encrypt(kek, dek, aad)
        kek.fill(0)
        val store = MemoryPinMaterialStore().apply {
            pinEnabled = true
            pinKeyMaterial = JSONObject()
                .put("v", PinVault.WRAP_VERSION_V2)
                .put("kdf", "argon2id")
                .put("salt", Base64.toBase64String(salt))
                .put("memoryKiB", Argon2Kdf.PIN_MEMORY_KIB)
                .put("iterations", Argon2Kdf.PIN_ITERATIONS)
                .put("parallelism", 4)
                .put("sealed", false)
                .put("wrap", Base64.toBase64String(inner))
                .toString()
        }
        assertEquals(
            UnlockResult.Success,
            PinVault(store, access, NoAtRestSealer, MemorySealMarker()).unlock(SYNTHETIC_PIN),
        )
        assertTrue(access.dataKey!!.contentEquals(dek))
    }

    // --- 3. Backup envelope AAD, format 3/4 compatibility, and KDF allow-list ---

    @Test
    fun backupFormat4BindsFormatVersionNetworkAndKdf() {
        val plain = """{"collections":[]}"""
        val env = BackupCodec.encrypt(plain, SYNTHETIC_PASSWORD, appVersionCode = 60200000, declaredNetwork = "mainnet")
        val json = JSONObject(env)
        assertEquals(BackupCodec.FORMAT_AES_GCM, json.getInt("format"))
        assertEquals(plain, BackupCodec.decryptEnvelope(env, SYNTHETIC_PASSWORD))

        // Tampering with declared network must fail authentication.
        val swappedNet = JSONObject(env).put("network", "testnet").toString()
        try {
            BackupCodec.decryptEnvelope(swappedNet, SYNTHETIC_PASSWORD)
            fail("tampered backup network authenticated")
        } catch (_: BackupDecryptException) {
            // expected
        }

        // Stripping declared network must fail authentication.
        val strippedNet = JSONObject(env).apply { remove("network") }.toString()
        try {
            BackupCodec.decryptEnvelope(strippedNet, SYNTHETIC_PASSWORD)
            fail("stripped backup network authenticated")
        } catch (_: BackupDecryptException) {
            // expected
        }

        // Tampering with app version must fail authentication.
        val tamperedVersion = JSONObject(env).put("version", 60100000).toString()
        try {
            BackupCodec.decryptEnvelope(tamperedVersion, SYNTHETIC_PASSWORD)
            fail("tampered backup version authenticated")
        } catch (_: BackupDecryptException) {
            // expected
        }

        // Downgrading format 4 to format 3 must fail authentication because format 4 tag covers AAD.
        val downgradedFormat = JSONObject(env).put("format", BackupCodec.FORMAT_AES_GCM_V3).toString()
        try {
            BackupCodec.decryptEnvelope(downgradedFormat, SYNTHETIC_PASSWORD)
            fail("downgraded backup format authenticated")
        } catch (_: BackupDecryptException) {
            // expected
        }
    }

    @Test
    fun backupFormat3WithoutAadRemainsReadable() {
        val plain = """{"collections":[{"id":"synthetic-v3"}]}"""
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val key = Argon2Kdf.derive(
            SYNTHETIC_PASSWORD.toCharArray(),
            salt,
            Argon2Kdf.BACKUP_MEMORY_KIB,
            Argon2Kdf.BACKUP_ITERATIONS,
            Argon2Kdf.BACKUP_PARALLELISM,
            AesGcm.KEY_LEN,
        )
        val blob = AesGcm.encrypt(key, plain.toByteArray(Charsets.UTF_8))
        key.fill(0)
        val v3Env = JSONObject()
            .put("format", BackupCodec.FORMAT_AES_GCM_V3)
            .put("version", 60100000)
            .put("time", 1_700_000_000_000L)
            .put("network", "mainnet")
            .put("kdf", "argon2id")
            .put("salt", Base64.toBase64String(salt))
            .put("memoryKiB", Argon2Kdf.BACKUP_MEMORY_KIB)
            .put("iterations", Argon2Kdf.BACKUP_ITERATIONS)
            .put("parallelism", Argon2Kdf.BACKUP_PARALLELISM)
            .put("payload", Base64.toBase64String(blob))
            .toString()

        BackupCodec.validateEnvelope(JSONObject(v3Env))
        assertEquals(plain, BackupCodec.decryptEnvelope(v3Env, SYNTHETIC_PASSWORD))
    }

    @Test
    fun backupRejectsNonAllowListedKdfProfilesAndAcceptsIssue609Profiles() {
        val dummySalt = Base64.toBase64String(ByteArray(16) { 3 })
        val dummyBlob = Base64.toBase64String(ByteArray(40) { 4 })

        val rejected = listOf(
            Triple(8 * 1024, 1, 1),
            Triple(32 * 1024, 2, 1),
            Triple(128 * 1024, 3, 1),
            Triple(Argon2Kdf.BACKUP_MEMORY_KIB, 2, 1),
            Triple(Argon2Kdf.BACKUP_MEMORY_KIB, 3, 2),
        )
        for ((mem, iter, par) in rejected) {
            val env = JSONObject()
                .put("format", BackupCodec.FORMAT_AES_GCM)
                .put("version", 60200000)
                .put("kdf", "argon2id")
                .put("salt", dummySalt)
                .put("memoryKiB", mem)
                .put("iterations", iter)
                .put("parallelism", par)
                .put("payload", dummyBlob)
            try {
                BackupCodec.validateEnvelope(env)
                fail("non-allow-listed backup profile ($mem, $iter, $par) accepted")
            } catch (_: BackupCorruptException) {
                // expected before any Argon2 allocation
            }
        }

        // #609: RFC 9106 second option (64 MiB, t=3, p=4) and low-RAM (19 MiB, t=2, p=1) open cleanly.
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val plain = """{"collections":[]}"""
        val lowRamKey = Argon2Kdf.derive(
            SYNTHETIC_PASSWORD.toCharArray(),
            salt,
            Argon2Kdf.PIN_MEMORY_KIB,
            Argon2Kdf.PIN_ITERATIONS,
            Argon2Kdf.PIN_PARALLELISM,
            AesGcm.KEY_LEN,
        )
        val aad = BackupCodec.backupAad(
            format = BackupCodec.FORMAT_AES_GCM,
            version = 60200000,
            declaredNetwork = null,
            kdf = "argon2id",
            memoryKiB = Argon2Kdf.PIN_MEMORY_KIB,
            iterations = Argon2Kdf.PIN_ITERATIONS,
            parallelism = Argon2Kdf.PIN_PARALLELISM,
        )
        val blob = AesGcm.encrypt(lowRamKey, plain.toByteArray(Charsets.UTF_8), aad)
        lowRamKey.fill(0)
        val lowRamEnv = JSONObject()
            .put("format", BackupCodec.FORMAT_AES_GCM)
            .put("version", 60200000)
            .put("kdf", "argon2id")
            .put("salt", Base64.toBase64String(salt))
            .put("memoryKiB", Argon2Kdf.PIN_MEMORY_KIB)
            .put("iterations", Argon2Kdf.PIN_ITERATIONS)
            .put("parallelism", Argon2Kdf.PIN_PARALLELISM)
            .put("payload", Base64.toBase64String(blob))
            .toString()
        assertEquals(plain, BackupCodec.decryptEnvelope(lowRamEnv, SYNTHETIC_PASSWORD))

        val rfc9106Env = JSONObject()
            .put("format", BackupCodec.FORMAT_AES_GCM)
            .put("version", 60200000)
            .put("kdf", "argon2id")
            .put("salt", dummySalt)
            .put("memoryKiB", Argon2Kdf.BACKUP_MEMORY_KIB)
            .put("iterations", Argon2Kdf.BACKUP_ITERATIONS)
            .put("parallelism", 4)
            .put("payload", dummyBlob)
        BackupCodec.validateEnvelope(rfc9106Env)
    }

    @Test
    fun argon2DeriveChecksBoundsBeforeAllocation() {
        val salt = ByteArray(16) { 1 }
        try {
            Argon2Kdf.derive("synthetic".toCharArray(), salt, 512 * 1024, 2, 1, 32)
            fail("oversized memoryKiB accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            Argon2Kdf.derive("synthetic".toCharArray(), ByteArray(8), 19 * 1024, 2, 1, 32)
            fail("short salt accepted")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    // --- 4. Narrowed catches on unlock path ---

    @Test
    fun throttleDoesNotSwallowErrorsOrCancellation() {
        PinAttemptThrottle.setBootCountForTest { throw StackOverflowError() }
        try {
            PinAttemptThrottle.deviceBootCount()
            fail("VirtualMachineError swallowed")
        } catch (_: StackOverflowError) {
            // expected
        }

        PinAttemptThrottle.setBootCountForTest { throw CancellationException("cancelled") }
        try {
            PinAttemptThrottle.deviceBootCount()
            fail("CancellationException swallowed")
        } catch (_: CancellationException) {
            // expected
        }
    }

    // --- 5. FileProvider roots narrowed ---

    @Test
    fun fileProviderPathsAreNarrowedToSharedCacheSubdirectories() {
        val xmlFile = findProviderPathsXml()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val root = doc.documentElement
        assertEquals("paths", root.tagName)

        val cachePaths = mutableListOf<String>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
            val tag = node.nodeName
            val pathAttr = node.attributes.getNamedItem("path")?.nodeValue ?: ""
            assertFalse("external-path must not be exported", tag == "external-path")
            assertEquals("only cache-path entries are expected", "cache-path", tag)
            assertFalse("root cache-path '.' must not be exported", pathAttr == "." || pathAttr.isEmpty())
            cachePaths.add(pathAttr)
        }

        assertEquals(
            setOf("receive-offers/", "psbt-share/", "qr-share/", "logs/"),
            cachePaths.toSet(),
        )
    }

    private fun findProviderPathsXml(): File {
        val candidates = listOf(
            File("src/main/res/xml/provider_paths.xml"),
            File("app/src/main/res/xml/provider_paths.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate provider_paths.xml from ${File(".").absolutePath}")
    }

    private class FakeWorkingSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray = AesGcm.decrypt(key, sealed)
    }

    companion object {
        private const val SYNTHETIC_PIN = "135792"
        private const val SYNTHETIC_PASSWORD = "synthetic-test-password-793"
    }
}
