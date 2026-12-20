package pl.teczar.onyxspike;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Minimal HTTP + SSE server.
 *
 * Serves the viewer page at "/" and streams stroke events at "/stream".
 * SSE is used instead of WebSocket on purpose: viewers are read-only, EventSource reconnects
 * on its own, and the whole thing needs no external dependency.
 *
 * #v10 hardening: HTTP/1.1 keep-alive, per-client SSE queues, seq/epoch + Last-Event-ID replay,
 * body/batch/rate/client/memory caps and an orphan-stroke sweep.
 * #v11 cursors: POST /api/cur -> ephemeral "cur" SSE frames (no seq, no ring, no snapshot), a 2 s
 * per-uid presence sweep that broadcasts "gone", and WebSink.cursor(name) for the tablet chip.
 * #v12 notes + highlighter: POST /api/note (add/set/del) -> persistent "note"/"notedel" frames
 * (seq + ep + Last-Event-ID ring + snapshot, notes emitted before strokes), 500-note cap,
 * WebSink.notesChanged(); optional "a" (alpha) and "hl" on a stroke start, echoed on the start
 * frame and in the snapshot so translucent highlighter strokes survive a reconnect.
 * #v13 persistence: optional boardDir -> board.json (schema v1: seq/ep/id high-water marks, camera,
 * strokes with flat pts, notes), restored in start() before bind and saved debounced (2 s after the
 * last mutation, 10 s ceiling) by one daemon thread through board.json.tmp + fsync + rename.
 * #v14 object layer (design-select-move.md §1/§3/§4.4/§8): objects/objById store for the new kinds
 * rect/ellipse/line/arrow (shared strokeId counter, history lock), POST /api/obj (move/set/add/z)
 * and GET /api/objects, the persistent "obj" frame (obj add/set/move/z), acceptDel widened to notes
 * and objects, snapshot order notes -> objects -> strokes, WebSink.objMoved()/objectsChanged(),
 * board.json "objects":[...] (schema stays 1, additive key), MAX_OBJECTS 300.
 * #v15 arrows (design-select-move.md §4 / §9 step 2): add k:arrow validates attach ids (existing
 * note/shape only, anything else -> null) and snaps attached ends to the bbox border (MARGIN 6);
 * set on an arrow accepts x1..y2 + attach, re-snaps attached ends, clears any dangling attach id
 * (the target may have been deleted) and emits a full obj set frame; move emits "upd" with the new
 * endpoints for every arrow attached to a moved object (moved arrows are shifted by dx,dy and
 * re-attached); del leaves attached arrows frozen with their dead attach id; attach survives the
 * snapshot and board.json round-trip.
 * NOTE for the other owners: the design doc prints a duplicate JSON key "w" on shapes (bbox width
 * and border width). A duplicate key cannot survive any JSON parser, so on the wire the bbox width
 * is "w" (x,y,w,h) and the shape border width is "bw" (arrows keep "w" = line width, as specified).
 * #v17 shapes polish (design-select-move §5): every shape output (obj add/set frame, snapshot
 * re-emission, GET /api/objects, board.json) carries the identical field set k,x,y,w,h,rev,c,bw,f
 * (line: no f, rev 0/1; rect/ellipse: rev always 0). "rev" and "f" are line / rect+ellipse fields
 * only — the other kind ignores them on add and set. Shape add/set clamp w,h to 20..4000 (line:
 * w,h >= 0 and length >= 20), bw to 1..12 (default 2.0), f to 0..1 (default 0.15).
 */
public class BoardServer {
    private static final String TAG = "ONYXSPIKE";
    /** Bump whenever assets/viewer.html changes: stale tabs compare it with their own VER and reload. */
    public static final String UI_VERSION = "v17-20261220-shapes";

    public interface HtmlSource { String html(); }

    /** #27: in-process delivery of browser strokes to the tablet (no localhost SSE hop). */
    public interface WebSink {
        void start(long id, float x, float y, int color, float w);
        void point(long id, float x, float y);
        void end(long id);
        void del(long[] ids);
        void clr();
        /**
         * #v11: a remote cursor is active under this display name. Name only on purpose: the tablet
         * renders a text chip, so no coordinate can ever reach the e-ink buffer. Default no-op so an
         * older sink (tablet build) keeps compiling and simply ignores cursors.
         */
        default void cursor(String name) { }
        /**
         * #v12: sticky notes changed (add/set/del). The tablet re-renders its note layer from its own
         * copy. Called throttled — at most once per 300 ms — from a private monitor and NEVER while
         * the history lock is held, so a sink may do a full repaint without stalling ink. Default
         * no-op so an older sink (tablet build) keeps compiling and simply ignores notes.
         */
        default void notesChanged() { }
        /**
         * #v14: a move was applied (design-select-move §8.4): shift the local copies of these ids
         * by (dx,dy); seq is the seq of the "obj move" frame. Called exactly once per frame, outside
         * the history lock, for every id in the frame (the tablet ignores ids it does not hold).
         * Default no-op so an older sink (tablet build) keeps compiling.
         */
        default void objMoved(long seq, long[] ids, float dx, float dy) { }
        /**
         * #v14: notes/shapes/arrows changed structurally (add/set/del/move) — refetch
         * GET /api/objects. Shares the notesChanged() 300 ms throttle (one gate, two sinks), is
         * called from a private monitor and NEVER while the history lock is held.
         */
        default void objectsChanged() { }
    }
    private volatile WebSink webSink;
    public void setWebSink(WebSink s) { webSink = s; }

    private final int port;
    private final HtmlSource html;
    /** #v13: persistence directory; null = persistence off (the board lives in memory only). */
    private final File boardDir;
    private volatile boolean running;
    private ServerSocket server;
    private long strokeId = 0;

    // ---- #v10 caps and tunables ----
    private static final int MAX_BODY = 65_536;           // /api/stroke + /api/ev body cap (413)
    private static final int MAX_DEL_BODY = 4_000_000;    // /api/del keeps the old generous cap
    private static final int MAX_CUR_BODY = 1_024;        // /api/cur: one small cursor frame (413)
    private static final int MAX_NOTE_BODY = 4_096;       // #v12: /api/note: one note op (413)
    private static final int MAX_NOTES = 500;             // #v12: notes per board (add refused -> 507)
    private static final int MAX_NOTE_TEXT = 2_000;       // #v12: chars per note text (truncated, never refused)
    private static final int MAX_NOTE_LINES = 60;         // #v12: lines per note text (truncated)
    private static final long NOTES_CHANGED_MS = 300L;    // #v12: WebSink.notesChanged() throttle
    private static final int MAX_EV_PTS = 128;            // points per /api/ev batch (400)
    private static final int RL_MAX = 30;                 // requests per second per key (429)
    private static final long RL_WINDOW_NS = 1_000_000_000L;
    private static final int MAX_CLIENTS = 20;            // concurrent SSE clients (503)
    private static final int MAX_START_POINTS = 300_000;  // refuse new strokes above this (507)
    private static final int MAX_POINTS = 200_000;        // trim budget for finished history
    private static final long ORPHAN_MS = 10_000L;        // live web stroke idle timeout
    private static final long CUR_TTL_MS = 2_000L;         // #v11: cursor presence expiry (server sweep)
    private static final long CUR_CHIP_MS = 400L;          // #v11: min gap between WebSink.cursor calls per uid
    private static final int CLIENT_Q = 512;              // per-client SSE queue capacity
    private static final int RING_MAX = 2000;             // Last-Event-ID replay ring
    private static final int SNAP_CHUNK = 32 * 1024;      // snapshot build / flush size
    private static final int KEEPALIVE_MS = 15_000;       // keep-alive idle timeout + SSE ping
    // ---- #v13 persistence tunables (design A2/A4/A5/A8) ----
    private static final int BOARD_SCHEMA = 1;            // board.json schema version
    private static final long MAX_BOARD_FILE = 32L * 1024L * 1024L;   // board.json load cap (32 MB)
    private static final int MAX_LOAD_STROKES = 4_000;    // strokes kept on load (newest win)
    private static final long SAVE_DEBOUNCE_MS = 2_000L;  // flush 2 s after the last mutation
    private static final long SAVE_CEILING_MS = 10_000L;  // ... but at least every 10 s while dirty
    // ---- #v14 object layer tunables (design-select-move §0.4 / §8.5) ----
    private static final int MAX_OBJ_BODY = 4_096;        // /api/obj: one object op (413)
    private static final int MAX_OBJECTS = 300;           // #v14: shapes + arrows per board (507)
    private static final int MAX_MOVE_IDS = 200;          // #v14: ids per move op (400)
    private static final float MAX_MOVE = 4_000f;         // #v14: |dx|,|dy| cap, then the board-box clamp
    private static final float MIN_SHAPE = 20f;           // #v14: min rect/ellipse w,h and min line/arrow length
    private static final float MAX_SHAPE_SIDE = 4_000f;   // #v14: shape w,h cap
    private static final float ARROW_MARGIN = 6f;         // #v14: an attached arrow end sits this far outside
    private static final float DEF_FILL = 0.15f;          // #v14: default shape fill alpha
    private static final float MAX_FILL = 0.4f;           // fill alpha cap per design §0.4/§8.5 (both renderers clamp at 0.4)
    private static final float DEF_BORDER = 2f;           // #v14: default shape border width
    private static final float DEF_ARROW_W = 3f;          // #v14: default arrow line width

    // ---- #v10 SSE state (guarded by synchronized (history), except the map below) ----
    private long seq = 0;                                 // last assigned persistent-frame seq (starts at 1)
    private int epoch = 1;                                // bumped by clear()
    private final ArrayDeque<RingEntry> ring = new ArrayDeque<>();   // last RING_MAX persistent chunks

    private static final class RingEntry {
        final long seq;      // frame seq (also encoded in the chunk's "id: N" line)
        final String chunk;  // exact SSE chunk: "id: N\ndata: {...}\n\n"
        RingEntry(long s, String c) { seq = s; chunk = c; }
    }

    /** #v10: one SSE client = its own queue + its own daemon writer thread. */
    private static final class SseClient {
        final Socket sock;
        final ArrayBlockingQueue<String> q = new ArrayBlockingQueue<>(CLIENT_Q);
        volatile long skipUpTo = 0;      // skip queued frames with seq <= this (snapshot/replay covers them)
        volatile boolean dead;
        volatile Thread thread;
        SseClient(Socket s) { sock = s; }
    }
    private final List<SseClient> clients = new CopyOnWriteArrayList<>();
    private final AtomicLong dropped = new AtomicLong(0);
    private final HashMap<String, long[]> rateMap = new HashMap<>();   // key -> {windowStartNanos, count}

    // ---- #v11 cursor presence: ephemeral (no seq, no ring, no snapshot); each map has its own monitor ----
    private final HashMap<String, Long> curSeen = new HashMap<>();      // uid -> last accept ms (2 s TTL)
    private final HashMap<String, CurChip> curChip = new HashMap<>();   // uid -> last name pushed to WebSink

    /** #v11: per-uid throttle state for WebSink.cursor (push on name change or every 400 ms). */
    private static final class CurChip {
        String name = "";
        long ms = 0L;
    }

    /** #11: every finished stroke is kept so a viewer that joins (or reconnects) gets a snapshot. */
    private static final class Stroke {
        long id; int color; float width; int page;
        String origin = "t";          // #24: "t" tablet, "w" web
        String uid = "";              // #v10: optional sanitized author id from the browser
        volatile long lastMs;         // #v10: last activity time (orphan sweep for live web strokes)
        float alpha = 1f;             // #v12: highlighter opacity, clamped [0.15, 1]; 1 = plain pen
        boolean highlighter = false;  // #v12: "hl":1 on the start frame (set, not a separate tool)
        final ArrayList<float[]> pts = new ArrayList<>();
    }
    private final List<Stroke> history = new ArrayList<>();
    private volatile Stroke cur;
    private int historyPoints = 0;
    /** #16: last camera frame (visible world rect on the tablet) — replayed right after the snapshot. */
    private volatile String viewJson;
    /** #v13: camera triple (design A2: screen = pan + world*scale); saved as "cam" in board.json. */
    private volatile float camX = 0f, camY = 0f, camS = 1f;
    /** #v13: right/bottom of the last setView world rect (0,0 = never set); saved as cam.x1/cam.y1. */
    private volatile float viewX1 = 0f, viewY1 = 0f;
    /** #28: live batched protocol — cid -> id and strokes still receiving points. */
    private final HashMap<String, Long> cidToId = new HashMap<>();
    private final HashMap<Long, Stroke> liveWeb = new HashMap<>();

    /**
     * #v12: one sticky note (design §2.1). Guarded by the history lock, like {@link #history}.
     * {@code id} comes from the shared object counter ({@link #strokeId}) so /api/del ids are
     * unambiguous across strokes and notes; {@code seq} is the seq of its "add" frame.
     */
    private static final class Note {
        long id; long seq;
        String uid = "";
        int pg;
        float x, y, w, h;
        String color = "#111111";     // always one of the 5 palette hexes (paletteHex)
        String text = "";             // sanitized plain text (<= 2000 chars, <= 60 lines)
        String cid = "";              // #v12: optional client id (idempotency key), echoed on the add frame
    }
    /** #v12: notes in insertion order (== seq order); noteById is the id lookup. History lock guards both. */
    private final List<Note> notes = new ArrayList<>();
    private final HashMap<Long, Note> noteById = new HashMap<>();
    /** #v12: note add idempotency: client cid -> note id (a retried add never duplicates a note). */
    private final HashMap<String, Long> noteCidToId = new HashMap<>();

    /**
     * #v14: one board object (design-select-move §1.1). Guarded by the history lock, like
     * {@link #history} and {@link #notes}. New kinds: rect, ellipse, line (bbox objects: {@code
     * x,y,w,h} + {@code rev}) and arrow ({@code x1..y2} + {@code attachA/attachB}, 0 = none).
     * {@code id} comes from the shared {@link #strokeId} counter, {@code seq} is the seq of the
     * object's last add/z frame. {@code bw} is the border width (shapes) / line width (arrow),
     * wire key "bw" for shapes and "w" for arrows; {@code f} is the shape fill alpha.
     */
    private static final class Obj {
        long id; long seq;
        String uid = "";
        int pg;
        String k = "";              // "rect" | "ellipse" | "line" | "arrow"
        float x, y, w, h;           // bbox kinds (line: normalised bbox + rev)
        int rev;                    // line only: 0 -> (x,y)-(x+w,y+h), 1 -> (x+w,y)-(x,y+h)
        float x1, y1, x2, y2;       // arrow only
        String color = "#111111";
        float bw = DEF_BORDER;      // border width (shapes) / line width (arrow), clamp 1..12
        float f = DEF_FILL;         // fill alpha, rect+ellipse only, clamp 0..1 (#v17)
        long attachA, attachB;      // arrow only: note/shape id or 0 (none)
    }
    /** #v14: objects in layer order (shapes in seq order, then arrows in seq order). History lock guards all. */
    private final List<Obj> objects = new ArrayList<>();
    private final HashMap<Long, Obj> objById = new HashMap<>();
    /** #v14: object add idempotency: client cid -> object id (a retried add never duplicates an object). */
    private final HashMap<String, Long> objCidToId = new HashMap<>();

    /** #v12: WebSink.notesChanged() throttle — own monitor, never taken while holding the history lock. */
    private final Object notesSinkLock = new Object();
    private long notesSinkMs = 0L;              // time of the last notesChanged() call
    private boolean notesSinkPending = false;   // a change was coalesced away and still has to fire
    private boolean objectsSinkPending = false; // #v14: same, for WebSink.objectsChanged()

    // ---- #v13 persistence state: saveLock guards the debounce/ceiling timers, saveIO serializes disk I/O ----
    private final Object saveLock = new Object();
    private final Object saveIO = new Object();
    private boolean saveDirty = false;          // mutation since the last successful flush
    private boolean saveUrgent = false;         // saveAsync(): flush now, skip the debounce
    private long saveGen = 0L;                  // bumped by every mutation (saveNow never clears newer dirt)
    private long saveFirstDirtyMs = 0L;         // first dirty moment (ceiling anchor)
    private long saveLastMutMs = 0L;            // last mutation (debounce anchor)
    private volatile Thread saveThread;

    /** Persistence off: the board lives in memory only (old 2-arg call sites, tests). */
    public BoardServer(int port, HtmlSource html) {
        this(port, html, null);
    }

    /**
     * #v13: with a board directory the board is loaded from board.json in start() (before bind, so
     * the first snapshot already carries it) and saved back debounced from one daemon thread.
     * boardDir == null keeps the plain in-memory behaviour.
     */
    public BoardServer(int port, HtmlSource html, File boardDir) {
        this.port = port;
        this.html = html;
        this.boardDir = boardDir;
        ensureBoardDirs();                      // board/, assets/, tmp/ (assets+tmp reserved for #21)
    }

