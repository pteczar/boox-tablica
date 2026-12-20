# Design: select, move, resize, delete — plus arrows and shapes v1 (object layer, v14–v16)

Status: build-ready spec. Three files, three owners, no shared write access. No new dependencies, no
WebSocket, no CRDT. Read together with `design-cursors-notes.md` §2 (notes: schema, `/api/note`,
`note`/`notedel`, snapshot order, `WebSink.notesChanged`), `design-persistence-attachments.md` §A
(`board.json` v1, seq/id high-water, ring + Last-Event-ID) and the **current** `BoardServer.java`
(v13: `acceptNote`, `acceptDel`, `buildSnapshotLocked`, `pushLocked`, `notesToSink`, `serializeBoardLocked`,
`loadBoard`, `WebSink`) — where this document and the older ones disagree, this document wins, and
where the code disagrees with the older docs, the code wins.

The complaint this answers, verbatim: *„karteczki mają różne strzałki, jakieś przesuwanie rzeczy na
tablicy, tego tu nie widać wcale… jak narysuję coś albo dodam karteczki to muszę mieć możliwość, aby
to przesuwać i modyfikować w obu miejscu"* — select, move, resize, delete and arrows, editable from
the browser **and** with the pen on the tablet.

---

## 0. Contract freeze (all three agents build against this; nothing here is negotiable in code)

0.1 **Files and owners.** One file = one agent, for the whole of v14–v16.

| owner | file | owns |
|---|---|---|
| **A** | `app/src/main/java/pl/teczar/onyxspike/BoardServer.java` (+ `tools/*.py` tests) | object store, `/api/obj`, `/api/objects`, frames, snapshot, `WebSink`, `board.json`, `UI_VERSION` |
| **B** | `app/src/main/assets/viewer.html` | toolbar/tools, hit-test, marquee, drag preview, resize handles, undo stack, `VER` |
| **C** | `app/src/main/java/pl/teczar/onyxspike/MainActivity.java` | `SEL`/`DEL` buttons, objects mirror, `repaintRect`, pen gestures, `WebSink` implementation |

Nobody edits another owner's file. A needed change to the contract is appended to §10 of this document
*and* the other owner re-reads §10; it is never "fixed" inside a sibling file.

0.2 **Frame classes.** `obj` is a *stored* frame (gets `seq`, enters the ring, is replayed by
Last-Event-ID, and is re-emitted by the snapshot as `op:"add"`, `sn:1`). `GET /api/objects` is
read-only and never consumes a `seq`. No existing frame changes shape; `del` keeps its shape and
widens its scan.

| method | path | body | reply |
|---|---|---|---|
| POST | `/api/obj` | `{"op":"move"\|"set"\|"add"\|"z", "uid":…, …}` | `{"ok":true,…}` |
| GET | `/api/objects` | – | `{"seq":N,"notes":[…],"objects":[…]}`, `Cache-Control: no-store` |

0.3 **Version strings** (must match exactly, or stale tabs reload-loop):
step 1 `v14-20261220-selectmove` · step 2 `v15-20261220-arrows` · step 3 `v16-20261220-shapes`.
`BoardServer.UI_VERSION` (A) and `viewer.html` `VER` (B) change together at the end of each step.
Mid-rollout tabs are safe: both clients ignore unknown `t` / `op` / `k` silently.

0.4 **Constants** (same numbers in all three files):

| name | value | meaning |
|---|---|---|
| `TOL` | `10 / cam.s` (`10 / camScale`) | pick tolerance ≈ 10 css px, in world units |
| `HTOL` | `12 / cam.s` | handle hit radius; handles drawn at `8 / cam.s` |
| `SNAP` | `24 / Math.min(1, cam.s)` | arrow-end snap distance, world units (≥ 24 world at any zoom) |
| `MARGIN` | `6` | world units an attached arrow end sits *outside* the target bbox |
| `MIN_SHAPE` | `20` | min rect/ellipse w,h and min line length after clamping |
| `MIN_DRAG` | `8` world units (create) / `3` css px (click vs drag) | discard thresholds |
| `FILL` | `0.15` | default shape fill alpha; clamp `0 … 0.4` |
| `MAX_OBJECTS` | `300` | shapes + arrows per board; add beyond → `507 too_many_objects` |
| `MAX_OBJ_BODY` | `4096` | `/api/obj` body cap → `413` |
| `MAX_MOVE` | `4000` | `|dx|`,`|dy|` cap; then clamped so the moved union stays inside the board box |
| `DRAG_HZ` | `6` (160 ms) | tablet drag-preview repaint rate |
| board box | `[-500, 8000]` both axes | `clampCoord` (existing) |

0.5 **Pitfalls in the tree you are about to edit** (each one has already cost a round):
1. Dispatch is prefix-based. `path.startsWith("/api/obj")` also matches `/api/objects` — the
   `GET /api/objects` branch must sit **before** the POST prefix block, next to `/api/notes`.
2. `org.json.JSONArray.length()` is a **method**, not a field.
3. Every new `WebSink` method must be `default` (older tablet builds keep compiling) **and** be
   implemented verbatim in `MainActivity`'s anonymous `WebSink` — a signature mismatch fails the build.
4. New `obj` branches must be added to `acceptDel`, `buildSnapshotLocked`, `serializeBoardLocked` and
   `loadBoard`; a missing one silently loses objects on restart.
5. `VER != UI_VERSION` reloads every open tab in a loop. Bump both or neither.
6. Tablet: the board bitmap is written **only** by the pen thread and the `InkRender` loop. `repaintWorld`
   / `repaintRect` are the only full-region writers; the render loop must **not** run remote ops while
   `penDownNow`. After any buffer write under `PUSH`, call `renderAll()` then `pushDirty()`.
7. Tablet refresh modes: use `UpdateMode.GU` for region updates (same as `end()` / `remoteEnd`).
   `HAND_WRITING_REPAINT_MODE` is mono-only and this device is Kaleido colour — do not use it here.
8. `reset()` / snapshot handling in the viewer follows the persistence rule in the tree at build time
   (reset on the first `sn` frame, ignore frames with `seq <= snapSeq`). Whatever it is, `objects`
   must be cleared in `reset()` alongside `strokes` and `notes`.

0.6 **The one universal client rule** (§3.2): *a drag preview is a draw-time offset; the model is
mutated only by the broadcast echo.* Both clients, every op. No optimistic writes, no per-frame traffic.

---

## 1. Object model

