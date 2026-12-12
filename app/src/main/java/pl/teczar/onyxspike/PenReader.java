package pl.teczar.onyxspike;

import android.util.Log;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Czytnik rysika prosto z urzadzenia wejsciowego Wacoma.
 * Pomija podglad sprzetowy BOOX-a (to on rysowal "igielki"), wiec cala kreska jest nasza.
 * Urzadzenie: /dev/input/event5 "onyx_emp_Wacom I2C Digitizer".
 * ABS_X 0..20832 (os dluga), ABS_Y 0..15624, ABS_PRESSURE 0..4095.
 */
public class PenReader extends Thread {

    public interface Listener {
        void onDown(float x, float y, float pressure);
        void onMove(float x, float y, float pressure);
        void onUp(float x, float y, float pressure);
        /** Rysik wszedl w zasieg / wyszedl z zasiegu (bez dotyku) — do uzbrojenia sesji z wyprzedzeniem. */
        void onProximity(boolean near);
    }

    private static final String TAG = "ONYXSPIKE";
    private static final String DEV = "/dev/input/event5";

    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int ABS_X = 0, ABS_Y = 1, ABS_PRESSURE = 0x18, ABS_DISTANCE = 0x19;
    private static final int BTN_TOOL_BRUSH = 0x142, BTN_TOUCH = 0x14a;
    private static final int NEAR_IN = 110, NEAR_OUT = 140;   // progi ABS_DISTANCE (0..255)

    private final Listener listener;
    private final int viewW, viewH;
    private final float scaleX;   // rawY -> szerokosc ekranu (os ODWROCONA)
    private final float scaleY;   // rawX -> wysokosc PANELU (2480)
    private final float offsetY;  // panel 2480 vs widok: roznica to pasek statusu
    private volatile boolean running = true;
    private volatile boolean opened = false;
    private float latSum = 0f, latMax = 0f;
    private int latN = 0;

    /** RAW: ABS_X 0..20832 = os dluga panelu (2480), ABS_Y 0..15624 = szerokosc (1860, odwrocona). */
    public static volatile long lastKernelMs = 0;   // znacznik czasu ostatniego punktu (zegar jadra)

    public PenReader(Listener l, int viewW, int viewH, int panelH) {
        super("PenReader");
        this.listener = l;
        this.viewW = viewW;
        this.viewH = viewH;
        this.scaleX = viewW / 15624f;
        this.scaleY = panelH / 20832f;
        this.offsetY = panelH - viewH;
    }

    public boolean isOpened() { return opened; }

    @Override public void run() {
        FileInputStream in;
        try {
            in = new FileInputStream(DEV);
            opened = true;
            // #8: watek czytajacy rysik na priorytecie display — pierwsze zdarzenie nie czeka za tlem
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY); } catch (Throwable ignore) {}
            Log.i(TAG, "EVDEV_OPEN ok " + DEV);
        } catch (Throwable t) {
            Log.e(TAG, "EVDEV_OPEN fail " + t);
            return;
        }

        final byte[] buf = new byte[24];      // struct input_event (arm64)
        final ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        int x = 0, y = 0, pr = 0, dist = 255;
        boolean down = false, near = false;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;

        try {
            while (running) {
                if (readFully(in, buf) < 24) break;
                bb.clear();
                long sec = bb.getLong(0);
                long usec = bb.getLong(8);
                short type = bb.getShort(16);
                short code = bb.getShort(18);
                int value = bb.getInt(20);

                if (type == EV_ABS) {
                    if (code == ABS_X) x = value;
                    else if (code == ABS_Y) y = value;
                    else if (code == ABS_PRESSURE) pr = value;
                    else if (code == ABS_DISTANCE) {
                        dist = value;
                        if (!near && dist <= NEAR_IN) { near = true; Log.i(TAG, "PROX_IN dist=" + dist); listener.onProximity(true); }
                        else if (near && dist >= NEAR_OUT && !down) { near = false; Log.i(TAG, "PROX_OUT dist=" + dist); listener.onProximity(false); }
                    }
                } else if (type == EV_KEY && code == BTN_TOOL_BRUSH) {
                    if (value == 1 && !near) { near = true; Log.i(TAG, "PROX_IN brush dist=" + dist); listener.onProximity(true); }
                    else if (value == 0 && near && !down) { near = false; Log.i(TAG, "PROX_OUT brush dist=" + dist); listener.onProximity(false); }
                } else if (type == EV_KEY && code == BTN_TOUCH) {
                    if (value == 1 && !down) {
                        down = true;
                        minX = maxX = x; minY = maxY = y;
                        Log.i(TAG, "EVDEV_DOWN rawX=" + x + " rawY=" + y);
                        listener.onDown(sx(y), sy(x), norm(pr));
                    } else if (value == 0 && down) {
                        down = false;
                        listener.onUp(sx(y), sy(x), norm(pr));
                        Log.i(TAG, "EVDEV_UP rawX=" + x + " rawY=" + y
                                + " | zakres X " + minX + ".." + maxX + " Y " + minY + ".." + maxY);
                        if (latN > 0) {
                            Log.i(TAG, "EVDEV_LAT avg=" + String.format("%.1f", latSum / latN)
                                    + "ms max=" + String.format("%.1f", latMax) + "ms n=" + latN);
                            latSum = 0; latMax = 0; latN = 0;
                        }
                    }
                } else if (type == EV_SYN && code == 0 && down) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                    float lat = (float)(System.currentTimeMillis() - (sec * 1000L + usec / 1000L));
                    lastKernelMs = sec * 1000L + usec / 1000L;
                    latSum += lat; latN++;
                    if (lat > latMax) latMax = lat;
                    listener.onMove(sx(y), sy(x), norm(pr));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "EVDEV_READ stop " + t);
        } finally {
            try { in.close(); } catch (Throwable ignore) {}
            opened = false;
            Log.i(TAG, "EVDEV_STOP");
        }
    }

    private float sx(int rawY) { return (15624f - rawY) * scaleX; }   // os odwrocona
    private float sy(int rawX) { return rawX * scaleY - offsetY; }    // minus pasek statusu
    private float norm(int pr) { return Math.max(0f, Math.min(1f, pr / 4095f)); }

    private static int readFully(FileInputStream in, byte[] buf) throws java.io.IOException {
        int off = 0;
        while (off < 24) {
            int r = in.read(buf, off, 24 - off);
            if (r <= 0) return off;
            off += r;
        }
        return off;
    }

    public void shutdown() { running = false; }
}
