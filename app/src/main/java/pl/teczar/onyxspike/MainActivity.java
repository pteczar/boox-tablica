package pl.teczar.onyxspike;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.android.sdk.api.data.model.StrokeConfig;
import com.onyx.android.sdk.api.device.EpdDeviceManager;
import com.onyx.android.sdk.api.device.epd.EpdController;
import com.onyx.android.sdk.api.device.epd.UpdateMode;
import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.RawInputCallback;
import com.onyx.android.sdk.pen.TouchHelper;
import com.onyx.android.sdk.pen.data.TouchPointList;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * v8: SurfaceView + FEATURE_APP_PEN_TOUCH_RENDER + render=true (konfiguracja, ktora na 4.2.1
 * dawala punkty) na firmware 4.3.1 z odblokowanym hidden API. Cel: sprawdzic, czy wracaja callbacki.
 */
public class MainActivity extends Activity {

    private static final String TAG = "ONYXSPIKE";

    private TouchHelper touchHelper;
    private InkSurface surface;
    private TextView hud;
    private TextView cursorChip;                         // v10: remote "<name> is drawing..." label
    private final Runnable cursorChipHide = new Runnable() {
        @Override public void run() {
            if (cursorChip != null) cursorChip.setVisibility(View.GONE);
        }
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile int moves = 0, lists = 0, totalPts = 0;
    private volatile long tBegin = 0, tEnd = 0;
    private volatile boolean surfaceReady = false, inited = false;
    private volatile boolean gestureActive = false;      // #16: two-finger pan/zoom in progress

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout root = new FrameLayout(this);
        surface = new InkSurface(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));

