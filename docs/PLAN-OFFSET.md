# Plan: stroke coverage (bug #1)

## Problem
In the handwriting layer, **a second, parallel** stroke is drawn next to the real one, shifted by a few millimeters.
Everything else in the REF5 model is good: speed, no needles, no residue.

## Facts (measured, not guessed)

1. **`mapToEpd` measurement from the device** (`EPD_MAP ok=true o=(62.0,1860.0) bx=(0.0,-1.0) cx=(1.0,0.0)`):
   ```
   epd_x = view_y + 62
   epd_y = 1860 − view_x
   ```
2. **`ink.md` documentation** (BooxUltimatum, measurements on NA6C, FW 4.3):
   - `display-to-screen matrix = [0, −1, 1860; 1, 0, 0]` — that is, **the display is rotated relative to the Android screen**,
   - `drawScreenHandWritingBitmap` sends **raw ARGB** (`copyPixelsToBuffer`) at `(x, y, w, h)` in display coordinates,
   - the transaction packet has a **2 MB** limit (hence the strips).
3. **REF5 state**: the tile is sent without rotation, anchor = raw view coordinates → the copy comes out shifted.

## Hypotheses

| # | Statement | Symptom it produces |
|---|---|---|
| H1 | pure offset (display ≈ screen + offset) | copy **always** parallel, including on a diagonal |
| H2 | 90° rotation + offset (display ≠ screen) | copy parallel only for horizontal/vertical strokes; **on a diagonal the angle changes** |
| H3 | mirror reflection + offset | copy tilted the other way, "garbage" on longer strokes |

The user's report ("idealnie równolegle o kilka mm" — "perfectly parallel, by a few mm") does not settle H1/H2, because writing is mostly vertical and horizontal.

## Decisive test (one, cheap)

Draw **one long diagonal** across the screen (e.g. from `(250, 2050)` to `(1550, 350)`) plus a short vertical and a short horizontal one.
- the diagonal **keeps its angle** → H1 (an offset is enough),
- the diagonal **changes its angle** (or comes out perpendicular) → H2 (rotation + offset),
- the diagonal **tilted the other way** → H3 (reflection).

Plus a screenshot and a **numerical measurement**, not a visual judgement: black threshold → pixel clustering → endpoints of both lines → `dx`, `dy`, `Δangle`.

## Implementation

1. **One place for the transformation.** In `InkSurface`, three constants:
   ```java
   static final int  PUSH_OX = 0, PUSH_OY = 0;      // anchor offset in display
   static final int  PUSH_ROT = 0;                  // 0=none, 90, 180, 270 (tile content rotation)
   static final boolean PUSH_MIRROR = false;        // horizontal mirror of the content
   ```
   `pushDirty()` assembles the tile according to these constants and sends `new Point(l + PUSH_OX, t + PUSH_OY)`.
2. **Calibration of 4 offsets** (`KAL 4 offsety`, already in the app) → screenshot → `PUSH_OX/OY` value from the measurement.
3. If it turns out to be H2 — additionally `PUSH_ROT = 90` and the anchor recomputed from the display matrix:
   ```
   for a rectangle (l,t,r,b):  display_x = t + 62,  display_y = 1860 − r
   ```
4. **Final verification**: diagonal + vertical + horizontal, screenshot, measurement `|dx|+|dy| ≤ 2 px` and `Δangle ≤ 1°`.

## Acceptance criteria
- one stroke (no copy) for vertical, horizontal and diagonal,
- REF5 speed unchanged (`PUSH_AGE ≤ 1 ms`, no latency build-up),
- no residue after the stylus is lifted.

## Regression
REF5 is in the git tag `REF5`. Every attempt goes on a separate branch; if it breaks the speed — `git checkout REF5`.

## Gemini consultation (round 3)

**The 62 px offset is the status bar.** The view starts 62 px below the top edge of the screen; we were sending view coordinates as screen coordinates. 62 px ≈ 5,2 mm at 300 PPI — exactly the reported "a few millimeters". We do **not** rotate the tile content (confirmed by tests: rotation produced a perpendicular cut).

**Decisive test — the letter "L":** a long vertical arm (~300 px) + a short hook to the right (~80 px).
- pure offset → identical shape, only shifted,
- 90° rotation → the long arm lies horizontally, the hook changes direction.

**Alternative path (if the offset is not enough): `handwritingRepaint(view, rect)`.** On a color screen it makes more sense than injecting a bitmap: it renders the stroke through the normal Android pipeline (correct colors and anti-aliasing) and refreshes only a narrow rectangle. Order: end of stroke → write to our own bitmap with the corrected anchor → `invalidate(dirtyRect)` + `handwritingRepaint` → finally release the raw-drawing layer. With fast writing, accumulate the rectangles with a 150–300 ms debounce so as not to choke the EPD queue.

**Conclusion:** first the cheap attempt (62 px offset, branch `fix/1-anchor-offset`). If the coverage does not come out right — switch to `handwritingRepaint` as the target path.

