Synthesized answer below — decisions first, sketches after. All four references agree on the big calls: batched live POSTs over keep-alive + SSE down (no WebSocket yet), server as single-authority append-only log with seq/epoch (no CRDT), single-owner Bitmap on tablet, cursors + author-scoped undo/eraser + sticky notes as next features. Where they disagreed I picked one and said why.

A. TRANSPORT / PROTOCOL

1. One POST per finished stroke is NOT enough — it kills the Miro feel. Replace with batched live uploads: POST every ~40–50 ms or every 12 points, whichever comes first, plus an immediate flush on pointerup. Per-point POST is too chatty; WebSocket is not worth it yet (on LAN, HTTP keep-alive + 50 ms batching is indistinguishable from WS; Miro/FigJam/Excalidraw/tldraw use WS with 30–60 ms deltas — you replicate the timing, not the framing).

2. Add HTTP/1.1 keep-alive to the ServerSocket loop (read Content-Length, handle, loop until EOF/close, soTimeout ~15 s). Without it, 10 users × 20 POST/s = 200 TCP handshakes/s on Android → TIME_WAIT churn and GC jitter. ~15 lines.

3. Client rule: one in-flight POST per browser. Buffer points locally; when a fetch is in flight, keep accumulating; send the next batch when it resolves. This gives you free backpressure and strict per-client ordering without any client-side locking. Send start as first batch (not an empty handshake).

