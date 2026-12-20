# Persistence (#20) and attachments v1 (#21) — implementation spec

Grounding: `BoardServer` today keeps strokes in `history` (`Stroke{id,color,width,page,origin,pts:ArrayList<float[]>{x,y,pressure}}`, `MAX_POINTS=200_000`), has no seq, no disk state, one shared 4096-slot SSE queue fanned out by `writeLoop`, an ISO-8859-1 `BufferedReader` header reader, `setView()` broadcast, and `snapshot()` that replays `start`/`pt`/`end` per stroke. This spec adds on-disk board state, a seq-based compact snapshot, and document items. It does not change the live pen protocol, the SSE transport, or the hand-written `ServerSocket`.

Decisions inherited from the panel docs: `docs/moa-zoom-files.md` (raw-body upload, no multipart, no pdf.js, rasterize on the tablet with `PdfRenderer`, docs under ink) and `docs/moa-multiuser.md` (single-authority seq, per-client SSE queues, `uid`, flat point arrays).

Conventions: world units = tablet pixels at camera scale 1; JSON coords rounded to 0.1; hashes are 64 lowercase hex; ids are assigned by the server and never reused within a board file; unknown JSON keys are ignored on load.

---

## A. Persistence (#20)

### A1. Storage layout

```
<Context.getFilesDir()>/board/          app-private, wiped only on uninstall
  board.json                            canonical snapshot, schema v1
  board.json.tmp                        in-flight write (same dir => atomic rename)
  assets/<sha256>.<ext>                 content-addressed blobs: .png .jpg .webp .pdf
  tmp/u-<random>.part                   upload / raster scratch, deleted in finally
```

`assets/` is owned by section B; A only reads `item.asset` / `item.src` to know what to keep.

### A2. `board.json` schema v1

```json
{
  "v": 1,
  "savedAt": 1766140000000,
  "seq": 10457,
  "strokeId": 812,
  "itemId": 4,
  "camera": {"panX": 0.0, "panY": 0.0, "scale": 1.0},
  "strokes": [
    {"id": 811, "uid": "t", "o": "t", "c": "#111111", "w": 3.0, "pg": 0,
     "pts": [102.4, 88.1, 104.9, 90.3, 109.1, 93.5]},
    {"id": 812, "uid": "k7f2", "o": "w", "c": "#1B6EF3", "w": 3.0, "pg": 0,
     "pts": [-12.0, 640.5, -8.5, 642.0, 14.0, 655.2]}
  ],
  "items": [
    {"id": 3, "kind": "pdf", "asset": "5c0e…<64 hex>", "src": "b71d…<64 hex>",
     "name": "slides.pdf", "page": 0, "x": -180.0, "y": 40.0, "w": 1240.0, "h": 1754.0, "z": "doc"},
    {"id": 4, "kind": "image", "asset": "9f2a…<64 hex>",
     "name": "diagram.png", "page": 0, "x": 1200.0, "y": 40.0, "w": 1200.0, "h": 800.0, "z": "doc"}
  ],
  "notes": []
}
```

| field | type | rule |
|---|---|---|
| `v` | int | must be `1`; any other value → quarantine file, start empty |
| `savedAt` | long | `System.currentTimeMillis()` at serialization; informational |
| `seq` | long | last broadcast seq assigned; restored so seq stays monotonic across restarts |
| `strokeId`, `itemId` | long | high-water marks; loader takes `max(stored, max id in list)` |
| `camera` | object | tablet view: `screen = panX + world*scale` (matches `MainActivity.wx()/wy()`); viewer never reads it |
| `strokes[]` | array | `id` int, `uid` author tag (tablet `"t"`, browser per-tab 8-hex id), `o` origin `"t"\|"w"` (legacy: `uid = o`), `c` `#RRGGBB`, `w` world width ≥ 0.1, `pg` page index (0 in v1), `pts` flat `[x0,y0,x1,y1,…]`, even length ≥ 2 |
| `items[]` | array | flat item object, same fields as the wire `item_add` (see B5); `src` is optional (original upload) |
| `notes` | array | reserved for sticky notes (moa-multiuser D16.3); v1 always writes `[]`, loader tolerates absence |

Pressure is not persisted: history switches to flat `float[] xy` (2 floats/point, 8 B/pt), live `pt` frames still carry `pr` at emit time; nothing replays pressure in v1.

### A3. Append-only JSONL vs full rewrite

| | append-only `events.ndjson` | full rewrite `board.json` |
|---|---|---|
| write cost | O(new strokes), KBs | O(board): ~2.6 MB → ~20–40 ms serialize + 30–120 ms write on eMMC |
| delete / clear / item_move | needs tombstones + compaction | free: state is the file |
| crash safety | partial tail line → skip it; recovery code needed | tmp + fsync + rename: old or new, never half |
| load | replay all events, dedupe by id, eventually compact | one parse |
| #22 Drive bundle | must compact before export | already the right shape |
| extra code | ~150 lines (replay, tombstones, compaction trigger) | ~80 lines |

