# Plan: pokrycie kreski (bug #1)

## Problem
W warstwie odręcznej obok właściwej kreski rysuje się **druga, równoległa**, przesunięta o kilka milimetrów.
Wszystko inne w modelu REF5 jest dobre: tempo, brak igiełek, brak osadu.

## Fakty (zmierzone, nie zgadywane)

1. **Pomiar `mapToEpd` z urządzenia** (`EPD_MAP ok=true o=(62.0,1860.0) bx=(0.0,-1.0) cx=(1.0,0.0)`):
   ```
   epd_x = view_y + 62
   epd_y = 1860 − view_x
   ```
2. **Dokumentacja `ink.md`** (BooxUltimatum, pomiary na NA6C, FW 4.3):
   - `display-to-screen matrix = [0, −1, 1860; 1, 0, 0]` — czyli **display jest obrócony względem ekranu Androida**,
   - `drawScreenHandWritingBitmap` wysyła **surowe ARGB** (`copyPixelsToBuffer`) pod `(x, y, w, h)` w układzie display,
   - pakiet transakcji ma limit **2 MB** (stąd pasy).
3. **Stan REF5**: kafel wysyłany bez obrotu, kotwica = surowe współrzędne widoku → kopia wychodzi przesunięta.

## Hipotezy

| # | Treść | Objaw, jaki daje |
|---|---|---|
| H1 | czyste przesunięcie (display ≈ screen + offset) | kopia **zawsze** równoległa, także po skosie |
| H2 | obrót 90° + przesunięcie (display ≠ screen) | kopia równoległa tylko dla kresek poziomych/pionowych; **po skosie widać zmianę kąta** |
| H3 | odbicie lustrzane + przesunięcie | kopia nachylona przeciwnie, „śmieci" przy dłuższych kreskach |

Zgłoszenie użytkownika („idealnie równolegle o kilka mm") nie rozstrzyga H1/H2, bo pisze się głównie w pionie i poziomie.

## Test rozstrzygający (jeden, tani)

Narysować **jedną długą przekątną** przez ekran (np. z `(250, 2050)` do `(1550, 350)`) oraz krótką pionową i poziomą.
- przekątna **zachowuje kąt** → H1 (wystarczy przesunięcie),
- przekątna **zmienia kąt** (albo wychodzi prostopadła) → H2 (obrót + przesunięcie),
- przekątna **nachylona przeciwnie** → H3 (odbicie).

Do tego zdjęcie ekranu i **pomiar liczbowy**, nie ocena wzrokowa: próg czerni → grupowanie pikseli → końce obu linii → `dx`, `dy`, `Δkąt`.

## Wdrożenie

1. **Jedno miejsce na transformację.** W `InkSurface` trzy stałe:
   ```java
   static final int  PUSH_OX = 0, PUSH_OY = 0;      // przesunięcie kotwicy w display
   static final int  PUSH_ROT = 0;                  // 0=brak, 90, 180, 270 (obrót treści kafla)
   static final boolean PUSH_MIRROR = false;        // odbicie poziome treści
   ```
   `pushDirty()` składa kafel wg tych stałych i wysyła `new Point(l + PUSH_OX, t + PUSH_OY)`.
2. **Kalibracja 4 przesunięć** (`KAL 4 offsety`, już w appce) → zdjęcie → wartość `PUSH_OX/OY` z pomiaru.
3. Jeśli wyjdzie H2 — dodatkowo `PUSH_ROT = 90` i kotwica przeliczana z macierzy display:
   ```
   dla prostokąta (l,t,r,b):  display_x = t + 62,  display_y = 1860 − r
   ```
4. **Weryfikacja końcowa**: przekątna + pion + poziom, zdjęcie, pomiar `|dx|+|dy| ≤ 2 px` i `Δkąt ≤ 1°`.

## Kryteria akceptacji
- jedna kreska (bez kopii) dla pionu, poziomu i przekątnej,
- tempo z REF5 bez zmian (`PUSH_AGE ≤ 1 ms`, brak narastania opóźnienia),
- brak osadu po odłożeniu rysika.

## Regresja
REF5 jest w tagu git `REF5`. Każda próba idzie na osobnym branchu; jeśli psuje tempo — `git checkout REF5`.

## Konsultacja Gemini (runda 3)

**Przesunięcie 62 px to pasek statusu.** Widok zaczyna się 62 px pod górną krawędzią ekranu; wysyłaliśmy współrzędne widoku jako ekranowe. 62 px ≈ 5,2 mm przy 300 PPI — dokładnie zgłaszane „kilka milimetrów". Treści kafla **nie obracamy** (potwierdzone testami: obrót dawał prostopadłe cięcie).

**Test rozstrzygający — litera „L":** długie ramię pionowe (~300 px) + krótki hak w prawo (~80 px).
- czyste przesunięcie → kształt identyczny, tylko przesunięty,
- obrót 90° → długie ramię kładzie się poziomo, hak zmienia kierunek.

**Alternatywna ścieżka (jeśli przesunięcie nie wystarczy): `handwritingRepaint(view, rect)`.** Na ekranie kolorowym ma więcej sensu niż wstrzykiwanie bitmapy: renderuje kreskę w normalnym potoku Androida (poprawne kolory i antyaliasing), a odświeża tylko wąski prostokąt. Kolejność: koniec kreski → wpis do własnej bitmapy z poprawioną kotwicą → `invalidate(dirtyRect)` + `handwritingRepaint` → na końcu zwolnienie warstwy raw-drawing. Przy szybkim pisaniu skumulować prostokąty z debounce 150–300 ms, żeby nie dławić kolejki EPD.

**Wniosek:** najpierw tania próba (offset 62 px, branch `fix/1-anchor-offset`). Jeśli pokrycie nie wyjdzie — przejście na `handwritingRepaint` jako ścieżkę docelową.

