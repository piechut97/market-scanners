package pl.albion.marketscanner

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import pl.albion.marketscanner.ocr.MarketCaptureService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.work.*
import pl.albion.marketscanner.data.MarketScanner
import pl.albion.marketscanner.worker.MarketWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private val capturePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, MarketCaptureService::class.java).apply {
                putExtra(MarketCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MarketCaptureService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        scheduleEconomyScan()
        setContent { AlbionApp(onScan = { runNow() }, onStartOcr = { startOcrCapture() }, onStopOcr = { stopOcrCapture() }) }
    }
    private fun scheduleEconomyScan() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<MarketWorker>(30, TimeUnit.MINUTES)
            .setConstraints(constraints).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("albion_market_scan", ExistingPeriodicWorkPolicy.UPDATE, request)
    }
    private fun startOcrCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermission.launch(manager.createScreenCaptureIntent())
    }
    private fun stopOcrCapture() {
        startService(Intent(this, MarketCaptureService::class.java).setAction(MarketCaptureService.ACTION_STOP))
    }
    private fun runNow() {
        val request = OneTimeWorkRequestBuilder<MarketWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(this).enqueue(request)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlbionApp(onScan: () -> Unit, onStartOcr: () -> Unit, onStopOcr: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val prefs = remember(refresh) { context.getSharedPreferences("scanner", 0) }
    val lastScan = prefs.getLong("last_scan", 0L)
    val status = prefs.getString("last_status", "Jeszcze nie wykonano skanowania") ?: "Brak statusu"
    val count = prefs.getInt("opportunity_count", 0)
    val best = prefs.getString("best_opportunity", "Wykonaj pierwszy skan, aby zobaczyć wyniki.") ?: "Brak danych"
    val time = if (lastScan > 0) SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(lastScan)) else "—"
    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
            topBar = { TopAppBar(title = { Column { Text("Albion Market Scanner", fontWeight = FontWeight.Bold); Text("Europe · tryb oszczędny", style = MaterialTheme.typography.labelSmall) } }, actions = { IconButton(onClick = { refresh++ }) { Icon(Icons.Default.Refresh, "Odśwież") } }) },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Dashboard, null) }, label = { Text("Start") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.TrendingUp, null) }, label = { Text("Flipy") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.LocalShipping, null) }, label = { Text("Transport") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Icon(Icons.Default.Factory, null) }, label = { Text("Crafting") })
                    NavigationBarItem(selected = tab == 4, onClick = { tab = 4 }, icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Ustawienia") })
                }
            }
        ) { padding ->
            when (tab) {
                0 -> HomeScreen(Modifier.padding(padding), status, count, time, best, onScan, onStartOcr, onStopOcr)
                1 -> InfoScreen(Modifier.padding(padding), "Flipy", "Wykrywanie różnic między ceną natychmiastowego zakupu i sprzedaży. Wyniki pojawią się po pierwszym poprawnym skanowaniu danych AODP.")
                2 -> InfoScreen(Modifier.padding(padding), "Transport", "Porównanie miast obejmuje Bridgewatch, Martlock, Caerleon i Black Market. Wersja 0.1 pokazuje szacowany wynik na sztukę; przed transportem uwzględnij wagę, pojemność i ryzyko trasy.")
                3 -> InfoScreen(Modifier.padding(padding), "Crafting", "Moduł produkcji jest przygotowany jako kolejny etap. Nie pokazujemy fikcyjnych receptur ani kosztów: trzeba dodać sprawdzony katalog receptur, premie miast, opłaty stacji i focus.")
                else -> SettingsScreen(Modifier.padding(padding))
            }
        }
    }
}

