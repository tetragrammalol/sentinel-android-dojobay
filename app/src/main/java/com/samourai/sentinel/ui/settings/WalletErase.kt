package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.KeystoreSealMarker
import com.samourai.sentinel.core.access.SealMarker
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.ui.dojo.CommunityDojoCache
import com.samourai.sentinel.ui.dojo.PayNymCache
import com.samourai.sentinel.ui.utils.PrefsUtil
import timber.log.Timber
import java.io.File

/**
 * #298: deletes every on-disk copy of every payload under app_wallet:
 * primary, rotated .bak and any staged .tmp, for all four stores
 * (collections, dojo, utxo.meta, fee).
 *
 * Every payload write rotates the previous file to <name>.bak, so
 * before this, a wipe left collections.payload.bak holding the real
 * xpubs encrypted under the old PIN, plus fee.payload.bak and
 * utxo.meta.payload.bak - recoverable by anyone who later learns the
 * old PIN or pulls the files out of a device backup. The Dojo leg is
 * already owned by clearDojo()'s #208 deleteAll; the sweep includes
 * the dojo payload again because absent files count as gone.
 *
 * Failures are logged, not propagated: the data is already gone
 * logically at this point, and a failed delete must not turn a
 * completed wipe into a reported error.
 */
internal fun erasePayloadFiles(filesDir: File) {
    appWalletPayloads(filesDir).forEach { record ->
        try {
            if (!record.deleteAll()) {
                Timber.w("Erase: copies of ${record.name} remain on disk")
            }
        } catch (e: Exception) {
            Timber.e(e, "Erase: could not delete payload ${record.name}")
        }
    }
}

/**
 * The wipe behind Settings > Erase, and behind the lock screen's erase
 * action when the saved PIN data cannot be used (#790). Blocking: call it
 * off the main thread. The steps and their order are the ones Erase has
 * always run; the store-backed ones are passed in so a caller that holds
 * those stores supplies them.
 *
 * @param eraseStoredRows removes the Room rows.
 * @param clearDojo disconnects the Dojo and deletes its stored payload.
 * @param resetCollections resets the in-memory collections and UTXO notes.
 */
internal fun eraseWalletData(
    payloadFilesDir: File,
    noBackupDir: File,
    prefsUtil: PrefsUtil,
    eraseStoredRows: () -> Unit,
    clearDojo: () -> Unit,
    resetCollections: () -> Unit,
    marker: SealMarker = KeystoreSealMarker(),
    access: AccessFactory = AccessFactory.getInstance(null),
) {
    // The saved Community Dojos list goes
    // first, so a later step that throws
    // cannot leave it behind;
    // prefs.clearAll() below resets the Dojo
    // Bay address and its code.
    try {
        CommunityDojoCache.forDirectory(noBackupDir).clear()
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not delete the saved Community Dojos list")
    }
    // The PayNym avatars and names looked up
    // for pre-pair dialogs go with it.
    try {
        PayNymCache.forDirectory(noBackupDir).clear()
    } catch (e: Exception) {
        Timber.e(e, "Erase: could not delete the PayNym cache")
    }
    eraseStoredRows()
    clearDojo()
    // #790: the encrypted payloads go before the
    // PIN data, so a process death in between
    // cannot leave encrypted files with no PIN
    // (which keeps the app locked). The second
    // pass below catches later empty writes.
    erasePayloadFiles(payloadFilesDir)
    prefsUtil.clearAll()
    marker.clear()
    // Clear the PIN state BEFORE reset() so the
    // resulting empty payload is written in the
    // same (plaintext) form it will be read back in.
    access.clearDataKey()
    access.pin = null
    access.setPinProtected(false)
    resetCollections()
    // #298: erase the payload files too - reset()
    // and clearAll() above persist asynchronously
    // and their empty writes may land after this,
    // which is fine: rotation needs an existing
    // primary, and by now there is none. What
    // reappears is the cleared state with nothing
    // behind it.
    erasePayloadFiles(payloadFilesDir)
}
