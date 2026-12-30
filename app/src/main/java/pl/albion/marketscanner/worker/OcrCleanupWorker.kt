package pl.albion.marketscanner.worker

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import pl.albion.marketscanner.ocr.MarketCaptureService
import pl.albion.marketscanner.ocr.OcrCaptureStore

class OcrCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(
            MarketCaptureService.PREFS,
            Context.MODE_PRIVATE
        )

        // Never vacuum or trim the OCR database during an active capture session.
        if (prefs.getBoolean(MarketCaptureService.KEY_RUNNING, false)) {
            return Result.success()
        }

        return try {
            OcrCaptureStore(applicationContext).use { store ->
                store.cleanup(
                    retentionDays = 30,
                    maxSizeBytes = 100L * 1024L * 1024L
                )
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
