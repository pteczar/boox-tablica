# Design: named cursors, sticky notes, highlighter (v10 UX layer)

Status: build-ready spec. Scope: three additive features on top of the existing HTTP+SSE board
(`/api/ev`, `/api/del`, `/stream`, `viewer.html`, `InkSurface`). No new dependencies, no WebSocket,
no CRDT. Every rule below names the exact file/class it touches.

## 0. Shared groundwork (do first, once)

0.1 **Assumed baseline.** `uid` on every `/api/ev` frame; global `seq` + `ep` on every stored SSE
frame; per-client bounded SSE queues; HTTP/1.1 keep-alive; Last-Event-ID ring. Where the current
`BoardServer` lacks one of these (it is still one-request-per-connection, one shared 4096 queue, no
`seq`/`ep`/`uid`), the rule in §1–§4 names the field it adds; nothing here replaces the multiuser
plan in `moa-multiuser.md`.

0.2 **Frame classes.** *Stored* frames (`s`,`p`,`e`,`note`,`del`,`clr`) get `seq`, go into the ring
and the snapshot. *Ephemeral* frames (`cur`,`view`) get no `seq`, are never stored, never replayed,
and are the first thing dropped when a client queue is >50 % full (`enqueueEphemeral`). New frames:
`cur` (ephemeral, §1), `note` (stored, §2). New endpoint: `POST /api/cur`. Extended:
`POST /api/ev` (`t:"note"` ops), `POST /api/del` (optional `uid`).

0.3 **Viewer overlay.** Add a second canvas `<canvas id="fx">` stacked over `#board`:
`#board{position:fixed;inset:0}`, `#fx{position:fixed;inset:0;pointer-events:none;z-index:1}`,
`#tools,#hud{z-index:2}`. `resize()` sizes both to `vw*dpr × vh*dpr`. `#fx` is cleared and fully
redrawn every frame from world coords with the same `cam` transform; it holds **only** ephemeral
things: cursors, laser trail, in-progress highlighter strokes. `#board` holds committed ink + notes.
One scheduler: `fxDirty()` → `requestAnimationFrame(drawFx)`; the loop stops when `cursors` is empty
and no live `hl` stroke exists.

0.4 **Identity.** `ME = localStorage.boardUid` (8 random hex, created once); `NAME =
localStorage.boardName` (prompted on first cursor send, max 24 chars, default `Guest-<3>`);
`MY_COLOR = PALETTE[hash(ME) % 5]` (same 5 Kaleido colours as the toolbar). `uid` is asserted by the
client and is not auth — the author checks in §2 are a courtesy lock, not security.

0.5 **Version bump.** `BoardServer.UI_VERSION` and viewer `VER` → `v10-20261220-cursors-notes`
(stale tabs reload, per existing rule). Both ends **ignore unknown `t` / `op` silently** so a
mid-rollout tab never throws.

0.6 **POST discipline.** Cursor frames use their own `fetch('/api/cur')` and never occupy the
viewer's single-in-flight stroke POST slot (`pump`). They are coalesced client-side (at most one
unsent cursor, newest wins). If keep-alive is not in the build yet, halve the cursor rate in §1.3
(8 Hz, movement only, no heartbeats) — otherwise 10 viewers × 14 Hz = 140 TCP handshakes/s.

0.7 **Small helpers assumed by the sketches** (define once, viewer): `roundRect(ctx,x,y,w,h,r)`
(`ctx.beginPath()` + `roundRect` path, **no fill/stroke** — callers do that), `tint(hex, a)` = the
0.35/0.16 pre-blend table in §3.4, `r1(v) = Math.round(v*10)/10`, `strokePath(ctx, st)` (§3.3),
`clip(s, n)` / `esc(s)` / `paletteHex(c)` / `tool(c)` server-side, `hlTint(int color, float a)` on
Android (same table).

## 1. Named remote cursors + "is drawing" presence

### 1.1 Wire: client → server

`POST /api/cur` (one JSON per request; replaces nothing, touches no state):

```json
{"t":"cur","uid":"u_k7f2","n":"Alex","c":"#D92B2B","x":120.5,"y":340.0,"tool":"draw","dn":1}
```

- `x`,`y`: world coords, rounded to 1 decimal. `dn`: 1 while the pointer/stylus is pressed.
- `tool` ∈ `pan|draw|hl|note|erase|laser|none` (whitelist; unknown → `none`).
- Leave: `{"t":"cur","uid":"u_k7f2","bye":1}` → broadcast a `gone` frame.

### 1.2 Wire: server → SSE (broadcast to all, no `seq`, no `ep`, no `id`)

```
data: {"t":"cur","uid":"u_k7f2","n":"Alex","c":"#D92B2B","x":120.5,"y":340.0,"tool":"draw","dn":1}
data: {"t":"cur","uid":"u_k7f2","gone":1}
```

Never in `snapshot()`, never in the Last-Event-ID ring, never in `/api/ev`.

### 1.3 Send rules (client, `viewer.html`)

1. `pointermove`: send if `tool !== 'pan'`, the pointer moved ≥ 4 CSS px since the last send, and
   ≥ 70 ms elapsed (≈14 Hz). Laser uses 40 ms (§4). `pan` and `none` send nothing.
