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
    // ŁĄCZENIE FRAGMENTÓW LICZB OCR
    // =========================================================

    /**
     * ML Kit potrafi rozpoznać jedną cenę jako kilka elementów,
     * np.:
     *
     * "2,015,02" + "7"
     *
     * Jeżeli elementy leżą na tej samej wysokości i są blisko
     * siebie w poziomie, łączymy je w jeden tekst:
     *
     * "2,015,027"
     *
     * Funkcja powinna być wywoływana dopiero po ograniczeniu
     * tokenów do kolumny ceny. Dzięki temu nie połączy ceny
     * z ilością z sąsiedniej kolumny.
     */
    /**
     * Usuwa nakładające się odczyty tej samej pozycji z OCR
     * pełnego ekranu i dodatkowego wycinka ceny, nawet gdy
     * jeden z odczytów ma błędną lub niepełną cyfrę.
     *
     * Porównuje położenie i nakładanie ramek, a nie samą
     * wartość liczbową. Nie usuwa sąsiadujących fragmentów
     * jednej liczby ani ofert w różnych wierszach.
     */
    /**
     * Usuwa podwójne odczyty tej samej ceny z OCR pełnego ekranu
     * i dodatkowego wycinka ceny.
     *
     * Wymaga jednocześnie bliskiego położenia w pionie, silnego
     * nakładania ramek oraz zgodności liczby. Dopuszcza też
     * przypadek, gdy jeden odczyt zgubił maksymalnie dwie cyfry
     * z początku liczby, np. ",449,997" i "1,449,997".
     *
     * Nie scala różnych pełnych cen tylko dlatego, że leżą
     * w podobnym miejscu.
     */
    private fun deduplicateOverlappingNumericTokens(
        tokens: List<Line>,
        maxVerticalDistance: Float = 0.012f,
        minOverlapRatio: Float = 0.60f
    ): List<Line> {

        val result = mutableListOf<Line>()

        val sorted = tokens
            .mapNotNull { line ->
                val number = extractNumber(line.text)
                if (number != null) {
                    line to number
                } else {
                    null
                }
            }
            .sortedWith(
                compareBy<Pair<Line, NumberHit>> { it.first.box.centerY }
                    .thenBy { it.first.box.left }
            )

        for ((candidate, candidateNumber) in sorted) {

            val candidateDigits = candidateNumber.value.toString()

            val duplicateIndex = result.indexOfLast { existing ->

                val existingNumber = extractNumber(existing.text)
                    ?: return@indexOfLast false

                val existingDigits = existingNumber.value.toString()

                val sameNumber = existingDigits == candidateDigits

                val partialNumber = (
                    min(existingDigits.length, candidateDigits.length) >= 5 &&
                    kotlin.math.abs(existingDigits.length - candidateDigits.length) in 1..2 &&
                    (
                        existingDigits.endsWith(candidateDigits) ||
                        candidateDigits.endsWith(existingDigits)
                    )
                )

                if (!sameNumber && !partialNumber) {
                    return@indexOfLast false
                }

                val verticalDistance = abs(
                    existing.box.centerY - candidate.box.centerY
                )

                val overlapWidth = (
                    min(existing.box.right, candidate.box.right) -
                    max(existing.box.left, candidate.box.left)
                ).coerceAtLeast(0f)

                val existingWidth =
                    existing.box.right - existing.box.left

                val candidateWidth =
                    candidate.box.right - candidate.box.left

                val smallerWidth = min(existingWidth, candidateWidth)

                val overlapRatio = if (smallerWidth > 0f) {
                    overlapWidth / smallerWidth
                } else {
                    0f
                }

                verticalDistance <= maxVerticalDistance &&
                    overlapRatio >= minOverlapRatio
            }

            if (duplicateIndex == -1) {
                result += candidate
            } else {
                val existing = result[duplicateIndex]
                val existingDigits =
                    extractNumber(existing.text)?.value?.toString().orEmpty()

                val existingArea =
                    (existing.box.right - existing.box.left) *
                    (existing.box.bottom - existing.box.top)

                val candidateArea =
                    (candidate.box.right - candidate.box.left) *
                    (candidate.box.bottom - candidate.box.top)

                // Najpierw zachowujemy pełniejszy odczyt liczby.
                // Przy tej samej liczbie cyfr wybieramy większą ramkę.
                if (
                    candidateDigits.length > existingDigits.length ||
                    (
                        candidateDigits.length == existingDigits.length &&
                        candidateArea > existingArea
                    )
                ) {
                    result[duplicateIndex] = candidate
                }
            }
        }

        return result.sortedBy { it.box.centerY }
    }

    private fun mergeAdjacentNumericTokens(
        tokens: List<Line>,
        maxVerticalDistance: Float = 0.012f,
        maxHorizontalGap: Float = 0.025f
    ): List<Line> {

        val numericTokens = deduplicateOverlappingNumericTokens(tokens)
            .sortedWith(
                compareBy<Line> {
                    it.box.centerY
                }.thenBy {
                    it.box.left
                }
            )

        if (numericTokens.isEmpty()) {
            return emptyList()
        }

        // Grupowanie elementów znajdujących się na tej samej wysokości.
        val rows = mutableListOf<MutableList<Line>>()

        for (token in numericTokens) {

            val currentRow = rows.lastOrNull()

            if (currentRow == null) {
                rows += mutableListOf(token)
                continue
            }

            val averageY = currentRow
                .map { it.box.centerY }
                .average()
                .toFloat()

            if (abs(token.box.centerY - averageY) <= maxVerticalDistance) {
                currentRow += token
            } else {
                rows += mutableListOf(token)
            }
        }

        val result = mutableListOf<Line>()

        for (row in rows) {

            val sortedRow = row.sortedBy {
                it.box.left
            }

            if (sortedRow.isEmpty()) {
                continue
            }

            var current = sortedRow.first()

            for (next in sortedRow.drop(1)) {

                val horizontalGap =
                    next.box.left - current.box.right

                if (horizontalGap <= maxHorizontalGap) {

                    // Łączymy teksty bez separatora.
                    // Przykład: "2,015,02" + "7" = "2,015,027".
                    current = Line(
                        text = current.text + next.text,
                        box = Box(
                            left = min(current.box.left, next.box.left),
                            top = min(current.box.top, next.box.top),
                            right = max(current.box.right, next.box.right),
                            bottom = max(current.box.bottom, next.box.bottom)
                        )
                    )

                } else {

                    result += current
                    current = next
                }
            }

            result += current
        }

        return result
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

            // Dopiero teraz łączymy rozbite fragmenty cen.
            val mergedPriceTokens = mergeAdjacentNumericTokens(
                priceTokens
            )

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

        // Ograniczamy elementy do kolumny ceny.
        val priceTokens = dataTokens.filter {
            it.box.centerX >= priceColumnX - 0.025f &&
            it.box.centerX < priceRight
        }

        // Łączymy fragmenty cen, jeśli OCR rozbił je na kilka elementów.
        val mergedPriceTokens = mergeAdjacentNumericTokens(
            priceTokens
        )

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
            """[OQDSIl|#]?\s(\d[\d ,.]\d|\d)"""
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