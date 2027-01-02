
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
    
    data class ItemDetailsQuote(
        val city: String,
        val itemName: String,
        val sellPrice: Long?,
        val sellCapturedAt: Long?,
        val buyPrice: Long?,
        val buyCapturedAt: Long?
    )
    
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
    
        private fun detectCityFromGeometry(geometryJson: String, screenWidth: Int, screenHeight: Int, rawText: String = ""): String? {
            if (screenWidth <= 0 || screenHeight <= 0) return null
    
            val validCities = listOf(
                "Bridgewatch", "Martlock", "Thetford", "Fort Sterling",
                "Lymhurst", "Caerleon", "Brecilien", "Black Market"
            )
    
            fun cityFromText(value: String): String? {
                val normalized = value.replace(Regex("\\s+"), " ").trim()
                return validCities.firstOrNull { city ->
                    normalized.equals(city, ignoreCase = true) ||
                        (city != "Black Market" && normalized.equals("$city Market", ignoreCase = true))
                }
            }
    
            rawText.lineSequence().mapNotNull { cityFromText(it) }.firstOrNull()?.let { return it }
    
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
    
                    val match = cityFromText(text)
                    if (match != null) return match
                }
                null
            } catch (_: Exception) {
                null
            }
        }
    
        private fun detectItemName(rawText: String, geometryJson: String, screenWidth: Int, screenHeight: Int): String? {
            val rawLines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
            val descriptionIndex = rawLines.indexOfFirst {
                it.contains("Use the filters below to compare", ignoreCase = true)
            }
    
            if (descriptionIndex > 0) {
                for (index in descriptionIndex - 1 downTo maxOf(0, descriptionIndex - 8)) {
                    val candidate = rawLines[index]
                    if (isLikelyItemName(candidate)) return candidate
                }
            }
    
            if (screenWidth <= 0 || screenHeight <= 0) return null
            return try {
                val lines = org.json.JSONObject(geometryJson).optJSONArray("lines") ?: return null
                val candidates = mutableListOf<Pair<String, Int>>()
                for (index in 0 until lines.length()) {
                    val line = lines.optJSONObject(index) ?: continue
                    val candidate = line.optString("text").trim()
                    val box = line.optJSONObject("box") ?: continue
                    if (!isLikelyItemName(candidate)) continue
                    val left = box.optDouble("left", -1.0) / screenWidth.toDouble()
                    val top = box.optDouble("top", -1.0) / screenHeight.toDouble()
                    val right = box.optDouble("right", -1.0) / screenWidth.toDouble()
                    if (left !in 0.12..0.58 || top !in 0.10..0.45 || right > 0.68) continue
                    candidates += candidate to candidate.count { it.isLetter() }
                }
                candidates.maxByOrNull { it.second }?.first
            } catch (_: Exception) {
                null
            }
        }
    
        private fun isLikelyItemName(value: String): Boolean {
            val text = value.trim()
            if (text.length !in 3..48 || text.none { it.isLetter() }) return false
            val normalized = text.lowercase()
            val excluded = listOf(
                "albion journal", "first steps", "unlock all", "use the filters",
                "tier ", "action", "amount", "price", "transfer", "buy from market",
                "sell orders", "buy orders", "market history", "enchantment",
                "average price", "too much tax"
            )
            return excluded.none { normalized.contains(it) } &&
                !normalized.startsWith("search")
        }
    
        private fun saveParsedOffers(observationId: Long, capturedAt: Long, rawText: String, geometryJson: String, screenWidth: Int, screenHeight: Int) {
            val parsed = MarketOcrParser.parse(geometryJson, screenWidth, screenHeight, rawText)
            if (parsed.rows.isEmpty()) return
            val city = detectCityFromGeometry(geometryJson, screenWidth, screenHeight, rawText)
            val detailItemName = if (parsed.screenKind == MarketOcrParser.ScreenKind.ITEM_DETAILS) {
                detectItemName(rawText, geometryJson, screenWidth, screenHeight)
            } else null
            val rows = parsed.rows.map { row ->
                Triple(row, row.price?.filter { it.isDigit() }?.toLongOrNull(), row.amount?.filter { it.isDigit() }?.toLongOrNull())
            }.filter { (_, price, _) -> price != null && price > 0L }
            if (rows.isEmpty()) return
            val snapshot = buildString {
                append(parsed.screenKind.name).append('|').append(city.orEmpty())
                rows.forEach { (row, price, amount) ->
                    append('|').append(row.section).append('|').append((row.name ?: detailItemName).orEmpty().trim().lowercase())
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
                        put("section", row.section)
                        val itemName = row.name?.takeIf { it.isNotBlank() } ?: detailItemName
                        if (itemName.isNullOrBlank()) putNull("item_name") else put("item_name", itemName.trim())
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
                     AND screen_kind IN (?, ?)
                     AND city IN (?, ?)
                     AND captured_at >= ?
                   GROUP BY LOWER(TRIM(item_name))
                   ORDER BY MAX(captured_at) DESC
                   LIMIT ?""",
                arrayOf("MARKET_LIST", "ITEM_DETAILS", "Bridgewatch", "Martlock", since.toString(), limit.coerceIn(1, 1000).toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    if (name.isNotBlank()) names += name
                }
            }
            return names
        }
    
        /**
         * Najnowsza obserwacja OCR dla każdej sekcji Sell/Buy danego przedmiotu i miasta.
         * Dla Sell Orders wybieramy najniższą cenę, dla Buy Orders najwyższą.
         * Każda strona zachowuje własny czas odczytu, aby porównać ją niezależnie z AODP.
         */
        fun getLatestItemDetailsQuotes(
            since: Long = System.currentTimeMillis() - 2L.times(60L).times(60L).times(1000L)
        ): List<ItemDetailsQuote> {
            data class RawDetail(
                val itemName: String,
                val city: String,
                val section: String,
                val price: Long,
                val capturedAt: Long,
                val snapshotKey: String
            )
            data class Snapshot(
                val itemName: String,
                val city: String,
                val capturedAt: Long,
                val sellPrice: Long?,
                val buyPrice: Long?
            )
    
            val raw = mutableListOf<RawDetail>()
            readableDatabase.rawQuery(
                """SELECT item_name, city, section, price_silver, captured_at, snapshot_key
                   FROM market_offers
                   WHERE screen_kind = ?
                     AND item_name IS NOT NULL AND TRIM(item_name) <> ''
                     AND city IN (?, ?)
                     AND price_silver > 0
                     AND section IN (?, ?)
                     AND captured_at >= ?
                   ORDER BY captured_at DESC, id DESC""",
                arrayOf("ITEM_DETAILS", "Bridgewatch", "Martlock", "Sell Orders", "Buy Orders", since.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    raw += RawDetail(
                        cursor.getString(0).trim(), cursor.getString(1), cursor.getString(2),
                        cursor.getLong(3), cursor.getLong(4), cursor.getString(5)
                    )
                }
            }
    
            val snapshots = raw.groupBy { Triple(it.itemName.lowercase(), it.city, it.snapshotKey) }
                .values.map { rows ->
                    val first = rows.maxBy { it.capturedAt }
                    Snapshot(
                        itemName = first.itemName,
                        city = first.city,
                        capturedAt = first.capturedAt,
                        sellPrice = rows.filter { it.section == "Sell Orders" }.minOfOrNull { it.price },
                        buyPrice = rows.filter { it.section == "Buy Orders" }.maxOfOrNull { it.price }
                    )
                }.sortedByDescending { it.capturedAt }
    
            val latest = linkedMapOf<String, ItemDetailsQuote>()
            for (snapshot in snapshots) {
                val key = snapshot.city + "|" + snapshot.itemName.lowercase()
                val current = latest[key]
                if (current == null) {
                    latest[key] = ItemDetailsQuote(
                        city = snapshot.city,
                        itemName = snapshot.itemName,
                        sellPrice = snapshot.sellPrice,
                        sellCapturedAt = snapshot.sellPrice?.let { snapshot.capturedAt },
                        buyPrice = snapshot.buyPrice,
                        buyCapturedAt = snapshot.buyPrice?.let { snapshot.capturedAt }
                    )
                } else {
                    latest[key] = current.copy(
                        sellPrice = current.sellPrice ?: snapshot.sellPrice,
                        sellCapturedAt = current.sellCapturedAt ?: snapshot.sellPrice?.let { snapshot.capturedAt },
                        buyPrice = current.buyPrice ?: snapshot.buyPrice,
                        buyCapturedAt = current.buyCapturedAt ?: snapshot.buyPrice?.let { snapshot.capturedAt }
                    )
                }
            }
            return latest.values.toList()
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


4. MarketWorker.kt

Ścieżka: `app/src/main/java/pl/albion/marketscanner/worker/MarketWorker.kt`

Zastąp całą zawartość pliku:


    
    package pl.albion.marketscanner.worker
    
    import android.Manifest
    import android.app.NotificationChannel
    import android.app.NotificationManager
    import android.content.Context
    import android.content.pm.PackageManager
    import android.os.Build
    import androidx.core.app.NotificationCompat
    import androidx.core.app.NotificationManagerCompat
    import androidx.core.content.ContextCompat
    import androidx.work.CoroutineWorker
    import androidx.work.WorkerParameters
    import pl.albion.marketscanner.R
    import pl.albion.marketscanner.data.MarketScanner
    import pl.albion.marketscanner.ocr.OcrCaptureStore
    import pl.albion.marketscanner.util.SilverFormat
    
    class MarketWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = try {
            val ocrNames = OcrCaptureStore(applicationContext).getDistinctMarketItemNames()
            val result = MarketScanner(applicationContext).scan(ocrNames)
            val prefs = applicationContext.getSharedPreferences("scanner", Context.MODE_PRIVATE)
            prefs.edit().putString("last_status", result.message)
                .putLong("last_scan", System.currentTimeMillis())
                .putInt("opportunity_count", result.opportunities.size)
                .putString("best_opportunity", result.opportunities.firstOrNull()?.let { "${it.item} | ${it.from} → ${it.to} | koszt ${SilverFormat.format(it.buyPrice)} | sprzedaż ${SilverFormat.format(it.sellPrice)} | netto ~${SilverFormat.format(it.net)}/szt. | ROI ${(it.roi * 100).toInt()}%" } ?: "Brak okazji spełniających filtry")
                .apply()
            val best = result.opportunities.firstOrNull()
            if (best != null) {
                val key = "${best.item}|${best.from}|${best.to}|${best.buyPrice}|${best.sellPrice}"
                val previous = prefs.getString("last_alert_key", null)
                if (key != previous && notificationsAllowed()) {
                    createChannel()
                    val text = "${best.item}: ${best.from} → ${best.to}; szac. ${SilverFormat.formatSigned(best.net)}/szt. (${(best.roi * 100).toInt()}% ROI)"
                    val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle("Albion: dobra okazja rynkowa")
                        .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT).setAutoCancel(true).build()
                    NotificationManagerCompat.from(applicationContext).notify(1001, notification)
                    prefs.edit().putString("last_alert_key", key).apply()
                }
            }
            Result.success()
        } catch (e: Exception) {
            applicationContext.getSharedPreferences("scanner", Context.MODE_PRIVATE).edit()
                .putString("last_status", "Błąd skanowania: ${e.message ?: "brak szczegółów"}")
                .putLong("last_scan", System.currentTimeMillis()).apply()
            Result.retry()
        }
    
        private fun notificationsAllowed(): Boolean = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    
        private fun createChannel() {
            if (Build.VERSION.SDK_INT >= 26) {
                val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Okazje rynkowe", NotificationManager.IMPORTANCE_DEFAULT))
            }
        }
        companion object { const val CHANNEL = "market_opportunities" }
    }