2. Immediate (`force`) send on `pointerdown`, `pointerup`/`pointercancel`, and tool change.
3. Heartbeat: while `dn === 1` and `tool ∈ {draw, hl, note}`, resend the last x/y every 2000 ms
   (keeps the "is drawing" state alive without movement).
4. `pagehide` / `visibilitychange` → `bye:1`. Leaving the tab without `bye` is caught by expiry.

### 1.4 Server rules (`BoardServer`)

- New `private boolean acceptCur(String body)`; dispatch it **before** `acceptEv` and **not**
  `synchronized`: it never takes the `history` lock, never calls `nextSeq()`, never touches
  `cidToId` or `liveWeb`. State: `ConcurrentHashMap<String,Cur> cursors` (uid → `n, c, tool, x, y,
  dn, t`) and `ConcurrentHashMap<String,Long> curGate` (uid → last accept ms).
- Gate: if `now - curGate.get(uid) < 60` → return `ok`, send nothing (silent clamp; no 429).
- Validate: `uid ≤ 16`, `n ≤ 24` (strip C0 controls, trim), `c` must be one of the 5 palette hexes
  else `#111111`, `x,y` finite and clamped to `[-500, 8000]`, `tool` whitelisted.
- `bye:1` or `tool:"none"` → remove from `cursors`, broadcast `gone`.
- Sweeper: on the writer's 2 s tick remove entries with `now - t > 4000` and broadcast `gone`
  (covers crashed tabs and lost `bye`).
- Broadcast through `enqueueEphemeral()` (dropped first when the shared queue is >50 %; a dropped
  cursor is invisible, a dropped `e` is divergence).
- Tablet hook: `WebSink.cursor(String uid, String name, int color, String tool, boolean down)` and
  `WebSink.cursorGone(String uid)`. **No coordinates are passed to the tablet** — that structurally
  guarantees no moving dot ever reaches the e-ink buffer.
- Log `CUR_DROP` counter every 200 frames for verification.

### 1.5 Viewer

Receiver (in `onEvent`, before the unknown-`t` fallthrough):

```js
if (m.t === 'cur') {                              // ephemeral: never touches strokes/seq/seen
  if (m.uid === ME) return;                       // no self cursor
  if (m.gone) cursors.delete(m.uid);
  else { const p = cursors.get(m.uid);
    cursors.set(m.uid, { n: m.n, c: m.c, x: m.x, y: m.y, tool: m.tool, dn: !!m.dn,
                         t: performance.now(), trail: p ? p.trail : [] });
    if (m.tool === 'laser') pushTrail(m.uid, m.x, m.y); }
  fxDirty(); return;
}
```

Draw (the whole `#fx` painter, ~24 lines; `k = 1/cam.s` keeps glyphs a constant screen size):

```js
function drawFx() {
  fxQueued = false;
  fctx.setTransform(1, 0, 0, 1, 0, 0); fctx.clearRect(0, 0, fx.width, fx.height);
  fctx.setTransform(dpr * cam.s, 0, 0, dpr * cam.s, dpr * cam.tx, dpr * cam.ty);
  const now = performance.now(), k = 1 / cam.s;
  for (const [uid, c] of cursors) {
    if (now - c.t > 3500) { cursors.delete(uid); continue; }         // client-side expiry
    fctx.globalAlpha = c.dn ? 1 : 0.5; fctx.fillStyle = c.c;
    fctx.beginPath(); fctx.arc(c.x, c.y, 5 * k, 0, 7); fctx.fill();
    if (c.tool === 'laser') drawTrail(fctx, c, now, k);              // §4
    if (c.dn) { fctx.strokeStyle = c.c; fctx.lineWidth = 2 * k;
      fctx.beginPath(); fctx.arc(c.x, c.y, 9 * k, 0, 7); fctx.stroke(); }
    if (c.dn && c.tool !== 'laser') {
      const label = c.n + (c.tool === 'note' ? ' is typing' : '');
      fctx.font = (13 * k) + 'px system-ui'; fctx.textBaseline = 'middle'; fctx.textAlign = 'left';
      const tw = fctx.measureText(label).width + 12 * k, lx = c.x + 10 * k, ly = c.y - 24 * k;
      fctx.globalAlpha = 1; fctx.fillStyle = c.c; roundRect(lx, ly, tw, 18 * k, 5 * k); fctx.fill();
      fctx.fillStyle = '#fff'; fctx.fillText(label, lx + 6 * k, ly + 9 * k);
    }
  }
  fctx.globalAlpha = 1;
  for (const st of strokes) if (st.live && st.tool === 'hl') { fctx.globalAlpha = st.a; strokePath(fctx, st); fctx.globalAlpha = 1; }
  if (cursors.size || strokes.some(s => s.live && s.tool === 'hl')) fxDirty();   // keep ticking while live
}
```

Sender (5 lines + call sites — `sendCur(tool, x, y, dn, force)`):

```js
const min = tool === 'laser' ? 40 : 70;
if (!force && (performance.now() - lastCur < min || Math.hypot(x - lastCurX, y - lastCurY) < 4)) return;
lastCur = performance.now(); lastCurX = x; lastCurY = y;
fetch('/api/cur', { method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ t: 'cur', uid: ME, n: NAME, c: MY_COLOR, x: r1(x), y: r1(y), tool, dn: dn ? 1 : 0 }) }).catch(() => {});
```