1.1 **Stores (server, all guarded by the existing `history` lock).** `history` (`Stroke`), `notes`
(`Note`), and one new list/`HashMap` pair: `objects` / `objById` of `Obj`. `Obj` holds
`id, uid, pg, seq, k, x, y, w, h, rev, c, w, f, x1, y1, x2, y2, attachA, attachB`. New kinds:
`rect`, `ellipse`, `line`, `arrow`. `id` comes from the **shared** counter `strokeId` (its real name
in code; do not rename it — `board.json` stores it as `"id"` and the notes path reads it). `k` is the
kind discriminator; `seq` is the seq of the object's last `add` (order within its layer).

1.2 **Unified view (clients only — no wire change).** Every selectable thing is addressable as

```
{ id, kind, uid, pg, seq, c, w, f?, text?, attach? , geometry… }
kind ∈ "stroke" | "note" | "rect" | "ellipse" | "line" | "arrow"
```

| kind | source of truth on the wire | geometry (world coords) | extra |
|---|---|---|---|
| `stroke` | `start`/`pt`/`end` (v9, untouched) | `pts: [[x,y],…]` | `c`,`w`,`a`,`hl` |
| `note` | `note` frame (v12, untouched shape) | `x,y,w,h` top-left + size | `c`,`text` |
| `rect`,`ellipse` | `obj` frame, `k` | `x,y,w,h` | `c`,`w`(border),`f`(fill α) |
| `line` | `obj` frame, `k` | `x,y,w,h` (w,h ≥ 0) + `rev` 0/1 | `c`,`w` |
| `arrow` | `obj` frame, `k` | `x1,y1,x2,y2` | `c`,`w`,`attach:{a,b}` |

`line` is the diagonal of a normalised bbox: `rev:0` → `(x,y)–(x+w,y+h)`; `rev:1` → `(x+w,y)–(x,y+h)`.
That keeps every bbox object on the same move/resize math. Arrows are **not** bbox objects (they
attach, §4). No screen coordinates in any frame; `pg` is always 0 in v1.

1.3 **Why no single frame type.** Strokes are point streams (`/api/ev`, v9); notes are v12 and already
persisted; a v12/v13 tab must keep working. So the new frame type `obj` carries only the four new
kinds **plus** the move/set ops on *any* kind, and every existing frame keeps its exact shape.

1.4 **`board.json` (A).** Add a top-level `"objects":[…]` between `"notes"` and `"items"`, field
names identical to `GET /api/objects` (`id,k,uid,pg,seq,x,y,w,h,rev,c,w,f` or `x1,y1,x2,y2,attach`).
`"v"` **stays 1** and the loader treats a missing `"objects"` as `[]`. Reason: a bumped `v` makes a
v13 build reject the whole file (`v != BOARD_SCHEMA` → empty board → next save wipes everything);
an additive key costs only shapes/arrows if someone rolls back. Document that in the commit message.
`id` high-water: extend the existing `maxId` loop over `objects` too (it already covers strokes + notes);
`seq` high-water unchanged.

1.5 **Layers, bottom → top, identical on both clients** (this fixes hit-test priority too):
page → **notes** (seq order) → **shapes** (seq order) → **arrows** (seq order) → **ink** (strokes,
history order) → selection overlay (viewer only, never persisted).
Consequences: ink always covers shapes/arrows/notes (existing invariant, unchanged); an arrow tip is
never hidden by the note it points at; `z` never crosses a layer (notes can never go above ink).

1.6 **Colour / style.** `c` ∈ the 5 palette hexes (`paletteHex`, unchanged). `w` = world width:
arrows default 3, shape border default 2, both clamped `1…12`. `f` = fill alpha, shapes only,
default `0.15`, clamped `0…0.4`, `0` = outline only. Notes keep their existing fixed 0.16 tint (§2.5
of the notes design) — not affected by `f`.

---

## 2. Selection model

2.1 **State.** Viewer: `const sel = new Set();` (ids) + two helpers `objOf(id)` (finds in
`strokes`/`notes`/`objects`) and `bboxOf(o)` (stroke → min/max over `pts`; others → `{x,y,w,h}`;
arrow → min/max of its two ends). Tablet: `long[] sel` (≤ 64) + `volatile boolean selectMode`.

2.2 **Tolerance** `TOL = 10 / cam.s` (§0.4): pick tolerance is ~10 css px in world units at any
zoom, and never a fixed world number (a 10-world-unit tolerance is invisible at `cam.s = 0.3`).

2.3 **Hit test `pick(wx, wy)` — first hit wins, in this order:**
1. handles of the current selection (only when exactly one bbox object is selected): 4 corners for
   note/rect/ellipse, 2 endpoints for line/arrow; radius `HTOL`.
2. shapes, top-most first (reverse `seq`), then notes, top-most first: point inside bbox, no tolerance.
3. arrows, top-most first: `segDist(wx, wy, x1, y1, x2, y2) <= max(w/2, TOL)`.
4. strokes, reverse history order: existing `hitStroke(st, wx, wy, TOL)` (viewer) / an equivalent
   `hitStroke(WStroke, wx, wy, tol)` (tablet) — point-to-segment distance ≤ `max(st.w/2, TOL)`.
Handles are drawn only for a single selection: multi-selection is move/delete only (no group resize).

2.4 **Marquee (box select).** World rect from pointerdown to pointerup (draw live). Selects: every
note/shape whose bbox **intersects** the rect; every arrow either of whose endpoints is inside; every
stroke with **any point** inside. Shift = add to the selection instead of replacing. Cap 200 ids
(viewer) / 64 (tablet) — stop adding past the cap.

2.5 **Gestures, viewer** (new tool `sel`, button `#toolSel` between `#toolErase` and `#toolUndo`):
- pointerdown on a handle of the current selection → resize / endpoint drag.
- pointerdown on an already-selected object → move drag (whole selection).
- pointerdown on an unselected object → select it (Shift: toggle/add), then move drag.
- pointerdown on empty → marquee (clears the selection unless Shift).
- pointerup with < 3 css px of travel → a *click*: on an object = select only it; on empty = deselect all.
- `Escape`: cancels the drag/marquee in flight (no request, restore pre-drag selection); a second
  `Escape` clears the selection. `Delete` / `Backspace`: delete the selection (`/api/del`, §3.4).
- `Space`+drag in Select mode pans; `Shift`+drag in Pan mode also starts a marquee (same code path);
  wheel/pinch zoom unchanged. Opening the note editor, switching tool, or wheel closes any drag.
- Other tools (pan/draw/erase/note/hl/laser) are untouched.

2.6 **Selection overlay.** Viewer draws it in `render()` on `#board` after the strokes: 1.5/cam.s px
`#1B6EF3` outline around each selected bbox inflated by `6/cam.s`, plus handles (`8/cam.s` squares,
white fill, blue stroke). Marquee rect, snap outline and the arrow rubber-band go on `#fx` (ephemeral,
`fxDirty()` while active) — never on `#board`. Tablet draws outline+handles into the buffer and
repaints only the affected rect (§7.4).

