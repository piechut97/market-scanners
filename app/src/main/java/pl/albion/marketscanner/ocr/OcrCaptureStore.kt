
package pl.albion.marketscanner.ocr

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import pl.albion.marketscanner.parser.MarketOcrParser
import java.security.MessageDigest
import java.io.File

data class OcrRecord(
    val id: Long,
    val capturedAt: Long,
    val source: String,
    val rawText: String,
    val numericCandidates: List<String>,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val ocrGeometry: String = "{}"
)

data class MarketOfferRecord(val id: Long, val observationId: Long, val capturedAt: Long, val screenKind: String, val city: String?, val section: String, val itemName: String?, val priceSilver: Long?, val amount: Long?, val confidence: Float, val sourceText: String)

class OcrCaptureStore(context: Context) :
    SQLiteOpenHelper(
        context.applicationContext,
        "market_ocr.db",
        null,
        DATABASE_VERSION
    ) {

    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE ocr_observations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                captured_at INTEGER NOT NULL,
                source TEXT NOT NULL,
                raw_text TEXT NOT NULL,
                numeric_candidates TEXT NOT NULL,
                screen_width INTEGER NOT NULL DEFAULT 0,
                screen_height INTEGER NOT NULL DEFAULT 0,
                ocr_geometry TEXT NOT NULL DEFAULT '{}'
            )""".trimIndent()
        )

        db.execSQL(
            "CREATE INDEX idx_ocr_observations_time ON ocr_observations(captured_at)"
        )
        createMarketOffersTable(db)
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int
    ) {
        if (oldVersion < 2) {
            db.execSQL(
                "ALTER TABLE ocr_observations ADD COLUMN screen_width INTEGER NOT NULL DEFAULT 0"
            )

            db.execSQL(
                "ALTER TABLE ocr_observations ADD COLUMN screen_height INTEGER NOT NULL DEFAULT 0"
            )

            db.execSQL(
                "ALTER TABLE ocr_observations ADD COLUMN ocr_geometry TEXT NOT NULL DEFAULT '{}'"
            )
        }
        if (oldVersion < 3) createMarketOffersTable(db)
    }

    private fun createMarketOffersTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS market_offers (
            id INTEGER PRIMARY KEY AUTOINCREMENT, observation_id INTEGER NOT NULL,
            captured_at INTEGER NOT NULL, snapshot_key TEXT NOT NULL,
            screen_kind TEXT NOT NULL, city TEXT, section TEXT NOT NULL,
            item_name TEXT, price_silver INTEGER, amount INTEGER,
            confidence REAL NOT NULL, source_text TEXT NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_market_offers_time ON market_offers(captured_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_market_offers_item_time ON market_offers(item_name, captured_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_market_offers_snapshot ON market_offers(snapshot_key, captured_at)")
    }

    fun insert(
        capturedAt: Long,
        rawText: String,
        candidates: List<String>,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        geometryJson: String = "{}"
    ): Long {

        val values = ContentValues().apply {
            put("captured_at", capturedAt)
            put("source", "android_mediaprojection")
            put("raw_text", rawText)
            put("numeric_candidates", JSONArray(candidates).toString())
            put("screen_width", screenWidth)
            put("screen_height", screenHeight)
            put("ocr_geometry", geometryJson)
        }

        val observationId = writableDatabase.insert("ocr_observations", null, values)
        if (observationId > 0L) saveParsedOffers(observationId, capturedAt, rawText, geometryJson, screenWidth, screenHeight)
        return observationId
    }

    private fun detectCityFromGeometry(geometryJson: String, screenWidth: Int, screenHeight: Int): String? {
        if (screenWidth <= 0 || screenHeight <= 0) return null

        val validCities = listOf(
            "Bridgewatch", "Martlock", "Thetford", "Fort Sterling",
            "Lymhurst", "Caerleon", "Brecilien", "Black Market"
        )

        return try {
            val root = org.json.JSONObject(geometryJson)
            val lines = root.optJSONArray("lines") ?: return null

            for (index in 0 until lines.length()) {
                val line = lines.optJSONObject(index) ?: continue
                val text = line.optString("text").trim()
                val box = line.optJSONObject("box") ?: continue
                if (text.isBlank()) continue

                val left = box.optDouble("left", -1.0)
                val top = box.optDouble("top", -1.0)
                val right = box.optDouble("right", -1.0)
                val bottom = box.optDouble("bottom", -1.0)
                if (left < 0.0 || top < 0.0 || right <= left || bottom <= top) continue

                val normalizedLeft = left / screenWidth.toDouble()
                val normalizedTop = top / screenHeight.toDouble()
                val normalizedRight = right / screenWidth.toDouble()
                if (normalizedLeft < 0.70 || normalizedTop > 0.15 || normalizedRight > 1.02) continue

                val normalizedText = text.replace(Regex("\\s+"), " ").trim()
                val match = validCities.firstOrNull { city ->
                    normalizedText.equals(city, ignoreCase = true) ||
                        (city != "Black Market" && normalizedText.equals("$city Market", ignoreCase = true))
                }
                if (match != null) return match
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun saveParsedOffers(observationId: Long, capturedAt: Long, rawText: String, geometryJson: String, screenWidth: Int, screenHeight: Int) {
        val parsed = MarketOcrParser.parse(geometryJson, screenWidth, screenHeight, rawText)
        if (parsed.rows.isEmpty()) return
        val city = detectCityFromGeometry(geometryJson, screenWidth, screenHeight)
        val rows = parsed.rows.map { row ->
            Triple(row, row.price?.filter { it.isDigit() }?.toLongOrNull(), row.amount?.filter { it.isDigit() }?.toLongOrNull())
        }.filter { (_, price, _) -> price != null && price > 0L }
        if (rows.isEmpty()) return
        val snapshot = buildString {
            append(parsed.screenKind.name).append('|').append(city.orEmpty())
            rows.forEach { (row, price, amount) ->
                append('|').append(row.section).append('|').append(row.name.orEmpty().trim().lowercase())
                    .append('|').append(price).append('|').append(amount ?: "").append('|').append((row.y * 10000).toInt())
            }
        }
        val key = MessageDigest.getInstance("SHA-256").digest(snapshot.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val db = writableDatabase
        val cutoff = capturedAt - 60_000L
        val duplicate = db.rawQuery("SELECT 1 FROM market_offers WHERE snapshot_key = ? AND captured_at >= ? LIMIT 1", arrayOf(key, cutoff.toString())).use { it.moveToFirst() }
        if (duplicate) return
        db.beginTransaction()
        try {
            rows.forEach { (row, price, amount) ->
                val v = ContentValues().apply {
                    put("observation_id", observationId); put("captured_at", capturedAt); put("snapshot_key", key)
                    put("screen_kind", parsed.screenKind.name); if (city == null) putNull("city") else put("city", city)
                    put("section", row.section); if (row.name.isNullOrBlank()) putNull("item_name") else put("item_name", row.name.trim())
                    put("price_silver", price); if (amount == null) putNull("amount") else put("amount", amount)
                    put("confidence", row.confidence); put("source_text", row.sourceText.joinToString(" | "))
                }
                db.insert("market_offers", null, v)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun getMarketOffers(limit: Int = 100, offset: Int = 0, search: String = ""): List<MarketOfferRecord> {
        val out = mutableListOf<MarketOfferRecord>()
        val where = if (search.isBlank()) null else "(item_name LIKE ? OR city LIKE ? OR section LIKE ? OR source_text LIKE ?)"
        val args = if (search.isBlank()) null else arrayOf("%$search%", "%$search%", "%$search%", "%$search%")
        readableDatabase.query("market_offers",
            arrayOf("id","observation_id","captured_at","screen_kind","city","section","item_name","price_silver","amount","confidence","source_text"),
            where,args,null,null,"captured_at DESC, id DESC","$limit OFFSET $offset").use { c ->
            while (c.moveToNext()) out += MarketOfferRecord(c.getLong(0),c.getLong(1),c.getLong(2),c.getString(3),c.getString(4),c.getString(5),c.getString(6),if(c.isNull(7)) null else c.getLong(7),if(c.isNull(8)) null else c.getLong(8),c.getFloat(9),c.getString(10))
        }
        return out
    }

    /**
     * Unikalne nazwy przedmiotów z ostatnich 2 godzin, wyłącznie BW i ML.
     * Ilość ofert nie jest używana w porównaniach.
     */
    fun getDistinctMarketItemNames(
        limit: Int = 300,
        since: Long = System.currentTimeMillis() - 2L.times(60L).times(60L).times(1000L)
    ): List<String> {
        val names = mutableListOf<String>()
        readableDatabase.rawQuery(
            """SELECT item_name
               FROM market_offers
               WHERE item_name IS NOT NULL
                 AND TRIM(item_name) <> ''
                 AND screen_kind = ?
                 AND city IN (?, ?)
                 AND captured_at >= ?
               GROUP BY LOWER(TRIM(item_name))
               ORDER BY MAX(captured_at) DESC
               LIMIT ?""",
            arrayOf("MARKET_LIST", "Bridgewatch", "Martlock", since.toString(), limit.coerceIn(1, 1000).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)?.trim().orEmpty()
                if (name.isNotBlank()) names += name
            }
        }
        return names
    }

    fun getMarketOfferCount(): Long {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM market_offers", null).use { c -> return if(c.moveToFirst()) c.getLong(0) else 0L }
    }

    fun getRecords(
        limit: Int = 100,
        offset: Int = 0,
        search: String = ""
    ): List<OcrRecord> {

        val result = mutableListOf<OcrRecord>()

        val selection =
            if (search.isBlank()) null else "raw_text LIKE ?"

        val args =
            if (search.isBlank()) null else arrayOf("%$search%")

        readableDatabase.query(
            "ocr_observations",
            arrayOf(
                "id",
                "captured_at",
                "source",
                "raw_text",
                "numeric_candidates",
                "screen_width",
                "screen_height",
                "ocr_geometry"
            ),
            selection,
            args,
            null,
            null,
            "captured_at DESC",
            "$limit OFFSET $offset"
        ).use { cursor ->

            while (cursor.moveToNext()) {

                val numbers = try {
                    val array = JSONArray(cursor.getString(4))

                    List(array.length()) { index ->
                        array.getString(index)
                    }
                } catch (_: Exception) {
                    emptyList()
                }

                result.add(
                    OcrRecord(
                        id = cursor.getLong(0),
                        capturedAt = cursor.getLong(1),
                        source = cursor.getString(2),
                        rawText = cursor.getString(3),
                        numericCandidates = numbers,
                        screenWidth = cursor.getInt(5),
                        screenHeight = cursor.getInt(6),
                        ocrGeometry = cursor.getString(7) ?: "{}"
                    )
                )
            }
        }

        return result
    }

    fun getCount(): Long {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ocr_observations",
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getLong(0)
            }
        }

        return 0L
    }

    fun deleteRecord(id: Long): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("market_offers", "observation_id = ?", arrayOf(id.toString()))
            val count = db.delete("ocr_observations", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return count
        } finally { db.endTransaction() }
    }

    fun deleteAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("market_offers", null, null)
            db.delete("ocr_observations", null, null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun getDatabaseSizeBytes(): Long {

        val dbFile = appContext.getDatabasePath("market_ocr.db")

        return listOf(
            dbFile,
            File(dbFile.path + "-wal"),
            File(dbFile.path + "-shm")
        ).sumOf {
            if (it.exists()) it.length() else 0L
        }
    }

    fun cleanup(
        retentionDays: Int = 30,
        maxSizeBytes: Long = 100L.times(1024L).times(1024L)
    ): Int {

        val db = writableDatabase

        val cutoff = System.currentTimeMillis() -
            retentionDays.toLong().times(24L).times(60L).times(60L).times(1000L)

        db.beginTransaction()
        var deleted = 0
        try {
            db.delete("market_offers", "captured_at < ?", arrayOf(cutoff.toString()))
            deleted += db.delete("ocr_observations", "captured_at < ?", arrayOf(cutoff.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        fun logicalBytes(): Long {

            db.rawQuery(
                """SELECT
                    COALESCE((SELECT SUM(
                        LENGTH(raw_text) + LENGTH(numeric_candidates) +
                        LENGTH(ocr_geometry) + LENGTH(source) + 96
                    ) FROM ocr_observations), 0) +
                    COALESCE((SELECT SUM(
                        LENGTH(snapshot_key) + LENGTH(screen_kind) +
                        LENGTH(COALESCE(city, '')) + LENGTH(section) +
                        LENGTH(COALESCE(item_name, '')) +
                        LENGTH(COALESCE(source_text, '')) + 96
                    ) FROM market_offers), 0)""",
                null
            ).use { cursor ->

                return if (cursor.moveToFirst()) {
                    cursor.getLong(0)
                } else {
                    0L
                }
            }
        }

        db.beginTransaction()

        try {

            while (logicalBytes() > maxSizeBytes) {

                val oldestId = db.rawQuery(
                    "SELECT id FROM ocr_observations ORDER BY captured_at ASC LIMIT 1",
                    null
                ).use { cursor ->

                    if (cursor.moveToFirst()) {
                        cursor.getLong(0)
                    } else {
                        null
                    }
                } ?: break

                db.delete("market_offers", "observation_id = ?", arrayOf(oldestId.toString()))
                deleted += db.delete(
                    "ocr_observations",
                    "id = ?",
                    arrayOf(oldestId.toString())
                )
            }

            db.setTransactionSuccessful()

        } finally {
            db.endTransaction()
        }

        db.rawQuery(
            "PRAGMA wal_checkpoint(TRUNCATE)",
            null
        ).use { }

        db.execSQL("VACUUM")

        return deleted
    }

    companion object {
        private const val DATABASE_VERSION = 3
    }
}
