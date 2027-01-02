
package pl.albion.marketscanner.data

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import pl.albion.marketscanner.ocr.ItemDetailsQuote
import pl.albion.marketscanner.ocr.OcrCaptureStore
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/**
 * AODP jest źródłem podstawowym. Ceny z OCR zastępują odpowiednią cenę AODP
 * wyłącznie wtedy, gdy obserwacja OCR jest nowsza. Sell i Buy porównywane są osobno.
 */
class MarketScanner(context: Context) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient.Builder()
        .callTimeout(35, TimeUnit.SECONDS)
        .build()
    private val itemCatalog = MarketItemCatalog(appContext, http)
    private val ocrStore = OcrCaptureStore(appContext)

    /**
     * Stała lista do skanowania AODP:
     * - surowce i materiały przetworzone T4-T8,
     * - podstawowe towary z poprzedniej wersji.
     *
     * Celowo bez enchantmentów (@1..@4), ponieważ OCR jeszcze ich nie rozpoznaje.
     */
    private val baseItems = buildList {
        val materialTypes = listOf(
            "HIDE", "ORE", "ROCK", "WOOD", "FIBER",
            "LEATHER", "METALBAR", "STONEBLOCK", "PLANKS", "CLOTH"
        )
        for (tier in 4..8) {
            materialTypes.forEach { material ->
                add("T${tier}_${material}")
            }
        }

        addAll(
            listOf(
                "T4_POTION_HEAL", "T5_POTION_HEAL", "T6_POTION_HEAL",
                "T4_POTION_ENERGY", "T5_POTION_ENERGY", "T6_POTION_ENERGY",
                "T4_MEAL_OMELETTE", "T5_MEAL_OMELETTE", "T6_MEAL_OMELETTE",
                "T4_MEAL_PORK_PIE", "T5_MEAL_PORK_PIE", "T6_MEAL_PORK_PIE",
                "T4_BAG", "T5_BAG", "T6_BAG",
                "T4_CAPE", "T5_CAPE", "T6_CAPE"
            )
        )
    }
    private val cities = listOf("Bridgewatch", "Martlock")
    private val maxAgeMinutes = 120L
    private val saleMultiplierWithoutPremium = 0.92

    data class Quote(
        val item: String, val city: String,
        val sellPrice: Long?, val buyPrice: Long?,
        val sellAt: Instant?, val buyAt: Instant?,
        val sellFresh: Boolean, val buyFresh: Boolean,
        val sellAgeMinutes: Long?, val buyAgeMinutes: Long?
    )
    data class Opportunity(
        val item: String, val from: String, val to: String,
        val buyPrice: Long, val sellPrice: Long,
        val net: Long, val roi: Double, val ageMinutes: Long
    )
    data class ScanResult(
        val opportunities: List<Opportunity>,
        val quotes: List<Quote>,
        val checked: Int,
        val freshQuotes: Int,
        val matchedOcrNames: Int,
        val ambiguousOcrNames: List<String>,
        val unmatchedOcrNames: List<String>,
        val catalogAvailable: Boolean,
        val message: String
    )

    fun scan(ocrItemNames: List<String> = emptyList()): ScanResult {
        val now = Instant.now()
        val ocrDetails = ocrStore.getLatestItemDetailsQuotes(
            now.toEpochMilli() - maxAgeMinutes * 60_000L
        )
        val allOcrNames = (ocrItemNames + ocrDetails.map { it.itemName }).distinct()
        val mapping = itemCatalog.resolve(allOcrNames)
        val items = (baseItems + mapping.itemIds).distinct().take(MAX_ITEMS_PER_SCAN)
        val encodedCities = URLEncoder.encode(cities.joinToString(","), "UTF-8")
        val url = "https://europe.albion-online-data.com/api/v2/stats/prices/" +
            "${items.joinToString(",")}.json?locations=$encodedCities&qualities=1"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AlbionMarketScannerAndroid/0.3")
            .build()

        val aodpQuotes = mutableListOf<Quote>()
        var apiError: String? = null
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                apiError = "API AODP zwróciło HTTP ${response.code}"
            } else {
                val array = JSONArray(response.body?.string().orEmpty())
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val item = obj.optString("item_id")
                    val city = obj.optString("city")
                    if (item.isBlank() || city !in cities) continue

                    val sellPrice = obj.optLong("sell_price_min", 0L).takeIf { it > 0L }
                    val buyPrice = obj.optLong("buy_price_max", 0L).takeIf { it > 0L }
                    val sellAt = parseTime(obj.optString("sell_price_min_date"))
                    val buyAt = parseTime(obj.optString("buy_price_max_date"))
                    val sellAge = sellAt?.let { ageMinutes(it, now) }
                    val buyAge = buyAt?.let { ageMinutes(it, now) }

                    aodpQuotes += Quote(
                        item, city, sellPrice, buyPrice, sellAt, buyAt,
                        sellPrice != null && sellAge != null && sellAge <= maxAgeMinutes,
                        buyPrice != null && buyAge != null && buyAge <= maxAgeMinutes,
                        sellAge, buyAge
                    )
                }
            }
        }

        val ocrByKey = ocrDetails.mapNotNull { detail ->
            val itemId = mapping.itemIdsByName[itemCatalog.normalizeName(detail.itemName)]
                ?: return@mapNotNull null
            if (detail.city !in cities) return@mapNotNull null
            (itemId to detail.city) to detail
        }.toMap()

        val aodpByKey = aodpQuotes.associateBy { it.item to it.city }
        val allKeys = (aodpByKey.keys + ocrByKey.keys).distinct()
        val quotes = allKeys.mapNotNull { key ->
            mergeQuote(aodpByKey[key], ocrByKey[key], key.first, key.second, now)
        }

        val opportunities = mutableListOf<Opportunity>()
        for ((itemId, rows) in quotes.groupBy { it.item }) {
            val bw = rows.firstOrNull { it.city == "Bridgewatch" }
            val ml = rows.firstOrNull { it.city == "Martlock" }
            val displayName = mapping.displayNamesById[itemId] ?: itemId
            addOpportunity(opportunities, displayName, bw, ml)
            addOpportunity(opportunities, displayName, ml, bw)
        }

        val freshPriceCount = quotes.sumOf {
            (if (it.sellFresh) 1 else 0) + (if (it.buyFresh) 1 else 0)
        }
        val freshQuoteCount = quotes.count { it.sellFresh || it.buyFresh }
        val ocrPriceCount = quotes.sumOf { quote ->
            val ocr = ocrByKey[quote.item to quote.city] ?: return@sumOf 0
            val ocrSellAt = ocr.sellCapturedAt?.let { Instant.ofEpochMilli(it) }
            val ocrBuyAt = ocr.buyCapturedAt?.let { Instant.ofEpochMilli(it) }
            (if (ocr.sellPrice != null && (aodpByKey[quote.item to quote.city]?.sellPrice == null ||
                (ocrSellAt != null && aodpByKey[quote.item to quote.city]?.sellAt?.let { ocrSellAt.isAfter(it) } == true))) 1 else 0) +
            (if (ocr.buyPrice != null && (aodpByKey[quote.item to quote.city]?.buyPrice == null ||
                (ocrBuyAt != null && aodpByKey[quote.item to quote.city]?.buyAt?.let { ocrBuyAt.isAfter(it) } == true))) 1 else 0)
        }

        val apiStatus = apiError?.let { "$it; " }.orEmpty()
        return ScanResult(
            opportunities.sortedByDescending { it.net }.take(50),
            quotes,
            items.size.times(cities.size),
            freshQuoteCount,
            mapping.matchedNames.size,
            mapping.ambiguousNames,
            mapping.unmatchedNames,
            mapping.catalogAvailable,
            "${apiStatus}AODP BW ↔ ML: ${quotes.size} rekordów; świeże rekordy: $freshQuoteCount; " +
                "świeże ceny: $freshPriceCount; nowsze ceny OCR: $ocrPriceCount; ${mappingStatus(mapping)}"
        )
    }

    private fun mergeQuote(
        aodp: Quote?,
        ocr: ItemDetailsQuote?,
        item: String,
        city: String,
        now: Instant
    ): Quote? {
        if (aodp == null && ocr == null) return null

        val ocrSellAt = ocr?.sellCapturedAt?.let { Instant.ofEpochMilli(it) }
        val ocrBuyAt = ocr?.buyCapturedAt?.let { Instant.ofEpochMilli(it) }

        // Jeśli AODP ma cenę, ale nie ma jej daty, nie uznajemy OCR za nowsze.
        // OCR uzupełnia cenę tylko wtedy, gdy AODP jej nie ma albo OCR ma późniejszy timestamp.
        val useOcrSell = ocr?.sellPrice != null && (
            aodp?.sellPrice == null ||
                (ocrSellAt != null && aodp.sellAt != null && ocrSellAt.isAfter(aodp.sellAt))
            )
        val useOcrBuy = ocr?.buyPrice != null && (
            aodp?.buyPrice == null ||
                (ocrBuyAt != null && aodp.buyAt != null && ocrBuyAt.isAfter(aodp.buyAt))
            )

        val sellPrice = if (useOcrSell) ocr?.sellPrice else aodp?.sellPrice
        val buyPrice = if (useOcrBuy) ocr?.buyPrice else aodp?.buyPrice
        val sellAt = if (useOcrSell) ocrSellAt else aodp?.sellAt
        val buyAt = if (useOcrBuy) ocrBuyAt else aodp?.buyAt
        val sellAge = sellAt?.let { ageMinutes(it, now) }
        val buyAge = buyAt?.let { ageMinutes(it, now) }

        return Quote(
            item, city, sellPrice, buyPrice, sellAt, buyAt,
            sellPrice != null && sellAge != null && sellAge <= maxAgeMinutes,
            buyPrice != null && buyAge != null && buyAge <= maxAgeMinutes,
            sellAge, buyAge
        )
    }

    private fun mappingStatus(mapping: MarketItemCatalog.Resolution): String {
        val catalogText = if (mapping.catalogAvailable) "katalog EN dostępny" else "brak katalogu EN"
        val limitText = if (mapping.itemIds.size + baseItems.size > MAX_ITEMS_PER_SCAN) {
            "; ograniczono zapytanie do $MAX_ITEMS_PER_SCAN przedmiotów"
        } else ""
        return "OCR: dopasowano ${mapping.matchedNames.size}, " +
            "niejednoznaczne ${mapping.ambiguousNames.size}, " +
            "nieznane ${mapping.unmatchedNames.size}; $catalogText$limitText"
    }

    private fun addOpportunity(
        output: MutableList<Opportunity>,
        itemDisplayName: String,
        origin: Quote?,
        destination: Quote?
    ) {
        if (origin == null || destination == null) return
        if (!origin.sellFresh || !destination.buyFresh) return
        val buyPrice = origin.sellPrice ?: return
        val sellPrice = destination.buyPrice ?: return
        if (buyPrice <= 0L || sellPrice <= 0L) return

        val net = sellPrice.toDouble().times(saleMultiplierWithoutPremium).toLong() - buyPrice
        val roi = net.toDouble() / buyPrice.toDouble()
        val age = maxOf(
            origin.sellAgeMinutes ?: Long.MAX_VALUE,
            destination.buyAgeMinutes ?: Long.MAX_VALUE
        )
        if (net >= 10_000L && roi >= 0.10) {
            output += Opportunity(
                itemDisplayName, origin.city, destination.city,
                buyPrice, sellPrice, net, roi, age
            )
        }
    }

    private fun parseTime(value: String): Instant? = try {
        if (value.isBlank() || value == "null") null
        else try {
            Instant.parse(value)
        } catch (_: DateTimeParseException) {
            OffsetDateTime.parse(value).toInstant()
        }
    } catch (_: Exception) {
        null
    }

    private fun ageMinutes(time: Instant, now: Instant): Long =
        TimeUnit.MILLISECONDS.toMinutes(
            (now.toEpochMilli() - time.toEpochMilli()).coerceAtLeast(0L)
        )

    companion object {
        private const val MAX_ITEMS_PER_SCAN = 200
    }
}