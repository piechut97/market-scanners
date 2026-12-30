package pl.albion.marketscanner.ocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

/** User-started, visible screen-capture session. OCR is throttled to at most once per second. */
class MarketCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val processing = AtomicBoolean(false)
    private var lastOcrAt = 0L
    private var lastFrameSignature = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Oczekiwanie na obraz ekranu"))
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null || resultCode == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            workerThread = HandlerThread("AlbionOcrWorker").also { it.start() }
            worker = Handler(workerThread!!.looper)
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            projection = (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
                .getMediaProjection(resultCode, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, worker)
            virtualDisplay = projection?.createVirtualDisplay(
                "AlbionMarketScannerCapture", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, worker
            )
            imageReader?.setOnImageAvailableListener({ reader -> onFrame(reader) }, worker)
            updateNotification("Skanowanie aktywne · OCR maks. 1 raz/s")
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_RUNNING, true).apply()
        } catch (e: Exception) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_STATUS, "Nie udało się rozpocząć przechwytywania: ${e.message}")
                .putBoolean(KEY_RUNNING, false).apply()
            stopSelf()
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastOcrAt < 1_000 || !processing.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastOcrAt = now
        val bitmap = try { imageToBitmap(image) } catch (_: Exception) { null } finally { image.close() }
        if (bitmap == null) { processing.set(false); return }
        // Cheap frame signature avoids OCR on visually identical frames.
        val signature = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) xor
            bitmap.getPixel(bitmap.width / 3, bitmap.height / 3) xor
            bitmap.getPixel((bitmap.width * 2) / 3, (bitmap.height * 2) / 3)
        if (signature == lastFrameSignature) {
            bitmap.recycle()
            processing.set(false)
            return
        }
        lastFrameSignature = signature
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val text = result.text.trim()
                if (text.isNotEmpty()) {
                    val numbers = Regex("(?<![A-Za-z])\\d[\\d ,.]{1,}(?![A-Za-z])")
                        .findAll(text).map { it.value.trim() }.distinct().toList()
                    OcrCaptureStore(this).use { it.insert(System.currentTimeMillis(), text, numbers) }
                    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                    prefs.edit()
                        .putLong(KEY_LAST_CAPTURE, System.currentTimeMillis())
                        .putString(KEY_LAST_TEXT, text.take(2_000))
                        .putInt(KEY_CAPTURE_COUNT, prefs.getInt(KEY_CAPTURE_COUNT, 0) + 1)
                        .putString(KEY_STATUS, "Odczytano tekst z ekranu; oczekuje na interpretację rynku")
                        .apply()
                }
            }
            .addOnFailureListener { error ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_STATUS, "Błąd OCR: ${error.message}").apply()
            }
            .addOnCompleteListener {
                bitmap.recycle()
                processing.set(false)
            }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = Intent(this, MarketCaptureService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 21, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Albion Market Scanner")
            .setContentText(message)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Zakończ skanowanie", pending)
            .build()
    }

    private fun updateNotification(message: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Sesja skanowania rynku", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onDestroy() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_RUNNING, false).apply()
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        workerThread?.quitSafely()
        recognizer.close()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "pl.albion.marketscanner.ocr.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val PREFS = "scanner"
        const val KEY_RUNNING = "ocr_running"
        const val KEY_STATUS = "ocr_status"
        const val KEY_LAST_CAPTURE = "ocr_last_capture"
        const val KEY_LAST_TEXT = "ocr_last_text"
        const val KEY_CAPTURE_COUNT = "ocr_capture_count"
        private const val CHANNEL = "ocr_capture_session"
        private const val NOTIFICATION_ID = 2102
    }
}
