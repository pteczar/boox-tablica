**Uwaga wstępna (przyczyna „stempli”):** Twoje szrafowanie wynika niemal na pewno z błędu geometrii kafla, nie z samego SDK. Dla `epd_y = 1860 - view_x` oś Y jest odwrócona: lewy górny róg kafla `(l, t, r, b)` w EPD to `(t + 62, 1860 - r)` (nie `1860 - l`), a macierz to **`[0, 1, -t, -1, 0, r]`**. Twoja macierz `[0, 1, -t, 1, 0, -l]` odbija każdy kafel lustrzanie w pionie, generując przesunięte kopie odcinków.

---

**1. Czy `drawScreenHandWritingBitmap` zastępuje piksele? Czy wypychać cały obrys co 22 ms?**
**Tak (zastępuje)** / **Nie (nie wypychaj całego obrysu).**
Funkcja nadpisuje cały zadany prostokąt w szybkim buforze EPD (A2/DU). Wypychanie pełnego obrysu kreski co 22 ms zadławi magistralę przy długich liniach (szczególnie na Kaleido 3) i zepsuje płynność. Po poprawieniu macierzy małe kafle przyrostowe dadzą czysty obraz bez spadku tempa.

**2. Jak natywne Notes utrzymują czystość przy holdzie?**
Nie wypychają bitmap z białym tłem. Używają natywnego pipeline’u JNI (`TouchHelper` / hardware A2), który dopisuje tylko nowe piksele tuszu bezpośrednio w kontrolerze EPD. Równolegle renderują wektory do widoku Androida, a po krótkiej pauzie (ok. 1–1,5 s) zamykają sesję scribble i odświeżają zmieniony obszar w `REGAL`/`AUTO`.

**3. Czy da się czyścić osad bez zamykania `scribbleMode`?**
**Nie (dla pełnego REGAL/GC).**
W trakcie `scribbleMode` kontroler blokuje fale REGAL i GC16. Możesz jedynie nadpisać obszar białą bitmapą przez `drawScreenHandWritingBitmap`, ale na Kaleido 3 zostawi to kolorowy ghosting. Prawdziwe czyszczenie wymaga wyjścia ze `scribbleMode` w przerwie.

**4. Czy stan 2 (`PEN_DRAWING`) dubluje podgląd? Czy wystarczy samo `enterScribbleMode`?**
**Nie dubluje (bez `TouchHelper`), ale jest zbędny — wystarczy `enterScribbleMode`.**
Jeśli nie aktywujesz `TouchHelper.setRawDrawingEnabled(true)`, sterownik sam nie rysuje własnego tuszu. Trzymanie stanu `2` wymusza jednak agresywny tryb panelu i potrafi kolidować z własnym pushowaniem bitmap. Do `drawScreenHandWritingBitmap` wystarczy samo `enterScribbleMode(view)`.

**5. Docelowa sekwencja:**
* **Geometria kafla:** origin EPD = `(t + 62, 1860 - r)`, macierz = `[0, 1, -t, -1, 0, r]`.
* **Pen-down:** Anuluj timer idle. Jeśli sesja jest zamknięta -> `enterScribbleMode(view)` (bez stanu 1/2).
* **W trakcie (co 16–22 ms):** Wyznacz `dirtyRect` ostatniego segmentu (+ grubość kreski + 2 px). Wytnij ten kafel z **pełnej bitmapy tablicy** (tło + stare kreski + nowy segment — wtedy biały kafel nie wycina sąsiednich linii), obróć i wywołaj `drawScreenHandWritingBitmap(tile, epdOrigin)`.
* **Pen-up:** Wypchnij ostatni kafel domykający kreskę. Nie zamykaj sesji od razu — uruchom timer idle na **1,5–2,5 s** (zamiast 150 ms zachowasz „ciepło” między kreskami; zamiast 30 s osad zniknie po każdej naturalnej pauzie).
* **Po przerwie (idle):** `leaveScribbleMode(view)` -> `EpdController.invalidate(view, accumulatedRect, UpdateMode.REGAL)` (lub `invalidate()` po ustawieniu `UpdateMode.REGAL`), co usuwa resztkowy ghosting Kaleido 3.
