**Preliminary note (cause of the "stamps"):** Your hatching almost certainly results from a tile geometry bug, not from the SDK itself. For `epd_y = 1860 - view_x` the Y axis is inverted: the top-left corner of tile `(l, t, r, b)` in EPD is `(t + 62, 1860 - r)` (not `1860 - l`), and the matrix is **`[0, 1, -t, -1, 0, r]`**. Your matrix `[0, 1, -t, 1, 0, -l]` mirrors every tile vertically, generating shifted copies of the segments.

---

**1. Does `drawScreenHandWritingBitmap` replace pixels? Should the entire outline be pushed every 22 ms?**
**Yes (it replaces)** / **No (do not push the entire outline).**
The function overwrites the whole given rectangle in the fast EPD buffer (A2/DU). Pushing the full stroke outline every 22 ms will choke the bus on long lines (especially on Kaleido 3) and ruin fluidity. Once the matrix is fixed, small incremental tiles will give a clean image without any drop in pace.

**2. How do the native Notes stay clean while holding?**
They do not push bitmaps with a white background. They use a native JNI pipeline (`TouchHelper` / hardware A2) that appends only the new ink pixels directly in the EPD controller. In parallel they render vectors into the Android view, and after a short pause (about 1–1.5 s) they close the scribble session and refresh the changed area in `REGAL`/`AUTO`.

**3. Can the residue be cleaned without closing `scribbleMode`?**
**No (for a full REGAL/GC).**
During `scribbleMode` the controller blocks REGAL and GC16 waves. You can only overwrite the area with a white bitmap via `drawScreenHandWritingBitmap`, but on Kaleido 3 that will leave colour ghosting. Real cleaning requires leaving `scribbleMode` during a break.

**4. Does state 2 (`PEN_DRAWING`) duplicate the preview? Is `enterScribbleMode` alone enough?**
**It does not duplicate (without `TouchHelper`), but it is superfluous — `enterScribbleMode` is enough.**
If you do not enable `TouchHelper.setRawDrawingEnabled(true)`, the driver does not draw its own ink by itself. However, holding state `2` forces an aggressive panel mode and can conflict with your own bitmap pushing. For `drawScreenHandWritingBitmap`, plain `enterScribbleMode(view)` is enough.

**5. Target sequence:**
* **Tile geometry:** EPD origin = `(t + 62, 1860 - r)`, matrix = `[0, 1, -t, -1, 0, r]`.
* **Pen-down:** Cancel the idle timer. If the session is closed -> `enterScribbleMode(view)` (without state 1/2).
* **During the stroke (every 16–22 ms):** Determine the `dirtyRect` of the last segment (+ stroke width + 2 px). Cut that tile from the **full board bitmap** (background + old strokes + new segment — that way a white tile does not cut out neighbouring lines), rotate it and call `drawScreenHandWritingBitmap(tile, epdOrigin)`.
* **Pen-up:** Push the last tile that closes the stroke. Do not close the session immediately — start an idle timer of **1.5–2.5 s** (instead of 150 ms you keep the "warmth" between strokes; instead of 30 s the residue disappears at every natural pause).
* **After a break (idle):** `leaveScribbleMode(view)` -> `EpdController.invalidate(view, accumulatedRect, UpdateMode.REGAL)` (or `invalidate()` after setting `UpdateMode.REGAL`), which removes the residual Kaleido 3 ghosting.
