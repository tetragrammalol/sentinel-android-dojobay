package com.samourai.sentinel.ui.dojo

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.TypeAdapter
import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.google.gson.internal.bind.TypeAdapters
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.data.txfacts.TxFactsResolver
import com.samourai.sentinel.helpers.toJSON

/**
 * Response shape of the Dojo Bay community directory
 * (<directory>/data/dojos.json; PublicNode in Dojo Bay's types.d.ts).
 */
data class CommunityDojoDirectory(
    @SerializedName("generated_at")
    val generatedAt: String? = null,
    @SerializedName("nodes")
    val nodes: List<CommunityDojoNode>? = null
)

data class CommunityDojoNode(
    @SerializedName("id")
    val id: String? = null,
    @SerializedName("network")
    val network: String? = null,
    @SerializedName("name")
    val name: String? = null,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("jurisdiction")
    val jurisdiction: String? = null,
    @SerializedName("country")
    val country: String? = null,
    @SerializedName("version")
    val version: String? = null,
    @SerializedName("checked_at")
    val checkedAt: String? = null,
    @SerializedName("payload")
    val payload: CommunityDojoPayload? = null,
    // Dojo Bay's display name and code for the owner. Not signed; the app
    // shows the code the signature proves instead (DojoBaySignatures).
    @SerializedName("paynym")
    val paynym: String? = null,
    @SerializedName("paymentCode")
    val paymentCode: String? = null,
    // The owner's BIP47-signed pairing block (PublicNode.signed in Dojo
    // Bay's types.d.ts).
    @SerializedName("signed")
    val signed: String? = null,
) {
    val isOnline: Boolean
        get() = status.equals("active", ignoreCase = true)

    /**
     * The pairing payload as the exact `{"pairing":{...}}` JSON string that
     * [DojoUtility.validate] and the rest of the existing pairing flow expect,
     * built from the same [Pairing] model used for manual/QR pairing.
     */
    fun pairingPayloadJson(): String? {
        val pairing = payload?.pairing ?: return null
        return DojoPairing(pairing = pairing, explorer = payload.explorer).toJSON()
    }

    /**
     * Renders [country] (an ISO 3166-1 alpha-2 code, e.g. "SG") as its Unicode
     * flag emoji by combining the two Regional Indicator Symbol letters - null
     * for anything that isn't a plain two-letter code, rather than showing a
     * placeholder glyph for bad directory data.
     */
    val flagEmoji: String?
        get() {
            val code = country?.trim()?.uppercase() ?: return null
            if (code.length != 2 || code.any { it !in 'A'..'Z' }) return null
            val regionalIndicatorBase = 0x1F1E6 // Regional Indicator Symbol Letter A
            return code.map { letter ->
                String(Character.toChars(regionalIndicatorBase + (letter - 'A')))
            }.joinToString("")
        }
}

/**
 * One community-list line: version, jurisdiction, then online or
 * offline. The version is shown only when it passes the strict
 * [DojoReportedVersion] shape check, so a directory cannot put bidi
 * or control characters on the row (#733). The Dojo's block explorer
 * is no longer part of this line; it has its own labelled line
 * ([communityDojoExplorerLine]).
 */
fun communityDojoSubtitle(node: CommunityDojoNode): String {
    return listOfNotNull(
        DojoReportedVersion.parse(node.version)?.let { "v$it" },
        node.jurisdiction?.takeIf { it.isNotBlank() },
        if (node.isOnline) "online" else "offline",
    ).joinToString(" • ")
}

/**
 * #733: the labelled explorer line under the subtitle, for example
 * "Explorer: rnyttli…xxxx.onion". When the explorer's parsed host is
 * exactly [TxFactsResolver.MEMPOOL_ONION_HOST], the line also names
 * that service. Only a valid v3 onion label is shown. The match is on the
 * host alone; the explorer type a listing declares is not used. The
 * shortened form comes from the 56-character onion name only, so a
 * subdomain cannot change it. Null when the listing has no explorer or
 * a clearnet one, as before.
 */
