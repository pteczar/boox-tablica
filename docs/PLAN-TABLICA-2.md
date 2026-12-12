# PLAN-TABLICA-2 — plan after the analytical panel (2026-12-12)

Consolidated document after four independent analyses: code archaeology (7 versions), SDK API analysis,
documentation analysis (inksdk / BooxUltimatum / draw-in-boox) and measurement protocol design.
Supersedes the earlier experiment plans (PLAN, PLAN-TABLICA).

---

## 1. Actual state

| Variant | What it does | User assessment | Status |
|---|---|---|---|
| v8backup | own bitmap only, publication after pen-up | stroke only after pen-up, preview ghost | history |
| GOOD | + publication every 33 ms, preview freeze, jump filter | "clean after pen-up" | history |
| v11 | hardware ink while drawing, own layer after pen-up | no quote | history |
| **C** | ON driver preview + own layer **overwriting the preview every 12 ms** | "no latency, there are spikes (PL: igiełki)", after the mask: **"speed good, no delays"** | **ACCEPTED = v1.0** |
| C + `waitForUpdateFinished` | C + measurement barrier | "speed good" | to be removed |
| FED-proba / FED-hold | evdev + `startStroke/addStrokePoint/finishStroke` | "almost gone… then it grows", "very bad" | **REJECTED** |

### Measured (variant C, 22 strokes, 2026-12-12)
- `C_PANEL_WAIT` 0.3–1.6 ms — flat, the panel does not build up a backlog in this configuration
- `V10_END` 53–1655 ms = **stroke duration**, not latency (390–520 pts/s, stable)
- `POST_MS` 13.3–13.7 ms = cadence of the publishing loop (sleep 12), `INV_MS` 0.2 ms = asynchronous call
- `WIEK_TUSZU` 0.0 ms — **dead metric** with `USE_EVDEV=false` (it reads `PenReader.lastKernelMs`)

---

## 2. Four conclusions that change the picture

### 2.1 The spikes hack in C — mechanism confirmed in the code
The mask applied while drawing is not a point filter but a **pixel substitution**:
`lockCanvas(rect)` → `drawBitmap(buffer, rect, rect)` (the whole rectangle: background + stroke) →
`invalidate(rect, HAND_WRITING_REPAINT_MODE)`. Spikes in the already covered area get overwritten
with clean pixels. Limitation: we only mask what is **behind** the stylus —
a spike from the prediction that runs ahead of the pen is created before the mask, which is why something
still shows through on turns.

On top of that, cleanup after pen-up: `setRawDrawingEnabled(false)` → `setScreenHandWritingPenState(3)`
(PEN_PAUSE) → `end()` (renderAll + regional GU) → re-enable after 150 ms; `onPenUpRefresh` closes the area.

`setFilterRepeatMovePoint(true)` and the `d>40` rejection **are not** a spike mask — they act on our stream,
not on the driver preview.

### 2.2 The mask refresh mode may be inactive on 5C
Documentation: `HAND_WRITING_REPAINT_MODE` (524290) **"works only on monochrome screens and is off on colour ones"**.
The Note Air 5C is colour. The logs show no error (the call is asynchronous, `INV_MS` 0.2 ms),
so we do not know whether the panel receives this mode or a silent fallback. **This has to be measured** — without it we do not know
what the effect you accepted actually rests on, nor what will happen once colours are added.

### 2.3 FED probably never drew with the driver layer at all
Documentation (FW 4.3): the `startStroke/addStrokePoint/finishStroke` calls **return 0 and draw nothing**;
`moveTo/quadTo` "are accepted, but do not draw". If so, in FED you saw **only our bitmap** —
that is why there were "no spikes" (there was no preview at all) and why latency was felt (our path, 12–17 ms per frame).
This also explains why it became "very bad" after our frames were held back: there was nothing left to draw with.

**Consequence: FED was not a cure for spikes — it was the removal of the preview.** We close this topic.

### 2.4 There is no public way to hide the preview without losing immediacy
Confirmed in both directions: Onyx documentation ("enters scribble mode, and the screen will not refresh")
and measurement on hardware ("`setRawDrawingEnabled(false)` works, but kills ink fluidity").
The only documented alternative path: **pushing our own pixels into the handwriting layer while the
hold is kept** (`drawScreenHandWritingBitmap`, code 1049092, tiles ≤2 MB) — marked "to be verified"
for an ordinary application. It is the only candidate for "preview = our pixels without spikes and without a scheme jump".

