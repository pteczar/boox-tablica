# NEXT SESSION — start here (state as of 2026-12-20, end of day)

Repo: `C:/Users/JobSearch/AppData/Local/hermes-workspace/boox-screen/spike/onyxpen` — branch `master`, remote `pteczar/boox-tablica`.

## 1. Git state
- Local commits ahead of origin: `94dddd1` (v16 tablet tools + NOTATKA dialog fix), `20caa5d` (v17 shapes).
- Last pushed: `4ac7141` (v15 arrows + pan/camera/ink fixes). **Push `94dddd1..20caa5d` first thing** (`git push origin master`), it was blocked in the unattended turn.
- Working tree clean.

## 2. What is deployed on the tablet (BOOX Note Air 5C, serial e5775c75, IP 192.168.100.144:8080)
- APK installed: debug build **v17-20261220-shapes** (`UI_VERSION` == viewer `VER` == `v17-20261220-shapes`).
- `adb -s e5775c75 forward tcp:18080 tcp:8080` → `http://127.0.0.1:18080/`.
- Board content on device: 1 note id 88 „persist test", 8 arrows, ~6 strokes (all test leftovers cleaned up).
- Left toolbar on tablet (screen y): KOLOR 392, GRUB 524, HL 656, GUM 788, COFNIJ 920, NOTATKA 1052, STRZALKA 1184, RECT 1308, OWAL 1440, LINIA 1572. Right column: STYL, KAL, REGION, SEL, DEL. QR at 192–342.

## 3. Tests — all green at v17 (run after every build)
```
python tools/ev_test.py      # 15/15
python tools/obj_test.py     # 82/82
python tools/persist_test.py # 17/17  (restarts the app)
python tools/tablet_test.py  # 26/26
python tools/shapes_test.py  # 50/50
```
Version checks in tests derive the expected `ver` from the served viewer.html (`const VER`), not literals — no per-release edits needed.
Build/install:
```
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
GRADLE="$HOME/.gradle/wrapper/dists/gradle-8.14.3-all/10utluxaxniiv4wxiphsi49nj/gradle-8.14.3/bin/gradle"
"$GRADLE" --no-daemon -q assembleDebug
adb -s e5775c75 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s e5775c75 shell pm enable pl.teczar.onyxspike; am force-stop; am start -n pl.teczar.onyxspike/.MainActivity
```
Debug hooks: `--ez pantest true` (synthetic two-finger pan, logs GESTURE start/end), `--ez zoomtest true`, `--ez demo true`.

## 4. FIRST THING TOMORROW — user tests the stylus on the tablet (cannot be automated)
1. **Pan (two fingers)** — the reported „obija się / sieczka" bug. Fix in `4ac7141`: gesture handlers only set `camDirty`, the InkRender thread does `repaintWorld(); pushDirty()` (previously 100–150 ms `pushDirty` on the UI thread each tick). Ask: is the e-ink feel OK now? If still banded/garbled on the panel → next step is a single `EpdController.invalidate(surface, GU)` per frame instead of 12 handwriting-layer tile pushes (the last unverified risk).
2. **Camera after restart** — persisted in SharedPreferences `cam`, restored 500 ms after start (`CAMERA_SET …` log); persisted ink loaded via `GET /api/strokes` (`LOAD_INK added=N`).
3. **Stylus tools**: KOLOR (5 colours), GRUB (3/6/12), HL (alpha 0.35 multiply), GUM (tap erase), COFNIJ (undo own last tablet stroke), NOTATKA (dialog, OK/Cancel/outside deletes), STRZALKA (drag, SNAP to notes/shapes), RECT/OWAL/LINIA (drag). Check both directions with the browser open: draw/move on tablet → see in web; draw/move in web → see on tablet (SEL + moves/arrows already verified via HTTP tests, not by stylus).
- Verified by automation only: buttons toggle (`TOOL …` logs), NOTATKA end-to-end via adb (`input text` + OK tap), viewer rect drag via CDP (`OBJ_ADD id=3728 k=rect`, tablet mirror `OBJECTS n=1 objs=9`).

## 5. Known gaps / risks after v17
- Remote highlighter strokes drawn from the browser arrive **opaque** on the tablet (`WebSink.start` carries no alpha/hl; tablet-originated HL is correct end-to-end).
- Tool state is tablet-local (not synced viewer ↔ tablet); SEL keeps priority over all tools.
- Shapes/arrows appear only after the objects-mirror refetch (brief gap after preview erase).
- `upd` is not passed through `WebSink.objMoved` (4-arg); tablet converges via identical arrowEnds + `/api/objects` refetch.
- Live pen width no longer follows pressure (exactly GRUB width, by design).
- `screencap` does not show e-ink panel artifacts → evidence = phone photo; uiautomator dump gives button bounds for adb taps.
- Unattended turns: git push and execute_code are blocked by policy; push/execute when the user is present.

## 6. What comes next (not started)
- v18+ from `docs/moa-full-functionality.md` (issues #34–#40): #34 foreground service (`connectedDevice`), #35 session panel (Start/Stop, IP+QR, access modes 403, PIN), #36 presenter/presentation mode for the viewer, #37 server-side undo/redo with author + tombstones, #38 multiple boards + PNG/PDF export + `.bak`, #39 tablet polish + viewer reconnect, #40 EPIC roadmap.
- Also open: #20–#23 (persistence attachments: images/PDF/PPTX, Drive bundle, Miro/FigJam import), #16/#24 keep open, #37/#38.
- Each feature = one wave of 3 parallel agents (BoardServer.java / viewer.html / MainActivity.java — one file per agent), then: build → 5 test suites → device check (uiautomator taps / screenshot) → commit → issue closed → push.
- If a stylus/pan issue appears: remember the rule — one thing at a time, return to the saved reference, fix small, re-test everything.

## 7. Docs / evidence
- Design: `docs/design-select-move.md` (incl. §10 changelog rows 1–6), `docs/design-cursors-notes.md`, `docs/design-persistence-attachments.md`, `docs/moa-full-functionality.md`, `docs/miro-feature-map.md`.
- Evidence: `boox-screen/photo/v15fix-restart.png`, `v16-toolbar.png`, `v17-toolbar.png`, `v17-after-rect.png`.
- Issues in gh_issues/en/: issue42 (v15), issue43 (v16 tools), issue44 (pan/camera/ink fix), issue45 (v17 shapes).
