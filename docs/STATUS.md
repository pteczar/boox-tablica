# STATUS — BOOX Note Air 5C / whiteboard (as of 2026-12-12, ~01:20)

## Hardware / system
- BOOX Note Air 5C, Android 15 (SDK 35), firmware **4.3.1** (`2026-12-05_00-55_4.3.1-rel_1204_e6f0bcd6f`).
- adb: `C:/Users/JobSearch/AppData/Local/Android/Sdk/platform-tools/adb.exe`, serial `e5775c75`.
- **BOOX freezes sideloaded apps** (App Freeze): after a restart it can disable the package → `pm enable pl.teczar.onyxspike`.

## What works (verified on hardware)
- Stylus input via `TouchHelper.create(surface, FEATURE_APP_PEN_TOUCH_RENDER, cb)` on a `SurfaceView`:
  ~500 Hz, lists of 200–1700 points, zero crashes.
- The hidden API block is bypassed in the app: `hiddenapibypass:4.3` + `addHiddenApiExemptions("")` in `SpikeApp.attachBaseContext`.
- Drawing: hardware preview during the stroke + our own stroke after the stylus is lifted, **clean after lift-off** (state accepted by the user).
- Render thread + dirty-rectangle publication (used in the target variant; verified with a self-test: 29 frames, no ANR).
- Self-test without the stylus: `am start ... --ez selftest true`.

## What does NOT work / open
- **Needles (short perpendicular spurs) visible while drawing** — a hardware preview artifact.
  Did not help: `setFilterRepeatMovePoint(true)`, regional and full GC, filtering out jumps >40 px, `render=false`.
  `setLimitRect(0,0,1,1)` **kills input** — do not use it.
  Leads from the web: firmware 4.3 (reports of "weird lines connecting points"), magnets in the case, pen calibration, pen tip type.
- Color pen: not started (the stroke has to be stable first).

## Files
- Project: `C:/Users/JobSearch/AppData/Local/hermes-workspace/boox-screen/spike/onyxpen/`
- **Reference point (works, clean after lift-off): `app/src/main/java/pl/teczar/onyxspike/MainActivity.GOOD.java.txt`**
- Earlier variants: `MainActivity.v8backup.java.txt`, `MainActivity.v11.java.txt`
- Product plan: `PLAN-TABLICA.md`; architecture: skill `boox-eink-android-app` + `references/live-whiteboard-architecture.md`
- Reference photos: `photo/` (p1, p2 — first artifacts; latest.jpg — needles)

## MEASURED 2026-12-12 (after the day's tests)
| Item | Measurement |
|---|---|
| Stylus input (evdev → app) | 0,6–0,8 ms (max 9 ms) |
| Frame upload (lockCanvas) | 17 ms — waiting for the compositor |
| Panel refresh | ~26 ms (38 Hz) |
| Ink age at the moment of publication | 2–3 ms |

**Ceiling of our own path ≈ 40–50 ms. Hardware preview ≈ 0 ms.**

Disproved by tests: it is NOT pressure (light = hard press, the same number of needles), NOT the pen tip type (7/7 have needles),
NOT firmware (the system Notes app is clean). Needles = prediction in the driver preview, more of them on turns.
There is no prediction switch in TouchHelper. `setScreenHandWritingRegionConfig` (StrokeConfig) works and helps slightly,
but it has no pressure field. No effect: setPostInputEvent(false), setPenUpRefreshEnabled(true), 2,2 px stroke,
EpdDeviceManager.setUpdateMode(ANIMATION), SCHEME_SCRIBBLE, ANIMATION_MONO, HAND_WRITING_REPAINT_MODE.
`lockHardwareCanvas` = native SIGABRT in libhwui. `NeoPenConfig` does not exist in SDK 1.5.9.

## E5 — REFERENCE SETUP (2026-12-12 15:10): pushing a bitmap into the handwriting layer
Reference file: `MainActivity.E5-ref.java.txt`. APK installed 15:11.
- Stylus from evdev (`USE_EVDEV=true`), the driver preview draws by itself during the stroke.
- Session: `setScreenHandWritingPenState(surface,1)` → `enterScribbleMode(surface)` → state `2`; closing after 1,2 s: `3` → `0` → `leaveScribbleMode`.
- Our pixels: `drawScreenHandWritingBitmap(tile, Point)` — **`ok=true`**, strips ≤1,6 MB, pushed **once after the stylus is lifted**.
- Measured: `PUSH_AGE avg=0.8 ms` (kernel → push), ~120 pushes/s directly from the stylus thread.
- **User assessment (version with pushes during the stroke):** "pod względem igiełek oraz opóźnienia jest dobrze" ("in terms of needles and latency it is good"),
  but "powstają dwie kreski, po jakimś czasie ta druga znika" ("two strokes appear, after a while the second one disappears") — duplication.
