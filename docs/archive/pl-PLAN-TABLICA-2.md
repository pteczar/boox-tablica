# PLAN-TABLICA-2 — plan po panelu analitycznym (2026-12-12)

Dokument zbiorczy po czterech niezależnych analizach: archeologia kodu (7 wersji), analiza API SDK,
analiza dokumentacji (inksdk / BooxUltimatum / draw-in-boox) i projekt protokołu pomiarowego.
Zastępuje wcześniejsze plany eksperymentalne (PLAN, PLAN-TABLICA).

---

## 1. Stan faktyczny

| Wariant | Co robi | Ocena użytkownika | Status |
|---|---|---|---|
| v8backup | tylko własna bitmapa, publikacja po odłożeniu | kreska po odłożeniu, duch podglądu | historia |
| GOOD | + publikacja co 33 ms, freeze podglądu, filtr skoków | „czysto po odłożeniu" | historia |
| v11 | tusz sprzętowy w trakcie, własna warstwa po odłożeniu | brak cytatu | historia |
| **C** | podgląd sterownika ON + własna warstwa **nadpisująca podgląd co 12 ms** | „brak opóźnienia, są igiełki", po masce: **„prędkość dobra, brak opóźnień"** | **ZAAKCEPTOWANY = v1.0** |
| C + `waitForUpdateFinished` | C + bariera pomiarowa | „prędkość dobra" | do usunięcia |
| FED-proba / FED-hold | evdev + `startStroke/addStrokePoint/finishStroke` | „prawie zniknęło… potem rośnie", „bardzo źle" | **ODRZUCONY** |

### Zmierzone (wariant C, 22 kreski, 2026-12-12)
- `C_PANEL_WAIT` 0,3–1,6 ms — płasko, panel nie zbiera zaległości w tej konfiguracji
- `V10_END` 53–1655 ms = **czas trwania kreski**, nie opóźnienie (390–520 pkt/s, stabilnie)
- `POST_MS` 13,3–13,7 ms = kadencja pętli publikującej (sleep 12), `INV_MS` 0,2 ms = wywołanie asynchroniczne
- `WIEK_TUSZU` 0,0 ms — **metryka martwa** przy `USE_EVDEV=false` (czyta `PenReader.lastKernelMs`)

---

## 2. Cztery wnioski, które zmieniają obraz

### 2.1 Hack na igiełki w C — mechanizm potwierdzony w kodzie
Maska w trakcie rysowania to nie filtr punktów, a **podmiana pikseli**:
`lockCanvas(rect)` → `drawBitmap(buffer, rect, rect)` (cały prostokąt: tło + kreska) →
`invalidate(rect, HAND_WRITING_REPAINT_MODE)`. Igiełki w już pokrytym obszarze zostają
nadpisane czystymi pikselami. Ograniczenie: maskujemy tylko to, co **za** rysikiem —
igiełka z predykcji wyprzedzającej pióro powstaje przed maską, dlatego na zakrętach coś prześwituje.

Do tego sprzątanie po odłożeniu: `setRawDrawingEnabled(false)` → `setScreenHandWritingPenState(3)`
(PEN_PAUSE) → `end()` (renderAll + regionalny GU) → re-enable po 150 ms; `onPenUpRefresh` domyka obszar.

`setFilterRepeatMovePoint(true)` i odsiew `d>40` **nie są** maską igiełek — działają na naszym strumieniu,
nie na podglądzie sterownika.

### 2.2 Tryb odświeżania maski może być nieaktywny na 5C
Dokumentacja: `HAND_WRITING_REPAINT_MODE` (524290) **„works only on monochrome screens and is off on colour ones"**.
Note Air 5C jest kolorowy. Logi nie pokazują błędu (wywołanie jest asynchroniczne, `INV_MS` 0,2 ms),
więc nie wiemy, czy panel dostaje ten tryb, czy cichy fallback. **To trzeba zmierzyć** — bez tego nie wiemy,
na czym stoi efekt, który zaakceptowałeś, i co się stanie po dodaniu kolorów.

### 2.3 FED prawdopodobnie w ogóle nie rysował warstwą sterownika
Dokumentacja (FW 4.3): wywołania `startStroke/addStrokePoint/finishStroke` **zwracają 0 i nic nie rysują**;
`moveTo/quadTo` „są przyjmowane, ale nie rysują". Jeśli tak, to w FED widziałeś **wyłącznie naszą bitmapę** —
dlatego „brak igiełek" (podglądu nie było wcale) i dlatego czuć było opóźnienie (nasza ścieżka, 12–17 ms na klatkę).
To tłumaczy też, dlaczego po wstrzymaniu naszych klatek zrobiło się „bardzo źle": nie było czym rysować.

**Konsekwencja: FED nie był lekarstwem na igiełki — był usunięciem podglądu.** Zamykamy temat.