    public int start() {
        // #v13: restore the board BEFORE bind, so the very first snapshot already contains it
        if (boardDir != null) {
            ensureBoardDirs();
            try {
                loadBoard(boardDir);
            } catch (Throwable t) {
                Log.w(TAG, "LOAD_FAIL " + t);       // corrupt/missing board: never crash, start empty
            }
        }
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port), 16);
        } catch (Throwable t) {
            Log.w(TAG, "SERVER_FAIL port=" + port + " " + t);
            return -1;
        }
        running = true;
        startSaveThread();                              // #v13: single daemon writer for board.json
        Thread accept = new Thread(this::acceptLoop, "board-accept");
        accept.setDaemon(true);
        accept.start();
        // #v10: orphan sweep for live web strokes that never got their 'e'
        Thread sweep = new Thread(this::sweepLoop, "board-sweep");
        sweep.setDaemon(true);
        sweep.start();
        // #v11: cursor presence sweep (expires remote cursors after 2 s and broadcasts "gone")
        Thread curSweep = new Thread(this::cursorSweepLoop, "board-cursweep");
        curSweep.setDaemon(true);
        curSweep.start();
        Log.i(TAG, "SERVER_UP port=" + port);
        return port;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                Thread t = new Thread(() -> handle(s), "board-client");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (running) Log.w(TAG, "SERVER_ACCEPT " + t);
            }
        }
    }

    /** #v10: HTTP/1.1 keep-alive loop for non-SSE requests; SSE sockets are handed off to handleStream. */
    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(KEEPALIVE_MS);      // idle keep-alive socket times out after 15 s
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            OutputStream o = s.getOutputStream();
            while (running) {
                String request = in.readLine();
                if (request == null) break;                 // EOF: peer closed
                if (request.isEmpty()) continue;            // tolerate stray CRLF between requests
                String[] parts = request.split(" ");
                String path = parts.length >= 2 ? parts[1] : "/";
                boolean http11 = parts.length >= 3 && "HTTP/1.1".equalsIgnoreCase(parts[2]);
                int contentLength = 0;
                boolean connKeep = false, connClose = false;
                String lastEventId = null;
                String h; int guard = 0;
                while ((h = in.readLine()) != null && !h.isEmpty() && guard++ < 100) {
                    if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                        try { contentLength = Integer.parseInt(h.substring(15).trim()); } catch (Throwable ignore) { }
                    } else if (h.regionMatches(true, 0, "Connection:", 0, 11)) {
                        String v = h.substring(11).toLowerCase(Locale.US);
                        if (v.contains("keep-alive")) connKeep = true;
                        if (v.contains("close")) connClose = true;
                    } else if (h.regionMatches(true, 0, "Last-Event-ID:", 0, 14)) {
                        lastEventId = h.substring(14).trim();   // #v10: SSE replay cursor
                    }
                }
                boolean keepAlive = (http11 || connKeep) && !connClose;

                if (path.startsWith("/stream")) {
                    handleStream(s, lastEventId);           // SSE owns the socket from here on
                    return;
                }

                // #v12: read-only note list for the tablet (WebSink.notesChanged -> one refetch);
                // checked before the POST dispatch below, which matches "/api/note" by prefix.
                if (path.startsWith("/api/notes")) {
                    writeResponse(o, 200, "OK", "application/json",
                            notesJson().getBytes(StandardCharsets.UTF_8), keepAlive, "no-store");
                    if (!keepAlive) break;
                    continue;
                }

                // #v14: read-only object list for the tablet (WebSink.objectsChanged -> one refetch).
                // MUST sit before the POST prefix block: "/api/obj" would swallow "/api/objects"
                // (design-select-move §0.5.1). Never consumes a seq.
                if (path.startsWith("/api/objects")) {
                    writeResponse(o, 200, "OK", "application/json",
                            objectsJson().getBytes(StandardCharsets.UTF_8), keepAlive, "no-store");
                    if (!keepAlive) break;
                    continue;
                }

                // #v15-fix: read-only stroke list for the tablet — after an app restart the persisted
                // ink (board.json) must show up on the tablet too, not only in the browser snapshot.
                if (path.startsWith("/api/strokes")) {
                    writeResponse(o, 200, "OK", "application/json",
                            strokesJson().getBytes(StandardCharsets.UTF_8), keepAlive, "no-store");
                    if (!keepAlive) break;
                    continue;
                }

                // #24/#25: web strokes arrive as JSON POSTs (world coords); /api/del erases strokes
                // #v11: /api/cur posts ephemeral cursor presence (never stored, never replayed)
                // #v12: /api/note posts persistent sticky-note ops (add/set/del)
                // #v14: /api/obj posts persistent object ops (move/set/add/z)
                if (path.startsWith("/api/stroke") || path.startsWith("/api/del")
                        || path.startsWith("/api/ev") || path.startsWith("/api/cur")
                        || path.startsWith("/api/note") || path.startsWith("/api/obj")) {
                    boolean ev = path.startsWith("/api/ev");
                    boolean del = path.startsWith("/api/del");
                    boolean curReq = path.startsWith("/api/cur");
                    boolean noteReq = path.startsWith("/api/note");
                    boolean objReq = path.startsWith("/api/obj");
                    int bodyCap = curReq ? MAX_CUR_BODY
                            : (objReq ? MAX_OBJ_BODY
                            : (noteReq ? MAX_NOTE_BODY : (del ? MAX_DEL_BODY : MAX_BODY)));
                    if (!del && contentLength > bodyCap) {           // #v10: body cap -> 413 (/api/cur: 1 KB, /api/note: 4 KB); /api/del still clamps
                        sendError(o, 413, "Payload Too Large", "too_large");
                        break;                                       // error responses are Connection: close
                    }
                    int cap = bodyCap;
                    if (contentLength > cap) contentLength = cap;     // only /api/del can reach this (still clamps)
                    if (contentLength < 0) contentLength = 0;
                    char[] buf = new char[contentLength];
                    int got = 0;
                    while (got < contentLength) {
                        int n = in.read(buf, got, contentLength - got);   // ISO_8859_1: 1 char == 1 byte
                        if (n < 0) break;
                        got += n;
                    }
                    String payload = new String(buf, 0, got);

                    // #v10: per-uid (cid when uid missing, IP when both missing) sliding-window rate limit.
                    // #v11: cursors get their own bucket ("cur:") so ~14 Hz presence never eats the
                    // stroke budget of the same uid (both would otherwise share 30 req/s -> 429 on ink).
                    String rk = rateKey(s, payload);
                    if (!allowRate(curReq ? "cur:" + rk : rk)) {
                        sendError(o, 429, "Too Many Requests", "rate_limited");
                        break;
                    }
                    JSONObject jo = null;
                    try { jo = new JSONObject(payload); } catch (Throwable ignore) { }

                    int status = 200;
                    String statusText = "OK";
                    String ct = (ev || curReq || noteReq || objReq) ? "application/json" : "text/plain";
                    String respBody;
                    if (curReq) {                                    // #v11: ephemeral, dispatched first
                        if (jo == null) { sendError(o, 400, "Bad Request", "bad_json"); break; }
                        acceptCur(payload);                           // never takes the history lock
                        respBody = "{\"ok\":true}";
                    } else if (objReq) {                             // #v14: object layer, persistent
                        if (jo == null) { sendError(o, 400, "Bad Request", "bad_json"); break; }
                        ObjResult or = acceptObj(payload);
                        if (or.status != 200) {
                            sendError(o, or.status,
                                    or.status == 507 ? "Insufficient Storage" : "Bad Request", or.body);
                            break;
                        }
                        respBody = or.body;
                    } else if (noteReq) {                            // #v12: sticky notes, persistent
                        if (jo == null) { sendError(o, 400, "Bad Request", "bad_json"); break; }
                        respBody = acceptNote(payload);               // null -> note table full (507)
                        if (respBody == null) {
                            sendError(o, 507, "Insufficient Storage", "notes_full");
                            break;
                        }
                    } else if (ev) {
                        if (jo == null) { sendError(o, 400, "Bad Request", "bad_json"); break; }
                        JSONArray pts = jo.optJSONArray("pts");
                        if (pts != null && pts.length() > MAX_EV_PTS) {   // #v10: max 128 points per batch
                            sendError(o, 400, "Bad Request", "too_many_pts");
                            break;
                        }
                        long id = acceptEv(payload);                      // -1 = start refused by memory cap
                        if (id < 0) { sendError(o, 507, "Insufficient Storage", "board_full"); break; }
                        respBody = id > 0 ? "{\"ok\":true,\"id\":" + id + "}" : "{\"ok\":true}";
                    } else if (del) {
                        respBody = acceptDel(payload) ? "ok" : "no";
                    } else {
                        if (jo != null && isBoardFull()) {                // #v10: board memory cap -> 507
                            JSONArray p = jo.optJSONArray("pts");
                            if (p != null && p.length() >= 2) {
                                sendError(o, 507, "Insufficient Storage", "board_full");
                                break;
                            }
                        }
                        boolean ok = acceptWebStroke(payload);
                        if (!ok && jo != null && isBoardFull()) {         // lost the race against the cap
                            JSONArray p = jo.optJSONArray("pts");
                            if (p != null && p.length() >= 2) {
                                sendError(o, 507, "Insufficient Storage", "board_full");
                                break;
                            }
                        }
                        respBody = ok ? "ok" : "no";
                    }
                    writeResponse(o, status, statusText, ct, respBody, keepAlive);
                    if (!keepAlive) break;
                    continue;
                }

                byte[] body = html.html().getBytes(StandardCharsets.UTF_8);
                writeResponse(o, 200, "OK", "text/html; charset=utf-8", body, keepAlive, "no-store");
                if (!keepAlive) break;
            }
            try { s.close(); } catch (Throwable ignore) { }
        } catch (Throwable t) {
            try { s.close(); } catch (Throwable ignore) { }      // EOF/timeout/IO error closes the socket
        }
    }

    /**
     * #v10: SSE handshake. Registers the client queue before computing the snapshot boundary so no
     * frame can be lost between snapshot/replay and live; the writer then skips everything <= boundary.
     */
    private void handleStream(Socket s, String lastEventIdHeader) {
        SseClient c = new SseClient(s);
        try {
            OutputStream o = s.getOutputStream();
            boolean rejected;
            synchronized (history) {
                rejected = clients.size() >= MAX_CLIENTS;             // #v10: max 20 SSE clients -> 503
                if (!rejected) clients.add(c);
            }
            if (rejected) {
                sendError(o, 503, "Service Unavailable", "too_many_clients");
                s.close();
                Log.i(TAG, "SSE_REJECT clients=" + clients.size());
                return;
            }
            long lastId = -1;
            if (lastEventIdHeader != null) {
                try { lastId = Long.parseLong(lastEventIdHeader.trim()); } catch (Throwable ignore) { lastId = -1; }
            }
            ArrayList<String> out = new ArrayList<>();
            long boundary;
            long snapLen = 0;
            boolean replay;
            synchronized (history) {
                replay = lastId >= 0 && !ring.isEmpty() && lastId >= ring.peekFirst().seq && lastId <= seq;
                if (replay) {
                    // #v10: Last-Event-ID still covered by the ring -> replay only newer chunks, no snapshot
                    boundary = lastId;
                    for (RingEntry e : ring) {
                        if (e.seq > lastId) {
                            out.add(e.chunk);
                            snapLen += e.chunk.length();
                            if (e.seq > boundary) boundary = e.seq;
                        }
                    }
                } else {
                    // #v10: full snapshot, built incrementally in ~32 KB chunks with its own seq numbers
                    boundary = buildSnapshotLocked(out, SNAP_CHUNK);
                    for (String chunk : out) snapLen += chunk.length();
                }
            }
            // SSE prelude: headers + retry + UI version
            StringBuilder head = new StringBuilder(256);
            head.append("HTTP/1.1 200 OK\r\n")
                    .append("Content-Type: text/event-stream; charset=utf-8\r\n")
                    .append("Cache-Control: no-cache\r\n")
                    .append("Connection: keep-alive\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n\r\n")
                    .append("retry: 1000\n\n")
                    .append("data: {\"t\":\"ver\",\"v\":\"").append(UI_VERSION).append("\"}\n\n");
            o.write(head.toString().getBytes(StandardCharsets.UTF_8));
            // #v10: write + flush snapshot/replay in ~32 KB batches instead of one huge string
            for (String chunk : out) {
                o.write(chunk.getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
            String vj = viewJson;                                // #16: replay camera frame after snapshot
            if (vj != null) {
                o.write(("data: " + vj + "\n\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
            c.skipUpTo = boundary;
            Thread t = new Thread(() -> clientWriterLoop(c), "board-sse");
            t.setDaemon(true);
            c.thread = t;
            t.start();
            Log.i(TAG, "SSE_OPEN clients=" + clients.size() + " snapshot=" + snapLen + "B replay=" + replay);
        } catch (Throwable t) {
            dropClient(c);
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /**
     * #v10: one daemon writer per SSE client. On poll timeout (15 s) it writes a keepalive ping,
     * which also detects dead sockets. Persistent chunks carry "id: N"; those <= skipUpTo are skipped.
     */
    private void clientWriterLoop(SseClient c) {
        try {
            OutputStream o = c.sock.getOutputStream();
            while (running && !c.dead) {
                String chunk = c.q.poll(KEEPALIVE_MS, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    o.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    o.flush();
                    continue;
                }
                if (c.dead) break;
                long s = chunkSeq(chunk);
                if (s > 0 && s <= c.skipUpTo) continue;          // already covered by snapshot/replay
                o.write(chunk.getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
        } catch (Throwable t) {
            // dead socket: cleanup in finally
        } finally {
            dropClient(c);
        }
    }

    private void dropClient(SseClient c) {
        c.dead = true;
        if (clients.remove(c)) Log.i(TAG, "SSE_DROP clients=" + clients.size());
        try { c.sock.close(); } catch (Throwable ignore) { }
    }

    /** Parses the seq from a persistent chunk ("id: N\ndata: ..."); -1 when absent (ephemeral). */
    private static long chunkSeq(String chunk) {
        if (!chunk.startsWith("id: ")) return -1;
        int nl = chunk.indexOf('\n');
        if (nl <= 4) return -1;
        try { return Long.parseLong(chunk.substring(4, nl)); } catch (Throwable ignore) { return -1; }
    }

    /**
     * #v10: fan-out of a persistent frame chunk (already framed as "id: N\ndata: ...\n\n").
     * Ephemeral frames are dropped for clients whose queue is >50% full; a persistent frame that
     * cannot be offered closes that client (the frame stays in the ring, so reconnect resyncs).
     * Caller holds the history lock for persistent frames.
     */
    private void broadcast(String chunk, boolean persistent) {
        for (SseClient c : clients) {
            if (c.dead) continue;
            if (!persistent && c.q.size() > CLIENT_Q / 2) continue;
            if (!c.q.offer(chunk)) {
                long n = dropped.incrementAndGet();
                if (n % 50 == 1) Log.w(TAG, "STREAM_DROP dropped=" + n + " clients=" + clients.size());
                if (persistent) dropClient(c);
            }
        }
    }

    /** #v10: ephemeral frame (view/ver/cursor): no seq, not in the ring, dropped when a client lags. */
    private void broadcastEphemeral(String json) {
        String chunk = "data: " + json + "\n\n";
        for (SseClient c : clients) {
            if (c.dead) continue;
            if (c.q.size() > CLIENT_Q / 2) continue;
            if (!c.q.offer(chunk)) {
                long n = dropped.incrementAndGet();
                if (n % 50 == 1) Log.w(TAG, "STREAM_DROP dropped=" + n + " clients=" + clients.size());
            }
        }
    }

    // ---- #v10 frame builders (caller holds the history lock; they read epoch and take seq explicitly) ----

    private String startJson(long s, long id, float x, float y, int color, float w, int pg,
                             String origin, String cid, String uid, float alpha, boolean hl,
                             boolean snap) {
        StringBuilder b = new StringBuilder(160);
        b.append("{\"t\":\"start\",\"seq\":").append(s)
                .append(",\"ep\":").append(epoch)
                .append(",\"id\":").append(id)
                .append(String.format(Locale.US, ",\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"%s\"",
                        x, y, color & 0xFFFFFF, w, pg, origin == null ? "t" : origin));
        if (cid != null && !cid.isEmpty()) b.append(",\"cid\":\"").append(cid).append('"');
        b.append(",\"uid\":\"").append(uid == null ? "" : uid).append('"');
        // #v12: translucent / highlighter strokes carry "a" (and "hl":1 + "tool":"hl" so either
        // viewer contract — design §3.2 or the "hl" flag — can render them); pen frames unchanged
        if (hl || alpha < 0.999f) {
            b.append(String.format(Locale.US, ",\"a\":%.2f", alpha));
            if (hl) b.append(",\"hl\":1,\"tool\":\"hl\"");
        }
        if (snap) b.append(",\"sn\":1");
        b.append('}');
        return b.toString();
    }

    private String ptJson(long s, long id, float x, float y, float pr) {
        return String.format(Locale.US,
                "{\"t\":\"pt\",\"seq\":%d,\"ep\":%d,\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"pr\":%.2f}",
                s, epoch, id, x, y, pr);
    }

    private String endJson(long s, long id) {
        return String.format(Locale.US, "{\"t\":\"end\",\"seq\":%d,\"ep\":%d,\"id\":%d}", s, epoch, id);
    }

    /**
     * #v10: records the persistent chunk in the ring and fans it out. Caller holds the history lock
     * and has already assigned {@code s} (the chunk's seq) and built the JSON with it.
     */
    private void pushLocked(long s, String json) {
        String chunk = "id: " + s + "\ndata: " + json + "\n\n";
        ring.addLast(new RingEntry(s, chunk));
        while (ring.size() > RING_MAX) ring.removeFirst();
        broadcast(chunk, true);
    }

    public synchronized long strokeStart(float x, float y, int color, float width, int page) {
        return strokeStart(x, y, color, width, page, 1f, false);
    }

    /**
     * #v16: tablet-drawn strokes can be highlighters too. Stores alpha (clamped 0.15..1) and the
     * highlighter flag on the Stroke and emits the start frame through the same startJson as web
     * strokes, so the live SSE start frame, the snapshot, /api/strokes and board.json all carry
     * a/hl (plus tool:"hl" for highlighters) for tablet ink exactly as they do for web ink.
     */
    public synchronized long strokeStart(float x, float y, int color, float width, int page,
                                         float alpha, boolean hl) {
        long s;
        synchronized (history) {
            strokeId++;
            Stroke st = new Stroke();
            st.id = strokeId; st.color = color; st.width = width; st.page = page;
            st.alpha = clampAlpha(alpha);
            st.highlighter = hl;
            st.pts.add(new float[]{x, y, 0f});
            history.add(st);
            cur = st;
            trimHistoryLocked();
            s = ++seq;
            pushLocked(s, startJson(s, strokeId, x, y, color, width, page, "t", null, "",
                    st.alpha, st.highlighter, false));
        }
        return strokeId;
    }

    public synchronized void strokePoint(float x, float y, float pressure) {
        Stroke st = cur;
        synchronized (history) {
            if (st != null) {
                st.pts.add(new float[]{x, y, pressure});
                historyPoints++;
            }
            long s = ++seq;
            pushLocked(s, ptJson(s, strokeId, x, y, pressure));
        }
    }

    public synchronized void strokeEnd() {
        synchronized (history) {
            cur = null;
            long s = ++seq;
            pushLocked(s, endJson(s, strokeId));
        }
        scheduleFlush();                                // #v13: pen-up ends a stroke -> debounced save
        if (strokeId % 10 == 0) {
            Log.i(TAG, "STREAM strokes=" + strokeId + " clients=" + clients.size()
                    + " dropped=" + dropped.get() + " history=" + history.size() + " pts=" + historyPoints);
        }
    }

    /** Drops the oldest strokes when the history grows past the budget. */
    private void trimHistoryLocked() {
        while (historyPoints > MAX_POINTS && history.size() > 1) {
            Stroke old = history.remove(0);
            historyPoints -= old.pts.size();
        }
    }

    /**
     * #v10: builds the full-state snapshot incrementally as SSE frames, emitting a new chunk every
     * ~chunkBytes so the caller can write/flush in pieces. Consumes seq for the snapshot frames
     * (the caller's boundary is the returned seq). Caller holds the history lock.
     */
    private long buildSnapshotLocked(List<String> out, int chunkBytes) {
        StringBuilder sb = new StringBuilder(chunkBytes + 512);
        // #v12: notes first, as op:"add" frames with "sn":1, then strokes (design §2.3). Renderers
        // draw notes below ink either way; emitting them first keeps the frame order stable.
        // Every snapshot frame takes a fresh seq (the caller's boundary = the last one consumed);
        // notes keep their own creation seq in Note.seq and stay in insertion (== seq) order.
        for (Note n : notes) {
            long ns = ++seq;
            sb.append("id: ").append(ns).append("\ndata: ")
                    .append(noteJson(ns, "add", n, true, null))
                    .append("\n\n");
            if (sb.length() >= chunkBytes) { out.add(sb.toString()); sb.setLength(0); }
        }
        // #v14: then objects — shapes, then arrows, each in seq order — after the notes (so an arrow
        // can resolve its attach on the first draw) and before the strokes (design §8.1).
        for (Obj o : objectsLayerOrderLocked()) {
            long os = ++seq;
            sb.append("id: ").append(os).append("\ndata: ")
                    .append(objJson(os, "add", o, true, null))
                    .append("\n\n");
            if (sb.length() >= chunkBytes) { out.add(sb.toString()); sb.setLength(0); }
        }
        for (Stroke st : history) {
            if (st.pts.isEmpty()) continue;
            float[] p0 = st.pts.get(0);
            long s = ++seq;
            sb.append("id: ").append(s).append("\ndata: ")
                    .append(startJson(s, st.id, p0[0], p0[1], st.color, st.width, st.page, st.origin, null,
                            st.uid, st.alpha, st.highlighter, true))
                    .append("\n\n");
            if (sb.length() >= chunkBytes) { out.add(sb.toString()); sb.setLength(0); }
            for (int i = 1; i < st.pts.size(); i++) {
                float[] p = st.pts.get(i);
                long ps = ++seq;
                sb.append("id: ").append(ps).append("\ndata: ")
                        .append(ptJson(ps, st.id, p[0], p[1], p[2]))
                        .append("\n\n");
                if (sb.length() >= chunkBytes) { out.add(sb.toString()); sb.setLength(0); }
            }
            long es = ++seq;
            sb.append("id: ").append(es).append("\ndata: ")
                    .append(endJson(es, st.id)).append("\n\n");
            if (sb.length() >= chunkBytes) { out.add(sb.toString()); sb.setLength(0); }
        }
        if (sb.length() > 0) out.add(sb.toString());
        return seq;
    }

    /**
     * #v11: ephemeral cursor presence (/api/cur). Never takes the history lock, never assigns a seq,
     * never touches the ring, the snapshot or cidToId — a dropped cursor is invisible, a dropped
     * stroke is divergence. Returns false when the frame carries no usable uid (silently ignored).
     */
    private boolean acceptCur(String body) {
        try {
            JSONObject j = new JSONObject(body);
            String uid = sanitizeUid(j.optString("uid", ""));
            if (uid.isEmpty()) return false;                       // no identity -> nothing to track
            if (j.optInt("bye", 0) == 1) {                         // explicit leave (design 1.1): no coords needed
                boolean had;
                synchronized (curSeen) { had = curSeen.remove(uid) != null; }
                synchronized (curChip) { curChip.remove(uid); }
                if (had) broadcastEphemeral("{\"t\":\"cur\",\"uid\":\"" + uid + "\",\"gone\":1}");
                return had;
            }
            String name = sanitizeName(j.optString("n", ""));
            if (name.isEmpty()) name = "Guest";
            String tool = "laser".equals(j.optString("tool", "")) ? "laser" : "pen";   // whitelist
            float x = clampCoord(j.optDouble("x", 0.0));
            float y = clampCoord(j.optDouble("y", 0.0));
            String col = paletteHex(j.optString("c", ""));
            long now = System.currentTimeMillis();
            synchronized (curSeen) {
                if (!curSeen.containsKey(uid) && curSeen.size() >= 24) {   // capped: evict the stalest uid
                    String old = null; long oldT = Long.MAX_VALUE;
                    for (Map.Entry<String, Long> e : curSeen.entrySet()) {
                        if (e.getValue() < oldT) { oldT = e.getValue(); old = e.getKey(); }
                    }
                    if (old != null) curSeen.remove(old);
                }
                curSeen.put(uid, now);
            }
            broadcastEphemeral(String.format(Locale.US,
                    "{\"t\":\"cur\",\"uid\":\"%s\",\"n\":\"%s\",\"c\":\"%s\",\"x\":%.1f,\"y\":%.1f,\"tool\":\"%s\"}",
                    uid, name, col, x, y, tool));
            cursorToSink(uid, name, now);                          // throttled, name only (no coords)
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "CUR fail " + t);
            return false;
        }
    }

    /** #v11: pushes presence to the tablet (name only) on a name change or at most every 400 ms per uid. */
    private void cursorToSink(String uid, String name, long now) {
        boolean push;
        synchronized (curChip) {
            if (curChip.size() > 64) curChip.clear();
            CurChip s = curChip.get(uid);
            if (s == null) { s = new CurChip(); curChip.put(uid, s); }
            push = !name.equals(s.name) || now - s.ms >= CUR_CHIP_MS;
            if (push) { s.name = name; s.ms = now; }
        }
        if (!push) return;
        WebSink ws = webSink;
        if (ws != null) ws.cursor(name);
    }

    /** #v11: finite world coordinate clamped to [-500, 8000] (NaN/inf -> 0). */
    private static float clampCoord(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0f;
        if (v < -500.0) v = -500.0;
        if (v > 8000.0) v = 8000.0;
        return (float) v;
    }

    /** #v11: cursor display name: [A-Za-z0-9 _-] only, max 16 chars, trimmed. */
    private static String sanitizeName(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(16);
        for (int i = 0; i < s.length() && b.length() < 16; i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == ' ') {
                b.append(c);
            }
        }
        return b.toString().trim();
    }

    /** #v11: strict colour whitelist (the 5 toolbar palette hexes); anything else -> #111111. */
    private static String paletteHex(String s) {
        String c = s == null ? "" : s.trim().toUpperCase(Locale.US);
        if (!c.startsWith("#")) c = "#" + c;
        switch (c) {
            case "#111111": case "#D92B2B": case "#1B6EF3": case "#1E9E52": case "#E68A00":
                return c;
            default: return "#111111";
        }
    }

    // ---- #v12: sticky notes (design §2) ----

    /**
     * #v12: one persistent note frame (caller holds the history lock; reads epoch and takes seq
     * explicitly). {@code op} is "add" or "set"; {@code snap} marks a snapshot frame; {@code cid}
     * is echoed on the live add frame only (design §2.3), so the author tab can adopt its id.
     */
    private String noteJson(long s, String op, Note n, boolean snap, String cid) {
        StringBuilder b = new StringBuilder(160 + n.text.length());
        b.append("{\"t\":\"note\",\"seq\":").append(s)
                .append(",\"ep\":").append(epoch)
                .append(",\"op\":\"").append(op).append('"')
                .append(",\"id\":").append(n.id)
                .append(",\"uid\":\"").append(n.uid).append('"')       // uid is [A-Za-z0-9_-] only
                .append(",\"pg\":").append(n.pg);
        b.append(String.format(Locale.US, ",\"x\":%.1f,\"y\":%.1f,\"w\":%.1f,\"h\":%.1f,\"c\":\"%s\",\"text\":%s",
                n.x, n.y, n.w, n.h, n.color, jsonStr(n.text)));
        if (cid != null && !cid.isEmpty() && !snap) b.append(",\"cid\":\"").append(cid).append('"');
        if (snap) b.append(",\"sn\":1");
        b.append('}');
        return b.toString();
    }

    /**
     * #v12: GET /api/notes body — {"notes":[{id,uid,pg,seq,x,y,w,h,c,text},..]} in seq order.
     * The tablet refetches this once per notesChanged() call; read-only, never touches seq/ring.
     */
    private String notesJson() {
        StringBuilder b = new StringBuilder(256);
        b.append("{\"notes\":[");
        synchronized (history) {
            boolean first = true;
            for (Note n : notes) {
                if (!first) b.append(',');
                first = false;
                noteEntryJson(b, n);
            }
        }
        b.append("]}");
        return b.toString();
    }

    /** #v12/#v14: one note in GET /api/notes and in the "notes" array of GET /api/objects. */
    private static void noteEntryJson(StringBuilder b, Note n) {
        b.append("{\"id\":").append(n.id)
                .append(",\"uid\":\"").append(n.uid).append('"')     // uid is [A-Za-z0-9_-] only
                .append(",\"pg\":").append(n.pg)
                .append(",\"seq\":").append(n.seq);
        b.append(String.format(Locale.US, ",\"x\":%.1f,\"y\":%.1f,\"w\":%.1f,\"h\":%.1f,\"c\":\"%s\",\"text\":%s",
                n.x, n.y, n.w, n.h, n.color, jsonStr(n.text)));
        b.append('}');
    }

    /**
     * #v12: sticky-note ops (/api/note, design §2.2). Persistent like ink: every add/set/del burns
     * one seq, goes into the Last-Event-ID ring and is replayed in the snapshot (notes first):
     *   {"op":"add","uid":..,"cid","x","y","w","h","c","text"}  -> {"ok":true,"id":N}
     *   {"op":"set","uid":..,"id":N,"text"|"x"|"y"|"w"|"h"|"c"} -> {"ok":true}   (full "note" frame)
     *   {"op":"del","ids":[N,..]}                               -> {"ok":true}   ("notedel" frame)
     * "add" takes an empty text on purpose: the viewer opens the editor on a freshly created empty
     * note and sends the text with "set". The optional "cid" makes a retried "add" idempotent (the
     * same note is returned, never a duplicate) and is echoed on the live add frame so the author
     * tab can adopt its id; "set" also accepts a cid instead of an id (commit before the add echo).
     * No author check here: uid is asserted by the client and is not authentication.
     * Returns null when the note table is full (the caller answers 507).
     */
    private synchronized String acceptNote(String body) {
        try {
            JSONObject j = new JSONObject(utf8Body(body));
            String op = j.optString("op", "add");
            String uid = sanitizeUid(j.optString("uid", ""));
            if ("add".equals(op)) {
                String text = sanitizeNoteText(j.optString("text", ""));
                if (uid.isEmpty()) return "{\"ok\":false,\"err\":\"bad_note\"}";
                String cid = optCid(j);
                float x = clampCoord(j.optDouble("x", 0.0));
                float y = clampCoord(j.optDouble("y", 0.0));
                float w = clampF(j.optDouble("w", 240.0), 80.0, 1200.0, 240.0);   // design §2.7 geometry caps
                float h = clampF(j.optDouble("h", 120.0), 40.0, 2000.0, 120.0);
                String c = paletteHex(j.optString("c", "#111111"));
                int pg = j.optInt("pg", 0);
                long nid = 0L;
                int count = 0;
                boolean full = false, touched = false;
                synchronized (history) {
                    Note ex = null;
                    if (!cid.isEmpty()) {                                   // retried add: never a duplicate
                        Long prev = noteCidToId.get(cid);
                        if (prev != null) {
                            ex = noteById.get(prev);
                            if (ex == null) noteCidToId.remove(cid);        // mapped note was deleted
                        }
                    }
                    if (ex != null) {
                        nid = ex.id;
                        if (!text.isEmpty() && !text.equals(ex.text)) {     // text arrived with the retry
                            ex.text = text;
                            long s = ++seq;
                            pushLocked(s, noteJson(s, "set", ex, false, null));
                            touched = true;
                        }
                        count = notes.size();
                    } else if (notes.size() >= MAX_NOTES) {                  // #v12: 500-note cap -> 507
                        Log.w(TAG, "NOTE_FULL n=" + notes.size());
                        full = true;
                    } else {
                        Note n = new Note();
                        n.uid = uid;
                        n.pg = pg;
                        n.x = x; n.y = y; n.w = w; n.h = h;
                        n.color = c;
                        n.text = text;                                      // empty text allowed: the editor
                        n.cid = cid;                                        // opens on an empty note, then sets
                        n.id = ++strokeId;                                  // shared object counter (ink + notes)
                        notes.add(n);
                        noteById.put(Long.valueOf(n.id), n);
                        if (!cid.isEmpty()) {
                            if (noteCidToId.size() > 1024) noteCidToId.clear();
                            noteCidToId.put(cid, Long.valueOf(n.id));
                        }
                        long s = ++seq;
                        n.seq = s;
                        pushLocked(s, noteJson(s, "add", n, false, cid));
                        nid = n.id;
                        count = notes.size();
                        touched = true;
                    }
                }
                if (full) return null;                                      // 507 notes_full
                if (touched) notesToSink();                                 // throttled, outside the lock
                if (touched) scheduleFlush();                               // #v13: a new/updated note is persisted
                Log.i(TAG, "NOTE_ADD id=" + nid + " uid=" + uid + " len=" + text.length() + " notes=" + count);
                return "{\"ok\":true,\"id\":" + nid + "}";
            }
            if ("set".equals(op)) {
                long id = j.optLong("id", 0L);
                String cid = optCid(j);
                if (id <= 0L && !cid.isEmpty()) {                           // committed before the add echo
                    synchronized (history) {
                        Long m = noteCidToId.get(cid);
                        if (m != null) id = m.longValue();
                    }
                    if (id <= 0L) return "{\"ok\":true}";                   // the retried add carries the text
                }
                if (id <= 0L) return "{\"ok\":false,\"err\":\"bad_note\"}";
                boolean hasText = hasVal(j, "text");
                boolean hasX = hasVal(j, "x");
                boolean hasY = hasVal(j, "y");
                boolean hasW = hasVal(j, "w");
                boolean hasH = hasVal(j, "h");
                boolean hasC = hasVal(j, "c");
                if (!hasText && !hasX && !hasY && !hasW && !hasH && !hasC)
                    return "{\"ok\":false,\"err\":\"bad_note\"}";
                String text = hasText ? sanitizeNoteText(j.optString("text", "")) : null;
                float nx = clampCoord(j.optDouble("x", 0.0));
                float ny = clampCoord(j.optDouble("y", 0.0));
                float nw = clampF(j.optDouble("w", 240.0), 80.0, 1200.0, 240.0);
                float nh = clampF(j.optDouble("h", 120.0), 40.0, 2000.0, 120.0);
                String nc = hasC ? paletteHex(j.optString("c", "#111111")) : null;
                boolean changed = false;
                int count;
                synchronized (history) {
                    Note n = noteById.get(Long.valueOf(id));
                    if (n == null) return "{\"ok\":true}";                  // unknown / deleted: silent
                    if (hasText && !text.equals(n.text)) { n.text = text; changed = true; }
                    if (hasX && nx != n.x) { n.x = nx; changed = true; }
                    if (hasY && ny != n.y) { n.y = ny; changed = true; }
                    if (hasW && nw != n.w) { n.w = nw; changed = true; }
                    if (hasH && nh != n.h) { n.h = nh; changed = true; }
                    if (hasC && !nc.equals(n.color)) { n.color = nc; changed = true; }
                    count = notes.size();
                    if (changed) {                                         // identical retry: no frame, no seq
                        long s = ++seq;
                        pushLocked(s, noteJson(s, "set", n, false, null));
                        arrowFixForLocked(n.id);                       // #v14: attached arrows follow the new bbox
                    }
                }
                if (!changed) return "{\"ok\":true}";
                notesToSink();
                scheduleFlush();                                            // #v13: note set is persisted
                Log.i(TAG, "NOTE_SET id=" + id + " uid=" + uid + " notes=" + count);
                return "{\"ok\":true}";
            }
            if ("del".equals(op)) {
                JSONArray ids = j.optJSONArray("ids");
                if (ids == null || ids.length() == 0) return "{\"ok\":false,\"err\":\"bad_note\"}";
                HashSet<Long> kill = new HashSet<>();
                for (int i = 0; i < ids.length(); i++) kill.add(Long.valueOf(ids.optLong(i)));
                StringBuilder out = new StringBuilder();
                int count;
                synchronized (history) {
                    for (int i = notes.size() - 1; i >= 0; i--) {
                        Note n = notes.get(i);
                        if (kill.contains(Long.valueOf(n.id))) {
                            notes.remove(i);
                            noteById.remove(Long.valueOf(n.id));
                            if (!n.cid.isEmpty()) noteCidToId.remove(n.cid);   // a later add with this cid is new
                            if (out.length() > 0) out.append(',');
                            out.append(n.id);
                        }
                    }
                    count = notes.size();
                    if (out.length() > 0) {
                        long s = ++seq;
                        pushLocked(s, String.format(Locale.US,
                                "{\"t\":\"notedel\",\"seq\":%d,\"ep\":%d,\"uid\":\"%s\",\"ids\":[%s]}",
                                s, epoch, uid, out));
                    }
                }
                if (out.length() == 0) return "{\"ok\":true}";              // unknown ids: ignored, no frame
                notesToSink();
                scheduleFlush();                                            // #v13: note del is persisted
                Log.i(TAG, "NOTE_DEL ids=" + out + " uid=" + uid + " notes=" + count);
                return "{\"ok\":true}";
            }
            return "{\"ok\":false,\"err\":\"bad_note\"}";
        } catch (Throwable t) {
            Log.w(TAG, "NOTE fail " + t);
            return "{\"ok\":false,\"err\":\"bad_note\"}";
        }
    }

    /** #v12: true when the key is present and not JSON null. */
    private static boolean hasVal(JSONObject j, String k) {
        Object o = j.opt(k);
        return o != null && o != JSONObject.NULL;
    }

    /** #v12: optional client id (note add idempotency key): [A-Za-z0-9_:-.] only, max 64 chars. */
    private static String optCid(JSONObject j) {
        String s = j.optString("cid", "");
        if (s == null || s.isEmpty()) return "";
        StringBuilder b = new StringBuilder(64);
        for (int i = 0; i < s.length() && b.length() < 64; i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == ':' || c == '.') {
                b.append(c);
            }
        }
        return b.toString();
    }

    // ---- #v14: object layer (design-select-move §1, §3, §4.4, §8) ----

    /** #v14: result of a /api/obj op — HTTP status + reply body (or the error code when status != 200). */
    private static final class ObjResult {
        final int status; final String body;
        ObjResult(int st, String b) { status = st; body = b; }
    }
    private static final ObjResult OBJ_BAD = new ObjResult(400, "bad_obj");
    private static final ObjResult OBJ_FULL = new ObjResult(507, "too_many_objects");
    private static ObjResult objOk(String body) { return new ObjResult(200, body); }

    /**
     * #v14: GET /api/objects body — {"seq":N,"notes":[...],"objects":[...]} (design §8.2). seq is the
     * broadcast seq at the moment the body was built (same lock), so a client can drop the objMoved
     * frames it already contains. Read-only: never takes a seq, never touches the ring. Notes and
     * objects are emitted in seq order. (Strokes are deliberately NOT in this body — the tablet
     * keeps ink in its own buffer and the design's wire contract has no strokes here.)
     */
    /** #v15-fix: read-only stroke list for the tablet (persisted ink must show after an app restart). */
    private String strokesJson() {
        StringBuilder b = new StringBuilder(1024);
        synchronized (history) {
            b.append("{\"seq\":").append(seq).append(",\"strokes\":[");
            boolean first = true;
            for (Stroke s : history) {
                if (s.pts.isEmpty()) continue;
                if (!first) b.append(',');
                first = false;
                b.append("{\"id\":").append(s.id).append(",\"pg\":").append(s.page)
                        .append(String.format(Locale.US, ",\"c\":\"#%06X\",\"w\":%.1f", s.color & 0xFFFFFF, s.width));
                if (s.highlighter || s.alpha < 0.999f) {
                    b.append(String.format(Locale.US, ",\"a\":%.2f,\"hl\":%d", s.alpha, s.highlighter ? 1 : 0));
                }
                b.append(",\"pts\":[");
                for (int i = 0; i < s.pts.size(); i++) {
                    float[] p = s.pts.get(i);
                    if (i > 0) b.append(',');
                    b.append(String.format(Locale.US, "%.1f,%.1f", p[0], p[1]));
                }
                b.append("]}");
            }
            b.append("]}");
        }
        return b.toString();
    }

    private String objectsJson() {
        StringBuilder b = new StringBuilder(512);
        synchronized (history) {
            b.append("{\"seq\":").append(seq).append(",\"notes\":[");
            ArrayList<Note> ns = new ArrayList<>(notes);
            Collections.sort(ns, new Comparator<Note>() {
                @Override public int compare(Note x, Note y) { return Long.compare(x.seq, y.seq); }
            });
            boolean first = true;
            for (Note n : ns) {
                if (!first) b.append(',');
                first = false;
                noteEntryJson(b, n);
            }
            b.append("],\"objects\":[");
            ArrayList<Obj> os = new ArrayList<>(objects);
            Collections.sort(os, new Comparator<Obj>() {
                @Override public int compare(Obj x, Obj y) { return Long.compare(x.seq, y.seq); }
            });
            first = true;
            for (Obj o : os) {
                if (!first) b.append(',');
                first = false;
                objEntryJson(b, o);
            }
            b.append("]}");
        }
        return b.toString();
    }

    /** #v14: objects in paint order — shapes (rect/ellipse/line) by seq, then arrows by seq (§1.5). */
    private ArrayList<Obj> objectsLayerOrderLocked() {
        ArrayList<Obj> shapes = new ArrayList<>(objects.size());
        ArrayList<Obj> arrows = new ArrayList<>();
        for (Obj o : objects) {
            if ("arrow".equals(o.k)) arrows.add(o);
            else shapes.add(o);
        }
        Comparator<Obj> bySeq = new Comparator<Obj>() {
            @Override public int compare(Obj x, Obj y) { return Long.compare(x.seq, y.seq); }
        };
        Collections.sort(shapes, bySeq);
        Collections.sort(arrows, bySeq);
        shapes.addAll(arrows);
        return shapes;
    }

    /**
     * #v14: geometry/style body of one object, shared by frames, GET /api/objects and board.json —
     * so every shape output carries the SAME fields (design §5, #v17): x,y,w,h,rev,c,bw,f
     * (line: rev 0/1, never f; rect/ellipse: rev always 0, f 0..1). Arrows: x1..y2, c, w (line
     * width), attach{a,b}.
     */
    private static void objGeomBody(StringBuilder b, Obj o) {
        if ("arrow".equals(o.k)) {
            b.append(",\"x1\":"); num(b, o.x1);
            b.append(",\"y1\":"); num(b, o.y1);
            b.append(",\"x2\":"); num(b, o.x2);
            b.append(",\"y2\":"); num(b, o.y2);
            b.append(",\"c\":\"").append(o.color).append('"');
            b.append(",\"w\":"); num(b, o.bw);
            b.append(",\"attach\":{\"a\":").append(o.attachA > 0L ? Long.toString(o.attachA) : "null")
                    .append(",\"b\":").append(o.attachB > 0L ? Long.toString(o.attachB) : "null").append('}');
        } else {
            boolean line = "line".equals(o.k);
            b.append(",\"x\":"); num(b, o.x);
            b.append(",\"y\":"); num(b, o.y);
            b.append(",\"w\":"); num(b, o.w);
            b.append(",\"h\":"); num(b, o.h);
            b.append(",\"rev\":").append(line ? (o.rev != 0 ? 1 : 0) : 0);   // #v17: rev is a line field
            b.append(",\"c\":\"").append(o.color).append('"');
            b.append(",\"bw\":"); num(b, o.bw);
            if (!line) b.append(String.format(Locale.US, ",\"f\":%.2f", o.f));   // line: no fill
        }
    }

    /**
     * #v14: one persistent obj frame (design §8.1). Caller holds the history lock and has already
     * taken {@code s}. {@code op} is "add" or "set"; {@code snap} marks a snapshot frame; {@code cid}
     * is echoed on the live add frame only (like notes).
     */
    private String objJson(long s, String op, Obj o, boolean snap, String cid) {
        StringBuilder b = new StringBuilder(192);
        b.append("{\"t\":\"obj\",\"seq\":").append(s)
                .append(",\"ep\":").append(epoch)
                .append(",\"op\":\"").append(op).append('"')
                .append(",\"k\":\"").append(o.k).append('"')
                .append(",\"id\":").append(o.id)
                .append(",\"uid\":\"").append(o.uid).append('"')          // uid is [A-Za-z0-9_-] only
                .append(",\"pg\":").append(o.pg);
        objGeomBody(b, o);
        if (cid != null && !cid.isEmpty() && !snap) b.append(",\"cid\":\"").append(cid).append('"');
        if (snap) b.append(",\"sn\":1");
        b.append('}');
        return b.toString();
    }

    /** #v14: one object in GET /api/objects and board.json (design §1.4 / §8.2). */
    private static void objEntryJson(StringBuilder b, Obj o) {
        b.append("{\"id\":").append(o.id)
                .append(",\"k\":\"").append(o.k).append('"')
                .append(",\"uid\":\"").append(o.uid).append('"')
                .append(",\"pg\":").append(o.pg)
                .append(",\"seq\":").append(o.seq);
        objGeomBody(b, o);
        b.append('}');
    }

    /** #v14: the single "obj move" frame (design §3.1 / §8.1); upd is omitted when no arrow changed. */
    private String objMoveJson(long s, ArrayList<Long> ids, float dx, float dy, String uid,
                               String cid, String upd) {
        StringBuilder b = new StringBuilder(160);
        b.append("{\"t\":\"obj\",\"seq\":").append(s)
                .append(",\"ep\":").append(epoch)
                .append(",\"op\":\"move\",\"ids\":[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) b.append(',');
            b.append(ids.get(i).longValue());
        }
        b.append("],\"dx\":"); num(b, dx);
        b.append(",\"dy\":"); num(b, dy);
        b.append(",\"uid\":\"").append(uid).append('"');
        if (cid != null && !cid.isEmpty()) b.append(",\"cid\":\"").append(cid).append('"');
        if (upd != null && upd.length() > 0) b.append(",\"upd\":[").append(upd).append(']');
        b.append('}');
        return b.toString();
    }

    /** #v14: the optional z frame (design §3.5). */
    private String objZJson(long s, long id, String z, String uid) {
        return "{\"t\":\"obj\",\"seq\":" + s + ",\"ep\":" + epoch + ",\"op\":\"z\",\"id\":" + id
                + ",\"z\":\"" + z + "\",\"uid\":\"" + uid + "\"}";
    }

    /** #v14: what an id refers to (1 = note, 2 = object, 3 = stroke, 0 = unknown). Caller holds history. */
    private int idKindLocked(long id) {
        if (noteById.containsKey(Long.valueOf(id))) return 1;
        if (objById.containsKey(Long.valueOf(id))) return 2;
        for (Stroke st : history) if (st.id == id) return 3;
        return 0;
    }

    /** #v14: true when {@code id} is an existing note or shape — the only legal arrow attach targets (§4.8). */
    private boolean isAttachTargetLocked(long id) {
        if (id <= 0L) return false;
        if (noteById.containsKey(Long.valueOf(id))) return true;
        Obj o = objById.get(Long.valueOf(id));
        return o != null && !"arrow".equals(o.k);
    }

    /** #v14: bbox {x,y,w,h} of an attach target (note or shape); null = dangling / stroke / arrow (§4.5). */
    private float[] bboxOfIdLocked(long id) {
        if (id <= 0L) return null;
        Note n = noteById.get(Long.valueOf(id));
        if (n != null) return new float[]{n.x, n.y, n.w, n.h};
        Obj o = objById.get(Long.valueOf(id));
        if (o != null && !"arrow".equals(o.k)) return new float[]{o.x, o.y, o.w, o.h};
        return null;
    }

    /**
     * #v14: design §4.4 edgePoint — border point of the bbox (bx,by,bw,bh) along centre -> (tx,ty),
     * ARROW_MARGIN outside. Line-for-line port of the reference JS.
     */
    private static float[] edgePoint(float bx, float by, float bw, float bh, float tx, float ty) {
        double cx = bx + bw / 2.0, cy = by + bh / 2.0;
        double dx = tx - cx, dy = ty - cy;
        if (Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6) return new float[]{(float) cx, (float) cy};
        double hw = bw / 2.0 + ARROW_MARGIN, hh = bh / 2.0 + ARROW_MARGIN;
        double k = Math.min(hw / Math.max(1e-6, Math.abs(dx)), hh / Math.max(1e-6, Math.abs(dy)));
        return new float[]{(float) (cx + dx * k), (float) (cy + dy * k)};
    }

    /**
     * #v14: design §4.4 arrowEnds — the reference JS ported line for line, rounded to 0.1 (r1).
     * Caller holds the history lock. Rule (c): a missing target is null, endpoints unchanged.
     */
    private float[] arrowEndsLocked(Obj a) {
        float[] A = bboxOfIdLocked(a.attachA);
        float[] B = bboxOfIdLocked(a.attachB);
        double x1 = a.x1, y1 = a.y1, x2 = a.x2, y2 = a.y2;
        double cAx = A != null ? A[0] + A[2] / 2.0 : x1;
        double cAy = A != null ? A[1] + A[3] / 2.0 : y1;
        double cBx = B != null ? B[0] + B[2] / 2.0 : x2;
        double cBy = B != null ? B[1] + B[3] / 2.0 : y2;
        if (A != null) {
            float[] p = edgePoint(A[0], A[1], A[2], A[3],
                    (float) (B != null ? cBx : x2), (float) (B != null ? cBy : y2));
            x1 = p[0]; y1 = p[1];
        }
        if (B != null) {
            float[] p = edgePoint(B[0], B[1], B[2], B[3],
                    (float) (A != null ? cAx : x1), (float) (A != null ? cAy : y1));
            x2 = p[0]; y2 = p[1];
        }
        return new float[]{r1((float) x1), r1((float) y1), r1((float) x2), r1((float) y2)};
    }

    /**
     * #v14: re-points every arrow attached to {@code targetId} after its bbox moved or resized
     * (design §3.1.6 / §3.3: same values the clients compute locally, no extra frames). Caller
     * holds the history lock.
     */
    private void arrowFixForLocked(long targetId) {
        for (Obj a : objects) {
            if (!"arrow".equals(a.k)) continue;
            if (a.attachA != targetId && a.attachB != targetId) continue;
            float[] e = arrowEndsLocked(a);
            a.x1 = e[0]; a.y1 = e[1]; a.x2 = e[2]; a.y2 = e[3];
        }
    }

    /** #v14: 0.1 world-unit rounding (design §4.4 r1); NaN/inf -> 0. */
    private static float r1(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return 0f;
        float r = Math.round(v * 10f) / 10f;
        return r == 0f ? 0f : r;
    }

    /** #v14: finite delta capped at ±MAX_MOVE (design §0.4); NaN/inf -> 0. */
    private static float clampMove(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0f;
        if (v > MAX_MOVE) v = MAX_MOVE;
        if (v < -MAX_MOVE) v = -MAX_MOVE;
        return (float) v;
    }

    /** #v14: truncate toward zero to 0.1 (keeps a clamped delta inside the box and wire-exact). */
    private static float trunc1(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return 0f;
        double r = v >= 0f ? Math.floor(v * 10.0) / 10.0 : Math.ceil(v * 10.0) / 10.0;
        return (float) r;
    }

    /**
     * #v14: shrinks one delta so [min,max]+delta stays inside the board box [-500,8000] (design
     * §3.1 rule 4: one delta for all ids, so clients stay exact). When the union already sticks
     * out of the box, only moves that make it worse are refused.
     */
    private static float fitDelta(float d, float min, float max) {
        float hi = 8000f - max, lo = -500f - min;
        d = Math.min(d, Math.max(0f, hi));
        d = Math.max(d, Math.min(0f, lo));
        return trunc1(d);
    }

    private static double segLen(float x1, float y1, float x2, float y2) {
        double dx = x2 - x1, dy = y2 - y1;
        return Math.sqrt(dx * dx + dy * dy);
    }

    /** #v14: one attach end from {"attach":{"a":ID|null,"b":ID|null}}; 0 when absent or null. */
    private static long parseAttachEnd(JSONObject j, String key) {
        JSONObject at = j.optJSONObject("attach");
        if (at == null || !hasVal(at, key)) return 0L;
        long v = at.optLong(key, 0L);
        return v > 0L ? v : 0L;
    }

    /**
     * #v14: POST /api/obj dispatch (design §3, §4.2, §5.1, §8.3).
     *   {"op":"move","uid":..,"ids":[..],"dx":..,"dy":..,"cid":..} -> {"ok":true,"n":N}
     *   {"op":"set","uid":..,"id":N,...geometry...}                 -> {"ok":true}
     *   {"op":"add","k":"rect"|"ellipse"|"line"|"arrow","uid":..,..} -> {"ok":true,"id":N}
     *   {"op":"z","uid":..,"id":N,"z":"front"|"back"}               -> {"ok":true}
     * No author check (last-writer-wins, same as /api/del and /api/note). An op that changes
     * nothing burns no seq and emits no frame (retry-safe).
     */
    private ObjResult acceptObj(String body) {
        try {
            JSONObject j = new JSONObject(utf8Body(body));
            String op = j.optString("op", "");
            if ("move".equals(op)) return objMove(j);
            if ("set".equals(op)) return objSet(j);
            if ("add".equals(op)) return objAdd(j);
            if ("z".equals(op)) return objZ(j);
            return OBJ_BAD;
        } catch (Throwable t) {
            Log.w(TAG, "OBJ fail " + t);
            return OBJ_BAD;
        }
    }

    /** #v14: {"op":"move"} — one frame, one seq, zero pt frames (design §3.1). */
    private ObjResult objMove(JSONObject j) {
        String uid = sanitizeUid(j.optString("uid", ""));
        if (uid.isEmpty()) return OBJ_BAD;                               // design §3.1 rule 1
        JSONArray idsA = j.optJSONArray("ids");
        if (idsA == null || idsA.length() < 1 || idsA.length() > MAX_MOVE_IDS) return OBJ_BAD;
        LinkedHashSet<Long> want = new LinkedHashSet<>();
        for (int i = 0; i < idsA.length(); i++) {
            long id = idsA.optLong(i, 0L);
            if (id > 0L) want.add(Long.valueOf(id));
        }
        if (want.isEmpty()) return OBJ_BAD;
        float dx = r1(clampMove(j.optDouble("dx", 0.0)));
        float dy = r1(clampMove(j.optDouble("dy", 0.0)));
        String cid = optCid(j);
        long s = 0L;
        ArrayList<Long> movedIds = new ArrayList<>();
        StringBuilder upd = new StringBuilder();
        boolean anyObj = false;
        synchronized (history) {
            HashMap<Long, Stroke> byId = new HashMap<>();
            for (Stroke st : history) {
                Long lid = Long.valueOf(st.id);
                if (want.contains(lid)) byId.put(lid, st);
            }
            ArrayList<Stroke> fs = new ArrayList<>();
            ArrayList<Note> fn = new ArrayList<>();
            ArrayList<Obj> fo = new ArrayList<>();
            for (Long lid : want) {                                     // request order, found only
                Stroke st = byId.get(lid);
                if (st != null) { fs.add(st); movedIds.add(lid); continue; }
                Note n = noteById.get(lid);
                if (n != null) { fn.add(n); movedIds.add(lid); continue; }
                Obj o = objById.get(lid);
                if (o != null) { fo.add(o); movedIds.add(lid); }
            }
            if (movedIds.isEmpty() || (dx == 0f && dy == 0f)) {
                return objOk("{\"ok\":true,\"n\":0}");                  // no seq, no frame
            }
            // union bbox of everything that moves -> shrink dx,dy uniformly into the board box
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (Stroke st : fs) {
                for (float[] p : st.pts) {
                    if (p[0] < minX) minX = p[0];
                    if (p[0] > maxX) maxX = p[0];
                    if (p[1] < minY) minY = p[1];
                    if (p[1] > maxY) maxY = p[1];
                }
            }
            for (Note n : fn) {
                if (n.x < minX) minX = n.x;
                if (n.x + n.w > maxX) maxX = n.x + n.w;
                if (n.y < minY) minY = n.y;
                if (n.y + n.h > maxY) maxY = n.y + n.h;
            }
            for (Obj o : fo) {
                if ("arrow".equals(o.k)) {
                    float ax = Math.min(o.x1, o.x2), bx = Math.max(o.x1, o.x2);
                    float ay = Math.min(o.y1, o.y2), by = Math.max(o.y1, o.y2);
                    if (ax < minX) minX = ax;
                    if (bx > maxX) maxX = bx;
                    if (ay < minY) minY = ay;
                    if (by > maxY) maxY = by;
                } else {
                    if (o.x < minX) minX = o.x;
                    if (o.x + o.w > maxX) maxX = o.x + o.w;
                    if (o.y < minY) minY = o.y;
                    if (o.y + o.h > maxY) maxY = o.y + o.h;
                }
            }
            dx = fitDelta(dx, minX, maxX);
            dy = fitDelta(dy, minY, maxY);
            if (dx == 0f && dy == 0f) return objOk("{\"ok\":true,\"n\":0}");
            // mutate in place
            for (Stroke st : fs) {
                for (float[] p : st.pts) { p[0] = r1(p[0] + dx); p[1] = r1(p[1] + dy); }
            }
            for (Note n : fn) { n.x = r1(n.x + dx); n.y = r1(n.y + dy); }
            for (Obj o : fo) {
                if ("arrow".equals(o.k)) {
                    o.x1 = r1(o.x1 + dx); o.y1 = r1(o.y1 + dy);
                    o.x2 = r1(o.x2 + dx); o.y2 = r1(o.y2 + dy);
                } else {
                    o.x = r1(o.x + dx); o.y = r1(o.y + dy);
                }
            }
            anyObj = !fn.isEmpty() || !fo.isEmpty();
            // arrow fix-up (design §3.1 rule 6): moved arrows + arrows attached to a moved object,
            // recomputed against the new bboxes and carried as "upd" in the same frame
            HashSet<Long> movedSet = new HashSet<>(movedIds);
            for (Obj o : objects) {
                if (!"arrow".equals(o.k)) continue;
                boolean inMoved = movedSet.contains(Long.valueOf(o.id));
                boolean hit = inMoved
                        || (o.attachA > 0L && movedSet.contains(Long.valueOf(o.attachA)))
                        || (o.attachB > 0L && movedSet.contains(Long.valueOf(o.attachB)));
                if (!hit) continue;
                // #v15: every moved arrow with a live attach reports its final endpoints in upd too,
                // even when re-snapping lands exactly on the shifted value (the frame then carries
                // the authoritative endpoints for the whole selection, §3.1.6).
                boolean liveAttach = (o.attachA > 0L && bboxOfIdLocked(o.attachA) != null)
                        || (o.attachB > 0L && bboxOfIdLocked(o.attachB) != null);
                float[] e = arrowEndsLocked(o);
                boolean endsChanged = Math.abs(e[0] - o.x1) > 1e-4f || Math.abs(e[1] - o.y1) > 1e-4f
                        || Math.abs(e[2] - o.x2) > 1e-4f || Math.abs(e[3] - o.y2) > 1e-4f;
                if (endsChanged || (inMoved && liveAttach)) {
                    o.x1 = e[0]; o.y1 = e[1]; o.x2 = e[2]; o.y2 = e[3];
                    if (upd.length() > 0) upd.append(',');
                    upd.append("{\"id\":").append(o.id).append(",\"x1\":"); num(upd, o.x1);
                    upd.append(",\"y1\":"); num(upd, o.y1);
                    upd.append(",\"x2\":"); num(upd, o.x2);
                    upd.append(",\"y2\":"); num(upd, o.y2);
                    upd.append('}');
                }
            }
            s = ++seq;
            pushLocked(s, objMoveJson(s, movedIds, dx, dy, uid, cid, upd.toString()));
        }
        scheduleFlush();
        long[] arr = new long[movedIds.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = movedIds.get(i).longValue();
        WebSink ws = webSink;
        if (ws != null) {                                               // once per frame, outside the lock
            try { ws.objMoved(s, arr, dx, dy); } catch (Throwable t) { Log.w(TAG, "OBJ_SINK " + t); }
        }
        if (anyObj) objectsToSink();                                    // after objMoved (design §8.4)
        Log.i(TAG, "OBJ_MOVE seq=" + s + " n=" + arr.length + " dx=" + dx + " dy=" + dy + " uid=" + uid);
        return objOk("{\"ok\":true,\"n\":" + arr.length + "}");
    }

    /** #v14: {"op":"set"} — note -> the /api/note set path; rect/ellipse/line/arrow -> full obj set frame. */
    private ObjResult objSet(JSONObject j) {
        long id = j.optLong("id", 0L);
        if (id <= 0L) return OBJ_BAD;
        String uid = sanitizeUid(j.optString("uid", ""));
        int kind;
        synchronized (history) { kind = idKindLocked(id); }
        if (kind == 0) return objOk("{\"ok\":true}");                   // unknown / deleted: silent, no seq
        if (kind == 3) return OBJ_BAD;                                  // strokes are not resizable in v1
        if (kind == 1) {                                                // note -> delegate (design §3.3)
            JSONObject nj = new JSONObject();
            try {
                nj.put("op", "set");
                nj.put("uid", uid);
                nj.put("id", id);
                boolean any = false;
                String[] keys = {"x", "y", "w", "h", "c", "text"};
                for (String kk : keys) {
                    if (hasVal(j, kk)) { nj.put(kk, j.get(kk)); any = true; }
                }
                if (!any) return OBJ_BAD;
            } catch (Throwable t) {
                return OBJ_BAD;
            }
            // acceptNote is synchronized on this and takes the history lock itself: never call it
            // while holding history (lock order is always this -> history).
            String r = acceptNote(nj.toString());
            if (r == null) return objOk("{\"ok\":true}");
            if (r.startsWith("{\"ok\":false")) return OBJ_BAD;
            return objOk("{\"ok\":true}");
        }
        boolean changed = false;
        long s = 0L;
        String k = "";
        synchronized (history) {
            Obj o = objById.get(Long.valueOf(id));
            if (o == null) return objOk("{\"ok\":true}");
            k = o.k;
            if ("arrow".equals(k)) {
                float nx1 = hasVal(j, "x1") ? clampCoord(j.optDouble("x1", 0.0)) : o.x1;
                float ny1 = hasVal(j, "y1") ? clampCoord(j.optDouble("y1", 0.0)) : o.y1;
                float nx2 = hasVal(j, "x2") ? clampCoord(j.optDouble("x2", 0.0)) : o.x2;
                float ny2 = hasVal(j, "y2") ? clampCoord(j.optDouble("y2", 0.0)) : o.y2;
                float nbw = hasVal(j, "w") ? clampF(j.optDouble("w", o.bw), 1.0, 12.0, o.bw) : o.bw;
                String nc = hasVal(j, "c") ? paletteHex(j.optString("c", o.color)) : o.color;
                long na = o.attachA, nb = o.attachB;
                if (hasVal(j, "attach")) {
                    na = parseAttachEnd(j, "a");
                    nb = parseAttachEnd(j, "b");
                }
                // #v15: validate on every set, not only when "attach" is present: a target deleted
                // since the last touch leaves a dead id (§4.5) and this set must detach it cleanly.
                if (!isAttachTargetLocked(na)) na = 0L;                 // never inferred, validated (§3.3)
                if (!isAttachTargetLocked(nb)) nb = 0L;
                Obj t = new Obj();
                t.k = o.k; t.x1 = nx1; t.y1 = ny1; t.x2 = nx2; t.y2 = ny2;
                t.attachA = na; t.attachB = nb;
                float[] e = arrowEndsLocked(t);
                nx1 = e[0]; ny1 = e[1]; nx2 = e[2]; ny2 = e[3];
                if (segLen(nx1, ny1, nx2, ny2) < MIN_SHAPE) return OBJ_BAD;
                if (Math.abs(nx1 - o.x1) > 1e-4f || Math.abs(ny1 - o.y1) > 1e-4f
                        || Math.abs(nx2 - o.x2) > 1e-4f || Math.abs(ny2 - o.y2) > 1e-4f
                        || Math.abs(nbw - o.bw) > 1e-4f || !nc.equals(o.color)
                        || na != o.attachA || nb != o.attachB) changed = true;
                if (changed) {
                    o.x1 = nx1; o.y1 = ny1; o.x2 = nx2; o.y2 = ny2;
                    o.bw = nbw; o.color = nc; o.attachA = na; o.attachB = nb;
                    s = ++seq;
                    pushLocked(s, objJson(s, "set", o, false, null));
                }
            } else {
                boolean line = "line".equals(k);
                float nx = hasVal(j, "x") ? clampCoord(j.optDouble("x", 0.0)) : o.x;
                float ny = hasVal(j, "y") ? clampCoord(j.optDouble("y", 0.0)) : o.y;
                float nw, nh;
                if (line) {
                    nw = hasVal(j, "w") ? clampF(j.optDouble("w", o.w), 0.0, MAX_SHAPE_SIDE, o.w) : o.w;
                    nh = hasVal(j, "h") ? clampF(j.optDouble("h", o.h), 0.0, MAX_SHAPE_SIDE, o.h) : o.h;
                } else {
                    nw = hasVal(j, "w") ? clampF(j.optDouble("w", o.w), MIN_SHAPE, MAX_SHAPE_SIDE, o.w) : o.w;
                    nh = hasVal(j, "h") ? clampF(j.optDouble("h", o.h), MIN_SHAPE, MAX_SHAPE_SIDE, o.h) : o.h;
                }
                int nrev = (line && hasVal(j, "rev")) ? (j.optInt("rev", o.rev) != 0 ? 1 : 0) : o.rev;
                float nbw = hasVal(j, "bw") ? clampF(j.optDouble("bw", o.bw), 1.0, 12.0, o.bw) : o.bw;
                String nc = hasVal(j, "c") ? paletteHex(j.optString("c", o.color)) : o.color;
                // #v17: f is a rect/ellipse field (a line has no fill); rev is a line field (rect/ellipse
                // stay 0) — the other kind ignores the key instead of storing a meaningless value.
                float nf = (!line && hasVal(j, "f")) ? clampF(j.optDouble("f", o.f), 0.0, MAX_FILL, o.f) : o.f;
                if (!line) nrev = 0;
                if (line && segLen(0f, 0f, nw, nh) < MIN_SHAPE) return OBJ_BAD;
                if (Math.abs(nx - o.x) > 1e-4f || Math.abs(ny - o.y) > 1e-4f
                        || Math.abs(nw - o.w) > 1e-4f || Math.abs(nh - o.h) > 1e-4f
                        || nrev != o.rev || Math.abs(nbw - o.bw) > 1e-4f
                        || !nc.equals(o.color) || Math.abs(nf - o.f) > 1e-4f) changed = true;
                if (changed) {
                    o.x = nx; o.y = ny; o.w = nw; o.h = nh; o.rev = nrev;
                    o.bw = nbw; o.color = nc; o.f = nf;
                    s = ++seq;
                    pushLocked(s, objJson(s, "set", o, false, null));
                    arrowFixForLocked(o.id);                        // attached arrows, same seq (§3.3)
                }
            }
        }
        if (!changed) return objOk("{\"ok\":true}");                    // identical geometry: no seq, no frame
        scheduleFlush();
        objectsToSink();
        Log.i(TAG, "OBJ_SET id=" + id + " k=" + k + " uid=" + uid);
        return objOk("{\"ok\":true}");
    }

    /** #v14: {"op":"add"} — rect/ellipse/line/arrow (design §4.2, §5.1); 300-object cap -> 507. */
    private ObjResult objAdd(JSONObject j) {
        String uid = sanitizeUid(j.optString("uid", ""));
        if (uid.isEmpty()) return OBJ_BAD;
        String k = j.optString("k", "");
        if (!"rect".equals(k) && !"ellipse".equals(k) && !"line".equals(k) && !"arrow".equals(k))
            return OBJ_BAD;
        String cid = optCid(j);
        Obj o = new Obj();
        o.uid = uid;
        o.pg = j.optInt("pg", 0);
        o.k = k;
        o.color = paletteHex(j.optString("c", "#111111"));
        if ("arrow".equals(k)) {
            o.x1 = clampCoord(j.optDouble("x1", 0.0));
            o.y1 = clampCoord(j.optDouble("y1", 0.0));
            o.x2 = clampCoord(j.optDouble("x2", 0.0));
            o.y2 = clampCoord(j.optDouble("y2", 0.0));
            o.bw = clampF(j.optDouble("w", DEF_ARROW_W), 1.0, 12.0, DEF_ARROW_W);
            o.attachA = parseAttachEnd(j, "a");
            o.attachB = parseAttachEnd(j, "b");
        } else {
            o.x = clampCoord(j.optDouble("x", 0.0));
            o.y = clampCoord(j.optDouble("y", 0.0));
            if ("line".equals(k)) {
                o.w = clampF(j.optDouble("w", MIN_SHAPE), 0.0, MAX_SHAPE_SIDE, MIN_SHAPE);
                o.h = clampF(j.optDouble("h", 0.0), 0.0, MAX_SHAPE_SIDE, 0.0);
                o.rev = j.optInt("rev", 0) != 0 ? 1 : 0;
            } else {
                o.w = clampF(j.optDouble("w", MIN_SHAPE), MIN_SHAPE, MAX_SHAPE_SIDE, MIN_SHAPE);
                o.h = clampF(j.optDouble("h", MIN_SHAPE), MIN_SHAPE, MAX_SHAPE_SIDE, MIN_SHAPE);
            }
            o.bw = clampF(j.optDouble("bw", DEF_BORDER), 1.0, 12.0, DEF_BORDER);
            // #v17: f (fill alpha, default 0.15, clamp 0..1) is a rect/ellipse field only — a line
            // ignores it (Obj.f stays DEF_FILL and is never emitted for a line).
            if (!"line".equals(k)) o.f = clampF(j.optDouble("f", DEF_FILL), 0.0, MAX_FILL, DEF_FILL);
        }
        long id, s;
        synchronized (history) {
            if (!cid.isEmpty()) {                                       // retried add: never a duplicate
                Long prev = objCidToId.get(cid);
                if (prev != null) {
                    if (objById.containsKey(prev)) return objOk("{\"ok\":true,\"id\":" + prev.longValue() + "}");
                    objCidToId.remove(cid);
                }
            }
            if (objects.size() >= MAX_OBJECTS) {                        // design §4.8 / §8.5
                Log.w(TAG, "OBJ_FULL n=" + objects.size());
                return OBJ_FULL;
            }
            if ("arrow".equals(k)) {
                if (!isAttachTargetLocked(o.attachA)) o.attachA = 0L;
                if (!isAttachTargetLocked(o.attachB)) o.attachB = 0L;
                float[] e = arrowEndsLocked(o);
                o.x1 = e[0]; o.y1 = e[1]; o.x2 = e[2]; o.y2 = e[3];
                if (segLen(o.x1, o.y1, o.x2, o.y2) < MIN_SHAPE) return OBJ_BAD;
            } else if ("line".equals(k)) {
                if (segLen(0f, 0f, o.w, o.h) < MIN_SHAPE) return OBJ_BAD;
            }
            o.id = ++strokeId;                                          // shared object counter
            s = ++seq;
            o.seq = s;
            id = o.id;
            objects.add(o);
            objById.put(Long.valueOf(id), o);
            if (!cid.isEmpty()) {
                if (objCidToId.size() > 1024) objCidToId.clear();
                objCidToId.put(cid, Long.valueOf(id));
            }
            pushLocked(s, objJson(s, "add", o, false, cid));
        }
        scheduleFlush();
        objectsToSink();
        Log.i(TAG, "OBJ_ADD id=" + id + " k=" + k + " uid=" + uid + " objects=" + objects.size());
        return objOk("{\"ok\":true,\"id\":" + id + "}");
    }

    /**
     * #v14: {"op":"z"} — optional (design §3.5): move a note/shape/arrow to the front/back of its
     * own layer, never across a layer; strokes -> 400. An object already at the edge burns no seq.
     */
    private ObjResult objZ(JSONObject j) {
        String uid = sanitizeUid(j.optString("uid", ""));
        if (uid.isEmpty()) return OBJ_BAD;
        long id = j.optLong("id", 0L);
        if (id <= 0L) return OBJ_BAD;
        String z = j.optString("z", "");
        boolean front = "front".equals(z);
        if (!front && !"back".equals(z)) return OBJ_BAD;
        boolean changed = false, isNote = false;
        long s = 0L;
        synchronized (history) {
            int kind = idKindLocked(id);
            if (kind == 0) return objOk("{\"ok\":true}");
            if (kind == 3) return OBJ_BAD;                              // strokes: no z-order in v1
            if (kind == 1) {
                isNote = true;
                Note n = noteById.get(Long.valueOf(id));
                int idx = notes.indexOf(n);
                if (idx < 0) return objOk("{\"ok\":true}");
                int target = front ? notes.size() - 1 : 0;
                if (idx != target) {
                    notes.remove(idx);
                    notes.add(front ? notes.size() : 0, n);
                    s = ++seq;
                    n.seq = s;
                    changed = true;
                }
            } else {
                Obj o = objById.get(Long.valueOf(id));
                if (o == null) return objOk("{\"ok\":true}");
                boolean arrowLayer = "arrow".equals(o.k);
                ArrayList<Obj> rest = new ArrayList<>(objects);
                rest.remove(o);
                int insertAt = rest.size();
                if (front) {
                    for (int i = 0; i < rest.size(); i++) {
                        if ("arrow".equals(rest.get(i).k) == arrowLayer) insertAt = i + 1;
                    }
                } else {
                    for (int i = 0; i < rest.size(); i++) {
                        if ("arrow".equals(rest.get(i).k) == arrowLayer) { insertAt = i; break; }
                    }
                }
                rest.add(insertAt, o);
                if (!rest.equals(objects)) {
                    objects.clear();
                    objects.addAll(rest);
                    s = ++seq;
                    o.seq = s;
                    changed = true;
                }
            }
            if (changed) pushLocked(s, objZJson(s, id, front ? "front" : "back", uid));
        }
        if (!changed) return objOk("{\"ok\":true}");
        scheduleFlush();
        if (isNote) notesToSink(); else objectsToSink();
        Log.i(TAG, "OBJ_Z id=" + id + " z=" + (front ? "front" : "back") + " uid=" + uid);
        return objOk("{\"ok\":true}");
    }

    // ---- #v12: WebSink.notesChanged() — throttled, own monitor, never the history lock ----

    /** #v12: at most one WebSink sink call per 300 ms; a coalesced change is flushed by notesSinkTick(). */
    private void notesToSink() {
        sinkToSink(true, true);            // #v14: a note change also notifies the objects mirror
    }

    /** #v14: shapes/arrows changed structurally — same 300 ms gate as notesToSink (one gate, two sinks). */
    private void objectsToSink() {
        sinkToSink(false, true);
    }

    /** #v14: the shared 300 ms gate (design §8.4). Never called while holding the history lock. */
    private void sinkToSink(boolean notes, boolean objs) {
        boolean fireNotes = false, fireObjs = false;
        synchronized (notesSinkLock) {
            long now = System.currentTimeMillis();
            if (now - notesSinkMs >= NOTES_CHANGED_MS) {
                notesSinkMs = now;
                fireNotes = notes || notesSinkPending;
                fireObjs = objs || objectsSinkPending;
                notesSinkPending = false;
                objectsSinkPending = false;
            } else {
                if (notes) notesSinkPending = true;
                if (objs) objectsSinkPending = true;
            }
        }
        if (fireNotes) fireNotesChanged();
        if (fireObjs) fireObjectsChanged();
    }

    /** #v12: called from the 1 s cursor sweeper: delivers a sink call that the 300 ms gate suppressed. */
    private void notesSinkTick() {
        boolean fn = false, fo = false;
        synchronized (notesSinkLock) {
            if ((notesSinkPending || objectsSinkPending)
                    && System.currentTimeMillis() - notesSinkMs >= NOTES_CHANGED_MS) {
                notesSinkMs = System.currentTimeMillis();
                fn = notesSinkPending;
                fo = objectsSinkPending;
                notesSinkPending = false;
                objectsSinkPending = false;
            }
        }
        if (fn) fireNotesChanged();
        if (fo) fireObjectsChanged();
    }

    private void fireNotesChanged() {
        WebSink ws = webSink;
        if (ws == null) return;
        try { ws.notesChanged(); } catch (Throwable t) { Log.w(TAG, "NOTE_SINK " + t); }
    }

    /** #v14: delivers WebSink.objectsChanged() (never under the history lock). */
    private void fireObjectsChanged() {
        WebSink ws = webSink;
        if (ws == null) return;
        try { ws.objectsChanged(); } catch (Throwable t) { Log.w(TAG, "OBJ_SINK " + t); }
    }

    // ---- #v12: note / highlighter helpers ----

    /**
     * #v12: the body reader decodes bytes as ISO_8859_1 (1 char == 1 byte), so raw UTF-8 in a note
     * (any non-ASCII letter) arrives as latin1 mojibake, two chars per letter. Re-decode when every
     * char fits in one byte and the bytes are valid UTF-8; pure ASCII, and bodies that already hold
     * real unicode (JSON escapes decoded by the reader), are returned untouched.
     */
    private static String utf8Body(String payload) {
        boolean high = false;
        for (int i = 0; i < payload.length(); i++) {
            char c = payload.charAt(i);
            if (c > 0xFF) return payload;
            if (c >= 0x80) high = true;
        }
        if (!high) return payload;
        String s = new String(payload.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        return s.indexOf((char) 0xFFFD) >= 0 ? payload : s;
    }

    /** #v12: JSON string literal for a note text (quotes, backslash and C0 controls escaped). */
    private static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 16);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x7F) b.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
        return b.toString();
    }

    /**
     * #v12: plain-text note body (design §2.7): C0 control chars and DEL stripped except '\n'
     * (so "\r\n" becomes "\n"), trailing whitespace trimmed, truncated to 2000 chars and 60 lines
     * — never rejected.
     */
    private static String sanitizeNoteText(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(Math.min(s.length(), MAX_NOTE_TEXT) + 8);
        int lines = 1;
        for (int i = 0; i < s.length() && b.length() < MAX_NOTE_TEXT && lines <= MAX_NOTE_LINES; i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                if (lines >= MAX_NOTE_LINES) break;            // 60 lines max
                lines++;
                b.append('\n');
            } else if (c >= 0x20 && c != 0x7F) {
                b.append(c);                                   // '\r' and every other C0 control is dropped
            }
        }
        int end = b.length();
        while (end > 0 && b.charAt(end - 1) <= ' ') end--;     // trailing spaces / newlines trimmed
        return b.substring(0, end);
    }

    /** #v12: finite float clamped to [lo, hi] (NaN / infinity / missing -> def). */
    private static float clampF(double v, double lo, double hi, double def) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return (float) def;
        if (v < lo) v = lo;
        if (v > hi) v = hi;
        return (float) v;
    }

    /** #v12: highlighter opacity (design §3.1): missing -> 1.0, clamped to [0.15, 1]. */
    private static float clampAlpha(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 1f;
        if (v < 0.15) v = 0.15;
        if (v > 1.0) v = 1.0;
        return (float) v;
    }

    /**
     * #v12: highlighter flag: "hl":1 / true / "1", or the design §3.1 form "tool":"hl".
     * Anything else (including "tool":"pen") is a plain pen stroke.
     */
    private static boolean optHl(JSONObject j) {
        Object o = j.opt("hl");
        if (o instanceof Boolean) return ((Boolean) o).booleanValue();
        if (o instanceof Number) return ((Number) o).intValue() == 1;
        if (o instanceof String) return "1".equals(o) || "true".equalsIgnoreCase((String) o);
        return "hl".equals(j.optString("tool", ""));
    }

    /**
     * #28: live batched stroke protocol (/api/ev). One JSON per request:
     *   {"t":"s","cid":..,"uid":..,"pg":0,"c":"#..","w":..,"pts":[[x,y],..]}   start (idempotent per cid)
     *   {"t":"p","cid":..,"off":N,"pts":[[x,y],..]}                   delta (off = points already sent)
     *   {"t":"e","cid":..}                                             end
     * #v10: returns the stroke id for 's' (existing id on retry), 0 when not an 's'/unknown/error,
     * -1 when a new start is refused because the board is above the point cap (507).
     */
    private synchronized long acceptEv(String body) {
        try {
            JSONObject j = new JSONObject(body);
            String t = j.optString("t", "");
            String cid = j.optString("cid", "");
            if (cid.isEmpty()) return 0;
            JSONArray pts = j.optJSONArray("pts");
            if ("s".equals(t)) {
                Long known = cidToId.get(cid);
                if (known != null) return known;                         // idempotent retry: return the id
                if (pts == null || pts.length() < 1) return 0;
                int color = 0xFF000000 | (int) Long.parseLong(j.optString("c", "#111111").replace("#", ""), 16);
                float w = (float) j.optDouble("w", 3.0);
                float alpha = clampAlpha(j.optDouble("a", 1.0));         // #v12: highlighter opacity (design §3.1)
                boolean hl = optHl(j);                                   // #v12: "hl":1 -> highlighter stroke
                int pg = j.optInt("pg", 0);
                String uid = sanitizeUid(j.optString("uid", ""));
                Stroke st = new Stroke();
                st.color = color; st.width = w; st.page = pg; st.origin = "w"; st.uid = uid;
                st.alpha = alpha; st.highlighter = hl;
                float[] p0;
                synchronized (history) {
                    if (historyPoints >= MAX_START_POINTS) {             // #v10: board memory cap -> 507
                        Log.w(TAG, "EV_FULL pts=" + historyPoints);
                        return -1;
                    }
                    st.id = ++strokeId;
                    st.lastMs = System.currentTimeMillis();
                    addPtsLocked(st, pts, 0);
                    history.add(st);
                    trimHistoryLocked();
                    if (cidToId.size() > 1024) cidToId.clear();
                    cidToId.put(cid, st.id);
                    liveWeb.put(st.id, st);
                    p0 = st.pts.get(0);
                    long s = ++seq;
                    pushLocked(s, startJson(s, st.id, p0[0], p0[1], color, w, pg, "w",
                            cid.replace("\"", ""), uid, alpha, hl, false));
                    for (int i = 1; i < st.pts.size(); i++) {
                        float[] p = st.pts.get(i);
                        long ps = ++seq;
                        pushLocked(ps, ptJson(ps, st.id, p[0], p[1], p[2]));
                    }
                }
                WebSink ws = webSink;
                if (ws != null) {
                    ws.start(st.id, p0[0], p0[1], color, w);
                    for (int i = 1; i < st.pts.size(); i++) ws.point(st.id, st.pts.get(i)[0], st.pts.get(i)[1]);
                }
                Log.i(TAG, "EV_START id=" + st.id + " cid=" + cid + " pts=" + st.pts.size());
                return st.id;
            }
            Long id = cidToId.get(cid);
            if (id == null) return 0;                                 // unknown cid: ignore
            Stroke st = liveWeb.get(id);
            if ("p".equals(t)) {
                if (pts == null || pts.length() == 0) return 0;
                if (st == null) return 0;
                st.lastMs = System.currentTimeMillis();
                int off = j.optInt("off", -1);
                int skip = 0;
                if (off >= 0) skip = Math.max(0, st.pts.size() - off);   // apply only the unseen suffix
                if (skip >= pts.length()) return 0;
                ArrayList<float[]> added = new ArrayList<>();
                synchronized (history) {
                    int before = st.pts.size();
                    addPtsLocked(st, pts, skip);
                    for (int i = before; i < st.pts.size(); i++) {
                        float[] p = st.pts.get(i);
                        added.add(p);
                        long s = ++seq;
                        pushLocked(s, ptJson(s, id, p[0], p[1], p[2]));
                    }
                }
                WebSink ws = webSink;
                if (ws != null) for (float[] p : added) ws.point(id, p[0], p[1]);
                return 0;
            }
            if ("e".equals(t)) {
                boolean wasLive;
                synchronized (history) {
                    wasLive = liveWeb.remove(id) != null;
                    if (wasLive) {
                        long s = ++seq;
                        pushLocked(s, endJson(s, id));
                    }
                }
                if (!wasLive) return 0;                                 // already ended or orphan-swept
                scheduleFlush();                                        // #v13: web stroke finished -> save
                WebSink ws = webSink;
                if (ws != null) ws.end(id);
                Log.i(TAG, "EV_END id=" + id + " pts=" + (st != null ? st.pts.size() : -1));
                return 0;
            }
            return 0;
        } catch (Throwable t) {
            Log.w(TAG, "EV fail " + t);
            return 0;
        }
    }

    private void addPtsLocked(Stroke st, JSONArray pts, int from) {
        for (int i = from; i < pts.length(); i++) {
            JSONArray q = pts.optJSONArray(i);
            if (q == null) continue;
            st.pts.add(new float[]{(float) q.optDouble(0), (float) q.optDouble(1), 0.5f});
            historyPoints++;
        }
    }

    /**
     * #25: erases objects by id (any author); broadcasts one "del" frame.
     * #v14: scans strokes, notes and objects (design-select-move §3.4) and emits the same single
     * frame; unknown ids are ignored, `uid` is accepted and not checked, attached arrows are left
     * alone (a dangling attach is inert, §4.5).
     */
    private synchronized boolean acceptDel(String body) {
        try {
            JSONArray ids = new JSONObject(body).optJSONArray("ids");
            if (ids == null || ids.length() == 0) return false;
            HashSet<Long> kill = new HashSet<>();
            for (int i = 0; i < ids.length(); i++) kill.add(ids.optLong(i));
            StringBuilder out = new StringBuilder();
            boolean notesKilled = false, objsKilled = false;
            synchronized (history) {
                for (int i = history.size() - 1; i >= 0; i--) {
                    Stroke st = history.get(i);
                    if (st.id != 0 && kill.contains(st.id)) {
                        historyPoints -= st.pts.size();
                        history.remove(i);
                        if (out.length() > 0) out.append(',');
                        out.append(st.id);
                    }
                }
                for (int i = notes.size() - 1; i >= 0; i--) {          // #v14: notes too
                    Note n = notes.get(i);
                    if (!kill.contains(Long.valueOf(n.id))) continue;
                    notes.remove(i);
                    noteById.remove(Long.valueOf(n.id));
                    if (n.cid != null && !n.cid.isEmpty()) noteCidToId.remove(n.cid);
                    if (out.length() > 0) out.append(',');
                    out.append(n.id);
                    notesKilled = true;
                }
                for (int i = objects.size() - 1; i >= 0; i--) {        // #v14: shapes + arrows too
                    Obj o = objects.get(i);
                    if (!kill.contains(Long.valueOf(o.id))) continue;
                    objects.remove(i);
                    objById.remove(Long.valueOf(o.id));
                    if (out.length() > 0) out.append(',');
                    out.append(o.id);
                    objsKilled = true;
                }
                if (objsKilled && objCidToId.size() > 0) {
                    Iterator<Map.Entry<String, Long>> it = objCidToId.entrySet().iterator();
                    while (it.hasNext()) {
                        if (kill.contains(it.next().getValue())) it.remove();
                    }
                }
                if (out.length() > 0) {
                    long s = ++seq;
                    pushLocked(s, String.format(Locale.US,
                            "{\"t\":\"del\",\"seq\":%d,\"ep\":%d,\"ids\":[%s]}", s, epoch, out));
                }
            }
            if (out.length() == 0) return true;
            scheduleFlush();                                    // #v13: deletions are persisted
            Log.i(TAG, "WEB_DEL ids=" + out + " history=" + history.size() + " notes=" + notes.size()
                    + " objects=" + objects.size());
            WebSink ws = webSink;
            if (ws != null) ws.del(kill.stream().mapToLong(Long::longValue).toArray());
            objectsToSink();                                    // #v14: the tablet mirror refetches
            if (notesKilled) notesToSink();                     // ... and its note layer too
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "WEB_DEL fail " + t);
            return false;
        }
    }

    /** #24: accepts one browser stroke (world coords) into history and broadcasts it. */
    private synchronized boolean acceptWebStroke(String body) {
        try {
            JSONObject j = new JSONObject(body);
            JSONArray pts = j.optJSONArray("pts");
            if (pts == null || pts.length() < 2) return false;
            int color = 0xFF000000 | (int) Long.parseLong(j.optString("c", "#000000").replace("#", ""), 16);
            float w = (float) j.optDouble("w", 3.0);
            int pg = j.optInt("pg", 0);
            String cid = j.optString("cid", "");
            String uid = sanitizeUid(j.optString("uid", ""));
            // #v12: same optional highlighter fields as /api/ev 's' (design §3.1)
            float alpha = clampAlpha(j.optDouble("a", 1.0));
            boolean hl = optHl(j);
            Stroke st = new Stroke();
            st.color = color; st.width = w; st.page = pg; st.origin = "w"; st.uid = uid;
            st.alpha = alpha; st.highlighter = hl;
            float[] p0;
            synchronized (history) {
                if (historyPoints >= MAX_START_POINTS) {           // #v10: board memory cap -> 507
                    Log.w(TAG, "WEB_STROKE full pts=" + historyPoints);
                    return false;
                }
                st.id = ++strokeId;
                for (int i = 0; i < pts.length(); i++) {
                    JSONArray q = pts.optJSONArray(i);
                    if (q == null) continue;
                    st.pts.add(new float[]{(float) q.optDouble(0), (float) q.optDouble(1), 0.5f});
                    historyPoints++;
                }
                if (st.pts.isEmpty()) return false;
                history.add(st);
                trimHistoryLocked();
                p0 = st.pts.get(0);
                long s = ++seq;
                pushLocked(s, startJson(s, st.id, p0[0], p0[1], color, w, pg, "w",
                        cid.isEmpty() ? null : cid.replace("\"", ""), uid, alpha, hl, false));
                for (int i = 1; i < st.pts.size(); i++) {
                    float[] p = st.pts.get(i);
                    long ps = ++seq;
                    pushLocked(ps, ptJson(ps, st.id, p[0], p[1], p[2]));
                }
                long es = ++seq;
                pushLocked(es, endJson(es, st.id));
            }
            scheduleFlush();                                    // #v13: a finished web stroke is persisted
            Log.i(TAG, "WEB_STROKE id=" + st.id + " pts=" + st.pts.size() + " history=" + history.size());
            WebSink ws = webSink;
            if (ws != null) {
                ws.start(st.id, p0[0], p0[1], color, w);
                for (int i = 1; i < st.pts.size(); i++) {
                    float[] q = st.pts.get(i);
                    ws.point(st.id, q[0], q[1]);
                }
                ws.end(st.id);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "WEB_STROKE fail " + t);
            return false;
        }
    }

    public void clear() {
        synchronized (history) {
            history.clear(); cur = null; historyPoints = 0;
            epoch++;                                   // #v10: new epoch invalidates older frames/snapshots
            long s = ++seq;
            pushLocked(s, String.format(Locale.US, "{\"t\":\"clear\",\"seq\":%d,\"ep\":%d}", s, epoch));
        }
        scheduleFlush();                                // #v13: a clear must survive a restart
        WebSink ws = webSink;
        if (ws != null) ws.clr();
    }

    /** #16: visible world rectangle on the tablet, broadcast so viewers can follow the presenter. */
    public void setView(float x0, float y0, float x1, float y1) {
        String j = String.format(Locale.US,
                "{\"t\":\"view\",\"x0\":%.1f,\"y0\":%.1f,\"x1\":%.1f,\"y1\":%.1f}", x0, y0, x1, y1);
        viewJson = j;
        camX = x0; camY = y0; viewX1 = x1; viewY1 = y1;   // #v13: the last view rect is the saved camera
        broadcastEphemeral(j);                         // #v10: view is ephemeral (no seq, not in ring)
        scheduleFlush();                               // #v13: camera change -> debounced save
    }

    /** #v13: tablet camera triple (design D): screen = pan + world*scale; saved as board.json "cam". */
    public void setCamera(float panX, float panY, float scale) {
        float s = (scale > 0f && !Float.isInfinite(scale)) ? scale : 1f;
        boolean changed = panX != camX || panY != camY || s != camS;
        camX = panX; camY = panY; camS = s;
        if (changed) scheduleFlush();
    }

    /** #v13: {panX, panY, scale} restored from board.json, for MainActivity to re-apply after start(). */
    public float[] getCamera() { return new float[]{camX, camY, camS}; }

    public int clientCount() { return clients.size(); }

    public void stop() {
        running = false;
        synchronized (saveLock) { saveLock.notifyAll(); }   // #v13: wake the save thread (it exits after a pending flush)
        try { if (server != null) server.close(); } catch (Throwable ignore) { }
        for (SseClient c : clients) {
            c.dead = true;
            Thread t = c.thread;
            if (t != null) t.interrupt();
            try { c.sock.close(); } catch (Throwable ignore) { }
        }
        clients.clear();
        Log.i(TAG, "SERVER_DOWN");
    }

    // ---- #v10: request guards ----

    /** Board memory cap: true when new stroke starts must be refused (507). */
    private boolean isBoardFull() {
        synchronized (history) { return historyPoints >= MAX_START_POINTS; }
    }

    /** Keeps only [A-Za-z0-9_-], max 32 chars. */
    private static String sanitizeUid(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(32);
        for (int i = 0; i < s.length() && b.length() < 32; i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-') {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** Rate-limit key: sanitized uid, else sanitized cid, else the peer IP address. */
    private static String rateKey(Socket s, String payload) {
        try {
            JSONObject j = new JSONObject(payload);
            String uid = sanitizeUid(j.optString("uid", ""));
            if (!uid.isEmpty()) return "u:" + uid;
            String cid = j.optString("cid", "");
            if (!cid.isEmpty()) return "c:" + (cid.length() > 64 ? cid.substring(0, 64) : cid);
        } catch (Throwable ignore) { }
        try {
            if (s.getInetAddress() != null) return "ip:" + s.getInetAddress().getHostAddress();
        } catch (Throwable ignore) { }
        return "ip:?";
    }

    /** Simple sliding-window rate limit: RL_MAX requests per RL_WINDOW_NS per key. */
    private boolean allowRate(String key) {
        long now = System.nanoTime();
        synchronized (rateMap) {
            if (rateMap.size() > 512) {                 // prune stale windows when the map grows
                Iterator<Map.Entry<String, long[]>> it = rateMap.entrySet().iterator();
                while (it.hasNext()) {
                    long[] w = it.next().getValue();
                    if (now - w[0] > 2 * RL_WINDOW_NS) it.remove();
                }
                if (rateMap.size() > 4096) rateMap.clear();
            }
            long[] w = rateMap.get(key);
            if (w == null) { w = new long[]{now, 0}; rateMap.put(key, w); }
            if (now - w[0] >= RL_WINDOW_NS) { w[0] = now; w[1] = 0; }
            if (w[1] >= RL_MAX) return false;
            w[1]++;
            return true;
        }
    }

    // ---- #v10: HTTP helpers ----

    /** Every error response: JSON body + CORS + Content-Length + Connection: close. */
    private static void sendError(OutputStream o, int status, String statusText, String code) throws IOException {
        byte[] b = ("{\"ok\":false,\"err\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
        writeResponse(o, status, statusText, "application/json", b, false, null);
    }

    private static void writeResponse(OutputStream o, int status, String statusText,
                                      String contentType, String body, boolean keepAlive) throws IOException {
        writeResponse(o, status, statusText, contentType, body.getBytes(StandardCharsets.UTF_8), keepAlive, null);
    }

    private static void writeResponse(OutputStream o, int status, String statusText, String contentType,
                                      byte[] body, boolean keepAlive, String cacheControl) throws IOException {
        StringBuilder h = new StringBuilder(256);
        h.append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n");
        if (cacheControl != null) h.append("Cache-Control: ").append(cacheControl).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n")
                .append("Content-Length: ").append(body.length).append("\r\n")
                .append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
        o.write(h.toString().getBytes(StandardCharsets.UTF_8));
        o.write(body);
        o.flush();
    }

    // ---- #v10: orphan sweep ----

    /** Daemon thread: every second ends live web strokes that have been idle for > 10 s. */
    private void sweepLoop() {
        while (running) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            if (running) sweepOrphans();
        }
    }

    private synchronized void sweepOrphans() {
        long now = System.currentTimeMillis();
        ArrayList<Long> dead = null;
        synchronized (history) {
            for (Long id : liveWeb.keySet()) {
                Stroke st = liveWeb.get(id);
                if (st != null && now - st.lastMs > ORPHAN_MS) {
                    if (dead == null) dead = new ArrayList<>();
                    dead.add(id);
                }
            }
            if (dead == null) return;
            for (Long id : dead) {
                Stroke st = liveWeb.remove(id);
                long s = ++seq;
                pushLocked(s, endJson(s, id));          // broadcast end as if 'e' had arrived
                Log.i(TAG, "EV_END id=" + id + " pts=" + (st != null ? st.pts.size() : -1) + " orphan=1");
            }
        }
        scheduleFlush();                                // #v13: orphan-ended strokes are complete strokes
        WebSink ws = webSink;
        if (ws != null) for (Long id : dead) ws.end(id);
    }

    // ---- #v11: cursor sweep ----

    /** Daemon thread: 1 s tick, expires cursor presence older than 2 s and broadcasts "gone". */
    private void cursorSweepLoop() {
        while (running) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            if (running) {
                sweepCursors();
                notesSinkTick();          // #v12: flush a notesChanged() coalesced by the 300 ms gate
            }
        }
    }

    /** Drops stale uid->lastSeen entries and tells viewers once per removal (ephemeral, no seq). */
    private void sweepCursors() {
        long now = System.currentTimeMillis();
        ArrayList<String> dead = null;
        synchronized (curSeen) {
            Iterator<Map.Entry<String, Long>> it = curSeen.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> e = it.next();
                if (now - e.getValue() > CUR_TTL_MS) {
                    it.remove();
                    if (dead == null) dead = new ArrayList<>();
                    dead.add(e.getKey());
                }
            }
        }
        if (dead == null) return;
        synchronized (curChip) { for (String uid : dead) curChip.remove(uid); }   // reset chip throttle
        for (String uid : dead) {
            broadcastEphemeral("{\"t\":\"cur\",\"uid\":\"" + uid + "\",\"gone\":1}");   // uid already sanitized
        }
        Log.i(TAG, "CUR_GONE n=" + dead.size());
    }

    // ---- #v13: persistence (design §A) ----

    /** #v13: board/ plus assets/ and tmp/ under the app files dir; idempotent. */
    private void ensureBoardDirs() {
        if (boardDir == null) return;
        if (!boardDir.isDirectory() && !boardDir.mkdirs() && !boardDir.isDirectory()) {
            Log.w(TAG, "BOARD_DIR fail " + boardDir);
            return;
        }
        File assets = new File(boardDir, "assets");
        if (!assets.isDirectory() && !assets.mkdirs() && !assets.isDirectory())
            Log.w(TAG, "BOARD_DIR fail " + assets);
        File tmpd = new File(boardDir, "tmp");
        if (!tmpd.isDirectory() && !tmpd.mkdirs() && !tmpd.isDirectory())
            Log.w(TAG, "BOARD_DIR fail " + tmpd);
    }

    /** #v13: starts the single daemon writer thread (no-op without a board directory). */
    private void startSaveThread() {
        if (boardDir == null) return;
        Thread t = saveThread;
        if (t != null && t.isAlive()) return;
        t = new Thread(this::saveLoop, "board-save");
        t.setDaemon(true);
        saveThread = t;
        t.start();
    }

    /** #v13: monotonic milliseconds for the debounce/ceiling timers (wall-clock changes cannot skew them). */
    private static long nowMs() { return System.nanoTime() / 1_000_000L; }

    /**
     * #v13: marks the board dirty and anchors the flush deadline (design §A5): 2 s after the last
     * mutation, and at least every 10 s while mutations keep arriving (ceiling). No I/O at all, so
     * it is safe on the pen thread, on the HTTP threads and under the history lock. Never called
     * for a live point — only stroke end, note change, del, clear, orphan end and the camera.
     */
    private void scheduleFlush() {
        if (boardDir == null) return;
        synchronized (saveLock) {
            long now = nowMs();
            saveGen++;
            if (!saveDirty) { saveDirty = true; saveFirstDirtyMs = now; }
            saveLastMutMs = now;
            saveLock.notifyAll();
        }
    }

    /**
     * #v13: save-thread body — the only writer besides saveNow(). Waits for the debounce/ceiling
     * deadline, then writes board.json. A failed write keeps the board dirty and retries after the
     * ceiling (design §C2: the old file survives, RAM keeps working).
     */
    private void saveLoop() {
        while (true) {
            synchronized (saveLock) {
                if (!saveDirty) {
                    if (!running) return;
                    try { saveLock.wait(1000L); } catch (InterruptedException e) { return; }
                    continue;
                }
                long now = nowMs();
                long deadline = (!running || saveUrgent) ? now
                        : Math.min(saveLastMutMs + SAVE_DEBOUNCE_MS, saveFirstDirtyMs + SAVE_CEILING_MS);
                if (deadline > now) {
                    try { saveLock.wait(Math.min(deadline - now, 5000L)); }
                    catch (InterruptedException e) { return; }
                    continue;
                }
                saveDirty = false;
                saveUrgent = false;
            }
            boolean ok;
            synchronized (saveIO) { ok = flushToDisk(); }
            if (!ok) {
                synchronized (saveLock) {
                    long now = nowMs();
                    if (!saveDirty) {
                        saveDirty = true;
                        saveFirstDirtyMs = now;
                        saveLastMutMs = now + (SAVE_CEILING_MS - SAVE_DEBOUNCE_MS);   // retry after the ceiling
                    }
                    saveLock.notifyAll();
                }
            }
        }
    }

    /**
     * #v13: synchronous flush to board.json (design §A5) — used from MainActivity.onPause(). Waits
     * for the save thread's current write (saveIO), so two writers never race on the same file.
     */
    public void saveNow() {
        if (boardDir == null) return;
        long gen;
        synchronized (saveLock) { gen = saveGen; }
        boolean ok;
        synchronized (saveIO) { ok = flushToDisk(); }
        synchronized (saveLock) {
            if (ok) {
                if (saveGen == gen) { saveDirty = false; saveUrgent = false; }   // nothing newer arrived meanwhile
            } else if (!saveDirty) {
                saveDirty = true;
                saveFirstDirtyMs = nowMs();
                saveLastMutMs = nowMs();
            }
            saveLock.notifyAll();
        }
    }

    /** #v13: requests an immediate background flush (no debounce); never blocks the caller. */
    public void saveAsync() {
        if (boardDir == null) return;
        synchronized (saveLock) {
            long now = nowMs();
            saveGen++;
            if (!saveDirty) { saveDirty = true; saveFirstDirtyMs = now; }
            saveLastMutMs = now;
            saveUrgent = true;
            saveLock.notifyAll();
        }
    }

    /**
     * #v13: one atomic write of the board snapshot (design §A4): serialize under the history lock
     * (no I/O), write UTF-8 to board.json.tmp, flush + fsync, then rename over board.json. On any
     * error the tmp file is deleted and the old board.json is kept. Caller holds saveIO.
     */
    private boolean flushToDisk() {
        if (boardDir == null) return true;
        String json;
        int nStrokes, nNotes, nObjs;
        synchronized (history) {
            json = serializeBoardLocked();
            nStrokes = history.size();
            nNotes = notes.size();
            nObjs = objects.size();           // #v14
        }
        byte[] data = json.getBytes(StandardCharsets.UTF_8);
        File tmp = new File(boardDir, "board.json.tmp");
        File dst = new File(boardDir, "board.json");
        try {
            if (!boardDir.isDirectory()) boardDir.mkdirs();
            FileOutputStream fos = new FileOutputStream(tmp, false);
            try {
                fos.write(data);
                fos.flush();
                fos.getFD().sync();
            } finally {
                try { fos.close(); } catch (Throwable ignore) { }
            }
            boolean renamed = tmp.renameTo(dst);           // POSIX: atomic replace of the old file
            if (!renamed && dst.exists() && dst.delete()) {
                renamed = tmp.renameTo(dst);               // Windows-style rename: target must be gone first
            }
            if (!renamed) {
                Log.w(TAG, "SAVE_FAIL rename " + tmp);
                try { tmp.delete(); } catch (Throwable ignore) { }
                return false;
            }
            Log.i(TAG, "SAVE_OK strokes=" + nStrokes + " notes=" + nNotes + " objects=" + nObjs
                    + " bytes=" + data.length);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "SAVE_FAIL " + t);
            try { tmp.delete(); } catch (Throwable ignore) { }
            return false;
        }
    }

    /**
     * #v13: board.json schema v1 (design §A2) of the current state — copies only, no I/O. Caller
     * holds the history lock. Flat pts arrays, coords rounded to 0.1, pressure is not persisted;
     * "o" keeps the stroke origin, "items" is reserved for #21 and always empty in v1.
     */
    private String serializeBoardLocked() {
        StringBuilder b = new StringBuilder(512 + historyPoints * 14);
        b.append("{\"v\":").append(BOARD_SCHEMA)
                .append(",\"seq\":").append(seq)
                .append(",\"ep\":").append(epoch)
                .append(",\"id\":").append(strokeId)
                .append(",\"cam\":{\"x\":");
        num(b, camX);
        b.append(",\"y\":"); num(b, camY);
        b.append(",\"s\":"); num(b, camS);
        if (viewX1 > camX && viewY1 > camY) {          // extra: the visible world rect, for an exact view restore
            b.append(",\"x1\":"); num(b, viewX1);
            b.append(",\"y1\":"); num(b, viewY1);
        }
        b.append("},\"strokes\":[");
        boolean first = true;
        for (Stroke st : history) {
            if (st.pts.isEmpty()) continue;
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(st.id)
                    .append(",\"uid\":").append(jsonStr(st.uid))
                    .append(",\"o\":").append(jsonStr(st.origin == null ? "t" : st.origin))
                    .append(",\"c\":\"").append(String.format(Locale.US, "#%06X", st.color & 0xFFFFFF)).append('"')
                    .append(",\"w\":"); num(b, st.width);
            b.append(",\"pg\":").append(st.page)
                    .append(",\"a\":"); num(b, st.alpha);
            b.append(",\"hl\":").append(st.highlighter ? 1 : 0).append(",\"pts\":[");
            for (int i = 0; i < st.pts.size(); i++) {
                float[] p = st.pts.get(i);
                if (i > 0) b.append(',');
                num(b, p[0]); b.append(','); num(b, p[1]);
            }
            b.append("]}");
        }
        b.append("],\"notes\":[");
        first = true;
        for (Note n : notes) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(n.id)
                    .append(",\"uid\":").append(jsonStr(n.uid))
                    .append(",\"pg\":").append(n.pg)
                    .append(",\"seq\":").append(n.seq)
                    .append(",\"x\":"); num(b, n.x);
            b.append(",\"y\":"); num(b, n.y);
            b.append(",\"w\":"); num(b, n.w);
            b.append(",\"h\":"); num(b, n.h);
            b.append(",\"c\":").append(jsonStr(n.color))
                    .append(",\"text\":").append(jsonStr(n.text));
            if (n.cid != null && n.cid.length() > 0) b.append(",\"cid\":").append(jsonStr(n.cid));
            b.append('}');
        }
        // #v14: additive "objects" key between "notes" and "items" (design §1.4). Schema stays 1:
        // a v13 build ignores the key, and a missing key loads as [].
        b.append("],\"objects\":[");
        first = true;
        for (Obj o : objectsLayerOrderLocked()) {
            if (!first) b.append(',');
            first = false;
            objEntryJson(b, o);
        }
        b.append("],\"items\":[]}");
        return b.toString();
    }

    /** #v13: JSON number rounded to 0.1 world units; NaN/inf -> 0.0 (never emits NaN or -0.0). */
    private static void num(StringBuilder b, float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        float r = Math.round(v * 10f) / 10f;
        if (r == 0f) { b.append("0.0"); return; }
        b.append(Float.toString(r));
    }

    /**
     * #v13: reads board.json (or board.json.tmp after a crash between write and rename) and
     * restores strokes, notes, the seq/epoch/id high-water marks and the camera. Tolerant by
     * design: missing, oversized or corrupt files start an empty board, malformed entries are
     * dropped, and nothing here throws into start(). Called from start() BEFORE bind, so the very
     * first snapshot already contains the restored board. The replay ring stays empty, so a
     * reconnecting viewer always gets a full snapshot.
     */
    private boolean loadBoard(File dir) {
        if (dir == null) return false;
        JSONObject root = readBoardFile(new File(dir, "board.json"));
        if (root != null && root.optInt("v", 0) != BOARD_SCHEMA) {
            Log.w(TAG, "LOAD_FAIL v=" + root.optInt("v", 0) + " file=board.json");
            root = null;
        }
        if (root == null) {
            root = readBoardFile(new File(dir, "board.json.tmp"));     // crash between write and rename
            if (root != null && root.optInt("v", 0) != BOARD_SCHEMA) root = null;
        }
        if (root == null) {
            Log.i(TAG, "LOAD_EMPTY dir=" + dir);
            return false;
        }
        ArrayList<Stroke> hs = new ArrayList<>();
        ArrayList<Note> ns = new ArrayList<>();
        long maxId = 0L, maxNoteSeq = 0L;
        int droppedStrokes = 0, droppedNotes = 0;
        JSONArray sa = root.optJSONArray("strokes");
        if (sa != null) {
            for (int i = 0; i < sa.length(); i++) {
                JSONObject o = sa.optJSONObject(i);
                Stroke st = o == null ? null : parseStroke(o);
                if (st == null) { droppedStrokes++; continue; }
                hs.add(st);
                if (st.id > maxId) maxId = st.id;
            }
        }
        JSONArray na = root.optJSONArray("notes");
        if (na != null) {
            for (int i = 0; i < na.length(); i++) {
                JSONObject o = na.optJSONObject(i);
                Note n = o == null ? null : parseNote(o);
                if (n == null) { droppedNotes++; continue; }
                ns.add(n);
                if (n.id > maxId) maxId = n.id;
                if (n.seq > maxNoteSeq) maxNoteSeq = n.seq;
            }
        }
        Collections.sort(ns, new Comparator<Note>() {                  // insertion order == add seq order
            @Override public int compare(Note a, Note b) { return Long.compare(a.seq, b.seq); }
        });
        // #v14: objects (design §1.4) — a missing "objects" key loads as []; malformed entries are
        // dropped; more than MAX_OBJECTS keep the newest (highest seq).
        ArrayList<Obj> os = new ArrayList<>();
        long maxObjSeq = 0L;
        int droppedObjs = 0;
        JSONArray oa = root.optJSONArray("objects");
        if (oa != null) {
            for (int i = 0; i < oa.length(); i++) {
                JSONObject o = oa.optJSONObject(i);
                Obj ob = o == null ? null : parseObj(o);
                if (ob == null) { droppedObjs++; continue; }
                os.add(ob);
                if (ob.id > maxId) maxId = ob.id;                      // id high-water covers objects too
                if (ob.seq > maxObjSeq) maxObjSeq = ob.seq;
            }
        }
        Collections.sort(os, new Comparator<Obj>() {
            @Override public int compare(Obj a, Obj b) { return Long.compare(a.seq, b.seq); }
        });
        int overObjs = 0;
        while (os.size() > MAX_OBJECTS) { os.remove(0); overObjs++; }
        ArrayList<Obj> osLayer = new ArrayList<>(os.size());         // layer order: shapes then arrows
        for (Obj o : os) if (!"arrow".equals(o.k)) osLayer.add(o);
        for (Obj o : os) if ("arrow".equals(o.k)) osLayer.add(o);
        int overStrokes = 0;
        while (hs.size() > MAX_LOAD_STROKES) { hs.remove(0); overStrokes++; }
        int hpts = 0;
        for (Stroke st : hs) hpts += st.pts.size();
        float cx = 0f, cy = 0f, cs = 1f, rx1 = 0f, ry1 = 0f;
        String vj = null;
        JSONObject cam = root.optJSONObject("cam");
        if (cam != null) {
            cx = clampCoord(cam.optDouble("x", 0.0));
            cy = clampCoord(cam.optDouble("y", 0.0));
            double s = cam.optDouble("s", 1.0);
            cs = (s > 0.0 && !Double.isInfinite(s)) ? (float) s : 1f;
            double vx = cam.optDouble("x1", Double.NaN);
            double vy = cam.optDouble("y1", Double.NaN);
            if (vx > cx && vy > cy) {                                  // the visible rect came back too
                rx1 = (float) vx;
                ry1 = (float) vy;
                vj = String.format(Locale.US,
                        "{\"t\":\"view\",\"x0\":%.1f,\"y0\":%.1f,\"x1\":%.1f,\"y1\":%.1f}", cx, cy, rx1, ry1);
            }
        }
        int applied = 0;
        synchronized (history) {
            history.clear();
            history.addAll(hs);
            historyPoints = hpts;
            cur = null;
            notes.clear();
            noteById.clear();
            noteCidToId.clear();
            for (Note n : ns) {
                if (applied >= MAX_NOTES) { droppedNotes++; continue; }
                if (noteById.containsKey(Long.valueOf(n.id))) { droppedNotes++; continue; }
                notes.add(n);
                noteById.put(Long.valueOf(n.id), n);
                if (n.cid != null && !n.cid.isEmpty() && noteCidToId.size() < 1024)
                    noteCidToId.put(n.cid, Long.valueOf(n.id));
                applied++;
            }
            objects.clear();                       // #v14: shapes + arrows
            objById.clear();
            objCidToId.clear();
            for (Obj o : osLayer) {
                if (objById.containsKey(Long.valueOf(o.id))) { droppedObjs++; continue; }
                objects.add(o);
                objById.put(Long.valueOf(o.id), o);
            }
            strokeId = Math.max(Math.max(0L, root.optLong("id", 0L)), maxId);
            seq = Math.max(Math.max(0L, root.optLong("seq", 0L)), Math.max(maxNoteSeq, maxObjSeq));
            epoch = Math.max(1, root.optInt("ep", 1));
            ring.clear();                          // no ring after a restart: a new client gets the full snapshot
            cidToId.clear();
            liveWeb.clear();
            camX = cx; camY = cy; camS = cs;
            viewX1 = rx1; viewY1 = ry1;
            if (vj != null) viewJson = vj;
            trimHistoryLocked();                   // MAX_POINTS is enforced on load too
        }
        int trimmed = overStrokes + (hs.size() - history.size());
        if (trimmed > 0) Log.i(TAG, "LOAD_TRIM strokes=" + trimmed);
        if (overObjs > 0) Log.i(TAG, "LOAD_TRIM objects=" + overObjs);
        Log.i(TAG, "LOAD_OK strokes=" + history.size() + " pts=" + historyPoints + " notes=" + notes.size()
                + " objects=" + objects.size() + " seq=" + seq + " ep=" + epoch + " id=" + strokeId
                + " dropped=" + droppedStrokes + " notesDropped=" + droppedNotes + " objectsDropped=" + droppedObjs);
        return true;
    }

    /**
     * #v13: reads one JSON board file; null when it is missing, empty, larger than 32 MB or not
     * parseable (the caller then tries board.json.tmp, then an empty board). Never throws.
     */
    private static JSONObject readBoardFile(File f) {
        if (f == null) return null;
        try {
            if (!f.isFile()) return null;
            long len = f.length();
            if (len <= 0L || len > MAX_BOARD_FILE) {
                Log.w(TAG, "LOAD_FAIL size=" + len + " file=" + f.getName());
                return null;
            }
            byte[] data = new byte[(int) len];
            int off = 0;
            FileInputStream in = new FileInputStream(f);
            try {
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n < 0) break;
                    off += n;
                }
            } finally {
                try { in.close(); } catch (Throwable ignore) { }
            }
            if (off <= 0) return null;
            return new JSONObject(new String(data, 0, off, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "LOAD_FAIL file=" + f.getName() + " " + t);
            return null;
        }
    }

    /**
     * #v13: one stroke from board.json -> Stroke; null when the entry is malformed (dropped, never
     * fatal). Pressure is not persisted (design §A2): loaded points carry the neutral 0.5.
     */
    private static Stroke parseStroke(JSONObject o) {
        long id = o.optLong("id", 0L);
        if (id <= 0L) return null;
        JSONArray pts = o.optJSONArray("pts");
        if (pts == null || pts.length() < 2) return null;
        Stroke st = new Stroke();
        st.id = id;
        st.uid = sanitizeUid(o.optString("uid", ""));
        String org = o.optString("o", "");
        if ("w".equals(org)) st.origin = "w";
        else if ("t".equals(org)) st.origin = "t";
        else st.origin = (!st.uid.isEmpty() && !"t".equals(st.uid)) ? "w" : "t";   // legacy: uid == origin
        st.color = parseColorHex(o.optString("c", ""), 0xFF111111);
        st.width = clampF(o.optDouble("w", 3.0), 0.1, 200.0, 3.0);
        st.page = Math.max(0, o.optInt("pg", 0));
        st.alpha = clampAlpha(o.optDouble("a", 1.0));
        st.highlighter = optHl(o);
        int pairs = pts.length() / 2;
        for (int i = 0; i < pairs; i++) {
            double x = pts.optDouble(i * 2, Double.NaN);
            double y = pts.optDouble(i * 2 + 1, Double.NaN);
            if (Double.isNaN(x) || Double.isNaN(y) || Double.isInfinite(x) || Double.isInfinite(y)) continue;
            st.pts.add(new float[]{(float) x, (float) y, 0.5f});
        }
        return st.pts.isEmpty() ? null : st;
    }

    /** #v13: one sticky note from board.json; null when the entry is malformed (dropped, never fatal). */
    private static Note parseNote(JSONObject o) {
        long id = o.optLong("id", 0L);
        if (id <= 0L) return null;
        Note n = new Note();
        n.id = id;
        n.uid = sanitizeUid(o.optString("uid", ""));
        n.pg = Math.max(0, o.optInt("pg", 0));
        n.seq = Math.max(0L, o.optLong("seq", 0L));
        n.x = clampCoord(o.optDouble("x", 0.0));
        n.y = clampCoord(o.optDouble("y", 0.0));
        n.w = clampF(o.optDouble("w", 240.0), 80.0, 1200.0, 240.0);
        n.h = clampF(o.optDouble("h", 120.0), 40.0, 2000.0, 120.0);
        n.color = paletteHex(o.optString("c", "#111111"));
        n.text = sanitizeNoteText(o.optString("text", ""));
        n.cid = optCid(o);
        return n;
    }

    /**
     * #v14: one object from board.json; null when the entry is malformed (dropped, never fatal).
     * Field names are the GET /api/objects ones: shapes carry x,y,w,h (+rev for line) and c,bw,f
     * (line: no f); arrows carry x1..y2, c, w and attach{a,b}.
     */
    private static Obj parseObj(JSONObject o) {
        long id = o.optLong("id", 0L);
        String k = o.optString("k", "");
        if (id <= 0L) return null;
        if (!"rect".equals(k) && !"ellipse".equals(k) && !"line".equals(k) && !"arrow".equals(k))
            return null;
        Obj b = new Obj();
        b.id = id;
        b.k = k;
        b.uid = sanitizeUid(o.optString("uid", ""));
        b.pg = Math.max(0, o.optInt("pg", 0));
        b.seq = Math.max(0L, o.optLong("seq", 0L));
        b.color = paletteHex(o.optString("c", "#111111"));
        if ("arrow".equals(k)) {
            b.x1 = clampCoord(o.optDouble("x1", 0.0));
            b.y1 = clampCoord(o.optDouble("y1", 0.0));
            b.x2 = clampCoord(o.optDouble("x2", 0.0));
            b.y2 = clampCoord(o.optDouble("y2", 0.0));
            b.bw = clampF(o.optDouble("w", DEF_ARROW_W), 1.0, 12.0, DEF_ARROW_W);
            JSONObject at = o.optJSONObject("attach");
            if (at != null) {
                if (hasVal(at, "a")) b.attachA = Math.max(0L, at.optLong("a", 0L));
                if (hasVal(at, "b")) b.attachB = Math.max(0L, at.optLong("b", 0L));
            }
        } else {
            b.x = clampCoord(o.optDouble("x", 0.0));
            b.y = clampCoord(o.optDouble("y", 0.0));
            if ("line".equals(k)) {
                b.w = clampF(o.optDouble("w", MIN_SHAPE), 0.0, MAX_SHAPE_SIDE, MIN_SHAPE);
                b.h = clampF(o.optDouble("h", 0.0), 0.0, MAX_SHAPE_SIDE, 0.0);
                b.rev = o.optInt("rev", 0) != 0 ? 1 : 0;
            } else {
                b.w = clampF(o.optDouble("w", MIN_SHAPE), MIN_SHAPE, MAX_SHAPE_SIDE, MIN_SHAPE);
                b.h = clampF(o.optDouble("h", MIN_SHAPE), MIN_SHAPE, MAX_SHAPE_SIDE, MIN_SHAPE);
            }
            b.bw = clampF(o.optDouble("bw", DEF_BORDER), 1.0, 12.0, DEF_BORDER);
            // #v17: f exists for rect/ellipse only; a line keeps the Obj default and never emits f
            if (!"line".equals(k)) b.f = clampF(o.optDouble("f", DEF_FILL), 0.0, MAX_FILL, DEF_FILL);
        }
        return b;
    }

    /** #v13: "#RRGGBB" -> opaque ARGB, or def when the string is not a 6-digit hex colour. */
    private static int parseColorHex(String s, int def) {
        if (s == null) return def;
        String h = s.trim();
        if (h.startsWith("#")) h = h.substring(1);
        if (h.length() != 6) return def;
        for (int i = 0; i < 6; i++) {
            char c = h.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return def;
        }
        try {
            return 0xFF000000 | (int) Long.parseLong(h, 16);
        } catch (Throwable t) {
            return def;
        }
    }
}