Call `sendCur` from `pointermove` (`tool !== 'pan'`), `pointerdown`/`pointerup` (`force`), `setTool`
(`force`, plus a final `dn:0` frame when switching to `pan`), and the 2 s heartbeat interval.
Cursor labels are drawn on `#fx` only — `render()` and `drawStroke()` are untouched.

### 1.6 Tablet: one non-moving chip (no dots on e-ink)

`MainActivity.onCreate`: add a `TextView chip` to the same `FrameLayout` as `surface`, gravity
`TOP|CENTER_HORIZONTAL`, `topMargin 24`, 15 sp, padding 18/10, rounded background, `GONE` by
default. Presence lives in a plain map; no bitmap write, no `EpdController` call, no `camScale`.

```java
// InkSurface (or MainActivity) — called on the POST thread, O(1), no bitmap access
final ConcurrentHashMap<String, Object[]> curSeen = new ConcurrentHashMap<>();   // uid -> {name, lastMs, down, tool}
void noteCursor(String uid, String name, String tool, boolean down) {
    curSeen.put(uid, new Object[]{name, System.currentTimeMillis(), down, tool});
}
void tickChip() {                                   // ui.postDelayed(this::tickChip, 400)
    String s = "";
    if (!penDownNow) {                              // never repaint e-ink mid-stroke
        long now = System.currentTimeMillis(); int n = 0; String one = null;
        for (Object[] v : curSeen.values()) {
            String tool = (String) v[3];
            if ((long) v[1] < now - 2500 || !(boolean) v[2]) continue;
            if (!"draw".equals(tool) && !"hl".equals(tool) && !"note".equals(tool)) continue;   // no chip for pan/erase/laser/none
            n++; one = (String) v[0]; }
        if (n == 1) s = one + " is drawing…"; else if (n > 1) s = one + " +" + (n - 1) + " drawing…";
    }
    if (!s.equals(chip.getText().toString())) {      // setText only on change: 1 refresh per state change
        chip.setText(s); chip.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
    }
    ui.postDelayed(this::tickChip, 400);
}
```