        hud = new TextView(this);
        hud.setTextColor(Color.rgb(200, 0, 0));
        hud.setTextSize(19f);
        hud.setPadding(26, 22, 26, 22);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-2, -2);
        hp.gravity = Gravity.TOP | Gravity.START;
        root.addView(hud, hp);

        Button bStyle = new Button(this);
        bStyle.setText("STYL");
        bStyle.setAllCaps(false);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(260, 150);
        bp.gravity = Gravity.TOP | Gravity.END;
        bp.topMargin = 20; bp.rightMargin = 20;
        bStyle.setOnClickListener(v -> cycleStyle());
        styleBtn = bStyle;
        bStyle.setText("STYL 1/" + STYLES.length + " PENCIL");
        root.addView(bStyle, bp);

        Button bCal = new Button(this);
        bCal.setText("KAL\n4 offsety");
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(300, 220);
        cp.gravity = Gravity.TOP | Gravity.END;
        cp.topMargin = 190; cp.rightMargin = 20;
        bCal.setOnClickListener(v -> surface.calibOffset());
        root.addView(bCal, cp);

        Button bReg = new Button(this);
        bReg.setText("REGION\nOFF");
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(300, 200);
        rp.gravity = Gravity.TOP | Gravity.END;
        rp.topMargin = 430; rp.rightMargin = 20;
        bReg.setOnClickListener(v -> { toggleRegion(); bReg.setText(regionOn ? "REGION\nON" : "REGION\nOFF"); });
        root.addView(bReg, rp);

        Button bQr = new Button(this);
        bQr.setText("QR");
        bQr.setAllCaps(false);
        FrameLayout.LayoutParams qp = new FrameLayout.LayoutParams(260, 150);
        qp.gravity = Gravity.TOP | Gravity.START;
        qp.topMargin = 130; qp.leftMargin = 20;
        bQr.setOnClickListener(v -> showQr());
        root.addView(bQr, qp);

        // v10: one non-moving presence chip ("<name> is drawing..."). Plain text only - no bitmap
        // write, no EpdController call, no camScale: nothing here can ever move a pixel on e-ink.
        cursorChip = new TextView(this);
        cursorChip.setTextColor(Color.WHITE);
        cursorChip.setTextSize(13f);
        cursorChip.setGravity(Gravity.CENTER);
        cursorChip.setPadding(10, 6, 10, 6);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setShape(GradientDrawable.RECTANGLE);
        chipBg.setCornerRadius(16f);
        chipBg.setColor(0xCC202020);
        cursorChip.setBackground(chipBg);
        cursorChip.setVisibility(View.GONE);
        FrameLayout.LayoutParams chipP = new FrameLayout.LayoutParams(-2, -2);
        chipP.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        chipP.topMargin = 120;
        root.addView(cursorChip, chipP);

        setContentView(root);
        ui.post(hudTick);
        ui.post(postTick);
    }

    private static final int[] STYLES = {
            TouchHelper.STROKE_STYLE_PENCIL,
            TouchHelper.STROKE_STYLE_FOUNTAIN,
            TouchHelper.STROKE_STYLE_MARKER,
            TouchHelper.STROKE_STYLE_SQUARE_PEN,
            TouchHelper.STROKE_STYLE_NEO_BRUSH,
            TouchHelper.STROKE_STYLE_CHARCOAL,
            TouchHelper.STROKE_STYLE_CHARCOAL_V2,
    };
    private static final String[] STYLE_NAMES = {"PENCIL","FOUNTAIN","MARKER","SQUARE","BRUSH","CHARCOAL","CHARCOAL2"};
    private int styleIdx = 0;

    private void cycleStyle() {
        styleIdx = (styleIdx + 1) % STYLES.length;
        if (touchHelper == null) return;
        try {
            touchHelper.setStrokeStyle(STYLES[styleIdx]);
            touchHelper.setStrokeWidth(3f);
            touchHelper.setStrokeColor(Color.BLACK);
            Log.i(TAG, "STYLE_SET " + STYLE_NAMES[styleIdx]);
        } catch (Throwable t) { Log.w(TAG, "STYLE_SET fail " + t); }
        hudStyle = (styleIdx + 1) + "/" + STYLES.length + " " + STYLE_NAMES[styleIdx];
        if (styleBtn != null) styleBtn.setText("STYL " + (styleIdx + 1) + "/" + STYLES.length + "\n" + STYLE_NAMES[styleIdx]);
    }
    private Button styleBtn;
    private volatile String hudStyle = "1/" + STYLES.length + " PENCIL";

    @Override protected void onPause() {
        super.onPause();
        closeSession("pause");
        if (board != null) {
            try { board.saveNow(); } catch (Throwable t) { Log.w(TAG, "BOARD_SAVE fail " + t); }
            board.stop();
            board = null;
        }
        if (penReader != null) { penReader.shutdown(); penReader = null; }
        try { EpdController.setDisplayScheme(EpdController.SCHEME_NORMAL); } catch (Throwable ignore) {}
        stopPen();
    }

    /** Po powrocie do aplikacji trzeba NA NOWO otworzyc tor pióra - inaczej rysowanie jest martwe. */
    @Override protected void onResume() {
        super.onResume();
        if (surfaceReady) {
            inited = false;
            maybeInit();
        }
    }

    @Override protected void onDestroy() {
        stopPen();
        super.onDestroy();
    }

    /** Oficjalne zamkniecie toru: bez tego sterownik zostaje w trybie rysowania z ostatnim obrazem. */
    private void stopPen() {
        try {
            if (touchHelper != null) {
                touchHelper.setRawDrawingEnabled(false);
                touchHelper.closeRawDrawing();
                Log.i(TAG, "V9_PEN_CLOSED");
            }
        } catch (Throwable t) {
            Log.w(TAG, "V9_PEN_CLOSE fail " + t);
        }
    }

    private static final boolean USE_EVDEV = true;    // PUSH: rysik czytamy sami, podglad sterownika OFF
    private static final boolean LIVE_PARTIAL = true;  // ...i jednoczesnie nasza czysta linia do warstwy dla widzow
    private static final boolean PUSH = true;          // E5: wypychamy NASZE piksele do warstwy odrecznej
    private static final int PUSH_OX = 0, PUSH_OY = 62; // #1: widok zaczyna sie 62 px pod gora ekranu (pasek statusu)
    private boolean pushSession = false;
    private volatile long tDownNs = 0;
    private volatile boolean penDownNow = false;

    /** #8: sesja odreczna trzymana na stale (jak w natywnych Notes) — zamykana przy onPause. */
    private static final boolean SESSION_ALWAYS = true;    // #8: sesja otwarta bez timera (jak natywne Notes)

    /** Uzbrojenie sesji odrecznej + pomiar kosztu (ARM_MS). */
    private boolean armSession(String why) {
        long t0 = System.nanoTime();
        try {
            EpdController.setScreenHandWritingPenState(surface, 1);
            EpdController.enterScribbleMode(surface);
            pushSession = true;
            long ms = (System.nanoTime() - t0) / 1000000L;
            Log.i(TAG, "ARM_MS why=" + why + " ms=" + ms + " state=" + EpdController.getPenState());
            return true;
        } catch (Throwable t) { Log.w(TAG, "ARM fail " + t); return false; }
    }

    private void closeSession(String why) {
        if (!pushSession) return;
        pushSession = false;
        try {
            EpdController.setScreenHandWritingPenState(surface, 3);
            EpdController.setScreenHandWritingPenState(surface, 0);
            EpdController.leaveScribbleMode(surface);
            Log.i(TAG, "SESSION leave why=" + why);
        } catch (Throwable t) { Log.w(TAG, "SESSION leave fail " + t); }
    }

    private final Runnable pushSessionEnd = new Runnable() {
        @Override public void run() {
            if (!pushSession) return;
            pushSession = false;
            try {
                EpdController.setScreenHandWritingPenState(surface, 3);
                EpdController.setScreenHandWritingPenState(surface, 0);
                EpdController.leaveScribbleMode(surface);
                Log.i(TAG, "PUSH_SESSION leave");
            } catch (Throwable t) { Log.w(TAG, "PUSH_SESSION leave fail " + t); }
        }
    };
    private PenReader penReader;
    private BoardServer board;
    private int boardPort = 0;
    private volatile long lastNotesReqMs = 0;   // v10: WebSink.notesChanged() throttle (at most one refetch per 300 ms)

    /** #11: dialog with a QR code pointing at the viewer page. */
    private void showQr() {
        if (board == null || boardPort <= 0) {
            Log.w(TAG, "QR_NOT_READY");
            return;
        }
        String url = "http://" + localIp() + ":" + boardPort + "/";
        try {
            java.util.Map<com.google.zxing.EncodeHintType, Object> hints =
                    new java.util.EnumMap<>(com.google.zxing.EncodeHintType.class);
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 700, 700, hints);
            Bitmap bmp = Bitmap.createBitmap(700, 700, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < 700; y++) {
                for (int x = 0; x < 700; x++) {
                    bmp.setPixel(x, y, m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            LinearLayout ll = new LinearLayout(this);
            ll.setOrientation(LinearLayout.VERTICAL);
            ll.setPadding(30, 30, 30, 30);
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            ll.addView(iv, new LinearLayout.LayoutParams(700, 700));
            TextView tv = new TextView(this);
            tv.setText(url);
            tv.setTextSize(22f);
            tv.setTextColor(Color.BLACK);
            tv.setPadding(0, 20, 0, 0);
            ll.addView(tv);
            new AlertDialog.Builder(this).setView(ll).setPositiveButton("ZAMKNIJ", null).show();
            Log.i(TAG, "QR_SHOWN " + url);
        } catch (Throwable t) {
            Log.w(TAG, "QR_FAIL " + t);
        }
    }

    /** P1: starts the HTTP+SSE server that serves the viewer page and streams strokes. */
    private void startBoard() {
        if (board != null) return;
        try {
            java.io.InputStream is = getAssets().open("viewer.html");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            final String html = bos.toString("UTF-8")
                    .replace("{{W}}", String.valueOf(surface.getWidth()))
                    .replace("{{H}}", String.valueOf(surface.getHeight()));
            java.io.File boardDir = new java.io.File(getFilesDir(), "board");
            if (!boardDir.isDirectory() && !boardDir.mkdirs()) {
                Log.w(TAG, "BOARD_DIR fail " + boardDir);
            }
            board = new BoardServer(8080, () -> html, boardDir);
            int p = board.start();
            boardPort = p;
            Log.i(TAG, "BOARD_URL http://" + localIp() + ":" + p + "/");
            if (surface != null) surface.notifyView();            // #16: widzowie startuja z widokiem tabletu
            board.setWebSink(new BoardServer.WebSink() {          // #27: in-process queue, no localhost SSE loop
                @Override public void start(long id, float x, float y, int color, float w) {
                    if (surface != null) surface.qStart(id, x, y, color, w);
                }
                @Override public void point(long id, float x, float y) {
                    if (surface != null) surface.qPoint(id, x, y);
                }
                @Override public void end(long id) {
                    if (surface != null) surface.qEnd(id);
                }
                @Override public void del(long[] ids) {
                    if (surface != null) surface.qDelete(ids);
                }
                @Override public void clr() {
                    if (surface != null) surface.qClear();
                }
                // v10: remote presence only - a non-moving label, never a pixel on the e-ink buffer.
                @Override public void cursor(String name) {
                    if (penDownNow) return;                  // the tablet pen has priority: never steal attention mid-stroke
                    final String who = (name == null) ? "" : name;
                    ui.post(() -> {
                        if (cursorChip == null) return;
                        if (penDownNow) return;
                        cursorChip.setText(who + " is drawing...");
                        cursorChip.setVisibility(View.VISIBLE);
                        ui.removeCallbacks(cursorChipHide);
                        ui.postDelayed(cursorChipHide, 2500);
                    });
                }
                // v10: sticky notes changed on the board. Throttled to one refetch per 300 ms; the
                // refetch itself runs on the render thread's background fetch (never here).
                @Override public void notesChanged() {
                    long now = System.currentTimeMillis();
                    if (now - lastNotesReqMs < 300) return;
                    lastNotesReqMs = now;
                    ui.post(() -> { if (surface != null) surface.requestNotesRefresh(); });
                }
            });
            if (surface != null) surface.requestNotesRefresh();     // v10: pick up notes already on the board
        } catch (Throwable t) {
            Log.w(TAG, "BOARD_FAIL " + t);
        }
    }

    /** Self-test: emits one synthetic stroke through the same path the pen uses. */
    private void demoStroke() {
        if (surface == null) return;
        float cx = surface.getWidth() * 0.5f, cy = surface.getHeight() * 0.35f;
        float x0 = cx - 300f;
        surface.begin(x0, cy);
        if (board != null) surface.setStrokeId(board.strokeStart(surface.wx(x0), surface.wy(cy), 0x000000, 3f / surface.camScale, 0));
        for (int i = 1; i <= 120; i++) {
            float x = x0 + i * 5f;
            float y = cy + (float) Math.sin(i / 8.0) * 90f;
            surface.move(x, y, 0.5f);
            if (board != null) board.strokePoint(surface.wx(x), surface.wy(y), 0.5f);
        }
        surface.end(x0 + 600f, cy);
        if (board != null) board.strokeEnd();
        Log.i(TAG, "DEMO_STROKE sent points=121");
    }

    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Throwable ignore) { }
        return "0.0.0.0";
    }

    private final PenReader.Listener penListener = new PenReader.Listener() {
        @Override public void onDown(float x, float y, float pr) {
            if (gestureActive) return;                         // #16: gest dwoma palcami ma pierwszenstwo
            ui.removeCallbacks(pushSessionEnd);
            penDownNow = true;
            tDownNs = System.nanoTime();
            if (PUSH && !pushSession) armSession("pen-down");
            if (PUSH && pushSession) {
                try { EpdController.setScreenHandWritingPenState(surface, 2); }
                catch (Throwable t) { Log.w(TAG, "PEN_STATE2 fail " + t); }
            }
            if (surface != null) surface.begin(x, y);
            if (board != null) surface.setStrokeId(board.strokeStart(surface.wx(x), surface.wy(y), 0x000000, 3f / surface.camScale, 0));   // #16: world coords, #25: id
        }
        @Override public void onMove(float x, float y, float pr) {
            if (gestureActive) return;
            moves++;
            if (surface != null) surface.move(x, y, pr);
            if (PUSH && surface != null) surface.pushNow();   // REFERENCJA: kafle w trakcie kreski
            if (board != null) board.strokePoint(surface.wx(x), surface.wy(y), pr);    // #16: world coords
        }
        @Override public void onUp(float x, float y, float pr) {
            if (gestureActive) return;
            tEnd = System.currentTimeMillis();
            penDownNow = false;
            if (surface != null) surface.end(x, y);
            if (PUSH && surface != null) surface.pushNow();   // utrwal kreske w warstwie raz, po odlozeniu
            if (board != null) board.strokeEnd();              // P1: domknij kreske u widzow
            if (PUSH) {
                if (SESSION_ALWAYS) {
                    try { EpdController.setScreenHandWritingPenState(surface, 1); }
                    catch (Throwable t) { Log.w(TAG, "PEN_STATE1 fail " + t); }
                } else {
                    // sesja trzymana dopoki rysik jest w zasiegu; wyjscie z zasiegu zamknie ja po 500 ms
                    try { EpdController.setScreenHandWritingPenState(surface, 1); }
                    catch (Throwable t) { Log.w(TAG, "PEN_STATE1 fail " + t); }
                    ui.removeCallbacks(pushSessionEnd);
                    ui.postDelayed(pushSessionEnd, 90000);   // watchdog: rysik lezy obok, nie uzbrajaj wiecznie
                }
            }
        }
        @Override public void onProximity(boolean near) {
            if (!PUSH) return;
            if (near) {
                ui.removeCallbacks(pushSessionEnd);
                if (!pushSession) armSession("hover");     // uzbrojenie zanim grot dotknie szkla
            } else {
                if (penDownNow) return;                    // NIE zamykaj sesji w trakcie pisania (odswiezenie zjada tusz)
                if (SESSION_ALWAYS) return;                // sesja trzymana bez timera — proximity nic nie zamyka
                ui.removeCallbacks(pushSessionEnd);
                ui.postDelayed(pushSessionEnd, 800);       // grace po odlozeniu rysika
            }
        }
    };
    private volatile boolean regionOn = false;

    /** TEST: konfiguracja warstwy odrecznej sterownika (styl, szerokosc, kolor). */
    private void toggleRegion() {
        Rect r = new Rect(0, 0, Math.max(1, surface.getWidth()), Math.max(1, surface.getHeight()));
        try {
            if (!regionOn) {
                StrokeConfig sc = new StrokeConfig();
                sc.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL);
                sc.setStrokeWidth(2.2f);
                sc.setStrokeColor(Color.BLACK);
                sc.setParams(new float[]{2.2f});
                EpdController.setScreenHandWritingRegionConfig(r, new StrokeConfig[]{sc});
                regionOn = true;
                Log.i(TAG, "REGION_SET ok style=" + sc.getStrokeStyle() + " w=" + sc.getStrokeWidth());
            } else {
                EpdController.setScreenHandWritingRegionConfig(r, new StrokeConfig[]{});
                regionOn = false;
                Log.i(TAG, "REGION_SET clear");
            }
        } catch (Throwable t) {
            Log.w(TAG, "REGION_SET fail " + t);
        }
    }

    private final Runnable postTick = new Runnable() {
        @Override public void run() {
            ui.postDelayed(this, 1000);
        }
    };

    private final Runnable hudTick = new Runnable() {
        @Override public void run() {
            hud.setText(String.format(Locale.US,
                    "v16 · STYL: %s\nRUCH %d | LISTY %d | PKT %d\nBEGIN %d END %d (%d ms)",
                    hudStyle, moves, lists, totalPts, tBegin, tEnd,
                    (tBegin > 0 && tEnd > 0) ? (tEnd - tBegin) : 0));
            ui.postDelayed(this, 250);
        }
    };

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) maybeInit();
    }

    private void maybeInit() {
        if (!surfaceReady || inited) return;
        inited = true;
        ui.postDelayed(this::initPen, 300);
    }

    private void initPen() {
        try {
            if (USE_EVDEV) {
                // Sciezka bez podgladu sprzetowego: czytamy rysik z /dev/input/event5 i rysujemy sami.
                try {
                    EpdController.setDisplayScheme(EpdController.SCHEME_SCRIBBLE);
                    Log.i(TAG, "SCHEME_SCRIBBLE ok");
                } catch (Throwable t) { Log.w(TAG, "SCHEME_SCRIBBLE fail " + t); }
                try {
                    EpdDeviceManager.setUpdateMode(surface, UpdateMode.ANIMATION);
                    Log.i(TAG, "VIEW_MODE animation ok");
                } catch (Throwable t) { Log.w(TAG, "VIEW_MODE animation fail " + t); }
                if (penReader == null || !penReader.isAlive()) {
                    penReader = new PenReader(penListener, surface.getWidth(), surface.getHeight(), 2480);
                    penReader.start();
                }
                Log.i(TAG, "EVDEV_INIT w=" + surface.getWidth() + " h=" + surface.getHeight());
                startBoard();                                        // P1: serwer dla widzow
                if (getIntent() != null && getIntent().getBooleanExtra("demo", false)) {
                    ui.postDelayed(this::demoStroke, 3000);          // samotest strumienia bez rysika
                }
                if (getIntent() != null && getIntent().getBooleanExtra("zoomtest", false)) {
                    ui.postDelayed(() -> { if (surface != null) surface.setCamera(0.5f, 700f, 500f); }, 6000);
                }
                if (PUSH && SESSION_ALWAYS) {
                    ui.postDelayed(() -> {
                        armSession("init");
                        ui.postDelayed(() -> { if (surface != null) surface.warmUp(); }, 200);   // #8: rozgrzej panel
                    }, 500);
                }
                return;
            }
            if (touchHelper == null) {
                touchHelper = TouchHelper.create(surface, TouchHelper.FEATURE_APP_PEN_TOUCH_RENDER, callback);
            }
            try {
                touchHelper.setFilterRepeatMovePoint(true);   // filtr powtarzajacych sie/skokowych punktow digitizera
                Log.i(TAG, "V12_FILTER ok");
            } catch (Throwable t) { Log.w(TAG, "V12_FILTER fail " + t); }

            // Reset po poprzednim uruchomieniu (zabity proces nie zdazyl zamknac toru pióra).
            try {
                touchHelper.setRawDrawingEnabled(false);
                touchHelper.closeRawDrawing();
                Log.i(TAG, "V9_STALE_RESET ok");
            } catch (Throwable t) { Log.w(TAG, "V9_STALE_RESET fail " + t); }
            touchHelper.setStrokeWidth(3f);
            touchHelper.setStrokeColor(Color.BLACK);
            try { touchHelper.setLimitRect(new Rect(0, 0, surface.getWidth(), surface.getHeight()), Collections.emptyList()); } catch (Throwable ignore) {}
            touchHelper.openRawDrawing();
            touchHelper.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL);
            touchHelper.setStrokeWidth(3f);
            touchHelper.setStrokeColor(Color.BLACK);
            touchHelper.setRawDrawingRenderEnabled(false);   // wersja, w ktorej PO ODLOZENIU rysika bylo czysto
            touchHelper.setRawDrawingEnabled(true);
            try { touchHelper.setSingleRegionMode(); } catch (Throwable ignore) {}

            // TRZY DZWIGNIE: koniec przekazywania zdarzen do widoku, odswiezenie po uniesieniu, cienka kreska.
            try {
                touchHelper.setPostInputEvent(false);
                Log.i(TAG, "LEVER postInputEvent=false ok");
            } catch (Throwable t) { Log.w(TAG, "LEVER postInputEvent fail " + t); }
            try {
                touchHelper.setPenUpRefreshEnabled(true);
                touchHelper.setPenUpRefreshTimeMs(0);
                Log.i(TAG, "LEVER penUpRefresh=true ok");
            } catch (Throwable t) { Log.w(TAG, "LEVER penUpRefresh fail " + t); }
            try {
                touchHelper.setStrokeWidth(2.2f);
                Log.i(TAG, "LEVER width=2.2 ok");
            } catch (Throwable t) { Log.w(TAG, "LEVER width fail " + t); }
            // REGION zostaje OFF - wlaczany recznie przyciskiem (wariant C bez kombinowania ze stylem warstwy)

            Log.i(TAG, "V8_INIT created=" + touchHelper.isRawDrawingCreated()
                    + " in=" + touchHelper.isRawDrawingInputEnabled()
                    + " rnd=" + touchHelper.isRawDrawingRenderEnabled());

            // Wyczysc duchy po poprzednich uruchomieniach / poprzednich rysunkach.
            try {
                EpdController.invalidate(surface, UpdateMode.GC);
                Log.i(TAG, "V8_GC_CLEAR ok");
            } catch (Throwable t) { Log.w(TAG, "V8_GC_CLEAR fail " + t); }

            // Glebsze czyszczenie: pelny refresh calej powierzchni (duchy + warstwa pióra).
            ui.postDelayed(() -> {
                try {
                    surface.renderAll();
                    EpdController.refreshScreen(surface, UpdateMode.GC);
                    Log.i(TAG, "V9_FULL_CLEAR ok");
                } catch (Throwable t) { Log.w(TAG, "V9_FULL_CLEAR fail " + t); }
            }, 400);
        } catch (Throwable t) {
            Log.e(TAG, "V8_INIT FAIL", t);
            hud.setText("V8_INIT FAIL: " + t);
        }
    }

    private final RawInputCallback callback = new RawInputCallback() {
        @Override public void onBeginRawDrawing(boolean b, TouchPoint p) {
            tBegin = System.currentTimeMillis();
            try {
                EpdController.setScreenHandWritingPenState(surface, 1);   // PEN_START
                EpdController.setScreenHandWritingPenState(surface, 2);   // PEN_DRAWING
            } catch (Throwable t) { Log.w(TAG, "PENSTATE_START fail " + t); }
            surface.begin(p.getX(), p.getY());
            Log.i(TAG, "V8_BEGIN x=" + p.getX() + " y=" + p.getY() + " pr=" + p.getPressure());
        }
        @Override public void onEndRawDrawing(boolean b, TouchPoint p) {
            tEnd = System.currentTimeMillis();
            // Klucz stanu, ktory chwaliles: zamrazamy podglad sprzetowy, zeby nie zostawal na panelu.
            try { touchHelper.setRawDrawingEnabled(false); } catch (Throwable ignore) {}
            surface.end(p.getX(), p.getY());
            // PEN_PAUSE (3): wg dokumentacji zatrzymuje warstwe pióra bez zostawiania sladow.
            try {
                EpdController.setScreenHandWritingPenState(surface, 3);
                Log.i(TAG, "PENSTATE_PAUSE ok state=" + EpdController.getPenState());
            } catch (Throwable t) { Log.w(TAG, "PENSTATE_PAUSE fail " + t); }
            Log.i(TAG, "V10_END ms=" + (tEnd - tBegin));
            ui.postDelayed(() -> {
                try { touchHelper.setRawDrawingEnabled(true); } catch (Throwable ignore) {}
            }, 150);
        }
        @Override public void onRawDrawingTouchPointMoveReceived(TouchPoint p) {
            moves++;
            surface.move(p.getX(), p.getY(), p.getPressure());
            if (moves % 200 == 0) Log.i(TAG, "V8_MOVE #" + moves);
        }
        @Override public void onRawDrawingTouchPointListReceived(TouchPointList list) {
            lists++; totalPts += list.size();
            Log.i(TAG, "V8_LIST #" + lists + " pts=" + list.size());
        }
        @Override public void onBeginRawErasing(boolean b, TouchPoint p) { }
        @Override public void onEndRawErasing(boolean b, TouchPoint p) { }
        @Override public void onRawErasingTouchPointMoveReceived(TouchPoint p) { }
        @Override public void onRawErasingTouchPointListReceived(TouchPointList l) { }
        @Override public void onPenUpRefresh(RectF r) {
            // SDK zwalnia tu obszar podgladu sprzetowego po uniesieniu rysika.
            // W tym momencie trzeba pokazac wlasna warstwe dokladnie w tym miejscu.
            Log.i(TAG, "V8_PENUP_REFRESH " + r);
            surface.renderAll();
            if (r != null) {
                try {
                    EpdController.invalidate(surface, (int) r.left, (int) r.top,
                            (int) r.right, (int) r.bottom, UpdateMode.DU);
                } catch (Throwable ignore) {}
            }
        }
    };

    static class WStroke {
        final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        float w = 3f;
        int color = Color.BLACK;
        long id = 0;                 // #25: server id (needed for deletions from the browser)
        float alpha = 1f;            // v10: opacity (1 = plain ink); highlighter strokes carry < 1
        boolean hl = false;          // v10: highlighter intent - multiplied, butt caps (default false = pen)
    }

    /** v10: read-only tablet mirror of a sticky note. Geometry is in world coords. */
    static class Note {
        long id;
        float x, y, w, h;
        int color;
        String text;
    }

    class InkSurface extends SurfaceView implements SurfaceHolder.Callback {
        private Bitmap buffer;
        private Canvas bufCanvas;
        // #16: world model + camera. screen = world * camScale + (camX, camY)
        float camX = 0f, camY = 0f, camScale = 1f;
        final java.util.ArrayList<WStroke> strokes = new java.util.ArrayList<>();
        private WStroke curW;

        // ---- v10: sticky notes. Fetched off the render loop, read only by repaintWorld. ----
        private volatile List<Note> notes = Collections.emptyList();   // last successful /api/notes result
        private volatile boolean notesDirty = false;                   // requestNotesRefresh() -> render loop
        private volatile boolean notesFetching = false;                // single-flight guard for the refetch
        private volatile boolean notesRepaintPending = false;          // deferred while the stylus is down

        float wx(float sx) { return (sx - camX) / camScale; }
        float wy(float sy) { return (sy - camY) / camScale; }
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmpPaint = new Paint();
        private float lastX = -1, lastY = -1;
        private boolean active = false;
        private final Rect strokeBox = new Rect();
        private final Rect dirtyNow = new Rect();
        private volatile boolean needPost = false;
        private float postMsSum = 0f;
        private float invMsSum = 0f;
        private float ageSum = 0f;
        private int ageN = 0;
        private int postN = 0;

        InkSurface(Context c) {
            super(c);
            pen.setColor(Color.BLACK);
            pen.setStyle(Paint.Style.STROKE);
            // Stala grubosc = dokladnie tyle, ile rysuje podglad sprzetowy (3 px).
            // Zmienna grubosc od nacisku powodowala "ducha" obok sprzetowej kreski.
            pen.setStrokeWidth(3f);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
            getHolder().addCallback(this);
        }

        @Override public void surfaceCreated(SurfaceHolder h) {
            buffer = Bitmap.createBitmap(Math.max(1, getWidth()), Math.max(1, getHeight()), Bitmap.Config.ARGB_8888);
            buffer.eraseColor(Color.WHITE);
            bufCanvas = new Canvas(buffer);
            startRenderLoop();
            renderAll();
            surfaceReady = true;
            maybeInit();
        }
        @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { renderAll(); }
        @Override public void surfaceDestroyed(SurfaceHolder h) { stopRenderLoop(); }

        /** Rysuje dwa krzyzyki w znanych miejscach - do kalibracji mapowania. */
        void showCalibration() {
            if (buffer == null) return;
            Canvas c = new Canvas(buffer);
            c.drawColor(Color.WHITE);
            Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
            mark.setColor(Color.BLACK);
            mark.setStrokeWidth(3f);
            int[][] pts = {{300, 500}, {1500, 2000}};
            for (int[] p : pts) {
                c.drawLine(p[0] - 60, p[1], p[0] + 60, p[1], mark);
                c.drawLine(p[0], p[1] - 60, p[0], p[1] + 60, mark);
            }
            renderAll();
            Log.i(TAG, "CAL_MARKS 300,500 i 1500,2000");
        }

        void begin(float x, float y) {
            lastX = x; lastY = y; active = true;
            strokeBox.set((int) x - 8, (int) y - 8, (int) x + 8, (int) y + 8);
            dirtyNow.setEmpty();
            WStroke s = new WStroke();
            s.w = 3f / camScale;                       // #16: width in world units
            s.pts.add(new float[]{wx(x), wy(y)});
            curW = s;
            synchronized (strokes) { strokes.add(s); }
        }

        private void grow(float x, float y) {
            strokeBox.union((int) x - 10, (int) y - 10, (int) x + 10, (int) y + 10);
        }

        void move(float x, float y, float pr) {
            if (buffer == null || !active || lastX < 0) { lastX = x; lastY = y; return; }
            if (Math.abs(x - lastX) < 0.7f && Math.abs(y - lastY) < 0.7f) return;
            float d = (float) Math.hypot(x - lastX, y - lastY);
            if (d > 40f) { lastX = x; lastY = y; return; }   // odsiew skokow digitizera (igielki)

            Canvas c = bufCanvas != null ? bufCanvas : new Canvas(buffer);
            pen.setStrokeWidth(2.6f + 2.2f * Math.max(0f, Math.min(1f, pr)));
            c.drawLine(lastX, lastY, x, y, pen);
            if (curW != null) curW.pts.add(new float[]{wx(x), wy(y)});   // #16: zapis punktu w swiecie
            grow(lastX, lastY); grow(x, y);
            synchronized (dirtyNow) {
                dirtyNow.union((int) Math.min(lastX, x) - 8, (int) Math.min(lastY, y) - 8,
                               (int) Math.max(lastX, x) + 8, (int) Math.max(lastY, y) + 8);
            }
            lastX = x; lastY = y;
            needPost = true;
        }

        private Bitmap tileBmp;
        private Canvas tileCv;
        private final Paint tilePaint = new Paint();
        private int pushN = 0;
        private long lastPushMs = 0;
        private float pushAgeSum = 0f;
        private int pushAgeN = 0;

        /** Znak kalibracyjny: pion + poziom + przekatna + wypelniony blok (prawy dolny rog). */
        private void glyph(Canvas c, Paint p, int x, int y, int s) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(5f);
            c.drawLine(x, y, x, y + s, p);                 // pion
            c.drawLine(x, y, x + s, y, p);                 // poziom
            c.drawLine(x, y + s, x + s, y, p);             // przekatna
            p.setStyle(Paint.Style.FILL);
            c.drawRect(x + s * 0.72f, y + s * 0.72f, x + s, y + s, p);   // blok
        }

        /** Kafel BEZ transformacji (jak w referencji), kotwica przesunieta o (dx,dy). */
        void pushRectAt(int l, int t, int r, int b, int dx, int dy) {
            if (buffer == null) return;
            int w = r - l, h = b - t;
            if (w <= 0 || h <= 0) return;
            Bitmap tb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas tc = new Canvas(tb);
            tc.drawBitmap(buffer, new Rect(l, t, r, b), new Rect(0, 0, w, h), tilePaint);
            try {
                EpdController.drawScreenHandWritingBitmap(tb, new Point(l + dx, t + dy));
            } catch (Throwable e) { Log.w(TAG, "PUSH_AT fail " + e); }
        }

        /**
         * Test buga #1: cztery identyczne znaki natywne, kazdy z wypchnieta kopia
         * przy innym przesunieciu kotwicy. Ten, ktory lezy dokladnie na znaku, wygrywa.
         */
        void calibOffset() {
            if (buffer == null) return;
            Canvas c = new Canvas(buffer);
            c.drawColor(Color.WHITE);
            final int s = 240;
            final int[][] pos = {{140, 340}, {760, 340}, {140, 1020}, {760, 1020}};
            final int[][] off = {{0, 0}, {62, 0}, {-62, 0}, {0, 62}};
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.BLACK);
            for (int i = 0; i < 4; i++) {
                int l = pos[i][0], t = pos[i][1];
                glyph(c, p, l, t, s);
                pushRectAt(l, t, l + s, t + s, off[i][0], off[i][1]);
                Log.i(TAG, "CALIB_OFF v=" + (i + 1) + " pos=" + l + "," + t
                        + " off=" + off[i][0] + "," + off[i][1]);
            }
            renderAll();
            Log.i(TAG, "CALIB_OFF ok: 1=(0,0) 2=(+62,0) 3=(-62,0) 4=(0,+62)");
        }

        /** #8: rozgrzewka zimnego startu — pierwszy cykl warstwy wykonuje sie na pikselach-widmach w rogu. */
        void warmUp() {
            if (buffer == null) return;
            Canvas c = new Canvas(buffer);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.BLACK);
            p.setStrokeWidth(2f);
            c.drawLine(3, 3, 9, 9, p);
            postInvalidate();
            pushRectAt(0, 0, 16, 16, 0, 0);
            ui.postDelayed(() -> {
                if (buffer == null) return;
                Canvas c2 = new Canvas(buffer);
                Paint w = new Paint();
                w.setColor(Color.WHITE);
                w.setStyle(Paint.Style.FILL);
                c2.drawRect(0, 0, 16, 16, w);          // czyscimy TYLKO rog, nie rysunki uzytkownika
                postInvalidate();
                pushRectAt(0, 0, 16, 16, 0, 0);
                Log.i(TAG, "WARMUP done");
            }, 140);
        }

        /** Wypchniecie natychmiast, bez czekania na takt petli (max ~120 razy/s). */
        void pushNow() {
            long now = System.currentTimeMillis();
            if (now - lastPushMs < 8) return;
            lastPushMs = now;
            long k = PenReader.lastKernelMs;
            long age = (k > 0) ? now - k : -1;
            pushDirty();
            if (tDownNs > 0) {                                  // #8: czas od dotkniecia do pierwszych pikseli
                long ttfp = (System.nanoTime() - tDownNs) / 1000000L;
                tDownNs = 0;
                Log.i(TAG, "TTFP_MS " + ttfp);
            }
            if (age >= 0 && age < 500) {
                pushAgeSum += age;
                pushAgeN++;
                if (pushAgeN % 40 == 0) {
                    Log.i(TAG, "PUSH_AGE avg=" + String.format(Locale.US, "%.1f", pushAgeSum / pushAgeN) + "ms n=" + pushAgeN);
                }
            }
        }

        /** E5: wypchniecie NASZYCH pikseli do warstwy odrecznej sterownika (pasami <= ~1,6 MB). */
        void pushDirty() {
            if (buffer == null) return;
            Rect r = new Rect();
            synchronized (dirtyNow) {
                if (dirtyNow.isEmpty()) return;
                r.set(dirtyNow);
                dirtyNow.setEmpty();
            }
            if (!r.intersect(0, 0, buffer.getWidth(), buffer.getHeight())) return;
            int w = r.width(), h = r.height();
            if (w <= 0 || h <= 0) return;
            final int MAXPX = 400000;                      // 400k px * 4 B = 1,6 MB < limit 2 MB
            int bandH = Math.max(1, MAXPX / w);
            for (int y = r.top; y < r.bottom; y += bandH) {
                int bh = Math.min(bandH, r.bottom - y);
                if (tileBmp == null || tileBmp.getWidth() != w || tileBmp.getHeight() != bh) {
                    tileBmp = Bitmap.createBitmap(w, bh, Bitmap.Config.ARGB_8888);
                    tileCv = new Canvas(tileBmp);
                }
                tileCv.drawBitmap(buffer, new Rect(r.left, y, r.right, y + bh),
                                  new Rect(0, 0, w, bh), tilePaint);
                boolean ok = false;
                try {
                    ok = EpdController.drawScreenHandWritingBitmap(tileBmp, new Point(r.left + PUSH_OX, y + PUSH_OY));
                } catch (Throwable t) { Log.w(TAG, "PUSH fail " + t); }
                pushN++;
                if (pushN % 20 == 0) Log.i(TAG, "PUSH ok=" + ok + " rect=" + w + "x" + bh + " n=" + pushN);
            }
        }

        private Thread renderThread;
        private volatile boolean renderRun = false;

        // ---- #27: remote ink queue. Server threads only enqueue; the render loop drains, so the
        //      bitmap is written by the pen thread and the render loop only (and not while the pen is down).
        static final int RC_START = 0, RC_POINT = 1, RC_END = 2, RC_DEL = 3, RC_CLEAR = 4;
        static final class RCmd {
            int kind; long id; float x, y, w; int color; long[] ids;
        }
        final java.util.concurrent.ConcurrentLinkedQueue<RCmd> remoteQ = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private long lastDrainMs = 0, lastRemotePushMs = 0;

        void qStart(long id, float x, float y, int color, float w) {
            RCmd c = new RCmd(); c.kind = RC_START; c.id = id; c.x = x; c.y = y; c.color = color; c.w = w; remoteQ.add(c);
        }
        void qPoint(long id, float x, float y) {
            RCmd c = new RCmd(); c.kind = RC_POINT; c.id = id; c.x = x; c.y = y; remoteQ.add(c);
        }
        void qEnd(long id) {
            RCmd c = new RCmd(); c.kind = RC_END; c.id = id; remoteQ.add(c);
        }
        void qDelete(long[] ids) {
            RCmd c = new RCmd(); c.kind = RC_DEL; c.ids = ids; remoteQ.add(c);
        }
        void qClear() {
            RCmd c = new RCmd(); c.kind = RC_CLEAR; remoteQ.add(c);
        }

        /** Applies queued remote ink with a 2 ms budget. Priority: pen. While writing: at most ~5 Hz. */
        void drainRemote() {
            if (remoteQ.isEmpty() || buffer == null) return;
            long now = System.currentTimeMillis();
            boolean writing = penDownNow;
            if (writing ? (now - lastDrainMs < 200) : (now - lastDrainMs < 80)) return;
            lastDrainMs = now;
            long t0 = System.nanoTime();
            while (!remoteQ.isEmpty() && System.nanoTime() - t0 < 2_000_000L) {
                RCmd c = remoteQ.poll();
                if (c == null) break;
                try {
                    if (c.kind == RC_START) remoteStart(c.id, c.x, c.y, c.color, c.w);
                    else if (c.kind == RC_POINT) remotePoint(c.id, c.x, c.y);
                    else if (c.kind == RC_END) remoteEnd(c.id);
                    else if (c.kind == RC_DEL) remoteDelete(c.ids == null ? new long[0] : c.ids);
                    else if (c.kind == RC_CLEAR) remoteClear();
                } catch (Throwable t) { Log.w(TAG, "REMOTE_APPLY " + t); }
            }
        }

        /** Jeden watek renderujacy w rytmie panelu (~40 kl./s). Nadmiarowe punkty sa scalane, nie kolejkowane. */
        void startRenderLoop() {
            if (renderThread != null) return;
            renderRun = true;
            renderThread = new Thread(() -> {
                while (renderRun) {
                    try { Thread.sleep(PUSH ? 16 : 12); } catch (InterruptedException e) { break; }
                    drainRemote();
                    if (notesDirty) { notesDirty = false; renderNotesAndRepaint(); }        // v10: sticky notes
                    if (notesRepaintPending && !penDownNow) {                              // deferred while writing
                        notesRepaintPending = false;
                        repaintWorld();
                    }
                    if (PUSH) pushDirty();
                    else if (!dirtyNow.isEmpty()) postPartial();
                }
            }, "InkRender");
            renderThread.start();
            Log.i(TAG, "RENDER_LOOP start");
        }

        void stopRenderLoop() {
            renderRun = false;
            renderThread = null;
        }

        /** Publikuje tylko nowo narysowany fragment - wolane z watku UI. */
        void postPartial() {
            Rect r;
            synchronized (dirtyNow) {
                if (dirtyNow.isEmpty()) return;
                r = new Rect(dirtyNow);
                dirtyNow.setEmpty();
            }
            SurfaceHolder h = getHolder();
            long t0 = System.nanoTime();
            Canvas c = null;
            try {
                c = h.lockCanvas(r);
                if (c != null) c.drawBitmap(buffer, r, r, bmpPaint);
            } catch (Throwable t) { Log.w(TAG, "postPartial " + t); }
            finally { if (c != null) { try { h.unlockCanvasAndPost(c); } catch (Throwable ignore) {} } }
            long tPost = System.nanoTime();
            // Szybkie odswiezenie dokladnie tego regionu (bez pelnego mrugania).
            try {
                EpdController.invalidate(this, r.left, r.top, r.right, r.bottom, UpdateMode.HAND_WRITING_REPAINT_MODE);
            } catch (Throwable t) {
                try { EpdController.invalidate(this, r.left, r.top, r.right, r.bottom, UpdateMode.DU); } catch (Throwable ignore) {}
            }
            postMsSum += (tPost - t0) / 1000000f; postN++;
            invMsSum += (System.nanoTime() - tPost) / 1000000f;
            if (PenReader.lastKernelMs > 0) {
                ageSum += System.currentTimeMillis() - PenReader.lastKernelMs;
                ageN++;
            }
            if (postN % 60 == 0) {
                Log.i(TAG, "POST_MS avg=" + String.format("%.1f", postMsSum / postN)
                        + " INV_MS avg=" + String.format("%.1f", invMsSum / postN)
                        + " WIEK_TUSZU=" + String.format("%.1f", ageN > 0 ? ageSum / ageN : 0) + "ms"
                        + " rect=" + r.width() + "x" + r.height());
                postMsSum = 0; postN = 0; invMsSum = 0; ageSum = 0; ageN = 0;
            }
        }

        /** Domkniecie kreski: dorysowuje odcinek do punktu uniesienia rysika i odswieza jej obrys. */
        void end(float x, float y) {
            if (buffer != null && active && lastX >= 0) {
                Canvas c = new Canvas(buffer);
                c.drawLine(lastX, lastY, x, y, pen);
                if (curW != null) curW.pts.add(new float[]{wx(x), wy(y)});
                grow(lastX, lastY); grow(x, y);
            }
            active = false; lastX = -1; lastY = -1;
            curW = null;
            renderAll();
            // "Clean Up on Lift": regionalne GU po obrysie kreski (bez mrugania calego ekranu).
            try {
                EpdController.invalidate(this, strokeBox.left, strokeBox.top,
                        strokeBox.right, strokeBox.bottom, UpdateMode.GU);
                Log.i(TAG, "V15_GU_REGION " + strokeBox);
            } catch (Throwable t) { Log.w(TAG, "V15_GU_REGION fail " + t); }
        }

        // ---------------- #16: world repaint + two-finger camera ----------------

        void repaintWorld() {
            if (buffer == null) return;
            Canvas c = new Canvas(buffer);
            c.drawColor(Color.WHITE);
            // v10 z-order: documents (reserved hook, none yet) < sticky notes < ink
            drawNotes(c);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            synchronized (strokes) {
                for (WStroke s : strokes) {
                    if (s.pts.size() < 2) continue;
                    applyStrokeStyle(p, s);          // v10: alpha / highlighter; plain pen is unchanged
                    Path path = new Path();
                    float[] f = s.pts.get(0);
                    path.moveTo(f[0] * camScale + camX, f[1] * camScale + camY);
                    for (int i = 1; i < s.pts.size(); i++) {
                        float[] q = s.pts.get(i);
                        path.lineTo(q[0] * camScale + camX, q[1] * camScale + camY);
                    }
                    c.drawPath(path, p);
                }
            }
            p.setXfermode(null);
            renderAll();
            synchronized (dirtyNow) { dirtyNow.set(0, 0, buffer.getWidth(), buffer.getHeight()); }
            notifyView();
        }

        // ---------------- v10: sticky notes (documents < notes < ink) ----------------

        /** Raised on the UI thread by WebSink.notesChanged(); the render loop does the refetch. */
        void requestNotesRefresh() { notesDirty = true; }

        /**
         * Render loop: one background GET /api/notes -> volatile notes -> repaintWorld().
         * A failed fetch leaves the previous notes on screen untouched.
         */
        void renderNotesAndRepaint() {
            if (notesFetching) { notesDirty = true; return; }        // a refetch is already in flight
            notesFetching = true;
            Thread t = new Thread(() -> {
                List<Note> got = null;
                try { got = fetchNotes(); }
                catch (Throwable e) { Log.w(TAG, "NOTES_FETCH fail " + e); }
                finally { notesFetching = false; }
                if (got == null) return;                            // keep the previous notes
                notes = got;                                        // volatile publish (read by repaintWorld)
                Log.i(TAG, "NOTES n=" + got.size());
                repaintNotes();
            }, "NotesFetch");
            t.setDaemon(true);
            t.start();
        }

        /** GET http://127.0.0.1:&lt;boardPort&gt;/api/notes -> {"notes":[{id,x,y,w,h,c,text}]} */
        private List<Note> fetchNotes() {
            int port = boardPort;
            if (port <= 0) return null;
            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/notes").openConnection();
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code != 200) { Log.w(TAG, "NOTES_HTTP " + code); return null; }
                in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                JSONObject root = new JSONObject(bos.toString("UTF-8"));
                JSONArray arr = root.optJSONArray("notes");
                if (arr == null) return null;
                List<Note> out = new ArrayList<>(arr.length());
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Note nt = new Note();
                    nt.id = o.optLong("id", 0L);
                    nt.x = (float) o.optDouble("x", 0d);
                    nt.y = (float) o.optDouble("y", 0d);
                    nt.w = (float) o.optDouble("w", 240d);
                    nt.h = (float) o.optDouble("h", 120d);
                    nt.color = parseHexColor(o.optString("c", "#111111"), 0xFF111111);
                    String txt = o.optString("text", "");
                    nt.text = (txt == null) ? "" : txt;
                    out.add(nt);
                }
                return out;
            } catch (Throwable t) {
                Log.w(TAG, "NOTES_FETCH fail " + t);       // keep the previous notes on screen
                return null;
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignore) {}
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
            }
        }

        /** Repaint with the fresh notes — never mid-stroke (the render loop retries after pen up). */
        private void repaintNotes() {
            if (penDownNow) { notesRepaintPending = true; return; }
            repaintWorld();
            pushDirty();
        }

        /** Notes sit above the white page and below every stroke; wrapped text via StaticLayout. */
        private void drawNotes(Canvas c) {
            if (c == null || buffer == null) return;
            List<Note> cur = notes;                                 // one volatile read
            if (cur == null || cur.isEmpty()) return;
            int bw = buffer.getWidth(), bh = buffer.getHeight();
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setStyle(Paint.Style.FILL);
            Paint bd = new Paint(Paint.ANTI_ALIAS_FLAG);
            bd.setStyle(Paint.Style.STROKE);
            TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tp.setColor(0xFF111111);
            float s = camScale;
            for (Note n : cur) {
                if (n == null) continue;
                float l = n.x * s + camX, t = n.y * s + camY;
                float r = (n.x + n.w) * s + camX, b = (n.y + n.h) * s + camY;
                if (r < 0f || b < 0f || l > bw || t > bh) continue;          // fully off-screen
                float rad = 6f * s;
                bg.setColor(hlTint(n.color, 0.16f));                         // 16 % palette tint fill
                c.drawRoundRect(l, t, r, b, rad, rad, bg);
                bd.setColor(n.color);
                bd.setStrokeWidth(Math.max(1f, 2f * s));                     // 2 world units border
                c.drawRoundRect(l, t, r, b, rad, rad, bd);
                String text = (n.text == null) ? "" : n.text;
                if (text.length() == 0 || n.w <= 20f || n.h <= 20f) continue;
                tp.setTextSize(16f * s);                                     // 16 world units, like the viewer
                int tw = Math.max(1, (int) ((n.w - 20f) * s));
                int maxLines = Math.max(1, (int) ((n.h - 20f) / 20f));
                StaticLayout sl = StaticLayout.Builder.obtain(text, 0, text.length(), tp, tw)
                        .setIncludePad(false)
                        .setLineSpacing(3f * s, 1f)
                        .setMaxLines(maxLines)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build();
                c.save();
                c.clipRect(l + 10f * s, t + 10f * s, r - 10f * s, b - 10f * s);   // 10-unit pad, overflow clipped
                c.translate(l + 10f * s, t + 10f * s);
                sl.draw(c);
                c.restore();
            }
        }

        /** v10: opaque pre-blend of a palette colour over white — hlTint(c,0.35) / hlTint(c,0.16). */
        private int hlTint(int color, float a) {
            if (a <= 0f) return 0xFFFFFFFF;
            if (a >= 1f) return 0xFF000000 | (color & 0x00FFFFFF);
            float k = 1f - a;
            int rr = Math.round(255f * k + ((color >> 16) & 0xFF) * a);
            int gg = Math.round(255f * k + ((color >> 8) & 0xFF) * a);
            int bb = Math.round(255f * k + (color & 0xFF) * a);
            return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
        }

        private int parseHexColor(String hex, int fallback) {
            if (hex == null) return fallback;
            try { return Color.parseColor(hex.trim()); } catch (Throwable t) { return fallback; }
        }

        /**
         * v10: per-stroke paint. Defaults (alpha 1f, hl false) paint plain pen ink exactly as before;
         * a highlighter stroke gets an opaque pre-blend multiplied over what is already drawn, with
         * butt caps so consecutive segments share an edge instead of stacking a disc at each joint.
         */
        private void applyStrokeStyle(Paint p, WStroke s) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(Math.max(0.6f, s.w * camScale));
            float a = Math.max(0f, Math.min(1f, s.alpha));
            if (s.hl) {
                p.setXfermode(multiplyXfer);
                p.setColor(hlTint(s.color, a));
                p.setStrokeCap(Paint.Cap.BUTT);
                p.setAlpha(255);
            } else {
                p.setXfermode(null);
                p.setColor(s.color);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setAlpha(Math.round(255f * a));
            }
        }

        /** World rectangle currently visible on the tablet -> viewers (follow presenter). */
        void notifyView() {
            BoardServer b = board;
            if (b == null || buffer == null) return;
            b.setView(wx(0), wy(0), wx(buffer.getWidth()), wy(buffer.getHeight()));
        }

        private boolean gesturing = false;
        private float gLastX, gLastY, gLastDist;
        private long lastCamMs = 0;

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (e.getPointerCount() > 0 && e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) return false;
            switch (action) {
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (e.getPointerCount() == 2) startGesture(e);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (gesturing && e.getPointerCount() >= 2) moveGesture(e);
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    if (gesturing && e.getPointerCount() <= 2) endGesture();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (gesturing) endGesture();
                    break;
            }
            return true;
        }

        private float midX(MotionEvent e) { return (e.getX(0) + e.getX(1)) / 2f; }
        private float midY(MotionEvent e) { return (e.getY(0) + e.getY(1)) / 2f; }
        private float dist(MotionEvent e) { return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); }

        private void startGesture(MotionEvent e) {
            gesturing = true;
            gestureActive = true;
            gLastX = midX(e); gLastY = midY(e); gLastDist = Math.max(1f, dist(e));
            if (active) { end(lastX, lastY); if (board != null) board.strokeEnd(); }   // domknij kreske w toku
            Log.i(TAG, "GESTURE start x=" + gLastX + " y=" + gLastY + " d=" + gLastDist);
        }

        private void moveGesture(MotionEvent e) {
            float nx = midX(e), ny = midY(e);
            float d = Math.max(1f, dist(e));
            float wx0 = (gLastX - camX) / camScale;
            float wy0 = (gLastY - camY) / camScale;
            float ns = Math.max(0.25f, Math.min(3f, camScale * (d / gLastDist)));
            camScale = ns;
            camX = nx - wx0 * ns;
            camY = ny - wy0 * ns;
            gLastX = nx; gLastY = ny; gLastDist = d;
            long now = System.currentTimeMillis();
            if (now - lastCamMs >= 120) {            // e-ink: ~8 Hz w trakcie gestu
                lastCamMs = now;
                repaintWorld();
                pushDirty();
            }
        }

        private void endGesture() {
            gesturing = false;
            gestureActive = false;
            repaintWorld();
            pushDirty();
            Log.i(TAG, "GESTURE end cam=" + camX + "," + camY + " s=" + camScale);
        }

        // ---- #24: strokes drawn in a browser (received over our own /stream) ----
        private final java.util.HashMap<Long, WStroke> remote = new java.util.HashMap<>();
        private final Paint remotePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final PorterDuffXfermode multiplyXfer = new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY);   // v10: hl strokes

        private final Rect remoteBox = new Rect();

        /** #25: id of the stroke currently being drawn (assigned by BoardServer.strokeStart). */
        void setStrokeId(long id) { WStroke s = curW; if (s != null) s.id = id; }

        void remoteStart(long id, float x, float y, int color, float w) {
            WStroke s = new WStroke();
            s.id = id; s.w = w; s.color = color;
            // v10: s.alpha / s.hl keep their defaults (1f / false) here - WebSink.start(id,x,y,color,w)
            // carries no tool/alpha yet, so a remote highlighter stroke is drawn as plain pen ink.
            s.pts.add(new float[]{x, y});
            synchronized (remoteBox) {
                float sx = x * camScale + camX, sy = y * camScale + camY;
                remoteBox.set((int) sx - 10, (int) sy - 10, (int) sx + 10, (int) sy + 10);
            }
            synchronized (strokes) { strokes.add(s); }
            synchronized (remote) { remote.put(id, s); }
        }

        void remotePoint(long id, float x, float y) {
            WStroke s;
            synchronized (remote) { s = remote.get(id); }
            if (s == null || buffer == null) return;
            float lx, ly;
            synchronized (s.pts) {
                float[] last = s.pts.get(s.pts.size() - 1);
                lx = last[0]; ly = last[1];
                s.pts.add(new float[]{x, y});
            }
            float x1 = lx * camScale + camX, y1 = ly * camScale + camY;
            float x2 = x * camScale + camX, y2 = y * camScale + camY;
            applyStrokeStyle(remotePaint, s);          // v10: pen unchanged; hl -> multiply + butt cap
            Canvas c = new Canvas(buffer);
            c.drawLine(x1, y1, x2, y2, remotePaint);
            synchronized (dirtyNow) {
                dirtyNow.union((int) Math.min(x1, x2) - 8, (int) Math.min(y1, y2) - 8,
                               (int) Math.max(x1, x2) + 8, (int) Math.max(y1, y2) + 8);
            }
            synchronized (remoteBox) {
                remoteBox.union((int) Math.min(x1, x2) - 10, (int) Math.min(y1, y2) - 10,
                                (int) Math.max(x1, x2) + 10, (int) Math.max(y1, y2) + 10);
            }
        }

        void remoteEnd(long id) {
            synchronized (remote) { remote.remove(id); }
            renderAll();          // also refresh the normal framebuffer (screencap / surface path)
            // #25: one regional clean refresh over the stroke so its colour settles and ghosting is cleared
            Rect r;
            synchronized (remoteBox) { r = new Rect(remoteBox); remoteBox.setEmpty(); }
            if (r.intersect(0, 0, buffer != null ? buffer.getWidth() : 0, buffer != null ? buffer.getHeight() : 0)) {
                try {
                    EpdController.invalidate(this, r.left, r.top, r.right, r.bottom, UpdateMode.GU);
                } catch (Throwable t) { Log.w(TAG, "REMOTE_GU fail " + t); }
            }
        }

        /** #25: stroke erased from a browser (or the tablet host) — drop it and repaint the world. */
        void remoteDelete(long[] ids) {
            java.util.HashSet<Long> kill = new java.util.HashSet<>();
            for (long v : ids) kill.add(v);
            boolean changed = false;
            synchronized (strokes) {
                for (int i = strokes.size() - 1; i >= 0; i--) {
                    if (strokes.get(i).id != 0 && kill.contains(strokes.get(i).id)) {
                        strokes.remove(i);
                        changed = true;
                    }
                }
            }
            synchronized (remote) {
                java.util.Iterator<java.util.Map.Entry<Long, WStroke>> it = remote.entrySet().iterator();
                while (it.hasNext()) if (kill.contains(it.next().getKey())) it.remove();
            }
            if (changed) { repaintWorld(); pushDirty(); }
        }

        void remoteClear() {
            synchronized (strokes) { strokes.clear(); }
            synchronized (remote) { remote.clear(); }
            repaintWorld();
            pushDirty();
        }

        /** Test hook: sets the camera without fingers (used by `--ez zoomtest true`). */
        void setCamera(float s, float tx, float ty) {
            camScale = s; camX = tx; camY = ty;
            repaintWorld();
            pushDirty();
            Log.i(TAG, "CAMERA_SET s=" + s + " t=" + tx + "," + ty);
        }

        void renderAll() {
            SurfaceHolder h = getHolder();
            Canvas c = null;
            try {
                c = h.lockCanvas();
                if (c != null && buffer != null) c.drawBitmap(buffer, 0, 0, bmpPaint);
            } catch (Throwable t) { Log.w(TAG, "render " + t); }
            finally { if (c != null) { try { h.unlockCanvasAndPost(c); } catch (Throwable ignore) {} } }
        }
    }
}
