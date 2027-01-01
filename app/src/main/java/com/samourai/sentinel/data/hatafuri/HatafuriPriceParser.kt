package com.samourai.sentinel.data.hatafuri

import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONObject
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

    /** Tolerance for clock differences between the phone and the node. */
    const val FUTURE_TOLERANCE_MS = 15 * 60 * 1000L

    const val MIN_PRICE_USD = 1L
    const val MAX_PRICE_USD = 10_000_000L

    private val HEALTH_LEVELS = setOf("ok", "syncing", "degraded", "down")

    sealed class Outcome {
        /** A fresh, healthy, valid reading. */
        data class Fresh(val priceUsd: Long, val dataTimeMs: Long) : Outcome()

        /** Well formed, but Hatafuri reports it as not healthy or stale, or it is too old. */
        data class NotFresh(val reason: String) : Outcome()

        /** Not a response we understand or trust. */
        data class Invalid(val reason: String) : Outcome()
    }

    fun parse(httpCode: Int, body: String?, nowMs: Long): Outcome {
        if (httpCode in 300..399) return Outcome.Invalid("redirect")
        if (body.isNullOrBlank()) {
            return if (httpCode == 200) Outcome.Invalid("empty body") else Outcome.NotFresh("http $httpCode")
        }
        val json = try {
            SafeJson.parseObject(body, maxChars = SafeJson.SMALL_BODY_MAX_BYTES)
        } catch (e: Exception) {
            return Outcome.Invalid("not json")
        }
        if (intField(json, "schema") != SUPPORTED_SCHEMA.toLong()) return Outcome.Invalid("schema")
        if (httpCode != 200) {
            // 503 means Hatafuri has no current figure yet.
            return Outcome.NotFresh("http $httpCode")
        }
        if (stringField(json, "currency") != "USD") return Outcome.Invalid("currency")
        if (stringField(json, "method") != "settled") return Outcome.Invalid("method")

        val price = wholeNumber(json, "price") ?: return Outcome.Invalid("price")
        if (price < MIN_PRICE_USD || price > MAX_PRICE_USD) return Outcome.Invalid("price range")

        val health = stringField(json, "health") ?: return Outcome.Invalid("health")
        if (health !in HEALTH_LEVELS) return Outcome.Invalid("health")
        val stale = json.opt("stale") as? Boolean ?: return Outcome.Invalid("stale")

        val dataTime = stringField(json, "data_time")?.let { parseIsoUtc(it) }
            ?: return Outcome.Invalid("data_time")
        if (dataTime > nowMs + FUTURE_TOLERANCE_MS) return Outcome.Invalid("data_time in future")

        if (health != "ok") return Outcome.NotFresh("health $health")
        if (stale) return Outcome.NotFresh("stale")
        if (nowMs - dataTime > STALE_AFTER_MS) return Outcome.NotFresh("older than two hours")
        return Outcome.Fresh(price, dataTime)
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
