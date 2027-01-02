
package pl.albion.marketscanner.data

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * Angielski katalog item_id -> nazwa z ao-bin-dumps.
 * Cache lokalny odświeżany co 7 dni. Dopasowanie jest dokładne po normalizacji.
 * Aktualnie wybierane są tylko bazowe ID bez sufiksu enchantmentu @1..@4.
 */
class MarketItemCatalog(context: Context, private val http: OkHttpClient) {
    private val catalogFile = File(context.applicationContext.filesDir, "albion_items_en.txt")

    data class Resolution(
        val itemIds: List<String>,
        val matchedNames: List<String>,
        val ambiguousNames: List<String>,
        val unmatchedNames: List<String>,
        val displayNamesById: Map<String, String>,
        val itemIdsByName: Map<String, String>,
        val catalogAvailable: Boolean
    )

    fun resolve(ocrNames: List<String>): Resolution {
        val content = loadCatalog() ?: return Resolution(
            emptyList(), emptyList(), emptyList(), ocrNames.distinct(), emptyMap(), emptyMap(), false
        )

        val namesToIds = mutableMapOf<String, MutableSet<String>>()
        val displayNamesById = mutableMapOf<String, String>()

        content.lineSequence().forEach { line ->
            val match = ENTRY_REGEX.matchEntire(line) ?: return@forEach
            val itemId = match.groupValues[1].trim()
            val displayName = match.groupValues[2].trim()
            if (itemId.isBlank() || itemId.contains("@") || displayName.isBlank()) return@forEach

            val key = normalizeName(displayName)
            if (key.isBlank()) return@forEach
            displayNamesById[itemId] = displayName
            namesToIds.getOrPut(key) { linkedSetOf() }.add(itemId)
        }

        val matched = mutableListOf<String>()
        val ambiguous = mutableListOf<String>()
        val unmatched = mutableListOf<String>()
        val ids = linkedSetOf<String>()
        val itemIdsByName = mutableMapOf<String, String>()

        ocrNames.distinctBy { normalizeName(it) }.forEach { raw ->
            val key = normalizeName(raw)
            if (key.isBlank()) return@forEach
            val candidates = namesToIds[key].orEmpty()
            when (candidates.size) {
                1 -> {
                    matched += raw
                    ids += candidates.first()
                    itemIdsByName[key] = candidates.first()
                }
                0 -> unmatched += raw
                else -> ambiguous += raw
            }
        }

        return Resolution(
            itemIds = ids.toList(),
            matchedNames = matched,
            ambiguousNames = ambiguous,
            unmatchedNames = unmatched,
            displayNamesById = displayNamesById,
            itemIdsByName = itemIdsByName,
            catalogAvailable = displayNamesById.isNotEmpty()
        )
    }

    private fun loadCatalog(): String? {
        val fresh = catalogFile.exists() &&
            System.currentTimeMillis() - catalogFile.lastModified() < CATALOG_TTL_MS
        if (fresh) return runCatching { catalogFile.readText(Charsets.UTF_8) }.getOrNull()

        return try {
            val request = Request.Builder()
                .url(CATALOG_URL)
                .header("User-Agent", "AlbionMarketScannerAndroid/0.3")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use readCachedCatalog()
                val body = response.body?.string().orEmpty()
                if (body.length < MIN_CATALOG_LENGTH) return@use readCachedCatalog()
                runCatching { catalogFile.writeText(body, Charsets.UTF_8) }
                body
            }
        } catch (_: Exception) {
            readCachedCatalog()
        }
    }

    private fun readCachedCatalog(): String? = runCatching {
        if (catalogFile.exists()) catalogFile.readText(Charsets.UTF_8) else null
    }.getOrNull()

    fun normalizeName(value: String): String {
        val apostropheNormalized = value
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace(96.toChar(), '\'')
        val withoutDiacritics = Normalizer.normalize(
            apostropheNormalized, Normalizer.Form.NFD
        ).replace(Regex("\\p{Mn}+"), "")
        return withoutDiacritics
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    companion object {
        private const val CATALOG_URL =
            "https://raw.githubusercontent.com/ao-data/ao-bin-dumps/master/formatted/items.txt"
        private const val CATALOG_TTL_MS = 7L.times(24L).times(60L).times(60L).times(1000L)
        private const val MIN_CATALOG_LENGTH = 10_000
        private val ENTRY_REGEX = Regex("""^\s\d+:\s([A-Z0-9_@]+)\s:\s(.+?)\s*$""")
    }
}