
package pl.albion.marketscanner

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import pl.albion.marketscanner.ocr.MarketCaptureService
import pl.albion.marketscanner.ocr.OcrCaptureStore
import pl.albion.marketscanner.ocr.OcrRecord
import pl.albion.marketscanner.ocr.MarketOfferRecord
import pl.albion.marketscanner.worker.OcrCleanupWorker
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.work.*
import pl.albion.marketscanner.data.MarketScanner
import pl.albion.marketscanner.worker.MarketWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import pl.albion.marketscanner.parser.MarketOcrParser

class MainActivity : ComponentActivity() {

    private val capturePermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data

            if (result.resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, MarketCaptureService::class.java).apply {
                    putExtra(MarketCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(MarketCaptureService.EXTRA_RESULT_DATA, data)
                }

                ContextCompat.startForegroundService(this, serviceIntent)
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        scheduleEconomyScan()
        scheduleOcrCleanup()

        setContent {
            AlbionApp(
                onScan = { runNow() },
                onStartOcr = { startOcrCapture() },
                onStopOcr = { stopOcrCapture() }
            )
        }
    }

    private fun scheduleEconomyScan() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = PeriodicWorkRequestBuilder<MarketWorker>(
            30,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                15,
                TimeUnit.MINUTES
            )
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "albion_market_scan",
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    private fun scheduleOcrCleanup() {
        val request = PeriodicWorkRequestBuilder<OcrCleanupWorker>(
            1,
            TimeUnit.DAYS
        )
            .setInitialDelay(1, TimeUnit.DAYS)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "albion_ocr_cleanup",
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    private fun startOcrCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.canDrawOverlays(this)
        ) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        val manager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermission.launch(manager.createScreenCaptureIntent())
    }

    private fun stopOcrCapture() {
        startService(
            Intent(this, MarketCaptureService::class.java)
                .setAction(MarketCaptureService.ACTION_STOP)
        )
    }

    private fun runNow() {
        val request = OneTimeWorkRequestBuilder<MarketWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        WorkManager.getInstance(this).enqueue(request)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlbionApp(
    onScan: () -> Unit,
    onStartOcr: () -> Unit,
    onStopOcr: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }

    val context = LocalContext.current
    val prefs = remember(refresh) {
        context.getSharedPreferences("scanner", 0)
    }

    val lastScan = prefs.getLong("last_scan", 0L)
    val status = prefs.getString(
        "last_status",
        "Jeszcze nie wykonano skanowania"
    ) ?: "Brak statusu"

    val count = prefs.getInt("opportunity_count", 0)

    val best = prefs.getString(
        "best_opportunity",
        "Wykonaj pierwszy skan, aby zobaczyć wyniki."
    ) ?: "Brak danych"

    val time = if (lastScan > 0) {
        SimpleDateFormat(
            "dd.MM HH:mm",
            Locale.getDefault()
        ).format(Date(lastScan))
    } else {
        "—"
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                "Albion Market Scanner",
                                fontWeight = FontWeight.Bold
                            )

                            Text(
                                "Europe · tryb oszczędny",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { refresh++ }) {
                            Icon(Icons.Default.Refresh, "Odśwież")
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = { Icon(Icons.Default.Dashboard, null) },
                        label = { Text("Start") }
                    )

                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = { Icon(Icons.Default.TrendingUp, null) },
                        label = { Text("Flipy") }
                    )

                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        icon = { Icon(Icons.Default.LocalShipping, null) },
                        label = { Text("Transport") }
                    )

                    NavigationBarItem(
                        selected = tab == 3,
                        onClick = { tab = 3 },
                        icon = { Icon(Icons.Default.Factory, null) },
                        label = { Text("Crafting") }
                    )

                    NavigationBarItem(
                        selected = tab == 4,
                        onClick = { tab = 4 },
                        icon = { Icon(Icons.Default.History, null) },
                        label = { Text("Historia OCR") }
                    )

                    NavigationBarItem(
                        selected = tab == 5,
                        onClick = { tab = 5 },
                        icon = { Icon(Icons.Default.Settings, null) },
                        label = { Text("Ustawienia") }
                    )
                }
            }
        ) { padding ->

            when (tab) {
                0 -> HomeScreen(
                    Modifier.padding(padding),
                    status,
                    count,
                    time,
                    best,
                    onScan,
                    onStartOcr,
                    onStopOcr
                )

                1 -> FlipsScreen(
                    Modifier.padding(padding),
                    refresh
                )

                2 -> InfoScreen(
                    Modifier.padding(padding),
                    "Transport",
                    "Porównanie miast obejmuje Bridgewatch, Martlock, Caerleon i Black Market. Wersja 0.1 pokazuje szacowany wynik na sztukę; przed transportem uwzględnij wagę, pojemność i ryzyko trasy."
                )

                3 -> InfoScreen(
                    Modifier.padding(padding),
                    "Crafting",
                    "Moduł produkcji jest przygotowany jako kolejny etap. Nie pokazujemy fikcyjnych receptur ani kosztów: trzeba dodać sprawdzony katalog receptur, premie miast, opłaty stacji i focus."
                )

                4 -> OcrDataScreen(
                    Modifier.padding(padding),
                    refresh
                )

                else -> SettingsScreen(Modifier.padding(padding))
            }
        }
    }
}