4. Wire format — replace /api/stroke outright (viewer.html ships from the server, so there is no version skew; don't maintain two paths). Coordinates rounded to 1 decimal, points always batched:

Client → server (POST /api/ev, one JSON per request):
  start:  {"t":"s","cid":"k7f2:17","pg":0,"c":"#111","w":3.0,"pts":[[102.4,88.1],[104.9,90.3]]}
  delta:  {"t":"p","cid":"k7f2:17","off":2,"pts":[[109.1,93.5],[112.0,97.2]]}
  end:    {"t":"e","cid":"k7f2:17"}
  delete: {"t":"del","ids":["s104"]}
  clear:  {"t":"clr","pg":0}            (host/tablet only)
  cursor: {"t":"cur","x":120.5,"y":340.0,"n":"Alex","c":"#d92b2b"}   (ephemeral, no seq, never stored)

Server → SSE (single stream, id: = global seq):
  id: 1043
  data: {"t":"s","seq":1043,"ep":1,"id":104,"o":"w","cid":"k7f2:17","uid":"k7f2","c":"#111","w":3.0,"pts":[[102.4,88.1],[104.9,90.3]]}
  data: {"t":"p","seq":1044,"id":104,"pts":[[109.1,93.5],[112.0,97.2]]}
  data: {"t":"e","seq":1045,"id":104}
  data: {"t":"clr","seq":1046,"ep":2}
  data: {"t":"del","seq":1047,"ids":["s104"]}

Server assigns the canonical id on `s` and returns {"ok":true,"id":104} in the POST response; `cid` stays the idempotency key for all subsequent batches. Keep your existing cid-adoption logic in the viewer. Keep `o:"w"|"t"` as-is.

5. Snapshot stays compatible: keep your "sn":1 replay (start/pt/end frames per stroke) but (a) add "ep" and "seq", (b) include ACTIVE (unfinished) strokes without an `e`, (c) chunk large snapshots into ~50-stroke frames (snap, snap, ..., snap_end) instead of one giant string, (d) add Last-Event-ID catch-up from a ~2000-event ring buffer: if the client's Last-Event-ID is still in the ring, replay the suffix; otherwise full snapshot. Batch points as arrays in tablet-origin frames too (2–4 points per frame) to cut frame volume.

B. CONCURRENCY / CORRECTNESS

6. CRDT/OT is overkill. Your server is a single authority for an append-only stroke list + clear + tombstone delete; a synchronized total order (`seq`) is exactly right, and maps 1:1 to future JSONL persistence (#20).

7. Lock discipline: one short synchronized block for validate → assign seq/id → mutate maps → append ring → enqueue to per-client queues. Never do socket I/O while holding it.

8. Idempotency rules (minimal set, adopt now):
- Duplicate `s` with known cid → return existing id, no duplicate. Keep a bounded LRU (last 64 per client or global 512) of cid→id.
- `p` with `off < stroke.pointCount()` → apply only the unseen suffix (or ignore if fully covered). `off` makes retries safe.
- `p`/`e`/`del` for unknown or deleted id → silently ignore (covers clear-vs-stroke and vanished tabs).
- Clear increments `ep`, wipes active+committed strokes on that page, broadcasts clr; any late frame from an older epoch is dropped because its cid is gone. Clients cancel any local in-progress stroke on clr.
- Orphan sweep: any active stroke idle > 10 s → auto-emit `e`.

9. Delete the shared 4096-slot queue as fan-out. Give each SSE client its own ArrayBlockingQueue(256–512) + writer thread. When a queue is >50% full, drop ephemeral frames (cur/view) first. If it still fills, close that client's socket — never silently drop persistent s/p/e/del (that causes permanent divergence). EventSource reconnects and resyncs via Last-Event-ID or snapshot. One flaky laptop must never stall the room.

10. Snapshot→live handoff without gaps: under the state lock, take snapSeq and register the client's queue at that point; stream the snapshot outside the lock, then drain the queue skipping seq <= snapSeq. Reconnect jitter: on error, close and reopen EventSource after 500 ms + rand(0..1500) ms (set SSE `retry:` as fallback) so 10 laptops don't stampede after a Wi-Fi blip.

C. TABLET-SIDE INK

11. Two threads writing a Bitmap via separate Canvas objects is a Skia data race — fix it now. Recommended pattern: single-owner Bitmap + lock-free command queue. `ConcurrentLinkedQueue<RemoteCmd>` (immutable segments: x0,y0,x1,y1,color,width); the thread that owns the Bitmap and drives pushDirty drains up to ~40 segments / 2 ms per tick and unions their bounds into the dirty rects. Zero extra RAM, no native lock around the bitmap. While `penDown`, skip draining (or cap to ~5 Hz) so the pen path and EPD controller stay 100% dedicated to local handwriting; remote ink catches up between strokes. I would not add a second 18.4 MB full-screen layer — the queue gives you the same safety and keeps Z-order trivial.

12. Bonus simplification: kill the 127.0.0.1 BoardClient SSE loop. The tablet IS the server — have acceptWebStroke (and the frame broadcaster) call an in-process BoardListener → same command queue. Removes a thread, a TCP hop, and JSON re-parsing.

13. Colour e-ink refresh: do not push remote ink at 40 Hz, and do not render moving remote cursors on the tablet. Push remote dirty rects at ~10–12 Hz in the fast/coarse update mode that still preserves colour (on Kaleido test "Fast"/DU — pure A2/DU may degrade or drop colour; pick whichever keeps the 5 palette colours readable). ~400–700 ms after the remote stroke's `e` (and with pen up), do one Regal/HD partial refresh over the stroke's bounds to clear ghosting and snap colours. Do NOT route remote strokes through the floating pen preview.

14. Avoid giant union rects: keep up to 4 disjoint dirty rects (merge only when overlapping/nearby; collapse to union only beyond that). Two scribblers in opposite corners should not refresh the full 1860×2480 panel.

15. Raster caveat for undo/del on tablet: the Bitmap is a raster, so `del` means clear the stroke's bbox (expanded by width+4 px) and re-rasterize retained strokes whose bboxes intersect it. Keep world points per stroke for this. `clr` = full re-render, acceptable because it's rare and host-only.

D. UX PRIORITY / ONE TOOL MODEL

16. What comes next, in order:
1) Per-author undo + whole-stroke eraser via `del` tombstones — this is arguably part of THIS milestone since Clear is currently the only "undo" and it wipes everyone. Server enforces "author may delete own strokes; tablet host may delete any". Browser undo pops its own id stack; eraser = bbox + segment-distance hit-test. Same ops from Wacom eraser button on tablet.
2) Named remote cursors (browser overlay, ~10–15 Hz, expire after ~3 s) — cheapest Miro-feel win; laser pointer = `cur` with a fading trail, ~40 lines. On tablet show a small status chip ("Alex is drawing…"), not moving dots.
3) Sticky note / text object `{t:"note",id,uid,x,y,w,h,c,text}` — trackpad users hate writing words with a mouse; render with canvas fillText wrap in JS and StaticLayout on Android. Highlighter (wide stroke, alpha 0.35) is a free bonus.