**Recommendation: full rewrite.** The board is bounded (200k points ≈ 2.6 MB), point traffic only appends to the *open* stroke and is flushed at pen-up, flushes run debounced on a background thread, and rare operations (del, clear, move) are free in a snapshot. JSONL's only advantage is append cost, which is irrelevant at this size and costs recovery + compaction code forever. Escape hatch if a flush ever measures > 300 ms: add `journal.ndjson` holding strokes started since the last rewrite, replay on load, rewrite, delete — not built in v1.

### A4. Atomic write (save thread only)

1. Under the state lock: `String json = serializeBoardLocked()` (copies lists, formats, no I/O); release lock.
2. Write UTF-8 to `board.json.tmp` with `FileOutputStream`; `flush()`; `getFD().sync()`.
3. `tmp.renameTo(board.json)` in the same directory (atomic on the filesystem); on failure delete tmp, keep the old file, log `SAVE_FAIL`.
4. Then `gcAssets()` (B: delete unreferenced assets older than 24 h, enforce the asset byte cap).

There is no directory fsync on Android; tmp+data fsync+rename is the accepted level. Loader accepts `board.json.tmp` if `board.json` is missing or unparseable (crash between 2 and 3).

### A5. Flush policy

- Trigger points — `scheduleFlush()` after: tablet `strokeEnd()`, web `e` frame, `del`, `clear`, `item_add`/`item_move`/`item_del`, camera change, orphan-sweep `e`.
- Debounce: 2 s after the last mutation. Ceiling: if mutations keep arriving, flush at least every 10 s (`deadline = min(lastMutation + 2 s, firstDirty + 10 s)`).
- Blocking flush: `flushBlocking()` from `MainActivity.onPause()`, `onStop()`, `onTrimMemory(TRIM_MEMORY_UI_HIDDEN)`; waits ≤ 500 ms for the save thread.
- Never flush on `pt`; never do file I/O on the pen thread, the writer threads, or under the state lock.
- A stroke still in progress (`cur != null`) is not serialized; a crash mid-stroke loses only that stroke.

### A6. Load path at app start

1. `MainActivity` builds `new BoardServer(8080, () -> html, new File(getFilesDir(), "board"))`.
2. `start()`: `ensureBoardDirs()` → `rebuildAssetIndex()` → `loadBoard()` → `server.bind()` → threads. Loading before bind guarantees the first snapshot already contains restored state.
3. `loadBoard(dir)`: read UTF-8, refuse > 32 MB, parse; `v == 1`; reject whole file on malformed JSON (never partial-apply).
4. Counters: `seq`, `strokeId`, `itemId` = `max(stored, max seen)`.
5. Strokes: rebuild `Stroke{id, uid, origin, color, width, page, pts flat float[]}`, compute bbox per stroke, `historyPoints`; if > `MAX_POINTS` trim oldest and log `LOAD_TRIM n=`.
6. Items: keep only entries whose `asset` exists in the asset index (else log `ITEM_MISSING_ASSET hash=…` and drop), truncate to `MAX_ITEMS`, sort by id.
7. Camera: `getCamera()` returns `{panX, panY, scale}`; `MainActivity` applies it after `start()`.
8. `MainActivity` schedules one full buffer redraw after `start()` so restored strokes and items appear (deferred while the pen is down).

### A7. seq and the compact snapshot (the other half of persistence)

Every broadcast frame gets a monotonic `seq` (persisted, restored). `clear` needs no separate epoch: it is just a seq'd frame, and late frames from before it have lower seq.

- `broadcast(type, fieldsJson)` replaces every `enqueue(String.format("{\"t\":…"))` call site: builds `{"t":"<type>","seq":N<fields>}`.
- SSE framing becomes `id: <seq>\ndata: {...}\n\n`; the viewer ignores `id` in v1 (ready for a Last-Event-ID ring later).
- Snapshot is compact and chunked: one frame per 100 strokes with a flat `pts` array, then a final chunk with items. Always sent, even when empty, so a reconnecting viewer clears itself.

```
data: {"t":"snap","sn":1,"seq":10457,"c":0,"n":3,"strokes":[{"id":811,"o":"t","uid":"t","c":"#111111","w":3.0,"pg":0,"pts":[102.4,88.1,…]},…]}

data: {"t":"snap","sn":1,"seq":10457,"c":2,"n":3,"done":1,"items":[{"id":3,"kind":"pdf","asset":"5c0e…","src":"b71d…","name":"slides.pdf","page":0,"x":-180.0,"y":40.0,"w":1240.0,"h":1754.0,"z":"doc"}]}
```

