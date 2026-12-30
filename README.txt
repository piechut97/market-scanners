# Albion Market Scanner – parser OCR 0.4.0

## Plik do dodania

Skopiuj `MarketOcrParser.kt` do:

`app/src/main/java/pl/albion/marketscanner/parser/MarketOcrParser.kt`

Package w pliku jest już ustawiony na:

`pl.albion.marketscanner.parser`

## Co robi ta wersja

- rozpoznaje układ `MARKET_LIST`, `ITEM_DETAILS` lub `UNKNOWN`;
- czyta geometrię zapisaną przez aktualny `MarketCaptureService`;
- normalizuje współrzędne, więc nie zakłada jednego rozmiaru ani orientacji ekranu;
- w szczegółach przedmiotu próbuje przypisać wartości do kolumn `Price` i `Amount` osobno dla `Sell Orders` oraz `Buy Orders`;
- na liście rynku próbuje połączyć nazwę i cenę z tego samego wiersza;
- zwraca poziom pewności i ostrzeżenia zamiast udawać, że niepewny odczyt jest poprawny.

## Czego jeszcze nie robi

- nie rozpoznaje enchantmentu `.1`–`.4` z kolorów kropek;
- nie rozpoznaje ikon przedmiotów ani jakości;
- nie zapisuje jeszcze wyników parsera do bazy ani nie pokazuje ich w interfejsie.

To celowo pierwszy, odizolowany etap. Nie zmienia działającego przechwytywania MediaProjection, ML Kit ani bazy SQLite.

## Następny krok

Po dodaniu pliku i kompilacji podepniemy parser do okna „Diagnostyka OCR”, aby przy każdym zapisanym zrzucie pokazywał wykryty typ ekranu i proponowane wiersze. Dopiero po sprawdzeniu tych wyników będziemy dopasowywać heurystyki do kolejnych zrzutów.