17. Explicitly cut for now: lasso/selection/move/resize/rotate, pixel eraser, shapes/connectors/arrows, rich text, layers, auth, server-side PNG export (client-side canvas.toDataURL is 10 lines — fine to toss in later), arbitrary colour pickers.

18. One shared tool model without two apps: define the canonical schema server-side and serve it (in snapshot or GET /api/config): tools (pan, pen, highlighter, eraser=delete, note, laser, clear host-only), fixed 5-colour Kaleido-friendly palette (#111111, #D92B2B, #1B6EF3, #1E9E52, #E68A00), widths (3, 12). Browser builds its toolbar from that; tablet maps pen/eraser button to the same op types with a minimal native UI. Do NOT wrap the web viewer in a WebView on the tablet — you'd lose Wacom/Onyx latency. Two renderers, one protocol and one object model (stroke, note — both with id, uid, pg, deleted, bbox).

E. RISKS / TRAPS / CAPS

19. What breaks first (in order): (1) shared SSE writer blocking / per-point framing — fixed by per-client queues + batched points; (2) e-ink saturation and full-screen union dirty rects — fixed by 10–12 Hz remote throttle, pen-down deferral, 4-rect dirty list; (3) browser canvas lag redrawing all strokes per point — split viewer into two stacked canvases: bottom = committed ink (append incrementally, full redraw only on pan/zoom/undo/clear), top = cursors, laser, local preview at 60 Hz; (4) Android heap from List<double[]> points (~64 B/pt) — use a flat float[] xy array (8 B/pt); (5) snapshot OOM/reconnect storms — chunked snapshot streaming + Last-Event-ID ring + jittered reconnect; (6) thread exhaustion on the single-threaded accept loop — fixed pool ~8 threads for POSTs, one writer thread per SSE client (10–15 threads total is nothing on this hardware).

20. Caps to set now:
- Point decimation client-side: drop point if distance from last < 2 px / camScale (world units). Cuts 60–80% of points invisibly.
- Max 2000 points/stroke (client splits into continuation stroke past ~1500); max 128 points/POST; request body cap 64 KB → 413.
- Rate limit ~25–30 POSTs/s per client → 429; drop excess cursors silently, never drop e/del.
- Per-client SSE queue 512 frames; max 20 SSE clients (503 above); reconnect backoff as in #10.
- Board memory cap ~300k points / ~2000 strokes (~2.4 MB flat float[]) — beyond that refuse new ink with a clear "board full" state rather than OOM the app.
- Orphan sweep 10 s; clear is host-only.

BUILD ORDER

This week (stability + live feel):
1. Kill BoardClient localhost SSE → in-process listener into a ConcurrentLinkedQueue<RemoteCmd>; single-owner Bitmap drain (2 ms budget, deferred while penDown); 10–12 Hz remote push + post-stroke Regal cleanup; ≤4 dirty rects.
2. Protocol: HTTP/1.1 keep-alive + /api/ev batched s/p/e with single in-flight POST at ~50 ms; server seq + epoch; snapshot includes active strokes, chunked; per-client bounded SSE queues with disconnect-on-overflow.
3. Idempotency (off, cid LRU), orphan sweep, point decimation and caps from #20; Last-Event-ID ring if time.
4. Viewer: two stacked canvases; ignore own SSE points by cid (adopt id only).
5. Author-scoped undo + whole-stroke eraser tombstones.

Next: named cursors + laser; sticky note + highlighter; client-side PNG export; tablet del re-raster.

Later (queued issues): persistence #20, attachments/PDF #21, Drive sync #22.

Never (for this architecture): CRDT/OT, WebSocket (until WAN), pixel eraser, lasso/transform gizmos, connectors, WebView on the tablet.
