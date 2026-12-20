# Miro / FigJam authoring features — map and verdicts for the BOOX whiteboard

State: 2026-12-20. Everything in the "Miro does" columns comes from Miro Help Center,
Miro developer docs and Figma Learn pages opened on 2026-12-20 (URLs in §5).
Project facts come from `PLAN-ROADMAP.md`, `moa-multiuser.md`, `moa-zoom-files.md`
and `design-cursors-notes.md`.

Baseline we are judging against: pen strokes in world coordinates, whole-stroke eraser,
per-author undo, sticky notes (`note add/set`, fixed 240×120, browser dblclick editor,
**no tablet-side creation or text editing**), highlighter, named cursors, laser.
Transport: HTTP POST + SSE, server-assigned `seq`, no CRDT. Tablet renders to one Bitmap
(re-raster on delete); viewer is a vanilla-JS canvas. Zero install, LAN only.

Verdict scale:

- **MUST** — directly answers the complaint "I can't move/modify things".
- **SHOULD** — cheap, obvious next step after the MUSTs.
- **LATER** — plausible, not now.
- **CUT** — out of scope for an e-ink, pen-first, LAN, zero-install board.

## 1. Capability map

| Capability | What Miro does (per docs) | Verdict | Why for us |
|---|---|---|---|
| **Select — click** | Select tool (`V`); click an object to select it, context menu opens. Hand tool (`H`) pans. Ctrl/Cmd-click or Shift-click picks individual objects; Ctrl/Cmd+A selects all. | **MUST** | Gate to every modify action. The tablet has no select mode today. Miro auto-switches to its Pen tool whenever it detects an active stylus, so it lives with pen-first too — selection there is an explicit tool. |
| **Select — marquee (selection field)** | With Select tool, drag a field: selects every object touched (tables, Kanban, mind map, USM need 90% coverage). On mobile/tablet/touchscreen the gesture is long tap and drag. Filter by object type in the context menu. | **SHOULD** | Pen-friendly multi-select: select tool + drag a box, plain AABB test. |
| **Select — lasso** | Lasso tool; an object is selected only if ≥90% of it is inside the lasso. | **LATER** | Freehand polygon hit-test and overlay for a case marquee + Shift-click already covers. |
| **Select — precise / inside** | Long click+drag selects only objects covered ≥90% (for objects on top of a big background shape). | **LATER** | Only matters with large containers; we have none. |
| **Move — single** | With Select tool, drag the object. Web SDK: board items are positioned by centre (`origin: center`). | **MUST** | The complaint itself. Needs a move op for notes; on the tablet, outline drag + clear old bbox + redraw + one refresh on lift (never live re-raster per frame). |
| **Move — multi** | "Selected objects can be moved and resized together." | **SHOULD** | Same delta applied to the selection; depends on multi-select. |
| **Resize** | Shapes: drag white nodes on the corners; drag a side to change width/length. Cards: drag white dots. Shift keeps the ratio; Alt/Option resizes around the centre. | **SHOULD** | Notes are fixed 240×120 today. FigJam: edges = width/height, corners = both axes, Shift uniform, Alt centre anchor, text boxes width-only. |
| **Rotate** | Rotate icon in the object's lower-left corner; on shapes it is an arrow icon. Kanban, mind map and tables cannot rotate. FigJam rotates by hovering near a corner (15° steps) and **sticky notes cannot be rotated at all**. | **CUT** | Rotated bboxes, rotated text layout and connector anchors are real work for no e-ink benefit; FigJam's own stickies do not rotate. |
| **Resize / scale ink** | Not described for Miro pen drawings on the pages read. FigJam: doodles and highlights cannot be resized, can only be scaled; stamps scale only. | **CUT** | Transforming the point stream is easy in JS, but the tablet would have to re-raster every affected stroke. Not asked for. |
| **Duplicate** | Ctrl/Cmd+D; Alt/Option+drag; Alt/Option+arrows duplicates horizontally/vertically. FigJam: same, text included. | **SHOULD** | Cheap clone: new id, +16 px offset, one add op. |
| **Copy / paste** | Ctrl+C/X/V; pasting into frames reproduces the original position. | **LATER** | Duplicate covers in-board use; cross-board clipboard is its own feature. |
| **Group / ungroup** | Ctrl+G / Ctrl+Shift+G; behaves as one object; double-click a member to drag it alone; cannot group across frames. FigJam has groups too. | **LATER** | Multi-select move covers the need; groups add child semantics to hit-test, undo, z and connector targets. |
| **Lock / unlock** | Ctrl+Shift+L, single or multi; protected lock (only board owner/co-owner can unlock) via shield icon; "Unlock all" from a blank area; locked objects cannot be moved, edited or deleted. | **SHOULD** | One boolean + skip in hit-test/marquee/drag. Protects placed notes from accidental drags. |
| **Z-order** | Context menu: bring to front, bring forward, send backward, send to back. Hotkeys PgUp/PgDn (+Shift). Frames always sit behind objects. FigJam: the same four commands. | **SHOULD** | Notes, arrows and ink overlap immediately. Today: page → notes (by seq) → all ink on top; we need per-item z, at least among notes and connectors. |
| **Delete** | Backspace/Delete or context-menu Delete. Deleting a connector's endpoint item removes the connector (Web SDK connector docs). | **SHOULD** | Note and stroke delete already exist; add "delete selection" and connector cascade. |
| **Align / tidy up** | Align button on a multi-selection (left/centre/right, top/middle/bottom); auto-layout row. FigJam: align, distribute, "tidy up" grid with spacing lines. | **LATER** | Only useful after multi-select; polish, not core. |
| **Shapes — rectangle / ellipse** | Shape tool; hotkeys `R` (rectangle), `O` (oval); more shapes in the Diagramming panel (Basic, Flowchart, Connectors free; BPMN/AWS/UML etc. on paid plans). Typing with a shape selected puts text in it (6,000 chars). | **SHOULD** | New item kind: rect/ellipse only, text inside, same handles as notes. Not in the user's ask; arrows were. |
| **Shapes — packs / diagram extras** | Flowchart, BPMN, AWS, Azure, UML, ERD packs; diagram themes; swimlanes; snap-to-grid and object dimensions inside Miro Diagrams formats. | **LATER** | Enum entries once a shape model exists; no demand. Swimlanes and diagram layers: CUT. |
| **Standalone line / arrow** | Connection line tool (`L`); hold Shift for straight horizontal/vertical/diagonal; hold Ctrl/Cmd to disable snapping to objects and draw a free line. Arrowheads at either or both ends, thickness, colour. FigJam: straight/elbow/curved, five endpoint styles. | **SHOULD** | Same primitive as a connector with nullable endpoints; the other half of "karteczki mają różne strzałki". |
| **Connector — attached ends** | Drag from the blue dot on a selected object to another object, or draw from the toolbar. Endpoints store the object plus an anchor. Center dot = center-to-center shortest path that re-routes when the object moves; side dot = edge anchor ("the line will cross the objects if you move them"). Drag a line end to re-attach. Attaches to shapes, cards, stickies, text — **not frames**. | **MUST** | Core of the user's ask. Model as `{from:{item, side}, to:{item, side}}`, store no geometry, resolve endpoints and route at render time. |
| **Connector — straight + arrowheads** | Line types include straight, orthogonal (elbow) and curved (Web SDK default is curved); arrowheads can be set on either or both ends; thickness, colour. | **MUST** | v1 straight with one arrowhead; that is what "strzałki" means in practice. |
| **Connector — elbow / curved** | Orthogonal and curved line types; bends are adjusted by dragging control points. | **LATER** | Elbow is a small orthogonal router; curved is cosmetic. |
| **Connector — bends, labels, jumps, insert shape** | Blue/white control points add/remove bends (double-click a white point); text labels on the line (several per line); line jumps at intersections (straight/orthogonal only); insert a shape on a line. | **LATER** | Polish. Line jumps and insert-shape: CUT. |
| **Connector — auto-routing** | Docs promise snapping, manual bends and line jumps — not obstacle-avoiding autorouting; a Miro community idea asks for autorouting. Ctrl/Cmd disables snapping while drawing. | **CUT** | Pathfinding around arbitrary objects is its own project; anchor re-resolution already gives the "follows the note" feel. |
| **Text box** | Text tool (`T`); 6,000 chars; bullets, links, formatting, spell-check. | **SHOULD** | Same text engine as notes, no background. |
| **Sticky notes — basics (have)** | 24 colours; ~3,000 chars; optional auto font size; align; bulk mode; tags; emoji reactions; author label; CSV export; convert via Switch type. | **MUST** (shipped) | Keep. FigJam: random colour when a jam file opens, square/rectangular, author name on by default. |
| **Sticky notes — size / text fit** | Miro: auto font size option; colour and text formatting. FigJam: stickies change height with text, widen by dragging a side edge, corners scale equally. | **SHOULD** | Fixed 240×120 today; corner resize + text reflow is the minimum. Auto-height from text: LATER. |
| **Convert note ↔ text ↔ shape (Switch type)** | Switch type icon on the object menu; keeps text and colour (nearest sticky colour); drops emoji and tags. | **CUT** | Needs all three kinds plus colour remapping; low value on e-ink. |
| **Frames** | `F` or toolbar; "Create frame" around a selection; move by border/title; resize; nest (parent moves children); lock; duplicate (dates in the name advance); present frames as slides; hide/reveal; export. | **LATER** | Pages already cover navigation; frames mean child semantics, z rules, presentation and export. |
| **Sections** | Miro: sections are a Spaces (sidebar) hierarchy for organizing boards — not canvas objects. FigJam: labelled canvas sections that contain objects and move/hide/lock together. | **CUT** | Sidebar concept in Miro. FigJam-style canvas sections ≈ frames (LATER). |
| **Pen / draw (have)** | `P`; 3 presets per tool; a freehand drawing is a selectable object you can delete. | **MUST** (shipped) | Stays the default tool on the tablet. |
| **Highlighter (have)** | Part of the pen tool; 3 presets. | **MUST** (shipped) | Keep. |
| **Eraser (have)** | Eraser under the smart-drawing icon; removes pen drawings only; or select drawings and press Delete. | **MUST** (shipped) | Whole-stroke already; fragments: LATER. |
| **Smart drawing** | Pen mode converts pencil strokes into shapes, sticky notes and lines; one stroke = one object; 100% zoom recommended. | **CUT** | Stroke recognition is its own project; explicit tools are more predictable with a stylus. |
| **Comments** | `C`; click anywhere or on an object; threads, @mentions, resolve, emoji reactions; a comment placed over an object sticks to it and moves with it; Shift+C hides all. | **CUT** | Live, co-present board; threads need identity and an inbox. Sticky notes are the visible "comment". |
| **Voting** | Paid plans; voting area, votes per person (max 99), duration, "one vote per object" toggle, anonymous, results and history. | **CUT** | Needs identity/sessions; dot voting on notes is enough. |
| **Timer** | Collaboration toolbar (browser/desktop); shared start/pause/stop, +1m/+5m, chime, optional music; not movable. | **CUT** | Not board state; use a phone. |