2.7 **Tablet** uses the same order and tolerance in world coords with `camScale`; details in §7.

---

## 3. Move, resize (`set`), delete (`del`), z-order (`z`)

### 3.1 `POST /api/obj {"op":"move"}`

```json
{"op":"move","uid":"u_k7f2","ids":[118,131,812],"dx":24.0,"dy":-10.5,"cid":"m_k7f2:7"}
```
→ `{"ok":true,"n":3}`

Server rules (A), all inside the existing validate → mutate → `++seq` → `pushLocked` → release pattern:
1. `uid` required (`sanitizeUid`, non-empty); else `400 {"ok":false,"err":"bad_obj"}`. `ids` 1…200 ints.
   `dx,dy` finite else 0; clamp each to `±MAX_MOVE`.
2. `ids` no author check: **moving/deleting someone else's object is allowed** (last-writer-wins, same
   as `/api/del` and `/api/note` today). No per-object locks.
3. Collect the found objects across all three stores. If none, or `dx == 0 && dy == 0` → `{"ok":true,"n":0}`,
   no `seq`, no frame (retry-safe).
4. Compute the union bbox of the found objects, then shrink `dx,dy` **uniformly** so that
   `union + (dx,dy)` stays inside `[-500,8000]²`. One delta for all ids, so clients stay exact.
5. Mutate in place: stroke → every `pt += (dx,dy)`; note, rect, ellipse, line → `x += dx; y += dy`;
   arrow → `x1,x2 += dx; y1,y2 += dy`.
6. Arrow fix-up: recompute endpoints (§4.4) for every arrow that is in the moved set **or** attached
   to a moved object. Recomputed arrows ride in the **same** frame as `upd` (one `seq`, no extra frames).
7. `++seq`, `pushLocked` with:
```json
{"t":"obj","seq":2071,"ep":1,"op":"move","ids":[118,131],"dx":24.0,"dy":-10.5,"uid":"u_k7f2","cid":"m_k7f2:7","upd":[{"id":140,"x1":238.0,"y1":142.0,"x2":300.0,"y2":220.0}]}
```
   `cid` is echoed on the live frame only (same rule as the note add frame), never in the snapshot.
   `upd` is omitted (or `[]`) when no arrow changed.
8. `scheduleFlush()`; then **outside the lock**: `webSink.objMoved(seq, ids, dx, dy)` (once per frame)
   and `objectsToSink()` when any note/shape/arrow was involved (throttled, §8.4).
9. NOT per-frame point spam: one request per drag, one frame per request. No `pt` frames are produced
   by a move, ever.

### 3.2 Client rule for `move` (both clients)

- **Preview**: a transient offset, applied at draw time only. Viewer: `o._dx/_dy` set on the dragged
  objects, `render()` adds them; attached arrows are recomputed locally for the preview (§4.4).
  Tablet: `dragDx, dragDy` + `repaintRect(union)` (§7.6).
- **Commit** on pointerup: POST once with the total `dx,dy` (rounded to 0.1), keep the preview offset
  until the echo arrives. On the `obj move` frame with `uid == ME` and `cid == pending cid` (or, for
  old frames, ids+delta matching): clear the offset, apply the frame, remove `pending`. On HTTP
  failure/timeout (2 s): clear the offset, repaint, `stateEl`/HUD shows `move failed`; nothing changed.
- **Apply** (any `obj move` frame): shift strokes by id, notes by id, shapes by id; then write every
  `upd` entry verbatim onto its arrow (the server value wins over the local recompute — it is the only
  place where the clamped delta can differ from what the client asked for). Then one `render()`.
- A frame with `seq <= snapSeq` is ignored (persistence rule). A `del` of a dragged id cancels the drag.
- A duplicate frame is harmless: every shift is keyed by `seq`, so it is applied at most once.

### 3.3 `POST /api/obj {"op":"set"}` — resize / full geometry

```json
{"op":"set","uid":"u_k7f2","id":118,"x":144.0,"y":70.0,"w":320.0,"h":170.0}
```
- **note** → delegates to the `/api/note` `set` path and emits the existing `note` frame (same object,
  same clamps `w 80…1200`, `h 40…2000`, `c` whitelisted); no second frame type. The frame already
  carries full geometry (`noteJson` always writes `x,y,w,h,c,text`) — the viewer's `upsertNote` today
  merges only `text` on `op:"set"`; **B must merge `x,y,w,h,c` too** (one line, §2.2 of the notes design
  said geometry was immutable — that is over now).
- **rect / ellipse** → `{"op":"set","uid":…,"id":150,"x":40.0,"y":60.0,"w":300.0,"h":180.0}` (optional
  `c`,`w`,`f`) → frame `{"t":"obj","seq":N,"ep":E,"op":"set","k":"rect","id":150,"uid":…,"pg":0,"x":…,"y":…,"w":…,"h":…,"c":"#1B6EF3","w":2.0,"f":0.15}`
  — a **full** object like an `add` frame.
- **line** → same plus `"rev":0|1`; `w,h ≥ 0`, length `≥ MIN_SHAPE`, else `400 bad_obj`.
- **arrow** → `{"op":"set","uid":…,"id":151,"x1":…,"y1":…,"x2":…,"y2":…,"attach":{"a":118,"b":null},"c":…,"w":…}`;
  attaches are validated (must be an existing note/shape), an attached end is snapped to the bbox edge
  (§4.4) before broadcast; frame = full `obj set` with `k:"arrow"`.
- **stroke** → `400 {"ok":false,"err":"bad_obj"}` (strokes are not resizable in v1; they are only moved).
- Geometry identical to what is stored → `{"ok":true}`, **no `seq`, no frame** (existing retry rule).
- `++seq`, `pushLocked`, `scheduleFlush()`, `objectsToSink()`. Attached arrows are recomputed in place
  (no extra frames: clients recompute locally from the new bbox, §4.4).
- Resize anchors the opposite corner; the client clamps before sending and the server clamps again.

### 3.4 `del` — reuse `POST /api/del` (no new endpoint)

`{"ids":[118,150,812],"uid":"u_k7f2"}` → `{"ok":true}`. `acceptDel` (A) scans **strokes, notes and
objects** in one pass and emits one frame as it does today:
`{"t":"del","seq":N,"ep":E,"ids":[118,150,812]}`. Unknown ids ignored, as today. `uid` is accepted and
ignored for author checks (host/tablet may delete anything; the browser's eraser and Delete key use the
same call). `WebSink.del(ids)` unchanged; `objectsToSink()` fires so the tablet refetches. Attached
arrows are **not** deleted and no extra frame is emitted — a dangling `attach` is inert (§4.5).
`/api/note {"op":"del"}` and its `notedel` frame stay for v12 tabs; new code uses `/api/del` only.

