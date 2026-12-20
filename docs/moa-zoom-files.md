Panel decision (4 references, disagreements resolved below)

Ordering — build order and rationale

0. Prerequisite, small: local persistence + world model + compact snapshot.
   board.json (or append-only log) + assets/ on tablet; every stroke and item gets a bbox; snapshot becomes one frame per stroke instead of per-point start/pt/end replay, with a monotonic seq.
   Why: with several discussions and documents on one board, RAM-only storage is a data-loss bug, and this same folder is the exact unit later synced to Drive. The seq counter is what makes reconnect-with-live-stream correct once the board is big.

1. Pan/zoom viewport (#16) — on the tablet AND in viewer.html.
   World coordinates stay the protocol; camera (panX, panY, scale) is local UI state on each side. Two-finger pinch/drag on the tablet; wheel/pinch + "Follow presenter" toggle (default on, auto-detach on manual pan) in the browser. Unbounded world (negative coordinates allowed), dot grid, Fit/Reset button; existing strokes at 0..1860x2418 remain valid.
   Why first: every attachment needs world placement, culling and hit-testing; doing attachments on a fixed page means doing the transform work twice.

2. Attachments v1: images + PDF, upload from PC browser and tablet picker. PPTX via "Export as PDF" on the PC.
   Why second: this is the actual "Miro feeling" — drop a slide deck, zoom in, write on it. Drive has nothing worth syncing before this exists.

3. Google Drive: manual export/import of a board bundle (manifest + assets), tablet-authoritative, tablet-side OAuth PKCE. No live two-way sync.
   Why third: it depends on the on-disk bundle from step 0 and only becomes interesting once attachments exist.

4. Miro/FigJam: only the PDF/PNG export path, through the step-2 pipeline. API import deferred indefinitely.
   Why last: after step 2, exporting a Miro board to PDF and dropping it on the canvas is already solved at 100% visual fidelity for zero code.

Resolved disagreements (rejected from the weaker references): multipart parsing, bundled pdf.js, grey placeholder rectangles instead of rendering docs on the tablet, and "tablet stays unzoomed 1:1". The presenter discusses the document on the e-ink screen, so he must see it there; the user explicitly asked for the two-finger gesture on the board. Also rejected: rewriting BoardServer to WebSockets/Netty.

A. Attachment architecture

1. Upload: viewer.html does fetch('/api/upload?name=...&x=<worldX>&y=<worldY>&mime=...', {method:'POST', body: file}). Raw body, not multipart. Browsers always send Content-Length for File/Blob; stream exactly that many bytes from the socket to a temp file and rename atomically. Cap size (100 MB) and return 413 above it. Place the item at the uploader's viewport centre converted to world coords.
2. ServerSocket parsing trap: parse request headers byte-by-byte on a BufferedInputStream until \r\n\r\n, then read the body; never wrap the input in a BufferedReader (it swallows the first bytes of the binary body). Handle Expect: 100-continue. Run uploads and asset GETs on a small executor; never hold the board lock across disk or socket I/O, so the pen thread and SSE writer never stall.
3. Storage: content-addressed assets/<sha256>.<ext> under app-private storage, served at GET /assets/<hash> with Cache-Control: immutable, max-age=31536000. Dedupe free, re-uploads free, Drive sync later only uploads missing hashes.
4. Rendering: rasterize on the tablet. PDF pages via android.graphics.pdf.PdfRenderer (built in, zero deps) to PNG/WebP at ~150–200 DPI, capped at 2048 px longest edge; images downscaled to the same cap; PdfRenderer is single-page/single-threaded, so serialize on one background thread and emit item_add per page as it finishes. No pdf.js, no CDN: works offline on a LAN, keeps the viewer dependency-free, and gives pixel-identical alignment between e-ink and browser (a font mismatch in pdf.js would shift ink relative to the text).
5. A dropped PDF becomes one item per page, auto-laid out in a strip/grid with a gap near the drop point; prompt above ~30 pages.
6. Coordinate space and layering: BoardItem {id, kind:"image", asset, x, y, w, h, z, page}. Two layers only for v1: docs at z-sorted bottom, all pen strokes always on top. Arbitrary interleaving of ink and images buys nothing and complicates tile caching. Movement: keep Pen as the default mode, add a Move/Delete tool toggle (items are not editable from PC browsers).
7. PPTX: never parse natively on Android. v1 shows an inline hint on .pptx drop: "Export as PDF from PowerPoint". v2 option once Drive exists: convert PPTX to Google Slides on Drive import and files.export → PDF; treat as unverified until tested against the live Drive API, not a v1 dependency.
8. Protocol: keep start/pt/end per-point frames exactly as-is for live pen latency. Add typed frames item_add, item_move, item_del, viewport (throttled 5–10 Hz), plus seq on every frame. Snapshot "sn":1 carries compact strokes (one frame per stroke with a point array), items metadata, and a server seq; clients drop any live frame with seq <= snapSeq and ignore duplicate ids (for items too, not only strokes). File bytes never travel over SSE.

B. Drive sync

1. Realistic v1: tablet is the single source of truth; Drive holds timestamped board bundles (manifest.json + assets/). Two buttons: "Export/Sync board to Drive" and "Import board snapshot". Last-write-wins at bundle level; importing replaces the in-memory board. No CRDT, no watching, no multi-master.
2. Auth on the tablet, not in the server and not in participants' browsers: OAuth 2.0 PKCE through the system browser with a loopback redirect on the existing ServerSocket, then Drive REST v3 over HttpURLConnection. Avoid Google Play Services/SDKs — BOOX firmware often has Play services flaky or absent.
3. Zero-OAuth fallback that may actually be enough: write the bundle via Storage Access Framework into a Drive-backed folder or share-sheet "Save to Drive". Try this first; add PKCE only if the user wants in-app buttons and conflict-free auto-backup. The Drive folder layout should match the Szuflada convention — check that project before finalizing the spec.
4. If multi-device editing ever appears, switch to per-device append-only logs events-<deviceId>.ndjson so files never clobber each other.

C. Miro/FigJam

1. Not now. Miro REST API v2 needs a registered app + OAuth, hits rate limits, and does not faithfully round-trip freehand ink or layout; Figma/FigJam API is read-heavy and rendering its node tree would be a large scope sink.
2. The workaround is the feature: both export to PDF/PNG, and once step 2 works that is a 30-second import with perfect fidelity. Revisit APIs only after the board has native sticky/text/shape objects worth mapping to.

D. Explicit cuts (do not build yet)

- Native PPTX/DOCX parsing on Android.
- Any editing from participants' browsers (PC = view, pan/zoom, upload only; single writer = tablet).
- Real-time Drive sync, watchers, CRDT merge.
- Miro/FigJam API import.
- Stroke lasso/select/resize, text boxes, sticky notes.
- Shared camera as a hard dependency (follow-presenter must be optional).
- pdf.js, multipart parsing, WebSocket/Netty rewrite.

E. Smallest end-to-end slice ("Miro feeling")

Persistence + seq-based compact snapshot, then: tablet draws in world coords, two-finger pan/zoom works, PC browser drags in a PNG or a PDF exported from PowerPoint, the tablet rasterizes it to pages under the ink, every viewer gets the metadata over SSE and can pan/zoom independently or follow the presenter. That is one milestone, shippable before Drive or Miro are touched.

Traps in the current SSE/snapshot design once the canvas zooms

1. Screen-vs-world leakage. evdev points are screen pixels; invert through the camera before storing and streaming (wx = (sx - panX)/scale). The Onyx overlay draws in screen space too, so during a gesture pause Onyx raw drawing, transform a cached viewport bitmap as the preview (never re-render full vector strokes at 60 fps on Kaleido 3), and do a crisp culled re-render on ACTION_UP.
2. Gesture eats the pen path. When pointer count reaches 2, abort the in-flight stroke and discard one started <~50 ms before the second finger landed, or every pinch leaves a junk stroke. Two-finger input must never touch the pen pipeline.
3. Stroke width must be stored in world units (baseScreenWidth / scale); otherwise zoomed-in annotation on dense PDF text is a blob. Legacy strokes default to the old screen width.
4. Snapshot replay explosion. Per-point start/pt/end replay for thousands of points chokes reconnect and the writer thread. Use compact per-stroke frames only in the snapshot; keep live frames unchanged.
5. Reconnect correctness needs seq. Snapshot + queue currently relies on timing; a monotonic seq and "drop frames <= snapshot seq" makes it deterministic. Dedupe item ids as well as stroke ids.
6. Never put file bytes in SSE. Metadata only; images fetched separately and cached by hash. A PDF in the event queue would balloon memory and hit pen latency.
7. viewer.html hardcodes canvas 1860x2418. Resize to window.innerWidth/innerHeight × devicePixelRatio and draw with ctx.setTransform(scale*dpr, 0, 0, scale*dpr, panX*dpr, panY*dpr); redraw strokes as vectors so zoom stays sharp. Keep the 62 px status-bar offset out of the camera transform — it is a tablet-only concept.
8. Camera reset on reconnect. Snapshot rebuild currently resets the view; keep the camera in localStorage or preserve it across rebuilds, and don't auto-follow after the user has panned.
9. Raster ceiling. Pages capped at ~2048 px get soft at high zoom; acceptable for v1, note re-render-at-higher-DPI as a later knob.
10. Growth and memory. Add bbox culling at build time and an LRU of decoded page bitmaps; unbounded world means "draw everything visible" is the only rule that survives.

Next step for the board: create issues in this order — (0) persistence + compact seq snapshot, (#16) pan/zoom tablet+viewer, attachments v1 with PDF render + PC upload, Drive export/import, icebox Miro/FigJam API. Check Szuflada's Drive folder convention before writing the Drive spec.
