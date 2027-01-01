package com.samourai.sentinel.data.hatafuri

import com.samourai.sentinel.ui.dojo.DojoBaySource
import java.net.URI

/**
 * #921: checks the Hatafuri address the user pastes or scans.
 *
 * Only the user's own Hatafuri is supported, reached over Tor, so only a
 * v3 onion address is accepted. The host is taken from the parsed URL,
 * never from a substring match, and the v3 label is checked with its
 * checksum (the same check the Dojo Bay directory address uses).
 *
 * Accepted input: a bare onion host, or an http URL with an optional
 * port and an optional trailing slash or /price.json path. https is
 * refused because onion services carry plain http inside Tor's own
 * encryption, user info, queries and fragments are refused, and any
 * other path is refused.
 */
object HatafuriOnion {

    sealed class Result {
        /** [baseUrl] is the normalized origin, for example http://<v3>.onion or http://<v3>.onion:8080. */
        data class Valid(val baseUrl: String) : Result()
        data class Invalid(val reason: Reason) : Result()
    }

    enum class Reason { EMPTY, MALFORMED, NOT_ONION, NOT_V3, NOT_HTTP, HAS_EXTRAS, BAD_PATH }

    private const val MAX_INPUT_CHARS = 512

    fun validate(input: String?): Result {
        var raw = input?.trim().orEmpty()
        if (raw.isEmpty()) return Result.Invalid(Reason.EMPTY)
        if (raw.length > MAX_INPUT_CHARS) return Result.Invalid(Reason.MALFORMED)
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return Result.Invalid(Reason.MALFORMED)
        if (!raw.contains("://")) raw = "http://$raw"
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return Result.Invalid(Reason.MALFORMED)
        }
        if (uri.isOpaque) return Result.Invalid(Reason.MALFORMED)
        val scheme = uri.scheme?.lowercase() ?: return Result.Invalid(Reason.MALFORMED)
        if (scheme != "http") return Result.Invalid(Reason.NOT_HTTP)
        if (uri.rawUserInfo != null) return Result.Invalid(Reason.HAS_EXTRAS)
        if (uri.rawQuery != null || uri.rawFragment != null) return Result.Invalid(Reason.HAS_EXTRAS)
        var host = uri.host?.lowercase() ?: return Result.Invalid(Reason.MALFORMED)
        if (host.endsWith(".")) host = host.dropLast(1)
        if (!host.endsWith(".onion")) return Result.Invalid(Reason.NOT_ONION)
        val label = host.removeSuffix(".onion")
        // No subdomain in front of the service label: one Hatafuri, one address.
        if (label.contains('.')) return Result.Invalid(Reason.NOT_V3)
        if (!DojoBaySource.isV3OnionLabel(label)) return Result.Invalid(Reason.NOT_V3)
        val port = uri.port
        if (port != -1 && port !in 1..65535) return Result.Invalid(Reason.MALFORMED)
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/" && path != "/price.json") {
            return Result.Invalid(Reason.BAD_PATH)
        }
        val portPart = if (port != -1 && port != 80) ":$port" else ""
        return Result.Valid("http://$host$portPart")
    }

    /** The settled price endpoint for a normalized base URL. */
    fun priceUrl(baseUrl: String): String = "$baseUrl/price.json?method=settled"
}