### 2.4 Nie ma publicznego sposobu ukrycia podglądu bez utraty natychmiastowości
Potwierdzone dwukierunkowo: dokumentacja Onyxa („enters scribble mode, and the screen will not refresh")
i pomiar na sprzęcie („`setRawDrawingEnabled(false)` works, but kills ink fluidity").
Jedyna udokumentowana droga zastępcza: **wypchnięcie własnych pikseli do warstwy odręcznej przy zachowanym
holdzie** (`drawScreenHandWritingBitmap`, kod 1049092, pasy ≤2 MB) — oznaczona jako „do weryfikacji"
dla zwykłej aplikacji. To jedyny kandydat na „podgląd = nasze piksele bez igiełek i bez skoku schematu".

### 2.5 Pomiar musi być zewnętrzny
Wszystkie metryki aplikacyjne są ślepe na warstwę podglądu (tam, gdzie oko widzi tusz). Metoda:
**slow-motion telefonem + L = Δx / v** (odległość czoła tuszu od końcówki w tej samej klatce ÷ prędkość
końcówki z tej samej klatki). Nie wymaga synchronizacji zegarów, kalibruje się na bezruchu końcowym.
Kontrola sprzętowa: ten sam test na **BOOX Notes** — jeśli różnica >25 ms, problem jest w aplikacji.

---

## 3. Plan — dwa tory

### TOR 1: pomiar (bez zmian w kodzie, ~10–15 min pisania)
Wersja minimalna, wystarczająca do decyzji:
1. Statyw, telefon 25–35 cm prostopadle, kadr 20×8 cm, jasna opaska na piórze 5 mm od końcówki.
2. 5 kresek poziomych w tempie metronomu (≈15 cm/s), **1 s bezruchu na końcu każdej** (kalibracja zera).
3. To samo w **BOOX Notes** (kontrola sprzętowa) i w naszym C.
4. Równolegle `adb shell getevent -lt` + `logcat -v monotonic` (dekompozycja za darmo).
5. Analiza u mnie: `ffmpeg` → numpy, detekcja znacznika i czoła tuszu, `L = d/v`.

Metryki i progi:

| Metryka | Znaczenie | Próg |
|---|---|---|
| L_base | opóźnienie bazowe | ≤30 ms (Notes ≤20) |
| L_peak | to, co oko widzi jako „kreska ucieka" | ≤80 ms |
| T_update | okres odświeżania tuszu | ≤40 ms |
| stutter | % klatek bez przyrostu tuszu przy ruchu | <5% |
| T_catchup | dogonienie po odłożeniu | ≤100 ms |
| trend | regresja L_base po 12 min pisania | ≤2 ms/min |

Sesja narastania (12 min, próbki co 2 min) **tylko jeśli** wersja minimalna pokaże, że jest co badać.

### TOR 2: produkt (na bazie C, bez ruszania ścieżki rysowania)
1. **v1.0 = C zamrożone**: usunąć barierę `waitForUpdateFinished`, martwe flagi (`LIVE_PARTIAL`, `needPost`),
   odsiew `d>40`, logi V8_/V10_, przyciski testowe. Zero zmian w rysowaniu i masce.
2. **Kolory i grubości** — pióro, marker, gumka; najpierw sprawdzić, czy maska w ogóle działa na kolorze (2.2).
3. **Nieskończona przestrzeń i strony** — kamera/przesuwanie; tu `A2`/fast mode dla gestów jest OK (nie dla pisania).
4. **Strumień dla widzów** — WebSocket + strona w przeglądarce; zero instalacji u odbiorców.
   Kreski idą z naszej warstwy (czyste), nie z podglądu.
5. **On/off sharingu z Booxa** — przycisk w aplikacji.

---

## 4. Eksperymenty na C — kolejność i ryzyko

Wszystkie po pomiarze bazowym, każdy osobno, każdy z pomiarem przed/po.

| # | Zmiana | Hipoteza | Ryzyko |
|---|---|---|---|
| **E1** | A/B trybu maski: `HAND_WRITING_REPAINT_MODE` vs `DU` vs `ANIMATION` | na 5C tryb piórkowy może być nieaktywny; być może `DU` daje równie szybko i działa na kolorze | zerowe (jedna stała) |
| **E2** | `setScreenHandWritingRegionConfig` z **dokładnie naszą szerokością i stylem** (PENCIL, width = nasza) | igiełki biorą się z rozjazdu szerokości podglądu i atramentu — najlepiej udokumentowana recepta | zerowe |
| **E3** | koniec re-armu toru na każdą kreskę: bez `setRawDrawingEnabled(false)`+150 ms; domknięcie stanem pióra (0/3) | re-arm = 2 zmiany schematu na kreskę i restart predykcji; dokumentacja: 200 ms (500 ms na kolorze) — to jest „lag między szybkimi kreskami" | niskie |
| **E4** | `holdDisplay(true, HAND_WRITING_REPAINT_MODE, 60000)` + `setUpdListSize(8)` na sesję, release po 1 s bezczynności | sterownik robi periodyczne pełne odświeżenia, które zjadają zapas | średnie (ghosting) |
| **E5** | `drawScreenHandWritingBitmap` — push naszej bitmapy do warstwy odręcznej przy zachowanym holdzie | jedyna droga do „podgląd = nasze piksele" bez utraty natychmiastowości | wysokie (nieznana semantyka, limit 2 MB/pas) |

### Czego NIE robimy (potwierdzone ślepe uliczki)
`lockHardwareCanvas` (SIGABRT), `setLimitRect(0,0,1,1)` (zabija wejście), `setRawDrawingRenderEnabled(true)`
(podwójna linia), A2 dla pisania, zmiana `SCHEME_*` globalnie, `setFilterRepeatMovePoint` jako lek na igiełki,
7 stylów jako lek, `waitForUpdateFinished` w każdej klatce na wątku UI, dalsze dokręcanie `setPostInputEvent`/
`setPenUpRefreshTimeMs`, powrót do FED bez zmiany po stronie sterownika.

---

## 5. Decyzje do podjęcia
1. Czy robimy pomiar kamerą (TOR 1) teraz, czy najpierw E2+E3 i ocena odczuciem.
2. Czy v1.0 zamrażamy jako C bez bariery pomiarowej (rekomendacja: tak, natychmiast — to działa).
3. Czy kolory robimy przed strumieniem dla widzów (rekomendacja: kolory najpierw, bo maska może się na nich wysypać).