@Composable
private fun FlipsScreen(
    modifier: Modifier,
    refreshKey: Int
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<MarketScanner.ScanResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var lastUpdated by remember { mutableStateOf<Long?>(null) }

    fun runScan() {
        if (loading) return
        scope.launch {
            loading = true
            error = null
            try {
                val scanResult = withContext(Dispatchers.IO) {
                    val names = OcrCaptureStore(context).use { it.getDistinctMarketItemNames() }
                    MarketScanner(context).scan(names)
                }
                result = scanResult
                lastUpdated = System.currentTimeMillis()
                context.getSharedPreferences("scanner", 0).edit()
                    .putString("last_status", scanResult.message)
                    .putLong("last_scan", lastUpdated ?: System.currentTimeMillis())
                    .putInt("opportunity_count", scanResult.opportunities.size)
                    .putString(
                        "best_opportunity",
                        scanResult.opportunities.firstOrNull()?.let {
                            "${it.item} | ${it.from} → ${it.to} | koszt ${it.buyPrice} s | sprzedaż ${it.sellPrice} s | netto ~${it.net} s/szt. | ROI ${(it.roi * 100).toInt()}%"
                        } ?: "Brak okazji spełniających filtry"
                    ).apply()
            } catch (e: Exception) {
                error = e.message ?: "Nieznany błąd skanowania"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(refreshKey) {
        runScan()
    }

    fun silver(value: Long?): String =
        value?.let { "%,d s".format(Locale.US, it).replace(',', ' ') } ?: "—"

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Flipy BW ↔ ML", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Bridgewatch ⇄ Martlock · Europe", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = { runScan() }, enabled = !loading) {
                if (loading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null)
                }
                Spacer(Modifier.width(6.dp))
                Text(if (loading) "Skanuję" else "Skanuj")
            }
        }

        Card {
            Column(
                Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Zasada wyceny", fontWeight = FontWeight.Bold)
                Text("Zakup: najniższa Sell Order w mieście źródłowym. Sprzedaż: najwyższa Buy Order w mieście docelowym.")
                Text("AODP jest źródłem bazowym. OCR zastępuje osobną cenę Sell lub Buy tylko wtedy, gdy jest nowszy albo AODP nie ma tej ceny.")
                Text("Prowizja sprzedaży: 8% · minimalny ROI: 10% · minimalny zysk netto: 10 000 s/szt.")
                Text("Dane starsze niż 2 godziny nie są używane do okazji.", style = MaterialTheme.typography.bodySmall)
            }
        }

        error?.let {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text("Błąd skanowania: $it", Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        result?.let { data ->
            Card {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text("Status danych", fontWeight = FontWeight.Bold)
                    Text(data.message, style = MaterialTheme.typography.bodySmall)
                    Text("Sprawdzone kombinacje przedmiot/miasto: ${data.checked}")
                    Text("Rekordy z co najmniej jedną świeżą ceną: ${data.freshQuotes}")
                    Text("Dopasowane nazwy OCR: ${data.matchedOcrNames}")
                    lastUpdated?.let {
                        Text(
                            "Odświeżono: " + SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(it)),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            Text(
                "Najlepsze okazje (${data.opportunities.size})",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            if (data.opportunities.isEmpty()) {
                Card {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Brak okazji spełniających obecne filtry.", fontWeight = FontWeight.SemiBold)
                        Text("To nie oznacza, że skanowanie nie działa. Możliwe, że różnica cen jest za mała, dane są nieświeże albo brakuje ceny po jednej ze stron.")
                    }
                }
            } else {
                data.opportunities.forEachIndexed { index, opportunity ->
                    Card {
                        Column(
                            Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${index + 1}. ${opportunity.item}", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text("ROI ${(opportunity.roi * 100).toInt()}%", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                            Text("${opportunity.from} → ${opportunity.to}", color = MaterialTheme.colorScheme.secondary)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Zakup", style = MaterialTheme.typography.bodySmall)
                                Text(silver(opportunity.buyPrice), fontWeight = FontWeight.SemiBold)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Sprzedaż (Buy Order)", style = MaterialTheme.typography.bodySmall)
                                Text(silver(opportunity.sellPrice), fontWeight = FontWeight.SemiBold)
                            }
                            HorizontalDivider()
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Zysk netto / szt.", fontWeight = FontWeight.Bold)
                                Text(silver(opportunity.net), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                            Text("Najstarsza z użytych cen: ${opportunity.ageMinutes} min", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            Text("Podgląd cen AODP + OCR", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Widok diagnostyczny cen w obu miastach. Nie pokazuje ani nie wykorzystuje ilości ofert.", style = MaterialTheme.typography.bodySmall)
            data.quotes.sortedBy { it.item }.forEach { quote ->
                Card {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(quote.item, fontWeight = FontWeight.SemiBold)
                        Text(quote.city, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelSmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Sell min")
                            Text(silver(quote.sellPrice))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Buy max")
                            Text(silver(quote.buyPrice))
                        }
                        Text(
                            "Świeżość: Sell ${quote.sellAgeMinutes?.let { "$it min" } ?: "brak daty"} · Buy ${quote.buyAgeMinutes?.let { "$it min" } ?: "brak daty"}",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        } ?: if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Text("Uruchamiam pierwszy skan…")
        }
    }
}

@Composable
private fun OcrDataScreen(
    modifier: Modifier,
    refreshKey: Int
) {
    var selectedView by remember { mutableIntStateOf(0) }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedView == 0,
                onClick = { selectedView = 0 },
                label = { Text("Historia OCR") },
                leadingIcon = {
                    Icon(Icons.Default.History, null)
                }
            )
            FilterChip(
                selected = selectedView == 1,
                onClick = { selectedView = 1 },
                label = { Text("Baza ofert") },
                leadingIcon = {
                    Icon(Icons.Default.Storage, null)
                }
            )
        }

        when (selectedView) {
            0 -> OcrHistoryScreen(
                Modifier.weight(1f),
                refreshKey
            )
            else -> MarketOffersScreen(
                Modifier.weight(1f),
                refreshKey
            )
        }
    }
}

@Composable
private fun MarketOffersScreen(
    modifier: Modifier,
    refreshKey: Int
) {
    val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    var offers by remember { mutableStateOf<List<MarketOfferRecord>>(emptyList()) }
    var total by remember { mutableLongStateOf(0L) }
    var loading by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }

    LaunchedEffect(search, refreshKey, page) {
        delay(250)
        loading = true
        val result = withContext(Dispatchers.IO) {
            OcrCaptureStore(context).use { store ->
                Pair(
                    store.getMarketOffers(
                        limit = 100,
                        offset = page * 100,
                        search = search.trim()
                    ),
                    store.getMarketOfferCount()
                )
            }
        }
        offers = result.first
        total = result.second
        loading = false
    }

    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(
            "Baza ofert OCR",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            "Rozpoznane przedmioty i ceny zapisane z ekranu rynku. Dane lokalne z telefonu.",
            style = MaterialTheme.typography.bodySmall
        )

        OutlinedTextField(
            value = search,
            onValueChange = {
                search = it
                page = 0
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Szukaj: przedmiot, miasto, sekcja") },
            singleLine = true,
            trailingIcon = {
                if (search.isNotEmpty()) {
                    IconButton(onClick = {
                        search = ""
                        page = 0
                    }) {
                        Icon(Icons.Default.Clear, "Wyczyść wyszukiwanie")
                    }
                }
            }
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Zapisane oferty: $total", style = MaterialTheme.typography.labelLarge)
            Text("Strona ${page + 1}", style = MaterialTheme.typography.labelLarge)
        }

        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (offers.isEmpty() && !loading) {
            Box(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (search.isBlank()) {
                        "Baza ofert jest jeszcze pusta. Otwórz rynek w Albionie i uruchom sesję OCR."
                    } else {
                        "Nie znaleziono ofert pasujących do wyszukiwania."
                    }
                )
            }
        } else {
            LazyColumn(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(offers, key = { it.id }) { offer ->
                    Card {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    offer.city ?: "Miasto: nie rozpoznano",
                                    color = if (offer.city != null) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())
                                        .format(Date(offer.capturedAt)),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }

                            Text(
                                offer.itemName ?: "Nie rozpoznano nazwy przedmiotu",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )

                            Text(
                                offer.priceSilver?.let {
                                    "%,d s".format(Locale.US, it).replace(',', ' ')
                                } ?: "Brak ceny",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary
                            )

                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "Ilość: ${offer.amount?.toString() ?: "—"}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    "Sekcja: ${offer.section}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }

                            Text(
                                "Ekran: ${offer.screenKind} · pewność: ${(offer.confidence * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall
                            )
                            if (offer.sourceText.isNotBlank()) {
                                Text(
                                    "OCR: ${offer.sourceText}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                enabled = page > 0 && !loading,
                onClick = { page-- }
            ) { Text("Poprzednie") }

            Text("Strona ${page + 1}")

            OutlinedButton(
                enabled = offers.size == 100 && !loading,
                onClick = { page++ }
            ) { Text("Następne") }
        }
    }
}

@Composable
private fun OcrHistoryScreen(
    modifier: Modifier,
    refreshKey: Int
) {
    val context = LocalContext.current

    var search by remember { mutableStateOf("") }
    var records by remember { mutableStateOf<List<OcrRecord>>(emptyList()) }
    var total by remember { mutableLongStateOf(0L) }
    var dbBytes by remember { mutableLongStateOf(0L) }
    var loading by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<OcrRecord?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(search, refreshKey, page) {
        delay(250)
        loading = true

        val result = withContext(Dispatchers.IO) {
            OcrCaptureStore(context).use { store ->
                Triple(
                    store.getRecords(
                        limit = 100,
                        offset = page * 100,
                        search = search.trim()
                    ),
                    store.getCount(),
                    store.getDatabaseSizeBytes()
                )
            }
        }

        records = result.first
        total = result.second
        dbBytes = result.third
        loading = false
    }

    Column(
        modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            "Historia OCR",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        OutlinedTextField(
            value = search,
            onValueChange = {
                search = it
                page = 0
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Szukaj w rozpoznanym tekście") },
            singleLine = true,
            trailingIcon = {
                if (search.isNotEmpty()) {
                    IconButton(onClick = {
                        search = ""
                        page = 0
                    }) {
                        Icon(Icons.Default.Clear, "Wyczyść wyszukiwanie")
                    }
                }
            }
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Wszystkie wpisy: $total",
                style = MaterialTheme.typography.labelLarge
            )

            Text(
                "Baza: ${"%.1f".format(dbBytes / 1024.0 / 1024.0)} MB",
                style = MaterialTheme.typography.labelLarge
            )
        }

        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (records.isEmpty() && !loading) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (search.isBlank()) {
                        "Brak zapisanych odczytów."
                    } else {
                        "Nie znaleziono pasujących wpisów."
                    }
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(records, key = { it.id }) { record ->
                    Card(onClick = { selected = record }) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            Text(
                                SimpleDateFormat(
                                    "dd.MM.yyyy HH:mm:ss",
                                    Locale.getDefault()
                                ).format(Date(record.capturedAt)),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )

                            Spacer(Modifier.height(5.dp))

                            Text(record.rawText, maxLines = 4)

                            Text(
                                "Ekran: ${record.screenWidth} × ${record.screenHeight}",
                                style = MaterialTheme.typography.labelSmall
                            )

                            Text(
                                "Geometria: ${
                                    if (record.ocrGeometry == "{}") {
                                        "brak"
                                    } else {
                                        "zapisana"
                                    }
                                }",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                enabled = page > 0,
                onClick = { page-- }
            ) {
                Text("Poprzednie")
            }

            Text("Strona ${page + 1}")

            OutlinedButton(
                enabled = records.size == 100,
                onClick = { page++ }
            ) {
                Text("Następne")
            }
        }

        Text(
            "Automatyczne czyszczenie: wpisy starsze niż 30 dni. Limit logicznej zawartości: 100 MB.",
            style = MaterialTheme.typography.bodySmall
        )

        message?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }

    // OKNO SZCZEGÓŁÓW OCR
    selected?.let { record ->

        var showJson by remember(record.id) {
            mutableStateOf(false)
        }

        val geometry = remember(record.id) {
            try {
                org.json.JSONObject(record.ocrGeometry)
            } catch (_: Exception) {
                org.json.JSONObject()
            }
        }

        val blocks = remember(record.id) {
            geometry.optJSONArray("blocks")
                ?: org.json.JSONArray()
        }
        
        val parsed = remember(record.id) {
            MarketOcrParser.parse(
                geometryJson = record.ocrGeometry,
                screenWidth = record.screenWidth,
                screenHeight = record.screenHeight,
                rawText = record.rawText
                )
        }

        AlertDialog(
            onDismissRequest = {
                selected = null
            },

            title = {
                Text("Diagnostyka OCR")
            },

            text = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    // PODSUMOWANIE
                    Text(
                        "PODSUMOWANIE",
                        fontWeight = FontWeight.Bold
                    )

                    Text("ID rekordu: ${record.id}")

                    Text(
                        "Data: ${
                            SimpleDateFormat(
                                "dd.MM.yyyy HH:mm:ss",
                                Locale.getDefault()
                            ).format(Date(record.capturedAt))
                        }"
                    )

                    Text(
                        "Ekran: ${record.screenWidth} × ${record.screenHeight}"
                    )

                    Text(
                        "Układ współrzędnych: ${
                            geometry.optString(
                                "coordinateSystem",
                                "brak"
                            )
                        }"
                    )

                    HorizontalDivider()

                    // DIAGNOSTYKA GEOMETRII
                    Text(
                        "DIAGNOSTYKA GEOMETRII",
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        "Bloki: ${
                            geometry.optInt(
                                "blockCount",
                                blocks.length()
                            )
                        }"
                    )

                    Text(
                        "Linie: ${geometry.optInt("lineCount", 0)}"
                    )

                    Text(
                        "Elementy: ${geometry.optInt("elementCount", 0)}"
                    )

                    Text(
                        "Puste teksty: ${
                            geometry.optInt("emptyTextCount", 0)
                        }"
                    )

                    Text(
                        "Brakujące współrzędne: ${
                            geometry.optInt("missingBoxCount", 0)
                        }"
                    )

                    HorizontalDivider()

                    // ROZPOZNANY TEKST
                    Text(
                        "ROZPOZNANY TEKST",
                        fontWeight = FontWeight.Bold
                    )

                    Text(record.rawText)

                    HorizontalDivider()
                    
                    // WYNIKI PARSERA
            Text(
                "WYNIKI PARSERA",
                fontWeight = FontWeight.Bold
            )
            
            Text(
                "Typ ekranu: ${
                    when (parsed.screenKind) {
                        MarketOcrParser.ScreenKind.MARKET_LIST -> "Lista rynku"
                        MarketOcrParser.ScreenKind.ITEM_DETAILS -> "Szczegóły przedmiotu"
                        MarketOcrParser.ScreenKind.UNKNOWN -> "Nieznany"
                    }
                }"
            )
            
            Text("Linie przeanalizowane: ${parsed.lineCount}")
            Text("Rozpoznane wiersze: ${parsed.rows.size}")
            
            if (parsed.rows.isEmpty()) {
                Text("Parser nie rozpoznał żadnych wierszy.")
            } else {
                parsed.rows.forEachIndexed { index, row ->
                    Card {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "WIERSZ ${index + 1} · ${row.section}",
                                fontWeight = FontWeight.Bold
                            )
            
                            Text("Przedmiot: ${row.name ?: "brak"}")
                            Text("Cena: ${row.price ?: "brak"}")
                            Text("Ilość: ${row.amount ?: "brak"}")
            
                            Text(
                                "Pewność: ${(row.confidence * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall
                            )
            
                            Text(
                                "Źródło: ${row.sourceText.joinToString(" | ")}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
            
            if (parsed.warnings.isNotEmpty()) {
                Text(
                    "OSTRZEŻENIA PARSERA",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error
                )
            
                parsed.warnings.forEach { warning ->
                    Text(
                        "• $warning",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            
            HorizontalDivider()

                    // BLOKI OCR
                    Text(
                        "GEOMETRIA – BLOKI OCR",
                        fontWeight = FontWeight.Bold
                    )

                    if (blocks.length() == 0) {
                        Text("Brak bloków w zapisanej geometrii.")
                    } else {
                        for (blockIndex in 0 until blocks.length()) {

                            val block = blocks.optJSONObject(blockIndex)
                                ?: continue

                            val lines = block.optJSONArray("lines")
                                ?: org.json.JSONArray()

                            Card {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {

                                    Text(
                                        "BLOK ${blockIndex + 1}",
                                        fontWeight = FontWeight.Bold
                                    )

                                    Text(block.optString("text"))

                                    Text(
                                        "Położenie: ${
                                            block.optJSONObject("box") ?: "brak"
                                        }",
                                        style = MaterialTheme.typography.labelSmall
                                    )

                                    Text("Liczba linii: ${lines.length()}")

                                    for (lineIndex in 0 until lines.length()) {

                                        val line = lines.optJSONObject(lineIndex)
                                            ?: continue

                                        val elements = line.optJSONArray("elements")
                                            ?: org.json.JSONArray()

                                        Text(
                                            "Linia ${lineIndex + 1}: ${
                                                line.optString("text")
                                            }",
                                            fontWeight = FontWeight.SemiBold
                                        )

                                        Text(
                                            "Box: ${
                                                line.optJSONObject("box") ?: "brak"
                                            }",
                                            style = MaterialTheme.typography.labelSmall
                                        )

                                        for (elementIndex in 0 until elements.length()) {

                                            val element = elements.optJSONObject(elementIndex)
                                                ?: continue

                                            Text(
                                                "• ${element.optString("text")} | ${
                                                    element.optJSONObject("box") ?: "brak"
                                                }",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    // PEŁNY JSON
                    TextButton(
                        onClick = {
                            showJson = !showJson
                        }
                    ) {
                        Text(
                            if (showJson) {
                                "Ukryj pełny JSON"
                            } else {
                                "Pokaż pełny JSON"
                            }
                        )
                    }

                    if (showJson) {
                        Text(
                            record.ocrGeometry,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },

            confirmButton = {
                Row {

                    TextButton(onClick = {

                        val numericArray = org.json.JSONArray()

                        record.numericCandidates.forEach {
                            numericArray.put(it)
                        }

                        val fullJson = org.json.JSONObject()
                            .put("id", record.id)
                            .put("capturedAt", record.capturedAt)
                            .put("source", record.source)
                            .put("rawText", record.rawText)
                            .put("numericCandidates", numericArray)
                            .put("screenWidth", record.screenWidth)
                            .put("screenHeight", record.screenHeight)
                            .put("ocrGeometry", geometry)
                            .toString(2)

                        val clipboard = context.getSystemService(
                            android.content.Context.CLIPBOARD_SERVICE
                        ) as android.content.ClipboardManager

                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "Albion OCR JSON",
                                fullJson
                            )
                        )

                        android.widget.Toast.makeText(
                            context,
                            "Pełny JSON skopiowany",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()

                    }) {
                        Text("Kopiuj JSON")
                    }

                    TextButton(
                        onClick = {
                            selected = null
                        }
                    ) {
                        Text("Zamknij")
                    }
                }
            },

            dismissButton = {
                TextButton(onClick = {

                    val id = record.id
                    selected = null

                    kotlinx.coroutines.MainScope().launch {

                        withContext(Dispatchers.IO) {
                            OcrCaptureStore(context).use {
                                it.deleteRecord(id)
                            }
                        }

                        page = 0
                        message = "Usunięto wpis."
                    }

                }) {
                    Text("Usuń wpis")
                }
            }
        )
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier,
    status: String,
    count: Int,
    time: String,
    best: String,
    onScan: () -> Unit,
    onStartOcr: () -> Unit,
    onStopOcr: () -> Unit
) {
    val context = LocalContext.current

    var ocrUiTick by remember {
        mutableIntStateOf(0)
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            ocrUiTick++
        }
    }

    val ocrPrefs = remember(ocrUiTick) {
        context.getSharedPreferences("scanner", 0)
    }

    val ocrRunning = ocrPrefs.getBoolean(
        MarketCaptureService.KEY_RUNNING,
        false
    )

    val ocrCount = ocrPrefs.getInt(
        MarketCaptureService.KEY_CAPTURE_COUNT,
        0
    )

    val ocrStatus = ocrPrefs.getString(
        MarketCaptureService.KEY_STATUS,
        "Sesja OCR nieaktywna"
    ) ?: "Sesja OCR nieaktywna"

    val lastOcrText = ocrPrefs.getString(
        MarketCaptureService.KEY_LAST_TEXT,
        "Brak odczytu"
    ) ?: "Brak odczytu"

    Column(
        modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {

        Card {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
            ) {

                Text(
                    "Skaner rynku",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                Spacer(Modifier.height(6.dp))

                Text(
                    "Automatyczne sprawdzanie co 5 minut, gdy aplikacja jest aktywna. W tle Android sprawdza rynek co najmniej co 15 minut, ale może opóźniać zadania w celu oszczędzania baterii."
                )

                Spacer(Modifier.height(14.dp))

                Button(
                    onClick = onScan,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Search, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Skanuj teraz")
                }
            }
        }

        Card {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {

                Text(
                    "Skanowanie ekranu (OCR)",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "Pojedynczy odczyt na żądanie · kliknij pływający dymek nad Albionem"
                )

                Text(
                    if (ocrRunning) {
                        "Dymek aktywny · wykonane odczyty: $ocrCount"
                    } else {
                        "Dymek nieaktywny"
                    },
                    color = if (ocrRunning) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )

                Text(
                    ocrStatus,
                    style = MaterialTheme.typography.bodySmall
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Button(
                        onClick = onStartOcr,
                        enabled = !ocrRunning,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Search, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Uruchom dymek")
                    }

                    OutlinedButton(
                        onClick = onStopOcr,
                        enabled = ocrRunning,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Stop, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Zakończ")
                    }
                }

                Text(
                    "Ostatni rozpoznany tekst: ${lastOcrText.take(180)}",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 3
                )

                Text(
                    "OCR zapisuje surowy tekst i liczby. Automatyczne przypisywanie cen do przedmiotów i miast będzie kolejnym etapem.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MetricCard(
                "Dobre okazje",
                count.toString(),
                Modifier.weight(1f)
            )

            MetricCard(
                "Ostatni skan",
                time,
                Modifier.weight(1f)
            )
        }

        Card {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    "Najlepsza wykryta okazja",
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(6.dp))
                Text(best)
            }
        }

        Card {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    "Status źródła danych",
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(6.dp))
                Text(status)

                Spacer(Modifier.height(8.dp))

                Text(
                    "Źródło: Albion Online Data Project · Europe",
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }

        Card {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    "Filtry bezpieczeństwa",
                    fontWeight = FontWeight.SemiBold
                )

                Text(
                    "• Maksymalny wiek obu cen: 2 godziny\n" +
                    "• Alert tylko przy ROI ≥ 10%\n" +
                    "• Szacowany zysk ≥ 10 000 s/szt.\n" +
                    "• Domyślne założenie: opłata sprzedaży 8% (bez Premium)"
                )
            }
        }

        Text(
            "Uwaga: ceny AODP zależą od danych przesłanych przez graczy. Brak świeżego rekordu nie oznacza braku okazji.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun MetricCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium
            )

            Spacer(Modifier.height(5.dp))

            Text(
                value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun InfoScreen(
    modifier: Modifier,
    title: String,
    description: String
) {
    Column(
        modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {

        Text(
            title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        Text(description)

        AssistChip(
            onClick = {},
            label = {
                Text("Moduł w trakcie implementacji")
            },
            leadingIcon = {
                Icon(Icons.Default.Build, null)
            }
        )
    }
}

@Composable
private fun SettingsScreen(modifier: Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {

        Text(
            "Ustawienia",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        SettingRow(
            "Internet",
            "Wi-Fi + transmisja komórkowa",
            "Połączenie wymagane tylko podczas skanowania."
        )

        SettingRow(
            "Powiadomienia",
            "Tylko najlepsze okazje",
            "ROI co najmniej 10% i minimum 10 000 s szacowanego zysku na sztukę."
        )

        SettingRow(
            "Praca w tle",
            "Aktywna aplikacja: co 5 min · tło: co najmniej co 15 min",
            "Harmonogram WorkManager jest orientacyjny i zależny od systemu Android."
        )

        SettingRow(
            "Historia OCR",
            "30 dni · limit 100 MB",
            "Automatyczne czyszczenie uruchamiane raz dziennie, gdy sesja OCR jest wyłączona."
        )

        SettingRow(
            "Premium",
            "Domyślnie: brak",
            "Kalkulacja przyjmuje konserwatywnie 8% opłaty sprzedaży."
        )
    }
}

@Composable
private fun SettingRow(
    title: String,
    value: String,
    detail: String
) {
    Card {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(15.dp)
        ) {

            Text(
                title,
                fontWeight = FontWeight.SemiBold
            )

            Text(
                value,
                color = MaterialTheme.colorScheme.primary
            )

            Text(
                detail,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}