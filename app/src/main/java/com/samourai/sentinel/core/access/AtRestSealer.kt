package com.samourai.sentinel.core.access

import timber.log.Timber
import kotlin.coroutines.cancellation.CancellationException

/**
 * Optional outer seal around the PIN-wrapped data key.
 * A sealer that does not transform bytes reports [seals] false.
 */
interface AtRestSealer {
    val seals: Boolean
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/** No outer seal by design. Used by tests that do not exercise the seal. */
object NoAtRestSealer : AtRestSealer {
    override val seals: Boolean = false
    override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
    override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
}

/**
 * #790: the device keystore could not seal in this process. Unlike
 * [NoAtRestSealer] this never passes bytes through: [seal] and [open]
 * refuse, so no caller can mistake it for a working seal. [reason] is the
 * failure class name only, never key material.
 */
class UnavailableAtRestSealer(val reason: String) : AtRestSealer {
    override val seals: Boolean = false
    override fun seal(plain: ByteArray): ByteArray = throw SealUnavailableException()
    override fun open(sealed: ByteArray): ByteArray = throw SealUnavailableException()
}

object AtRestSealers {
    /**
     * Android Keystore when this process can use it. Otherwise an
     * [UnavailableAtRestSealer], which callers see as `seals == false`:
     * [PinVault] then records the wrap as unsealed (a durable state the
     * app warns about and re-seals on a later unlock), and
     * [DojoTokenStore] keeps tokens in memory only.
     */
    fun deviceDefault(alias: String = AndroidKeystoreSealer.ALIAS): AtRestSealer =
        probe { AndroidKeystoreSealer(alias) }

    /**
     * Seal and open a token once with the sealer from [factory].
     *
     * Only exceptions are treated as "keystore unavailable". Vendor
     * keystores throw a range of checked and runtime exceptions here, and
     * a crash at this point would stop the lock screen from opening at
     * all, so the catch is not narrowed to a list. An [Error] (out of
     * memory, linkage, stack overflow) and a [CancellationException] are
     * never treated as a missing keystore: both propagate.
     */
    internal fun probe(factory: () -> AtRestSealer): AtRestSealer {
        return try {
            val sealer = factory()
            val token = byteArrayOf(7, 7, 7)
            val opened = sealer.open(sealer.seal(token))
            if (opened.contentEquals(token)) {
                sealer
            } else {
                Timber.w("Device keystore seal did not round-trip")
                UnavailableAtRestSealer("RoundTripMismatch")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("Device keystore unavailable: %s", e.javaClass.simpleName)
            UnavailableAtRestSealer(e.javaClass.simpleName)
        }
    }
}

class SealUnavailableException(cause: Throwable? = null) :
    Exception("Stored key seal is unavailable", cause)