Only one state label is ever shown regardless of how many people are drawing. Chip never appears
for `laser`. Expiry is the 2.5 s window on `curSeen` (mirror of the viewer's 3.5 s TTL).

Wiring, in `startBoard()`'s existing `WebSink` anonymous class:

```java
@Override public void cursor(String uid, String name, int color, String tool, boolean down) {
    if (surface != null) surface.noteCursor(uid, name, tool, down);   // colour logged only, chip is plain text
}
@Override public void cursorGone(String uid) { if (surface != null) surface.noteCursor(uid, "", "none", false); }
```

### 1.7 Caps / limits

| Item | Limit |
|---|---|
| name / uid | 24 / 16 chars, C0 stripped |
| colour | strict whitelist of the 5 palette hexes |
| coords | finite, clamp `[-500, 8000]` |
| client rate | ≥70 ms spacing (≈14 Hz), ≥4 px movement, 2 s heartbeat while down |
| server gate | 60 ms per uid, silent drop |
| expiry | viewer TTL 3.5 s; server sweep 2 s / gone at 4 s |
| distinct uids | 24, evict oldest |
| backpressure | `enqueueEphemeral`, dropped when queue >50 % |

### 1.8 Explicitly NOT built

- No moving cursor, dot, trail or name on the tablet bitmap or in the hardware pen layer.
- No avatars, presence list, "who's online", join/leave banners, chat, reactions, click ripples.
- No cursor interpolation/tweening, no history, no `seq`, no snapshot/replay of cursors (a reconnecting
  viewer sees an empty room until the next movement — intended).
- No cursor for `pan`, no cursor while a note editor is focused beyond the 3.5 s TTL.
- No user-configurable names UI beyond the one-time `prompt()`, no colour picker, no mute/hide UI.

## 2. Sticky notes / text objects

### 2.1 Object schema (stored, broadcast, snapshotted)

```json
{"t":"note","id":118,"uid":"u_k7f2","pg":0,"x":120.0,"y":80.0,"w":240.0,"h":120.0,
 "c":"#E68A00","text":"Ship the spike Friday","seq":1050}
```

`id` is allocated from the **same** counter as strokes (`strokeId` → rename `objId`) so `/api/del`
ids are unambiguous across object types. `c` is a palette hex used as: 16 % tint fill, 2 px border,
text always `#111111`. `x,y` = top-left in world coords; `w,h` in world units. Client never sends
`id` or `seq` on create.

### 2.2 Ops: client → server

```json
{"t":"note","op":"add","cid":"n_k7f2:1","uid":"u_k7f2","pg":0,"x":120.0,"y":80.0,"w":240.0,"h":120.0,"c":"#E68A00","text":"Ship the spike Friday"}
{"t":"note","op":"set","cid":"n_k7f2:1","uid":"u_k7f2","id":118,"text":"Ship the spike Monday"}
{"ids":[118],"uid":"u_k7f2"}                      // POST /api/del (unchanged endpoint, optional uid added)
```

`cid` is optional on `set` (only needed if the editor committed before the `add` echo arrived).
Id adoption uses the existing `localByCid` pattern: response stays plain `ok`, the viewer takes `id`
from the `note add` SSE frame carrying `cid`. No response-format change.

### 2.3 Ops: server → SSE (stored frames: `seq`, `ep`, ring, snapshot)

```
data: {"t":"note","seq":1050,"ep":1,"op":"add","id":118,"uid":"u_k7f2","pg":0,"x":120.0,"y":80.0,"w":240.0,"h":120.0,"c":"#E68A00","text":"Ship the spike Friday"}
data: {"t":"note","seq":1051,"ep":1,"op":"set","id":118,"uid":"u_k7f2","text":"Ship the spike Monday"}
data: {"t":"del","seq":1052,"ep":1,"ids":[118],"uid":"u_k7f2"}
```

Snapshot: notes are emitted as `op:"add"` frames with `"sn":1` and their original `seq`, before the
strokes. There is no second snapshot type and no `notes` array in `/api/ev` responses.

### 2.4 Server rules (`BoardServer`)

1. Storage: `ArrayList<Note> notes` (`id, uid, pg, x, y, w, h, color, text, seq`) plus
   `HashMap<Long,Note> noteById`; guarded by the same short lock as `history` (validate → assign
   id/seq → mutate → append ring → enqueue → release; never socket I/O inside).
2. `add`: require non-empty `uid` and non-empty `text` after trim; reject (plain `no`) at 200 notes;
   `cid` idempotent through the existing `cidToId` LRU (a retried `add` returns `ok`, no duplicate);
   assign `id = ++objId`, `seq = ++seq`; clamp `w ∈ [80,1200]`, `h ∈ [40,2000]`, `x,y ∈ [-500,8000]`;
   `c` whitelisted; sanitize text (§2.7); broadcast; `webSink.noteAdd(...)`.
3. `set`: look up `id`; missing or deleted → ignore silently; `uid != note.uid` → ignore and log
   `NOTE_SET_DENIED`; sanitize; **if text is byte-identical, emit nothing and burn no `seq`**
   (retry-safe); otherwise mutate, `seq++`, broadcast `op:"set"` (text only — `w/h/x/y/c` are
   immutable in this layer). Last-writer-wins, no OT.
4. `del` (`/api/del`): scan **both** strokes and notes in one pass, one combined `del` frame with
   the `uid`. With `uid` present, only objects of that author; without `uid` treat as host (tablet
   `clear` / native UI) and allow any. Unknown ids ignored, as today.
5. `clr`: wipes strokes only. **Notes survive `clr`** and are not epoch-gated (`ep` gates stroke
   deltas only) — deleting a note is always `/api/del`. (Flagged: confirm with the host UI wording,
   "Clear ink", not "Clear board".)
6. Notes count against the board memory budget by count (200), not by points. No trimming of notes
   (never silently drop authored text); at cap the `add` is refused.
7. WebSink additions: `noteAdd(long id, String uid, float x, float y, float w, float h, int color,
   String text)`, `noteSet(long id, String text)`, `noteDel(long[] ids)`.

### 2.5 Viewer

`const notes = []` kept in `seq` order; `render()` = page fill → `for (n of notes) drawNote(n)` →
`for (st of strokes) drawStroke(st)` (skipping live `hl`, §3). Any note frame triggers a full
`render()` — at ≤200 notes it is cheaper than tracking bboxes and it keeps z-order correct.

```js
const NOTE_FONT = '16px system-ui', NOTE_PAD = 10, NOTE_LINE = 20;
function noteLines(n) {                                   // cached greedy wrap, world units
  const key = n.text + '|' + n.w + '|' + n.h;
  if (n._key === key) return n._lines;
  ctx.font = NOTE_FONT; ctx.textBaseline = 'top';
  const maxW = n.w - 2 * NOTE_PAD, out = [];
  for (const para of n.text.split('\n')) { let line = '';
    for (const word of para.split(' ')) { const t = line ? line + ' ' + word : word;
      if (ctx.measureText(t).width <= maxW) { line = t; continue; }
      if (line) out.push(line); line = word; }
    out.push(line); }
  const maxLines = Math.max(1, Math.floor((n.h - 2 * NOTE_PAD) / NOTE_LINE));
  if (out.length > maxLines) { out.length = maxLines; out[maxLines - 1] = out[maxLines - 1].slice(0, -1) + '…'; }
  n._key = key; n._lines = out; return out;
}
function drawNote(n) {
  roundRect(ctx, n.x, n.y, n.w, n.h, 6); ctx.fillStyle = tint(n.c, 0.16); ctx.fill();
  ctx.strokeStyle = n.c; ctx.lineWidth = 2; ctx.stroke();
  ctx.save(); ctx.beginPath(); ctx.rect(n.x, n.y, n.w, n.h); ctx.clip();      // overflow clipped
  ctx.fillStyle = '#111111'; ctx.font = NOTE_FONT; ctx.textBaseline = 'top';
  noteLines(n).forEach((ln, i) => ctx.fillText(ln, n.x + NOTE_PAD, n.y + NOTE_PAD + i * NOTE_LINE));
  ctx.restore();
}
function noteAt(wx, wy) { for (let i = notes.length - 1; i >= 0; i--) { const n = notes[i];
  if (wx >= n.x && wx <= n.x + n.w && wy >= n.y && wy <= n.y + n.h) return n; } return null; }
cv.addEventListener('dblclick', ev => { const [wx, wy] = toWorld(ev); const hit = noteAt(wx, wy);
  if (hit) openNoteEditor(hit, false);
  else if (tool === 'note') openNoteEditor({ id: null, cid: 'n' + ME + ':' + (++noteSeq), uid: ME,
    pg: 0, x: wx, y: wy, w: 240, h: 120, c: drawColor, text: '', seq: 1e9 }, true); });
```

Editor (`<textarea id="noteEdit">`, one at a time, `position:fixed`, `z-index:3`):

- Position/size from the camera: `left = n.x*cam.s + cam.tx`, `top = n.y*cam.s + cam.ty`,
  `width = n.w*cam.s`, `height = n.h*cam.s`, `font = (16*cam.s)+'px system-ui'`,
  `padding = (10*cam.s)+'px'`, `background = tint(n.c, 0.16)`, `border: 2px solid n.c`.
- Commit on `blur`, `Escape`, `Ctrl/Cmd+Enter`; `Escape` on a *new* note cancels. On commit: new →
  `op:"add"` (skip if text empty); existing → `op:"set"` if text changed; existing with empty text →
  `/api/del`. Close (commit) the editor on wheel, pan start, or tool change.
- Provisional notes (id `null`) render locally and are drawn with `seq: 1e9`; the `note add` echo
  with matching `cid` fills in `id` and the real `seq`, then `render()`.
- Hit-testing reverse order = topmost note wins. `dblclick` is only reached after `pointerup`, so the
  existing pan/draw handlers need no change; `tool === 'note'` additionally shows a crosshair.

### 2.6 Tablet (`InkSurface`)

`WNote { long id; String uid, text; float x, y, w, h; int color; }` in `ArrayList<WNote> notes`
(guarded by `synchronized (notes)`; only the drain thread mutates, `repaintWorld` reads).

All note mutations reach the surface **through the remote queue**, never directly from the server
thread: `WebSink.noteAdd/noteSet/noteDel` → `qNoteAdd/qNoteSet/qNoteDel` → `RC_NOTE_*` → `drainRemote`
(2 ms budget, same rules as remote ink).

```java
void noteAdd(long id, String uid, float x, float y, float w, float h, int color, String text) {
    WNote n = new WNote(); n.id = id; n.uid = uid; n.x = x; n.y = y; n.w = w; n.h = h; n.color = color; n.text = text;
    synchronized (notes) { notes.add(n); }
    repaintSoon();                            // repaintWorld() + pushDirty(), deferred while penDownNow
}
void drawNote(Canvas c, WNote n) {
    float s = camScale, l = n.x * s + camX, t = n.y * s + camY, r = (n.x + n.w) * s + camX, b = (n.y + n.h) * s + camY;
    Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG); bg.setColor(tint(n.color, 0.16f));
    c.drawRoundRect(l, t, r, b, 6 * s, 6 * s, bg);
    Paint bd = new Paint(Paint.ANTI_ALIAS_FLAG); bd.setStyle(Paint.Style.STROKE);
    bd.setStrokeWidth(Math.max(1f, 2 * s)); bd.setColor(n.color); c.drawRoundRect(l, t, r, b, 6 * s, 6 * s, bd);
    TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG); tp.setColor(0xFF111111); tp.setTextSize(16f * s);
    int tw = Math.max(1, (int) ((n.w - 20) * s));
    StaticLayout sl = StaticLayout.Builder.obtain(n.text, 0, n.text.length(), tp, tw)
            .setIncludePad(false).setLineSpacing(3f * s, 1f).setMaxLines(Math.max(1, (int) ((n.h - 20) / 20)))
            .setEllipsize(TextUtils.TruncateAt.END).build();
    c.save(); c.clipRect(l + 10 * s, t + 10 * s, r - 10 * s, b - 10 * s);
    c.translate(l + 10 * s, t + 10 * s); sl.draw(c); c.restore();
}
void repaintSoon() { if (penDownNow) { repaintPending = true; return; } repaintWorld(); pushDirty(); }
```

- `repaintWorld()` order: white → `drawDocuments(c)` (reserved hook, no document layer yet) → notes
  in `seq` order → strokes → `renderAll()`. Notes are therefore **below ink, above documents**.
- `drainRemote()`: new kinds `RC_NOTE_ADD=5`, `RC_NOTE_SET=6`, `RC_NOTE_DEL=7`. Because a note
  repaint is a full `repaintWorld()`, do not run it while the pen is down: if `penDownNow` and the
  polled command is a note op, re-queue it at the tail with `remoteQ.add(c)` and `break`; the 200 ms
  "while writing" drain gate retries after pen up. `repaintPending` is checked in the pen-up path.
- After a note repaint, one regional `UpdateMode.GU` over the note's screen rect (same pattern as
  `remoteEnd`), clamped to the buffer; no full-screen GC.
