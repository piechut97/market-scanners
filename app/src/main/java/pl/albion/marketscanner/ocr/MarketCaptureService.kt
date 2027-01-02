
package pl.albion.marketscanner.ocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MarketCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null

    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDensity = 0
    private var captureRotation = -1

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val processing = AtomicBoolean(false)
    private val captureRequested = AtomicBoolean(false)
    private var overlayWindowManager: WindowManager? = null
    private var overlayView: TextView? = null

    // Powiększenie wycinka tabeli szczegółów.
    private val detailCropScale = 1.5f

    // Powiększenie osobnych wycinków cen na liście rynku.
    private val marketPriceCropScale = 4.0f

    private var lastOcrAt = 0L
    private var lastDiagnosticAt = 0L

    private var frameCount = 0L
    private var ocrAttempts = 0L
    private var emptyResults = 0L
    private var successfulResults = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Oczekiwanie na obraz ekranu")
        )

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0

        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(
                EXTRA_RESULT_DATA,
                Intent::class.java
            )
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (data == null || resultCode == 0) {
            setStatus("Brak zgody na przechwytywanie ekranu")
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, data)

        return START_NOT_STICKY
    }

    private fun startCapture(
        resultCode: Int,
        data: Intent
    ) {

        try {

            val wm = getSystemService(
                Context.WINDOW_SERVICE
            ) as WindowManager

            val metrics = DisplayMetrics()

            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)

            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            captureWidth = width
            captureHeight = height
            captureDensity = density
            captureRotation = wm.defaultDisplay.rotation

            workerThread = HandlerThread(
                "AlbionOcrWorker"
            ).also {
                it.start()
            }

            worker = Handler(workerThread!!.looper)

            imageReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                3
            )

            projection = (
                getSystemService(
                    Context.MEDIA_PROJECTION_SERVICE
                ) as MediaProjectionManager
            ).getMediaProjection(resultCode, data)
                ?: throw IllegalStateException(
                    "MediaProjection jest niedostępny"
                )

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    setStatus(
                        "System zatrzymał przechwytywanie obrazu"
                    )
                    stopSelf()
                }

                // Android 14+: callback dotyczy bezpośrednio przechwytywanej
                // aplikacji, a nie całego ekranu urządzenia.
                override fun onCapturedContentResize(
                    width: Int,
                    height: Int
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        worker?.post {
                            resizeCapturedContent(
                                width = width,
                                height = height,
                                density = captureDensity,
                                rotation = captureRotation
                            )
                        }
                    }
                }
            }

            projectionCallback = callback
            projection?.registerCallback(callback, worker)

            imageReader?.setOnImageAvailableListener(
                { reader ->
                    onFrame(reader)
                },
                worker
            )

            virtualDisplay = projection?.createVirtualDisplay(
                "AlbionMarketScannerCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                worker
            ) ?: throw IllegalStateException(
                "Nie udało się utworzyć VirtualDisplay"
            )
            // W stanie bezczynności nie przesyłamy ciągłych klatek do ImageReader.
            virtualDisplay?.setSurface(null)

            // Starszy Android nie udostępnia callbacka rozmiaru przechwytywanej
            // aplikacji, dlatego używamy nasłuchu ekranu jako fallback.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                registerDisplayListener()
            }

            getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RUNNING, true)
                .putLong(KEY_FRAME_COUNT, 0)
                .putLong(KEY_OCR_ATTEMPTS, 0)
                .putLong(KEY_EMPTY_RESULTS, 0)
                .putLong(KEY_SUCCESS_RESULTS, 0)
                .apply()

            setStatus(
                "Przechwytywanie uruchomione. Oczekiwanie na pierwszą klatkę."
            )

            createFloatingBubble()
            updateNotification("Gotowy · kliknij dymek, aby odczytać ekran")

        } catch (e: Exception) {

            setStatus(
                "Błąd uruchamiania przechwytywania: ${e.message}"
            )

            getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RUNNING, false)
                .apply()

            stopSelf()
        }
    }


    // =========================================================
    // OBSŁUGA ZMIANY ORIENTACJI / ROZMIARU EKRANU
    // =========================================================

    private fun registerDisplayListener() {
        val manager = getSystemService(
            Context.DISPLAY_SERVICE
        ) as DisplayManager

        displayManager = manager

        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                val defaultDisplayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    display?.displayId ?: 0
                } else {
                    @Suppress("DEPRECATION")
                    (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                        .defaultDisplay.displayId
                }

                if (displayId == defaultDisplayId) {
                    worker?.postDelayed(
                        { refreshCaptureDisplay() },
                        300
                    )
                }
            }
        }

        displayListener = listener
        manager.registerDisplayListener(listener, worker)
    }

    private fun refreshCaptureDisplay() {
        val wm = getSystemService(
            Context.WINDOW_SERVICE
        ) as WindowManager

        val metrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        resizeCapturedContent(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            density = metrics.densityDpi,
            rotation = wm.defaultDisplay.rotation
        )
    }

    /**
     * Zmienia powierzchnię VirtualDisplay po zmianie wymiarów przechwytywanej
     * zawartości. Nowy ImageReader jest podpinany przed zamknięciem starego,
     * aby nie pozostawić VirtualDisplay bez aktywnej powierzchni.
     */
    private fun resizeCapturedContent(
        width: Int,
        height: Int,
        density: Int,
        rotation: Int
    ) {
        val currentDisplay = virtualDisplay ?: return
        val oldReader = imageReader ?: return

        if (width <= 0 || height <= 0 || density <= 0) return

        if (
            width == captureWidth &&
            height == captureHeight &&
            density == captureDensity &&
            rotation == captureRotation
        ) {
            return
        }

        var newReader: ImageReader? = null

        try {
            newReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                3
            )

            newReader.setOnImageAvailableListener(
                { reader -> onFrame(reader) },
                worker
            )

            // Najpierw podpinamy nową powierzchnię, następnie aktualizujemy
            // rozmiar wirtualnego ekranu.
            currentDisplay.setSurface(if (captureRequested.get()) newReader.surface else null)
            currentDisplay.resize(width, height, density)

            imageReader = newReader
            captureWidth = width
            captureHeight = height
            captureDensity = density
            captureRotation = rotation

            oldReader.setOnImageAvailableListener(null, null)
            oldReader.close()

            setStatus(
                "Zaktualizowano przechwytywanie: ${width}x${height}, obrót ${rotation}"
            )
            updateNotification(
                "Skanowanie aktywne · ekran ${width}x${height}"
            )
        } catch (e: Exception) {
            newReader?.setOnImageAvailableListener(null, null)
            newReader?.close()
            setStatus(
                "Błąd aktualizacji rozmiaru przechwytywania: ${e.message}"
            )
        }
    }

    // =========================================================
    // GŁÓWNE PRZECHWYTYWANIE
    // =========================================================

    private fun onFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            setStatus("Błąd pobierania klatki: ${e.message}")
            null
        } ?: return

        // Klatki dostarczone poza żądaniem są zamykane bez konwersji i OCR.
        if (!captureRequested.compareAndSet(true, false) ||
            !processing.compareAndSet(false, true)
        ) {
            image.close()
            return
        }

        // Po odebraniu jednej klatki odłączamy powierzchnię.
        virtualDisplay?.setSurface(null)
        frameCount++
        ocrAttempts++

        val bitmap = try {
            imageToBitmap(image)
        } catch (e: Exception) {
            setStatus("Błąd konwersji obrazu: ${e.message}")
            null
        } finally {
            image.close()
        }

        if (bitmap == null) {
            processing.set(false)
            overlayView?.visibility = View.VISIBLE
            setStatus("Nie udało się pobrać obrazu. Kliknij dymek, aby spróbować ponownie.")
            return
        }

        val brightness = calculateBrightness(bitmap)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putLong(KEY_FRAME_COUNT, frameCount)
            .putLong(KEY_OCR_ATTEMPTS, ocrAttempts)
            .apply()

        val brightnessText = String.format(Locale.US, "%.1f", brightness)
        setStatus(
            (if (brightness < 8.0) "OBRAZ PRAWIE CZARNY" else "OBRAZ ODEBRANY") +
                " | jasność: $brightnessText | pojedynczy odczyt"
        )

        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { fullResult ->
                    val fullText = fullResult.text.trim()
                    val detailsCropRect = findDetailsCrop(fullResult, bitmap)
                    if (detailsCropRect != null) {
                        processDetailsCrop(
                            bitmap = bitmap,
                            cropRect = detailsCropRect,
                            fullResult = fullResult,
                            fullText = fullText,
                            brightnessText = brightnessText
                        )
                    } else {
                        processMarketListPriceCrop(
                            bitmap = bitmap,
                            fullResult = fullResult,
                            fullText = fullText
                        )
                    }
                }
                .addOnFailureListener { error ->
                    setStatus("Błąd ML Kit OCR: ${error.message}")
                    finishFrame(bitmap)
                }
        } catch (e: Exception) {
            setStatus("Błąd uruchomienia OCR: ${e.message}")
            finishFrame(bitmap)
        }
    }

    /**
     * Pływający przycisk nad Albionem. Jest ukrywany przed przechwyceniem,
     * aby nie zasłaniał cen i nie został rozpoznany przez OCR.
     */
    private fun createFloatingBubble() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !android.provider.Settings.canDrawOverlays(this)
        ) {
            setStatus("Brak zgody na wyświetlanie dymka nad innymi aplikacjami.")
            return
        }
        if (overlayView != null) return

        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bubble = TextView(this).apply {
                text = "S"
                textSize = 21f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                contentDescription = "Skanuj ekran Albion Market Scanner"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(42, 116, 210))
                    setStroke(2, Color.WHITE)
                }
                elevation = 12f
                setOnClickListener { requestSingleCapture() }
            }
            val size = (56 * resources.displayMetrics.density).toInt()
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    @Suppress("DEPRECATION")
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (12 * resources.displayMetrics.density).toInt()
                y = (220 * resources.displayMetrics.density).toInt()
            }
            wm.addView(bubble, params)
            overlayWindowManager = wm
            overlayView = bubble
        } catch (e: Exception) {
            setStatus("Nie udało się utworzyć dymka: ${e.message}")
        }
    }

    private fun requestSingleCapture() {
        if (processing.get() || captureRequested.get()) return
        val reader = imageReader
        val display = virtualDisplay
        if (reader == null || display == null) {
            setStatus("Przechwytywanie nie jest gotowe. Uruchom sesję ponownie.")
            return
        }

        overlayView?.visibility = View.GONE
        setStatus("Pobieranie pojedynczego obrazu…")
        worker?.postDelayed({
            if (processing.get()) {
                overlayView?.visibility = View.VISIBLE
                return@postDelayed
            }
            captureRequested.set(true)
            try {
                display.setSurface(reader.surface)
            } catch (e: Exception) {
                captureRequested.set(false)
                overlayView?.visibility = View.VISIBLE
                setStatus("Nie udało się wznowić obrazu: ${e.message}")
            }
        }, 180L)
    }

    // DODATKOWY OCR WYCINKA SZCZEGÓŁÓW PRZEDMIOTU
    // =========================================================

    private fun processDetailsCrop(
        bitmap: Bitmap,
        cropRect: android.graphics.Rect,
        fullResult: Text,
        fullText: String,
        brightnessText: String
    ) {

        var originalCrop: Bitmap? = null
        var scaledCrop: Bitmap? = null

        try {

            originalCrop = Bitmap.createBitmap(
                bitmap,
                cropRect.left,
                cropRect.top,
                cropRect.width(),
                cropRect.height()
            )

            scaledCrop = Bitmap.createScaledBitmap(
                originalCrop,
                (originalCrop.width * detailCropScale).toInt(),
                (originalCrop.height * detailCropScale).toInt(),
                true
            )

            if (originalCrop !== scaledCrop) {
                originalCrop.recycle()
                originalCrop = null
            }

            setStatus(
                "Szczegóły przedmiotu | dodatkowy OCR wycinka " +
                    "${scaledCrop.width}x${scaledCrop.height}"
            )

            recognizer.process(
                InputImage.fromBitmap(scaledCrop, 0)
            )
                .addOnSuccessListener { cropResult ->

                    val cropText = cropResult.text.trim()

                    val hasSell = cropText.contains(
                        "Sell Orders",
                        ignoreCase = true
                    )

                    val hasBuy = cropText.contains(
                        "Buy Orders",
                        ignoreCase = true
                    )

                    if (
                        cropText.isNotEmpty() &&
                        hasSell &&
                        hasBuy
                    ) {

                        val geometry = serializeGeometry(
                            result = cropResult,
                            offsetX = cropRect.left,
                            offsetY = cropRect.top,
                            scale = detailCropScale
                        )

                        val combinedText = buildString {
                            append(fullText)
                            append("\n")
                            append(cropText)
                        }

                        saveOcrResult(
                            text = combinedText,
                            geometry = geometry,
                            bitmap = bitmap
                        )

                        setStatus(
                            "OCR szczegółów OK | wycinek " +
                                "${cropRect.width()}x${cropRect.height()} | " +
                                "powiększenie ${detailCropScale}x"
                        )

                    } else {

                        setStatus(
                            "OCR wycinka nie rozpoznał obu tabel. " +
                                "Zapisuję pełny ekran."
                        )

                        saveOcrResult(
                            text = fullText,
                            geometry = serializeGeometry(fullResult),
                            bitmap = bitmap
                        )
                    }
                }
                .addOnFailureListener { error ->

                    setStatus(
                        "Błąd OCR wycinka: ${error.message}. " +
                            "Zapisuję pełny ekran."
                    )

                    saveOcrResult(
                        text = fullText,
                        geometry = serializeGeometry(fullResult),
                        bitmap = bitmap
                    )
                }
                .addOnCompleteListener {

                    scaledCrop?.let {
                        if (!it.isRecycled) {
                            it.recycle()
                        }
                    }

                    originalCrop?.let {
                        if (!it.isRecycled) {
                            it.recycle()
                        }
                    }

                    finishFrame(bitmap)
                }

        } catch (e: Exception) {

            scaledCrop?.let {
                if (!it.isRecycled) {
                    it.recycle()
                }
            }

            originalCrop?.let {
                if (!it.isRecycled) {
                    it.recycle()
                }
            }

            setStatus(
                "Błąd wycinania tabeli: ${e.message}. " +
                    "Zapisuję pełny ekran."
            )

            saveOcrResult(
                text = fullText,
                geometry = serializeGeometry(fullResult),
                bitmap = bitmap
            )

            finishFrame(bitmap)
        }
    }

    // =========================================================
    // OSOBNY OCR KAŻDEGO WIERSZA CEN NA LIŚCIE RYNKU
    // =========================================================

    private fun processMarketListPriceCrop(
        bitmap: Bitmap,
        fullResult: Text,
        fullText: String
    ) {
        val header = fullResult.textBlocks
            .flatMap { it.lines }
            .firstOrNull {
                it.text.contains("Price", true) &&
                    it.text.contains("Lowest", true)
            }

        val headerBox = header?.boundingBox

        if (headerBox == null) {
            setStatus("Lista rynku | nie znaleziono nagłówka cen")
            saveOcrResult(
                text = fullText,
                geometry = serializeGeometry(fullResult),
                bitmap = bitmap
            )
            finishFrame(bitmap)
            return
        }

        val rowAnchors = fullResult.textBlocks
            .flatMap { it.lines }
            .filter {
                it.text.trim().equals("Buy", ignoreCase = true) &&
                    it.boundingBox != null &&
                    it.boundingBox!!.centerY() > headerBox.bottom
            }
            .mapNotNull { it.boundingBox }
            .sortedBy { it.centerY() }
            .fold(mutableListOf<android.graphics.Rect>()) { result, box ->
                if (
                    result.isEmpty() ||
                    kotlin.math.abs(
                        result.last().centerY() - box.centerY()
                    ) > 25
                ) {
                    result.add(android.graphics.Rect(box))
                }
                result
            }

        if (rowAnchors.isEmpty()) {
            setStatus("Lista rynku | nie znaleziono wierszy Buy")
            saveOcrResult(
                text = fullText,
                geometry = serializeGeometry(fullResult),
                bitmap = bitmap
            )
            finishFrame(bitmap)
            return
        }

        // Zachowujemy pełną szerokość kolumny cen. Nie przycinamy jej
        // do szerokości pojedynczej cyfry, ponieważ ceny mogą mieć
        // wiele cyfr i separatory tysięcy, np. 8,699,997.
        val cropLeft = (headerBox.left + 15).coerceAtLeast(0)
        val cropRight = (headerBox.right + 80).coerceAtMost(bitmap.width)

        if (cropRight <= cropLeft) {
            saveOcrResult(
                text = fullText,
                geometry = serializeGeometry(fullResult),
                bitmap = bitmap
            )
            finishFrame(bitmap)
            return
        }

        var combinedGeometry = serializeGeometry(fullResult)
        val additionalTexts = mutableListOf<String>()

        setStatus(
            "Lista rynku | porównanie 3 wariantów OCR cen | " +
                "wiersze: " + rowAnchors.size
        )

        fun processRow(index: Int) {
            if (index >= rowAnchors.size) {
                val combinedText = buildString {
                    append(fullText)
                    additionalTexts.forEach { line ->
                        if (line.isNotBlank()) {
                            append("\n")
                            append(line)
                        }
                    }
                }

                saveOcrResult(
                    text = combinedText,
                    geometry = combinedGeometry,
                    bitmap = bitmap
                )

                setStatus(
                    "Lista rynku | zakończono porównanie OCR | " +
                        "wiersze: " + rowAnchors.size
                )
                finishFrame(bitmap)
                return
            }

            val centerY = rowAnchors[index].centerY()
            val cropRect = android.graphics.Rect(
                cropLeft,
                (centerY - 55).coerceAtLeast(0),
                cropRight,
                (centerY + 55).coerceAtMost(bitmap.height)
            )

            if (cropRect.width() < 30 || cropRect.height() < 20) {
                additionalTexts.add(
                    "WIERSZ " + (index + 1) +
                        " KONTRAST: pominięty — zbyt mały wycinek"
                )
                processRow(index + 1)
                return
            }

            var sourceCrop: Bitmap? = null
            var enlargedCrop: Bitmap? = null
            var contrastCrop: Bitmap? = null
            var thresholdCrop: Bitmap? = null

            try {
                sourceCrop = Bitmap.createBitmap(
                    bitmap,
                    cropRect.left,
                    cropRect.top,
                    cropRect.width(),
                    cropRect.height()
                )

                enlargedCrop = Bitmap.createScaledBitmap(
                    sourceCrop,
                    sourceCrop.width.times(marketPriceCropScale).toInt(),
                    sourceCrop.height.times(marketPriceCropScale).toInt(),
                    true
                )

                if (sourceCrop !== enlargedCrop) {
                    sourceCrop.recycle()
                    sourceCrop = null
                }

                contrastCrop = createHighContrastBitmap(enlargedCrop!!)
                thresholdCrop = createOtsuBitmap(enlargedCrop!!)

                val variants = listOf(
                    enlargedCrop!!,
                    contrastCrop!!,
                    thresholdCrop!!
                )
                val variantNames = listOf("ORYGINAL", "KONTRAST", "PROGOWANIE")

                val variantTexts = MutableList(3) { "" }
                val variantGeometries = arrayOfNulls<String>(3)

                fun runVariant(variantIndex: Int) {
                    if (variantIndex >= variants.size) {
                        val candidates = variantTexts.map {
                            extractPriceDigits(it)
                        }

                        val validCandidates = candidates.filter { it.isNotBlank() }
                        val majority = validCandidates
                            .groupingBy { it }
                            .eachCount()
                            .entries
                            .filter { it.value >= 2 }
                            .maxByOrNull { it.value }
                            ?.key

                        // Przy zgodności co najmniej dwóch wariantów
                        // wybieramy geometrię wariantu potwierdzającego
                        // wspólną cenę. Bez większości zachowujemy dotychczasowy
                        // wariant kontrastowy, który dobrze radził sobie
                        // z dużymi cenami w dotychczasowych próbkach.
                        val selectedIndex = if (majority != null) {
                            candidates.indexOfFirst { it == majority }
                        } else if (variantTexts[1].isNotBlank()) {
                            1
                        } else if (variantTexts[0].isNotBlank()) {
                            0
                        } else {
                            2
                        }

                        val selectedText = variantTexts[selectedIndex].ifBlank {
                            "(brak odczytu)"
                        }

                        val selectedGeometry = variantGeometries[selectedIndex]
                        if (selectedGeometry != null) {
                            combinedGeometry = mergeOcrGeometries(
                                primaryJson = combinedGeometry,
                                additionalJson = selectedGeometry
                            )
                        }

                        val agreementText = when {
                            majority != null -> {
                                val count = candidates.count { it == majority }
                                "zgodność " + count + "/3"
                            }
                            validCandidates.isEmpty() -> "brak poprawnego odczytu"
                            else -> "brak zgodności — użyto wariantu zapasowego"
                        }

                        val variantSummary = candidates.mapIndexed { i, candidate ->
                            variantNames[i] + "=" + candidate.ifBlank { "?" }
                        }.joinToString(" | ")

                        additionalTexts.add(
                            "WIERSZ " + (index + 1) + " KONTRAST: " + selectedText
                        )
                        additionalTexts.add(
                            "WIERSZ " + (index + 1) +
                                " DIAGNOSTYKA: " + agreementText +
                                " | " + variantSummary
                        )

                        variants.forEachIndexed { i, variant ->
                            if (variant !== enlargedCrop &&
                                variant !== contrastCrop &&
                                variant !== thresholdCrop &&
                                !variant.isRecycled
                            ) {
                                variant.recycle()
                            }
                        }

                        thresholdCrop?.let {
                            if (!it.isRecycled) it.recycle()
                        }
                        contrastCrop?.let {
                            if (!it.isRecycled) it.recycle()
                        }
                        enlargedCrop?.let {
                            if (!it.isRecycled) it.recycle()
                        }
                        sourceCrop?.let {
                            if (!it.isRecycled) it.recycle()
                        }

                        processRow(index + 1)
                        return
                    }

                    setStatus(
                        "OCR cen | wiersz " + (index + 1) + "/" +
                            rowAnchors.size + " | " + variantNames[variantIndex]
                    )

                    recognizer.process(
                        InputImage.fromBitmap(variants[variantIndex], 0)
                    )
                        .addOnSuccessListener { result ->
                            variantTexts[variantIndex] = result.text.trim()
                            if (result.text.isNotBlank()) {
                                variantGeometries[variantIndex] = serializeGeometry(
                                    result = result,
                                    offsetX = cropRect.left,
                                    offsetY = cropRect.top,
                                    scale = marketPriceCropScale
                                )
                            }
                        }
                        .addOnFailureListener {
                            variantTexts[variantIndex] = ""
                        }
                        .addOnCompleteListener {
                            runVariant(variantIndex + 1)
                        }
                }

                runVariant(0)
            } catch (e: Exception) {
                thresholdCrop?.let {
                    if (!it.isRecycled) it.recycle()
                }
                contrastCrop?.let {
                    if (!it.isRecycled) it.recycle()
                }
                enlargedCrop?.let {
                    if (!it.isRecycled) it.recycle()
                }
                sourceCrop?.let {
                    if (!it.isRecycled) it.recycle()
                }

                additionalTexts.add(
                    "WIERSZ " + (index + 1) + " KONTRAST BLAD: " +
                        (e.message ?: "nieznany błąd")
                )
                processRow(index + 1)
            }
        }

        processRow(0)
    }

    /**
     * Zwraca samą wartość liczbową odczytaną z wycinka ceny.
     * Usuwa separatory, ale zachowuje wszystkie cyfry, także w dużych cenach.
     */
    private fun extractPriceDigits(text: String): String {
        // Nie wycinamy cyfr z tekstu typu "E6", ponieważ litera może
        // pochodzić z ikony srebra i oznaczać błędny odczyt całego pola.
        // Akceptujemy wyłącznie samą liczbę z separatorami tysięcy.
        val normalized = text
            .trim()
            .replace("\n", "")
            .replace(" ", "")
            .replace(",", "")
            .replace(".", "")

        if (!Regex("^\\d{1,12}$").matches(normalized)) {
            return ""
        }

        return normalized
    }

    /**
     * Globalne progowanie Otsu. Tworzy trzeci wariant obrazu do porównania
     * z oryginałem po powiększeniu i dotychczasowym kontrastem.
     */
    private fun createOtsuBitmap(source: Bitmap): Bitmap {
        val pixels = IntArray(source.width.times(source.height))
        source.getPixels(
            pixels,
            0,
            source.width,
            0,
            0,
            source.width,
            source.height
        )

        val histogram = IntArray(256)
        val grayValues = IntArray(pixels.size)

        for (i in pixels.indices) {
            val pixel = pixels[i]
            val gray = (
                0.299 * Color.red(pixel) +
                    0.587 * Color.green(pixel) +
                    0.114 * Color.blue(pixel)
                ).toInt().coerceIn(0, 255)
            grayValues[i] = gray
            histogram[gray]++
        }

        var totalSum = 0.0
        for (i in histogram.indices) {
            totalSum += i.toDouble().times(histogram[i])
        }

        var backgroundWeight = 0.0
        var backgroundSum = 0.0
        var maximumVariance = -1.0
        var threshold = 128

        for (i in histogram.indices) {
            backgroundWeight += histogram[i]
            if (backgroundWeight <= 0.0) continue

            val foregroundWeight = pixels.size - backgroundWeight
            if (foregroundWeight <= 0.0) break

            backgroundSum += i.toDouble().times(histogram[i])

            val backgroundMean = backgroundSum / backgroundWeight
            val foregroundMean =
                (totalSum - backgroundSum) / foregroundWeight

            val difference = backgroundMean - foregroundMean
            val variance = backgroundWeight *
                foregroundWeight *
                difference *
                difference

            if (variance > maximumVariance) {
                maximumVariance = variance
                threshold = i
            }
        }

        for (i in pixels.indices) {
            val value = if (grayValues[i] <= threshold) 0 else 255
            pixels[i] = Color.rgb(value, value, value)
        }

        return Bitmap.createBitmap(
            source.width,
            source.height,
            Bitmap.Config.ARGB_8888
        ).also {
            it.setPixels(
                pixels,
                0,
                source.width,
                0,
                0,
                source.width,
                source.height
            )
        }
    }

    /**
     * Dotychczasowy wariant kontrastowy pozostaje bez zmian,
     * aby nie pogorszyć rozpoznawania dużych cen.
     */
    private fun createHighContrastBitmap(source: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(
            source.width,
            source.height,
            Bitmap.Config.ARGB_8888
        )

        val pixels = IntArray(source.width.times(source.height))
        source.getPixels(
            pixels,
            0,
            source.width,
            0,
            0,
            source.width,
            source.height
        )

        for (i in pixels.indices) {
            val pixel = pixels[i]
            val luminance = (
                0.299 * Color.red(pixel) +
                    0.587 * Color.green(pixel) +
                    0.114 * Color.blue(pixel)
                ).toInt()

            val contrasted = (
                (luminance - 128).times(1.8) + 128
                ).toInt().coerceIn(0, 255)

            pixels[i] = Color.rgb(
                contrasted,
                contrasted,
                contrasted
            )
        }

        result.setPixels(
            pixels,
            0,
            source.width,
            0,
            0,
            source.width,
            source.height
        )

        return result
    }

    // =========================================================
    // ŁĄCZENIE GEOMETRII DWÓCH PRZEBIEGÓW OCR
    // =========================================================

    private fun mergeOcrGeometries(
        primaryJson: String,
        additionalJson: String
    ): String {

        val primary = JSONObject(primaryJson)
        val additional = JSONObject(additionalJson)

        val primaryBlocks = primary.optJSONArray("blocks")
            ?: JSONArray()

        val additionalBlocks = additional.optJSONArray("blocks")
            ?: JSONArray()

        val primaryLines = primary.optJSONArray("lines")
            ?: JSONArray()

        val additionalLines = additional.optJSONArray("lines")
            ?: JSONArray()

        val blockOffset = primaryBlocks.length()

        // Dodajemy bloki z dodatkowego OCR.
        for (i in 0 until additionalBlocks.length()) {

            val block = additionalBlocks.optJSONObject(i)
                ?: continue

            block.put(
                "index",
                blockOffset + i
            )

            primaryBlocks.put(block)
        }

        // Dodajemy linie z dodatkowego OCR.
        // Przesuwamy blockIndex, aby wskazywał
        // prawidłowy blok w połączonej geometrii.

        for (i in 0 until additionalLines.length()) {

            val line = additionalLines.optJSONObject(i)
                ?: continue

            line.put(
                "blockIndex",
                line.optInt("blockIndex") + blockOffset
            )

            primaryLines.put(line)
        }

        return JSONObject()
            .put("coordinateSystem", "source_bitmap_pixels")
            .put(
                "blockCount",
                primary.optInt("blockCount") +
                    additional.optInt("blockCount")
            )
            .put(
                "lineCount",
                primary.optInt("lineCount") +
                    additional.optInt("lineCount")
            )
            .put(
                "elementCount",
                primary.optInt("elementCount") +
                    additional.optInt("elementCount")
            )
            .put(
                "emptyTextCount",
                primary.optInt("emptyTextCount") +
                    additional.optInt("emptyTextCount")
            )
            .put(
                "missingBoxCount",
                primary.optInt("missingBoxCount") +
                    additional.optInt("missingBoxCount")
            )
            .put("blocks", primaryBlocks)
            .put("lines", primaryLines)
            .toString()
    }

    // =========================================================
    // WYZNACZANIE OBSZARU TABEL SZCZEGÓŁÓW
    // =========================================================

    private fun findDetailsCrop(
        result: Text,
        bitmap: Bitmap
    ): android.graphics.Rect? {

        val allLines = result.textBlocks.flatMap {
            it.lines
        }

        val sellHeader = allLines.firstOrNull {
            it.text.contains("Sell Orders", true)
        }

        val buyHeader = allLines.firstOrNull {
            it.text.contains("Buy Orders", true)
        }

        if (sellHeader == null || buyHeader == null) {
            return null
        }

        val sellBox = sellHeader.boundingBox ?: return null
        val buyBox = buyHeader.boundingBox ?: return null

        val headerTop = minOf(
            sellBox.top,
            buyBox.top
        )

        val headerBottom = maxOf(
            sellBox.bottom,
            buyBox.bottom
        )

        val top = (headerTop - 20).coerceAtLeast(0)

        val bottom = (
            headerBottom + bitmap.height * 0.45f
        ).toInt().coerceAtMost(bitmap.height)

        if (bottom <= top + 100) {
            return null
        }

        return android.graphics.Rect(
            0,
            top,
            bitmap.width,
            bottom
        )
    }

    // =========================================================
    // ZAPIS WYNIKU OCR
    // =========================================================

    private fun saveOcrResult(
        text: String,
        geometry: String,
        bitmap: Bitmap
    ) {

        if (text.isBlank()) {

            emptyResults++

            getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putLong(
                    KEY_EMPTY_RESULTS,
                    emptyResults
                )
                .apply()

            return
        }

        successfulResults++

        val numbers = Regex(
            "(?<![A-Za-z])\\d[\\d ,.]{1,}(?![A-Za-z])"
        )
            .findAll(text)
            .map { it.value.trim() }
            .distinct()
            .toList()

        try {

            OcrCaptureStore(this).use {

                it.insert(
                    capturedAt = System.currentTimeMillis(),
                    rawText = text,
                    candidates = numbers,
                    screenWidth = bitmap.width,
                    screenHeight = bitmap.height,
                    geometryJson = geometry
                )
            }

            val prefs = getSharedPreferences(
                PREFS,
                MODE_PRIVATE
            )

            prefs.edit()
                .putLong(
                    KEY_LAST_CAPTURE,
                    System.currentTimeMillis()
                )
                .putString(
                    KEY_LAST_TEXT,
                    text.take(2_000)
                )
                .putInt(
                    KEY_CAPTURE_COUNT,
                    prefs.getInt(
                        KEY_CAPTURE_COUNT,
                        0
                    ) + 1
                )
                .putLong(
                    KEY_SUCCESS_RESULTS,
                    successfulResults
                )
                .putString(
                    KEY_STATUS,
                    "OCR OK | ${bitmap.width}x${bitmap.height} | " +
                        "odczyty: $successfulResults"
                )
                .apply()

        } catch (e: Exception) {

            setStatus(
                "OCR rozpoznał tekst, ale zapis nie powiódł się: " +
                    e.message
            )
        }
    }

    // =========================================================
    // ZAKOŃCZENIE PRZETWARZANIA KLATKI
    // =========================================================

    private fun finishFrame(bitmap: Bitmap) {

        if (!bitmap.isRecycled) {
            bitmap.recycle()
        }

        processing.set(false)
        overlayView?.visibility = View.VISIBLE
    }

    // =========================================================
    // ZAPIS GEOMETRII OCR
    // =========================================================

    private fun serializeGeometry(
        result: Text,
        offsetX: Int = 0,
        offsetY: Int = 0,
        scale: Float = 1f
    ): String {

        val blocksArray = JSONArray()
        val allLinesArray = JSONArray()

        var totalLines = 0
        var totalElements = 0
        var emptyTexts = 0
        var missingBoxes = 0

        result.textBlocks.forEachIndexed { blockIndex, block ->

            if (block.text.isBlank()) emptyTexts++
            if (block.boundingBox == null) missingBoxes++

            val blockObject = JSONObject()
                .put("index", blockIndex)
                .put("text", block.text)
                .put(
                    "box",
                    rectJson(
                        block.boundingBox,
                        offsetX,
                        offsetY,
                        scale
                    )
                )

            val linesArray = JSONArray()

            block.lines.forEachIndexed { lineIndex, line ->

                totalLines++

                if (line.text.isBlank()) emptyTexts++
                if (line.boundingBox == null) missingBoxes++

                val lineObject = JSONObject()
                    .put("index", lineIndex)
                    .put("text", line.text)
                    .put(
                        "box",
                        rectJson(
                            line.boundingBox,
                            offsetX,
                            offsetY,
                            scale
                        )
                    )

                val elementsArray = JSONArray()

                line.elements.forEachIndexed { elementIndex, element ->

                    totalElements++

                    if (element.text.isBlank()) emptyTexts++
                    if (element.boundingBox == null) missingBoxes++

                    elementsArray.put(
                        JSONObject()
                            .put("index", elementIndex)
                            .put("text", element.text)
                            .put(
                                "box",
                                rectJson(
                                    element.boundingBox,
                                    offsetX,
                                    offsetY,
                                    scale
                                )
                            )
                    )
                }

                lineObject.put("elements", elementsArray)
                linesArray.put(lineObject)

                allLinesArray.put(
                    JSONObject()
                        .put("blockIndex", blockIndex)
                        .put("lineIndex", lineIndex)
                        .put("text", line.text)
                        .put(
                            "box",
                            rectJson(
                                line.boundingBox,
                                offsetX,
                                offsetY,
                                scale
                            )
                        )
                )
            }

            blockObject.put("lines", linesArray)
            blocksArray.put(blockObject)
        }

        return JSONObject()
            .put("coordinateSystem", "source_bitmap_pixels")
            .put("blockCount", result.textBlocks.size)
            .put("lineCount", totalLines)
            .put("elementCount", totalElements)
            .put("emptyTextCount", emptyTexts)
            .put("missingBoxCount", missingBoxes)
            .put("blocks", blocksArray)
            .put("lines", allLinesArray)
            .toString()
    }

    private fun rectJson(
        rect: android.graphics.Rect?,
        offsetX: Int = 0,
        offsetY: Int = 0,
        scale: Float = 1f
    ): JSONObject {

        if (rect == null) {
            return JSONObject()
        }

        val safeScale = if (scale > 0f) scale else 1f

        val left = offsetX + rect.left / safeScale
        val top = offsetY + rect.top / safeScale
        val right = offsetX + rect.right / safeScale
        val bottom = offsetY + rect.bottom / safeScale

        return JSONObject()
            .put("left", left)
            .put("top", top)
            .put("right", right)
            .put("bottom", bottom)
            .put("width", right - left)
            .put("height", bottom - top)
    }

    // =========================================================
    // JASNOŚĆ OBRAZU
    // =========================================================

    private fun calculateBrightness(
        bitmap: Bitmap
    ): Double {

        var total = 0.0
        var samples = 0

        for (y in 0 until 8) {
            for (x in 0 until 8) {

                val px = (
                    (x + 0.5) * bitmap.width / 8
                ).toInt().coerceIn(0, bitmap.width - 1)

                val py = (
                    (y + 0.5) * bitmap.height / 8
                ).toInt().coerceIn(0, bitmap.height - 1)

                val color = bitmap.getPixel(px, py)

                val luminance =
                    0.299 * Color.red(color) +
                    0.587 * Color.green(color) +
                    0.114 * Color.blue(color)

                total += luminance
                samples++
            }
        }

        return if (samples > 0) total / samples else 0.0
    }

    // =========================================================
    // KONWERSJA OBRAZU
    // =========================================================

    private fun imageToBitmap(
        image: Image
    ): Bitmap {

        val plane = image.planes[0]

        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val rowPadding =
            rowStride - pixelStride * image.width

        val paddedWidth =
            image.width + rowPadding / pixelStride

        val padded = Bitmap.createBitmap(
            paddedWidth,
            image.height,
            Bitmap.Config.ARGB_8888
        )

        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)

        if (paddedWidth == image.width) {
            return padded
        }

        val cropped = Bitmap.createBitmap(
            padded,
            0,
            0,
            image.width,
            image.height
        )

        padded.recycle()

        return cropped
    }

    // =========================================================
    // STATUS
    // =========================================================

    private fun setStatus(message: String) {

        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_STATUS, message)
            .apply()
    }

    // =========================================================
    // POWIADOMIENIE
    // =========================================================

    private fun buildNotification(
        message: String
    ): Notification {

        val stopIntent = Intent(
            this,
            MarketCaptureService::class.java
        ).setAction(ACTION_STOP)

        val pending = PendingIntent.getService(
            this,
            21,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(
            this,
            CHANNEL
        )
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Albion Market Scanner")
            .setContentText(message)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Zakończ skanowanie",
                pending
            )
            .build()
    }

    private fun updateNotification(
        message: String
    ) {

        val manager = getSystemService(
            NOTIFICATION_SERVICE
        ) as NotificationManager

        manager.notify(
            NOTIFICATION_ID,
            buildNotification(message)
        )
    }

    private fun createChannel() {

        if (Build.VERSION.SDK_INT >= 26) {

            val manager = getSystemService(
                NOTIFICATION_SERVICE
            ) as NotificationManager

            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "Sesja skanowania rynku",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    // =========================================================
    // ZAMYKANIE USŁUGI
    // =========================================================

    override fun onDestroy() {

        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RUNNING, false)
            .apply()

        displayListener?.let { listener ->
            displayManager?.unregisterDisplayListener(listener)
        }
        displayListener = null
        displayManager = null

        projectionCallback?.let { callback ->
            projection?.unregisterCallback(callback)
        }
        projectionCallback = null

        imageReader?.setOnImageAvailableListener(null, null)

        overlayView?.let { view ->
            try { overlayWindowManager?.removeView(view) } catch (_: Exception) { }
        }
        overlayView = null
        overlayWindowManager = null
        captureRequested.set(false)

        virtualDisplay?.release()
        imageReader?.close()

        projection?.stop()

        workerThread?.quitSafely()

        recognizer.close()

        super.onDestroy()
    }

    companion object {

        const val ACTION_STOP =
            "pl.albion.marketscanner.ocr.STOP"

        const val EXTRA_RESULT_CODE =
            "projection_result_code"

        const val EXTRA_RESULT_DATA =
            "projection_result_data"

        const val PREFS = "scanner"

        const val KEY_RUNNING = "ocr_running"
        const val KEY_STATUS = "ocr_status"
        const val KEY_LAST_CAPTURE = "ocr_last_capture"
        const val KEY_LAST_TEXT = "ocr_last_text"
        const val KEY_CAPTURE_COUNT = "ocr_capture_count"

        const val KEY_FRAME_COUNT = "ocr_frame_count"
        const val KEY_OCR_ATTEMPTS = "ocr_attempts"
        const val KEY_EMPTY_RESULTS = "ocr_empty_results"
        const val KEY_SUCCESS_RESULTS = "ocr_success_results"

        private const val CHANNEL = "ocr_capture_session"
        private const val NOTIFICATION_ID = 2102
    }
}