- **Reference version:** no pushes during the stroke, push only on pen-up (the only change concerns duplication).
- **Established:** pen states `1`/`2` **enable the driver preview** (it reads the stylus on its own). Disabling the states
  (`enterScribbleMode` alone + push) removes the duplication but **takes away the fast path** — "teraz są opóźnienia" ("now there is latency"). That is not the way.
- To be solved: the second line when the preview is enabled. Suspicion: our bitmap lands in a different place than the preview
  (view→EPD coordinate mapping, formula from FED: `epdX = 62 + y`, `epdY = 1860 - y`). To be checked before further attempts.

## E2/E3/look-ahead-mask experiments (2026-12-12 14:40–14:50) — ALL FAILED
Base: variant C. Each test separately, user assessment.
- **E2** (driver preview with a width of 3,4 px = the middle of our stroke, `setScreenHandWritingRegionConfig`):
  needles **unchanged** ("igiełki nadal są" — "the needles are still there").
- **E3** (end of the re-arm of the path on every stroke; a single pen session closed after 1,2 s, state 3→0):
  needles unchanged, and **cleanup after lift-off clearly slower** ("trwa dość długo teraz zanim znikną" — "it takes quite a while now before they disappear").
  Conclusion: freezing the preview (`setRawDrawingEnabled(false)` + PEN_PAUSE + 150 ms) is necessary.
- **Mask pushed ahead of the stylus** (dirty rect +14 px in the direction of movement): it **wipes the real preview ink
  ahead of the tip** — "znika to co napisałem, ale nie wszystko" ("what I wrote disappears, but not all of it"). Rejected.
Overall conclusion: the mask works **only behind the stylus**; the area ahead of the tip contains correct prediction ink,
so any painting "in advance" removes what the user wrote. The needles cannot be removed from the outside
without destroying the stroke. The version was restored bit for bit to `MainActivity.C.java.txt` (trial copy: `MainActivity.E2-E3-proba.java.txt`).

## FED (feeding the handwriting layer with our own points) — verified and closed 2026-12-12
`EpdController.startStroke/addStrokePoint/finishStroke` + `setScreenHandWritingPenState` (transaction codes 16711697–9, 16711693)
**work** (the stroke draws without needles — the driver does not read the stylus, so there is no prediction).
**CORRECTION 2026-12-12 (FW 4.3 documentation):** `startStroke/addStrokePoint/finishStroke` **return 0 and draw nothing**,
and `moveTo/quadTo` "are accepted but do not draw". So in FED **only our bitmap** was visible —
hence "no needles" (there was no preview at all) and hence the latency that was felt. FED was not a cure for the needles,
only the removal of the preview. Mapping computed once
(`epdX = 62 + y`, `epdY = 1860 - y`, consistent with the matrix from the documentation). Prediction on our side (20 ms look-ahead,
12 px limit) almost removes the perceptible latency.

**Why rejected:** the latency grows while writing and shrinks after a pause. Measured on 23 strokes: cost per point
1,48–2,02 ms, ink age 2,6–4,2 ms, `startStroke` 0,4–3,5 ms, `finishStroke` 0,5–5,8 ms — **flat, no trend**.
After eliminating the second stream of refreshes (our frames paused during the stroke, the stroke drawn in once
after lift-off) the user: "jest bardzo źle, to nie ta droga" ("it is very bad, that is not the way"). Conclusion: the queue builds up in the e-ink controller, out of the API's reach.

## VARIANT C — ACCEPTED (2026-12-12, ~13:30)
`USE_EVDEV=false` + `LIVE_PARTIAL=true`, `InkRender` thread every 12 ms, REGION OFF, `HAND_WRITING_REPAINT_MODE`.
The driver preview gives zero latency to the eye, and every point goes at the same time to our layer (`surface.move`
in `onRawDrawingTouchPointMoveReceived`) — that is the layer the viewers see, so the needles do not reach the stream.
User verification: **"brak opóźnienia, jest ok pod tym względem, są te igiełki"** ("no latency, it is ok in that respect, the needles are there"), **"kreski podwójnej nie widzę"** ("I do not see a double stroke").
Backup: `MainActivity.C.java.txt`.

## Next step (to be decided)
1. **A) Driver preview** (`USE_EVDEV=false`, `LIVE_PARTIAL=false`): zero latency, needles only while drawing, clean after lift-off.
2. **B) Our own drawing** (`USE_EVDEV=true`): no needles, ~40–50 ms (measured ceiling).
3. Alternatively: move on to phase 1 of the whiteboard (colors, pages, WebSocket) and come back to the A/B dispute at productization.
