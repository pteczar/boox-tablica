package pl.teczar.onyxspike;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Minimal HTTP + SSE server.
 *
 * Serves the viewer page at "/" and streams stroke events at "/stream".
 * SSE is used instead of WebSocket on purpose: viewers are read-only, EventSource reconnects
 * on its own, and the whole thing needs no external dependency.
 */
public class BoardServer {
    private static final String TAG = "ONYXSPIKE";
    /** Bump whenever assets/viewer.html changes: stale tabs compare it with their own VER and reload. */
    public static final String UI_VERSION = "v9-20261220-live-ev";

    public interface HtmlSource { String html(); }

    /** #27: in-process delivery of browser strokes to the tablet (no localhost SSE hop). */
    public interface WebSink {
        void start(long id, float x, float y, int color, float w);
        void point(long id, float x, float y);
        void end(long id);
        void del(long[] ids);
        void clr();
    }
    private volatile WebSink webSink;
    public void setWebSink(WebSink s) { webSink = s; }

    private final int port;
    private final HtmlSource html;
    private volatile boolean running;
    private ServerSocket server;
    private long strokeId = 0;
    private final java.util.concurrent.BlockingQueue<String> queue =
            new java.util.concurrent.LinkedBlockingQueue<>(4096);
    private Thread writer;
    private long dropped = 0;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();