- Handoff without gaps: `registerClient(socket)` under the state lock creates a per-client `ArrayBlockingQueue(512)`, adds it to `clients` and records `snapSeq = seq`. The connection thread writes the snapshot directly, then the per-client writer starts and skips queued frames with `seq <= snapSeq`. Overflow of a client queue closes that client (it reconnects and resyncs); persistent frames are never silently dropped. This replaces the shared 4096-slot queue.
- Viewer: on the first `snap` chunk call `reset()` and store `snapSeq = m.seq`; ignore any frame (including `item_add`) with `m.seq <= snapSeq`; ignore duplicate ids (`seen` for strokes, `items` map id for items). `ver` is handled before the filter.

### A8. Caps

`MAX_POINTS = 200_000` (existing), `MAX_STROKES = 4000`, `MAX_ITEMS = 200`, board file load cap 32 MB, snapshot chunk 100 strokes (~≤ 256 KB per SSE frame). Existing `trimHistoryLocked()` evicts oldest strokes and now that is a persisted deletion: log `HISTORY_TRIM` and record it, and treat "refuse new ink when full" as a later improvement rather than silently deleting user data.

---

## B. Attachments v1 (#21)

### B1. HTTP surface

| method | path | behaviour |
|---|---|---|
| `POST` | `/api/upload?name=<enc>&x=<world>&y=<world>&mime=<enc>` | raw body = file bytes; returns JSON |
| `GET` | `/assets/<sha256>` | asset bytes, `Cache-Control: immutable` |
| `GET` | `/api/stats` | `{"strokes":n,"points":p,"items":i,"seq":s,"clients":c,"assets":b}` for acceptance checks |

No HTTP endpoint for moving/deleting items in v1: only the tablet mutates items, in-process (`moveItem`/`delItems`). `assets/` and `/assets/` are distinct namespaces; the asset handler must be matched before the html fallback in `handle()`.

### B2. Upload request handling

Headers are already parsed by the ISO-8859-1 `BufferedReader` (`in.readLine()`); 1 char == 1 byte under ISO-8859-1, so the body is copied from the *same* reader without decoding:

1. Method `POST`; parse `name` (required, non-empty, sanitized to basename), optional `x`,`y` (default: centre of last `view` rect, else `0,0`), optional `mime`.
2. `Content-Length` header: missing/invalid → `411`; `> 104_857_600` → `413` (body never read; socket closed). Header loop already caps at 100 lines.
3. `Expect: 100-continue` (case-insensitive header match): after the size check passes, write `HTTP/1.1 100 Continue\r\n\r\n` and flush; if the size check fails, send `413` instead and close (curls then stop sending).
4. Body: `char[] buf = new char[65536]`; loop `int n = in.read(buf, 0, min(rem, buf.length))` until `rem == 0` or EOF, writing `(byte) buf[i]` to a `BufferedOutputStream` on `tmp/u-<rand>.part`. Never `readLine()` a body, never `new String(body)` for the file, never reuse the 4 MB clamp that protects the JSON endpoints. Short read/abort → delete tmp, no response.
5. `s.setSoTimeout(60_000)` for the upload connection only; `Content-Length` bytes are consumed by the connection thread (`handle`), one thread per connection; a `Semaphore(2)` bounds concurrent uploads, extra ones get `503`.
6. Kind by extension of `name` (lowercased), falling back to `mime`: `.png .jpg .jpeg .webp` → image, `.pdf` → pdf, `.pptx` → `415` with `{"ok":false,"error":"pptx","hint":"Export as PDF from PowerPoint, then upload the PDF."}`, anything else → `415 unsupported_type`.

| status | when | body |
|---|---|---|
| 100 | `Expect: 100-continue`, size ok | – |
| 200 | image stored + item added; PDF stored + probed (pages rasterizing) | `{"ok":true,"asset":"<sha>","kind":"pdf","pages":12}` |
| 400 | bad `name`, unparsable `x`/`y` | `{"ok":false,"error":"bad_request"}` |
| 411 | no `Content-Length` | `{"ok":false,"error":"length_required"}` |
| 413 | `Content-Length > 104857600` | `{"ok":false,"error":"too_large","max":104857600}` |
| 415 | unsupported type / `.pptx` | `{"ok":false,"error":"unsupported_type"}` / `"pptx"` + `hint` |
| 422 | password-protected or malformed PDF, > 100 pages | `{"ok":false,"error":"pdf_unreadable"}` / `"pdf_too_long"` |
| 503 | two uploads already running | `{"ok":false,"error":"busy"}` |
| 507 | asset store over cap | `{"ok":false,"error":"no_space"}` |

### B3. Upload pipeline

1. Stream to `tmp/u-<rand>.part` while feeding a `MessageDigest("SHA-256")`.
2. `putAsset(tmp, ext)` → move to `assets/<sha256>.<ext>`, or delete the temp if that hash already exists (dedupe and re-upload are free).
3. Dispatch by kind: `ingestImage` (B7) or `ingestPdf` (B6). Both emit `item_add` per resulting item; the HTTP response is written after the item(s) are known or, for PDF, after probing.
4. On any error path the temp file is deleted in `finally`; assets with no referencing item are collected by GC after 24 h.

