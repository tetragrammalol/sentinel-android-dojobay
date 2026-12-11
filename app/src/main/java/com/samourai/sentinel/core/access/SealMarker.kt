package com.samourai.sentinel.core.access

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.KeyGenerator

/**
 * #790: device-bound record that the PIN wrap has been sealed by the
 * keystore at least once.
 *
 * The `"sealed"` field in the stored wrap is plain data next to the wrap,
 * so a copy of an earlier unsealed wrap written back with
 * `"sealed": false` would otherwise open. While the marker is set,
 * [PinVault] refuses an unsealed wrap instead. The marker lives in the
 * keystore, not in app data, so rewriting app files cannot clear it.
 *
 * A marker that cannot be read counts as not set: a broken keystore must
 * not lock out a user whose wrap is legitimately unsealed.
 */
interface SealMarker {
    fun isSet(): Boolean
    fun set()
    fun clear()
}

/** Keystore alias whose existence is the marker. It never seals anything. */
@RequiresApi(Build.VERSION_CODES.M)
class KeystoreSealMarker(private val alias: String = ALIAS) : SealMarker {

    override fun isSet(): Boolean = AtRestSealers.keystoreCall("Seal marker read", false) {
        keyStore().containsAlias(alias)
    }

    override fun set() = AtRestSealers.keystoreCall("Seal marker write", Unit) {
        if (!keyStore().containsAlias(alias)) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(128)
                    .build()
            )
            generator.generateKey()
        }
    }

    override fun clear() = AtRestSealers.keystoreCall("Seal marker delete", Unit) {
        val keyStore = keyStore()
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sentinel_pin_sealed_marker"
    }
}

/** In-memory marker for tests and callers without a keystore. */
class MemorySealMarker : SealMarker {
    @Volatile
    var value = false
    override fun isSet(): Boolean = value
    override fun set() {
        value = true
    }
    override fun clear() {
        value = false
    }
}