- `remoteClear()` / `clear()` leave `notes` untouched. `remoteDelete(ids)` also scans `notes`.
- No tablet-side note creation, no keyboard, no text cursor, no touch editing: the stylus keeps
  writing ink only. Cache StaticLayout per note keyed by `(text, w, rounded camScale)` so the ~8 Hz
  two-finger camera repaint does not rebuild 200 layouts per frame.
- Text metrics differ by design: viewer leading is 20 world units (`NOTE_LINE`), Android is 16 sp +
  3-unit spacing (≈21.7) — the tablet may break one word earlier. Never assert pixel-identical wraps
  in tests; assert text present + inside the box. Long words: StaticLayout breaks them, canvas clips
  them at the box edge (acceptable).

### 2.7 Caps / limits

| Item | Limit |
|---|---|
| notes per board | 200 (refuse `add` beyond) |
| text | 2000 chars, ≤60 lines; C0 stripped except `\n`; `\r\n`→`\n`; trailing spaces trimmed; truncated not rejected |
| geometry | `w 80..1200`, `h 40..2000`, default 240×120, `x,y ∈ [-500,8000]` |
| colour | 5 palette hexes only |
| id/seq | shared object counter, one `seq` per mutation |
| request size | existing 64 KB body cap; `add` rate ≤5/s per client |
| editor | one open editor per tab, commit on blur (no per-keystroke traffic) |