Response header for every JSON reply: `Content-Type: application/json`, `Content-Length`, `Connection: close`, `Access-Control-Allow-Origin: *`.

### B4. Asset store and `GET /assets/<hash>`

- Index: in-memory `HashMap<String, File>` hash → file, rebuilt at start by scanning `assets/` and updated by `putAsset`/`putAssetBytes`; total bytes tracked for the 2 GB cap.
- Path check: `^/assets/([0-9a-f]{64})$` only, no extension in the URL; the extension comes from the indexed file.
- Response: `200`, `Content-Type` from extension (`.png` `image/png`, `.jpg` `image/jpeg`, `.webp` `image/webp`, `.pdf` `application/pdf`), `Content-Length`, `Cache-Control: public, max-age=31536000, immutable`, `ETag: "<hash>"`, `Access-Control-Allow-Origin: *`, `X-Content-Type-Options: nosniff`, `Connection: close`. `If-None-Match` matching → `304`. Unknown hash → `404`. Stream with a 64 KB buffer; client abort closes the socket quietly.
- Immutability is what makes the browser cache and the tablet LRU safe: a hash never changes content.

### B5. Item model and frames

```json
{"t":"item_add","seq":10500,"id":3,"kind":"pdf","asset":"5c0e…","src":"b71d…","name":"slides.pdf","page":0,"x":-180.0,"y":40.0,"w":1240.0,"h":1754.0,"z":"doc"}
{"t":"item_move","seq":10501,"id":3,"x":-200.0,"y":60.0}
{"t":"item_del","seq":10502,"ids":[3,4]}
```

- `kind`: `"image"` | `"pdf"`; `asset` always names a renderable raster (`png`/`jpg`/`webp`), never the PDF; `src` names the original upload when it differs (PDF original, downscaled image original), optional; `page` = source page index (0 for images); `x,y` = top-left world coords; `w,h` = world size, positive; `z` fixed `"doc"` in v1.
- `item_move` carries absolute `x,y` (idempotent); `item_del` carries ids. Duplicate `item_add` ids are ignored by clients; frames for unknown ids are ignored.
- Snapshot `items` = the same flat objects without `t`/`seq`.
- Layering: all items at `z:"doc"` are drawn under all strokes, sorted by `(z, id)` so later uploads sit above earlier ones. No ink above/below interleaving in v1.

### B6. PDF rasterization (tablet, `android.graphics.pdf.PdfRenderer`)

1. Probe inline under one global `pdfLock`: `ParcelFileDescriptor.open(src, MODE_READ_ONLY)` → `new PdfRenderer(pfd)`; `getPageCount()`; per page `openPage(i)` → `getWidth()/getHeight()` in points (1/72 in) → `close()`; `renderer.close()`. `SecurityException` (password) or `IOException` (malformed) → `422 pdf_unreadable`; count > 100 → `422 pdf_too_long`. Response `200` carries `"pages":N`; the viewer toasts when N > 30 (the browser cannot count pages without a PDF parser, so the guard is a toast plus the hard cap, not a pre-upload confirm).
2. Enqueue `renderPdfPages` on one single-thread `pdf-render` executor (also `synchronized(pdfLock)` — `PdfRenderer` is single-page, single-thread). Per page `i`:
   - `scale = 200/72`; `pw = round(wPt*scale)`, `ph = round(hPt*scale)`; if `max(pw,ph) > 2048` multiply both by `2048/max`; A4 595×842 pt at 200 DPI → 1653×2339 → capped to 1448×2048 (≈ 175 DPI effective).
   - `Bitmap bmp = Bitmap.createBitmap(pw, ph, ARGB_8888)`; `bmp.eraseColor(0xFFFFFFFF)` (PDF pages are transparent); `page.render(bmp, null, null, RENDER_MODE_FOR_DISPLAY)`; `page.close()`; compress to PNG into a `ByteArrayOutputStream`; `putAssetBytes(bytes, "png")`; `bmp.recycle()`.
   - World size: `w = round(wPt * 150/72)`, `h = round(hPt * 150/72)` (`WORLD_DPI = 150`), so a page fills about two-thirds of the 1860-wide screen at camera scale 1 and the 200 DPI raster is 1:1 at zoom ≈ 1.33.
   - `addItem(...)` per page as it finishes; emit `item_add` immediately so browsers and the tablet show pages progressively.
3. Layout for multi-page: grid centred on the drop point. `cols = n <= 3 ? n : ceil(sqrt(n))`, `rows = ceil(n/cols)`, `GAP = 40` world units, `cellW = w0 + GAP`, `cellH = h0 + GAP` using page 0's size. Page `i` → `x = ox + (i%cols)*cellW`, `y = oy + (i/cols)*cellH`, `ox = dropX - (cols*cellW - GAP)/2`, `oy = dropY - (rows*cellH - GAP)/2`. Single page: centred on the drop point.
4. `OutOfMemoryError` per page: catch, log `PDF_PAGE_OOM page=i`, skip that page, continue. `renderer.close()` in `finally`; original PDF stays in `assets/` as `src` (future higher-DPI re-render, Drive export).
5. Batch `item_add` bursts on the tablet side: `itemsChanged()` marks a pending full redraw, coalesced to one per 250 ms.