### 2.5 Measurement must be external
All application metrics are blind to the preview layer (the place where the eye sees the ink). Method:
**phone slow-motion + L = Δx / v** (distance of the ink front from the tip in the same frame ÷ velocity
of the tip from the same frame). No clock synchronisation required, calibrated on the final standstill.
Hardware control: the same test on **BOOX Notes** — if the difference is >25 ms, the problem is in the application.

---

## 3. Plan — two tracks

### TRACK 1: measurement (no code changes, ~10–15 min of writing code)
Minimal version, sufficient for a decision:
1. Tripod, phone 25–35 cm perpendicular, frame 20×8 cm, bright band on the pen 5 mm from the tip.
2. 5 horizontal strokes at metronome pace (≈15 cm/s), **1 s of standstill at the end of each** (zero calibration).
3. The same in **BOOX Notes** (hardware control) and in our C.
4. In parallel `adb shell getevent -lt` + `logcat -v monotonic` (decomposition for free).
5. Analysis on my side: `ffmpeg` → numpy, marker and ink-front detection, `L = d/v`.

Metrics and thresholds:

| Metric | Meaning | Threshold |
|---|---|---|
| L_base | baseline latency | ≤30 ms (Notes ≤20) |
| L_peak | what the eye sees as "the stroke runs away" | ≤80 ms |
| T_update | ink refresh period | ≤40 ms |
| stutter | % of frames with no ink growth during motion | <5% |
| T_catchup | catch-up after pen-up | ≤100 ms |
| trend | L_base regression after 12 min of writing | ≤2 ms/min |

Build-up session (12 min, samples every 2 min) **only if** the minimal version shows there is something worth investigating.

### TRACK 2: product (on top of C, without touching the drawing path)
1. **v1.0 = C frozen**: remove the `waitForUpdateFinished` barrier, dead flags (`LIVE_PARTIAL`, `needPost`),
   the `d>40` rejection, V8_/V10_ logs, test buttons. Zero changes to drawing and the mask.
2. **Colours and widths** — pen, marker, eraser; first check whether the mask works on colour at all (2.2).
3. **Infinite space and pages** — camera/panning; here `A2`/fast mode for gestures is OK (not for writing).
4. **Stream for viewers** — WebSocket + a page in the browser; zero installation on the recipients' side.
   Strokes come from our layer (clean), not from the preview.
5. **On/off sharing from the Boox** — a button in the application.

---

## 4. Experiments on C — order and risk

All of them after the baseline measurement, each separately, each with a before/after measurement.

| # | Change | Hypothesis | Risk |
|---|---|---|---|
| **E1** | A/B of the mask mode: `HAND_WRITING_REPAINT_MODE` vs `DU` vs `ANIMATION` | on 5C the pen mode may be inactive; perhaps `DU` is just as fast and works on colour | zero (one constant) |
| **E2** | `setScreenHandWritingRegionConfig` with **exactly our width and style** (PENCIL, width = ours) | spikes come from a mismatch between preview width and ink width — the best documented recipe | zero |
| **E3** | end of the per-stroke re-arm of the track: without `setRawDrawingEnabled(false)`+150 ms; closing with pen state (0/3) | re-arm = 2 scheme changes per stroke and a prediction restart; documentation: 200 ms (500 ms on colour) — this is the "lag between fast strokes" | low |
| **E4** | `holdDisplay(true, HAND_WRITING_REPAINT_MODE, 60000)` + `setUpdListSize(8)` per session, release after 1 s of idle | the driver performs periodic full refreshes that eat the headroom | medium (ghosting) |
| **E5** | `drawScreenHandWritingBitmap` — push our bitmap into the handwriting layer with the hold kept | the only path to "preview = our pixels" without losing immediacy | high (unknown semantics, 2 MB/tile limit) |

### What we do NOT do (confirmed dead ends)
`lockHardwareCanvas` (SIGABRT), `setLimitRect(0,0,1,1)` (kills input), `setRawDrawingRenderEnabled(true)`
(double line), A2 for writing, changing `SCHEME_*` globally, `setFilterRepeatMovePoint` as a remedy for spikes,
7 styles as a remedy, `waitForUpdateFinished` in every frame on the UI thread, further tightening of `setPostInputEvent`/
`setPenUpRefreshTimeMs`, going back to FED without a change on the driver side.

---

## 5. Decisions to be made
1. Do we run the camera measurement (TRACK 1) now, or first E2+E3 and judge by feel.
2. Do we freeze v1.0 as C without the measurement barrier (recommendation: yes, immediately — it works).
3. Do we do colours before the viewer stream (recommendation: colours first, because the mask may fall apart on them).
