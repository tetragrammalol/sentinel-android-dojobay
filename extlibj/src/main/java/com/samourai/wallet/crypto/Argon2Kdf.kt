package com.samourai.wallet.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * An exact Argon2id parameter profile.
 */
data class Argon2Profile(
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
)

/**
 * Argon2id parameters and allow-listed reader profiles.
 *
 * PIN unlock runs on a cold start, so it uses the interactive profile.
 * Backup encrypt and decrypt run when the user asks, so they use a heavier
 * profile. Callers store the profile next to the salt so a later change
 * still opens older material.
 *
 * #793 / #609: readers accept only the allow-listed profiles below rather
 * than an open range, so a crafted preference or backup envelope cannot
 * allocate an oversized Argon2 buffer. Any future writer parameter bump
 * must add its profile here in a release before writers emit it.
 */
object Argon2Kdf {

    const val PIN_MEMORY_KIB = 19 * 1024
    const val PIN_ITERATIONS = 2
    const val PIN_PARALLELISM = 1

    const val BACKUP_MEMORY_KIB = 64 * 1024
    const val BACKUP_ITERATIONS = 3
    const val BACKUP_PARALLELISM = 1

    const val MIN_SALT_LEN = 16
    const val MAX_SALT_LEN = 64
    private const val MIN_MEMORY_KIB = 8 * 1024
    private const val MAX_MEMORY_KIB = 64 * 1024
    private const val MAX_ITERATIONS = 8
    private const val MAX_PARALLELISM = 4
    private const val MAX_OUTPUT_LEN = 64

    /** Shipped PIN wrap profile (6.0 / 6.1 / 6.2). */
    val PIN_PROFILE_V1 = Argon2Profile(PIN_MEMORY_KIB, PIN_ITERATIONS, PIN_PARALLELISM)

    /** #609: future PIN wrap profile with p=4 at the same 19 MiB memory ceiling. */
    val PIN_PROFILE_P4 = Argon2Profile(PIN_MEMORY_KIB, PIN_ITERATIONS, 4)

    /** Shipped backup profile (6.0 / 6.1 / 6.2). */
    val BACKUP_PROFILE_V1 = Argon2Profile(BACKUP_MEMORY_KIB, BACKUP_ITERATIONS, BACKUP_PARALLELISM)

    /** #609: RFC 9106 second recommended option (64 MiB, t=3, p=4). */
    val BACKUP_PROFILE_RFC9106 = Argon2Profile(BACKUP_MEMORY_KIB, BACKUP_ITERATIONS, 4)

    /** #609: OWASP floor / optional low-RAM backup profile (19 MiB, t=2, p=1). */
    val BACKUP_PROFILE_LOW_RAM = Argon2Profile(PIN_MEMORY_KIB, PIN_ITERATIONS, PIN_PARALLELISM)

    val ALLOWED_PIN_PROFILES: Set<Argon2Profile> = setOf(
        PIN_PROFILE_V1,
        PIN_PROFILE_P4,
    )

    val ALLOWED_BACKUP_PROFILES: Set<Argon2Profile> = setOf(
        BACKUP_PROFILE_V1,
        BACKUP_PROFILE_RFC9106,
        BACKUP_PROFILE_LOW_RAM,
    )

    fun isAllowedPinProfile(memoryKiB: Int, iterations: Int, parallelism: Int): Boolean =
        Argon2Profile(memoryKiB, iterations, parallelism) in ALLOWED_PIN_PROFILES

    fun isAllowedBackupProfile(memoryKiB: Int, iterations: Int, parallelism: Int): Boolean =
        Argon2Profile(memoryKiB, iterations, parallelism) in ALLOWED_BACKUP_PROFILES

    fun derive(
        password: CharArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        outputLen: Int
    ): ByteArray {
        // #793: check parameter bounds before any Argon2 memory allocation.
        require(memoryKiB in MIN_MEMORY_KIB..MAX_MEMORY_KIB) {
            "Argon2 memory out of bounds"
        }
        require(iterations in 1..MAX_ITERATIONS) {
            "Argon2 iterations out of bounds"
        }
        require(parallelism in 1..MAX_PARALLELISM) {
            "Argon2 parallelism out of bounds"
        }
        require(memoryKiB >= 8 * parallelism) {
            "Argon2 memory too small for parallelism"
        }
        require(salt.size in MIN_SALT_LEN..MAX_SALT_LEN) {
            "Argon2 salt length out of bounds"
        }
        require(outputLen in 1..MAX_OUTPUT_LEN) {
            "Argon2 output length out of bounds"
        }
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(memoryKiB)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        val out = ByteArray(outputLen)
        generator.generateBytes(password, out)
        return out
    }
}
