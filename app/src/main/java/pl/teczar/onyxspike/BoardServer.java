package pl.teczar.onyxspike;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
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
 */
public class BoardServer {
    private static final String TAG = "ONYXSPIKE";
    /** Bump whenever assets/viewer.html changes: stale tabs compare it with their own VER and reload. */
    public static final String UI_VERSION = "v11-20261220-cursors";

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
    }
    private volatile WebSink webSink;
    public void setWebSink(WebSink s) { webSink = s; }

    private final int port;
    private final HtmlSource html;
    private volatile boolean running;
    private ServerSocket server;
    private long strokeId = 0;

    // ---- #v10 caps and tunables ----
    private static final int MAX_BODY = 65_536;           // /api/stroke + /api/ev body cap (413)
    private static final int MAX_DEL_BODY = 4_000_000;    // /api/del keeps the old generous cap
    private static final int MAX_CUR_BODY = 1_024;        // /api/cur: one small cursor frame (413)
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
        final ArrayList<float[]> pts = new ArrayList<>();
    }
    private final List<Stroke> history = new ArrayList<>();
    private volatile Stroke cur;
    private int historyPoints = 0;
    /** #16: last camera frame (visible world rect on the tablet) — replayed right after the snapshot. */
    private volatile String viewJson;
    /** #28: live batched protocol — cid -> id and strokes still receiving points. */
    private final HashMap<String, Long> cidToId = new HashMap<>();
    private final HashMap<Long, Stroke> liveWeb = new HashMap<>();

    public BoardServer(int port, HtmlSource html) {
        this.port = port;
        this.html = html;
    }

    public int start() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port), 16);
        } catch (Throwable t) {
            Log.w(TAG, "SERVER_FAIL port=" + port + " " + t);
            return -1;
        }
        running = true;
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

                // #24/#25: web strokes arrive as JSON POSTs (world coords); /api/del erases strokes
                // #v11: /api/cur posts ephemeral cursor presence (never stored, never replayed)
                if (path.startsWith("/api/stroke") || path.startsWith("/api/del")
                        || path.startsWith("/api/ev") || path.startsWith("/api/cur")) {
                    boolean ev = path.startsWith("/api/ev");
                    boolean del = path.startsWith("/api/del");
                    boolean curReq = path.startsWith("/api/cur");
                    int bodyCap = curReq ? MAX_CUR_BODY : (del ? MAX_DEL_BODY : MAX_BODY);
                    if (!del && contentLength > bodyCap) {           // #v10: body cap -> 413 (/api/cur: 1 KB); /api/del still clamps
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
                    String ct = (ev || curReq) ? "application/json" : "text/plain";
                    String respBody;
                    if (curReq) {                                    // #v11: ephemeral, dispatched first
                        if (jo == null) { sendError(o, 400, "Bad Request", "bad_json"); break; }
                        acceptCur(payload);                           // never takes the history lock
                        respBody = "{\"ok\":true}";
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
                             String origin, String cid, String uid, boolean snap) {
        StringBuilder b = new StringBuilder(160);
        b.append("{\"t\":\"start\",\"seq\":").append(s)
                .append(",\"ep\":").append(epoch)
                .append(",\"id\":").append(id)
                .append(String.format(Locale.US, ",\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"%s\"",
                        x, y, color & 0xFFFFFF, w, pg, origin == null ? "t" : origin));
        if (cid != null && !cid.isEmpty()) b.append(",\"cid\":\"").append(cid).append('"');
        b.append(",\"uid\":\"").append(uid == null ? "" : uid).append('"');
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
        long s;
        synchronized (history) {
            strokeId++;
            Stroke st = new Stroke();
            st.id = strokeId; st.color = color; st.width = width; st.page = page;
            st.pts.add(new float[]{x, y, 0f});
            history.add(st);
            cur = st;
            trimHistoryLocked();
            s = ++seq;
            pushLocked(s, startJson(s, strokeId, x, y, color, width, page, "t", null, "", false));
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
        for (Stroke st : history) {
            if (st.pts.isEmpty()) continue;
            float[] p0 = st.pts.get(0);
            long s = ++seq;
            sb.append("id: ").append(s).append("\ndata: ")
                    .append(startJson(s, st.id, p0[0], p0[1], st.color, st.width, st.page, st.origin, null, st.uid, true))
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
                int pg = j.optInt("pg", 0);
                String uid = sanitizeUid(j.optString("uid", ""));
                Stroke st = new Stroke();
                st.color = color; st.width = w; st.page = pg; st.origin = "w"; st.uid = uid;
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
                            cid.replace("\"", ""), uid, false));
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

    /** #25: erases strokes by id (any author); broadcasts a "del" frame. */
    private synchronized boolean acceptDel(String body) {
        try {
            JSONArray ids = new JSONObject(body).optJSONArray("ids");
            if (ids == null || ids.length() == 0) return false;
            HashSet<Long> kill = new HashSet<>();
            for (int i = 0; i < ids.length(); i++) kill.add(ids.optLong(i));
            StringBuilder out = new StringBuilder();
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
                if (out.length() > 0) {
                    long s = ++seq;
                    pushLocked(s, String.format(Locale.US,
                            "{\"t\":\"del\",\"seq\":%d,\"ep\":%d,\"ids\":[%s]}", s, epoch, out));
                }
            }
            if (out.length() == 0) return true;
            Log.i(TAG, "WEB_DEL ids=" + out + " history=" + history.size());
            WebSink ws = webSink;
            if (ws != null) ws.del(kill.stream().mapToLong(Long::longValue).toArray());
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
            Stroke st = new Stroke();
            st.color = color; st.width = w; st.page = pg; st.origin = "w"; st.uid = uid;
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
                        cid.isEmpty() ? null : cid.replace("\"", ""), uid, false));
                for (int i = 1; i < st.pts.size(); i++) {
                    float[] p = st.pts.get(i);
                    long ps = ++seq;
                    pushLocked(ps, ptJson(ps, st.id, p[0], p[1], p[2]));
                }
                long es = ++seq;
                pushLocked(es, endJson(es, st.id));
            }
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
        WebSink ws = webSink;
        if (ws != null) ws.clr();
    }

    /** #16: visible world rectangle on the tablet, broadcast so viewers can follow the presenter. */
    public void setView(float x0, float y0, float x1, float y1) {
        String j = String.format(Locale.US,
                "{\"t\":\"view\",\"x0\":%.1f,\"y0\":%.1f,\"x1\":%.1f,\"y1\":%.1f}", x0, y0, x1, y1);
        viewJson = j;
        broadcastEphemeral(j);                         // #v10: view is ephemeral (no seq, not in ring)
    }

    public int clientCount() { return clients.size(); }

    public void stop() {
        running = false;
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
        WebSink ws = webSink;
        if (ws != null) for (Long id : dead) ws.end(id);
    }

    // ---- #v11: cursor sweep ----

    /** Daemon thread: 1 s tick, expires cursor presence older than 2 s and broadcasts "gone". */
    private void cursorSweepLoop() {
        while (running) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            if (running) sweepCursors();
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
}