@Composable
private fun HomeScreen(modifier: Modifier, status: String, count: Int, time: String, best: String, onScan: () -> Unit, onStartOcr: () -> Unit, onStopOcr: () -> Unit) {
    val context = LocalContext.current
    var ocrUiTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); ocrUiTick++ } }
    val ocrPrefs = remember(ocrUiTick) { context.getSharedPreferences("scanner", 0) }
    val ocrRunning = ocrPrefs.getBoolean(MarketCaptureService.KEY_RUNNING, false)
    val ocrCount = ocrPrefs.getInt(MarketCaptureService.KEY_CAPTURE_COUNT, 0)
    val ocrStatus = ocrPrefs.getString(MarketCaptureService.KEY_STATUS, "Sesja OCR nieaktywna") ?: "Sesja OCR nieaktywna"
    val lastOcrText = ocrPrefs.getString(MarketCaptureService.KEY_LAST_TEXT, "Brak odczytu") ?: "Brak odczytu"
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Card { Column(Modifier.fillMaxWidth().padding(18.dp)) {
            Text("Skaner rynku", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp)); Text("Automatyczne sprawdzanie co około 30 minut. Android może opóźniać zadania w celu oszczędzania baterii.")
            Spacer(Modifier.height(14.dp)); Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.Search, null); Spacer(Modifier.width(8.dp)); Text("Skanuj teraz") }
        } }
        Card { Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Skanowanie ekranu (OCR)", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Ręczna sesja · analiza maksymalnie raz na sekundę · lokalnie na urządzeniu")
            Text(if (ocrRunning) "Sesja aktywna · odczyty: $ocrCount" else "Sesja nieaktywna", color = if (ocrRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(ocrStatus, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStartOcr, enabled = !ocrRunning, modifier = Modifier.weight(1f)) { Icon(Icons.Default.Search, null); Spacer(Modifier.width(6.dp)); Text("Rozpocznij") }
                OutlinedButton(onClick = onStopOcr, enabled = ocrRunning, modifier = Modifier.weight(1f)) { Icon(Icons.Default.Stop, null); Spacer(Modifier.width(6.dp)); Text("Zakończ") }
            }
            Text("Ostatni rozpoznany tekst: ${lastOcrText.take(180)}", style = MaterialTheme.typography.labelSmall, maxLines = 3)
            Text("Uwaga: OCR zapisuje na tym etapie surowy tekst i liczby. Automatyczne przypisywanie cen do przedmiotów i miast będzie kolejnym etapem integracji.", style = MaterialTheme.typography.bodySmall)
        } }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard("Dobre okazje", count.toString(), Modifier.weight(1f))
            MetricCard("Ostatni skan", time, Modifier.weight(1f))
        }
        Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("Najlepsza wykryta okazja", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp)); Text(best)
        } }
        Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("Status źródła danych", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp)); Text(status)
            Spacer(Modifier.height(8.dp)); Text("Źródło: Albion Online Data Project · Europe", style = MaterialTheme.typography.labelSmall)
        } }
        Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("Filtry bezpieczeństwa", fontWeight = FontWeight.SemiBold)
            Text("• Maksymalny wiek obu cen: 2 godziny\n• Alert tylko przy ROI ≥ 10%\n• Szacowany zysk ≥ 10 000 s/szt.\n• Domyślne założenie: opłata sprzedaży 8% (bez Premium)")
        } }
        Text("Uwaga: ceny AODP zależą od danych przesłanych przez graczy. Brak świeżego rekordu nie oznacza braku okazji.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) { Column(Modifier.padding(14.dp)) { Text(label, style = MaterialTheme.typography.labelMedium); Spacer(Modifier.height(5.dp)); Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) } }
}

@Composable
private fun InfoScreen(modifier: Modifier, title: String, description: String) {
    Column(modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(description)
        AssistChip(onClick = {}, label = { Text("Moduł w trakcie implementacji") }, leadingIcon = { Icon(Icons.Default.Build, null) })
    }
}

@Composable
private fun SettingsScreen(modifier: Modifier) {
    Column(modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Ustawienia", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        SettingRow("Internet", "Wi-Fi + transmisja komórkowa", "Połączenie wymagane tylko podczas skanowania.")
        SettingRow("Powiadomienia", "Tylko najlepsze okazje", "ROI co najmniej 10% i minimum 10 000 s szacowanego zysku na sztukę.")
        SettingRow("Praca w tle", "Tryb oszczędny · co około 30 min", "Harmonogram WorkManager jest orientacyjny i zależny od systemu Android.")
        SettingRow("Świeżość danych", "Maksymalnie 2 godziny", "Stare lub pozbawione znacznika czasu ceny są pomijane.")
        SettingRow("Premium", "Domyślnie: brak", "Kalkulacja przyjmuje konserwatywnie 8% opłaty sprzedaży. Ustawienie będzie można zmienić w kolejnej wersji.")
    }
}

@Composable
private fun SettingRow(title: String, value: String, detail: String) {
    Card { Column(Modifier.fillMaxWidth().padding(15.dp)) { Text(title, fontWeight = FontWeight.SemiBold); Text(value, color = MaterialTheme.colorScheme.primary); Text(detail, style = MaterialTheme.typography.bodySmall) } }
}
