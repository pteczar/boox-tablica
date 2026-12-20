# Evidence — P1 viewer (#10, #11)

| File | What it shows |
|---|---|
| `viewer-snapshot-reconnect.png` | Browser viewer after the tablet app was force-stopped and restarted (reconnect). One stroke on canvas, HUD `live`, `1 strokes` — no duplicates. |
| `qr-dialog.png` | Tablet screen with the QR dialog opened from the "QR" button. The QR decodes to `http://192.168.100.144:8080/`. |

## How these were verified

- Snapshot on connect: fresh curl on `/stream` returns 122 frames (1 `start` with `"sn":1`, 120 `pt`, 1 `end`) with no live drawing involved.
- Viewer on fresh load: 823 dark pixels inside bounding box `[630,756]–[1230,936]` — identical to the live-drawn stroke.
- Reconnect: after the app restart the page showed `reconnecting…`, then `live` again; `window.__board = {opens:2, starts:2, resets:2}` while the canvas held exactly one stroke (dedupe by stroke id).
- QR: decoded from the screenshot with ZXing → `http://192.168.100.144:8080/`.