### 2.8 Explicitly NOT built

- No move, resize, rotate, drag handles, selection box, multi-select, copy/paste, duplicate.
- No tablet-side creation or text editing (no soft keyboard, no handwriting-to-text).
- No rich text: no bold/italic/lists/links/markdown, no per-note font size, no images, no tables.
- No z-order ops (no bring-to-front); order is by type, then `seq`. No note-to-note overlap logic.
- No comments, mentions, reactions, per-note author label, or "who is editing" indicator.
- No live collaborative typing (no CRDT/OT, no keystroke streaming) — commit-on-blur, last-writer-wins.
- No autosave drafts, no undo stack for notes (undo is stroke-scoped; delete is `/api/del`),
  no export/PDF, no note templates, no colour picker beyond the 5 swatches.

## 3. Highlighter

### 3.1 Wire: client → server (same `/api/ev` and lifecycle as a pen stroke)

```json
{"t":"s","cid":"h_k7f2:4","uid":"u_k7f2","pg":0,"c":"#E68A00","w":12.0,"tool":"hl","a":0.35,"pts":[[210.0,300.4],[214.0,300.8]]}
{"t":"p","cid":"h_k7f2:4","uid":"u_k7f2","off":2,"pts":[[218.0,301.2]]}
{"t":"e","cid":"h_k7f2:4","uid":"u_k7f2"}
```

