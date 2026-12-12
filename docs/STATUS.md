# STATUS — BOOX Note Air 5C / tablica (stan na 2026-12-12, ~01:20)

## Sprzęt / system
- BOOX Note Air 5C, Android 15 (SDK 35), firmware **4.3.1** (`2026-12-05_00-55_4.3.1-rel_1204_e6f0bcd6f`).
- adb: `C:/Users/JobSearch/AppData/Local/Android/Sdk/platform-tools/adb.exe`, serial `e5775c75`.
- **BOOX zamraża sideloadowane apki** (App Freeze): po restarcie potrafi wyłączyć pakiet → `pm enable pl.teczar.onyxspike`.

## Co działa (sprawdzone na sprzęcie)
- Wejście rysika przez `TouchHelper.create(surface, FEATURE_APP_PEN_TOUCH_RENDER, cb)` na `SurfaceView`:
  ~500 Hz, listy po 200–1700 pkt, zero kraks.
- Blokada hidden API obejta w aplikacji: `hiddenapibypass:4.3` + `addHiddenApiExemptions("")` w `SpikeApp.attachBaseContext`.
- Rysowanie: podgląd sprzętowy w trakcie + własna kreska po odłożeniu rysika, **po odłożeniu czysto** (stan zaakceptowany przez użytkownika).
- Wątek renderujący + publikacja brudnego prostokąta (używane w wariancie docelowym; sprawdzone samotestem: 29 klatek, bez ANR).
- Samotest bez rysika: `am start ... --ez selftest true`.