### 3.5 `z` — OPTIONAL, not in the three-step plan

```json
{"op":"z","uid":"u_k7f2","id":118,"z":"front"}
```
→ `{"t":"obj","seq":N,"ep":E,"op":"z","id":118,"z":"front","uid":"…"}`. Implementation: move the object
to the end of its own kind list and set its `seq = ++seq`; clients re-sort that kind by `seq` and
re-render. Only `front`/`back`. Strokes → `400`. Never crosses a layer (§1.5). Ship it only if step 3
lands early; a `z` frame received by a client that does not implement it is ignored.

---

## 4. Arrows / connectors v1

4.1 **Object.**
```json
{"id":141,"k":"arrow","uid":"u_k7f2","pg":0,"seq":2072,"x1":100.0,"y1":200.0,"x2":236.0,"y2":142.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":118}}
```
4.2 **Create.** `POST /api/obj`:
```json
{"op":"add","k":"arrow","uid":"u_k7f2","pg":0,"x1":100.0,"y1":200.0,"x2":300.0,"y2":220.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":null}}
```
→ `{"ok":true,"id":141}`. Server: endpoints clamped to the board box; length `≥ MIN_SHAPE` else `400`; `c` via `paletteHex`;
`w` clamp `1…12`; `attach` defaults to `{"a":null,"b":null}`, any given id must be an existing
note/shape (else `null` — the server never infers an attachment); `id = ++strokeId`, `seq = ++seq`;
frame is the full object:
```json
{"t":"obj","seq":2072,"ep":1,"op":"add","k":"arrow","id":141,"uid":"u_k7f2","pg":0,"x1":100.0,"y1":200.0,"x2":236.0,"y2":142.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":118}}
```
At `MAX_OBJECTS` → `507 {"ok":false,"err":"too_many_objects"}`.

4.3 **Creating in the viewer** (tool `arrow`, button `#toolArrow`): pointerdown = start, drag = rubber
band on `#fx` (thin line + head), pointerup = one `add` POST. While dragging, either end within `SNAP`
of a top-most note/shape bbox → draw that bbox outline on `#fx` (2/cam.s, `#1B6EF3`, dashed) and send
that id in `attach`. The snapped end is drawn at the bbox edge (`edgePoint`, §4.4). A drag shorter than
12 css px creates nothing. Elbow/curved arrows: not built.

4.4 **`arrowEnds` — the pure function that both ends must implement identically** (JS shown; Java is a
line-for-line port rounding with `num()` to 0.1 world units; JS rounds with `r1`):

```js
const MARGIN = 6;
function edgePoint(b, tx, ty) {              // b = {x,y,w,h}; border point along centre -> (tx,ty)
  const cx = b.x + b.w / 2, cy = b.y + b.h / 2, dx = tx - cx, dy = ty - cy;
  if (Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6) return [cx, cy];
  const hw = b.w / 2 + MARGIN, hh = b.h / 2 + MARGIN;
  const k = Math.min(hw / Math.max(1e-6, Math.abs(dx)), hh / Math.max(1e-6, Math.abs(dy)));
  return [cx + dx * k, cy + dy * k];
}
function arrowEnds(a, bboxOfId) {            // bboxOfId(id) -> note|shape {x,y,w,h} or null (dangling)
  const A = a.attach && a.attach.a ? bboxOfId(a.attach.a) : null;
  const B = a.attach && a.attach.b ? bboxOfId(a.attach.b) : null;
  let [x1, y1, x2, y2] = [a.x1, a.y1, a.x2, a.y2];
  const cA = A ? [A.x + A.w / 2, A.y + A.h / 2] : [x1, y1];
  const cB = B ? [B.x + B.w / 2, B.y + B.h / 2] : [x2, y2];
  if (A) [x1, y1] = edgePoint(A, B ? cB[0] : x2, B ? cB[1] : y2);
  if (B) [x2, y2] = edgePoint(B, A ? cA[0] : x1, A ? cA[1] : y1);
  return [x1, y1, x2, y2];
}
```
Rules: (a) both ends attached → each end points at the *other* bbox centre; (b) one end attached → it
points at the free end; (c) missing target → treated as `null`, endpoints unchanged (dangling is inert);
(d) the server runs it **after** the geometry mutation, i.e. against the new bboxes; (e) clients run it
locally after applying *any* geometry change (move, resize, note `set`) and for the drag preview; (f)
`upd` entries in a `move` frame overwrite the local result — the server is authoritative there.

4.5 **Dangling attach.** Deleting an attached note/shape leaves the arrow with its last endpoints and a
dead id in `attach`. Nothing breaks: `bboxOfId` returns `null` → rule (c). No extra frames on `del`, no
cleanup pass. Any later `set` on that arrow writes a fresh `attach` (the client sends `null` for an end
that is not within `SNAP` of a live bbox).

4.6 **Rendering.** Segment `(x1,y1)→(x2,y2)`, width `max(w, 0.9/cam.s)` (viewer) / `max(0.6, w*camScale)`
(tablet), round caps. Head: filled triangle at the **(x2,y2)** end, length `10 + 2*w` and half-width
`5 + w` world units (clamped to `0.45 × segment length` so short arrows do not invert), rotated to the
segment direction. Viewer: one `ctx` path on `#board`. Tablet: `Canvas.drawLine` + a `Path` triangle in
the buffer. Selection = 2 endpoint handles (and the outline of the segment's bbox inflated by
`6/cam.s`).

4.7 **Editing an arrow end.** Drag an endpoint handle → preview (offset + `arrowEnds` against the
*current* bboxes, so it visibly snaps while dragging). On release: if the end is within `SNAP` of a
note/shape bbox → `attach` = that id, otherwise `null`; one `obj set` with `x1,y1,x2,y2,attach`
(and `c`,`w` unchanged). Server re-snaps the attached end and broadcasts the full `obj set` frame,
which both clients adopt verbatim.

4.8 **Caps.** Arrows + shapes share `MAX_OBJECTS = 300`; attach targets are notes and shapes only
(never strokes, never arrows); `SNAP` as §0.4.

---

## 5. Shapes v1 (after arrows, minimal)

