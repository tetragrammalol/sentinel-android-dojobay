package com.samourai.sentinel.ui.webview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import java.security.MessageDigest

/**
 * #904: the external analysis site's own Android app, as a place to
 * open one transaction.
 *
 * Any app can claim the link's scheme, and any app can use this
 * package name while the real one is not installed. So the link names
 * the package, and it is sent only when the installed app is signed
 * with the published key. The manifest's `<queries>` entry is what
 * lets Android 11+ show Sentinel this one package.
 *
 * The link is all that is sent: a bare txid, no extras. Nothing about
 * the wallet, its labels, or the Dojo goes with it.
 */
class AnalysisApp(
    private val context: Context,
    private val certificates: Set<String> = PUBLISHED_CERTIFICATES,
) {

    enum class Status {
        /** Installed, takes the link, and signed with the published key. */
        READY,

        /** Not installed, disabled, or does not take the link. */
        UNAVAILABLE,

        /** Takes the link, but is not signed with the published key. */
        UNTRUSTED,
    }

    /** Whether [txid] can go to the app right now. Sends nothing. */
    fun status(txid: String): Status {
        val link = link(txid) ?: return Status.UNAVAILABLE
        return try {
            when {
                // Null for a missing or disabled app, and for one too
                // old to know the link. Reliable here, unlike for a
                // document picker, because `<queries>` names the app.
                link.resolveActivity(context.packageManager) == null -> Status.UNAVAILABLE
                signedWithPublishedKey() -> Status.READY
                else -> Status.UNTRUSTED
            }
        } catch (e: PackageManager.NameNotFoundException) {
            // Uninstalled between the two calls.
            Status.UNAVAILABLE
        }
    }

    /**
     * Opens [txid] in the app. [Status.READY] means it was started;
     * anything else means nothing was sent. The app is checked again
     * here: it can be replaced while a dialog is on screen.
     */
    fun open(txid: String): Status {
        val status = status(txid)
        if (status != Status.READY) return status
        val link = link(txid) ?: return Status.UNAVAILABLE
        if (context !is Activity) link.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Neither failure is logged: the message can carry the link.
        return try {
            context.startActivity(link)
            Status.READY
        } catch (e: ActivityNotFoundException) {
            Status.UNAVAILABLE
        } catch (e: SecurityException) {
            Status.UNAVAILABLE
        }
    }

    /**
     * From API 28 the history is the current signer and every key it
     * was rotated from, each approved by the key before it, so an app
     * that moves to a new key that way still passes. Older versions
     * know no rotation, and a rotated app is still signed with its
     * first key there. Several signers at once is not how the app is
     * published, so that is refused.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("PackageManagerGetSignatures")
    private fun signedWithPublishedKey(): Boolean {
        val packages = context.packageManager
        val signers: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packages.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo
                ?.takeUnless { it.hasMultipleSigners() }
                ?.signingCertificateHistory
        } else {
            packages.getPackageInfo(PACKAGE, PackageManager.GET_SIGNATURES)
                .signatures
                ?.takeIf { it.size == 1 }
        }
        return signers.orEmpty().any { fingerprint(it.toByteArray()) in certificates }
    }

    companion object {
        /** Also named in the manifest's `<queries>`. */
        const val PACKAGE = "exposed.ami.app"

        private const val TX_LINK = "am-i-exposed://tx/"

        /**
         * SHA-256 of the app's signing certificate, in the form its
         * SIGNING.md publishes it (Copexit/am-i-exposed). A release
         * signed with an unrelated new key is refused until that key's
         * fingerprint is added here.
         */
        internal val PUBLISHED_CERTIFICATES = setOf(
            "5E:B0:6F:BC:E6:F0:9B:4F:B3:98:B7:68:08:DD:80:DF:" +
                "31:67:37:A0:CF:1D:7D:93:73:AF:EB:BD:33:AD:E3:6F",
        )

        /**
         * The app's link for one transaction. Null unless [txid] is a
         * bare 64-character hex id, so the suffix of a stored hash
         * cannot leave Sentinel.
         */
        internal fun link(txid: String): Intent? {
            if (!ExplorerBinding.isHexTxid(txid)) return null
            return Intent(Intent.ACTION_VIEW, Uri.parse(TX_LINK + txid.lowercase()))
                .setPackage(PACKAGE)
        }

        internal fun fingerprint(certificate: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(certificate)
                .joinToString(":") { "%02X".format(it) }
    }
}
