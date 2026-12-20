# Roadmap (state: 2026-12-12)

## Done and confirmed by the user

| Item | State |
|---|---|
| Stroke covers the preview 1:1 | **OK** — cause: tile anchored in view coordinates; the missing 62 px is the status bar |
| Needles (preview prediction) | **OK** — masked by our tiles during the stroke |
| Residue / stamped dashes | **OK** in the current state |
| Writing tempo | **OK** |
| First stroke after process start | **improved** (persistent session + panel warm-up); the remainder is **low priority**, revisit last |
| Repository, lite CI, issue tracker | `github.com/pteczar/boox-tablica` + project "Tablica BOOX" |

## Priorities

### Re-ordered 2026-12-20 (MoA panel, `docs/moa-zoom-files.md`)

The user asked for Miro-style panning plus documents on the board, uploads from tablet **and** PC,
Drive sync and Miro/FigJam import. Panel verdict on order:

1. **#16 pan/zoom** (now) — world coords + camera; everything else needs world placement.
2. **#20 persistence + compact seq snapshot** — the board is RAM-only; also the unit later synced to Drive.
3. **#21 attachments v1** — images + PDF, PC upload (`POST /api/upload`, raw body), `PdfRenderer` on device, no pdf.js; PPTX = "export to PDF" hint.
4. **#22 Drive** — manual export/import of a board bundle, tablet is the source of truth; no live sync.
5. **#23 Miro/FigJam** — no API; export to PDF/PNG and drop on the board.

Cuts for now: native PPTX/DOCX parsing, editing from viewers' browsers, CRDT, Miro API, lasso/text/sticky, hard shared camera.

### P1 — The board for viewers (issue #7) — **MVP delivered**
Goal: meeting participants see the board in a browser, **zero installation**.

Status 2026-12-12: server and viewer merged to `master`. SSE (`/stream`) instead of WebSocket,
emission is non-blocking from the pen thread (queue + writer thread), page served at `/`.
Verified end-to-end: 121 points -> 122 events -> canvas bbox `[630,756]-[1230,936]`.
Remaining: QR join and snapshot on reconnect (#11).
- HTTP + SSE server inside the app (local port, QR with the address),
- HTML page + `<canvas>` with vector rendering (point by point),
- event protocol: `start` / `pt` / `end` / `undo` / `clear` / `page`,
- point source: `PenReader` (already available), sent in ~16 ms batches,
- acceptance: 5 minutes of writing with no drift and no growing latency on the viewer.

### P2 — Tools
- colours and widths (own palette, not the seven system stroke styles),
- eraser (whole stroke first, fragments later),
- undo / redo,
- pages (next/prev, page number visible to viewers).

### P3 — Space and collaboration
- infinite canvas (pan/zoom, shared coordinate system),
- sticky notes, arrows, lasso,
- laser pointer,
- sharing on/off from the tablet.

## Technical decisions (binding)
1. **Vectors, not pixels** — the source of truth is the point stream from `PenReader`; the tablet renders it into the handwriting layer and the viewer into a `canvas`, both from the same stream.
2. **Handwriting session without a timer** — closed only when leaving the app.
3. **One panel warm-up at start** — 16×16 px in a corner, then that corner is cleared.
4. **Do not touch what works** — no matrix on the tile (offset 62 px only), no cleaning during a stroke.
5. **One change at a time**, separate branch, measure before/after, revert with `git revert` so the decision history stays.

## Open risks
- Window sharing in Meet/Zoom/Teams: viewers' browser has to stay smooth against a 38 Hz panel refresh — irrelevant on e-ink, possibly relevant for the audience.
- Warm-up depends on the process: after an app restart the first stroke pays that cost again.
- MOA panel: 4 advisors (DeepSeek Pro, Gemini Neon, Gemini Hydrogen, Gemini Flash Lite) + DeepSeek Flash aggregator — higher cost per turn, use it for deep analysis, not routine questions.

### Multi-user drawing — MoA panel 2 (2026-12-20, `docs/moa-multiuser.md`)

Verdict: the one-POST-per-finished-stroke slice works (verified web -> tablet) but is not enough for the Miro feel.
Build order:

1. **Tablet ink safety**: drop the localhost SSE `BoardClient`; deliver web strokes in-process into a
   `ConcurrentLinkedQueue<RemoteCmd>` drained by the thread that owns the Bitmap (2 ms budget, deferred while the
   pen is down); push remote dirty rects at 10-12 Hz, one Regal cleanup after the stroke ends; <= 4 dirty rects.
2. **Live protocol**: HTTP/1.1 keep-alive; `POST /api/ev` with batched `s/p/e` (every ~50 ms or 12 points, one
   in-flight POST per browser); server `seq` + epoch; snapshot includes active strokes and is chunked;
   per-client bounded SSE queues (disconnect on overflow, never silently drop ink).
3. **Correctness**: `off` in point batches, cid->id LRU, orphan sweep 10 s, point decimation, caps
   (2000 pts/stroke, 128 pts/POST, 64 KB body, ~25 POST/s, 20 SSE clients, ~300k points board cap).
4. **Viewer**: two stacked canvases (committed ink + 60 Hz overlay for preview/cursors); ignore own SSE points by cid.
5. **Per-author undo + whole-stroke eraser** via `del` tombstones (author may delete own; tablet host any).

Then: named cursors + laser pointer; sticky note/text + highlighter; client-side PNG export.
Never: CRDT/OT, WebSocket (until WAN), pixel eraser, lasso/transform, shapes/connectors, WebView on tablet.
