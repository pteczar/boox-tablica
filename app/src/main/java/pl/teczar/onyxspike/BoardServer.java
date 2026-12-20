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

/**
 * Minimal HTTP + SSE server.
 *
 * Serves the viewer page at "/" and streams stroke events at "/stream".
 * SSE is used instead of WebSocket on purpose: viewers are read-only, EventSource reconnects
 * on its own, and the whole thing needs no external dependency.
 */
public class BoardServer {
    private static final String TAG = "ONYXSPIKE";

    public interface HtmlSource { String html(); }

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
        final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
    }
    private static final int MAX_POINTS = 200_000;
    private final java.util.List<Stroke> history = new java.util.ArrayList<>();
    private volatile Stroke cur;
    private int historyPoints = 0;
    /** #16: last camera frame (visible world rect on the tablet) — replayed right after the snapshot. */
    private volatile String viewJson;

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
            String h; int guard = 0;
            while ((h = in.readLine()) != null && !h.isEmpty() && guard++ < 100) { }

            if (path.startsWith("/stream")) {
                OutputStream o = s.getOutputStream();
                o.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream; charset=utf-8\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: keep-alive\r\n"
                        + "Access-Control-Allow-Origin: *\r\n\r\n"
                        + "retry: 1000\n\n").getBytes(StandardCharsets.UTF_8));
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

    public void strokeStart(float x, float y, int color, float width, int page) {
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
                "{\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d}",
                strokeId, x, y, color & 0xFFFFFF, width, page));
    }

    public void strokePoint(float x, float y, float pressure) {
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

    public void strokeEnd() {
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
                        "data: {\"t\":\"start\",\"id\":%d,\"x\":%.1f,\"y\":%.1f,\"c\":\"#%06X\",\"w\":%.1f,\"pg\":%d,\"sn\":1}\n\n",
                        st.id, p0[0], p0[1], st.color & 0xFFFFFF, st.width, st.page));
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

    public void clear() {
        synchronized (history) { history.clear(); cur = null; historyPoints = 0; }
        enqueue("{\"t\":\"clear\"}");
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