### B7. Images

1. `BitmapFactory.decodeFile(tmp, opts{inJustDecodeBounds=true})` → `outWidth/outHeight`; `<= 0` → `415` (not an image).
2. `android.media.ExifInterface` orientation 90/180/270 → rotate pixels of the decoded bitmap; item `w/h` follow the rotated dimensions. The original file stays untouched as `src`.
3. Long edge `<= 2048` and orientation 0: the uploaded file itself is the `asset` (no re-encode, ext kept). Otherwise decode with power-of-two `inSampleSize` to just above 2048, `createScaledBitmap` to exact `round(2048*aspect)` long edge, compress JPEG q85 (alpha composited on white), `putAssetBytes(…, "jpg")` → new `asset` hash, original kept as `src`.
4. World size = raster pixel size: `w = assetPxW`, `h = assetPxH` (a 1920×1080 screenshot ≈ screen-sized at camera scale 1). `kind:"image"`, `page:0`, `z:"doc"`.
5. One `item_add`, then `200 {"ok":true,"asset":"<sha of derived asset>","kind":"image"}`.

### B8. Viewer: upload UI and rendering (`app/src/main/assets/viewer.html`)

Upload UI:
- Toolbar button "Add file" opening a hidden `<input type="file" multiple accept="image/png,image/jpeg,image/webp,application/pdf,.pptx">`; whole-window drag&drop (`dragover` `preventDefault`), files taken from `e.dataTransfer.files`.
- Per file: `.pptx` → inline hint "Export the slides as PDF from PowerPoint, then drop the PDF." (never uploaded); size > 100 MB → toast `Too large (max 100 MB)`; otherwise `x = (vw/2 - cam.tx)/cam.s`, `y = (vh/2 - cam.ty)/cam.s` = viewport centre in world coords, then `fetch('/api/upload?name='+encodeURIComponent(f.name)+'&x='+x.toFixed(1)+'&y='+y.toFixed(1), {method:'POST', body:f})`. Same origin, so no CORS preflight.
- Response JSON: `ok` with `pages > 1` → toast `Rendering N pages…`; failure → toast `m.hint || m.error || 'Upload failed '+res.status`. No upload progress bar in v1 (a spinner on the button + `Uploading name…` state).

Rendering:
- Split into two stacked canvases: `<canvas id="docs">` below, `#board` above made transparent (its `#f4f4f2` background and the `#fff` page fill move to `renderDocs()`). `resize()` sizes both to `vw*dpr × vh*dpr` and caps `dpr` at 2 (and each canvas at 4096 px on a side) so a 4K display cannot allocate 3×4K² backing stores.
- `items = new Map()` (id → {id,kind,asset,page,x,y,w,h,z}); `imgCache = new Map()` LRU of 32 entries (asset → `HTMLImageElement`), `failed = new Set()`.
- On `item_add`: ignore if `seq <= snapSeq` or id known; insert; `preload(asset)` → `new Image(); img.onload → scheduleDocs(); img.onerror → failed.add`; `img.src = '/assets/'+asset` (served immutable, so browser cache does the rest).
- `renderDocs()`: clear, fill background, `worldTransform()` on the docs context (`setTransform(dpr*cam.s,0,0,dpr*cam.s,dpr*cam.tx,dpr*cam.ty)`), page rect, then `for item of items` sorted by `(z,id)`: cull by `it.x+it.w < visX0 || it.x > visX1 || it.y+it.h < visY0 || it.y > visY1` with the visible world rect `visX0 = -cam.tx/cam.s`, `visX1 = (vw-cam.tx)/cam.s`, etc.; draw `ctx.drawImage(img, it.x, it.y, it.w, it.h)`; skip missing/failed bitmaps.
- Ink stays on `#board`: incremental `pt` segment drawing unchanged; `render()` redraws ink only. `scheduleDocs()` uses a `requestAnimationFrame` flag; camera changes (`wheel`, pinch, `fitRect`) call both. `item_del` drops from `items`, `renderDocs()`. `item_move` updates `x,y`, `renderDocs()`.
- Stroke bbox (min/max of pts) computed at `end` and on snapshot load for culling inside `drawStroke` calls; `snap` chunk handling as in A7.

### B9. Tablet rendering of items (`MainActivity`)

