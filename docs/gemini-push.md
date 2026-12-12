**Key cause of the "stamps" (matrix error):**
Your `mapToEpd` performs a 90° rotation (`epd_y = 1860 - view_x`), but the matrix `[0, 1, -t, 1, 0, -l]` performs a mirror reflection (transposition without `-1` for the Y axis). In addition, the top-left corner of the tile in EPD is `Point(t + 62, 1860 - r)`, not `1860 - l`. The correct matrix for this rotation is `[0, 1, -t, -1, 0, r]`. Because of this error every tile is mirrored and shifted, stamping the hatching.

**1. `drawScreenHandWritingBitmap` – appends or replaces?**
It replaces (overwrites) the pixels in the target rectangle of the hardware buffer (a white background will overwrite the previous content in that area). You do not need to send the entire stroke outline if you fix the matrix and the tile origin. There is no lightweight API for artifact-free clearing – the physical residue on Kaleido 3 after rapidly overwriting black with white is only removed by a full pass (e.g. `GC`/`REGAL`) after leaving scribble mode.

**2. `UpdateMode.DW` on a colour screen and combining it with `GC`:**
`DW` is a fast 1-bit (black-and-white) mode – on Kaleido 3 it produces strong residue and spoils colours. While `scribbleMode` is active, `setViewDefaultUpdateMode` is ignored by the hardware overlay anyway. To clean up the colour use `UpdateMode.REGAL` (less flicker) or `UpdateMode.GC`. Do not call `refreshScreenRegion(GC)` while `scribbleMode` is active, because the overlay blocks Android layer composition.

**3. `handwritingRepaint(view, rect)`:**
Do not call it after every tile. `drawScreenHandWritingBitmap` pushes data directly into the EPD controller. `handwritingRepaint` forces a synchronisation/redraw against the Android view – calling it every 22 ms will kill latency and cause flicker.

**4. Pen states 1/2 vs. duplicated strokes:**
State `2` (MOVE) activates the driver's hardware pipeline. If you have not limited the stylus region (e.g. with an empty rectangle in `setScreenHandWritingRegionLimit`), the driver may draw its own preview on top. More importantly: an open `scribbleMode` with state `2` blocks `refreshScreenRegion(GC)` – that is why the garbage only disappears after 30 s. For the bitmap push alone, test plain `enterScribbleMode` (without state `2`; keep state `1` only if FW 4.3.1 rejects `drawScreenHandWritingBitmap` without it).

**5. Cause of the persistent residue and the "clean after pen-up" sequence:**
The residue persists because `scribbleMode` is held active for 30 s (the `GC` block) and because of the faulty matrix. Do not wait 30 s – close the overlay immediately on `pen-up` (opening on `pen-down` is fast):
1. Draw the final stroke onto the view's standard `Canvas`.
2. Close the overlay: `setScreenHandWritingPenState(view, 3)` → `0` → `leaveScribbleMode(view)`.
3. Call `view.invalidate(l, t, r, b)`.
4. In the next frame (`view.post` / `Choreographer`): `refreshScreenRegion(view, l, t, r, b, UpdateMode.REGAL)` (or `GC` for a full background clean-up).