    /** #11: every finished stroke is kept so a viewer that joins (or reconnects) gets a snapshot. */
    private static final class Stroke {
        long id; int color; float width; int page;
        String origin = "t";          // #24: "t" tablet, "w" web
        final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
    }
    private static final int MAX_POINTS = 200_000;
    private final java.util.List<Stroke> history = new java.util.ArrayList<>();
    private volatile Stroke cur;
    private int historyPoints = 0;
    /** #16: last camera frame (visible world rect on the tablet) — replayed right after the snapshot. */
    private volatile String viewJson;
    /** #28: live batched protocol — cid -> id and strokes still receiving points. */
    private final java.util.HashMap<String, Long> cidToId = new java.util.HashMap<>();
    private final java.util.HashMap<Long, Stroke> liveWeb = new java.util.HashMap<>();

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
        writer = new Thread(this::writeLoop, "board-writer");
        writer.setDaemon(true);
        writer.start();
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

    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String request = in.readLine();
            if (request == null) { s.close(); return; }
            String[] parts = request.split(" ");
            String path = parts.length >= 2 ? parts[1] : "/";
            String h; int guard = 0; int contentLength = 0;
            while ((h = in.readLine()) != null && !h.isEmpty() && guard++ < 100) {
                if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    try { contentLength = Integer.parseInt(h.substring(15).trim()); } catch (Throwable ignore) { }
                }
            }

            // #24/#25: strokes drawn in a browser arrive as one JSON POST (world coords); /api/del erases strokes
            if (path.startsWith("/api/stroke") || path.startsWith("/api/del") || path.startsWith("/api/ev")) {
                if (contentLength > 4_000_000) contentLength = 4_000_000;
                char[] buf = new char[Math.max(0, contentLength)];
                int got = 0;
                while (got < contentLength) {
                    int n = in.read(buf, got, contentLength - got);     // ISO_8859_1 -> 1 char == 1 byte
                    if (n < 0) break;
                    got += n;
                }
                String payload = new String(buf, 0, got);
                boolean ok = path.startsWith("/api/del") ? acceptDel(payload)
                        : path.startsWith("/api/ev") ? acceptEv(payload)
                        : acceptWebStroke(payload);
                OutputStream o = s.getOutputStream();
                o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nAccess-Control-Allow-Origin: *\r\n"
                        + "Content-Length: 2\r\nConnection: close\r\n\r\n" + (ok ? "ok" : "no")).getBytes(StandardCharsets.UTF_8));
                o.flush();
                s.close();
                return;
            }

            if (path.startsWith("/stream")) {
                OutputStream o = s.getOutputStream();
                o.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream; charset=utf-8\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: keep-alive\r\n"
                        + "Access-Control-Allow-Origin: *\r\n\r\n"
                        + "retry: 1000\n\n").getBytes(StandardCharsets.UTF_8));
                o.write(("data: {\"t\":\"ver\",\"v\":\"" + UI_VERSION + "\"}\n\n").getBytes(StandardCharsets.UTF_8));
                // #11: snapshot first, then live events — the viewer never starts empty
                String snap = snapshot();
                if (!snap.isEmpty()) o.write(snap.getBytes(StandardCharsets.UTF_8));
                String vj = viewJson;
                if (vj != null) o.write(("data: " + vj + "\n\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
                clients.add(s);
                Log.i(TAG, "SSE_OPEN clients=" + clients.size() + " snapshot=" + snap.length() + "B");
                return;                       // socket stays open; writes come from broadcast()
            }

            byte[] body = html.html().getBytes(StandardCharsets.UTF_8);
            OutputStream o = s.getOutputStream();
            o.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/html; charset=utf-8\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(body);
            o.flush();
            s.close();
        } catch (Throwable t) {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /** Non-blocking enqueue — the pen thread must never wait on a socket. */
    private void enqueue(String json) {
        if (!queue.offer(json)) {
            dropped++;
            if (dropped % 50 == 1) Log.w(TAG, "STREAM_DROP dropped=" + dropped + " q=" + queue.size());
        }
    }

    private void writeLoop() {
        while (running) {
            String json;
            try {
                json = queue.poll(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) { return; }
            if (json == null) {                     // #11: keepalive comment, also detects dead clients
                for (Socket c : clients) {
                    try { c.getOutputStream().write(": ping\n\n".getBytes(StandardCharsets.UTF_8)); c.getOutputStream().flush(); }
                    catch (Throwable t) { clients.remove(c); Log.i(TAG, "SSE_DROP clients=" + clients.size()); }
                }
                continue;
            }
            byte[] data = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
            for (Socket c : clients) {
                try {
                    OutputStream o = c.getOutputStream();
                    o.write(data);
                    o.flush();
                } catch (Throwable t) {
                    clients.remove(c);
                    Log.i(TAG, "SSE_DROP clients=" + clients.size());
                }
            }
        }
    }

    public synchronized long strokeStart(float x, float y, int color, float width, int page) {
        strokeId++;
        Stroke st = new Stroke();
        st.id = strokeId; st.color = color; st.width = width; st.page = page;
        st.pts.add(new float[]{x, y, 0f});
        synchronized (history) {
            history.add(st);
            cur = st;
            trimHistoryLocked();
        }
        enqueue(String.format(Locale.US,
                "{\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"t\"}",
                strokeId, x, y, color & 0xFFFFFF, width, page));
        return strokeId;
    }

    public synchronized void strokePoint(float x, float y, float pressure) {
        Stroke st = cur;
        if (st != null) {
            synchronized (history) {
                st.pts.add(new float[]{x, y, pressure});
                historyPoints++;
            }
        }
        enqueue(String.format(Locale.US,
                "{\"t\":\"pt\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"pr\":%.2f}", strokeId, x, y, pressure));
    }

    public synchronized void strokeEnd() {
        cur = null;
        enqueue(String.format(Locale.US, "{\"t\":\"end\",\"id\":%d}", strokeId));
        if (strokeId % 10 == 0) {
            Log.i(TAG, "STREAM strokes=" + strokeId + " q=" + queue.size()
                    + " clients=" + clients.size() + " dropped=" + dropped
                    + " history=" + history.size() + " pts=" + historyPoints);
        }
    }

    /** Drops the oldest strokes when the history grows past the budget. */
    private void trimHistoryLocked() {
        while (historyPoints > MAX_POINTS && history.size() > 1) {
            Stroke old = history.remove(0);
            historyPoints -= old.pts.size();
        }
    }

    /** All strokes as SSE frames: start + points + end for each. Empty when nothing has been drawn. */
    private String snapshot() {
        StringBuilder sb = new StringBuilder(4096);
        synchronized (history) {
            for (Stroke st : history) {
                if (st.pts.isEmpty()) continue;
                float[] p0 = st.pts.get(0);
                sb.append(String.format(Locale.US,
                        "data: {\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"%s\",\"sn\":1}\n\n",
                        st.id, p0[0], p0[1], st.color & 0xFFFFFF, st.width, st.page, st.origin));
                for (int i = 1; i < st.pts.size(); i++) {
                    float[] p = st.pts.get(i);
                    sb.append(String.format(Locale.US,
                            "data: {\"t\":\"pt\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"pr\":%.2f}\n\n",
                            st.id, p[0], p[1], p[2]));
                }
                sb.append(String.format(Locale.US, "data: {\"t\":\"end\",\"id\":%d}\n\n", st.id));
            }
        }
        return sb.toString();
    }

    /**
     * #28: live batched stroke protocol (/api/ev). One JSON per request:
     *   {"t":"s","cid":..,"pg":0,"c":"#..","w":..,"pts":[[x,y],..]}   start (idempotent per cid)
     *   {"t":"p","cid":..,"off":N,"pts":[[x,y],..]}                   delta (off = points already sent)
     *   {"t":"e","cid":..}                                             end
     */
    private synchronized boolean acceptEv(String body) {
        try {
            JSONObject j = new JSONObject(body);
            String t = j.optString("t", "");
            String cid = j.optString("cid", "");
            if (cid.isEmpty()) return false;
            JSONArray pts = j.optJSONArray("pts");
            if ("s".equals(t)) {
                Long known = cidToId.get(cid);
                if (known != null) return true;                          // idempotent retry
                if (pts == null || pts.length() < 1) return false;
                int color = 0xFF000000 | (int) Long.parseLong(j.optString("c", "#111111").replace("#", ""), 16);
                float w = (float) j.optDouble("w", 3.0);
                int pg = j.optInt("pg", 0);
                Stroke st = new Stroke();
                st.color = color; st.width = w; st.page = pg; st.origin = "w";
                synchronized (history) {
                    st.id = ++strokeId;
                    addPtsLocked(st, pts, 0);
                    history.add(st);
                    trimHistoryLocked();
                }
                if (cidToId.size() > 1024) cidToId.clear();
                cidToId.put(cid, st.id);
                liveWeb.put(st.id, st);
                float[] p0 = st.pts.get(0);
                enqueue(String.format(Locale.US,
                        "{\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"w\",\"cid\":\"%s\"}",
                        st.id, p0[0], p0[1], color & 0xFFFFFF, w, pg, cid.replace("\"", "")));
                for (int i = 1; i < st.pts.size(); i++) emitPt(st.id, st.pts.get(i));
                WebSink ws = webSink;
                if (ws != null) {
                    ws.start(st.id, p0[0], p0[1], color, w);
                    for (int i = 1; i < st.pts.size(); i++) ws.point(st.id, st.pts.get(i)[0], st.pts.get(i)[1]);
                }
                Log.i(TAG, "EV_START id=" + st.id + " cid=" + cid + " pts=" + st.pts.size());
                return true;
            }
            Long id = cidToId.get(cid);
            if (id == null) return true;                                 // unknown cid: ignore
            Stroke st = liveWeb.get(id);
            if ("p".equals(t)) {
                if (st == null || pts == null || pts.length() == 0) return true;
                int off = j.optInt("off", -1);
                int skip = 0;
                if (off >= 0) skip = Math.max(0, st.pts.size() - off);   // apply only the unseen suffix
                if (skip >= pts.length()) return true;
                java.util.ArrayList<float[]> added = new java.util.ArrayList<>();
                synchronized (history) {
                    int before = st.pts.size();
                    addPtsLocked(st, pts, skip);
                    for (int i = before; i < st.pts.size(); i++) added.add(st.pts.get(i));
                }
                for (float[] p : added) emitPt(st.id, p);
                WebSink ws = webSink;
                if (ws != null) for (float[] p : added) ws.point(st.id, p[0], p[1]);
                return true;
            }
            if ("e".equals(t)) {
                liveWeb.remove(id);
                enqueue(String.format(Locale.US, "{\"t\":\"end\",\"id\":%d}", id));
                WebSink ws = webSink;
                if (ws != null) ws.end(id);
                Log.i(TAG, "EV_END id=" + id + " pts=" + (st != null ? st.pts.size() : -1));
                return true;
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "EV fail " + t);
            return false;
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

    private void emitPt(long id, float[] p) {
        enqueue(String.format(Locale.US, "{\"t\":\"pt\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"pr\":%.2f}", id, p[0], p[1], p[2]));
    }

    /** #25: erases strokes by id (any author); broadcasts a "del" frame. */
    private synchronized boolean acceptDel(String body) {
        try {
            JSONArray ids = new JSONObject(body).optJSONArray("ids");
            if (ids == null || ids.length() == 0) return false;
            java.util.HashSet<Long> kill = new java.util.HashSet<>();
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
            }
            if (out.length() == 0) return true;
            String frame = "{\"t\":\"del\",\"ids\":[" + out + "]}";
            enqueue(frame);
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
            Stroke st = new Stroke();
            st.color = color; st.width = w; st.page = pg; st.origin = "w";
            synchronized (history) {
                st.id = ++strokeId;
                for (int i = 0; i < pts.length(); i++) {
                    JSONArray q = pts.optJSONArray(i);
                    if (q == null) continue;
                    st.pts.add(new float[]{(float) q.optDouble(0), (float) q.optDouble(1), 0.5f});
                    historyPoints++;
                }
                history.add(st);
                trimHistoryLocked();
            }
            float[] p0 = st.pts.get(0);
            String cidJson = cid.isEmpty() ? "" : String.format(Locale.US, ",\"cid\":\"%s\"", cid.replace("\"", ""));
            enqueue(String.format(Locale.US,
                    "{\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"o\":\"w\"%s}",
                    st.id, p0[0], p0[1], color & 0xFFFFFF, w, pg, cidJson));
            for (int i = 1; i < st.pts.size(); i++) {
                float[] p = st.pts.get(i);
                enqueue(String.format(Locale.US,
                        "{\"t\":\"pt\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"pr\":%.2f}",
                        st.id, p[0], p[1], p[2]));
            }
            enqueue(String.format(Locale.US, "{\"t\":\"end\",\"id\":%d}", st.id));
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
        synchronized (history) { history.clear(); cur = null; historyPoints = 0; }
        enqueue("{\"t\":\"clear\"}");
        WebSink ws = webSink;
        if (ws != null) ws.clr();
    }

    /** #16: visible world rectangle on the tablet, broadcast so viewers can follow the presenter. */
    public void setView(float x0, float y0, float x1, float y1) {
        String j = String.format(Locale.US,
                "{\"t\":\"view\",\"x0\":%.1f,\"y0\":%.1f,\"x1\":%.1f,\"y1\":%.1f}", x0, y0, x1, y1);
        viewJson = j;
        enqueue(j);
    }

    public int clientCount() { return clients.size(); }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignore) { }
        for (Socket c : clients) { try { c.close(); } catch (Throwable ignore) { } }
        clients.clear();
        Log.i(TAG, "SERVER_DOWN");
    }
}
