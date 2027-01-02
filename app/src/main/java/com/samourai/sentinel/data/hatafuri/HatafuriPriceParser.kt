package com.samourai.sentinel.data.hatafuri

import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONObject
import timber.log.Timber
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * #921: reads Hatafuri's /price.json response (schema 1).
 *
 * Written from the published response fields only. A reading is usable
 * only when every checked field is present and within bounds and
 * Hatafuri itself reports health "ok" and stale false, and the data is
 * not older than [STALE_AFTER_MS] by our own clock. Anything else keeps
 * the last good price and marks it out of date.
 */
object HatafuriPriceParser {

    const val SUPPORTED_SCHEMA = 1

    /** Hatafuri treats a tip older than two hours as stale; we use the same limit. */
    const val STALE_AFTER_MS = 2 * 60 * 60 * 1000L

    /** A data_time more than two hours ahead of our clock is refused. */
    const val FUTURE_TOLERANCE_MS = 2 * 60 * 60 * 1000L

    const val MIN_PRICE_USD = 99L
    const val MAX_PRICE_USD = 10_100_000L

    private val HEALTH_LEVELS = setOf("ok", "syncing", "degraded", "down")
    private val BLOCK_HASH = Regex("[0-9a-fA-F]{64}")
    private val UNSAFE_LOG = Regex("[^0-9A-Za-z._:-]")
    private val ADDRESS_IN_LOG = Regex("(?i)onion|https?")

    sealed class Outcome {
        /** A fresh, healthy, valid reading. */
        data class Fresh(val priceUsd: Long, val dataTimeMs: Long, val blockHash: String, val height: Long? = null) : Outcome()

        /** Well formed, but Hatafuri reports it as not healthy or stale, or it is too old. */
        data class NotFresh(val reason: String, val degraded: Boolean = false) : Outcome()

        /** Not a response we understand or trust. */
        data class Invalid(val reason: String) : Outcome()
    }

    fun parse(httpCode: Int, body: String?, nowMs: Long): Outcome {
        if (httpCode in 300..399) return Outcome.Invalid("redirect")
        if (body.isNullOrBlank()) {
            return when (httpCode) {
                200 -> Outcome.Invalid("empty body")
                503 -> Outcome.NotFresh("http 503: no current price")
                else -> Outcome.NotFresh("http $httpCode")
            }
        }
        val json = try {
            SafeJson.parseObject(body, maxChars = SafeJson.SMALL_BODY_MAX_BYTES)
        } catch (e: Exception) {
            return if (httpCode == 200) Outcome.Invalid("not json")
            else Outcome.NotFresh("http $httpCode: no current price")
        }

        // 503 means there is no current figure, for example pruned_node.
        // Never accept anything but HTTP 200.
        if (httpCode != 200) {
            val schemaOk = intField(json, "schema") == SUPPORTED_SCHEMA.toLong()
            val degraded = httpCode == 503 && schemaOk && stringField(json, "health") == "degraded"
            return Outcome.NotFresh("http $httpCode: no current price, " + describe(json), degraded)
        }

        if (intField(json, "schema") != SUPPORTED_SCHEMA.toLong()) return Outcome.Invalid("schema")
        if (stringField(json, "currency") != "USD") return Outcome.Invalid("currency")
        if (stringField(json, "method") != "settled") return Outcome.Invalid("method")

        val health = stringField(json, "health") ?: return Outcome.Invalid("health")
        if (health !in HEALTH_LEVELS) return Outcome.Invalid("health")

        // A 200 can still carry a degraded, syncing or down reading.
        if (health != "ok") return Outcome.NotFresh(describe(json), degraded = health == "degraded")

        val stale = json.opt("stale") as? Boolean ?: return Outcome.Invalid("stale")

        val price = wholeNumber(json, "price") ?: return Outcome.Invalid("price")
        if (price < MIN_PRICE_USD || price > MAX_PRICE_USD) return Outcome.Invalid("price range")

        val blockHash = stringField(json, "block_hash")
        if (blockHash == null || !BLOCK_HASH.matches(blockHash)) return Outcome.Invalid("block_hash")

        val dataTime = stringField(json, "data_time")?.let { parseIsoUtc(it) }
            ?: return Outcome.Invalid("data_time")
        if (dataTime > nowMs + FUTURE_TOLERANCE_MS) return Outcome.Invalid("data_time in future")

        if (stale) return Outcome.NotFresh("stale, " + describe(json))
        if (nowMs - dataTime > STALE_AFTER_MS) return Outcome.NotFresh("older than two hours")
        // Height is shown in Settings only; it never rejects a reading.
        val height = wholeNumber(json, "height")?.takeIf { it >= 0L }
        return Outcome.Fresh(price, dataTime, blockHash.lowercase(Locale.US), height)
    }