## Co NIE działa / otwarte
- **Igiełki (krótkie prostopadłe wypustki) widoczne w trakcie rysowania** — artefakt podglądu sprzętowego.
  Nie pomogły: `setFilterRepeatMovePoint(true)`, GC regionalne i pełne, odsiew skoków >40 px, `render=false`.
  `setLimitRect(0,0,1,1)` **zabija wejście** — nie używać.
  Tropy z sieci: firmware 4.3 (raporty „weird lines connecting points"), magnesy w etui, kalibracja pióra, styl pisaka.
- Kolorowe pióro: nierozpoczęte (najpierw musi być stabilna kreska).

## Pliki
- Projekt: `C:/Users/JobSearch/AppData/Local/hermes-workspace/boox-screen/spike/onyxpen/`
- **Punkt odniesienia (działa, czysto po odłożeniu): `app/src/main/java/pl/teczar/onyxspike/MainActivity.GOOD.java.txt`**
- Wcześniejsze warianty: `MainActivity.v8backup.java.txt`, `MainActivity.v11.java.txt`
- Plan produktu: `PLAN-TABLICA.md`; architektura: skill `boox-eink-android-app` + `references/live-whiteboard-architecture.md`
- Zdjęcia referencyjne: `photo/` (p1, p2 — pierwsze artefakty; latest.jpg — igiełki)

## ZMIERZONE 2026-12-12 (po testach dnia)
| Element | Pomiar |
|---|---|
| Wejście rysika (evdev → aplikacja) | 0,6–0,8 ms (max 9 ms) |
| Wgranie klatki (lockCanvas) | 17 ms — czeka na kompozytor |
| Odświeżenie panelu | ~26 ms (38 Hz) |
| Wiek tuszu w chwili publikacji | 2–3 ms |

**Sufit ścieżki własnej ≈ 40–50 ms. Podgląd sprzętowy ≈ 0 ms.**

Obalone testami: to NIE ciśnienie (lekki = mocny nacisk, tyle samo igiełek), NIE styl (7/7 ma igiełki),
NIE firmware (systemowy Notes czysty). Igiełki = predykcja w podglądzie sterownika, więcej przy zakrętach.
Brak przełącznika predykcji w TouchHelper. `setScreenHandWritingRegionConfig` (StrokeConfig) działa i lekko pomaga,
ale nie ma pola ciśnienia. Bez efektu: setPostInputEvent(false), setPenUpRefreshEnabled(true), kreska 2,2 px,
EpdDeviceManager.setUpdateMode(ANIMATION), SCHEME_SCRIBBLE, ANIMATION_MONO, HAND_WRITING_REPAINT_MODE.
`lockHardwareCanvas` = native SIGABRT w libhwui. `NeoPenConfig` nie istnieje w SDK 1.5.9.

## E5 — SETUP REFERENCYJNY (2026-12-12 15:10): push bitmapy do warstwy odręcznej
Plik referencyjny: `MainActivity.E5-ref.java.txt`. APK wgrany 15:11.
- Rysik z evdev (`USE_EVDEV=true`), podgląd sterownika rysuje sam w trakcie kreski.
- Sesja: `setScreenHandWritingPenState(surface,1)` → `enterScribbleMode(surface)` → stan `2`; domknięcie po 1,2 s: `3` → `0` → `leaveScribbleMode`.
- Nasze piksele: `drawScreenHandWritingBitmap(tile, Point)` — **`ok=true`**, pasy ≤1,6 MB, wypychane **raz po odłożeniu rysika**.
- Zmierzone: `PUSH_AGE avg=0.8 ms` (jądro → push), ~120 pushy/s bezpośrednio z wątku rysika.
- **Ocena użytkownika (wersja z pushami w trakcie kreski):** „pod względem igiełek oraz opóźnienia jest dobrze",
  ale „powstają dwie kreski, po jakimś czasie ta druga znika" — dublowanie.
- **Wersja referencyjna:** bez pushy w trakcie, push tylko na pen-up (zmiana wyłącznie w kwestii dublowania).
- **Ustalone:** stany pióra `1`/`2` **włączają podgląd sterownika** (czyta rysik samodzielnie). Wyłączenie stanów
  (sam `enterScribbleMode` + push) usuwa dublowanie, ale **odbiera szybką ścieżkę** — „teraz są opóźnienia". Nie tędy droga.
- Do rozwiązania: druga linia przy włączonym podglądzie. Podejrzenie: nasza bitmapa trafia w inne miejsce niż podgląd
  (mapowanie współrzędnych widok→EPD, wzór z FED: `epdX = 62 + y`, `epdY = 1860 - y`). Do sprawdzenia przed dalszymi próbami.

## Eksperymenty E2/E3/maska-wyprzedzająca (2026-12-12 14:40–14:50) — WSZYSTKIE NIEUDANE
Baza: wariant C. Każdy test osobno, ocena użytkownika.
- **E2** (podgląd sterownika szerokością 3,4 px = środek naszej kreski, `setScreenHandWritingRegionConfig`):
  igiełki **bez zmian** („igiełki nadal są").
- **E3** (koniec re-armu toru na każdą kreskę; jedna sesja pióra domykana po 1,2 s, stan 3→0):
  igiełki bez zmian, a **sprzątanie po odłożeniu wyraźnie wolniejsze** („trwa dość długo teraz zanim znikną").
  Wniosek: zamrożenie podglądu (`setRawDrawingEnabled(false)` + PEN_PAUSE + 150 ms) jest potrzebne.
- **Maska wysunięta przed rysik** (dirty rect +14 px w kierunku ruchu): **wyciera prawdziwy tusz podglądu
  przed grotem** — „znika to co napisałem, ale nie wszystko". Odrzucone.
Wniosek zbiorczy: maska działa **wyłącznie za rysikiem**; obszar przed grotem zawiera poprawny tusz predykcji,
więc każde malowanie „na zapas" usuwa to, co użytkownik napisał. Igiełek nie da się usunąć z zewnątrz
bez zniszczenia kreski. Wersja przywrócona bit w bit do `MainActivity.C.java.txt` (kopia prób: `MainActivity.E2-E3-proba.java.txt`).

## FED (karmienie warstwy odręcznej własnymi punktami) — sprawdzone i zamknięte 2026-12-12
`EpdController.startStroke/addStrokePoint/finishStroke` + `setScreenHandWritingPenState` (kody transakcji 16711697–9, 16711693)
**działają** (kreska rysuje się bez igiełek — sterownik nie czyta rysika, więc nie ma jego predykcji).
**KOREKTA 2026-12-12 (dokumentacja FW 4.3):** `startStroke/addStrokePoint/finishStroke` **zwracają 0 i nic nie rysują**,
a `moveTo/quadTo` „są przyjmowane, ale nie rysują". Czyli w FED widoczna była **wyłącznie nasza bitmapa** —
stąd „brak igiełek" (podglądu nie było wcale) i stąd odczuwane opóźnienie. FED nie był lekiem na igiełki,
tylko usunięciem podglądu. Mapowanie raz policzone
(`epdX = 62 + y`, `epdY = 1860 - y`, zgodne z macierzą z dokumentacji). Predykcja po naszej stronie (wyprzedzenie 20 ms,
limit 12 px) prawie usuwa odczuwalne opóźnienie.

**Dlaczego odrzucone:** opóźnienie rośnie w trakcie pisania i maleje po przerwie. Zmierzone na 23 kreskach: koszt punktu
1,48–2,02 ms, wiek tuszu 2,6–4,2 ms, `startStroke` 0,4–3,5 ms, `finishStroke` 0,5–5,8 ms — **płasko, bez trendu**.
Po wyeliminowaniu drugiego strumienia odświeżeń (nasze klatki wstrzymane w trakcie kreski, kreska domalowywana raz po
odłożeniu) użytkownik: „jest bardzo źle, to nie ta droga". Wniosek: kolejka narasta w kontrolerze e-inku, poza zasięgiem API.

## WARIANT C — ZAAKCEPTOWANY (2026-12-12, ~13:30)
`USE_EVDEV=false` + `LIVE_PARTIAL=true`, wątek `InkRender` co 12 ms, REGION OFF, `HAND_WRITING_REPAINT_MODE`.
Podgląd sterownika daje zero opóźnienia dla oka, a każdy punkt idzie jednocześnie do naszej warstwy (`surface.move`
w `onRawDrawingTouchPointMoveReceived`) — to tę warstwę widzą widzowie, więc igiełki nie trafiają do strumienia.
Weryfikacja użytkownika: **„brak opóźnienia, jest ok pod tym względem, są te igiełki"**, **„kreski podwójnej nie widzę"**.
Backup: `MainActivity.C.java.txt`.

## Następny krok (do decyzji)
1. **A) Podgląd sterownika** (`USE_EVDEV=false`, `LIVE_PARTIAL=false`): zero opóźnienia, igiełki tylko w trakcie, czysto po odłożeniu.
2. **B) Własne rysowanie** (`USE_EVDEV=true`): bez igiełek, ~40–50 ms (sufit zmierzony).
3. Ewentualnie: przejść do fazy 1 tablicy (kolory, strony, WebSocket) i wrócić do sporu A/B przy productyzacji.
