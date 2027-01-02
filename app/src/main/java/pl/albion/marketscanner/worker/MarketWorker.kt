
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