package pl.albion.marketscanner.ocr

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** Stores raw OCR observations. Semantic market parsing is deliberately a separate stage. */
class OcrCaptureStore(context: Context) : SQLiteOpenHelper(context, "market_ocr.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE ocr_observations (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            captured_at INTEGER NOT NULL,
            source TEXT NOT NULL,
            raw_text TEXT NOT NULL,
            numeric_candidates TEXT NOT NULL
        )""".trimIndent())
        db.execSQL("CREATE INDEX idx_ocr_observations_time ON ocr_observations(captured_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(capturedAt: Long, rawText: String, candidates: List<String>) {
        val values = android.content.ContentValues().apply {
            put("captured_at", capturedAt)
            put("source", "android_mediaprojection")
            put("raw_text", rawText)
            put("numeric_candidates", JSONArray(candidates).toString())
        }
        writableDatabase.insert("ocr_observations", null, values)
    }
}