5.1 **Kinds** `rect`, `ellipse`, `line`. `POST /api/obj`:
```json
{"op":"add","k":"rect","uid":"u_k7f2","pg":0,"x":40.0,"y":60.0,"w":300.0,"h":180.0,"c":"#1B6EF3","w":2.0,"f":0.15}
```
→ `{"ok":true,"id":150}`; the broadcast frame:
```json
{"t":"obj","seq":2060,"ep":1,"op":"add","k":"rect","id":150,"uid":"u_k7f2","pg":0,"x":40.0,"y":60.0,"w":300.0,"h":180.0,"c":"#1B6EF3","w":2.0,"f":0.15}
```
Server: `w,h` clamp to `MIN_SHAPE…4000` (a smaller drag is still created at 20×20; the client already
discards drags < 12 css px); `f` default 0.15, clamp `0…0.4`; border `w` default 2, clamp `1…12`;
`c` via `paletteHex`; line: `w,h ≥ 0`, `rev` from the drag direction (`rev = (x2−x1)·(y2−y1) < 0`),
length `≥ MIN_SHAPE` else `400`. `add` echoes `cid` on the live frame only, exactly like notes.

5.2 **Creating in the viewer.** Three buttons `#toolRect`, `#toolEllipse`, `#toolLine` after
`#toolArrow` (five tool buttons + the existing five; keep them 28 px high, the row scrolls if needed).
pointerdown → drag preview on `#fx` (`tint(c, FILL)` fill + `c` border `2/cam.s` px); pointerup → one
`add` POST; < 8 world units → discard, no request.

5.3 **Rendering.** `rect`: fill `tint(c, f)` then border `c`, width `max(w, 0.9/cam.s)`; `ellipse`:
same with `ctx.ellipse(x+w/2, y+h/2, w/2, h/2, 0, 0, 2π)`; `line`: one segment from the bbox diagonal
per `rev`. Tablet: `drawRect` / `drawOval` / `drawLine`, fill `hlTint(color, f)`, border
`Math.max(1f, w*camScale)`.

5.4 **Editing.** Same move/resize ops as notes: 4 corner handles (rect/ellipse), 2 endpoint handles
(line); resize anchors the opposite corner; min 20×20; commit on pointerup with **one** `obj set`
(full geometry, §3.3). No rotation, no flip, no text inside a shape.

5.5 **Layer**: above notes, below arrows and ink (§1.5); order within the layer is creation `seq`.

---

## 6. Undo interaction

