**Error in the assumptions:**
1. You assume `drawScreenHandWritingBitmap` requires a manual rotation into display coordinates. Your tests **disproved** this: without any rotation you got a parallel line, and with a **mathematically correct** rotation to EPD (`[0,1,-t; -1,0,r]` + `toEpd(r,t)`) you got a "perpendicularly sliced line" — the classic symptom of a **double rotation**.
2. You pass view coordinates `(l, t)` instead of screen coordinates. Your `mapToEpd` log gives the offset away: `o=(62.0, 1860.0)` means the view starts at `screen_y = 62 px` (the status bar). On the Note Air 5C (300 PPI) **62 px = 5.25 mm** — exactly your "a few millimetres".

---

**1. Does the driver/SDK rotate the content?**
Yes — the SDK layer (`onyxsdk-device`) or the EPD service behind Binder (`1049092`) rotates the bitmap from screen (portrait) coordinates according to the current orientation.
A 90° rotation **cannot** masquerade as a 5 mm shift: a rotation about `(0,0)` would throw a stroke at, say, `(500, 1200)` several hundred pixels into a different area of the screen and set it perpendicular. A parallel line shifted by ~5 mm is a pure missing offset, not a rotation.

**2. Exact formula for display coordinates**
From `M = [0,-1,1860; 1,0,0]` (display→screen) the inverse is `epd_x = scr_y`, `epd_y = 1860 - scr_x`. For a view with a screen offset `(ox, oy)` (in your case `(0, 62)`):
- Display anchor: `x = t + oy`, `y = 1860 - (r + ox)` (that is exactly your `toEpd(r, t)`).
- Tile size: `w_epd = b - t`, `h_epd = r - l`.
- Content transform (view→tile): `tx = y - t`, `ty = r - x`, matrix `[0, 1, -t; -1, 0, r; 0, 0, 1]`.

Since this correct formula sliced the line, **do not use it** in `drawScreenHandWritingBitmap`. That method expects an unrotated tile `w = r - l, h = b - t` at screen coordinates: `Point(l + ox, t + oy)`. (If

*[Note: the source document ends mid-sentence at this point.]*