- Order in the full-redraw path that already paints into the board buffer: clear → draw items (`z`-sorted, world transform `sx = panX + wx*scale`, `drawBitmap(bmp, null, RectF(left, top, right, bottom), paint)`, culled by the visible world rect) → draw strokes (existing path, culled by stroke bbox inflated by `w*scale/2 + 2`). Ink therefore always lands on top because it is rasterized after the documents.
- `item_add/item_del/item_move` → `WebSink.itemsChanged()` → mark "needs full redraw"; the render loop performs it on the next tick only when the pen is up (never re-render during a stroke; deferral is already how remote ink is handled).
- Decoding: `LruCache<String,Bitmap>` keyed `asset + "@" + inSampleSize`, budget `min(40 MB, maxMemory/6)` (byte-counted); `inSampleSize` = power of two bringing the asset within roughly its on-screen size at the current camera (`assetLongEdge * camScale / screenLongEdge`), minimum 1, so zoomed-out pages decode at 1/4 or 1/8. Decode on a single `asset-decode` executor (queue depth 4, drop oldest duplicate request per asset); on completion evict as needed and trigger a redraw. Missing bitmap at draw time → draw nothing (no placeholder); the page appears on the next redraw when decode finishes.
- On `onTrimMemory` clear the bitmap LRU; camera change or pan/zoom already triggers the full redraw that picks up new sample sizes.

### B10. PPTX

Never parsed on device. Three layers: browser rejects `.pptx` locally with the hint; server answers `.pptx` with `415 {"error":"pptx","hint":…}`; the docs (`moa-multiuser`, `moa-zoom-files`) note the v2 Drive path (convert to Google Slides, export PDF) as unverified and out of scope for #21.

---

## C. Memory, limits, failure modes

### C1. Budgets

| limit | value | where enforced |
|---|---|---|
| upload body | 100 MB (`104_857_600`) | server `413`, browser pre-check |
| JSON POST body | 4 MB (existing clamp) | server |
| PDF pages | 100 hard, toast > 30 | server `422` |
| raster long edge | 2048 px | `PdfRenderer` scale, image downscale |
| PDF DPI | 200 (≈ 175 effective after cap for A4) | `renderPdfPages` |
| PDF world scale | 150 DPI (`WORLD_DPI`) | item `w/h` |
| concurrent uploads | 2 (`503` above) | `Semaphore(2)` |
| PDF raster threads | 1 (`pdf-render`), all `PdfRenderer` use under `pdfLock` | executor |
| assets total | 2 GB (`507` above), GC unreferenced > 24 h | `putAsset`, `gcAssets` |
| items per board | 200 | `addItem`, loader |
| board points | 200 000, strokes 4000 | existing trim + loader |
| board.json load | 32 MB | loader |
| tablet bitmap LRU | `min(40 MB, maxMemory/6)` | `MainActivity` |
| viewer image cache | 32 entries | `viewer.html` |
| viewer canvas | dpr ≤ 2, side ≤ 4096 px | `resize()` |
| SSE clients | 20 (`503` above), per-client queue 512 | `registerClient` |
| flush | debounce 2 s, ceiling 10 s, blocking on pause | `scheduleFlush` |

### C2. Failure modes

| event | behaviour | recovery |
|---|---|---|
| crash before rename | `board.json` intact; `board.json.tmp` ignored unless `board.json` unusable | lose ≤ 2 s (or 10 s ceiling) of finished strokes, never the file |
| corrupted `board.json` | rename to `board.json.bad`, try `.tmp`, else empty board; log `LOAD_FAIL` | user keeps tablet running; `.bad` is recoverable by hand |
| disk full during flush | tmp deleted, old `board.json` kept, log `SAVE_FAIL`, dirty stays set | retried every 10 s; UI keeps working from RAM |
| disk full / cap during upload | `507`, tmp deleted | no item emitted |
| client aborts upload | `IOException`, tmp deleted in `finally`, no response | nothing to clean |
| same file uploaded twice | second stream hashes to an existing asset; tmp discarded | one item added per upload (items are references, dedupe is on bytes) |
| missing asset at load | item dropped, `ITEM_MISSING_ASSET hash=…` | strokes and other items unaffected |
| password/corrupt PDF | `422 pdf_unreadable` (or `pdf_too_long`) | asset GC'd after 24 h if no item references it |
| `OutOfMemoryError` rasterizing | skip page, log, continue | page absent; re-upload after lowering page size |
| viewer with stale JS | `ver` frame mismatch → `location.reload()` (existing) | bump `UI_VERSION` on every viewer change |
| client queue overflow / stale SSE tab | that client is closed; it reconnects and gets a fresh snapshot | no persistent frame is dropped |
| item arrives mid-stroke on tablet | `itemsChanged()` deferred until pen-up | one full redraw after the stroke |
| stroke eviction past 200k points | oldest strokes dropped and persisted | log `HISTORY_TRIM`; "board full" refusal is a later change |

### C3. Locking rules

- One state lock (`this`/`history` as today) covers: validate → assign id/seq → mutate `history`/`items`/counters → offer frame to each client queue. No socket, file, bitmap or `PdfRenderer` work inside it.
- Disk: `save` thread only (flush, GC); upload connections write their own temp files; `pdf-render` executor writes raster assets through `putAssetBytes`.
- Bitmaps: the render thread is the sole writer of the board buffer; decode threads only fill the LRU.
- `serializeBoardLocked` string building happens under the lock (copies only, ~10–30 ms at 200k points); acceptable because flushes are minutes apart; if it shows up in pen latency, copy to immutable arrays under the lock and format outside.

