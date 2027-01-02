
package pl.albion.marketscanner.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/**
 * Klient publicznego API Albion Online Data Project.
 *
 * Pierwszy etap obejmuje wyłącznie Bridgewatch i Martlock.
 * Ceny sprzedaży i skupu mają niezależną ocenę świeżości:
 * brak lub stara data jednej strony nie unieważnia drugiej.
 */
class MarketScanner {

    private val http = OkHttpClient.Builder()
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    // Na razie zachowujemy dotychczasową listę obsługiwanych przedmiotów.
    // Rozszerzenie katalogu będzie wymagało mapowania nazw OCR na item_id AODP.
    private val items = listOf(
        "T4_POTION_HEAL", "T5_POTION_HEAL", "T6_POTION_HEAL",
        "T4_POTION_ENERGY", "T5_POTION_ENERGY", "T6_POTION_ENERGY",
        "T4_MEAL_OMELETTE", "T5_MEAL_OMELETTE", "T6_MEAL_OMELETTE",
        "T4_MEAL_PORK_PIE", "T5_MEAL_PORK_PIE", "T6_MEAL_PORK_PIE",
        "T4_BAG", "T5_BAG", "T6_BAG",
        "T4_CAPE", "T5_CAPE", "T6_CAPE"
    )

    private val cities = listOf("Bridgewatch", "Martlock")
    private val maxAgeMinutes = 120L
    private val saleMultiplierWithoutPremium = 0.92

    data class Quote(
        val item: String,
        val city: String,
        val sellPrice: Long?,
        val buyPrice: Long?,
        val sellAt: Instant?,
        val buyAt: Instant?,
        val sellFresh: Boolean,
        val buyFresh: Boolean,
        val sellAgeMinutes: Long?,
        val buyAgeMinutes: Long?
    )

    data class Opportunity(
        val item: String,
        val from: String,
        val to: String,
        val buyPrice: Long,
        val sellPrice: Long,
        val net: Long,
        val roi: Double,
        val ageMinutes: Long
    )

    data class ScanResult(
        val opportunities: List<Opportunity>,
        val quotes: List<Quote>,
        val checked: Int,
        val freshQuotes: Int,
        val message: String
    )

    fun scan(): ScanResult {
        val encodedCities = URLEncoder.encode(cities.joinToString(","), "UTF-8")
        val url =
            "https://europe.albion-online-data.com/api/v2/stats/prices/" +
                "${items.joinToString(",")}.json?locations=$encodedCities&qualities=1"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AlbionMarketScannerAndroid/0.2")
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return ScanResult(
                    emptyList(),
                    emptyList(),
                    items.size,
                    0,
                    "API AODP zwróciło HTTP ${response.code}"
                )
            }

            val array = JSONArray(response.body?.string().orEmpty())
            val now = Instant.now()
            val quotes = mutableListOf<Quote>()

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val item = obj.optString("item_id")
                val city = obj.optString("city")

                if (item.isBlank() || city !in cities) continue

                val rawSell = obj.optLong("sell_price_min", 0L)
                val rawBuy = obj.optLong("buy_price_max", 0L)
                val sellPrice = rawSell.takeIf { it > 0L }
                val buyPrice = rawBuy.takeIf { it > 0L }

                val sellAt = parseTime(obj.optString("sell_price_min_date"))
                val buyAt = parseTime(obj.optString("buy_price_max_date"))

                val sellAge = sellAt?.let { ageMinutes(it, now) }
                val buyAge = buyAt?.let { ageMinutes(it, now) }

                val sellFresh = sellPrice != null &&
                    sellAge != null &&
                    sellAge <= maxAgeMinutes

                val buyFresh = buyPrice != null &&
                    buyAge != null &&
                    buyAge <= maxAgeMinutes

                quotes += Quote(
                    item = item,
                    city = city,
                    sellPrice = sellPrice,
                    buyPrice = buyPrice,
                    sellAt = sellAt,
                    buyAt = buyAt,
                    sellFresh = sellFresh,
                    buyFresh = buyFresh,
                    sellAgeMinutes = sellAge,
                    buyAgeMinutes = buyAge
                )
            }

            val opportunities = mutableListOf<Opportunity>()
            val byItem = quotes.groupBy { it.item }

            for ((item, rows) in byItem) {
                val bridgewatch = rows.firstOrNull { it.city == "Bridgewatch" }
                val martlock = rows.firstOrNull { it.city == "Martlock" }

                // Kupno po najniższej cenie sprzedaży w mieście źródłowym,
                // sprzedaż do najwyższego aktywnego zlecenia kupna w mieście docelowym.
                addOpportunity(
                    opportunities,
                    item,
                    bridgewatch,
                    martlock,
                    now
                )
                addOpportunity(
                    opportunities,
                    item,
                    martlock,
                    bridgewatch,
                    now
                )
            }

            val freshPriceCount = quotes.sumOf { quote ->
                (if (quote.sellFresh) 1 else 0) +
                    (if (quote.buyFresh) 1 else 0)
            }
            val freshQuoteCount = quotes.count { it.sellFresh || it.buyFresh }

            return ScanResult(
                opportunities = opportunities
                    .sortedByDescending { it.net }
                    .take(50),
                quotes = quotes,
                checked = items.size * cities.size,
                freshQuotes = freshQuoteCount,
                message = "AODP BW ↔ ML: ${quotes.size} rekordów; " +
                    "świeże rekordy: $freshQuoteCount; świeże ceny: $freshPriceCount"
            )
        }
    }

    private fun addOpportunity(
        output: MutableList<Opportunity>,
        item: String,
        origin: Quote?,
        destination: Quote?,
        now: Instant
    ) {
        if (origin == null || destination == null) return
        if (!origin.sellFresh || !destination.buyFresh) return

        val buyPrice = origin.sellPrice ?: return
        val sellPrice = destination.buyPrice ?: return
        if (buyPrice <= 0L || sellPrice <= 0L) return

        val net = (sellPrice * saleMultiplierWithoutPremium).toLong() - buyPrice
        val roi = net.toDouble() / buyPrice.toDouble()
        val age = maxOf(
            origin.sellAgeMinutes ?: Long.MAX_VALUE,
            destination.buyAgeMinutes ?: Long.MAX_VALUE
        )

        // Zachowujemy dotychczasowe filtry powiadomień best-only.
        if (net >= 10_000L && roi >= 0.10) {
            output += Opportunity(
                item = item,
                from = origin.city,
                to = destination.city,
                buyPrice = buyPrice,
                sellPrice = sellPrice,
                net = net,
                roi = roi,
                ageMinutes = age
            )
        }
    }

    private fun parseTime(value: String): Instant? = try {
        if (value.isBlank() || value == "null") {
            null
        } else {
            try {
                Instant.parse(value)
            } catch (_: DateTimeParseException) {
                OffsetDateTime.parse(value).toInstant()
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun ageMinutes(time: Instant, now: Instant): Long =
        TimeUnit.MILLISECONDS.toMinutes(
            (now.toEpochMilli() - time.toEpochMilli()).coerceAtLeast(0L)
        )
}