fun communityDojoExplorerLine(node: CommunityDojoNode): String? {
    val url = node.payload?.explorer?.url?.takeIf { it.isNotBlank() } ?: return null
    if (!TxFactsResolver.isOnionHost(url)) return null
    // Drop one trailing dot only, so a second trailing dot still fails.
    val host = TxFactsResolver.normalizedHost(url)?.lowercase()?.removeSuffix(".") ?: return null
    // Only a real v3 onion service: 56 base32 characters whose version
    // byte and checksum are valid. A v2, mistyped or lookalike label
    // gets no explorer line.
    if (!host.endsWith(".onion")) return null
    val label = host.removeSuffix(".onion").substringAfterLast('.')
    if (!DojoBaySource.isV3OnionLabel(label)) return null
    val short = shortenOnionName(host) ?: return null
    return if (host == TxFactsResolver.MEMPOOL_ONION_HOST) {
        "Explorer: " + TxFactsResolver.MEMPOOL_DISPLAY_NAME + " (" + short + ")"
    } else {
        "Explorer: $short"
    }
}

/**
 * Shortens the onion name of a parsed onion [host]: the last label
 * before ".onion", never a subdomain in front of it.
 */
internal fun shortenOnionName(host: String): String? {
    val name = host.trimEnd('.').lowercase()
    if (!name.endsWith(".onion")) return null
    val label = name.removeSuffix(".onion").substringAfterLast('.')
    if (label.isEmpty()) return null
    val head = 7
    val tail = 4
    if (label.length <= head + tail) return "$label.onion"
    return label.take(head) + "…" + label.takeLast(tail) + ".onion"
}

@JsonAdapter(CommunityDojoPayloadAdapter::class)
data class CommunityDojoPayload(
    @SerializedName("pairing")
    val pairing: Pairing? = null,
    // #119 Route A: most directory nodes also declare a sibling
    // explorer; carried into the reconstructed pairing JSON so the
    // pairing flow's capture sites see it.
    @SerializedName("explorer")
    val explorer: Explorer? = null
) {
    /**
     * The payload exactly as the directory served it (and as the saved list
     * stores it), so a listing is compared with its signed text as JSON,
     * the way Dojo Bay's sameSignedPayload does, with every field, type and
     * null kept. Null for a payload built in code; [rawOrModel] then falls
     * back to the model. Not part of equals or copy.
     */
    @Transient
    var raw: JsonElement? = null

    fun rawOrModel(): JsonElement = raw ?: JsonObject().also { o ->
        pairing?.let { o.add("pairing", Gson().toJsonTree(it)) }
        explorer?.let { o.add("explorer", Gson().toJsonTree(it)) }
    }
}

/** Reads the model and keeps the raw JSON beside it; writes the raw JSON back unchanged. */
class CommunityDojoPayloadAdapter : TypeAdapter<CommunityDojoPayload>() {
    private val plain = Gson()

    override fun write(out: JsonWriter, value: CommunityDojoPayload?) {
        if (value == null) {
            out.nullValue()
            return
        }
        TypeAdapters.JSON_ELEMENT.write(out, value.rawOrModel())
    }

    override fun read(input: JsonReader): CommunityDojoPayload? {
        val element = TypeAdapters.JSON_ELEMENT.read(input)
        if (element == null || element is JsonNull) return null
        val obj = element as? JsonObject
        val model = CommunityDojoPayload(
            pairing = obj?.get("pairing")?.takeIf { it.isJsonObject }
                ?.let { runCatching { plain.fromJson(it, Pairing::class.java) }.getOrNull() },
            explorer = obj?.get("explorer")?.takeIf { it.isJsonObject }
                ?.let { runCatching { plain.fromJson(it, Explorer::class.java) }.getOrNull() },
        )
        model.raw = element
        return model
    }
}