---

## D. Additions to `BoardServer` (names + one-line behaviour)

Persistence:
- `public BoardServer(int port, HtmlSource html, java.io.File boardDir)` — new ctor; the 2-arg ctor delegates with `null` (persistence off).
- `private void ensureBoardDirs()` — `mkdirs` for `board/`, `assets/`, `tmp/`.
- `private boolean loadBoard(java.io.File dir)` — parse/validate `board.json` (fallback `.tmp`), rebuild history, items, counters, camera; called from `start()` before `bind()`.
- `private String serializeBoardLocked()` — v1 JSON of the current state into a `StringBuilder` (no I/O).
- `private void scheduleFlush()` — set dirty and notify the save thread (debounce 2 s, ceiling 10 s).
- `private void saveLoop()` — save-thread body: waits for the deadline, calls `flushNow()`.
- `private boolean flushNow()` — write tmp, fsync, rename, then `gcAssets()`; false + `SAVE_FAIL` on error.
- `public void flushBlocking()` — request and await (≤ 500 ms) an immediate flush; used from `onPause`/`onStop`.
- `public void setCamera(float panX, float panY, float scale)` — store tablet camera, mark dirty when changed.
- `public float[] getCamera()` — `{panX, panY, scale}` for `MainActivity` to restore at start.
- `private void gcAssets()` — delete unreferenced assets older than 24 h and enforce the 2 GB cap.
- `private long nextSeqLocked()` — increment and return the global broadcast seq.
- `private void broadcast(String type, String fieldsJson)` — assign seq and offer `{"t":type,"seq":N,fields}` to every client queue (replaces all raw `enqueue(...)` call sites).
- `private SseClient registerClient(java.net.Socket s)` — under the lock: per-client queue, add to clients, `snapSeq = seq`.
- `private void writeSnapshot(SseClient c)` — chunked `snap` frames (`sn:1, seq:snapSeq`, 100 strokes each) plus the final `done:1` chunk with `items`.
- `public String statsJson()` — `GET /api/stats` payload for acceptance checks.

Attachments:
- `private void acceptUpload(java.net.Socket s, String query, int contentLength, boolean expect100)` — size checks, 100-continue, char→byte copy to `tmp/`, hash, `putAsset`, dispatch by kind, JSON reply.
- `private void writeHttp(java.net.Socket s, int code, String reason, String contentType, byte[] body, String extraHeaders)` — small response helper (`Content-Length`, `Connection: close`, ACAO).
- `private static String queryParam(String query, String key)` — URL-decoded query value or null.
- `private static String snakeExt(String name, String mime)` — lowercased allowed extension or null (`.pptx` reported separately).
- `private String putAsset(java.io.File src, String ext)` — sha256, move-if-absent into `assets/`, index it, return hash.
- `private String putAssetBytes(byte[] data, String ext)` — same for rasterizer output.
- `private void ingestImage(java.io.File tmp, String name, float x, float y)` — bounds/EXIF probe, downscale > 2048, `addItem`, response.
- `private void ingestPdf(java.io.File tmp, String name, float x, float y)` — probe under `pdfLock`, respond `pages`, enqueue `renderPdfPages`.
- `private void renderPdfPages(java.io.File src, String srcHash, String name, float x, float y, int pages, float[] sizes)` — single-thread raster loop: render page → `putAssetBytes` → `addItem` in the grid.
- `private void addItem(String kind, String asset, String src, String name, int page, float x, float y, float w, float h)` — assign id under lock, store, `broadcast("item_add", …)`, `scheduleFlush()`, `itemsChanged()`.
- `public void moveItem(long id, float x, float y)` — set item position, broadcast `item_move`, flush.
- `public void delItems(long[] ids)` — remove items, broadcast `item_del`, flush.
- `private void serveAsset(java.net.Socket s, String hash, String ifNoneMatch)` — 200/304/404 with immutable headers and buffered file copy.
- `private void rebuildAssetIndex()` — scan `assets/` at start into hash → file plus total bytes.
- `private void itemsChanged()` — forward to `WebSink.itemsChanged()` so the tablet marks a full redraw.

`WebSink` gains `void itemsChanged();`. `Stroke.pts` changes from `ArrayList<float[]>{x,y,p}` to a flat `float[] xy` with count (8 B/pt); snapshot and `board.json` both use the flat array.

---

## E. Build order (three steps)

### Step 1 — persistence + seq + compact snapshot
Work: A1–A8, D persistence rows; viewer handles `snap` chunks, `seq` filtering, new flat stroke shape; `MainActivity` passes `boardDir`, calls `flushBlocking()` in `onPause`/`onStop`, restores camera and redraws after `start()`. Bump `UI_VERSION`.

