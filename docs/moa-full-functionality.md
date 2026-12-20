## Najpierw jedna decyzja

W Meet/Zoom prawie nikt z uczestników nie wejdzie na http://192.168.x.x:8080 — i nie musi. Realny układ jest taki: tablet rysuje, na laptopie prowadzącego otwarty jest widz, a w Meet idzie udostępnienie tego okna. Produktem, który widzą ludzie, jest więc okno widza, a nie tablet. Z tego dwa wnioski: (1) inwestuj w czyste, białe, pełnoekranowe okno widza z wymuszonym follow, a nie w tunel do internetu; (2) nigdy nie udostępniaj ekranu tabletu — odświeżanie e-ink w screen share to śnieg. Publiczny tunel/VPN zostaw jako jawną decyzję na później, to nie jest P0, dopóki obcy z internetu mają nie rysować.

## 5 braków do zrobienia od razu

1. Serwer, który dożywa końca spotkania. Foreground Service z powiadomieniem, WifiLock, KeepScreenOn (tylko w sesji), wyłączona optymalizacja baterii dla appki (BOOX sam zamraża tło). Typ usługi: connectedDevice, nie dataSync — na Androidzie 15 dataSync ma limit 6 h/24 h. Bo po 2–3 min bez dotykania ekranu SSE pada wszystkim w trakcie rozmowy.

2. Panel sesji: Start/Stop, IP, QR, licznik obecnych, tryby uprawnień. Jeden ekran na tabletcie: „podgląd / laser + karteczki / pełna edycja", egzekwowane na serwerze (403), opcjonalny PIN. Plus imię widza z localStorage. Bo wejście musi zająć 5 s, a jeden przypadkowy gość nie może zamalować tablicy.

3. Czyste okno widza + „przywołaj wszystkich". Tryb prezentacji: zero pasków, białe tło, follow wymuszony, pełny ekran; host jednym przyciskiem wysyła `view` z `force`. Bo to jest jedyny obraz, który idzie w Meet — dziś udostępniasz pasek narzędzi i cudzy pan/zoom.

4. Undo/redo na serwerze + autorstwo. Stos per uid (cofam swoje), host cofa ostatnią akcję dowolnego autora; autor w metadanych kreski/karteczki/obiektu. Bo pomyłka na żywo jest pewna, a „kto to usunął" to pierwsze pytanie.

5. Domknięcie spotkania: eksport PNG/PDF + wiele tablic. PNG z bounding-boxa całej treści (nie z widocznego fragmentu), PDF przez widok do druku i Ctrl+P (zero bibliotek, działa bez internetu), nazwana tablica z datą, „Nowa tablica" bez kasowania starej, kopia przed czyszczeniem. Bo po spotkaniu zostaje jedno pytanie: „wrzucisz to na Slacka?".

## Funkcje: P0 / P1 / P2