Out of scope entirely: tables, Kanban, cards, mind maps, Docs, Miro AI. None of them are
authoring primitives the complaint needs.

### 1.1 FigJam in brief (what it does differently)

- **Select/move**: Select tool is the default; Shift-click toggles membership (clicking a
  selected object with Shift removes it); click-drag on empty space is a box that selects
  **anything it touches**; locked objects are skipped; Esc or empty click deselects.
- **Resize/rotate**: edges change width/height, corners change both, opposite edge is the
  anchor; Shift = uniform, Alt = centre anchor. Rotation cursor appears near a corner,
  15° steps; no rotation cursor on inner layers; **sticky notes cannot rotate**; doodles
  scale only; text width only; connectors neither resize nor scale.
- **Connectors**: bent, curved or straight; "lines snap onto existing shapes and stickies,
  so a shape brings its lines along with it if moved"; endpoints can be dragged to another
  object or another side, and can be left detached; bent connectors can be reshaped to wrap
  around objects; Ctrl/Cmd bypasses side snapping; five endpoint styles; per-connector text.
- **Sections**: labelled containers that hold objects and move them together, hide, lock
  (all or background only), link, create from selection.
- **Tidy up**: with ≥3 objects selected, snaps them into a grid with spacing/order drag
  handles; align buttons (6 options); four z-order commands.