Two additive fields on the start frame only: `tool:"hl"` (renderer intent) and `a:0.35` (opacity,
so it can be tuned without a version bump). `w` stays as-is (client sends `12 / cam.s`, i.e. 12
screen px at the moment of drawing, exactly like pen's `3 / cam.s`). No new endpoint, no new frame
type, `del`/`clr`/`ep`/`seq`/snapshot/idempotency unchanged.

### 3.2 Server rules

- `Stroke` gains `String tool = "pen"; float alpha = 1f;` set from `s` (`clamp a ∈ [0.05,1]`,
  `tool ∈ {pen,hl}` else `pen`; `w` clamped `[1,40]`).
- Broadcast on the `start` frame, and in `snapshot()`, **only when `tool != "pen"`**
  (`,"tool":"hl","a":0.35`) — pen frames stay byte-identical to today.
- Segment/points, `off` suffix logic, orphan sweep, point caps, LRU: unchanged. `pt`/`end` frames
  need no tool field (the renderer knows the stroke from `start`).
- `WebSink.start(long id, float x, float y, int color, float w, String tool, float alpha)` — two
  trailing args through `qStart`/`RC_START`; the legacy `/api/stroke` path passes `"pen", 1f`.
- `hl` counts as one stroke in the board budget (2000 pts / 200 k points) — no separate quota.

### 3.3 Viewer

Committed drawing goes through one helper so alpha is applied to the path as a single shape (a
Canvas2D `stroke()` composites the whole path once — no darkened joints, unlike per-segment strokes):

```js
function strokePath(c, st) {
  const p = st.pts; if (!p || p.length < 2) return;
  const hl = st.tool === 'hl';
  c.beginPath(); c.moveTo(p[0][0], p[0][1]);
  for (let i = 1; i < p.length; i++) c.lineTo(p[i][0], p[i][1]);
  c.lineCap = hl ? 'butt' : 'round'; c.lineJoin = 'round';
  c.strokeStyle = st.c || '#000';
  c.lineWidth = Math.max(st.w || 3, hl ? 6 : 0.9 / cam.s);
  c.globalAlpha = st.a == null ? 1 : st.a;
  c.globalCompositeOperation = hl ? 'multiply' : 'source-over';   // ink under a highlight stays black
  c.stroke();
  c.globalAlpha = 1; c.globalCompositeOperation = 'source-over';
}
function drawStroke(st) { if (st.live && st.tool === 'hl') return; strokePath(ctx, st); }   // live hl lives on #fx
```

- Live hl (own or remote) never strokes segments into `#board`: on `pointerdown`/`s`/`p` set
  `st.live = true`, push points, `fxDirty()`; `drawFx` re-strokes the **full** path each frame at
  `globalAlpha = st.a` (layer is cleared every frame → no accumulation). On `end`, `st.live = false`
  and `render()`. Same rule for the local preview: hl branch of `pointermove` only pushes points +
  `fxDirty()`; the pen branch keeps today's incremental segment.
- `tool` toolbar: add `#toolHl` (5 colour swatches shared). `hl` local stroke: `w: 12 / cam.s`,
  `tool:'hl'`, `a:0.35`. Cursor style `crosshair`.
- `render()` order is unchanged (seq order); a highlight drawn after ink multiplies over it, ink
  drawn after a highlight covers it. Notes are drawn before all strokes (§2.6), so a highlight laid
  across a note tints the note (intended).
- Decimation: same 0.7 px test; optionally 3 px for hl to cut frame volume on long sweeps.

### 3.4 Tablet: opaque pre-blended tint (colour e-ink)

Kaleido 3 has a small gamut and no true alpha; 35 % black/orange over white turns into banded
mush, and alpha segments darken at every joint. So the tablet never composites alpha: it multiplies
an **opaque** pre-blend of the palette colour over white (same sRGB result as the viewer on white
paper) with `PorterDuff.Mode.MULTIPLY`, `Cap.BUTT` (butt caps share an edge instead of overlapping
a disc, so consecutive segments do not accumulate), `Join.ROUND`.

`hlTint(color, a)` = per-channel `255*(1-a) + c*a`, precomputed for the 5 palette colours:

| palette | 0.35 (highlighter) | 0.16 (note fill) |
|---|---|---|
| `#111111` | `#ACACAC` | `#D9D9D9` |
| `#D92B2B` | `#F2B5B5` | `#F9DDDD` |
| `#1B6EF3` | `#AFCCFB` | `#DBE8FD` |
| `#1E9E52` | `#B0DDC2` | `#DBEFE3` |
| `#E68A00` | `#F6D6A6` | `#FBECD6` |

```java
void remoteStart(long id, float x, float y, int color, float w, String tool, float alpha) { ... s.hl = "hl".equals(tool); s.a = alpha; ... }
// in remotePoint(), before drawing the segment:
boolean hl = s.hl;
remotePaint.setXfermode(hl ? new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) : null);
remotePaint.setColor(hl ? hlTint(s.color, s.a) : s.color);
remotePaint.setStrokeCap(hl ? Paint.Cap.BUTT : Paint.Cap.ROUND);
remotePaint.setStrokeWidth(Math.max(0.6f, s.w * camScale));
```

- The local stylus path stays plain pen: the highlighter is a viewer tool only (no toolbar on the
  tablet, no `setStrokeStyle` change).
- Post-stroke cleanup is unchanged: `remoteEnd` does one regional `GU` over `remoteBox`.
- `w`-dependent visibility: at `camScale < 0.3` a 12-unit hl band is < 4 px; the
  `Math.max(0.6f, …)` floor keeps it visible, and `#ACACAC` on white is the only tint close to
  vanishing — acceptable, it is the "grey marker".
- Black text on any 0.16 tint and black ink under any 0.35 tint keep a readable contrast on the
  sRGB pre-blend (≈8:1 for the grey `#ACACAC` case, higher for the colour tints). Do not lighten
  these tables without re-checking a photo of the panel — Kaleido's gamut crush is the only thing
  that can break this, not the numbers.

### 3.5 Caps / limits

| Item | Limit |
|---|---|
| `a` | 0.35 fixed, server clamp `[0.05,1]` |
| `w` | 12 world units, client `12/cam.s`, server clamp `[1,40]` |
| `tool` | `pen` / `hl` only; unknown → `pen` |
| colours | the existing 5; no sixth swatch, no picker |
| stroke budget | same as pen (2000 pts, 128 pts/POST, decimation) |
| frames | `tool`/`a` on `start` + snapshot only; pen frames unchanged |

### 3.6 Explicitly NOT built

- No opacity slider, blend-mode picker, or per-stroke width slider; no eraser for highlights other
  than the existing whole-stroke eraser; no pixel eraser.
- No straight-line / box / underline / text-selection highlight, no auto-straighten or snap, no
  chisel-tip/marker texture, no pressure width.
- No highlighter on the tablet stylus path, no highlighter on notes' text runs.
- No animated/fading highlight, no "hl tracks" with custom cap shapes, no new colours for hl.

## 4. Laser pointer (cursor variant, optional)

4.1 **Wire: nothing new.** Same `POST /api/cur` frame with `"tool":"laser"`, `dn:1` while pressed:

```json
{"t":"cur","uid":"u_k7f2","n":"Alex","c":"#D92B2B","x":512.0,"y":388.5,"tool":"laser","dn":1}
```

Server treats it exactly like any `cur` (gate, store, broadcast, sweep, `WebSink.cursor` with
`tool="laser"`); the tablet chip ignores it. No trail on the wire: the trail is reconstructed by
each viewer from successive samples (so it costs zero server state).

4.2 **Viewer** — additive to §1.5, one helper (12 lines):

```js
function pushTrail(uid, x, y) { const c = cursors.get(uid); if (!c) return;
  if (!c.trail) c.trail = []; c.trail.push([x, y, performance.now()]); if (c.trail.length > 8) c.trail.shift(); }
function drawTrail(g, c, now, k) {                      // g = fctx, c = cursor, c.trail = [[x,y,t]…]
  for (const [x, y, t] of (c.trail || [])) { const u = (now - t) / 600; if (u >= 1) continue;
    g.globalAlpha = 0.9 * (1 - u); g.fillStyle = c.c;
    g.beginPath(); g.arc(x, y, (3 + 5 * (1 - u)) * k, 0, 7); g.fill(); }
  g.globalAlpha = 1; g.beginPath(); g.arc(c.x, c.y, 6 * k, 0, 7); g.fillStyle = c.c; g.fill();
}
```

Sample rate 40 ms (§1.3), `pushTrail` caps the buffer at 8 samples, fade 600 ms, and the trail is
dropped whenever the SSE queue was over 50 % (ephemeral). Ship behind `const LASER_ENABLED = true`;
with it `false` the frames degrade to a plain labelled cursor (no trail), so the server/tablet side
never needs a flag.

4.3 **Caps / not built:** same limits as §1.7 plus trail 8 samples / 600 ms / 40 ms minimum send.
Not built: server-side trail, click/ripple/hand-raise, pointer events sent to peers, laser on the
tablet (no chip, no pixels), laser colour picker, laser while `pan`.

## 5. Recommended build order (3 steps) + acceptance checks

### Step 1 — Cursor layer (§0.3, §0.4, §1)

Add `#fx`, `fxDirty()`/`drawFx`, uid/name/colour, `POST /api/cur` + `acceptCur` + sweeper + `gone`,
viewer receive/draw, tablet `TextView` chip + 400 ms tick, bump `UI_VERSION`. No laser.
**Accept:** two browsers on the LAN — B sees A's labelled dot within ~100 ms of A moving and it
disappears ≤3.5 s after A stops; A never sees a self-cursor; tablet shows `Alex is drawing…` within
~1 s of B holding `draw` down and hides ≤2.5 s after release; one refresh only per label change and
none while `penDownNow`; `grep -c '"t":"cur"' ` on a reconnect snapshot = 0; `TTFP_MS` and `PUSH`
log rates identical to before the change; with three browsers moving in `pan` mode, the tablet
shows no chip and no PUSH log lines.

### Step 2 — Sticky notes (§2)

Server: `Note` storage, `objId`, `note` frames in snapshot, sanitize/clamp/caps, `/api/del` scan +
`uid` rule, WebSink notes, `seq` on `add`/`set`. Viewer: `notes`, `drawNote`/`noteLines`, `dblclick`,
`#noteEdit` textarea, provisional create + cid adoption. Tablet: `WNote`, `RC_NOTE_*`, `drawNote`
with `StaticLayout`, `repaintWorld` order, deferral while `penDownNow`, `GU` on the note rect.
**Accept:** create + type in A, blur → B shows the note ≤200 ms later with identical line wraps
(browser-to-browser; the tablet may break a word earlier, §2.6);
edit in A → B updates and no duplicate object appears (retry of the same `set` produces no new
`seq` or frame); reload A → snapshot restores all notes, and a stroke drawn across a note renders
above it (notes sit above the white page and below all ink); tablet shows the note ≤1 s
after commit, text legible inside the box at `camScale 1`, and no repaint happens while the stylus
is down (note appears after lift); B deleting A's note is refused (`NOTE_SET_DENIED` style log,
no `del` frame), A deleting its own works; empty text + blur on an existing note deletes it;
`clr` from the host wipes strokes and leaves notes; 2001-char text truncates to 2000; the 201st
note is refused with `ok=false`; killing A mid-edit stores no partial text.

### Step 3 — Highlighter (§3) + laser (§4)

Server: `tool`/`alpha` on `Stroke`, `start` + snapshot fields, clamp. Viewer: `strokePath`, live-hl
on `#fx`, `#toolHl`, hl branch in `pointermove`. Tablet: `WStroke.hl/a`, `hlTint` table,
`MULTIPLY` + `BUTT` in `remotePoint`. Then §4 behind `LASER_ENABLED`.
**Accept:** orange hl (`#E68A00`, `w 12`) drawn across a black pen stroke: B and the tablet both
show a pale band with the ink still black through it; live wire frame is
`{"t":"s",...,"tool":"hl","a":0.35,"w":12.0,...}` and the snapshot replays it with the same two
fields, while plain pen frames are unchanged; tablet pixels are `#F6D6A6`, not saturated orange;
zooming B to 200 % shows no darker joints at segment overlaps, and pan/zoom redraw of a finished
highlight matches its live alpha; a highlight on white at `camScale 0.4` is still visible; `del` of
a hl stroke removes it on both renderers; laser: A holds `laser` and sweeps → B sees a decaying
trail (≤600 ms) and the tablet shows nothing; turning `LASER_ENABLED` off leaves a plain labelled
cursor and no errors.