P0 — warunek wejścia na spotkanie:
- Serwer w tle (Foreground Service, WifiLock, KeepScreenOn) + Start/Stop i status. Bez tego nie ma sesji.
- QR/URL + licznik obecnych + tryby uprawnień z 403 + PIN opcjonalny. Kontrola hosta nad tym, kto co może.
- Imiona i obecność (kto online, kto rysuje). Kursory gasną; prowadzący musi wiedzieć, kto jest.
- Reconnect: baner „rozłączono — ponawiam", blokada POST offline, powrót przez Last-Event-ID lub snapshot, komunikat przy 403/429. Cicha utrata kresek jest gorsza niż widoczny błąd.
- Undo/redo serwerowe (tombstone'y: id zostaje, wraca z nowym seq) + autor w metadanych. Pomyłki i „kto to zrobił".
- Wiele tablic: boards/<id>.json + index.json, nazwa domyślnie z datą, przełączenie = nowy epoch. Jeden board.json to jedno spotkanie.
- Eksport PNG (2x, białe tło, bez UI) i PDF przez druk. Domknięcie spotkania. Kopiowania do schowka nie obiecuj — Clipboard API nie działa na http://192.168…, tylko HTTPS/localhost; pobieranie działa zawsze.
- Naprawa zakreślacza na tabletcie (MULTIPLY/alpha). Prowadzący widzi dziś co innego niż uczestnicy — to zatruwa zaufanie do tablicy.
- Rysik-only / palm rejection. Dłoń na tablecie to nie opcja.
- Auto-kopia board.json.bak przy zapisie + wskaźnik „zapisano 12:41". Bo ludzie muszą ufać, że notatki są na dysku.

P1 — przewaga nad zwykłym udostępnianiem ekranu:
- Strony (#15) + tło strony (kropki/kratka/linie/puste, proceduralnie, per strona, migracja v1→v2). Na e-inku przeskok strony bije pan/zoom, a przy okazji daje wielostronicowy PDF i naturalne „fit page". Proporcje strony wybierz pod okno spotkania i PDF (16:10 albo A4), nie 1:1 jak tablet.
- Edycja karteczek z tabletu. Literówka nie może wymagać laptopa.
- Tablet jako laser-wskaźnik (reuse ramki cur/laser) i „przywołaj wszystkich". Host musi móc pokazać palcem.
- Duplikuj, multi-select, z-order, lock. Lock głównie po wejściu obrazów.
- Szablony (2x2, Kanban, oś czasu) jako paczki obiektów po v16. Rysowanie tabelki przed każdą rozmową to strata 3 minut.
- Wklejanie obrazu (Ctrl+V przez paste event, drag&drop) — szybsze niż upload i naturalnie wchodzi w #21.
- Wygładzanie kreski w widzu (quadratic midpoint) i rysowanie w trakcie. To jest obraz w Meet; surowe polilinie z paczek 50 ms wyglądają gorzej niż powinny.
- Miniatura / fit-to-content na tabletcie. Po 20 min nie wiesz, gdzie jesteś.
- Kursory widzów na tabletcie domyślnie wyłączone, opcjonalnie throttled 5–10 Hz — dziś potrafią mielić odświeżanie e-inku.
- Domyślny follow + jasny wskaźnik, gdy ktoś go wyłączył.

P2 — po ustabilizowaniu rdzenia:
- #21 obrazy/PDF jako podkład (PdfRenderer, 2048 px), PPTX przez PDF poza tabletem.
- #22 ZIP/Drive, #23 jednokierunkowy import Miro/FigJam.
- #12 paleta pod Kaleido 3, presety grubości, ciśnienie pióra (2–3 poziomy).
- #13 gumka obszarowa.
- Snapshoty tablicy („przywróć sprzed 5 min"), większa biblioteka szablonów.

## Pułapki e-ink i wydajności

- Repaint regionalny + AABB. Każdy stroke/note/obj trzyma policzony AABB; przerysowanie to unia starego i nowego bbox plus margines. Bez tego po 20 min `repaintRect` chodzi po 300k punktów i budżet 2 ms pada. Hash-grid dopiero powyżej ~2k elementów.
- Ruch obiektu: w trakcie przeciągania rysuj obrys, pełny obiekt po puszczeniu; zdalne ruchy throttle 6–8 Hz.
- Osobna warstwa overlay: kursory, laser, ramka selekcji i „X rysuje" nie mogą brudzić bitmapy. I tak są drobne — niech żyją poza nią.
- Gdy rysik jest na ekranie, kolejkuj zdalne zmiany. Cudze kreski wstrzykiwane pod ręką to migotanie i chaos; aplikuj po podniesieniu pióra.
- Zero pełnego flasha w trakcie pisania. Anti-ghost tylko przyciskiem, po 2 s bezczynności albo przy zmianie strony.
- Pan/zoom w trybie szybkiego odświeżania, pełny refresh po zakończeniu gestu. Uwaga: bez Onyx SDK nie sterujesz GC16/A2 wprost — to, co widzisz, to polityka per-app BOOXa, więc ustaw ją raz i sprawdź, czy nie robi duchów.
- Kolory: Kaleido 3 gasi pastele i żółty. Ciemne, nasycone, czysta biel tła; highlighter rysuj pod kreskami, w widzu alpha/multiply, na tabletcie wzór jeśli alpha niedostępna.
- Agregacja SSE: buforuj i maluj paczkami 10–15 Hz, nigdy po punkcie.
- Auto-reload po `ver` nie może odpalać się w trakcie spotkania — pokaż „nowa wersja, odśwież". Inaczej wszystkim w Meet mignie biała karta.
- Firmowe Wi-Fi z AP isolation odetnie laptop od tabletu i QR nie pomoże. Fallback: hotspot z telefonu albo USB tethering; dopisz to w UI panelu sesji.

## Czego nie robić

- Nie ruszaj HTTP+SSE i serwera jako właściciela stanu. CRDT/WebSocket to koszt bez zysku.
- Nie buduj publicznego tunelu jako P0; to osobna decyzja, nie warunek spotkania.
- Nie rób obrotu, krzywych Beziera, warstw jak w Figmie.
- Nie rób rich textu w karteczkach (pogrubienia, listy, Markdown).
- Nie rób czatu, głosowań, timerów, reakcji, awatarów — Meet/Zoom/Slack już to mają.
- Nie rób smart drawing, OCR pisma ani „AI rozpoznawania kształtów" na 2 ms budżetu.
- Nie rób kont, haseł, bazy danych; PIN sesji i uid z localStorage wystarczą.
- Nie rób dwukierunkowej synchronizacji z Miro/FigJam; jednokierunkowy import/eksport.
- Nie rób gumki pikselowej na e-inku (brudzi i mieli budżet).
- Nie rób stron przed eksportem i nową tablicą, nie rób PDF/obrazów przed stronami i lock.
- Nie ścigaj się na 60 fps na tabletcie; 60 fps ma widz.
- Nie rób globalnego undo przez OT; per-user stos + host.

## Trzy fale po v16

Zamknij najpierw v15 (strzałki) i v16 (kształty) minimalnym zakresem, bez dokładek — Fala 1 i tak dotknie tych samych plików (autor, AABB, undo).

Fala 1 (v17): „Przetrwa spotkanie" — wszystkie P0.
- Serwer: boards/ + index.json, /api/boards, epoch, read-only 403, PIN, autor w metadanych, undo/redo z tombstone'ami, testy session_test.py (przełączanie tablic, 403, reconnect po Last-Event-ID).
- Widz: baner reconnect i resync, blokada POST offline, obecność, tryb prezentacji, eksport PNG/PDF, wygładzanie.
- Tablet: Foreground Service, WifiLock, KeepScreenOn, panel sesji z QR, anti-ghost, zakreślacz, rysik-only, culling AABB, throttling.

Fala 2 (v18): „Prowadzi spotkanie" — P1.
- Strony (board.json v2 + migracja v1), tło per strona, przełączanie stron na tabletcie i w widzu, PDF wielostronicowy.
- Undo/redo rozciągnięte na obiekty/strzałki/kształty, jeśli Fala 1 objęła tylko kreski i karteczki.
- Edycja karteczek z tabletu, tablet-laser, „przywołaj wszystkich", miniatura, szablony.
- Test: pages_undo_test.py (migracja v1→v2, izolacja stron, undo na move/del).

Fala 3 (v19): „Materiały" — P2.
- #21: paste/drag&drop obrazów, PDF przez PdfRenderer jako podkład, lock/z-order.
- ZIP/Drive (#22), import CSV/PDF z Miro (#23), paleta Kaleido 3, ciśnienie, gumka obszarowa.
- Test: asset_test.py (limity, 2048 px, locked, round-trip ZIP).