## 2. Special focus: modifying an object

### 2.1 Hit areas

Miro (documented):

- Selection needs the Select tool; Hand is a separate tool (`V`/`H`). Clicking selects and
  opens the context menu; on touch, long-press + drag draws the selection field.
- Marquee is contact-based: selects every object the field touches. Lasso and "precise"
  mode switch to 90%-containment. Locked objects cannot be moved, edited or deleted (Miro);
  FigJam's box select skips locked objects.
- Double-click a group member to drag it alone.
- Connector ends attach via blue dots; a locked connector still allows its attached objects
  to be moved; deleting either endpoint item deletes the connector (SDK).
- Not documented anywhere in the pages read: hit-tolerance in px, handle size, minimum
  object size, minimum drag distance.

For us (recommendations, not Miro facts):

- Hit-test in z order, topmost first. Note/shape: full rect. Connector: distance to the
  polyline ≤ max(8 screen px, stroke width/2 + 4 px), tested before objects behind it.
- Handles live in the selection overlay and are tested **before** the body; 12 px pad on
  desktop, 24 px on the tablet. With a pen there is no hover, so handles are the only
  resize surface.
- Tablet select mode: pen-down on an item selects; pen-down + move past threshold drags;
  pen-down on empty starts a marquee; double-tap edits text. Pen stays the default tool.