    /** False when the new price is more than 1.5 times away from the last good one, either way. */
    fun isContinuous(lastGood: Long, next: Long): Boolean {
        if (lastGood <= 0L) return true
        return next * 2 <= lastGood * 3 && lastGood * 2 <= next * 3
    }

    /** Revision is informational only and never rejects a reading. */
    fun logRevision(body: String?) {
        if (body.isNullOrBlank()) return
        val revision = try {
            SafeJson.parseObject(body, maxChars = SafeJson.SMALL_BODY_MAX_BYTES).opt("revision")
        } catch (e: Exception) {
            return
        }
        Timber.i("hatafuri revision: %s", safeLog(revision?.toString() ?: "none"))
    }

    private fun describe(json: JSONObject): String {
        val health = stringField(json, "health")?.let { safeLog(it) } ?: "unknown"
        val result = StringBuilder("health ").append(health)
        for (key in listOf("problems", "flags")) {
            val array = json.optJSONArray(key) ?: continue
            val details = mutableListOf<String>()
            for (i in 0 until minOf(array.length(), 10)) {
                (array.opt(i) as? String)?.let { details.add(safeLog(it)) }
            }
            if (details.isNotEmpty()) result.append(", ").append(key).append(": ").append(details.joinToString(" "))
        }
        return result.toString()
    }

    private fun safeLog(text: String): String {
        if (ADDRESS_IN_LOG.containsMatchIn(text)) return "redacted"
        return text.take(64).replace(UNSAFE_LOG, "?")
    }

    private fun stringField(json: JSONObject, key: String): String? = json.opt(key) as? String

    private fun intField(json: JSONObject, key: String): Long? {
        return when (val v = json.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }
    }

    /** A JSON number with no fractional part. Strings and booleans are refused. */
    private fun wholeNumber(json: JSONObject, key: String): Long? {
        return when (val v = json.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            is Double -> if (v.isFinite() && v == Math.floor(v) && v <= Long.MAX_VALUE.toDouble()) v.toLong() else null
            is java.math.BigDecimal -> try {
                v.longValueExact()
            } catch (e: ArithmeticException) {
                null
            }
            else -> null
        }
    }

    /** ISO 8601 UTC, as Hatafuri writes it: 2027-01-01T20:19:10.000Z. java.time needs API 26. */
    internal fun parseIsoUtc(text: String): Long? {
        if (text.length > 40) return null
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val pos = ParsePosition(0)
            val date = fmt.parse(text, pos)
            if (date != null && pos.index == text.length) return date.time
        }
        return null
    }
}

/** #921: last /price.json body and its ETag, kept in memory only and cleared with the wallet. */
internal object HatafuriResponseCache {
    data class Entry(val url: String, val etag: String, val body: String)
    private var entry: Entry? = null

    @Synchronized fun get(url: String): Entry? {
        val e = entry ?: return null
        if (e.url != url) {
            entry = null
            return null
        }
        return e
    }

    @Synchronized fun put(url: String, etag: String, body: String) {
        entry = Entry(url, etag, body)
    }

    @Synchronized fun clearFor(url: String) {
        if (entry?.url == url) entry = null
    }

    @Synchronized fun clear() {
        entry = null
    }
}