Acceptance:
1. Draw 200 strokes on the tablet and 50 from a browser; `curl -s localhost:8080/api/stats` → `strokes=250`, points match. `board.json` parses (`python -m json.tool`) and `jq '.strokes|length'` == 250, every stroke has `id,uid,o,c,w,pg,pts` with even-length `pts`.
2. `adb shell am force-stop pl.teczar.onyxspike`, relaunch: all 250 strokes and the camera are back; `stats.seq` ≥ pre-restart value; new strokes get ids above the old max; a new browser tab shows the full board (snapshot with `sn:1` chunks, one frame per 100 strokes).
3. Reconnect storm: open 3 viewers, draw continuously, reload one mid-stroke — its stroke count equals the tablet's, no duplicates, no missing strokes (seq filter).
4. Kill within 1 s of pen-up without `onPause` (crash path) → at most the last ~2 s of strokes missing; `board.json` never half-written (`ls board/` shows no lingering `.tmp` after a clean flush).
5. `onPause` (home button) then force-stop → nothing missing.

### Step 2 — upload + assets + image items
Work: B1–B5, B7, B8, B9 for images; `acceptUpload`, `writeHttp`, `putAsset`, `putAssetBytes`, `ingestImage`, `serveAsset`, `rebuildAssetIndex`, `addItem`, `delItems`, `moveItem`, `itemsChanged`, `WebSink.itemsChanged`. Bump `UI_VERSION`.

Acceptance:
1. `curl -s -X POST --data-binary @shot.png 'http://<tablet>:8080/api/upload?name=shot.png&x=0&y=0'` → `{"ok":true,"asset":"<sha>","kind":"image"}`; `sha256sum shot.png` matches when the image is ≤ 2048 px and upright.
2. `ls board/assets/` has one new file; posting the same file again returns the same hash and leaves exactly one file; item count goes up by one per upload.
3. `curl -sI http://<tablet>:8080/assets/<sha>` → `200`, `Cache-Control: public, max-age=31536000, immutable`, correct `Content-Type`, `Content-Length` == file size. Unknown hash → `404`.
4. `head -c 104857601 /dev/zero | curl -s -X POST --data-binary @- -H 'Expect: 100-continue' 'http://<tablet>:8080/api/upload?name=big.bin' -w '%{http_code}'` → `413`; a 100 MB-1 byte PNG-less file → `415` or a clean error, no `tmp/` leftovers.
5. `curl -sv -X POST --data-binary @shot.png -H 'Expect: 100-continue' '…/api/upload?name=shot.png&x=0&y=0'` shows `100 Continue` then `200`; `--data-binary @<3.5 MB png>` with no `Expect` also works.
6. Viewer: drag a 3.5 MB screenshot onto the canvas → appears at the viewport centre under existing ink, sharp when zooming, no full redraw slowdown while drawing; file input works the same; `item_add` visible in the SSE tab.
7. Tablet: the same image appears in the buffer behind strokes within ~2 s, pan/zoom re-renders with it; drawing while it decodes never re-renders mid-stroke.
8. Restart the app → the item is restored from `board.json` and still renders on both sides.
9. A 4000×3000 phone photo → asset is 2048 px on the long edge (JPEG), item rect has 4:3 aspect, EXIF-rotated photos are upright.

### Step 3 — PDF + multi-page + PPTX hint
Work: B6, B10, `ingestPdf`, `renderPdfPages`, `PdfRenderer` lifecycle and page responses; viewer toast for `pages > 30` and `pages > 1`; `.pptx` hint both sides. Bump `UI_VERSION`.

Acceptance:
1. Drop a 12-page PDF exported from PowerPoint (16:9) → `{"ok":true,"kind":"pdf","pages":12}`, 12 `item_add` frames arrive within ~10 s, laid out as a 4×3 grid centred on the drop point with 40-unit gaps; page 1 is readable on the tablet at camera scale ~1 and ink lands on top of the page.
2. `curl -s -X POST --data-binary @slides.pdf '…/api/upload?name=slides.pdf&x=600&y=400'` → pages 12; `ls board/assets` shows the PDF (`src`) plus 12 PNG rasters; `stats.items` +12.
3. Password-protected PDF → `422 {"error":"pdf_unreadable"}`, no items added; a 120-page PDF → `422 pdf_too_long`; a truncated PDF → `422`, no crash, `pdf-render` thread still alive for the next upload.
4. During rasterization, draw on the tablet: no stutter (raster is on its own thread, items coalesce to one redraw per 250 ms).
5. Restart → all pages restored and rendered under ink; a new tab shows them from the snapshot `items` array.
6. `.pptx` dropped on the viewer → hint shown, no request sent; curl on a `.pptx` → `415` with `hint`.
7. `curl -s localhost:8080/api/stats` after the run: `items` == 12 + images, `seq` monotonic, `assets` bytes within cap.
