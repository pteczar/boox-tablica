**Błąd w założeniach:**
1. Zakładasz, że `drawScreenHandWritingBitmap` wymaga ręcznego obrotu do układu display. Twoje testy to **obaliły**: bez obrotu dostałeś linię równoległą, a przy **matematycznie poprawnym** obrocie do EPD (`[0,1,-t; -1,0,r]` + `toEpd(r,t)`) dostałeś „prostopadle pociętą linię” — klasyczny objaw **podwójnej rotacji**.
2. Podajesz współrzędne widoku `(l, t)` zamiast ekranowych. Twój log `mapToEpd` zdradza offset: `o=(62.0, 1860.0)` oznacza, że widok zaczyna się na `screen_y = 62 px` (pasek statusu). Na Note Air 5C (300 PPI) **62 px = 5,25 mm** — dokładnie Twoje „kilka milimetrów”.

---

**1. Czy sterownik/SDK obraca treść?**
Tak — warstwa SDK (`onyxsdk-device`) albo serwis EPD za Binderem (`1049092`) obraca bitmapę z układu ekranu (portrait) według bieżącej orientacji.
Rotacja 90° **nie może** udawać przesunięcia o 5 mm: obrót wokół `(0,0)` wyrzuciłby kreskę np. z `(500, 1200)` o kilkaset pikseli w inny obszar ekranu i ustawił prostopadle. Równoległa linia przesunięta o ~5 mm to czysty brak offsetu, nie obrót.

**2. Dokładny wzór dla układu display**
Z `M = [0,-1,1860; 1,0,0]` (display→screen) odwrotność to `epd_x = scr_y`, `epd_y = 1860 - scr_x`. Dla widoku z offsetem ekranowym `(ox, oy)` (u Ciebie `(0, 62)`):
- Kotwica display: `x = t + oy`, `y = 1860 - (r + ox)` (czyli dokładnie Twoje `toEpd(r, t)`).
- Rozmiar kafla: `w_epd = b - t`, `h_epd = r - l`.
- Transformacja treści (view→kafel): `tx = y - t`, `ty = r - x`, macierz `[0, 1, -t; -1, 0, r; 0, 0, 1]`.

Skoro ten poprawny wzór pociął linię, **nie używaj go** w `drawScreenHandWritingBitmap`. Ta metoda oczekuje nieobróconego kafla `w = r - l, h = b - t` pod współrzędnymi ekranu: `Point(l + ox, t + oy)`. (Jeśli