6.1 Own-stroke undo is **unchanged**: `myIds` + `undoOwn()` → `POST /api/del` with your own stroke ids.
6.2 One stack (`undoStack`, cap 50, per tab, not persisted, not shared) also records object ops in the
order performed: `{t:'move', ids, dx, dy}`, `{t:'set', id, k, prev:{x,y,w,h,rev,x1,y1,x2,y2,c,w,f}}`,
`{t:'add', id}`. Nothing is pushed for ops that came from a frame (only for your own committed ops).
6.3 Popping: `move` → `POST /api/obj move` with `−dx,−dy` (a new forward op — this is what "undo a note
move" means); `set` → `POST /api/obj set` with the previous geometry; `add` → `POST /api/del` with that
id; `del` → **not undoable** in v1 (popping it is a no-op with a `stateEl` hint). `Ctrl/Cmd+Z` and the
`#toolUndo` button share the stack (`undoOwn()` pops the top entry; if it is a stroke id it keeps the
old path).
6.4 Moving/resizing/deleting someone else's object is allowed and undoing your own such action is just
the inverse op; there is no ownership check and no conflict detection (last-writer-wins). You can never
undo a move you did not make.
6.5 Tablet: no undo stack. Deleting on the tablet is irreversible in v1 — say so in the button's
long-press toast/log, not in a dialog.

---

## 7. Tablet UX for e-ink (`MainActivity.java`)

7.1 **Buttons.** Two `Button`s in the existing top-right stack (same style as `STYL`/`KAL`/`REGION`,
180 px wide × 150 px tall, right margin 20): `SEL` at top 630 (`"SEL OFF"`/`"SEL ON"`) and `DEL` at top
790 (`"DEL"`, disabled while `sel.length == 0`). Toggling `SEL` only flips
`InkSurface.selectMode` (volatile); it never touches the buffer. While `SEL` is ON the pen **never**
draws ink: `penListener.onDown/onMove/onUp` route to `surface.selDown/selMove/selUp` and skip
`board.strokeStart/strokePoint/strokeEnd`. `penDownNow` is still set/cleared exactly as today, so
`drainRemote` keeps deferring remote ops until pen-up — and a gesture in `SEL` mode can never be
interrupted by a remote repaint.

7.2 **Objects mirror.** Replace the notes-only mirror with one refetch of `GET /api/objects`:
`volatile List<Note> notes` + `volatile List<Obj> objects` published together, plus
`volatile long objsSeq` = the response `seq`. `objMoved(seq, ids, dx, dy)` frames with `seq <= objsSeq`
are dropped. Structural changes (`objectsChanged()`) → `objectsDirty` → render-loop background fetch
(existing single-flight `renderNotesAndRepaint` pattern, renamed/extended to `renderObjectsAndRepaint`),
deferred while `penDownNow` (retry after pen-up via `objectsRepaintPending`). A failed fetch keeps the
previous lists. `/api/notes` stays served for v12 builds; the tablet stops calling it.

7.3 **Hit test** = §2.3 in world units with `TOL = 10 / camScale`. Selection = `long[] sel` (≤ 64).
Any selection change repaints only the union of the old and the new selection rects.

7.4 **The new primitive `repaintRect(Rect r)`** — the region-limited twin of `repaintWorld()`:
```
clipRect(r) → white → notes → shapes → arrows → strokes → selection overlay → restore
renderAll() → dirtyNow ∪= r      (then, outside: if (PUSH) pushDirty() else postPartial(); GU on r)
```
`repaintWorld()` becomes `repaintRect(0,0,w,h)`. Callers: the render loop (not while `penDownNow`) and,
while the pen is down, the pen thread — the same two threads that own the buffer today, so the
single-owner rule is preserved. One `EpdController.invalidate(view, r, UpdateMode.GU)` per repaint
(§0.5.7); no `GC`, no full-screen refresh for anything in this feature.

7.5 **Pen gestures in `SEL` mode** (pen thread only, all coordinates via `wx()/wy()`):
- down on a handle of the current selection → handle drag (resize note/rect/ellipse, endpoint drag for
  line/arrow);
- down on an already-selected object → move drag (whole selection);
- down on an unselected hit → select it (repaint old ∪ new selection rect), then the same stroke moves
  it once the pen has travelled ≥ 6 screen px;
- down on empty → marquee (rect on screen, converted to world); pen-up selects everything intersecting
  (Shift is not available on the tablet — the marquee replaces the selection);
- tap on empty (< 6 px travel) → deselect all.
`onTouchEvent` (two-finger pan/zoom) is untouched; two fingers keep working in `SEL` mode.

7.6 **Drag preview — no modal, no full-screen repaint.** The model is **not** mutated during the drag.
`selMove` keeps `dragDx, dragDy` (world) and, at most every 160 ms and only when ≥ 4 screen px moved,
calls `repaintRect(union(bboxBefore, bboxAfter))`; the draw pass adds `(dragDx, dragDy)` to the dragged
ids and recomputes attached arrows with `arrowEnds` (same function as §4.4). Cost is one GU refresh of
the moved object's union rect (typically ≤ 600×400 px), so only that rect flashes; at 6 Hz the display
queue never backs up. On `selUp`: POST `{"op":"move",…}` once and **keep** the offset until the echo
arrives; if the POST fails, zero the offset, `repaintRect(union)`, HUD text `MOVE FAIL`.

7.7 **Applying remote ops.** `WebSink.objMoved(seq, ids, dx, dy)` → queue `RC_OBJ_MOVE` →
`drainRemote` (budget 2 ms, same gate as ink): if `seq <= objsSeq` drop; else shift matching
`WStroke.pts` by `(dx,dy)`, shift matching `Note.x/y`, record the union of the affected bboxes
(before ∪ after) and request `repaintRect(union)`. `WebSink.objectsChanged()` → `RC_OBJ_REFRESH` →
the render-loop refetch (§7.2) → `repaintRect(union of changed bboxes)`; a full `repaintWorld()` is
acceptable only for a refresh that changed more than 8 objects. `RC_OBJ_MOVE`/`RC_OBJ_REFRESH` are
new `RC_*` kinds (`RC_OBJ_MOVE = 8`, `RC_OBJ_REFRESH = 9`) and, like note ops, are re-queued at the tail
when `penDownNow`.
`WebSink.del(ids)` → existing `RC_DEL` → `remoteDelete` also drops notes/objects ids from the mirror
(cheap), and `objectsChanged()` guarantees the refetch that makes it exact.

7.8 **Delete on the tablet.** `DEL` → one loopback `POST /api/del {"ids":[sel…],"uid":"t"}` via the
existing `HttpURLConnection` helper pattern (`/api/del` is already exercised by the viewer). Clear `sel`
and repaint the old selection rect after sending. No confirmation dialog in v1.

7.9 **Not on the tablet** (keep it honest): no text editing, no note/shape/arrow *creation*, no undo, no
keyboard, no lasso. The stylus still draws ink whenever `SEL` is OFF.

---

## 8. Wire reference (exact), WebSink, limits, NOT built

8.1 **All `obj` frames** (`seq`, `ep` present on every one; `sn:1` on snapshot re-emissions only):

```json
{"t":"obj","seq":2060,"ep":1,"op":"add","k":"rect","id":150,"uid":"u_k7f2","pg":0,"x":40.0,"y":60.0,"w":300.0,"h":180.0,"c":"#1B6EF3","w":2.0,"f":0.15}
{"t":"obj","seq":2061,"ep":1,"op":"add","k":"ellipse","id":151,"uid":"u_k7f2","pg":0,"x":400.0,"y":60.0,"w":220.0,"h":120.0,"c":"#1E9E52","w":2.0,"f":0.15}
{"t":"obj","seq":2062,"ep":1,"op":"add","k":"line","id":152,"uid":"u_k7f2","pg":0,"x":40.0,"y":300.0,"w":260.0,"h":80.0,"rev":1,"c":"#111111","w":3.0}
{"t":"obj","seq":2072,"ep":1,"op":"add","k":"arrow","id":141,"uid":"u_k7f2","pg":0,"x1":100.0,"y1":200.0,"x2":236.0,"y2":142.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":118}}
{"t":"obj","seq":2073,"ep":1,"op":"set","k":"rect","id":150,"uid":"u_k7f2","pg":0,"x":40.0,"y":60.0,"w":360.0,"h":180.0,"c":"#1B6EF3","w":2.0,"f":0.15}
{"t":"obj","seq":2074,"ep":1,"op":"set","k":"arrow","id":141,"uid":"u_k7f2","pg":0,"x1":100.0,"y1":200.0,"x2":262.0,"y2":150.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":null}}
{"t":"obj","seq":2071,"ep":1,"op":"move","ids":[118,131],"dx":24.0,"dy":-10.5,"uid":"u_k7f2","cid":"m_k7f2:7","upd":[{"id":140,"x1":238.0,"y1":142.0,"x2":300.0,"y2":220.0}]}
{"t":"obj","seq":2075,"ep":1,"op":"move","ids":[150],"dx":-12.0,"dy":4.0,"uid":"u_k7f2"}
```
Snapshot re-emission (notes, then objects, then strokes — notes first so arrows can resolve `attach`
on the first draw; every frame takes a fresh seq, ids are preserved):
```json
{"t":"obj","seq":5001,"ep":1,"op":"add","k":"rect","id":150,"uid":"u_k7f2","pg":0,"x":40.0,"y":60.0,"w":300.0,"h":180.0,"c":"#1B6EF3","w":2.0,"f":0.15,"sn":1}
{"t":"obj","seq":5002,"ep":1,"op":"add","k":"arrow","id":141,"uid":"u_k7f2","pg":0,"x1":100.0,"y1":200.0,"x2":236.0,"y2":142.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":118},"sn":1}
```
Existing frames reused unchanged: `note` (`add`/`set`, now with geometry on `set`), `notedel`,
`del`, `start`/`pt`/`end`, `clear`, `ver`, `view`. `clear` still wipes **strokes only** — notes,
shapes and arrows survive it.

8.2 **`GET /api/objects`:**
```json
{"seq":2075,
 "notes":[{"id":118,"uid":"u_k7f2","pg":0,"seq":1050,"x":144.0,"y":69.5,"w":240.0,"h":120.0,"c":"#E68A00","text":"Ship the spike Friday"}],
 "objects":[{"id":150,"k":"rect","uid":"u_k7f2","pg":0,"seq":2060,"x":40.0,"y":60.0,"w":300.0,"h":180.0,"rev":0,"c":"#1B6EF3","w":2.0,"f":0.15},
            {"id":141,"k":"arrow","uid":"u_k7f2","pg":0,"seq":2072,"x1":100.0,"y1":200.0,"x2":236.0,"y2":142.0,"c":"#111111","w":3.0,"attach":{"a":null,"b":118}}]}
```
`seq` is the current broadcast `seq` at the moment the body was built (taken under the same lock), so
the tablet can drop `objMoved` frames it already contains. In sorted order: notes by `seq`, objects by
`seq`. Read-only, no rate limit beyond the global one, never consumes a `seq`.

8.3 **`POST /api/obj` dispatch (A).** Add `objreq = path.equals("/api/obj")` to the POST prefix block,
`bodyCap = objreq ? MAX_OBJ_BODY : …`, `ct = application/json`, own rate key is **not** needed (the
existing 30 req/s per uid bucket is plenty: one drag = one request). Replies: `{"ok":true,"id":N}` for
`add`, `{"ok":true,"n":N}` for `move`, `{"ok":true}` for `set`/`z`, `{"ok":false,"err":"bad_obj"}`
(400) for malformed, `507 {"ok":false,"err":"too_many_objects"}` at the cap, `413` over
`MAX_OBJ_BODY`. `GET /api/objects` must be matched **before** the prefix block (§0.5.1).

8.4 **`WebSink` additions (A), `default` so older builds compile; C implements both verbatim:**
```java
/** A move was applied: shift local copies of these ids by (dx,dy). seq is the frame seq. */
default void objMoved(long seq, long[] ids, float dx, float dy) { }
/** Notes/shapes/arrows changed structurally (add/set/del/move): refetch GET /api/objects. */
default void objectsChanged() { }
```
`objMoved` is called once per `move` frame, outside the lock, for **all** ids in the frame (the tablet
ignores ids it does not hold as strokes/notes). `objectsChanged` uses the existing `notesSinkLock`
throttle (300 ms, own monitor, never under the history lock); make `notesToSink()` also fire
`objectsChanged()` so the v12 note paths notify the new mirror — one throttle, two sinks. Order on a
mixed move: `objMoved` first (cheap, exact), then `objectsChanged` (authoritative refetch).

8.5 **Limits**

| item | limit |
|---|---|
| shapes + arrows per board | 300 (`507 too_many_objects`) |
| `/api/obj` body | 4096 B (`413`) |
| ids per `move` | 1…200; per `del` the existing cap |
| `dx`,`dy` | ±4000, then uniformly clamped so the moved union stays in `[-500,8000]²` |
| note geometry | unchanged: `w 80…1200`, `h 40…2000` |
| shape geometry | `w,h 20…4000`, line `w,h ≥ 0` and length ≥ 20, `rev` 0/1 |
| arrow | length ≥ 20, width 1…12 (default 3), endpoints in the board box |
| style | `c` = 5 palette hexes; border 1…12 (default 2); `f` 0…0.4 (default 0.15) |
| ids / seq | one shared counter (`strokeId`), one `seq` per mutation, none when nothing changed |
| selection | 200 ids viewer, 64 tablet |
| rate | existing 30 req/s per uid (shared with ink); no new bucket |
| drag traffic | exactly one request per gesture, ≤ 200 B per frame, zero `pt` frames |
| persistence | `objects` counted in the 32 MB load cap; > 300 on load → newest kept, `LOAD_TRIM` logged |

8.6 **Explicitly NOT built**
- No rotation, flip, grouping, copy/paste/duplicate, align/distribute, grid or object snapping of moves.
- No lasso (free-form) selection — rectangle marquee only, both clients.
- No curved / elbow / orthogonal connectors, no arrowhead styles, no arrow labels, no arrows attached to
  strokes or to other arrows, no attach to ink.
- No text inside shapes, no custom colours, no dash patterns, no shadows, no per-shape font.
- No z-order UI; only the optional `z` op; no cross-layer ordering (notes never go above ink).
- No tablet-side creation of shapes/arrows/lines, no tablet text editing, no tablet undo.
- No undo of a delete; no cross-tab or cross-user undo; no "who is dragging" presence, no per-object
  lock, no OT/CRDT — last-writer-wins everywhere.
- No items/attachments integration (separate design), no multi-page (`pg` stays 0), no export.

---

## 9. Build order — three steps, three agents, no shared files

Common gate for **every** step: `python tools/ev_test.py 127.0.0.1:18080` and
`python tools/persist_test.py` stay green; `VER == UI_VERSION`; no `GC` full-screen update on the
tablet during any select/move; a move produces zero `pt` frames.

### Step 1 — object model + select + move + resize (v14-20261220-selectmove)

- **A (server, the whole contract lands here so B and C never wait)**: `Obj` class + `objects`/`objById`;
  `objJson(...)`; `acceptObj` with `move` (any kind), `set` (note→delegates to `/api/note`, shapes,
  arrows), `add` (rect/ellipse/line/arrow), `z`; `arrowEndsLocked` / `edgePoint`; `objectsJson()`;
  `GET /api/objects`; `/api/obj` POST dispatch + `MAX_OBJ_BODY`; `acceptDel` scans objects;
  `buildSnapshotLocked` emits notes → objects → strokes with `sn:1`; `objMoved`/`objectsChanged` +
  `objectsToSink()`; `board.json` `objects[]` write + parse + `maxId`; `UI_VERSION` v14.
- **B (viewer)**: `#toolSel`, `sel`, `objOf`/`bboxOf`/`pick`, marquee, move drag with `_dx/_dy` preview
  and one commit, note resize handles (4 corners), `obj` frame handler (`add`/`set`/`move`/`upd`),
  `note set` geometry merge, `del` extended to objects, `Escape`/`Delete`, undo entries + inverse move,
  overlay on `#board`, marquee on `#fx`, `reset()` clears `objects`, `VER` v14.
- **C (tablet)**: `SEL` + `DEL` buttons; objects mirror from `/api/objects` + `objsSeq`; `repaintRect`;
  selection overlay + handles; `selDown/selMove/selUp` (marquee, move, note resize, delete); `objMoved`
  → `RC_OBJ_MOVE`, `objectsChanged` → `RC_OBJ_REFRESH`; implement both sink methods verbatim.

Acceptance:
1. `curl -s -X POST localhost:8080/api/obj -d '{"op":"move","uid":"u_t","ids":[<strokeId>],"dx":10,"dy":0}'`
   → `{"ok":true,"n":1}`; `/api/objects` `.seq` is +1; `curl -sN /stream` shows exactly one `obj move`
   line and no `pt` lines.
2. Same with `"ids":[999999]` → `{"ok":true,"n":0}`, `.seq` unchanged. `"dx":9000` → the frame carries
   the clamped `dx` and every moved object ends inside `[-500,8000]²` in `/api/objects` + `/api/notes`.
3. Viewer, Select tool, drag a note 100×50 css px at `cam.s = 1`: the network log shows **one**
   `POST /api/obj`; a second tab shows the note moved within 300 ms; the tablet shows it moved within 1 s.
4. Marquee three objects → three outlines → drag one → a single `obj move` with three ids. `Esc`
   mid-drag → no request, nothing moved. `Delete` → one `del` frame with all three ids.
5. Resize a note from its bottom-right handle → `POST /api/obj {"op":"set"}` → a `note set` frame with
   the new `w/h`; the other tab resizes; the tablet's mirror shows the new size.
6. Move a 500-point stroke → tablet log `OBJ_MOVE ids=…`; after the 2 s debounce `board.json`
   `strokes[..].pts` are shifted; restart → still shifted.
7. Tablet: `SEL ON` → pen marquee selects a note (only its rect flashes, `SEL_REPAINT rect=…`) → pen drag
   moves it with ≤ 6 GU refreshes per second, flashes confined to the union rect → pen-up sends one
   `POST /api/obj`; the browser shows the note at the new place. `logcat -d | grep -c 'GC'` unchanged.
8. Viewer `Ctrl+Z` after a move sends the inverse `obj move`; both sides return.
9. `grep -c 'data: {"t":"obj"'` over a 10 s recording while moving 20 times = 20 (no retries, no spam).

### Step 2 — arrows (v15-20261220-arrows)

- **A**: bug-fixes in `arrowEndsLocked` only; `tools/obj_test.py` arrows case; `UI_VERSION` v15.
- **B**: `#toolArrow`; drag-create with snap preview + `attach`; arrow rendering (line + head);
  endpoint handles; `arrowEnds` local recompute for preview and after any geometry change; `upd` wins.
- **C**: draw arrows in `repaintWorld`/`repaintRect`; tap arrow → endpoint handles; pen-drag an endpoint
  → one `obj set`; recompute during move preview; `upd` applied on `RC_OBJ_MOVE`.

Acceptance:
1. `curl` `add k:arrow` → `{"ok":true,"id":N}`; `/api/objects` lists it with `k:"arrow"` and `attach`.
2. Browser Arrow tool: drag note A → note B; both bboxes outline during the drag; release → one
   `obj add`, `attach:{a:A,b:B}`, endpoints on the bbox borders (`MARGIN` outside).
3. Drag note A: the single `obj move` frame carries `upd` for the arrow; the arrow follows in the
   second tab within 300 ms and on the tablet within 1 s. Moving an unattached object yields no `upd`.
4. Drag an arrow end > `SNAP` away → `obj set` with that `attach` end `null`; drag it back → re-attaches.
5. Tablet: tap an arrow → two handles; pen-drag an end → one `obj set`; a note moved from the browser
   drags the arrow along.
6. `POST /api/del` the attached note → exactly one `del` frame, the arrow keeps its endpoints, no error
   in logcat; moving the arrow's other end afterwards detaches cleanly.
7. The 301st object → `507 too_many_objects`. Restart → arrows restored with endpoints and `attach`.
8. `VER == UI_VERSION == "v15-20261220-arrows"`; ev_test + persist_test green.

### Step 3 — shapes (v16-20261220-shapes)

- **A**: cap/copy fixes only; `UI_VERSION` v16.
- **B**: `#toolRect`/`#toolEllipse`/`#toolLine`; drag-create; rendering (fill `FILL` + border);
  4-corner / 2-endpoint handles; min size; undo entries for `add`/`set`.
- **C**: render rect/ellipse/line; selection, move, corner resize, `DEL`; refetch keeps them.

Acceptance:
1. `curl` `add k:rect` → id; `/api/objects` has `k:"rect"`, `f:0.15`, `w:2.0`.
2. Browser: drag a 200×120 rect → 15 % tint + 2u border in both tabs; a 3 px drag creates nothing and
   sends no request. Ellipse and line behave the same; a line dragged up-right stores `rev:1` and draws
   bottom-left → top-right.
3. Resize a rect from a corner → one `obj set` full geometry; dragging past the opposite corner clamps
   at 20×20. Line endpoint drag → normalised bbox + `rev` stay consistent.
4. Tablet: marquee a rect → `DEL` → gone everywhere; pen-drag the rect → moved; corner handle → resized
   at ≤ 6 GU/s, only the union rect flashing.
5. Viewer multi-selection of rect + note + stroke → one `del` frame with all ids; one `Ctrl+Z` per op
   walks the stack back in order.
6. Restart → shapes restored; `board.json` `objects[]` matches `/api/objects`; `seq`/`id` high-water
   still monotonic.
7. `VER == UI_VERSION == "v16-20261220-shapes"`; ev_test + persist_test green; no `GC` in logcat.

---

## 10. Contract change log (append only; owner + date + what changed)

| # | by | change |
|---|---|---|
| 1 | A · 2026-12-20 (v14) | Shapes carry their border width on the wire as `"bw"`, not the duplicate `"w"` printed in §3.3 / §5.1 / §8.1: `x,y,w,h` keep `"w"` = bbox width, `"bw"` = border width (default 2, clamp 1…12); arrows keep `"w"` = line width (default 3). A JSON object cannot hold two `"w"` keys, so every shape frame, `GET /api/objects` entry, `board.json` object and the viewer/tablet parsers use `bw`. |
| 2 | A · 2026-12-20 (v15) | `POST /api/obj {"op":"set"}` on an arrow validates its `attach` ends on **every** set (also when the `attach` key is omitted): an id that is no longer a live note/shape is cleared to `null` and the full `obj set` frame reports the cleaned `attach`. This makes the "later set on an arrow detaches" rule of §4.5 hold even for a stale client that re-sends a dead id. |
| 3 | A · 2026-12-20 (v15) | A `move` frame's `upd` also carries the final endpoints of every **moved** arrow that has at least one live attach, even when the re-snapped result equals the shifted endpoints, so a multi-selection of an arrow + its attached note gets the authoritative endpoints in the same single frame (§3.1.6). |
| 4 | A · 2026-12-20 (v17) | Shapes: `f` is capped at **0.4** on the server too (`MAX_FILL=0.4f`) — both renderers already clamp at 0.4; server `obj add/set/snapshot/GET /api/objects/board.json` now emit the same field set for shapes (`rev` forced to 0 for rect/ellipse, `f` never emitted for a line). |
| 5 | B · 2026-12-20 (v17) | Viewer `#toolRect/#toolEllipse/#toolLine`: drag-create on `#fx` (0.15 fill preview in drawColor), discard <12 css px or side/length <20 world, one `POST /api/obj add` (k,x,y,w,h,rev for line,c,bw:2.0,f:0.15), undo entry `{t:add,id}`; `#tools` row scrolls (overflow-x) on narrow screens. |
| 6 | C · 2026-12-20 (v17) | Tablet toolbar adds `RECT`/`OWAL`/`LINIA` toggles (topMargins 1246/1378/1510, exclusive with GUM/STRZALKA): pen drag previews in the selection overlay, lift posts `obj add` (c = current palette colour, bw 2.0, f 0.15, min 20 world, cap 4000). |
