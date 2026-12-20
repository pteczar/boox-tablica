package pl.teczar.onyxspike;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * #24: tablet-side consumer of our own SSE stream.
 * The tablet keeps drawing locally; strokes drawn in a browser (origin "w") are replayed into
 * the ink surface so the board stays the single source of truth on both sides.
 */
public class BoardClient {
    private static final String TAG = "ONYXSPIKE";

    public interface Listener {
        void onStart(long id, float x, float y, int color, float w);
        void onPoint(long id, float x, float y);
        void onEnd(long id);
        void onDelete(long[] ids);
        void onClear();
    }

    private final String self;      // origin tag of our own strokes ("t" = tablet)
    private final Listener l;
    private volatile boolean running;
    private Thread th;
    private int port;
    private int pts = 0;
    private final java.util.HashSet<Long> active = new java.util.HashSet<>();

    public BoardClient(String self, Listener l) {
        this.self = self;
        this.l = l;
    }

    public void start(int port) {
        this.port = port;
        running = true;
        th = new Thread(this::loop, "board-client-in");
        th.setDaemon(true);
        th.start();
    }

    public void stop() {
        running = false;
        if (th != null) th.interrupt();
    }

    private void loop() {
        while (running) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/stream").openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(0);
                c.setRequestProperty("Accept", "text/event-stream");
                Log.i(TAG, "BOARD_CLIENT_UP");
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (running && (line = r.readLine()) != null) {
                    if (!line.startsWith("data: ")) continue;
                    try {
                        JSONObject m = new JSONObject(line.substring(6));
                        String t = m.optString("t");
                        if ("clear".equals(t)) { l.onClear(); continue; }
                        if ("del".equals(t)) {
                            JSONArray a = m.optJSONArray("ids");
                            if (a != null && a.length() > 0) {
                                long[] ids = new long[a.length()];
                                for (int i = 0; i < a.length(); i++) ids[i] = a.optLong(i);
                                l.onDelete(ids);
                            }
                            continue;
                        }
                        if (self.equals(m.optString("o", ""))) continue;   // our own strokes: already drawn
                        long id = m.optLong("id");
                        if ("start".equals(t)) {
                            active.add(id);
                            Log.i(TAG, "REMOTE_START id=" + id + " o=" + m.optString("o") + " x=" + m.optDouble("x") + " y=" + m.optDouble("y"));
                            l.onStart(id, (float) m.optDouble("x"), (float) m.optDouble("y"),
                                    parseColor(m.optString("c", "#000000")), (float) m.optDouble("w", 3));
                        } else if ("pt".equals(t)) {
                            if (!active.contains(id)) continue;      // pt/end carry no origin: ignore unknown ids
                            pts++;
                            l.onPoint(id, (float) m.optDouble("x"), (float) m.optDouble("y"));
                        } else if ("end".equals(t)) {
                            if (!active.remove(id)) continue;
                            Log.i(TAG, "REMOTE_END id=" + id + " pts=" + pts);
                            pts = 0;
                            l.onEnd(id);
                        }
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable t) {
                if (running) Log.w(TAG, "BOARD_CLIENT_ERR " + t);
            } finally {
                if (c != null) c.disconnect();
            }
            if (running) {
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private static int parseColor(String c) {
        try {
            return 0xFF000000 | Integer.parseInt(c.startsWith("#") ? c.substring(1) : c, 16);
        } catch (Throwable t) {
            return 0xFF000000;
        }
    }
}
