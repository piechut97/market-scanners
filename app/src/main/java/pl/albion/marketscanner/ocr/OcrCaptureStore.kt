
package pl.albion.marketscanner.ocr

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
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

        return writableDatabase.insert(
            "ocr_observations",
            null,
            values
        )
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

    fun deleteRecord(id: Long): Int =
        writableDatabase.delete(
            "ocr_observations",
            "id = ?",
            arrayOf(id.toString())
        )

    fun deleteAll() {
        writableDatabase.delete(
            "ocr_observations",
            null,
            null
        )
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
        maxSizeBytes: Long = 100L * 1024L * 1024L
    ): Int {

        val db = writableDatabase

        val cutoff = System.currentTimeMillis() -
            retentionDays.toLong() * 24L * 60L * 60L * 1000L

        var deleted = db.delete(
            "ocr_observations",
            "captured_at < ?",
            arrayOf(cutoff.toString())
        )

        fun logicalBytes(): Long {

            db.rawQuery(
                """SELECT COALESCE(SUM(
                    LENGTH(raw_text) +
                    LENGTH(numeric_candidates) +
                    LENGTH(ocr_geometry) +
                    LENGTH(source) + 96
                ), 0) FROM ocr_observations""",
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
        private const val DATABASE_VERSION = 2
    }
}
