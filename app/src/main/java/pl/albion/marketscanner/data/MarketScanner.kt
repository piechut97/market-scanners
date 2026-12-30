package pl.albion.marketscanner.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/** Public AODP REST snapshot client. AODP timestamps, not download time, drive freshness. */
class MarketScanner {
    private val http = OkHttpClient.Builder()
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val items = listOf(
        "T4_POTION_HEAL", "T5_POTION_HEAL", "T6_POTION_HEAL",
        "T4_POTION_ENERGY", "T5_POTION_ENERGY", "T6_POTION_ENERGY",
        "T4_MEAL_OMELETTE", "T5_MEAL_OMELETTE", "T6_MEAL_OMELETTE",
        "T4_MEAL_PORK_PIE", "T5_MEAL_PORK_PIE", "T6_MEAL_PORK_PIE",
        "T4_BAG", "T5_BAG", "T6_BAG", "T4_CAPE", "T5_CAPE", "T6_CAPE"
    )
    private val cities = listOf("Bridgewatch", "Martlock", "Caerleon", "Black Market")

    data class Quote(val item: String, val city: String, val sell: Long, val buy: Long,
                     val sellAt: Instant?, val buyAt: Instant?)
    data class Opportunity(val item: String, val from: String, val to: String,
                           val buyPrice: Long, val sellPrice: Long, val net: Long,
                           val roi: Double, val ageMinutes: Long)
    data class ScanResult(val opportunities: List<Opportunity>, val checked: Int, val freshQuotes: Int, val message: String)

    fun scan(): ScanResult {
        val url = "https://europe.albion-online-data.com/api/v2/stats/prices/${items.joinToString(",")}.json" +
            "?locations=${java.net.URLEncoder.encode(cities.joinToString(","), "UTF-8")}&qualities=1"
        val request = Request.Builder().url(url).header("User-Agent", "AlbionMarketScannerAndroid/0.1").build()
        val response = http.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) return ScanResult(emptyList(), items.size, 0, "API AODP zwróciło HTTP ${it.code}")
            val body = it.body?.string().orEmpty()
            val array = JSONArray(body)
            val quotes = mutableListOf<Quote>()
            val now = Instant.now()
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val item = o.optString("item_id")
                val city = o.optString("city")
                if (item.isBlank() || city.isBlank()) continue
                val sell = o.optLong("sell_price_min", 0L)
                val buy = o.optLong("buy_price_max", 0L)
                val sellAt = parseTime(o.optString("sell_price_min_date"))
                val buyAt = parseTime(o.optString("buy_price_max_date"))
                quotes += Quote(item, city, sell, buy, sellAt, buyAt)
            }
            val fresh = quotes.filter { q ->
                (q.sell <= 0 || q.sellAt?.let { ageMinutes(it, now) <= 120 } == true) &&
                (q.buy <= 0 || q.buyAt?.let { ageMinutes(it, now) <= 120 } == true)
            }
            val opportunities = mutableListOf<Opportunity>()
            val byItem = fresh.groupBy { it.item }
            for ((item, rows) in byItem) {
                for (origin in rows.filter { it.city != "Black Market" && it.sell > 0 && it.sellAt != null }) {
                    for (dest in rows.filter { it.city != origin.city && it.buy > 0 && it.buyAt != null }) {
                        val buyPrice = origin.sell
                        val net = (dest.buy * 0.92).toLong() - buyPrice // conservative no-Premium sale-tax assumption
                        val roi = net.toDouble() / buyPrice
                        val age = maxOf(ageMinutes(origin.sellAt!!, now), ageMinutes(dest.buyAt!!, now))
                        // Best-only: minimum 10% net ROI and 10k silver estimated net per unit.
                        if (net >= 10_000 && roi >= 0.10) {
                            opportunities += Opportunity(item, origin.city, dest.city, buyPrice, dest.buy, net, roi, age)
                        }
                    }
                }
            }
            return ScanResult(opportunities.sortedByDescending { it.net }.take(50), items.size,
                fresh.size, "Odczytano ${quotes.size} rekordów; świeże: ${fresh.size}")
        }
    }

    private fun parseTime(value: String): Instant? = try {
        if (value.isBlank() || value == "null") null else try { Instant.parse(value) } catch (_: DateTimeParseException) { OffsetDateTime.parse(value).toInstant() }
    } catch (_: Exception) { null }

    private fun ageMinutes(time: Instant, now: Instant) = TimeUnit.MILLISECONDS.toMinutes((now.toEpochMilli() - time.toEpochMilli()).coerceAtLeast(0))
}
