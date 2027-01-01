
package pl.albion.marketscanner.parser

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Parser OCR rynku Albion Online.
 *
 * Obsługuje:
 * - listę przedmiotów,
 * - szczegóły przedmiotu,
 * - ceny od 1 srebra,
 * - elementy OCR z elements[],
 * - ceny rozbite na kilka elementów OCR,
 * - ceny z błędami rozpoznawania,
 * - diagnostykę współrzędnych.
 */
object MarketOcrParser {

    enum class ScreenKind {
        MARKET_LIST,
        ITEM_DETAILS,
        UNKNOWN
    }

    data class ParsedRow(
        val section: String,
        val name: String?,
        val price: String?,
        val amount: String?,
        val y: Float,
        val confidence: Float,
        val sourceText: List<String>
    )

    data class Result(
        val screenKind: ScreenKind,
        val rows: List<ParsedRow>,
        val lineCount: Int,
        val warnings: List<String>
    )

    private data class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val centerX: Float
            get() = (left + right) / 2f

        val centerY: Float
            get() = (top + bottom) / 2f
    }

    private data class Line(
        val text: String,
        val box: Box
    )

    private data class NumberHit(
        val display: String,
        val value: Long
    )

    private data class PositionedNumber(
        val line: Line,
        val number: NumberHit
    )

    // =========================================================
    // GŁÓWNA METODA
    // =========================================================

    fun parse(
        geometryJson: String,
        screenWidth: Int,
        screenHeight: Int,
        rawText: String = ""
    ): Result {

        val warnings = mutableListOf<String>()

        val root = try {
            JSONObject(geometryJson)
        } catch (_: Exception) {
            return Result(
                ScreenKind.UNKNOWN,
                emptyList(),
                0,
                listOf("Nie można odczytać JSON geometrii.")
            )
        }

        val lines = readLines(root)

        if (lines.isEmpty()) {
            return Result(
                ScreenKind.UNKNOWN,
                emptyList(),
                0,
                listOf("Brak linii OCR z prawidłowymi współrzędnymi.")
            )
        }

        val tokens = readTokens(root, lines)

        val textCorpus = buildString {
            append(rawText)

            lines.forEach {
                append('\n')
                append(it.text)
            }

            tokens.forEach {
                append('\n')
                append(it.text)
            }
        }.lowercase(Locale.ROOT)

        val kind = detectScreen(textCorpus)

        val normalizedLines = normalize(
            lines,
            screenWidth,
            screenHeight
        )

        val normalizedTokens = normalize(
            tokens,
            screenWidth,
            screenHeight
        )

        val rows = when (kind) {

            ScreenKind.ITEM_DETAILS ->
                parseDetails(
                    normalizedLines,
                    normalizedTokens,
                    warnings,
                    screenHeight
                )

            ScreenKind.MARKET_LIST ->
                parseMarketList(
                    normalizedLines,
                    normalizedTokens,
                    warnings
                )

            ScreenKind.UNKNOWN -> {
                warnings +=
                    "Nie rozpoznano układu listy rynku ani szczegółów przedmiotu."
                emptyList()
            }
        }

        if (rows.isEmpty() && kind != ScreenKind.UNKNOWN) {
            warnings +=
                "Ekran rozpoznany, ale nie udało się przypisać danych do wierszy."
        }

        return Result(
            screenKind = kind,
            rows = rows,
            lineCount = lines.size,
            warnings = warnings
        )
    }

    // =========================================================
    // ROZPOZNAWANIE EKRANU
    // =========================================================

    private fun detectScreen(text: String): ScreenKind {

        val hasSell = text.contains("sell orders")
        val hasBuy = text.contains("buy orders")

        if (hasSell && hasBuy) {
            return ScreenKind.ITEM_DETAILS
        }

        val hasMarketHeader =
            text.contains("price - lowest") ||
            text.contains("price lowest") ||
            text.contains("buy from market") ||
            text.contains("sell to market")

        if (hasMarketHeader) {
            return ScreenKind.MARKET_LIST
        }

        return ScreenKind.UNKNOWN
    }

    // =========================================================
    // ODCZYT LINII OCR
    // =========================================================

    private fun readLines(root: JSONObject): List<Line> {

        val output = mutableListOf<Line>()
        val blocks = root.optJSONArray("blocks") ?: JSONArray()

        for (blockIndex in 0 until blocks.length()) {

            val block = blocks.optJSONObject(blockIndex) ?: continue
            val blockLines = block.optJSONArray("lines") ?: JSONArray()

            for (lineIndex in 0 until blockLines.length()) {

                val line = blockLines.optJSONObject(lineIndex) ?: continue
                val text = line.optString("text").trim()
                val box = readBox(line.optJSONObject("box")) ?: continue

                if (text.isNotEmpty()) {
                    output += Line(text, box)
                }
            }
        }

        if (output.isNotEmpty()) {
            return output
        }

        val flatLines = root.optJSONArray("lines") ?: JSONArray()

        for (index in 0 until flatLines.length()) {

            val line = flatLines.optJSONObject(index) ?: continue
            val text = line.optString("text").trim()
            val box = readBox(line.optJSONObject("box")) ?: continue

            if (text.isNotEmpty()) {
                output += Line(text, box)
            }
        }

        return output
    }

    // =========================================================
    // ODCZYT POJEDYNCZYCH ELEMENTÓW OCR
    // =========================================================

    private fun readTokens(
        root: JSONObject,
        fallbackLines: List<Line>
    ): List<Line> {

        val output = mutableListOf<Line>()
        val blocks = root.optJSONArray("blocks") ?: JSONArray()

        for (blockIndex in 0 until blocks.length()) {

            val block = blocks.optJSONObject(blockIndex) ?: continue
            val blockLines = block.optJSONArray("lines") ?: JSONArray()

            for (lineIndex in 0 until blockLines.length()) {

                val line = blockLines.optJSONObject(lineIndex) ?: continue
                val elements = line.optJSONArray("elements") ?: JSONArray()

                var foundElement = false

                for (elementIndex in 0 until elements.length()) {

                    val element =
                        elements.optJSONObject(elementIndex) ?: continue

                    val text = element.optString("text").trim()
                    val box = readBox(element.optJSONObject("box")) ?: continue

                    if (text.isNotEmpty()) {
                        output += Line(text, box)
                        foundElement = true
                    }
                }

                if (!foundElement) {

                    val text = line.optString("text").trim()
                    val box = readBox(line.optJSONObject("box"))

                    if (text.isNotEmpty() && box != null) {
                        output += Line(text, box)
                    }
                }
            }
        }

        return if (output.isNotEmpty()) output else fallbackLines
    }

    // =========================================================
    // ODCZYT BOUNDING BOX
    // =========================================================

    private fun readBox(json: JSONObject?): Box? {

        if (json == null) return null

        val left = json.optDouble("left", Double.NaN).toFloat()
        val top = json.optDouble("top", Double.NaN).toFloat()
        val right = json.optDouble("right", Double.NaN).toFloat()
        val bottom = json.optDouble("bottom", Double.NaN).toFloat()

        if (
            !left.isFinite() ||
            !top.isFinite() ||
            !right.isFinite() ||
            !bottom.isFinite() ||
            right <= left ||
            bottom <= top
        ) {
            return null
        }

        return Box(left, top, right, bottom)
    }

    // =========================================================
    // NORMALIZACJA WSPÓŁRZĘDNYCH
    // =========================================================

    private fun normalize(
        lines: List<Line>,
        screenWidth: Int,
        screenHeight: Int
    ): List<Line> {

        val maxX = lines.maxOfOrNull { it.box.right } ?: 1f
        val maxY = lines.maxOfOrNull { it.box.bottom } ?: 1f

        val width = if (screenWidth > 0) {
            screenWidth.toFloat()
        } else {
            maxX
        }

        val height = if (screenHeight > 0) {
            screenHeight.toFloat()
        } else {
            maxY
        }

        if (width <= 0f || height <= 0f) {
            return lines
        }

        return lines.map { line ->
            line.copy(
                box = Box(
                    line.box.left / width,
                    line.box.top / height,
                    line.box.right / width,
                    line.box.bottom / height
                )
            )
        }
    }

    // =========================================================
    // SZCZEGÓŁY PRZEDMIOTU
    // ODCZYTUJEMY TYLKO CENY
    // =========================================================

    private fun parseDetails(
        lines: List<Line>,
        tokens: List<Line>,
        warnings: MutableList<String>,
        screenHeight: Int
    ): List<ParsedRow> {

        val sellHeader = lines.firstOrNull {
            it.text.contains("Sell Orders", true)
        }

        val buyHeader = lines.firstOrNull {
            it.text.contains("Buy Orders", true)
        }

        if (sellHeader == null || buyHeader == null) {
            warnings +=
                "Brakuje nagłówka Sell Orders lub Buy Orders."
            return emptyList()
        }

        val splitX =
            (sellHeader.box.centerX + buyHeader.box.centerX) / 2f

        val panels = listOf(
            Triple("Sell Orders", sellHeader, 0f to splitX),
            Triple("Buy Orders", buyHeader, splitX to 1.1f)
        )

        val result = mutableListOf<ParsedRow>()

        for ((section, header, bounds) in panels) {

            val panelLines = lines.filter {
                it.box.centerX >= bounds.first &&
                it.box.centerX < bounds.second &&
                it.box.centerY > header.box.centerY
            }

            val panelTokens = tokens.filter {
                it.box.centerX >= bounds.first &&
                it.box.centerX < bounds.second &&
                it.box.centerY > header.box.centerY
            }

            val priceHeader = panelLines
                .filter {
                    cleanHeader(it.text) == "price"
                }
                .minByOrNull {
                    it.box.centerY
                }

            if (priceHeader == null) {
                warnings +=
                    "$section: nie znaleziono nagłówka Price."
                continue
            }

            val amountHeader = panelLines
                .filter {
                    cleanHeader(it.text) == "amount" &&
                    it.box.centerY <= priceHeader.box.centerY + 0.04f
                }
                .minByOrNull {
                    abs(it.box.centerY - priceHeader.box.centerY)
                }

            val firstDataY = priceHeader.box.centerY

            val stopMarkers = listOf(
                "market history",
                "average price",
                "total:"
            )

            val tableEndY = panelLines
                .filter {
                    it.box.centerY > firstDataY &&
                    stopMarkers.any { marker ->
                        it.text.contains(marker, true)
                    }
                }
                .minOfOrNull {
                    it.box.centerY
                } ?: 1.1f

            // Granica ceny znajduje się pomiędzy nagłówkami Price i Amount.
            val priceLeft = priceHeader.box.left - 0.025f

            val priceRight = if (
                amountHeader != null &&
                amountHeader.box.centerX > priceHeader.box.centerX
            ) {
                (priceHeader.box.centerX + amountHeader.box.centerX) / 2f
            } else {
                priceHeader.box.centerX + 0.06f
            }

            // Najpierw ograniczamy elementy do kolumny ceny.
            val priceTokens = panelTokens.filter {
                it.box.centerY > firstDataY &&
                it.box.centerY < tableEndY &&
                it.box.centerX >= priceLeft &&
                it.box.centerX < priceRight &&
                !isUiLabel(it.text)
            }

            // Usuwamy powtórzone odczyty OCR na podstawie nakładających się ramek.
            // Następnie łączymy fragmenty jednej ceny rozbite na sąsiednie elementy.
            val uniquePriceTokens = deduplicateOverlappingTokens(priceTokens)
            val mergedPriceTokens = mergeAdjacentNumericTokens(uniquePriceTokens)

            val priceHits = mergedPriceTokens
                .mapNotNull { token ->

                    val number = extractNumber(
                        token.text,
                        minimumDigits = 1
                    )

                    if (number != null) {
                        PositionedNumber(token, number)
                    } else {
                        null
                    }
                }
                .sortedBy {
                    it.line.box.centerY
                }

            if (priceHits.isEmpty()) {
                warnings += "$section: nie znaleziono cen."
                continue
            }

            for (priceEntry in priceHits) {

                val priceY = priceEntry.line.box.centerY

                val priceYpx =
                    (priceY * screenHeight).toInt()

                result += ParsedRow(
                    section = section,
                    name = null,
                    price = priceEntry.number.display,
                    amount = null,
                    y = priceY,
                    confidence = 0.90f,
                    sourceText = listOf(
                        priceEntry.line.text,
                        "Y ceny: $priceYpx px"
                    )
                )
            }

            warnings +=
                "$section: rozpoznano ${priceHits.size} cen."
        }

        if (result.isEmpty()) {
            warnings +=
                "Nie znaleziono wierszy ofert pod nagłówkami tabel."
        }

        return result.sortedWith(
            compareBy<ParsedRow> {
                it.section
            }.thenBy {
                it.y
            }
        )
    }

    // =========================================================
    // LISTA PRZEDMIOTÓW NA RYNKU
    // =========================================================

    private fun parseMarketList(
        lines: List<Line>,
        tokens: List<Line>,
        warnings: MutableList<String>
    ): List<ParsedRow> {

        val priceHeader = lines.firstOrNull {
            it.text.contains("Price", true) &&
            (
                it.text.contains("Lowest", true) ||
                it.text.contains("Buy", true) ||
                it.text.contains("Sell", true)
            )
        }

        if (priceHeader == null) {
            warnings +=
                "Nie znaleziono nagłówka kolumny ceny."
            return emptyList()
        }

        val itemHeader = lines.firstOrNull {
            cleanHeader(it.text) == "item"
        }

        val tierHeader = lines.firstOrNull {
            cleanHeader(it.text) == "tier"
        }

        val itemColumnLeft = itemHeader?.box?.centerX ?: 0f

        val itemColumnRight =
            tierHeader?.box?.centerX ?: priceHeader.box.centerX

        val priceColumnX = priceHeader.box.centerX

        // Szukamy najbliższego nagłówka kolejnej kolumny po prawej.
        val nextColumnHeader = lines
            .filter {
                val header = cleanHeader(it.text)
                header in setOf(
                    "quality",
                    "action",
                    "duration",
                    "quantity"
                ) &&
                it.box.centerX > priceColumnX &&
                it.box.centerY < priceHeader.box.centerY
            }
            .minByOrNull {
                it.box.centerX
            }

        val priceRight = nextColumnHeader?.let {
            (priceColumnX + it.box.centerX) / 2f
        } ?: (priceColumnX + 0.10f)

        val dataLines = lines.filter {
            it.box.centerY > priceHeader.box.centerY &&
            !isUiLabel(it.text)
        }

        val dataTokens = tokens.filter {
            it.box.centerY > priceHeader.box.centerY &&
            !isUiLabel(it.text)
        }

        // Najpierw deduplikujemy i łączymy tokeny w obszarze danych.
        // Dzięki temu końcowy fragment ceny nie wypadnie poza granicę kolumny
        // zanim zdążymy połączyć go z pozostałymi cyframi.
        val uniqueDataTokens = deduplicateOverlappingTokens(dataTokens)
        val mergedDataTokens = mergeAdjacentNumericTokens(uniqueDataTokens)

        // Dopiero po scaleniu ograniczamy wynik do kolumny ceny.
        val mergedPriceTokens = mergedDataTokens.filter {
            it.box.centerX >= priceColumnX - 0.025f &&
            it.box.centerX < priceRight
        }

        val priceHits = mergedPriceTokens
            .mapNotNull { token ->

                val number = extractNumber(
                    token.text,
                    minimumDigits = 1
                )

                if (number != null) {
                    PositionedNumber(token, number)
                } else {
                    null
                }
            }
            .sortedBy {
                it.line.box.centerY
            }

val nameLines = dataLines.filter {
            it.box.centerX >= itemColumnLeft - 0.03f &&
            it.box.centerX < itemColumnRight &&
            it.box.centerX < priceColumnX &&
            it.text.any { character ->
                character.isLetter()
            } &&
            extractNumber(it.text) == null &&
            !isUiLabel(it.text)
        }

        val rows = mutableListOf<ParsedRow>()

        for (priceEntry in priceHits) {

            val priceY = priceEntry.line.box.centerY

            val nearestName = nameLines
                .filter {
                    abs(it.box.centerY - priceY) <= 0.035f
                }
                .minByOrNull {
                    abs(it.box.centerY - priceY)
                }

            val confidence = if (nearestName != null) {
                0.95f
            } else {
                0.60f
            }

            rows += ParsedRow(
                section = "Market List",
                name = nearestName?.text,
                price = priceEntry.number.display,
                amount = null,
                y = priceY,
                confidence = confidence,
                sourceText = buildList {

                    if (nearestName != null) {
                        add(nearestName.text)
                    }

                    add(priceEntry.line.text)
                }
            )
        }

        if (rows.isEmpty()) {
            warnings += "Nie znaleziono cen na liście rynku."
        }

        return rows.sortedBy {
            it.y
        }
    }

    // =========================================================
    // NORMALIZACJA NAGŁÓWKÓW
    // =========================================================

    private fun cleanHeader(text: String): String {
        return text
            .trim()
            .lowercase(Locale.ROOT)
            .replace(":", "")
            .trim()
    }

    // =========================================================
    // KOREKTA POWTÓRZEŃ I FRAGMENTÓW OCR
    // =========================================================

    private fun deduplicateOverlappingTokens(tokens: List<Line>): List<Line> {

        val result = mutableListOf<Line>()
        val sorted = tokens.sortedWith(
            compareBy<Line> { it.box.centerY }.thenBy { it.box.left }
        )

        for (token in sorted) {

            val duplicateIndex = result.indexOfFirst { existing ->

                val verticalOverlap = (
                    minOf(existing.box.bottom, token.box.bottom) -
                    maxOf(existing.box.top, token.box.top)
                ).coerceAtLeast(0f)

                val horizontalOverlap = (
                    minOf(existing.box.right, token.box.right) -
                    maxOf(existing.box.left, token.box.left)
                ).coerceAtLeast(0f)

                val minHeight = minOf(
                    existing.box.bottom - existing.box.top,
                    token.box.bottom - token.box.top
                )

                val minWidth = minOf(
                    existing.box.right - existing.box.left,
                    token.box.right - token.box.left
                )

                val existingText = existing.text.trim()
                val tokenText = token.text.trim()

                // Dodatkowy przypadek: ML Kit potrafi zwrócić ten sam pojedynczy
                // znak dwa razy z lekko przesuniętymi ramkami. Wtedy ramki mogą
                // nachodzić na siebie tylko częściowo (np. cena 7 odczytana jako 77).
                // Warunek dotyczy wyłącznie identycznych pojedynczych cyfr i wymaga
                // mocnego pokrycia w pionie oraz rzeczywistego pokrycia w poziomie.
                val sameSingleDigit =
                    existingText.length == 1 &&
                    tokenText.length == 1 &&
                    existingText == tokenText &&
                    existingText[0].isDigit()

                val maxWidth = maxOf(
                    existing.box.right - existing.box.left,
                    token.box.right - token.box.left
                )

                val shiftedDuplicateDigit =
                    sameSingleDigit &&
                    minHeight > 0f &&
                    maxWidth > 0f &&
                    verticalOverlap / minHeight >= 0.80f &&
                    horizontalOverlap > 0f &&
                    abs(existing.box.centerX - token.box.centerX) <= maxWidth.times(0.85f)

                minHeight > 0f &&
                    minWidth > 0f &&
                    (
                        (
                            verticalOverlap / minHeight >= 0.65f &&
                            horizontalOverlap / minWidth >= 0.65f
                        ) ||
                        shiftedDuplicateDigit
                    )
            }

            if (duplicateIndex >= 0) {

                val existing = result[duplicateIndex]
                val existingDigits = existing.text.count { it.isDigit() }
                val newDigits = token.text.count { it.isDigit() }

                // Zachowujemy pełniejszy odczyt, np. 1,449,997 zamiast ,449,997.
                if (
                    newDigits > existingDigits ||
                    (newDigits == existingDigits && token.text.length > existing.text.length)
                ) {
                    result[duplicateIndex] = token
                }

            } else {
                result += token
            }
        }

        return result.sortedWith(
            compareBy<Line> { it.box.centerY }.thenBy { it.box.left }
        )
    }

    private fun mergeAdjacentNumericTokens(tokens: List<Line>): List<Line> {

        // OCR może nadać elementom z tego samego wiersza nieco różne środki Y.
        // Najpierw grupujemy je w wiersze, a dopiero potem sortujemy poziomo.
        val rows = mutableListOf<MutableList<Line>>()

        for (token in tokens.sortedBy { it.box.centerY }) {

            val currentRow = rows.lastOrNull()
            val rowCenterY = currentRow
                ?.map { it.box.centerY }
                ?.average()
                ?.toFloat()

            if (
                currentRow != null &&
                rowCenterY != null &&
                abs(token.box.centerY - rowCenterY) <= 0.0125f
            ) {
                currentRow += token
            } else {
                rows += mutableListOf(token)
            }
        }

        // W obrębie każdego wiersza kolejność musi być od lewej do prawej.
        val sorted = rows.flatMap { row ->
            row.sortedBy { it.box.left }
        }

        val result = mutableListOf<Line>()

        for (token in sorted) {

            val previous = result.lastOrNull()

            if (previous == null) {
                result += token
                continue
            }

            val verticalDistance = abs(
                previous.box.centerY - token.box.centerY
            )

            val horizontalGap = token.box.left - previous.box.right

            val sameRow = verticalDistance <= 0.0125f
            val closeHorizontally =
                horizontalGap >= -0.003f && horizontalGap <= 0.012f

            val bothNumeric = isNumericToken(previous.text) &&
                isNumericToken(token.text)

            if (sameRow && closeHorizontally && bothNumeric) {

                result[result.lastIndex] = Line(
                    text = previous.text.trim() + token.text.trim(),
                    box = Box(
                        left = minOf(previous.box.left, token.box.left),
                        top = minOf(previous.box.top, token.box.top),
                        right = maxOf(previous.box.right, token.box.right),
                        bottom = maxOf(previous.box.bottom, token.box.bottom)
                    )
                )

            } else {
                result += token
            }
        }

        return result
    }

    private fun isNumericToken(text: String): Boolean {

        val value = text.trim()
        if (value.isEmpty()) return false

        return value.all { character ->
            character.isDigit() ||
                character in ",. " ||
                character in "OQDSIl|#"
        }
    }

    // =========================================================
    // ODCZYT LICZB
    // =========================================================

    private fun extractNumber(
        text: String,
        minimumDigits: Int = 1
    ): NumberHit? {

        val normalized = text
            .replace('\u00A0', ' ')
            .replace('\u202F', ' ')
            .trim()

        val regex = Regex(
            """[OQDSIl|#]?\s{0,}(\d[\d ,.]{0,}\d|\d)"""
        )

        val match = regex.find(normalized) ?: return null

        val rawNumber = match.groupValues[1]

        val digits = rawNumber.filter {
            it.isDigit()
        }

        if (digits.length < minimumDigits) {
            return null
        }

        val value = digits.toLongOrNull() ?: return null

        val display = digits
            .reversed()
            .chunked(3)
            .joinToString(" ")
            .reversed()

        return NumberHit(
            display = display,
            value = value
        )
    }

    // =========================================================
    // ELEMENTY INTERFEJSU - NIE SĄ DANYMI OFERT
    // =========================================================

    private fun isUiLabel(text: String): Boolean {

        val value = text
            .trim()
            .lowercase(Locale.ROOT)

        return value in setOf(
            "item",
            "price",
            "price:",
            "amount",
            "amount:",
            "sell orders",
            "buy orders",
            "buy order",
            "sell order",
            "buy from market",
            "sell to market",
            "search",
            "search...",
            "market",
            "market history",
            "average price",
            "duration",
            "quantity",
            "tier",
            "quality",
            "transfer",
            "transfer:",
            "action",
            "action:",
            "enc...",
            "enchantment",
            "get",
            "sell",
            "buy"
        ) ||
            value.startsWith("price -") ||
            value.startsWith("buy from") ||
            value.startsWith("sell to") ||
            value.startsWith("total:") ||
            value.startsWith("average price") ||
            value.startsWith("market history")
    }
}


