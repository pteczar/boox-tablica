**Kluczowa przyczyna „stempli” (błąd macierzy):**
Twoje `mapToEpd` robi obrót 90° (`epd_y = 1860 - view_x`), ale macierz `[0, 1, -t, 1, 0, -l]` robi odbicie lustrzane (transpozycję bez `-1` dla osi Y). Dodatkowo lewy górny róg kafla w EPD to `Point(t + 62, 1860 - r)`, a nie `1860 - l`. Poprawna macierz dla tego obrotu to `[0, 1, -t, -1, 0, r]`. Przez ten błąd każdy kafel jest odbity i przesunięty, stemplując szrafowanie.

**1. `drawScreenHandWritingBitmap` – dokleja czy zastępuje?**
Zastępuje (nadpisuje) piksele w docelowym prostokącie bufora sprzętowego (białe tło nadpisze poprzednią treść w tym obszarze). Nie musisz wysyłać całego obrysu kreski, jeśli naprawisz macierz i origin kafla. Nie ma lekkiego API czyszczenia bez artefaktów – fizyczny osad na Kaleido 3 po szybkim nadpisaniu czerni bielą usuwa dopiero pełny przebieg (np. `GC`/`REGAL`) po wyjściu z trybu scribble.

**2. `UpdateMode.DW` na ekranie kolorowym i łączenie z `GC`:**
`DW` to szybki tryb 1-bitowy (czarno-biały) – na Kaleido 3 generuje silny osad i psuje kolory. Podczas aktywnego `scribbleMode` ustawienie `setViewDefaultUpdateMode` jest i tak pomijane przez nakładkę sprzętową. Do doczyszczania koloru używaj `UpdateMode.REGAL` (mniej migotania) lub `UpdateMode.GC`. Nie wywołuj `refreshScreenRegion(GC)` w trakcie aktywnego `scribbleMode`, bo nakładka blokuje kompozycję warstwy Androida.

**3. `handwritingRepaint(view, rect)`:**
Nie wywołuj go po każdym kaflu. `drawScreenHandWritingBitmap` wrzuca dane bezpośrednio do kontrolera EPD. `handwritingRepaint` wymusza synchronizację/przerysowanie z widokiem Androida – wywoływanie go co 22 ms zabije opóźnienie i wywoła migotanie.

**4. Stany pióra 1/2 a dublowanie kresek:**
Stan `2` (MOVE) aktywuje sprzętowy potok sterownika. Jeśli nie ograniczyłeś regionu rysika (np. pustym prostokątem w `setScreenHandWritingRegionLimit`), sterownik może dorysowywać własny podgląd. Co ważniejsze: otwarty `scribbleMode` ze stanem `2` blokuje `refreshScreenRegion(GC)` – dlatego śmieci znikają dopiero po 30 s. Do samego pushu bitmap testuj samo `enterScribbleMode` (bez stanu `2`; stan `1` zostaw tylko, jeśli FW 4.3.1 bez niego odrzuca `drawScreenHandWritingBitmap`).

**5. Przyczyna trwałego osadu i sekwencja „czysto po odłożeniu”:**
Osad utrzymuje się przez trzymanie aktywnego `scribbleMode` przez 30 s (blokada `GC`) oraz błędną macierz. Nie czekaj 30 s – zamykaj nakładkę od razu na `pen-up` (otwarcie na `pen-down` jest szybkie):
1. Wrysuj finalną kreskę na standardowy `Canvas` widoku.
2. Zamknij nakładkę: `setScreenHandWritingPenState(view, 3)` → `0` → `leaveScribbleMode(view)`.
3. Wywołaj `view.invalidate(l, t, r, b)`.
4. W kolejnej klatce (`view.post` / `Choreographer`): `refreshScreenRegion(view, l, t, r, b, UpdateMode.REGAL)` (lub `GC` dla pełnego wyczyszczenia tła).
