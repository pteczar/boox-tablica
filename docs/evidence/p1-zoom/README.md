# Evidence — #16 pan/zoom (world coords + camera)

| File | What it shows |
|---|---|
| `tablet-camera-0.5.png` | Tablet after the camera was set to `s=0.5, t=(700,500)` by the `zoomtest` hook: the stroke moved from world `(630..1230, 846..)` to screen `(1014..1315, 940..999)` and the old area is empty — the buffer is re-rendered from world-space strokes. |
| `viewer-fit-page.png` | Browser viewer following the presenter: snapshot from the same server, camera fitted to the `view` frame `(0,0,1860,2418)`. |

## Verified programmatically
- Tablet: dark pixels in the old stroke area = **0**, in the expected area = **430**, bbox `1014,940–1315,999` (matches `world*0.5 + (700,500)`).
- Viewer: after a `view` frame the camera fits the presenter's rect; stroke bbox on screen `[396,162]–[442,176]` = `world*0.0788 + (345.76,102.78)`.
- Wheel zoom: `s 0.0788 → 0.1436` around the cursor, `follow` auto-unchecks; **Fit** restores exactly the presenter's view.
- `/stream` now carries `{"t":"view","x0":0,"y0":0,"x1":1860,"y1":2418}` right after the snapshot.

## Still to confirm on the device
Two-finger pinch/drag on the tablet (real fingers) — the gesture path is implemented (`InkSurface.onTouchEvent`, `GESTURE start/end` in logcat) but needs a human hand.
