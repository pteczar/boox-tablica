# Plan rozwoju tablicy (stan: 2026-12-12)

## Co jest zrobione i potwierdzone przez użytkownika

| Element | Stan |
|---|---|
| Kreska pokrywa się z podglądem 1:1 | **OK** — przyczyna: kafel kotwiczony we współrzędnych widoku; brakowało 62 px paska statusu |
| Igiełki (predykcja podglądu) | **OK** — maskowane naszymi kaflami w trakcie kreski |
| Osad/stemple po wypychaniu | **OK** w stanie bieżącym |
| Tempo pisania | **OK** |
| Pierwsza kreska po starcie procesu | **poprawiona** (sesja bez timera + rozgrzewka panelu), resztka opóźnienia = **niskipriorytet**, na koniec |
| Repo, CI-lite, issue tracker | `github.com/pteczar/boox-tablica` + Project „Tablica BOOX" |

## Priorytety

### P1 — Tablica u widzów (issue #7)
Cel: uczestnicy spotkania widzą tablicę w przeglądarce, **zero instalacji**.
- serwer WebSocket w aplikacji (port lokalny, QR z adresem),
- strona HTML + `<canvas>`, render wektorowy (punkt po punkcie),
- protokół: `stroke_start` / `stroke_point` / `stroke_end` / `undo` / `clear` / `page`,
- punkt odbioru: punkty z `PenReader` (już mamy), wysyłka w partiach co ~16 ms,
- kryterium: 5 minut pisania bez rozjazdu i bez rosnącego opóźnienia u widza.

### P2 — Narzędzia
- kolory i grubości (paleta, nie 7 stylów systemowych),
- gumka (cała kreska, potem fragmenty),
- cofanie/ponawianie,
- strony (next/prev, numer widoczny u widzów).

### P3 — Przestrzeń i współpraca
- nieskończona przestrzeń (pan/zoom, wspólny układ współrzędnych),
- karteczki, strzałki, lasso,
- wskaźnik laserowy,
- włączanie/wyłączanie udostępniania z tabletu.

## Decyzje techniczne (obowiązujące)
1. **Wektory, nie piksele** — źródłem prawdy są punkty z `PenReader`; render na tablecie (warstwa odręczna) i u widza (`canvas`) z tego samego strumienia.
2. **Sesja odręczna bez timera** — zamykana tylko przy wyjściu z aplikacji.
3. **Rozgrzewka panelu przy starcie** — jedna, 16×16 px, z wyczyszczeniem rogu.
4. **Nie ruszać** rzeczy, które działają: brak macierzy na kaflu (tylko offset 62 px), brak czyszczenia w trakcie kreski.
5. **Jedna zmiana na raz**, osobny branch, pomiar przed/po, revert przez `git revert` (historia decyzji zostaje).

## Otwarte ryzyka
- Udostępnianie okna w Meet/Zoom/Teams: trzeba sprawdzić, czy przeglądarka widzów jest wystarczająco płynna przy 38 Hz panelu (na e-inku to nie problem, u widza może być).
- Rozgrzewka/zimny start zależy od procesu — po restarcie aplikacji pierwsza kreska znowu płaci ten koszt.
- Panel MOA: 4 doradcy (DeepSeek Pro, Gemini Neon, Gemini Hydrogen, Gemini Flash Lite) + agregator DeepSeek Flash — koszt na turę wyższy, używać do „rozkmin", nie do rutynowych pytań.
