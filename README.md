# Tablica BOOX

Żywa tablica do spotkań (Meet / Zoom / Teams / Slack) na tablecie **BOOX Note Air 5C**.
Rysujesz rysikiem na tablecie — uczestnicy widzą tablicę w udostępnionym oknie przeglądarki.
Po stronie komputerów **zero instalacji**.

## Sprzęt i środowisko

| Element | Wartość |
|---|---|
| Tablet | BOOX Note Air 5C, ekran kolorowy (Kaleido 3) |
| System | Android 15 (SDK 35), firmware 4.3.1 |
| Panel | 1860 × 2480, rysik Wacom przez `/dev/input/event5` |
| SDK | onyxsdk-pen 1.5.9, onyxsdk-device 1.8.10 |
| Budowa | Gradle 8.14.3, JDK z Android Studio |

## Architektura (stan REF5)

```
/dev/input/event5 ──► PenReader (wątek) ──► InkSurface (bitmapa ARGB)
                                                   │
                                    ┌──────────────┴──────────────┐
                                    ▼                             ▼
                          warstwa odręczna sterownika      obrys dla widzów
                     drawScreenHandWritingBitmap()        (przyszłość: WebSocket)
```

Kluczowe decyzje:

- **Rysik czytamy sami** (evdev), nie przez `TouchHelper` — pełna kontrola nad punktami.
- **Podgląd sterownika zostaje włączony**, a nasze kafle bitmapy idą **razem z nim** w trakcie kreski — to one przykrywają artefakty predykcji („igiełki").
- Sesja odręczna (`setScreenHandWritingPenState` 1 → `enterScribbleMode` → 2) jest **trzymana** (~30 s / 1200 ms zależnie od wersji), bo jej zamykanie odbiera tempo.
- Kafel bitmapy wysyłany **bez transformacji** (`drawBitmap(src → dst)`, kotwica `Point(left, top)`) — każda dodana macierz psuła obraz (patrz issues).

## Znane problemy

Śledzone jako **GitHub Issues** w tym repo. Najważniejszy otwarty:

> **Druga, równoległa linia** — warstwa rysuje kopię naszej kreski przesuniętą o kilka milimetrów obok właściwej.

## Wersje

Katalog `versions/` zawiera archiwa wszystkich prób (`MainActivity.<nazwa>.java.txt`), w tym:

- `REF5` — **model referencyjny**: tempo dobre, brak śmieci, jedyny problem to druga linia,
- `E5-ref` — referencja bez wypychania w trakcie (podgląd rysuje sam),
- `C` — wariant z hackiem maski (zaakceptowany przez użytkownika jako szybki),
- `FED-proba` / `FED-hold` — ślepa uliczka (dokumentacja FW 4.3: funkcje stroke nic nie rysują),
- `GOOD`, `v11`, `v8backup` — wczesne wersje.

## Budowa i instalacja

```bash
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
~/.gradle/wrapper/dists/gradle-8.14.3-all/*/gradle-8.14.3/bin/gradle --no-daemon -q assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell am start -n pl.teczar.onyxspike/.MainActivity
```

Po restarcie tabletu pakiet bywa wyłączony: `adb shell pm enable pl.teczar.onyxspike`.

## Zasady pracy

1. **Nie ruszamy aplikacji BOOX Notes** ani jej danych.
2. Jedna zmiana na raz, mierzona. Brak zmian „na wyczucie".
3. Referencja jest zapisana jako plik i tag git — do niej wracamy, gdy eksperyment psuje tempo.
4. Wszystko lokalnie, bez chmury i bez roota.