- The note body (240×120) is already a fine tap target; do not require hitting text.

### 2.2 Selection handles

Miro: white nodes on shape corners resize; sides change width/length; rotate arrow icon
sits at the object's lower-left; Shift preserves ratio; Alt resizes around the centre.
Web SDK: items are positioned by centre (`origin: center`) and rotation pivots around that
origin.

FigJam: left/right edge = width, top/bottom edge = height, corner = both directions
(= 8 handles); anchor is the opposite edge/corner; Shift uniform, Alt centre; rotation
near a corner, 15° steps; stickies cannot rotate; text boxes are width-only.

Our spec for notes / text boxes / shapes:

- 8 handles: 4 corners (both axes) + 4 edge midpoints (one axis). Shift on a corner keeps
  the ratio. Minimum 80×48 world units, clamped.
- No rotation handle in v1.
- Handles are drawn in the overlay (browser) and the selection frame (tablet), never into
  the board raster; they exist only while selected. One handle drag = one resize op on
  release (tablet: outline while dragging, single re-raster on lift).
- Text box: width-only handles; height follows wrapped text.
- Keep the opposite corner anchored (FigJam's rule) so both surfaces feel identical.

### 2.3 Drag threshold

- Neither Miro nor FigJam documents a numeric threshold. Both split "click = select" from
  "drag = move" and ship a separate pan tool (Miro V vs H, FigJam Select vs Hand). FigJam:
  "click and hold an object, then drag your cursor to move it". Miro's FAQ tells users who
  move objects while panning to pan with the right mouse button; FigJam: box select skips
  locked objects.
- For us: reuse the cursor threshold — 4 CSS px before a pointerdown turns into a drag;
  below it, pointerup is a click (select). On the tablet the threshold is screen px (world
  units = px / zoom). This stops a pen tap on a note from nudging it. Capture the pointer
  for the whole drag; Esc cancels and restores the original position.

### 2.4 Snapping and guides

- Miro: Preferences > Align objects shows alignment guides while moving; optional object
  dimensions; Miro Diagrams formats add snap-to-grid and automatic dimensions; connectors
  snap to objects (Ctrl/Cmd disables), Shift constrains a line to horizontal/vertical/
  diagonal, and dropping a line on the object body (blue outline) vs edge selects
  center-to-center vs side anchor.
- FigJam: align buttons, tidy-up grid with pink spacing lines, connector ends snap to
  object sides, Ctrl/Cmd bypasses side snapping.
- For us: no snapping in v1. When added: edge/centre guides within ~6 screen px against
  visible notes/shapes only; connector ends snap to the 4 side midpoints + centre. Never
  snap freehand ink.

### 2.5 Multi-select

- Miro: Shift/Ctrl-click, marquee (anything touched), lasso (≥90%), Ctrl+A, filter by
  type. The selection moves, resizes, aligns, groups and locks together; double-click
  enters a group.
- FigJam: Shift-click toggles an object in/out; box select takes anything touched; locked
  objects excluded; Esc/empty click clears; select all.
- For us: browser — click, Shift-click toggles, drag on empty = marquee (replaces), Ctrl+A.
  Tablet — tap = single select; drag on empty = marquee; tap another note while a
  selection exists = toggle add, with the count shown in the selection bar. Emit one move
  op per selected item, or one batch `{t:"op", ops:[…]}` idempotent by `cid`.

### 2.6 How connectors follow moved objects

- Miro: a connector end is an attachment, not a coordinate. Drag the line end to
  disconnect/re-attach. A centre attachment re-routes to the shortest path when the object
  moves; a side anchor stays on that side and may cut through the object. A locked line
  still lets attached objects move. Deleting an endpoint item deletes the connector (SDK).
  Connectors cannot attach to frames. SDK endpoint = `item` id + `snapTo` (side) or
  normalised `position {x,y}` in 0..1 on the item border; captions carry a position
  along the line.
- FigJam: lines snap to shapes/stickies and "a shape brings its lines along with it if
  moved"; ends can be detached or moved; bent connectors wrap around objects.
- For us:
  - Connector: `{id, uid, pg, from, to, color, width, arrowEnd, style}` where each end is
    `{item: id, side: "n"|"e"|"s"|"w"|"auto"}` or `{x, y}` for a free end. No cached points
    in the event log.
  - Renderers compute endpoints from the referenced item's current `x/y/w/h`: `auto`
    picks the nearest pair of sides between the two centres; a named side uses that side's
    midpoint. Straight line, one arrowhead.
  - Moving a note emits **only** the note's move op; every viewer and the tablet
    re-route attached connectors from current geometry. No connector events, no CRDT.
  - Deleting an item emits the same `del` frame plus the connectors that reference it
    (cascade, as Miro's SDK does). Undo must restore both — keep the connector records in
    the undo entry.
  - Draw connectors above notes, below ink; hit-test them on the segment.

## 3. Ranked shortlist for "I can't move/modify things"

Effort: **S** = one surface or one protocol op, fits one session; **M** = geometry and a
render path on both surfaces; **L** = new subsystem/container.

| # | Build | Done when | Effort |
|---|---|---|---|
| 1 | **Select tool + hit-test + selection outline** | A Select tool exists on tablet and browser; tap/click picks the topmost note (or connector); selection shows an outline and a small action bar; Esc / empty tap deselects; pen stays the default tool. | S |
| 2 | **Move a note, both surfaces** | Drag moves the note: browser live; tablet outline-drag with one repaint on lift. `note` move op in the log; other viewers and the tablet follow; undo restores position. | M |
| 3 | **Arrows between notes that follow** | From a selected note's edge dot, drag an arrow to another note (snap target highlighted); straight line + one arrowhead; moving either note re-routes it everywhere; deleting a note deletes its arrows. | M |
| 4 | **Resize handles for notes** | 8 handles on the selection; min-size clamp; text reflows; resize op committed on release (tablet re-rasters once). | M |
| 5 | **Multi-select + move together** | Browser Shift-click / marquee / Ctrl+A; tablet marquee; drag moves the whole selection by one delta; one batch op. | S/M |
| 6 | **Delete + duplicate selection** | Delete key/button removes the selection and cascades arrows; Ctrl+D and Alt-drag in the browser, Duplicate button on tablet; copies get new ids and a 16 px offset. | S |
| 7 | **Edit text from the tablet** | Double-tap a note opens an in-place editor (EditText + soft keyboard / handwriting IME); commit sends `note set`; server accepts host (no `uid`) edits like it does for `del`; the note does not move while editing. | S/M |
| 8 | **Z-order + lock** | Bring to front/back for the selected note/arrow; lock flag skips the item in hit-test, marquee and drag; unlock from the action bar. | S |

Next after the top 8 (not in it): shapes v1 (rectangle/ellipse + text, M); text box (S);
elbow connectors; alignment guides; align/distribute; note auto-height; group/ungroup.

Protocol note: today `note set` and `del` accept the author's `uid` or the host (no `uid`).
Move/resize/delete should follow the same rule in v1 — the tablet host can move anything,
each author can move their own. Miro lets any editor move anything; relax the rule only if
participants start arranging each other's notes.

## 4. What we are explicitly not taking from Miro

Rotation, ink scaling, smart drawing, comments, voting, timer, frames, sections, lasso,
grouping, shape packs, convert-type, auto-routing, line jumps, smart guides at launch.
Every one is either a container/identity subsystem, cosmetic, or a rasterisation cost on
e-ink with no answer to the complaint. Selection, move, attached arrows, resize, multi-
select, delete/duplicate, tablet text editing, z-order and lock are the actual gap.

## 5. Sources opened (2026-12-20)

Miro Help Center:

- https://help.miro.com/hc/en-us/articles/360017730953-Working-with-objects
- https://help.miro.com/hc/en-us/articles/360017730973-Structuring-board-content
- https://help.miro.com/hc/en-us/articles/360017730733-Connection-lines
- https://help.miro.com/hc/en-us/articles/4403634496402-Miro-for-mapping-diagramming
- https://help.miro.com/hc/en-us/articles/360017730713-Shapes
- https://help.miro.com/hc/en-us/articles/360017572054-Sticky-notes
- https://help.miro.com/hc/en-us/articles/360017572094-Text
- https://help.miro.com/hc/en-us/articles/360017572314-Switch-type
- https://help.miro.com/hc/en-us/articles/360017730573-Pen
- https://help.miro.com/hc/en-us/articles/360017572014-Smart-drawing
- https://help.miro.com/hc/en-us/articles/4408887253778-Locking-content-on-the-board
- https://help.miro.com/hc/en-us/articles/360017731033-Shortcuts-and-hotkeys
- https://help.miro.com/hc/en-us/articles/360018261813-Frames
- https://help.miro.com/hc/en-us/articles/360017572274-Voting
- https://help.miro.com/hc/en-us/articles/360017730873-Comments
- https://help.miro.com/hc/en-us/articles/360017730933-Timer
- https://help.miro.com/hc/en-us/articles/360017731053-Using-Miro-with-a-mouse-trackpad-or-touchscreen
- https://help.miro.com/hc/en-us/articles/360017731633-Tablet-app
- https://help.miro.com/hc/en-us/articles/360017572794-Supported-Devices (resolves to "Interactive displays")
- https://help.miro.com/hc/en-us/articles/21040490154898-Spaces

Miro developer docs:

- https://developers.miro.com/docs/websdk-reference-connector

Figma Learn (FigJam):

- https://help.figma.com/hc/en-us/articles/1500004362321-Guide-to-FigJam
- https://help.figma.com/hc/en-us/articles/1500004292221-Select-move-and-order-objects-in-FigJam
- https://help.figma.com/hc/en-us/articles/1500006206242-Resize-and-rotate-objects-in-FigJam
- https://help.figma.com/hc/en-us/articles/1500004414322-Sticky-notes-in-FigJam
- https://help.figma.com/hc/en-us/articles/1500004414542-Create-diagrams-and-flows-with-connectors-in-FigJam
- https://help.figma.com/hc/en-us/articles/4939765379351-Organize-your-FigJam-board-with-sections

Caveats: Miro's docs state behaviours, not implementation constants — no hit tolerance,
handle size, drag threshold or minimum object size are published. Our numbers in §2 are
recommendations. Miro's two connector pages describe centre-vs-side attachment slightly
differently ("won't cross the objects when you move them" vs "shortest path re-routes");
both amount to the same model: the endpoint is bound to the item and the route is
recomputed.
