package pl.teczar.onyxspike;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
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
import android.os.SystemClock;
import android.text.InputType;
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
import android.widget.EditText;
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

        // v16: tool column on the LEFT, right under QR (QR ends at y=280, the diagnostics text stays
        // above y=300, the right stack is untouched). The same tools the web viewer has: colour,
        // width, highlighter, eraser, undo, sticky note, arrow - on top of the existing SEL/DEL.
        colorBtn = addToolButton(root, 330, "KOLOR 1/" + PALETTE.length, v -> {
            colorIdx = (colorIdx + 1) % PALETTE.length;
            toolMsg = "";
            applyToolState();
        });
        widthBtn = addToolButton(root, 462, "GRUB " + PEN_W_PX[0], v -> {
            widthIdx = (widthIdx + 1) % PEN_W_PX.length;
            toolMsg = "";
            applyToolState();
        });
        hlBtn = addToolButton(root, 594, "HL OFF", v -> {
            hlMode = !hlMode;
            toolMsg = "";
            applyToolState();
        });
        gumBtn = addToolButton(root, 726, "GUM OFF", v -> {
            gumMode = !gumMode;
            if (gumMode) { arrowMode = false; shapeMode = SH_NONE; }   // GUM is exclusive with STRZALKA/RECT/OWAL/LINIA
            toolMsg = "";
            applyToolState();
        });
        undoBtn = addToolButton(root, 858, "COFNIJ", v -> undoLastStroke());
        noteBtn = addToolButton(root, 990, "NOTATKA", v -> createNote());
        arrowBtn = addToolButton(root, 1122, "STRZALKA OFF", v -> {
            arrowMode = !arrowMode;
            if (arrowMode) { gumMode = false; shapeMode = SH_NONE; }   // STRZALKA is exclusive with GUM/RECT/OWAL/LINIA
            toolMsg = "";
            applyToolState();
        });
        // v16 shapes (design §5): RECT / OWAL / LINIA - drag-create on the tablet. One at a time and
        // exclusive with GUM and STRZALKA; the pen only previews while one of them is ON.
        rectBtn = addToolButton(root, 1246, "RECT OFF", v -> {
            shapeMode = (shapeMode == SH_RECT) ? SH_NONE : SH_RECT;
            if (shapeMode != SH_NONE) { gumMode = false; arrowMode = false; }
            toolMsg = "";
            applyToolState();
        });
        ovalBtn = addToolButton(root, 1378, "OWAL OFF", v -> {
            shapeMode = (shapeMode == SH_ELLIPSE) ? SH_NONE : SH_ELLIPSE;
            if (shapeMode != SH_NONE) { gumMode = false; arrowMode = false; }
            toolMsg = "";
            applyToolState();
        });
        lineBtn = addToolButton(root, 1510, "LINIA OFF", v -> {
            shapeMode = (shapeMode == SH_LINE) ? SH_NONE : SH_LINE;
            if (shapeMode != SH_NONE) { gumMode = false; arrowMode = false; }
            toolMsg = "";
            applyToolState();
        });
        applyToolState();

        // v14 (design-select-move §7.1): SEL + DEL in the existing top-right stack, right under REGION
        // (REGION ends at 630). SEL only flips InkSurface.selectMode; DEL posts /api/del for the selection.
        Button bSel = new Button(this);
        bSel.setText("SEL OFF");
        bSel.setAllCaps(false);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(180, 150);
        sp.gravity = Gravity.TOP | Gravity.END;
        sp.topMargin = 630; sp.rightMargin = 20;
        bSel.setOnClickListener(v -> toggleSelectMode());
        selBtn = bSel;
        root.addView(bSel, sp);

        Button bDel = new Button(this);
        bDel.setText("DEL");
        bDel.setAllCaps(false);
        bDel.setEnabled(false);                                  // §7.1: disabled while sel.length == 0
        FrameLayout.LayoutParams dp = new FrameLayout.LayoutParams(180, 150);
        dp.gravity = Gravity.TOP | Gravity.END;
        dp.topMargin = 790; dp.rightMargin = 20;
        bDel.setOnClickListener(v -> deleteSelection());
        delBtn = bDel;
        root.addView(bDel, dp);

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
    private volatile boolean penInSel = false;            // v14: the gesture in flight is a SEL gesture (no ink)
    private volatile boolean penInGum = false;            // v16: the gesture in flight is a GUM erase tap (no ink)
    private volatile boolean penInArrow = false;          // v16: the gesture in flight is a STRZALKA drag (no ink)
    private volatile boolean penInShape = false;          // v16: the gesture in flight is a RECT/OWAL/LINIA drag (no ink)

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
    private volatile long lastObjReqMs = 0;     // v14: WebSink.objectsChanged() throttle (same 300 ms window)
    private Button selBtn, delBtn;              // v14: SEL toggle + DEL selection (design §7.1)
    private volatile String selHud = "";        // v14: "SEL n" shown in the HUD
    private volatile String selMsg = "";        // v14: "MOVE FAIL" / "RESIZE FAIL"

    // ---- v16: tablet tools (the same set the web viewer has). The pen thread reads the modes for
    //      routing, InkSurface reads the colour/width/hl in begin(), the buttons write them on the
    //      UI thread. Every field is volatile: it crosses UI / pen / render threads. ----
    private static final int[] PALETTE = {0xFF111111, 0xFFD92B2B, 0xFF1B6EF3, 0xFF1E9E52, 0xFFE68A00};
    private static final int[] PEN_W_PX = {3, 6, 12};   // GRUB: pen width in SCREEN px -> world = px / camScale
    private static final float HL_ALPHA = 0.35f;        // highlighter opacity (viewer HL_A)
    private static final int UNDO_MAX = 24;             // bounded COFNIJ stack
    // v16 shapes (§5): one drag = one POST /api/obj {op:add}; constants match the wire contract §0.4/§5.1
    private static final int SH_NONE = 0, SH_RECT = 1, SH_ELLIPSE = 2, SH_LINE = 3;
    private static final float SHAPE_FILL = 0.15f;      // FILL: default shape fill alpha (0.15, server clamps 0..0.4)
    private static final float SHAPE_BW = 2.0f;         // border width, world units (server clamps 1..12)
    private static final float SHAPE_MIN_WORLD = 20f;   // MIN_SHAPE: min rect/ellipse w,h and min line length
    private static final float SHAPE_MAX_WORLD = 4000f; // server clamp w,h <= 4000 (§5.1)
    private static final float SHAPE_MIN_DRAG_PX = 12f; // a drag shorter than this (screen px) creates nothing
    private volatile int colorIdx = 0;                  // KOLOR
    private volatile int widthIdx = 0;                  // GRUB
    private volatile boolean hlMode = false;            // HL
    private volatile boolean gumMode = false;           // GUM (eraser)
    private volatile boolean arrowMode = false;         // STRZALKA
    private volatile int shapeMode = SH_NONE;           // v16: RECT / OWAL / LINIA (SH_NONE = off)
    private volatile String toolMsg = "";               // last tool result, shown in the HUD
    private volatile long curStrokeId = 0L;             // id of the tablet ink stroke in flight (COFNIJ)
    private final java.util.ArrayDeque<Long> undoIds = new java.util.ArrayDeque<>();
    private Button colorBtn, widthBtn, hlBtn, gumBtn, undoBtn, noteBtn, arrowBtn;
    private Button rectBtn, ovalBtn, lineBtn;           // v16 shapes: RECT / OWAL / LINIA toggles

    /** v14 §7.1: toggling SEL only flips InkSurface.selectMode (volatile) - the buffer is never touched here. */
    private void toggleSelectMode() {
        InkSurface s = surface;
        if (s == null) return;
        boolean on = s.toggleSelectMode();
        if (selBtn != null) selBtn.setText(on ? "SEL ON" : "SEL OFF");
        Log.i(TAG, "SEL_MODE " + (on ? "on" : "off"));
    }

    /** v14 §7.8: DEL = one loopback POST /api/del {ids,uid}; the selection is cleared; no dialog (v1). */
    private void deleteSelection() {
        final InkSurface s = surface;
        if (s == null) return;
        final long[] ids = s.takeSelection();
        if (ids == null || ids.length == 0) { updateSelHud(); return; }
        s.repaintSelIds(ids);                                   // drop the overlay now (render loop repaints)
        StringBuilder b = new StringBuilder("{\"ids\":[");
        for (int i = 0; i < ids.length; i++) { if (i > 0) b.append(','); b.append(ids[i]); }
        b.append("],\"uid\":\"").append(InkSurface.UID_TABLET).append("\"}");
        final String body = b.toString();
        Log.i(TAG, "DEL_TABLET irreversible ids=" + body);        // §6.5: delete is not undoable - log, never a dialog
        Thread t = new Thread(() -> {
            String resp = s.postJson("/api/del", body);
            Log.i(TAG, "DEL_POST resp=" + resp);
            if (resp != null && resp.indexOf("\"ok\":true") >= 0) s.requestObjectsRefresh();   // exact mirror after a delete
        }, "ObjDel");
        t.setDaemon(true);
        t.start();
        updateSelHud();
    }

    /** v14: mirrors the tablet selection into the DEL button + HUD (always posted to the UI thread). */
    private void updateSelHud() {
        ui.post(() -> {
            InkSurface s = surface;
            int n = (s == null) ? 0 : s.selCount();
            if (delBtn != null) delBtn.setEnabled(n > 0);
            selHud = (n > 0) ? ("SEL " + n) : "";
            selMsg = "";
        });
    }

    // =====================================================================================
    // v16: tablet tools - colour, width, highlighter, eraser, undo, sticky note, arrow
    //      (the same options the web viewer offers; the wire formats match the viewer's)
    // =====================================================================================

    /** v16: one dark rounded button of the left tool column (x=20, 200x124, 12.5sp white text). */
    private Button addToolButton(FrameLayout root, int topMargin, String text, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12.5f);
        b.setPadding(6, 2, 6, 2);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(18f);
        bg.setColor(0xF0222222);                                     // dark, like the cursorChip
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(200, 124);
        p.gravity = Gravity.TOP | Gravity.START;
        p.leftMargin = 20;
        p.topMargin = topMargin;
        root.addView(b, p);
        return b;
    }

    /** v16: pushes the tool state into InkSurface (live pen colour/width/hl) and refreshes labels. */
    private void applyToolState() {
        InkSurface s = surface;
        if (s != null) {
            s.toolColor = PALETTE[colorIdx];
            s.toolWpx = PEN_W_PX[widthIdx];
            s.toolHl = hlMode;
        }
        if (colorBtn != null) colorBtn.setText("KOLOR " + (colorIdx + 1) + "/" + PALETTE.length);
        if (widthBtn != null) widthBtn.setText("GRUB " + PEN_W_PX[widthIdx]);
        if (hlBtn != null) hlBtn.setText(hlMode ? "HL ON" : "HL OFF");
        if (gumBtn != null) gumBtn.setText(gumMode ? "GUM ON" : "GUM OFF");
        if (arrowBtn != null) arrowBtn.setText(arrowMode ? "STRZALKA ON" : "STRZALKA OFF");
        if (rectBtn != null) rectBtn.setText(shapeMode == SH_RECT ? "RECT ON" : "RECT OFF");
        if (ovalBtn != null) ovalBtn.setText(shapeMode == SH_ELLIPSE ? "OWAL ON" : "OWAL OFF");
        if (lineBtn != null) lineBtn.setText(shapeMode == SH_LINE ? "LINIA ON" : "LINIA OFF");
        Log.i(TAG, "TOOL color=" + hex6(PALETTE[colorIdx]) + " w=" + PEN_W_PX[widthIdx]
                + " hl=" + hlMode + " gum=" + gumMode + " arrow=" + arrowMode + " shape=" + shapeModeName(shapeMode));
    }

    /** v16: RECT / OWAL / LINIA / off - for the TOOL log line. */
    private static String shapeModeName(int m) {
        if (m == SH_RECT) return "rect";
        if (m == SH_ELLIPSE) return "ellipse";
        if (m == SH_LINE) return "line";
        return "off";
    }

    /** v16: COFNIJ - pops the newest tablet stroke id, drops it locally, POSTs /api/del. */
    private void undoLastStroke() {
        final InkSurface s = surface;
        if (s == null) return;
        long id;
        synchronized (undoIds) {
            Long boxed = undoIds.pollLast();
            id = (boxed == null) ? 0L : boxed.longValue();
        }
        if (id == 0L) { toolMsg = "COFNIJ: brak"; return; }
        s.removeStrokeLocal(id);
        toolMsg = "COFNIJ " + id;
        Log.i(TAG, "UNDO_TABLET id=" + id);
        postToolJson("/api/del", "{\"ids\":[" + id + "],\"uid\":\"" + InkSurface.UID_TABLET + "\"}", "UndoDel", "COFNIJ FAIL");
    }

    /** v16: COFNIJ stack push - called on pen-up of a tablet ink stroke (id from board.strokeStart). */
    private void pushUndo(long id) {
        if (id == 0L) return;
        synchronized (undoIds) {
            undoIds.addLast(Long.valueOf(id));
            while (undoIds.size() > UNDO_MAX) undoIds.removeFirst();
        }
    }

    /** v16: an external clear (viewer / another client) invalidates the COFNIJ stack. */
    private void clearUndo() {
        synchronized (undoIds) { undoIds.clear(); }
    }

    /** v16: GUM - one pen tap: pick note/shape/arrow/stroke and POST /api/del (no drawing). */
    private void eraseAt(float sx, float sy) {
        InkSurface s = surface;
        if (s == null) return;
        long id = s.eraseHit(sx, sy);
        if (id == 0L) { toolMsg = "GUM: nic"; return; }
        toolMsg = "GUM " + id;                                       // which id was hit, in the HUD
        Log.i(TAG, "GUM_HIT id=" + id);
        postToolJson("/api/del", "{\"ids\":[" + id + "],\"uid\":\"" + InkSurface.UID_TABLET + "\"}", "GumDel", "GUM FAIL");
    }

    /** v16: NOTATKA - empty 220x140 note at the view centre, then the text dialog. */
    private void createNote() {
        final InkSurface s = surface;
        if (s == null) return;
        int w = s.getWidth(), h = s.getHeight();
        if (w <= 0 || h <= 0) return;
        final float nx = s.wx(w * 0.5f) - 110f;                      // 220x140 world units, centred
        final float ny = s.wy(h * 0.5f) - 70f;
        final String cid = "tn" + System.currentTimeMillis();
        final String body = "{\"op\":\"add\",\"uid\":\"" + InkSurface.UID_TABLET + "\",\"cid\":\"" + cid + "\""
                + ",\"pg\":0,\"x\":" + f1(nx) + ",\"y\":" + f1(ny) + ",\"w\":220,\"h\":140"
                + ",\"c\":\"" + hex6(PALETTE[colorIdx]) + "\",\"text\":\"\"}";
        toolMsg = "NOTATKA...";
        Log.i(TAG, "NOTE_ADD_POST " + body);
        Thread t = new Thread(() -> {
            String resp = s.postJson("/api/note", body);
            Log.i(TAG, "NOTE_ADD_DONE resp=" + resp);
            long nid = okId(resp);
            if (nid <= 0L) { toolMsg = "NOTATKA FAIL"; return; }
            toolMsg = "NOTATKA " + nid;
            s.requestObjectsRefresh();                               // the empty note shows up right away
            ui.post(() -> askNoteText(nid));
        }, "NoteAdd");
        t.setDaemon(true);
        t.start();
    }

    /** v16: note text dialog; OK sends the text, OK-on-empty and Cancel delete the fresh note. */
    private void askNoteText(final long id) {
        if (isFinishing() || isDestroyed()) return;
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setMinLines(2);
        et.setMaxLines(3);                                           // plain, 2-3 lines
        et.setHint("Notatka");
        // v16-fix: outside tap must not silently dismiss the dialog (it leaked an empty note).
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("NOTATKA").setView(et)
                .setCancelable(false)
                .setPositiveButton("OK", (d, w) -> {
                    String txt = (et.getText() == null) ? "" : et.getText().toString().trim();
                    if (txt.length() == 0) { deleteNote(id); return; }
                    postToolJson("/api/note", "{\"op\":\"set\",\"uid\":\"" + InkSurface.UID_TABLET
                            + "\",\"id\":" + id + ",\"text\":" + jsonStr(txt) + "}", "NoteSet", "NOTATKA FAIL");
                })
                .setNegativeButton("ANULUJ", (d, w) -> deleteNote(id))
                .create();
        dlg.setOnCancelListener(d -> deleteNote(id));
        dlg.show();
        et.requestFocus();
    }

    /** v16: drops a sticky note that never got text. */
    private void deleteNote(long id) {
        postToolJson("/api/note", "{\"op\":\"del\",\"uid\":\"" + InkSurface.UID_TABLET + "\",\"ids\":[" + id + "]}",
                "NoteDel", "NOTATKA FAIL");
    }

    /** v16: ARROW_POST - the pen thread built the body; the HTTP call runs off it. */
    private void postToolJson(final String path, final String body, final String name, final String failMsg) {
        final InkSurface s = surface;
        if (s == null) return;
        Log.i(TAG, "TOOL_POST " + path + " " + body);
        Thread t = new Thread(() -> {
            String resp = s.postJson(path, body);
            Log.i(TAG, "TOOL_POST_DONE " + path + " resp=" + resp);
            if (resp == null || resp.indexOf("\"ok\":true") < 0) { toolMsg = failMsg; return; }
            s.requestObjectsRefresh();                               // exact mirror even if the sink was throttled
        }, name);
        t.setDaemon(true);
        t.start();
    }

    /** v16: {"ok":true,"id":N} -> N; 0 on failure. */
    private static long okId(String resp) {
        if (resp == null || resp.indexOf("\"ok\":true") < 0) return 0L;
        try { return new JSONObject(resp).optLong("id", 0L); } catch (Throwable t) { return 0L; }
    }

    /** v16: minimal JSON string encoder for the note text (quotes, backslash, control chars). */
    private static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format(Locale.US, "\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.append('"').toString();
    }

    private static String hex6(int c) { return String.format(Locale.US, "#%06X", c & 0xFFFFFF); }
    private static String f1(float v) { return String.format(Locale.US, "%.1f", v); }
    private static String f2(float v) { return String.format(Locale.US, "%.2f", v); }   // v16: shape fill alpha (0.15)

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
            // #v15-fix: restore the tablet camera after a restart (it always started at 1:1 top-left,
            // so persisted ink drawn at another zoom appeared off-screen).
            try {
                android.content.SharedPreferences cp = getSharedPreferences("cam", MODE_PRIVATE);
                if (cp.contains("s")) {
                    final float cs = cp.getFloat("s", 1f), cx = cp.getFloat("x", 0f), cy = cp.getFloat("y", 0f);
                    ui.postDelayed(() -> { if (surface != null) surface.setCamera(cs, cx, cy); }, 500);
                }
            } catch (Throwable t) { Log.w(TAG, "CAMLOAD fail " + t); }
            if (surface != null) surface.loadInkFromServer();     // #v15-fix: persisted ink on the tablet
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
                    if (surface != null) surface.qObjectsChanged();          // v14: one mirror for notes+objects (§8.4)
                }
                // v14 (design §8.4): a move was applied server-side - shift the local copies (one frame per
                // move). Queued; applied on the render loop, never from this server thread, never mid-stroke.
                @Override public void objMoved(long seq, long[] ids, float dx, float dy) {
                    if (surface != null) surface.qObjMoved(seq, ids, dx, dy);
                }
                // v14 (design §8.4): notes/shapes/arrows changed structurally -> refetch GET /api/objects.
                // Same 300 ms throttle as notesChanged; §7.7: RC_OBJ_REFRESH -> the render-loop refetch.
                @Override public void objectsChanged() {
                    long now = System.currentTimeMillis();
                    if (now - lastObjReqMs < 300) return;
                    lastObjReqMs = now;
                    if (surface != null) surface.qObjectsChanged();
                }
            });
            if (surface != null) surface.requestObjectsRefresh();   // v14: pick up notes+objects already on the board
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
            boolean sel = (surface != null && surface.selectMode);   // v14 §7.1: SEL mode never draws ink
            penInSel = sel;
            if (sel) {
                surface.selDown(x, y);
                return;
            }
            // v16: tablet tool routing - SEL first (above), then GUM, then STRZALKA, then the shape tools
            // (RECT/OWAL/LINIA), else plain ink. penDownNow stays set/cleared by onDown/onUp in every
            // mode, so the render loop and the objects mirror keep treating any pen gesture the same way.
            boolean gum = gumMode;
            boolean arr = !gum && arrowMode;
            int shp = (gum || arr) ? SH_NONE : shapeMode;        // v16: RECT / OWAL / LINIA drag-create
            penInGum = gum;
            penInArrow = arr;
            penInShape = (shp != SH_NONE);
            if (gum) {
                eraseAt(x, y);                                       // tap = erase that id, no drawing
                return;
            }
            if (arr) {
                if (surface != null) surface.arrowDown(x, y);        // pen down = the arrow tail
                return;
            }
            if (shp != SH_NONE) {
                if (surface != null) surface.shapeDown(shp, x, y);   // pen down = the shape anchor (no ink)
                return;
            }
            curStrokeId = 0L;
            if (surface != null) surface.begin(x, y);
            if (board != null && surface != null) {
                // v16: KOLOR colour, GRUB width (screen px -> world at this zoom), HL -> alpha + hl flag
                long id = board.strokeStart(surface.wx(x), surface.wy(y), PALETTE[colorIdx],
                        PEN_W_PX[widthIdx] / Math.max(0.01f, surface.camScale), 0,
                        hlMode ? HL_ALPHA : 1f, hlMode);
                surface.setStrokeId(id);                             // #25: id for COFNIJ / remote del
                curStrokeId = id;
            }
        }
        @Override public void onMove(float x, float y, float pr) {
            if (gestureActive) return;
            moves++;
            if (penInSel) {                                    // v14: select/move/resize gesture, no ink
                if (surface != null) surface.selMove(x, y, pr);
                return;
            }
            if (penInGum) return;                              // v16: the eraser never paints
            if (penInArrow) {                                  // v16: STRZALKA preview only, no ink
                if (surface != null) surface.arrowMove(x, y, pr);
                return;
            }
            if (penInShape) {                                  // v16: RECT/OWAL/LINIA preview only, no ink
                if (surface != null) surface.shapeMove(x, y, pr);
                return;
            }
            if (surface != null) surface.move(x, y, pr);
            if (PUSH && surface != null) surface.pushNow();   // REFERENCJA: kafle w trakcie kreski
            if (board != null && surface != null) board.strokePoint(surface.wx(x), surface.wy(y), pr);    // #16: world coords
        }
        @Override public void onUp(float x, float y, float pr) {
            if (gestureActive) return;
            tEnd = System.currentTimeMillis();
            penDownNow = false;
            boolean sel = penInSel;
            boolean gum = penInGum;
            boolean arr = penInArrow;
            boolean shp = penInShape;
            penInSel = false;
            penInGum = false;
            penInArrow = false;
            penInShape = false;
            if (sel) {                                         // v14: commit the gesture (move POST / resize POST / marquee)
                if (surface != null) surface.selUp(x, y);
            } else if (gum) {                                  // v16: the erase already ran on pen down
            } else if (arr) {                                  // v16: STRZALKA - commit the arrow (POST /api/obj add)
                if (surface != null) surface.arrowUp(x, y);
            } else if (shp) {                                  // v16: RECT/OWAL/LINIA - commit the shape (POST /api/obj add)
                if (surface != null) surface.shapeUp(x, y);
            } else {
                if (surface != null) surface.end(x, y);
                if (PUSH && surface != null) surface.pushNow();   // utrwal kreske w warstwie raz, po odlozeniu
                if (board != null) board.strokeEnd();              // P1: domknij kreske u widzow
                pushUndo(curStrokeId);                             // v16: COFNIJ stack (tablet-drawn ink only)
                curStrokeId = 0L;
            }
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
            String extra = "";
            if (selHud != null && selHud.length() > 0) extra = "\n" + selHud;
            if (selMsg != null && selMsg.length() > 0) extra = extra + (extra.length() > 0 ? " " : "\n") + selMsg;
            if (toolMsg != null && toolMsg.length() > 0) extra = extra + "\n" + toolMsg;   // v16: last tool result
            hud.setText(String.format(Locale.US,
                    "v16 · STYL: %s\nRUCH %d | LISTY %d | PKT %d\nBEGIN %d END %d (%d ms)%s",
                    hudStyle, moves, lists, totalPts, tBegin, tEnd,
                    (tBegin > 0 && tEnd > 0) ? (tEnd - tBegin) : 0, extra));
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
                if (getIntent() != null && getIntent().getBooleanExtra("pantest", false)) {
                    ui.postDelayed(() -> { if (surface != null) surface.syntheticPan(); }, 6000);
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

    /** v14: read-only tablet mirror of a shape or arrow (design-select-move §1.2). World coords. */
    static class Obj {
        long id;
        String k = "rect";             // rect | ellipse | line | arrow
        long seq = 0L;
        float x, y, w, h;              // bbox kinds; line: normalised bbox + rev
        int rev = 0;                   // line: 0 -> (x,y)-(x+w,y+h), 1 -> (x+w,y)-(x,y+h)
        float x1, y1, x2, y2;          // arrow endpoints
        int color = 0xFF111111;
        float bw = 2f;                 // border / stroke width, world units
        float f = 0.15f;               // fill alpha 0..0.4 (shapes only)
        long attachA = 0L, attachB = 0L;   // attached note/shape ids; 0 = none
    }

    /** v14: one GET /api/objects response (§8.2): seq + notes + objects, published together. */
    static final class ObjectsSnap {
        long seq = -1L;
        List<Note> notes = Collections.emptyList();
        List<Obj> objects = Collections.emptyList();
    }

    class InkSurface extends SurfaceView implements SurfaceHolder.Callback {
        private Bitmap buffer;
        private Canvas bufCanvas;
        // #16: world model + camera. screen = world * camScale + (camX, camY)
        float camX = 0f, camY = 0f, camScale = 1f;
        final java.util.ArrayList<WStroke> strokes = new java.util.ArrayList<>();
        private WStroke curW;

        // ---- v16: current tablet tool state (written by the toolbar via applyToolState(); read here
        //      by begin() for the live line + the committed WStroke, and by the STRZALKA preview) ----
        volatile int toolColor = 0xFF111111;     // KOLOR
        volatile int toolWpx = 3;                // GRUB, screen px
        volatile boolean toolHl = false;         // HL

        // ---- v10: sticky notes. Fetched off the render loop, read only by repaintWorld. ----
        private volatile List<Note> notes = Collections.emptyList();   // last successful GET /api/objects -> notes
        // ---- v14: unified mirror from GET /api/objects (§7.2): notes + shapes/arrows + snapshot seq ----
        private volatile List<Obj> objects = Collections.emptyList();
        private volatile long objsSeq = -1L;                           // seq of the last applied/refetched snapshot
        private volatile boolean objectsDirty = false;                 // requestObjectsRefresh() -> render loop
        private volatile boolean objectsFetching = false;              // single-flight guard for the refetch
        private volatile int modelVersion = 0;                         // bumped on every mirror publish / move apply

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
            s.w = Math.max(1f, toolWpx) / camScale;     // v16: GRUB width, world = screen px / camScale
            s.color = toolColor;                        // v16: KOLOR
            s.hl = toolHl;                              // v16: HL -> alpha + MULTIPLY (applyStrokeStyle)
            s.alpha = toolHl ? HL_ALPHA : 1f;
            s.pts.add(new float[]{wx(x), wy(y)});
            curW = s;
            synchronized (strokes) { strokes.add(s); }
            // v16: the live line looks exactly like the stroke that will be repainted after pen-up
            // (same colour, same width, and for HL the same pre-blend + MULTIPLY the draw pass uses)
            pen.setColor(toolHl ? hlTint(toolColor, HL_ALPHA) : toolColor);
            pen.setAlpha(255);
            pen.setXfermode(toolHl ? multiplyXfer : null);
            pen.setStrokeCap(toolHl ? Paint.Cap.BUTT : Paint.Cap.ROUND);
            pen.setStrokeWidth(Math.max(1f, toolWpx));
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
            pen.setStrokeWidth(Math.max(1f, toolWpx));          // v16: live width = GRUB (begin() set the rest)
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
        static final int RC_OBJ_MOVE = 8, RC_OBJ_REFRESH = 9;   // v14 §7.7: obj move / objects changed
        static final class RCmd {
            int kind; long id; float x, y, w; int color; long[] ids;
            long seq; float dx, dy;                             // v14: RC_OBJ_MOVE payload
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
        /** v14 §7.7: WebSink.objMoved(...) -> queued; applied on the render loop (never mid-stroke). */
        void qObjMoved(long seq, long[] ids, float dx, float dy) {
            RCmd c = new RCmd(); c.kind = RC_OBJ_MOVE; c.seq = seq;
            c.ids = (ids == null) ? new long[0] : ids; c.dx = dx; c.dy = dy; remoteQ.add(c);
        }
        /** v14 §7.7: WebSink.objectsChanged() -> queued; the render loop refetches GET /api/objects. */
        void qObjectsChanged() {
            RCmd c = new RCmd(); c.kind = RC_OBJ_REFRESH; remoteQ.add(c);
        }

        /** Applies queued remote ink with a 2 ms budget. Priority: pen. While writing: at most ~5 Hz. */
        void drainRemote() {
            if (remoteQ.isEmpty() || buffer == null) return;
            long now = System.currentTimeMillis();
            boolean writing = penDownNow;
            if (writing ? (now - lastDrainMs < 200) : (now - lastDrainMs < 80)) return;
            lastDrainMs = now;
            long t0 = System.nanoTime();
            int budget = remoteQ.size();                       // v14: bounded, obj ops may be re-queued at the tail
            while (budget-- > 0 && !remoteQ.isEmpty() && System.nanoTime() - t0 < 2_000_000L) {
                RCmd c = remoteQ.poll();
                if (c == null) break;
                try {
                    if (c.kind == RC_OBJ_MOVE || c.kind == RC_OBJ_REFRESH) {
                        // v14 §7.7: structural object ops are re-queued at the tail while the pen is down
                        if (penDownNow) { remoteQ.add(c); continue; }
                        if (c.kind == RC_OBJ_MOVE) applyObjMove(c.seq, c.ids, c.dx, c.dy);
                        else objectsDirty = true;              // render loop refetches GET /api/objects
                        continue;
                    }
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
                    if (objectsDirty) { objectsDirty = false; renderObjectsAndRepaint(); }   // v14: notes+objects mirror
                    if (!penDownNow) {
                        // v14 §7.4: deferred region repaints (selection change / DEL / objects fetch) - region only
                        Rect dr = null; boolean df = false;
                        synchronized (pendLock) {
                            if (pendingFull || pendingRect != null) {
                                df = pendingFull; dr = pendingRect;
                                pendingFull = false; pendingRect = null;
                            }
                        }
                        if (df || camDirty) { camDirty = false; repaintWorld(); pushDirty(); }
                        else if (dr != null) repaintRect(dr);
                        // v14 §7.6: a move POST failed or its echo never arrived -> drop the preview offset
                        if (moveFailFlag) { moveFailFlag = false; selMoveEnded(false); }
                        if (moveCancelFlag) { moveCancelFlag = false; selMoveEnded(true); }
                        if (movePending && sdMode == SD_NONE && System.currentTimeMillis() - moveCommitMs > 3500L) selMoveEnded(true);
                        // v14: a committed resize preview is dropped once the mirror refreshed (or after 1.5 s)
                        if (prevCommitted && sdMode == SD_NONE
                                && (modelVersion != prevModelVer || System.currentTimeMillis() - prevCommitMs > 1500L)) {
                            // v15: measure the region while the preview override is still active - clearing
                            // prevGeomActive first hid stale preview pixels outside the model bbox. The union
                            // (model + preview, attach resolved) is repainted in both cases, so dropping the
                            // override can never leave a ghost behind.
                            Rect unionR = idsUnionScreenRect(selSnapshot());
                            prevCommitted = false; prevGeomActive = false; prevGeomId = 0L; pgSnapId = 0L;
                            if (unionR != null && !unionR.isEmpty()) repaintRect(unionR);
                        }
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
            drawWorld(c);
            renderAll();
            synchronized (dirtyNow) { dirtyNow.set(0, 0, buffer.getWidth(), buffer.getHeight()); }
            notifyView();
        }

        /**
         * v14 §7.4: the one shared draw pass. Layer order (§1.5): notes -> shapes -> arrows -> ink ->
         * selection overlay. The caller fills the background (white) within the clip.
         */
        private void drawWorld(Canvas c) {
            drawNotes(c);
            drawShapes(c);
            drawArrows(c);
            drawStrokes(c);
            drawSelection(c);
        }

        private void drawStrokes(Canvas c) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            synchronized (strokes) {
                for (WStroke s : strokes) {
                    if (s.pts.size() < 2) continue;
                    applyStrokeStyle(p, s);          // v10: alpha / highlighter; plain pen is unchanged
                    float ox = isMovingId(s.id) ? dragDx : 0f;   // v14: move preview is a draw-time offset only
                    float oy = isMovingId(s.id) ? dragDy : 0f;
                    Path path = new Path();
                    float[] f = s.pts.get(0);
                    path.moveTo((f[0] + ox) * camScale + camX, (f[1] + oy) * camScale + camY);
                    for (int i = 1; i < s.pts.size(); i++) {
                        float[] q = s.pts.get(i);
                        path.lineTo((q[0] + ox) * camScale + camX, (q[1] + oy) * camScale + camY);
                    }
                    c.drawPath(path, p);
                }
            }
            p.setXfermode(null);
        }

        /**
         * v14 §7.4: region-limited twin of repaintWorld(): clip -> white -> notes -> shapes -> arrows ->
         * strokes -> selection overlay -> restore; renderAll(); dirtyNow |= r; push; ONE GU on r (§0.5.7).
         * Callers: the render loop (never while penDownNow) and, while the pen is down, the pen thread.
         */
        void repaintRect(Rect r) {
            if (buffer == null || r == null) return;
            Rect rr = new Rect(r);
            if (!rr.intersect(0, 0, buffer.getWidth(), buffer.getHeight())) return;
            if (rr.width() <= 0 || rr.height() <= 0) return;
            Canvas c = new Canvas(buffer);
            c.save();
            c.clipRect(rr);
            c.drawColor(Color.WHITE);
            drawWorld(c);
            c.restore();
            renderAll();
            synchronized (dirtyNow) { dirtyNow.union(rr); }
            if (PUSH) pushDirty(); else postPartial();
            try {
                EpdController.invalidate(this, rr.left, rr.top, rr.right, rr.bottom, UpdateMode.GU);   // §0.5.7: GU, never GC
            } catch (Throwable t) { Log.w(TAG, "SEL_GU fail " + t); }
            Log.i(TAG, "SEL_REPAINT rect=" + rr.left + "," + rr.top + "," + rr.right + "," + rr.bottom);
        }

        // ---------------- v10: sticky notes (documents < notes < ink) ----------------

        /** v14 §7.2: raised by WebSink.objectsChanged()/notesChanged(); the render loop does the refetch. */
        void requestObjectsRefresh() { objectsDirty = true; }

        /**
         * v14 §7.2: render loop -> one background GET /api/objects -> volatile notes + objects + objsSeq,
         * then repaintRect(union of the old and the new content bboxes). Deferred while the pen is down.
         * A failed fetch keeps the previous lists on screen untouched.
         */
        void renderObjectsAndRepaint() {
            if (objectsFetching) { objectsDirty = true; return; }        // a refetch is already in flight
            if (penDownNow) { objectsDirty = true; return; }             // never mutate the mirror mid-gesture
            objectsFetching = true;
            Thread t = new Thread(() -> {
                ObjectsSnap got = null;
                try { got = fetchObjects(); }
                catch (Throwable e) { Log.w(TAG, "OBJECTS_FETCH fail " + e); }
                finally { objectsFetching = false; }
                if (got == null) return;                            // keep the previous lists
                long cur = objsSeq;
                if (got.seq >= 0 && cur >= 0 && got.seq < cur) {     // older than a move we already applied
                    Log.i(TAG, "OBJECTS_STALE seq=" + got.seq + " have=" + cur);
                    objectsDirty = true;
                    return;
                }
                List<Note> oldNotes = notes;
                List<Obj> oldObjs = objects;
                float[] region = newBox();
                float[] ob = contentBounds(oldNotes, oldObjs);
                float[] nb = contentBounds(got.notes, got.objects);
                if (!boxEmpty(ob)) boxAdd(region, ob[0], ob[1], ob[2], ob[3]);
                if (!boxEmpty(nb)) boxAdd(region, nb[0], nb[1], nb[2], nb[3]);
                if (got.seq >= 0) objsSeq = got.seq;
                // §7.6: if this snapshot already carries our committed preview offset, drop the offset first
                // (otherwise the draw pass would apply it twice for the few ms until RC_OBJ_MOVE drains).
                if (movePending && fetchedContainsPreview(moveIds, dragDx, dragDy, oldNotes, oldObjs, got.notes, got.objects)) {
                    movePending = false; moveIds = null; dragDx = 0f; dragDy = 0f;
                }
                notes = got.notes;                                  // volatile publish (read by the draw pass)
                objects = got.objects;
                modelVersion++;
                Log.i(TAG, "OBJECTS n=" + got.notes.size() + " objs=" + got.objects.size() + " seq=" + got.seq);
                if (penDownNow) requestRepaintForWorldBox(region);
                else repaintRegionOrWorldBox(region);
            }, "ObjectsFetch");
            t.setDaemon(true);
            t.start();
        }

        /** v14: does the freshly fetched data already contain our committed preview offset? */
        private boolean fetchedContainsPreview(long[] ids, float dx, float dy,
                                               List<Note> on, List<Obj> oo, List<Note> nn, List<Obj> no) {
            if (ids == null || ids.length == 0 || (dx == 0f && dy == 0f)) return false;
            for (long id : ids) {
                float[] b0 = new float[4], b1 = new float[4];
                if (!findBox(on, oo, id, b0) || !findBox(nn, no, id, b1)) return false;   // vanished: let the frame decide
                if (Math.abs((b0[0] + dx) - b1[0]) > 0.6f || Math.abs((b0[1] + dy) - b1[1]) > 0.6f
                        || Math.abs(b0[2] - b1[2]) > 0.6f || Math.abs(b0[3] - b1[3]) > 0.6f) return false;
            }
            return true;
        }

        private static boolean findBox(List<Note> ns, List<Obj> os, long id, float[] box) {
            if (ns != null) for (Note n : ns) {
                if (n != null && n.id == id) { box[0] = n.x; box[1] = n.y; box[2] = n.x + n.w; box[3] = n.y + n.h; return true; }
            }
            if (os != null) for (Obj o : os) {
                if (o != null && o.id == id) {
                    float[] b = objBounds(o);
                    box[0] = b[0]; box[1] = b[1]; box[2] = b[2]; box[3] = b[3];
                    return true;
                }
            }
            return false;
        }

        /** v14 §8.2: GET http://127.0.0.1:&lt;boardPort&gt;/api/objects -> {"seq":N,"notes":[…],"objects":[…]} */
        private ObjectsSnap fetchObjects() {
            int port = boardPort;
            if (port <= 0) return null;
            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/objects").openConnection();
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code != 200) { Log.w(TAG, "OBJECTS_HTTP " + code); return null; }
                in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                String body = bos.toString("UTF-8");
                JSONObject root = new JSONObject(body);
                ObjectsSnap out = new ObjectsSnap();
                out.seq = root.optLong("seq", -1L);
                List<Note> ns = new ArrayList<>();
                JSONArray na = root.optJSONArray("notes");
                if (na != null) for (int i = 0; i < na.length(); i++) {
                    JSONObject o = na.optJSONObject(i);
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
                    ns.add(nt);
                }
                List<Obj> os = new ArrayList<>();
                JSONArray oa = root.optJSONArray("objects");
                if (oa != null) for (int i = 0; i < oa.length(); i++) {
                    JSONObject o = oa.optJSONObject(i);
                    if (o == null) continue;
                    Obj ob = new Obj();
                    ob.id = o.optLong("id", 0L);
                    ob.k = o.optString("k", "rect");
                    ob.seq = o.optLong("seq", 0L);
                    ob.color = parseHexColor(o.optString("c", "#111111"), 0xFF111111);
                    ob.f = (float) o.optDouble("f", 0.15d);
                    ob.rev = o.optInt("rev", 0);
                    float wj = (float) o.optDouble("w", Double.NaN);           // see note below: "w" is overloaded
                    float altBw = 0f;
                    String[] bk = {"bw", "sw", "lw", "bd"};
                    for (int b = 0; b < bk.length; b++) {
                        if (o.has(bk[b]) && !o.isNull(bk[b])) { altBw = (float) o.optDouble(bk[b], 0d); break; }
                    }
                    if ("arrow".equals(ob.k)) {
                        ob.x1 = (float) o.optDouble("x1", 0d);
                        ob.y1 = (float) o.optDouble("y1", 0d);
                        ob.x2 = (float) o.optDouble("x2", 0d);
                        ob.y2 = (float) o.optDouble("y2", 0d);
                        ob.bw = (altBw > 0f) ? altBw : ((!Float.isNaN(wj) && wj > 0f && wj <= 12f) ? wj : 3f);
                        JSONObject att = o.optJSONObject("attach");
                        if (att != null) {
                            ob.attachA = att.isNull("a") ? 0L : att.optLong("a", 0L);
                            ob.attachB = att.isNull("b") ? 0L : att.optLong("b", 0L);
                        }
                    } else {
                        ob.x = (float) o.optDouble("x", 0d);
                        ob.y = (float) o.optDouble("y", 0d);
                        ob.h = (float) o.optDouble("h", 0d);
                        // The §8.1 examples print "w" twice inside one object (bbox width, then border width)
                        // and JSON keeps the last one. When the raw text shows two different "w" values the
                        // first is the geometry and the last is the border; otherwise "w" is the geometry.
                        float gw = wj;
                        float bwv = altBw;
                        float first = firstWInRaw(body, ob.id);
                        if (!Float.isNaN(first) && !Float.isNaN(wj) && Math.abs(first - wj) > 1e-4f) {
                            gw = first;
                            if (bwv <= 0f && wj > 0f && wj <= 12f) bwv = wj;
                        } else if (Float.isNaN(gw) && !Float.isNaN(first)) {
                            gw = first;
                        }
                        if (Float.isNaN(gw)) gw = 20f;
                        ob.w = gw;
                        ob.bw = (bwv > 0f) ? bwv : 2f;
                    }
                    os.add(ob);
                }
                out.notes = ns;
                out.objects = os;
                return out;
            } catch (Throwable t) {
                Log.w(TAG, "OBJECTS_FETCH fail " + t);      // keep the previous lists on screen
                return null;
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignore) {}
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
            }
        }

        /** First "w": value after the object's "id":N in the raw body (duplicate-key recovery, §8.1). */
        private static float firstWInRaw(String body, long id) {
            String key = "\"id\":" + id + ",";
            int p = body.indexOf(key);
            if (p < 0) p = body.indexOf("\"id\":" + id);
            if (p < 0) return Float.NaN;
            int lim = Math.min(body.length(), p + 600);
            int q = body.indexOf("\"w\":", p);
            if (q < 0 || q > lim) return Float.NaN;
            return numAt(body, q + 4);
        }

        /** Parses one JSON number starting at from; NaN when there is none. */
        private static float numAt(String s, int from) {
            int i = from;
            while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
            int st = i;
            while (i < s.length()) {
                char ch = s.charAt(i);
                if ((ch >= '0' && ch <= '9') || ch == '-' || ch == '+' || ch == '.' || ch == 'e' || ch == 'E') i++;
                else break;
            }
            if (i == st) return Float.NaN;
            try { return Float.parseFloat(s.substring(st, i)); } catch (Throwable t) { return Float.NaN; }
        }

        /** Repaint the smallest safe region for a changed world box; a big one falls back to repaintWorld(). */
        private void repaintRegionOrWorldBox(float[] box) {
            if (buffer == null) return;
            if (box == null || boxEmpty(box)) { repaintWorld(); pushDirty(); return; }
            Rect r = worldToScreen(box, 14f);
            if (!r.intersect(0, 0, buffer.getWidth(), buffer.getHeight())) { repaintWorld(); pushDirty(); return; }
            long area = (long) r.width() * (long) r.height();
            long full = (long) buffer.getWidth() * (long) buffer.getHeight();
            if (area * 10L > full * 6L) { repaintWorld(); pushDirty(); return; }   // > 60 %: full repaint
            repaintRect(r);
        }

        /** Same decision as repaintRegionOrWorldBox, but deferred to the render loop (pen still down). */
        private void requestRepaintForWorldBox(float[] box) {
            if (buffer == null) return;
            if (box == null || boxEmpty(box)) { requestRepaintFull(); return; }
            Rect r = worldToScreen(box, 14f);
            if (!r.intersect(0, 0, buffer.getWidth(), buffer.getHeight())) { requestRepaintFull(); return; }
            long area = (long) r.width() * (long) r.height();
            long full = (long) buffer.getWidth() * (long) buffer.getHeight();
            if (area * 10L > full * 6L) { requestRepaintFull(); return; }
            requestRepaintRect(r);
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
                float nx = n.x, ny = n.y, nw = n.w, nh = n.h;                // v14: drag-preview offset at draw time only
                if (prevGeomActive && prevGeomId == n.id) { nx = pgX; ny = pgY; nw = pgW; nh = pgH; }
                else if (isMovingId(n.id)) { nx += dragDx; ny += dragDy; }
                float l = nx * s + camX, t = ny * s + camY;
                float r = (nx + nw) * s + camX, b = (ny + nh) * s + camY;
                if (r < 0f || b < 0f || l > bw || t > bh) continue;          // fully off-screen
                float rad = 6f * s;
                bg.setColor(hlTint(n.color, 0.16f));                         // 16 % palette tint fill
                c.drawRoundRect(l, t, r, b, rad, rad, bg);
                bd.setColor(n.color);
                bd.setStrokeWidth(Math.max(1f, 2f * s));                     // 2 world units border
                c.drawRoundRect(l, t, r, b, rad, rad, bd);
                String text = (n.text == null) ? "" : n.text;
                if (text.length() == 0 || nw <= 20f || nh <= 20f) continue;
                tp.setTextSize(16f * s);                                     // 16 world units, like the viewer
                int tw = Math.max(1, (int) ((nw - 20f) * s));
                int maxLines = Math.max(1, (int) ((nh - 20f) / 20f));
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

        // =====================================================================================
        // v14: select / move / resize on the tablet (design-select-move §7; constants §0.4)
        // =====================================================================================

        static final int SEL_MAX = 64;                 // §2.1: tablet selection cap
        static final float SEL_TOL_PX = 10f;           // TOL  = 10 / camScale   (screen px == world * camScale)
        static final float SEL_HTOL_PX = 12f;          // HTOL = 12 / camScale
        static final float SEL_HANDLE_PX = 8f;         // handles drawn at 8 / camScale
        static final float SEL_INFLATE_PX = 6f;        // selection outline inflated by 6 / camScale
        static final float SEL_TAP_PX = 6f;            // §7.5: pen travel below this is a tap, not a drag
        static final float SEL_MIN_REPAINT_PX = 4f;    // §7.6: preview repaint only after >= 4 screen px
        static final long SEL_DRAG_MS = 160L;          // §0.4 DRAG_HZ = 6 (160 ms)
        static final float SEL_SNAP_PX = 24f;          // §0.4 SNAP = 24 / min(1, camScale) world units
        static final float SEL_ARROW_MIN = 20f;        // §8.5: arrow length >= MIN_SHAPE (server 400 below)
        static final int SEL_COLOR = 0xFF1B6EF3;       // #1B6EF3 outline / handles
        static final String UID_TABLET = "tablet";     // uid for tablet-originated /api/obj and /api/del
        static final int SD_NONE = 0, SD_MOVE = 1, SD_MARQUEE = 2, SD_HANDLE = 3;

        volatile boolean selectMode = false;           // §2.1: SEL button (volatile; never touches the buffer)
        private final Object selLock = new Object();
        private volatile long[] sel = new long[0];     // selected ids, replaced (never mutated), <= SEL_MAX
        private volatile int sdMode = SD_NONE;         // gesture in flight (pen thread writes, render loop reads)
        private float sdDownSx, sdDownSy, sdDownWx, sdDownWy, sdCurSx, sdCurSy;
        private float lastPrevSx, lastPrevSy;
        private long lastDragMs = 0L;
        private final Rect lastPrevBox = new Rect();   // region painted by the previous preview step
        private long hitId = 0L;                       // object picked at selDown
        // move preview: (dragDx,dragDy) is a draw-time offset for moveIds; the model changes only on the echo
        private long[] moveIds = null;
        private float dragDx = 0f, dragDy = 0f;
        private volatile boolean movePending = false;
        private long moveCommitMs = 0L;
        private volatile boolean moveFailFlag = false, moveCancelFlag = false;
        // handle (resize) preview: geometry override for one id, drawn until the mirror refreshes
        private long hId = 0L;
        private int hIdx = -1;
        private String hKind = "";
        private float hX, hY, hW, hH, hX1, hY1, hX2, hY2;
        private int hRev = 0;
        private volatile boolean prevGeomActive = false;
        private volatile long prevGeomId = 0L;
        private float pgX, pgY, pgW, pgH, pgX1, pgY1, pgX2, pgY2;
        private int pgRev = 0;
        // v15 §4.7: preview attach of the arrow end being dragged and the bbox it snapped to (0 = none).
        // Written by the pen thread, read by the draw pass; live only while prevGeomActive (same id).
        private long pgAttA = 0L, pgAttB = 0L;
        private volatile long pgSnapId = 0L;
        private volatile boolean prevCommitted = false;
        private long prevModelVer = 0L;
        private long prevCommitMs = 0L;
        // deferred repaints (UI thread / fetch thread -> render loop, never directly from the UI thread)
        private final Object pendLock = new Object();
        private Rect pendingRect = null;
        private boolean pendingFull = false;

        // ---------------- selection state (§2.1, §7.3) ----------------

        int selCount() { long[] a = sel; return a == null ? 0 : a.length; }

        boolean toggleSelectMode() {
            selectMode = !selectMode;
            if (!selectMode) {                          // leaving SEL: drop the selection, erase the overlay
                long[] old = takeSelection();
                if (old.length > 0) { requestRepaintRect(selScreenRect(old)); updateSelHud(); }
            }
            return selectMode;
        }

        long[] takeSelection() {
            synchronized (selLock) { long[] old = sel; sel = new long[0]; return old; }
        }

        private long[] selSnapshot() { long[] a = sel; return (a == null) ? new long[0] : a; }

        private static boolean contains(long[] a, long v) {
            if (a == null) return false;
            for (long x : a) if (x == v) return true;
            return false;
        }

        private static long[] cleanSel(long[] ids) {
            if (ids == null) return new long[0];
            long[] out = new long[Math.min(SEL_MAX, ids.length)];
            int j = 0;
            for (long v : ids) {
                if (v == 0L || j >= out.length) continue;
                boolean dup = false;
                for (int k = 0; k < j; k++) if (out[k] == v) { dup = true; break; }
                if (!dup) out[j++] = v;
            }
            if (j == out.length) return out;
            long[] trim = new long[j];
            System.arraycopy(out, 0, trim, 0, j);
            return trim;
        }

        /** §7.3: a selection change repaints only the union of the old and the new selection rects. */
        private void setSel(long[] ids) {
            long[] clean = cleanSel(ids);
            long[] old;
            synchronized (selLock) { old = sel; sel = clean; }
            Rect u = new Rect();
            Rect ro = selScreenRect(old);
            if (!ro.isEmpty()) u.union(ro);
            Rect rn = selScreenRect(clean);
            if (!rn.isEmpty()) u.union(rn);
            if (!u.isEmpty()) repaintRect(u);
            updateSelHud();
            Log.i(TAG, "SEL n=" + clean.length);
        }

        /** Screen rect covering the selection overlay of ids (bbox + 6 px inflation + handle margin). */
        private Rect selScreenRect(long[] ids) {
            Rect out = new Rect();
            if (ids == null || ids.length == 0 || buffer == null) return out;
            float[] box = newBox();
            float[] b = new float[4];
            for (long id : ids) if (bboxOf(id, false, b)) boxAdd(box, b[0], b[1], b[2], b[3]);
            if (boxEmpty(box)) return out;
            return worldToScreen(box, 12f);
        }

        /** UI thread (DEL): repaint the overlay area of ids; the render loop does the actual paint. */
        void repaintSelIds(long[] ids) { requestRepaintRect(selScreenRect(ids)); }

        void requestRepaintRect(Rect r) {
            if (r == null || r.isEmpty()) return;
            synchronized (pendLock) {
                if (pendingFull) return;
                if (pendingRect == null) pendingRect = new Rect(r);
                else pendingRect.union(r);
            }
        }

        void requestRepaintFull() {
            synchronized (pendLock) { pendingFull = true; pendingRect = null; }
        }

        // ---------------- small geometry helpers ----------------

        /** World box accumulator {l,t,r,b}; empty while r < l. */
        private static float[] newBox() {
            return new float[]{Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        }

        private static void boxAdd(float[] box, float l, float t, float r, float b) {
            if (l > r) { float x = l; l = r; r = x; }
            if (t > b) { float x = t; t = b; b = x; }
            if (box[2] < box[0] || box[3] < box[1]) { box[0] = l; box[1] = t; box[2] = r; box[3] = b; return; }
            if (l < box[0]) box[0] = l;
            if (t < box[1]) box[1] = t;
            if (r > box[2]) box[2] = r;
            if (b > box[3]) box[3] = b;
        }

        private static boolean boxEmpty(float[] box) {
            return box == null || box[2] < box[0] || box[3] < box[1];
        }

        private Rect worldToScreen(float[] box, float pad) {
            Rect r = new Rect();
            r.set((int) Math.floor(box[0] * camScale + camX - pad),
                  (int) Math.floor(box[1] * camScale + camY - pad),
                  (int) Math.ceil(box[2] * camScale + camX + pad),
                  (int) Math.ceil(box[3] * camScale + camY + pad));
            return r;
        }

        private static float r1(float v) { return Math.round(v * 10f) / 10f; }
        private static String num1(float v) { return String.format(Locale.US, "%.1f", v); }
        private static String hexOf(int color) { return String.format(Locale.US, "#%06X", color & 0xFFFFFF); }

        private static float[] objBounds(Obj o) {
            if ("arrow".equals(o.k)) {
                return new float[]{Math.min(o.x1, o.x2), Math.min(o.y1, o.y2), Math.max(o.x1, o.x2), Math.max(o.y1, o.y2)};
            }
            return new float[]{o.x, o.y, o.x + o.w, o.y + o.h};
        }

        private static float[] contentBounds(List<Note> ns, List<Obj> os) {
            float[] box = newBox();
            if (ns != null) for (Note n : ns) if (n != null) boxAdd(box, n.x, n.y, n.x + n.w, n.y + n.h);
            if (os != null) for (Obj o : os) if (o != null) {
                float[] b = objBounds(o);
                boxAdd(box, b[0], b[1], b[2], b[3]);
            }
            return box;
        }

        private boolean isMovingId(long id) {
            long[] a = moveIds;
            if (a == null) return false;
            for (long v : a) if (v == id) return true;
            return false;
        }

        private Obj findObj(long id) {
            List<Obj> os = objects;
            if (os == null) return null;
            for (Obj o : os) if (o != null && o.id == id) return o;
            return null;
        }

        private static Obj copyObj(Obj o) {
            Obj c = new Obj();
            c.id = o.id; c.k = o.k; c.seq = o.seq;
            c.x = o.x; c.y = o.y; c.w = o.w; c.h = o.h; c.rev = o.rev;
            c.x1 = o.x1; c.y1 = o.y1; c.x2 = o.x2; c.y2 = o.y2;
            c.color = o.color; c.bw = o.bw; c.f = o.f;
            c.attachA = o.attachA; c.attachB = o.attachB;
            return c;
        }

        private static boolean sharesAny(long[] a, long[] b) {
            if (a == null || b == null) return false;
            for (long x : a) for (long y : b) if (x == y) return true;
            return false;
        }

        /** World bbox of any selectable id. preview=true applies the active move / resize preview. */
        private boolean bboxOf(long id, boolean preview, float[] box) {
            List<Note> ns = notes;
            if (ns != null) for (Note n : ns) {
                if (n == null || n.id != id) continue;
                float x = n.x, y = n.y, w = n.w, h = n.h;
                if (preview && prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; }
                else if (preview && isMovingId(id)) { x += dragDx; y += dragDy; }
                box[0] = x; box[1] = y; box[2] = x + w; box[3] = y + h;
                return true;
            }
            List<Obj> os = objects;
            if (os != null) for (Obj o : os) {
                if (o == null || o.id != id) continue;
                if ("arrow".equals(o.k)) {
                    float[] e = new float[4];                       // v15: preview + attach resolved (§4.4)
                    arrowEndsOf(o, preview, e);
                    box[0] = Math.min(e[0], e[2]); box[1] = Math.min(e[1], e[3]);
                    box[2] = Math.max(e[0], e[2]); box[3] = Math.max(e[1], e[3]);
                    return true;
                }
                float x = o.x, y = o.y, w = o.w, h = o.h;
                if (preview && prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; }
                else if (preview && isMovingId(id)) { x += dragDx; y += dragDy; }
                box[0] = x; box[1] = y; box[2] = x + w; box[3] = y + h;
                return true;
            }
            float dx = (preview && isMovingId(id)) ? dragDx : 0f;
            float dy = (preview && isMovingId(id)) ? dragDy : 0f;
            synchronized (strokes) {
                for (int i = 0; i < strokes.size(); i++) {
                    WStroke s = strokes.get(i);
                    if (s == null || s.id == 0 || s.id != id) continue;
                    return strokeBounds(s, dx, dy, box);
                }
            }
            return false;
        }

        /** Attach targets are notes and shapes only (never arrows, §4.8) - also stops recursion. */
        private boolean bboxOfAttachTarget(long id, boolean preview, float[] box) {
            List<Note> ns = notes;
            if (ns != null) for (Note n : ns) {
                if (n == null || n.id != id) continue;
                float x = n.x, y = n.y, w = n.w, h = n.h;
                if (preview && prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; }
                else if (preview && isMovingId(id)) { x += dragDx; y += dragDy; }
                box[0] = x; box[1] = y; box[2] = x + w; box[3] = y + h;
                return true;
            }
            List<Obj> os = objects;
            if (os != null) for (Obj o : os) {
                if (o == null || o.id != id || "arrow".equals(o.k)) continue;
                float x = o.x, y = o.y, w = o.w, h = o.h;
                if (preview && prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; }
                else if (preview && isMovingId(id)) { x += dragDx; y += dragDy; }
                box[0] = x; box[1] = y; box[2] = x + w; box[3] = y + h;
                return true;
            }
            return false;
        }

        private static boolean strokeBounds(WStroke s, float dx, float dy, float[] box) {
            int n = s.pts.size();
            if (n == 0) return false;
            float l = Float.MAX_VALUE, t = Float.MAX_VALUE, r = -Float.MAX_VALUE, b = -Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                float[] p = s.pts.get(i);
                float x = p[0] + dx, y = p[1] + dy;
                if (x < l) l = x;
                if (y < t) t = y;
                if (x > r) r = x;
                if (y > b) b = y;
            }
            float pad = Math.max(0.5f, s.w * 0.5f);
            box[0] = l - pad; box[1] = t - pad; box[2] = r + pad; box[3] = b + pad;
            return true;
        }

        /** v14 §4.4: border point of bbox b along centre -> (tx,ty), MARGIN 6 world units outside. */
        private static float[] edgePoint(float[] b, float tx, float ty) {
            float cx = (b[0] + b[2]) * 0.5f, cy = (b[1] + b[3]) * 0.5f;
            float dx = tx - cx, dy = ty - cy;
            if (Math.abs(dx) < 1e-6f && Math.abs(dy) < 1e-6f) return new float[]{cx, cy};
            float hw = (b[2] - b[0]) * 0.5f + 6f, hh = (b[3] - b[1]) * 0.5f + 6f;
            float k = Math.min(hw / Math.max(1e-6f, Math.abs(dx)), hh / Math.max(1e-6f, Math.abs(dy)));
            return new float[]{cx + dx * k, cy + dy * k};
        }

        /** v14 §4.4: pure arrow endpoint function (same numbers as the viewer and the server). */
        private static float[] arrowEnds(float x1, float y1, float x2, float y2, float[] bA, float[] bB) {
            float cAx = (bA != null) ? (bA[0] + bA[2]) * 0.5f : x1;
            float cAy = (bA != null) ? (bA[1] + bA[3]) * 0.5f : y1;
            float cBx = (bB != null) ? (bB[0] + bB[2]) * 0.5f : x2;
            float cBy = (bB != null) ? (bB[1] + bB[3]) * 0.5f : y2;
            if (bA != null) {
                float[] p = edgePoint(bA, (bB != null) ? cBx : x2, (bB != null) ? cBy : y2);
                x1 = p[0]; y1 = p[1];
            }
            if (bB != null) {
                float[] p = edgePoint(bB, (bA != null) ? cAx : x1, (bA != null) ? cAy : y1);
                x2 = p[0]; y2 = p[1];
            }
            return new float[]{x1, y1, x2, y2};
        }

        private static float segDist(float px, float py, float ax, float ay, float bx, float by) {
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            float t = (l2 <= 1e-9f) ? 0f : ((px - ax) * dx + (py - ay) * dy) / l2;
            if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
            float qx = ax + t * dx, qy = ay + t * dy;
            return (float) Math.hypot(px - qx, py - qy);
        }

        /**
         * v15 §4.4: the visible endpoints of an arrow - model geometry (or the active preview) with the
         * attach rules applied. Drawing, hit-test, handle placement and the previews all go through this,
         * so they can never disagree. preview=true honours the move offset and the endpoint-drag preview
         * (pg* geometry + pgAtt* attach + pgSnapId target).
         */
        private void arrowEndsOf(Obj o, boolean preview, float[] out) {
            float x1 = o.x1, y1 = o.y1, x2 = o.x2, y2 = o.y2;
            long aA = o.attachA, aB = o.attachB;
            if (preview && prevGeomActive && prevGeomId == o.id) {
                x1 = pgX1; y1 = pgY1; x2 = pgX2; y2 = pgY2; aA = pgAttA; aB = pgAttB;
            } else if (preview && isMovingId(o.id)) {
                x1 += dragDx; y1 += dragDy; x2 += dragDx; y2 += dragDy;
            }
            if (aA == 0L && aB == 0L) { out[0] = x1; out[1] = y1; out[2] = x2; out[3] = y2; return; }
            float[] bA = new float[4], bB = new float[4];
            boolean ha = aA != 0L && bboxOfAttachTarget(aA, preview, bA);
            boolean hb = aB != 0L && bboxOfAttachTarget(aB, preview, bB);
            float[] e = arrowEnds(x1, y1, x2, y2, ha ? bA : null, hb ? bB : null);
            out[0] = e[0]; out[1] = e[1]; out[2] = e[2]; out[3] = e[3];
        }

        /** §0.4: SNAP = 24 / min(1, camScale) world units (>= 24 world at any zoom). */
        private float snapWorld() { return SEL_SNAP_PX / Math.min(1f, camScale); }

        /** Distance from a point to a world box; 0 when the point is inside. */
        private static float boxDist(float l, float t, float r, float b, float x, float y) {
            float dx = (x < l) ? (l - x) : ((x > r) ? (x - r) : 0f);
            float dy = (y < t) ? (t - y) : ((y > b) ? (y - b) : 0f);
            return (float) Math.hypot(dx, dy);
        }

        /**
         * v15 §4.7: top-most note/shape whose bbox is within SNAP of (x,y); 0 = none. Attach targets are
         * notes and shapes only (§4.8, never arrows). excludeId (the other end's target) is skipped so the
         * commit can never attach both ends to one box (edge points collapse -> length 0 -> server 400).
         */
        private long snapTarget(float x, float y, long excludeId, float[] outBox) {
            float lim = snapWorld();
            long best = 0L;
            float bestD = Float.MAX_VALUE;
            float[] b = new float[4];
            List<Obj> os = objects;
            if (os != null) for (int i = os.size() - 1; i >= 0; i--) {          // shapes, top-most first
                Obj o = os.get(i);
                if (o == null || o.id == excludeId || "arrow".equals(o.k)) continue;
                float d = boxDist(o.x, o.y, o.x + o.w, o.y + o.h, x, y);
                if (d <= lim && d < bestD) {
                    bestD = d; best = o.id;
                    b[0] = o.x; b[1] = o.y; b[2] = o.x + o.w; b[3] = o.y + o.h;
                }
            }
            List<Note> ns = notes;
            if (ns != null) for (int i = ns.size() - 1; i >= 0; i--) {          // notes, top-most first
                Note n = ns.get(i);
                if (n == null || n.id == excludeId) continue;
                float d = boxDist(n.x, n.y, n.x + n.w, n.y + n.h, x, y);
                if (d <= lim && d < bestD) {
                    bestD = d; best = n.id;
                    b[0] = n.x; b[1] = n.y; b[2] = n.x + n.w; b[3] = n.y + n.h;
                }
            }
            if (best != 0L && outBox != null) {
                outBox[0] = b[0]; outBox[1] = b[1]; outBox[2] = b[2]; outBox[3] = b[3];
            }
            return best;
        }

        /** §2.3 (4): point-to-segment distance <= max(st.w/2, tol). */
        private static boolean hitStroke(WStroke s, float x, float y, float tol) {
            int n = s.pts.size();
            if (n == 0) return false;
            float lim = Math.max(s.w * 0.5f, tol);
            if (n == 1) {
                float[] p = s.pts.get(0);
                return (float) Math.hypot(x - p[0], y - p[1]) <= lim;
            }
            for (int i = 1; i < n; i++) {
                float[] a = s.pts.get(i - 1), b = s.pts.get(i);
                if (segDist(x, y, a[0], a[1], b[0], b[1]) <= lim) return true;
            }
            return false;
        }

        /** v14 §2.3 hit test in world coords: shapes -> notes -> arrows -> strokes (top-most first). */
        private long pick(float x, float y, float tol) {
            List<Obj> os = objects;
            if (os != null) for (int i = os.size() - 1; i >= 0; i--) {
                Obj o = os.get(i);
                if (o == null || "arrow".equals(o.k)) continue;
                if (x >= o.x && x <= o.x + o.w && y >= o.y && y <= o.y + o.h) return o.id;
            }
            List<Note> ns = notes;
            if (ns != null) for (int i = ns.size() - 1; i >= 0; i--) {
                Note n = ns.get(i);
                if (n == null) continue;
                if (x >= n.x && x <= n.x + n.w && y >= n.y && y <= n.y + n.h) return n.id;
            }
            if (os != null) for (int i = os.size() - 1; i >= 0; i--) {
                Obj o = os.get(i);
                if (o == null || !"arrow".equals(o.k)) continue;
                float[] e = new float[4];
                arrowEndsOf(o, false, e);                          // v15 §2.3.3: hit-test the visible segment
                if (segDist(x, y, e[0], e[1], e[2], e[3]) <= Math.max(o.bw * 0.5f, tol)) return o.id;
            }
            synchronized (strokes) {
                for (int i = strokes.size() - 1; i >= 0; i--) {
                    WStroke s = strokes.get(i);
                    if (s == null || s.id == 0) continue;
                    if (hitStroke(s, x, y, tol)) return s.id;
                }
            }
            return 0L;
        }

        /**
         * World handle positions of a single selection (preview applied): 4 bbox corners for
         * note/rect/ellipse, 2 endpoints for line/arrow, none for strokes. Returns the count.
         */
        private int handlePoints(long id, float[] out) {
            List<Note> ns = notes;
            if (ns != null) for (Note n : ns) {
                if (n == null || n.id != id) continue;
                float x = n.x, y = n.y, w = n.w, h = n.h;
                if (prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; }
                else if (isMovingId(id)) { x += dragDx; y += dragDy; }
                out[0] = x; out[1] = y; out[2] = x + w; out[3] = y;
                out[4] = x + w; out[5] = y + h; out[6] = x; out[7] = y + h;
                return 4;
            }
            List<Obj> os = objects;
            if (os != null) for (Obj o : os) {
                if (o == null || o.id != id) continue;
                if ("arrow".equals(o.k)) {
                    float[] e = new float[4];
                    arrowEndsOf(o, true, e);                       // v15: handles sit on the visible ends
                    out[0] = e[0]; out[1] = e[1]; out[2] = e[2]; out[3] = e[3];
                    return 2;
                }
                float x = o.x, y = o.y, w = o.w, h = o.h;
                int rev = o.rev;
                if (prevGeomActive && prevGeomId == id) { x = pgX; y = pgY; w = pgW; h = pgH; rev = pgRev; }
                else if (isMovingId(id)) { x += dragDx; y += dragDy; }
                if ("line".equals(o.k)) {
                    if (rev != 0) { out[0] = x + w; out[1] = y; out[2] = x; out[3] = y + h; }
                    else { out[0] = x; out[1] = y; out[2] = x + w; out[3] = y + h; }
                    return 2;
                }
                out[0] = x; out[1] = y; out[2] = x + w; out[3] = y;
                out[4] = x + w; out[5] = y + h; out[6] = x; out[7] = y + h;
                return 4;
            }
            return 0;
        }

        /** Handle index under the pen (screen px), or -1. HTOL = 12 screen px (§0.4). */
        private int handleAt(long id, float sx, float sy) {
            float[] h = new float[8];
            int n = handlePoints(id, h);
            if (n <= 0) return -1;
            for (int i = 0; i < n; i++) {
                float hx = h[i * 2] * camScale + camX, hy = h[i * 2 + 1] * camScale + camY;
                if (Math.abs(sx - hx) <= SEL_HTOL_PX && Math.abs(sy - hy) <= SEL_HTOL_PX) return i;
            }
            return -1;
        }

        // ---------------- v14 drawing: shapes, arrows, selection overlay (§5.3, §4.6, §2.6) ----------------

        /** v14 §5.3: rect / ellipse / line (mirror only - the tablet never creates shapes). */
        private void drawShapes(Canvas c) {
            List<Obj> cur = objects;
            if (cur == null || cur.isEmpty() || buffer == null) return;
            int bw = buffer.getWidth(), bh = buffer.getHeight();
            Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setStyle(Paint.Style.FILL);
            Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeJoin(Paint.Join.ROUND);
            st.setStrokeCap(Paint.Cap.ROUND);
            float s = camScale;
            for (Obj o : cur) {
                if (o == null || "arrow".equals(o.k)) continue;
                float x = o.x, y = o.y, w = o.w, h = o.h;
                int rev = o.rev;
                if (prevGeomActive && prevGeomId == o.id) { x = pgX; y = pgY; w = pgW; h = pgH; rev = pgRev; }
                else if (isMovingId(o.id)) { x += dragDx; y += dragDy; }
                float l = x * s + camX, t = y * s + camY, r = (x + w) * s + camX, b = (y + h) * s + camY;
                if (r < 0f || b < 0f || l > bw || t > bh) continue;
                st.setColor(o.color);
                st.setStrokeWidth(Math.max(1f, o.bw * s));
                float fa = Math.max(0f, Math.min(0.4f, o.f));
                if ("line".equals(o.k)) {
                    if (rev != 0) c.drawLine(r, t, l, b, st);
                    else c.drawLine(l, t, r, b, st);
                    continue;
                }
                if (fa > 0f) {
                    fill.setColor(hlTint(o.color, fa));
                    if ("ellipse".equals(o.k)) c.drawOval(l, t, r, b, fill);
                    else c.drawRect(l, t, r, b, fill);
                }
                if ("ellipse".equals(o.k)) c.drawOval(l, t, r, b, st);
                else c.drawRect(l, t, r, b, st);
            }
        }

        /** v14 §4.6: segment + filled arrowhead triangle at the (x2,y2) end. */
        private void drawArrows(Canvas c) {
            List<Obj> cur = objects;
            if (cur == null || cur.isEmpty()) return;
            Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeCap(Paint.Cap.ROUND);
            Paint hd = new Paint(Paint.ANTI_ALIAS_FLAG);
            hd.setStyle(Paint.Style.FILL);
            float s = camScale;
            for (Obj o : cur) {
                if (o == null || !"arrow".equals(o.k)) continue;
                float[] e = new float[4];
                arrowEndsOf(o, true, e);                            // v15 §4.4: move preview + attach resolved
                float sx1 = e[0] * s + camX, sy1 = e[1] * s + camY, sx2 = e[2] * s + camX, sy2 = e[3] * s + camY;
                arrowShape(c, sx1, sy1, sx2, sy2, o.color, o.bw, st, hd);
            }
        }

        /**
         * v14 §4.6 / v16: one arrow in screen coords - the segment plus the filled head at (sx2,sy2).
         * Shared by drawArrows() (model arrows) and the STRZALKA preview, so the preview can never
         * differ from the arrow the server will store.
         */
        private void arrowShape(Canvas c, float sx1, float sy1, float sx2, float sy2,
                                int color, float bwWorld, Paint st, Paint hd) {
            float s = camScale;
            st.setColor(color);
            st.setStrokeWidth(Math.max(0.6f, bwWorld * s));
            c.drawLine(sx1, sy1, sx2, sy2, st);
            float len = (float) Math.hypot(sx2 - sx1, sy2 - sy1);
            if (len < 1f) return;
            float hl = Math.min((10f + 2f * bwWorld) * s, 0.45f * len);
            float hh = Math.min((5f + bwWorld) * s, 0.45f * len);
            float ux = (sx2 - sx1) / len, uy = (sy2 - sy1) / len;
            float bx = sx2 - ux * hl, by = sy2 - uy * hl;
            Path tri = new Path();
            tri.moveTo(sx2, sy2);
            tri.lineTo(bx - uy * hh, by + ux * hh);
            tri.lineTo(bx + uy * hh, by - ux * hh);
            tri.close();
            hd.setColor(color);
            c.drawPath(tri, hd);
        }

        /** v14 §2.6: selection outline + handles (single selection) and the marquee, into the buffer. */
        private void drawSelection(Canvas c) {
            long[] cur = selSnapshot();
            boolean marquee = (sdMode == SD_MARQUEE);
            long snapId = pgSnapId;                                  // v15 §4.7: arrow-end snap indicator
            boolean snap = (snapId != 0L && sdMode == SD_HANDLE);
            boolean arrowDraft = arrowDrag;                          // v16: STRZALKA preview lives in this pass
            boolean shapeDraft = shapeDrag;                          // v16: RECT/OWAL/LINIA preview lives in this pass
            if (cur.length == 0 && !marquee && !snap && !arrowDraft && !shapeDraft) return;
            Paint op = new Paint(Paint.ANTI_ALIAS_FLAG);
            op.setStyle(Paint.Style.STROKE);
            op.setColor(SEL_COLOR);
            op.setStrokeWidth(1.5f);
            Paint hf = new Paint(Paint.ANTI_ALIAS_FLAG);
            hf.setStyle(Paint.Style.FILL);
            hf.setColor(Color.WHITE);
            Paint hs = new Paint(Paint.ANTI_ALIAS_FLAG);
            hs.setStyle(Paint.Style.STROKE);
            hs.setColor(SEL_COLOR);
            hs.setStrokeWidth(1.5f);
            float s = camScale;
            float[] hp = new float[8];
            float[] box = new float[4];
            for (long id : cur) {
                if (!bboxOf(id, true, box)) continue;
                float l = box[0] * s + camX - SEL_INFLATE_PX, t = box[1] * s + camY - SEL_INFLATE_PX;
                float r = box[2] * s + camX + SEL_INFLATE_PX, b = box[3] * s + camY + SEL_INFLATE_PX;
                c.drawRect(l, t, r, b, op);
                if (cur.length == 1) {
                    int hn = handlePoints(id, hp);
                    float half = SEL_HANDLE_PX * 0.5f;
                    for (int i = 0; i < hn; i++) {
                        float hx = hp[i * 2] * s + camX, hy = hp[i * 2 + 1] * s + camY;
                        c.drawRect(hx - half, hy - half, hx + half, hy + half, hf);
                        c.drawRect(hx - half, hy - half, hx + half, hy + half, hs);
                    }
                }
            }
            if (marquee) {
                float l = Math.min(sdDownSx, sdCurSx), t = Math.min(sdDownSy, sdCurSy);
                float r = Math.max(sdDownSx, sdCurSx), b = Math.max(sdDownSy, sdCurSy);
                c.drawRect(l, t, r, b, op);
            }
            if (snap) {
                // v15 §4.7: dashed outline around the note/shape the dragged arrow end will attach to
                // (a small marker at the snapped end when that bbox is too big to flash on e-ink)
                float[] sb = new float[4];
                if (snapIndicatorBox(sb)) {
                    float l = sb[0] * s + camX - 4f, t = sb[1] * s + camY - 4f;
                    float r = sb[2] * s + camX + 4f, b = sb[3] * s + camY + 4f;
                    Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
                    sp.setStyle(Paint.Style.STROKE);
                    sp.setColor(SEL_COLOR);
                    sp.setStrokeWidth(2f);
                    sp.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));
                    c.drawRect(l, t, r, b, sp);
                }
            }
            if (arrowDraft) drawArrowPreview(c);                     // v16: STRZALKA preview (line + head)
            if (shapeDraft) drawShapePreview(c);                     // v16: RECT/OWAL/LINIA preview
        }

        /** v16: STRZALKA preview - the very same arrow shape drawArrows() paints, at the pen colour. */
        private void drawArrowPreview(Canvas c) {
            float[] e = arrowPreviewEnds();                          // attach resolved, exactly like the commit
            float s = camScale;
            Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeCap(Paint.Cap.ROUND);
            Paint hd = new Paint(Paint.ANTI_ALIAS_FLAG);
            hd.setStyle(Paint.Style.FILL);
            float bwp = 3f / Math.max(0.01f, s);                     // same world width the POST sends
            arrowShape(c, e[0] * s + camX, e[1] * s + camY, e[2] * s + camX, e[3] * s + camY,
                    toolColor, bwp, st, hd);
        }

        /**
         * v16 §5: RECT / OWAL / LINIA preview - the same geometry drawShapes() paints for the stored
         * object (fill hlTint(c, 0.15) + border c, width 2 world units), in the current palette colour.
         * Rendered from the world anchor/current point, so it can never disagree with the POST on lift.
         */
        private void drawShapePreview(Canvas c) {
            if (!shapeDrag || c == null) return;
            float s = Math.max(0.01f, camScale);
            float l = Math.min(shX0, shX1) * s + camX, t = Math.min(shY0, shY1) * s + camY;
            float r = Math.max(shX0, shX1) * s + camX, b = Math.max(shY0, shY1) * s + camY;
            Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
            st.setStyle(Paint.Style.STROKE);
            st.setStrokeJoin(Paint.Join.ROUND);
            st.setStrokeCap(Paint.Cap.ROUND);
            st.setColor(toolColor);
            st.setStrokeWidth(Math.max(1f, SHAPE_BW * s));            // 2 world units, like drawShapes()
            if (shapeKind == SH_LINE) {
                c.drawLine(shX0 * s + camX, shY0 * s + camY, shX1 * s + camX, shY1 * s + camY, st);
                return;
            }
            Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(hlTint(toolColor, SHAPE_FILL));             // 15 % tint, opaque pre-blend
            if (shapeKind == SH_ELLIPSE) {
                c.drawOval(l, t, r, b, fill);
                c.drawOval(l, t, r, b, st);
            } else {
                c.drawRect(l, t, r, b, fill);
                c.drawRect(l, t, r, b, st);
            }
        }

        // =====================================================================================
        // v16: STRZALKA - draw an arrow from the tablet (pen down = tail, pen up = head)
        //      and GUM / COFNIJ helpers. Pen thread writes, draw pass reads.
        // =====================================================================================

        private volatile boolean arrowDrag = false;      // a STRZALKA gesture is in flight
        private float arX1, arY1, arX2, arY2;            // tail + head, world coords
        private long arA = 0L, arB = 0L;                 // snapped note/shape ids (0 = free end)
        private final Rect arrowPrevBox = new Rect();    // screen region painted by the last preview step
        private long arrowLastMs = 0L;
        private float arrowLastSx, arrowLastSy;

        /** v16: visible preview endpoints - the attach rules of arrowEnds(), so preview == committed arrow. */
        private float[] arrowPreviewEnds() {
            float[] bA = new float[4], bB = new float[4];
            boolean ha = arA != 0L && bboxOfAttachTarget(arA, false, bA);
            boolean hb = arB != 0L && bboxOfAttachTarget(arB, false, bB);
            return arrowEnds(arX1, arY1, arX2, arY2, ha ? bA : null, hb ? bB : null);
        }

        /** v16: world box around the preview segment + its head (for the regional repaint). */
        private float[] arrowPreviewBox() {
            float[] e = arrowPreviewEnds();
            float s = Math.max(0.01f, camScale);
            float bw = 3f / s;                           // preview line width in world units
            float pad = 12f + (10f + 2f * bw);           // head length (world) + safety margin
            float[] box = newBox();
            boxAdd(box, Math.min(e[0], e[2]) - pad, Math.min(e[1], e[3]) - pad,
                        Math.max(e[0], e[2]) + pad, Math.max(e[1], e[3]) + pad);
            return box;
        }

        /** v16: repaint the union of the previous and the current preview box (one GU per step). */
        private void repaintArrowPreview() {
            if (!arrowDrag || buffer == null) return;
            Rect now = worldToScreen(arrowPreviewBox(), 14f);
            Rect u = new Rect(now);
            if (!arrowPrevBox.isEmpty()) u.union(arrowPrevBox);
            arrowPrevBox.set(now);
            repaintRect(u);
        }

        /** v16: STRZALKA pen-down - the tail; snap it to a nearby note/shape bbox. */
        void arrowDown(float sx, float sy) {
            if (buffer == null) return;
            arX1 = wx(sx); arY1 = wy(sy);
            arX2 = arX1; arY2 = arY1;
            arA = snapTarget(arX1, arY1, 0L, null);
            arB = 0L;
            arrowDrag = true;
            arrowPrevBox.setEmpty();
            arrowLastMs = 0L;
            arrowLastSx = sx; arrowLastSy = sy;
            repaintArrowPreview();                       // first frame (tail only)
        }

        /** v16: STRZALKA pen-move - head follows the pen, preview repainted at DRAG_HZ. */
        void arrowMove(float sx, float sy, float pr) {
            if (!arrowDrag || buffer == null) return;
            arX2 = wx(sx); arY2 = wy(sy);
            arB = snapTarget(arX2, arY2, arA, null);     // never both ends on the same bbox (zero length)
            long now = System.currentTimeMillis();
            if (now - arrowLastMs < SEL_DRAG_MS) return;
            if (Math.hypot(sx - arrowLastSx, sy - arrowLastSy) < SEL_MIN_REPAINT_PX) return;
            arrowLastMs = now; arrowLastSx = sx; arrowLastSy = sy;
            repaintArrowPreview();
        }

        /** v16: STRZALKA pen-up - erase the preview, POST /api/obj {op:add,k:arrow}; the mirror draws it. */
        void arrowUp(float sx, float sy) {
            if (!arrowDrag) return;
            arX2 = wx(sx); arY2 = wy(sy);
            arB = snapTarget(arX2, arY2, arA, null);
            float[] e = arrowPreviewEnds();
            if (Math.hypot(e[2] - e[0], e[3] - e[1]) < SEL_ARROW_MIN) {
                arA = 0L; arB = 0L;                     // a snapped pair that collapsed: fall back to free ends
                e = arrowPreviewEnds();
            }
            boolean ok = Math.hypot(e[2] - e[0], e[3] - e[1]) >= SEL_ARROW_MIN;   // server MIN_SHAPE == 20
            Rect was = new Rect();
            if (!arrowPrevBox.isEmpty()) was.set(arrowPrevBox);
            Rect now = worldToScreen(arrowPreviewBox(), 14f);
            if (was.isEmpty()) was.set(now); else was.union(now);
            arrowDrag = false;                           // drawSelection stops painting the preview
            arrowPrevBox.setEmpty();
            if (!was.isEmpty()) repaintRect(was);        // erase the preview pixels
            if (!ok) { MainActivity.this.toolMsg = "STRZALKA ZA KROTKA"; return; }
            float s = Math.max(0.01f, camScale);
            float bw = Math.max(1f, Math.min(12f, 3f / s));       // viewer arrowWidthNow()
            String body = "{\"op\":\"add\",\"k\":\"arrow\",\"pg\":0,\"uid\":\"" + UID_TABLET + "\""
                    + ",\"cid\":\"ta" + System.currentTimeMillis() + "\""
                    + ",\"x1\":" + num1(r1(e[0])) + ",\"y1\":" + num1(r1(e[1]))
                    + ",\"x2\":" + num1(r1(e[2])) + ",\"y2\":" + num1(r1(e[3]))
                    + ",\"c\":\"" + hexOf(toolColor) + "\",\"w\":" + num1(bw)
                    + ",\"attach\":{\"a\":" + (arA == 0L ? "null" : String.valueOf(arA))
                    + ",\"b\":" + (arB == 0L ? "null" : String.valueOf(arB)) + "}}";
            Log.i(TAG, "ARROW_ADD_POST " + body);
            MainActivity.this.toolMsg = "STRZALKA " + r1(e[0]) + "," + r1(e[1]) + " -> " + r1(e[2]) + "," + r1(e[3]);
            MainActivity.this.postToolJson("/api/obj", body, "ObjArrow", "STRZALKA FAIL");
        }

        /** v16: two-finger pan/zoom takes over -> drop the STRZALKA preview in flight (nothing is posted).
         *  The camera repaint that follows (camDirty) wipes the preview pixels, as in cancelSelDrag(). */
        private void cancelArrowDrag() {
            if (!arrowDrag) return;
            arrowDrag = false;
            arrowPrevBox.setEmpty();
        }

        // =====================================================================================
        // v16 shapes (§5): RECT / OWAL / LINIA - one drag = one bbox, one POST /api/obj {op:add} on
        // lift. The model is never touched here: the preview is a draw-time overlay only and the
        // mirror draws the stored shape once the refetch lands (same contract as STRZALKA).
        // =====================================================================================

        private volatile boolean shapeDrag = false;      // a RECT/OWAL/LINIA gesture is in flight
        private int shapeKind = SH_NONE;                 // SH_RECT | SH_ELLIPSE | SH_LINE
        private float shX0, shY0, shX1, shY1;            // anchor + pen, world coords
        private final Rect shapePrevBox = new Rect();    // screen region painted by the last preview step
        private boolean shapePainted = false;            // at least one preview frame reached the buffer
        private long shapeLastMs = 0L;
        private float shapeLastSx, shapeLastSy;

        /** v16 §5: screen travel since the anchor (px) - the 12 screen px create threshold. */
        private float shapeTravelPx() {
            float s = Math.max(0.01f, camScale);
            return (float) Math.hypot((shX1 - shX0) * s, (shY1 - shY0) * s);
        }

        /** v16 §5: world box around the preview bbox (border + safety margin), for the regional repaint. */
        private float[] shapePreviewBox() {
            float pad = 12f + SHAPE_BW;                  // border/2 + hand margin, world units
            float[] box = newBox();
            boxAdd(box, Math.min(shX0, shX1) - pad, Math.min(shY0, shY1) - pad,
                        Math.max(shX0, shX1) + pad, Math.max(shY0, shY1) + pad);
            return box;
        }

        /** v16 §5: repaint the union of the previous and the current preview box (one GU per step). */
        private void repaintShapePreview() {
            if (!shapeDrag || buffer == null) return;
            Rect now = worldToScreen(shapePreviewBox(), 14f);
            Rect u = new Rect(now);
            if (!shapePrevBox.isEmpty()) u.union(shapePrevBox);
            shapePrevBox.set(now);
            shapePainted = true;
            repaintRect(u);
        }

        /** v16 §5: RECT/OWAL/LINIA pen-down - the anchor. kind = SH_RECT | SH_ELLIPSE | SH_LINE. */
        void shapeDown(int kind, float sx, float sy) {
            if (buffer == null) return;
            shapeKind = kind;
            shX0 = wx(sx); shY0 = wy(sy);
            shX1 = shX0; shY1 = shY0;
            shapeDrag = true;
            shapePainted = false;
            shapePrevBox.setEmpty();
            shapeLastMs = 0L;
            shapeLastSx = sx; shapeLastSy = sy;
            Log.i(TAG, "SHAPE_DOWN k=" + shapeModeName(kind) + " at=" + r1(shX0) + "," + r1(shY0));
        }

        /** v16 §5: pen-move - the preview follows the pen, repainted at DRAG_HZ once past 12 screen px. */
        void shapeMove(float sx, float sy, float pr) {
            if (!shapeDrag || buffer == null) return;
            shX1 = wx(sx); shY1 = wy(sy);
            if (shapeTravelPx() < SHAPE_MIN_DRAG_PX) return;          // a tap / wobble paints nothing
            long now = System.currentTimeMillis();
            if (now - shapeLastMs < SEL_DRAG_MS) return;              // §0.4 DRAG_HZ = 6 (160 ms)
            if (Math.hypot(sx - shapeLastSx, sy - shapeLastSy) < SEL_MIN_REPAINT_PX) return;
            shapeLastMs = now; shapeLastSx = sx; shapeLastSy = sy;
            repaintShapePreview();
        }

        /**
         * v16 §5: RECT/OWAL/LINIA pen-up - erase the preview, then ONE POST /api/obj {op:add}. A drag
         * shorter than 12 screen px and a shape under MIN_SHAPE (rect/ellipse: w or h < 20 world; line:
         * length < 20) are discarded, so the server never clamps a sliver or 400s a short line.
         */
        void shapeUp(float sx, float sy) {
            if (!shapeDrag) return;
            shX1 = wx(sx); shY1 = wy(sy);
            int kind = shapeKind;
            float travelPx = shapeTravelPx();
            boolean painted = shapePainted;
            Rect was = new Rect();
            if (!shapePrevBox.isEmpty()) was.set(shapePrevBox);
            shapeDrag = false;                            // drawSelection stops painting the preview
            shapePainted = false;
            shapeKind = SH_NONE;
            shapePrevBox.setEmpty();
            if (painted && !was.isEmpty()) repaintRect(was);          // erase the preview pixels
            if (kind == SH_NONE) return;
            if (travelPx < SHAPE_MIN_DRAG_PX) {                       // < 12 screen px: no request
                MainActivity.this.toolMsg = shapeModeName(kind) + " ZA MALY";
                return;
            }
            float x0 = Math.min(shX0, shX1), y0 = Math.min(shY0, shY1);
            float rw = r1(Math.abs(shX1 - shX0)), rh = r1(Math.abs(shY1 - shY0));
            if (rw > SHAPE_MAX_WORLD) rw = SHAPE_MAX_WORLD;          // §5.1: server clamps w,h to 20..4000
            if (rh > SHAPE_MAX_WORLD) rh = SHAPE_MAX_WORLD;
            int rev = 0;
            String k;
            if (kind == SH_LINE) {
                k = "line";
                rev = ((shX1 - shX0) * (shY1 - shY0) < 0f) ? 1 : 0;   // §5.1: rev from the drag direction
                if ((float) Math.hypot(rw, rh) < SHAPE_MIN_WORLD) {  // server: length < MIN_SHAPE -> 400
                    MainActivity.this.toolMsg = "LINIA ZA KROTKA";
                    return;
                }
            } else {
                k = (kind == SH_ELLIPSE) ? "ellipse" : "rect";
                if (rw < SHAPE_MIN_WORLD || rh < SHAPE_MIN_WORLD) {  // min side 20 world: discard
                    MainActivity.this.toolMsg = shapeModeName(kind) + " ZA MALY";
                    return;
                }
            }
            String body = "{\"op\":\"add\",\"k\":\"" + k + "\",\"pg\":0,\"uid\":\"" + UID_TABLET + "\""
                    + ",\"cid\":\"sh" + System.currentTimeMillis() + "\""
                    + ",\"x\":" + num1(r1(x0)) + ",\"y\":" + num1(r1(y0))
                    + ",\"w\":" + num1(rw) + ",\"h\":" + num1(rh)
                    + (kind == SH_LINE ? ",\"rev\":" + rev : "")
                    + ",\"c\":\"" + hexOf(toolColor) + "\""
                    + ",\"bw\":" + num1(SHAPE_BW) + ",\"f\":" + f2(SHAPE_FILL) + "}";
            Log.i(TAG, "SHAPE_ADD_POST " + body);
            MainActivity.this.toolMsg = shapeModeName(kind) + " " + r1(rw) + "x" + r1(rh);
            MainActivity.this.postToolJson("/api/obj", body, "ObjShape", "KSZTALT FAIL");
        }

        /** v16 §5: two-finger pan/zoom takes over -> drop the shape preview in flight (nothing is posted).
         *  The camera repaint that follows (camDirty) wipes the preview pixels, as in cancelArrowDrag(). */
        private void cancelShapeDrag() {
            if (!shapeDrag) return;
            shapeDrag = false;
            shapePainted = false;
            shapeKind = SH_NONE;
            shapePrevBox.setEmpty();
        }

        /** v16: GUM hit test in world coords: pick() first (notes/shapes/arrows/strokes), else the
         *  nearest stroke point within 12 screen px. Returns 0 when nothing is close enough. */
        long eraseHit(float sx, float sy) {
            float tol = 12f / Math.max(0.01f, camScale);
            float x = wx(sx), y = wy(sy);
            long hit = pick(x, y, tol);
            if (hit != 0L) return hit;
            return nearestStroke(x, y, tol);
        }

        /** v16: id of the stroke with a point within tol world units of (x,y); nearest wins, 0 = none. */
        private long nearestStroke(float x, float y, float tol) {
            long best = 0L;
            float bestD = tol;
            synchronized (strokes) {
                for (int i = strokes.size() - 1; i >= 0; i--) {
                    WStroke s = strokes.get(i);
                    if (s == null || s.id == 0) continue;
                    int n = s.pts.size();
                    for (int k = 0; k < n; k++) {
                        float[] p = s.pts.get(k);
                        float d = (float) Math.hypot(x - p[0], y - p[1]);
                        if (d <= bestD) { bestD = d; best = s.id; }
                    }
                }
            }
            return best;
        }

        /** v16: COFNIJ - drop one local stroke now; the render loop repaints when the pen is up. */
        void removeStrokeLocal(long id) {
            if (id == 0L) return;
            boolean changed = false;
            synchronized (strokes) {
                for (int i = strokes.size() - 1; i >= 0; i--) {
                    WStroke s = strokes.get(i);
                    if (s != null && s.id == id) { strokes.remove(i); changed = true; }
                }
            }
            synchronized (remote) { remote.remove(id); }
            if (changed) requestRepaintFull();
        }

        // ---------------- v14 pen gestures in SEL mode (§7.5, §7.6) - the pen thread only ----------------

        void selDown(float sx, float sy) {
            if (buffer == null) return;
            sdMode = SD_NONE;
            sdDownSx = sx; sdDownSy = sy;
            sdDownWx = wx(sx); sdDownWy = wy(sy);
            sdCurSx = sx; sdCurSy = sy;
            lastPrevSx = sx; lastPrevSy = sy;
            lastDragMs = 0L;
            lastPrevBox.setEmpty();
            prevGeomActive = false; prevGeomId = 0L; prevCommitted = false;
            pgSnapId = 0L; pgAttA = 0L; pgAttB = 0L;            // v15: no snap indicator / preview attach left over
            hitId = 0L;
            if (movePending) { movePending = false; moveIds = null; dragDx = 0f; dragDy = 0f; }
            long[] cur = selSnapshot();
            // 1. handle of the single current selection (§2.3.1)
            if (cur.length == 1) {
                int hi = handleAt(cur[0], sx, sy);
                if (hi >= 0) { beginHandleDrag(cur[0], hi); return; }
            }
            // 2. object under the pen
            float tol = SEL_TOL_PX / Math.max(0.01f, camScale);
            long hit = pick(sdDownWx, sdDownWy, tol);
            hitId = hit;
            if (hit != 0L) {
                if (!contains(cur, hit)) setSel(new long[]{hit});
                sdMode = SD_MOVE;
                moveIds = selSnapshot();
                dragDx = 0f; dragDy = 0f;
                return;
            }
            // 3. empty -> marquee (replaces the selection on pen up; a tap deselects all)
            sdMode = SD_MARQUEE;
        }

        void selMove(float sx, float sy, float pr) {
            if (buffer == null || sdMode == SD_NONE) return;
            sdCurSx = sx; sdCurSy = sy;
            long now = System.currentTimeMillis();
            boolean due = (now - lastDragMs >= SEL_DRAG_MS)
                    && Math.hypot(sx - lastPrevSx, sy - lastPrevSy) >= SEL_MIN_REPAINT_PX;
            if (sdMode == SD_MOVE) {
                if (Math.hypot(sx - sdDownSx, sy - sdDownSy) < SEL_TAP_PX) return;
                dragDx = wx(sx) - sdDownWx;
                dragDy = wy(sy) - sdDownWy;
                if (due) { lastDragMs = now; lastPrevSx = sx; lastPrevSy = sy; repaintMovePreview(); }
            } else if (sdMode == SD_MARQUEE) {
                if (due) { lastDragMs = now; lastPrevSx = sx; lastPrevSy = sy; repaintPreview(marqueeScreenRect()); }
            } else if (sdMode == SD_HANDLE) {
                if (Math.hypot(sx - sdDownSx, sy - sdDownSy) < SEL_TAP_PX) return;
                if (updateHandlePreview(sx, sy) && due) {
                    lastDragMs = now; lastPrevSx = sx; lastPrevSy = sy;
                    repaintHandlePreview();
                }
            }
        }

        void selUp(float sx, float sy) {
            if (buffer == null) { sdMode = SD_NONE; return; }
            sdCurSx = sx; sdCurSy = sy;
            int mode = sdMode;
            sdMode = SD_NONE;
            if (mode == SD_NONE) return;
            float travel = (float) Math.hypot(sx - sdDownSx, sy - sdDownSy);
            if (mode == SD_MARQUEE) {
                Rect mbox = marqueeScreenRect();
                if (!lastPrevBox.isEmpty()) mbox.union(lastPrevBox);
                lastPrevBox.setEmpty();
                if (travel < SEL_TAP_PX) {
                    if (selCount() > 0) setSel(new long[0]);       // tap on empty -> deselect all
                    repaintRect(mbox);
                    return;
                }
                float x1 = Math.min(sdDownWx, wx(sx)), y1 = Math.min(sdDownWy, wy(sy));
                float x2 = Math.max(sdDownWx, wx(sx)), y2 = Math.max(sdDownWy, wy(sy));
                setSel(marqueeSelect(x1, y1, x2, y2));
                repaintRect(mbox);                                 // erase the rubber band
                return;
            }
            if (mode == SD_MOVE) {
                long[] ids = (moveIds != null) ? moveIds : selSnapshot();
                if (travel < SEL_TAP_PX) {                         // a tap: collapse a multi-selection to the hit
                    boolean hadPrev = !lastPrevBox.isEmpty();
                    dragDx = 0f; dragDy = 0f; moveIds = null;
                    long[] cur = selSnapshot();
                    if (cur.length > 1 && hitId != 0L) setSel(new long[]{hitId});
                    if (hadPrev) repaintIdsUnionScreen(ids);
                    else lastPrevBox.setEmpty();
                    return;
                }
                float ddx = r1(dragDx), ddy = r1(dragDy);
                dragDx = ddx; dragDy = ddy;
                if (ids.length == 0 || (ddx == 0f && ddy == 0f)) {
                    clearMovePending();
                    repaintIdsUnionScreen(ids);
                    return;
                }
                movePending = true;                                // §7.6: keep the offset until the echo arrives
                moveCommitMs = System.currentTimeMillis();
                selMsg = "";
                repaintMovePreview();
                lastPrevBox.setEmpty();
                postMove(ids, ddx, ddy);                           // ONE request per drag
                return;
            }
            if (mode == SD_HANDLE) {
                if (!prevGeomActive || prevGeomId != hId) {
                    // nothing was previewed (tap on a handle): make sure no partial preview / snap
                    // indicator pixels are left behind, then drop the state
                    Rect had = new Rect(lastPrevBox);
                    lastPrevBox.setEmpty();
                    prevGeomActive = false; prevGeomId = 0L; hId = 0L; hIdx = -1; pgSnapId = 0L;
                    if (!had.isEmpty()) repaintRect(had);
                    return;
                }
                prevCommitted = true;                              // keep the preview until the mirror refreshes
                prevModelVer = modelVersion;
                prevCommitMs = System.currentTimeMillis();
                repaintHandlePreview();                            // final preview; sdMode is already NONE, so the
                                                                   // v15 snap indicator is erased here
                lastPrevBox.setEmpty();
                pgSnapId = 0L;                                     // indicator off; pgAtt* stay for the preview
                String body = handleSetBody();                     // built while hId/hKind/pgAtt* are still set
                hId = 0L; hIdx = -1;
                if (body != null) postJsonAsync("/api/obj", body, "ObjSet");
                return;
            }
        }

        /** §7.5: two-finger pan/zoom takes over -> drop the SEL gesture in flight (nothing is committed). */
        private void cancelSelDrag() {
            if (sdMode == SD_NONE) return;
            sdMode = SD_NONE;
            prevCommitted = false; prevGeomActive = false; prevGeomId = 0L;
            hId = 0L; hIdx = -1; pgSnapId = 0L;
            if (!movePending) { moveIds = null; dragDx = 0f; dragDy = 0f; }
            lastPrevBox.setEmpty();
        }

        /** §7.6: repaint union(last preview box, now) and remember now as the box on screen. */
        private void repaintPreview(Rect nowBox) {
            if (nowBox == null || nowBox.isEmpty()) return;
            Rect u = new Rect(nowBox);
            if (!lastPrevBox.isEmpty()) u.union(lastPrevBox);
            lastPrevBox.set(nowBox);
            repaintRect(u);
        }

        private void repaintMovePreview() {
            long[] ids = (moveIds != null) ? moveIds : selSnapshot();
            float[] box = newBox();
            float[] b = new float[4];
            boolean any = false;
            for (long id : ids) {
                if (bboxOf(id, true, b)) { boxAdd(box, b[0], b[1], b[2], b[3]); any = true; }
            }
            if (!any) return;
            repaintPreview(worldToScreen(box, 14f));
        }

        /** Repaint the union of the model bbox and the currently drawn (preview) bbox of ids. */
        private void repaintIdsUnionScreen(long[] ids) {
            Rect r = idsUnionScreenRect(ids);
            if (r != null && !r.isEmpty()) repaintRect(r);
        }

        /** v15: screen rect covering both the model and the preview bbox of ids; null when nothing is known. */
        private Rect idsUnionScreenRect(long[] ids) {
            float[] box = newBox();
            float[] b = new float[4];
            boolean any = false;
            for (long id : ids) {
                if (bboxOf(id, false, b)) { boxAdd(box, b[0], b[1], b[2], b[3]); any = true; }
                if (bboxOf(id, true, b)) { boxAdd(box, b[0], b[1], b[2], b[3]); any = true; }
            }
            if (!any) return null;
            Rect r = worldToScreen(box, 14f);
            if (!lastPrevBox.isEmpty()) { r.union(lastPrevBox); lastPrevBox.setEmpty(); }
            return r;
        }

        private void repaintHandlePreview() {
            float[] box = newBox();
            float[] b = new float[4];
            boolean any = false;
            if ("arrow".equals(hKind)) {
                // v15 §4.7: arrow bbox (model + preview, attach resolved) plus the snap target's bbox
                arrowRegion(box, hId, pgSnapId);
                any = !boxEmpty(box);
            } else {
                if (bboxOf(hId, false, b)) { boxAdd(box, b[0], b[1], b[2], b[3]); any = true; }
                if (bboxOf(hId, true, b)) { boxAdd(box, b[0], b[1], b[2], b[3]); any = true; }
            }
            if (!any) return;
            repaintPreview(worldToScreen(box, 14f));
        }

        /** v15 §4.7: world box = arrow bbox (model + preview) plus the snap indicator's box while active. */
        private void arrowRegion(float[] box, long arrowId, long snapId) {
            if (arrowId == 0L) return;
            float[] b = new float[4];
            if (bboxOf(arrowId, false, b)) boxAdd(box, b[0], b[1], b[2], b[3]);
            if (bboxOf(arrowId, true, b)) boxAdd(box, b[0], b[1], b[2], b[3]);
            if (snapId != 0L) {
                float[] sb = new float[4];
                if (snapIndicatorBox(sb)) boxAdd(box, sb[0] - 6f, sb[1] - 6f, sb[2] + 6f, sb[3] + 6f);
            }
        }

        /**
         * v15 §4.7: world box of the snap indicator = the snapped note/shape bbox (dashed outline), or a
         * small marker around the snapped end when that bbox would cover more than 20 % of the screen
         * (a 1200x2000 note would otherwise mean a near full-screen GU repaint every 160 ms, §7.6).
         * The draw pass and arrowRegion() both call this, so the painted pixels and the repainted region
         * can never disagree.
         */
        private boolean snapIndicatorBox(float[] out) {
            if (pgSnapId == 0L || buffer == null) return false;
            float[] sb = new float[4];
            if (!bboxOfAttachTarget(pgSnapId, true, sb)) return false;
            float s = Math.max(0.01f, camScale);
            long area = (long) Math.max(1f, (sb[2] - sb[0]) * s) * (long) Math.max(1f, (sb[3] - sb[1]) * s);
            long full = (long) buffer.getWidth() * (long) buffer.getHeight();
            if (area * 5L > full) {
                Obj o = findObj(hId);
                float[] e = new float[4];
                if (o != null) {
                    arrowEndsOf(o, true, e);
                    float ex = (hIdx == 0) ? e[0] : e[2], ey = (hIdx == 0) ? e[1] : e[3];
                    float r = 16f / s;                                     // 32 screen px marker
                    out[0] = ex - r; out[1] = ey - r; out[2] = ex + r; out[3] = ey + r;
                    return true;
                }
            }
            out[0] = sb[0]; out[1] = sb[1]; out[2] = sb[2]; out[3] = sb[3];
            return true;
        }

        private Rect marqueeScreenRect() {
            int l = (int) Math.floor(Math.min(sdDownSx, sdCurSx)) - 4;
            int t = (int) Math.floor(Math.min(sdDownSy, sdCurSy)) - 4;
            int r = (int) Math.ceil(Math.max(sdDownSx, sdCurSx)) + 4;
            int b = (int) Math.ceil(Math.max(sdDownSy, sdCurSy)) + 4;
            return new Rect(l, t, r, b);
        }

        /** §2.4 marquee: notes/shapes whose bbox intersects; arrows with an endpoint inside; strokes with a point inside. */
        private long[] marqueeSelect(float x1, float y1, float x2, float y2) {
            long[] out = new long[SEL_MAX];
            int n = 0;
            List<Obj> os = objects;
            if (os != null) for (Obj o : os) {
                if (n >= SEL_MAX) break;
                if (o == null) continue;
                if ("arrow".equals(o.k)) {
                    float[] e = new float[4];
                    arrowEndsOf(o, false, e);                  // v15: visible (attached) endpoints
                    if (inBox(e[0], e[1], x1, y1, x2, y2) || inBox(e[2], e[3], x1, y1, x2, y2)) out[n++] = o.id;
                } else if (boxHits(o.x, o.y, o.x + o.w, o.y + o.h, x1, y1, x2, y2)) out[n++] = o.id;
            }
            List<Note> ns = notes;
            if (ns != null) for (Note o : ns) {
                if (n >= SEL_MAX) break;
                if (o == null) continue;
                if (boxHits(o.x, o.y, o.x + o.w, o.y + o.h, x1, y1, x2, y2)) out[n++] = o.id;
            }
            synchronized (strokes) {
                for (int i = strokes.size() - 1; i >= 0 && n < SEL_MAX; i--) {
                    WStroke s = strokes.get(i);
                    if (s == null || s.id == 0) continue;
                    int m = s.pts.size();
                    for (int k = 0; k < m; k++) {
                        float[] p = s.pts.get(k);
                        if (inBox(p[0], p[1], x1, y1, x2, y2)) { out[n++] = s.id; break; }
                    }
                }
            }
            long[] res = new long[n];
            System.arraycopy(out, 0, res, 0, n);
            return res;
        }

        private static boolean inBox(float x, float y, float x1, float y1, float x2, float y2) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2;
        }

        private static boolean boxHits(float l, float t, float r, float b, float x1, float y1, float x2, float y2) {
            return r >= x1 && l <= x2 && b >= y1 && t <= y2;
        }

        // ---------------- v14 handles: record + resize preview ----------------

        private void beginHandleDrag(long id, int idx) {
            hId = id; hIdx = idx; hKind = ""; hRev = 0;
            hX = hY = hW = hH = 0f; hX1 = hY1 = hX2 = hY2 = 0f;
            List<Note> ns = notes;
            if (ns != null) for (Note n : ns) {
                if (n != null && n.id == id) { hKind = "note"; hX = n.x; hY = n.y; hW = n.w; hH = n.h; break; }
            }
            if (hKind.length() == 0) {
                List<Obj> os = objects;
                if (os != null) for (Obj o : os) {
                    if (o == null || o.id != id) continue;
                    hKind = (o.k == null) ? "rect" : o.k;
                    hRev = o.rev;
                    if ("arrow".equals(hKind)) { hX1 = o.x1; hY1 = o.y1; hX2 = o.x2; hY2 = o.y2; }
                    else if ("line".equals(hKind)) {
                        hX = o.x; hY = o.y; hW = o.w; hH = o.h;
                        if (o.rev != 0) { hX1 = o.x + o.w; hY1 = o.y; hX2 = o.x; hY2 = o.y + o.h; }
                        else { hX1 = o.x; hY1 = o.y; hX2 = o.x + o.w; hY2 = o.y + o.h; }
                    } else { hX = o.x; hY = o.y; hW = o.w; hH = o.h; }
                    break;
                }
            }
            if (hKind.length() == 0) { hId = 0L; hIdx = -1; return; }
            sdMode = SD_HANDLE;
        }

        private boolean updateHandlePreview(float sx, float sy) {
            if (hId == 0L) return false;
            float ddx = wx(sx) - sdDownWx, ddy = wy(sy) - sdDownWy;
            if ("note".equals(hKind)) return previewRectHandle(ddx, ddy, 80f, 40f, 1200f, 2000f);
            if ("rect".equals(hKind) || "ellipse".equals(hKind)) return previewRectHandle(ddx, ddy, 20f, 20f, 4000f, 4000f);
            if ("line".equals(hKind)) return previewLineHandle(ddx, ddy);
            if ("arrow".equals(hKind)) return previewArrowHandle(ddx, ddy);
            return false;
        }

        /** Corner drag: the opposite corner is the anchor (§3.3); min/max follow the note and shape clamps. */
        private boolean previewRectHandle(float ddx, float ddy, float minW, float minH, float maxW, float maxH) {
            if (hIdx < 0 || hIdx > 3) return false;
            float l = hX, t = hY, r = hX + hW, b = hY + hH;
            boolean left = (hIdx == 0 || hIdx == 3), top = (hIdx == 0 || hIdx == 1);
            if (left) l += ddx; else r += ddx;
            if (top) t += ddy; else b += ddy;
            if (r - l < minW) { if (left) l = r - minW; else r = l + minW; }
            if (b - t < minH) { if (top) t = b - minH; else b = t + minH; }
            if (r - l > maxW) { if (left) l = r - maxW; else r = l + maxW; }
            if (b - t > maxH) { if (top) t = b - maxH; else b = t + maxH; }
            pgX = r1(l); pgY = r1(t); pgW = r1(r - l); pgH = r1(b - t);
            prevGeomActive = true; prevGeomId = hId;
            return true;
        }

        /** Line endpoint drag: normalised bbox + rev from the drag direction (§1.2, §5.1). */
        private boolean previewLineHandle(float ddx, float ddy) {
            float p1x = hX1, p1y = hY1, p2x = hX2, p2y = hY2;
            if (hIdx == 0) { p1x += ddx; p1y += ddy; } else { p2x += ddx; p2y += ddy; }
            pgX = r1(Math.min(p1x, p2x)); pgY = r1(Math.min(p1y, p2y));
            pgW = r1(Math.abs(p2x - p1x)); pgH = r1(Math.abs(p2y - p1y));
            pgRev = ((p2x - p1x) * (p2y - p1y) < 0f) ? 1 : 0;
            prevGeomActive = true; prevGeomId = hId;
            return true;
        }

        /**
         * v15 §4.7: arrow endpoint drag with SNAP. The dragged end follows the pen; when it comes within
         * SNAP (§0.4) of a note/shape bbox that end snaps to the bbox edge (arrowEnds, §4.4) and pgSnapId
         * records the target for the snap indicator. Outside SNAP the end is free (attach null on commit).
         * The other end keeps its attach; the length is kept >= MIN_SHAPE so the server cannot 400 (§8.5).
         * The wire is untouched: handleSetBody() posts ONE obj set on lift.
         */
        private boolean previewArrowHandle(float ddx, float ddy) {
            Obj o = findObj(hId);
            if (o == null) return false;
            boolean dragA = (hIdx == 0);
            float ox = dragA ? hX2 : hX1, oy = dragA ? hY2 : hY1;        // the end that stays put
            float nx = (dragA ? hX1 : hX2) + ddx, ny = (dragA ? hY1 : hY2) + ddy;
            long otherAtt = dragA ? o.attachB : o.attachA;
            float[] bOther = new float[4];
            boolean hasOther = otherAtt != 0L && bboxOfAttachTarget(otherAtt, true, bOther);
            float[] sb = new float[4];
            long snap = snapTarget(nx, ny, otherAtt, sb);                // nearest bbox within SNAP of the end
            float[] e = new float[4];
            if (snap != 0L) {
                previewEnds(dragA, nx, ny, ox, oy, sb, hasOther ? bOther : null, e);
                if ((float) Math.hypot(e[2] - e[0], e[3] - e[1]) < SEL_ARROW_MIN) snap = 0L;   // would 400
            }
            if (snap == 0L) {
                float ddx2 = nx - ox, ddy2 = ny - oy;
                float len = (float) Math.hypot(ddx2, ddy2);
                if (len < SEL_ARROW_MIN) {                               // clamp: arrow length >= MIN_SHAPE
                    float ux, uy;
                    if (len > 1e-3f) { ux = ddx2 / len; uy = ddy2 / len; }
                    else {
                        ux = dragA ? (hX1 - hX2) : (hX2 - hX1);
                        uy = dragA ? (hY1 - hY2) : (hY2 - hY1);
                        float bl = (float) Math.hypot(ux, uy);
                        if (bl > 1e-3f) { ux /= bl; uy /= bl; } else { ux = 1f; uy = 0f; }
                    }
                    nx = ox + ux * SEL_ARROW_MIN;
                    ny = oy + uy * SEL_ARROW_MIN;
                }
            }
            if (snap != pgSnapId) Log.i(TAG, "ARROW_SNAP id=" + snap + " end=" + (dragA ? "a" : "b"));
            pgX1 = r1(dragA ? nx : ox); pgY1 = r1(dragA ? ny : oy);
            pgX2 = r1(dragA ? ox : nx); pgY2 = r1(dragA ? oy : ny);
            pgAttA = dragA ? snap : o.attachA;
            pgAttB = dragA ? o.attachB : snap;
            pgSnapId = snap;
            prevGeomActive = true; prevGeomId = hId;
            return true;
        }

        /** v15: preview endpoints for the length check - the same pure function the draw pass runs. */
        private static void previewEnds(boolean dragA, float nx, float ny, float ox, float oy,
                                        float[] bSnap, float[] bOther, float[] out) {
            float[] r = dragA ? arrowEnds(nx, ny, ox, oy, bSnap, bOther)
                              : arrowEnds(ox, oy, nx, ny, bOther, bSnap);
            out[0] = r[0]; out[1] = r[1]; out[2] = r[2]; out[3] = r[3];
        }

        // ---------------- v14 loopback POSTs (never on the render/pen thread) ----------------

        /** §7.6: one POST /api/obj {op:move} per drag; the echo (objMoved) applies the move. */
        private void postMove(long[] ids, final float ddx, final float ddy) {
            StringBuilder b = new StringBuilder("{\"op\":\"move\",\"uid\":\"" + UID_TABLET + "\",\"ids\":[");
            int cnt = Math.min(ids.length, 200);
            for (int i = 0; i < cnt; i++) { if (i > 0) b.append(','); b.append(ids[i]); }
            b.append("],\"dx\":").append(num1(ddx)).append(",\"dy\":").append(num1(ddy)).append("}");
            final String body = b.toString();
            Log.i(TAG, "OBJ_MOVE_POST " + body);
            Thread t = new Thread(() -> {
                String resp = postJson("/api/obj", body);
                if (resp == null || resp.indexOf("\"ok\":true") < 0) { moveFailFlag = true; return; }
                int np = resp.indexOf("\"n\":");
                if (np >= 0) {
                    float nv = numAt(resp, np + 4);
                    if (nv == 0f) moveCancelFlag = true;           // nothing moved -> no frame will come
                }
            }, "ObjMove");
            t.setDaemon(true);
            t.start();
        }

        private void postJsonAsync(final String path, final String body, final String name) {
            Log.i(TAG, "OBJ_POST " + path + " " + body);
            Thread t = new Thread(() -> {
                String resp = postJson(path, body);
                Log.i(TAG, "OBJ_POST_DONE " + path + " resp=" + resp);
                if (resp == null) { selMsg = "RESIZE FAIL"; return; }
                if (resp.indexOf("\"ok\":true") >= 0) requestObjectsRefresh();   // mirror exact even if the sink event was throttled
            }, name);
            t.setDaemon(true);
            t.start();
        }

        /** POSTs a JSON body to the loopback board server; returns the response text or null on failure. */
        String postJson(String path, String body) {
            int port = boardPort;
            if (port <= 0) return null;
            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2000);
                conn.setUseCaches(false);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] out = body.getBytes("UTF-8");
                conn.setFixedLengthStreamingMode(out.length);
                java.io.OutputStream os = conn.getOutputStream();
                os.write(out);
                os.flush();
                os.close();
                int code = conn.getResponseCode();
                in = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
                String resp = "";
                if (in != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    resp = bos.toString("UTF-8");
                }
                if (code != 200) { Log.w(TAG, "OBJ_POST_HTTP " + path + " " + code + " " + resp); return null; }
                return resp;
            } catch (Throwable t) {
                Log.w(TAG, "OBJ_POST_FAIL " + path + " " + t);
                return null;
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignore) {}
                if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
            }
        }

        /** §3.3: full geometry for a committed handle drag (note/rect/ellipse/line = x,y,w,h[,rev]; arrow = x1..y2). */
        private String handleSetBody() {
            if (hKind.length() == 0 || hId == 0L) return null;
            StringBuilder b = new StringBuilder("{\"op\":\"set\",\"uid\":\"" + UID_TABLET + "\",\"id\":").append(hId);
            if ("arrow".equals(hKind)) {
                Obj o = findObj(hId);
                // v15 §4.7: the dragged end carries the snap decision (pgAttA/pgAttB, 0 = detached); the
                // other end keeps its attach. ONE obj set with endpoints + attach; the server re-snaps
                // attached ends and broadcasts the full obj set frame.
                b.append(",\"x1\":").append(num1(pgX1)).append(",\"y1\":").append(num1(pgY1))
                 .append(",\"x2\":").append(num1(pgX2)).append(",\"y2\":").append(num1(pgY2))
                 .append(",\"attach\":{\"a\":").append(pgAttA == 0L ? "null" : String.valueOf(pgAttA))
                 .append(",\"b\":").append(pgAttB == 0L ? "null" : String.valueOf(pgAttB)).append("}");
                if (o != null) b.append(",\"c\":\"").append(hexOf(o.color)).append("\",\"w\":").append(num1(o.bw));
            } else {
                b.append(",\"x\":").append(num1(pgX)).append(",\"y\":").append(num1(pgY))
                 .append(",\"w\":").append(num1(pgW)).append(",\"h\":").append(num1(pgH));
                if ("line".equals(hKind)) b.append(",\"rev\":").append(pgRev);
                Obj o = findObj(hId);
                if (o != null) {
                    // A's wire format (design §8.1 resolved): bbox width is "w", shape border width is "bw"
                    b.append(",\"c\":\"").append(hexOf(o.color)).append("\",\"bw\":").append(num1(o.bw));
                    if (!"line".equals(hKind)) b.append(",\"f\":").append(num1(o.f));
                }
            }
            b.append("}");
            return b.toString();
        }

        // ---------------- v14 applying a remote move (§3.2, §7.7) ----------------

        private void clearMovePending() {
            movePending = false;
            moveIds = null;
            dragDx = 0f; dragDy = 0f;
        }

        /** §7.6: POST failed / echo never came -> drop the preview offset, repaint the union. */
        private void selMoveEnded(boolean silent) {
            long[] ids = moveIds;
            float odx = dragDx, ody = dragDy;
            float[] box = newBox();
            float[] b = new float[4];
            if (ids != null) for (long id : ids) if (bboxOf(id, false, b)) boxAdd(box, b[0], b[1], b[2], b[3]);
            if (!silent) selMsg = "MOVE FAIL";
            clearMovePending();
            if (boxEmpty(box) && lastPrevBox.isEmpty()) return;
            if (!boxEmpty(box)) boxAdd(box, box[0] + odx, box[1] + ody, box[2] + odx, box[3] + ody);
            Rect r = boxEmpty(box) ? new Rect() : worldToScreen(box, 14f);
            if (!lastPrevBox.isEmpty()) { r.union(lastPrevBox); lastPrevBox.setEmpty(); }
            if (!r.isEmpty()) repaintRect(r);
        }

        /** §4.4 (e): after any geometry change, attached arrows are recomputed against the new bboxes. */
        private boolean recomputeAttachedArrows() {
            List<Obj> os = objects;
            if (os == null || os.isEmpty()) return false;
            List<Obj> out = null;
            for (int i = 0; i < os.size(); i++) {
                Obj o = os.get(i);
                if (o == null || !"arrow".equals(o.k) || (o.attachA == 0L && o.attachB == 0L)) continue;
                float[] bA = new float[4], bB = new float[4];
                // v15: model truth (preview=false). This runs right after a wire move was written into the
                // mirror, so the preview offsets (dragDx/dragDy, pg*) must NOT take part - v14 applied our
                // own committed move a second time here and left the arrow offset until the next refetch.
                boolean ha = o.attachA != 0L && bboxOfAttachTarget(o.attachA, false, bA);
                boolean hb = o.attachB != 0L && bboxOfAttachTarget(o.attachB, false, bB);
                float[] e = arrowEnds(o.x1, o.y1, o.x2, o.y2, ha ? bA : null, hb ? bB : null);
                float ex1 = r1(e[0]), ey1 = r1(e[1]), ex2 = r1(e[2]), ey2 = r1(e[3]);   // r1: same as the server
                if (Math.abs(ex1 - o.x1) < 0.05f && Math.abs(ey1 - o.y1) < 0.05f
                        && Math.abs(ex2 - o.x2) < 0.05f && Math.abs(ey2 - o.y2) < 0.05f) continue;
                if (out == null) out = new ArrayList<>(os);
                Obj c = copyObj(o);
                c.x1 = ex1; c.y1 = ey1; c.x2 = ex2; c.y2 = ey2;
                out.set(i, c);
            }
            if (out == null) return false;
            objects = out;
            return true;
        }

        private static void addAttachedArrowBox(float[] region, List<Obj> os) {
            if (os == null) return;
            for (Obj o : os) {
                if (o == null || !"arrow".equals(o.k) || (o.attachA == 0L && o.attachB == 0L)) continue;
                boxAdd(region, Math.min(o.x1, o.x2), Math.min(o.y1, o.y2), Math.max(o.x1, o.x2), Math.max(o.y1, o.y2));
            }
        }

        /**
         * §7.7: WebSink.objMoved -> RC_OBJ_MOVE -> here (render loop). Applies the frame exactly once
         * (seq keyed vs objsSeq), shifts the local copies of the ids it holds, recomputes attached
         * arrows, and repaints the union of the affected bboxes (before and after).
         */
        private void applyObjMove(long fseq, long[] ids, float dx, float dy) {
            long[] idl = (ids == null) ? new long[0] : ids;
            boolean mine = movePending && sharesAny(moveIds, idl);
            if (fseq > 0L && fseq <= objsSeq) {                     // already in a refetched snapshot
                if (mine) selMoveEnded(true);                       // drop the preview + erase any double-drawn box
                Log.i(TAG, "OBJ_MOVE dup seq=" + fseq);
                return;
            }
            java.util.HashSet<Long> kill = new java.util.HashSet<>();
            for (long v : idl) kill.add(v);
            float[] region = newBox();
            float[] b = new float[4];
            for (long id : idl) if (bboxOf(id, false, b)) boxAdd(region, b[0], b[1], b[2], b[3]);
            addAttachedArrowBox(region, objects);
            // notes
            boolean nch = false;
            List<Note> ns = notes;
            if (ns != null && !ns.isEmpty() && !kill.isEmpty()) {
                List<Note> out = new ArrayList<>(ns.size());
                for (Note n : ns) {
                    if (n != null && kill.contains(n.id)) {
                        Note c = new Note();
                        c.id = n.id; c.x = n.x + dx; c.y = n.y + dy; c.w = n.w; c.h = n.h; c.color = n.color; c.text = n.text;
                        out.add(c); nch = true;
                    } else out.add(n);
                }
                if (nch) notes = out;
            }
            // shapes + arrows
            boolean och = false;
            List<Obj> os = objects;
            if (os != null && !os.isEmpty() && !kill.isEmpty()) {
                List<Obj> out = new ArrayList<>(os.size());
                for (Obj o : os) {
                    if (o != null && kill.contains(o.id)) {
                        Obj c = copyObj(o);
                        if ("arrow".equals(c.k)) { c.x1 += dx; c.y1 += dy; c.x2 += dx; c.y2 += dy; }
                        else { c.x += dx; c.y += dy; }
                        out.add(c); och = true;
                    } else out.add(o);
                }
                if (och) objects = out;
            }
            // strokes
            boolean sch = false;
            if (!kill.isEmpty()) {
                synchronized (strokes) {
                    for (WStroke s : strokes) {
                        if (s == null || s.id == 0 || !kill.contains(s.id)) continue;
                        int m = s.pts.size();
                        for (int i = 0; i < m; i++) {
                            float[] p = s.pts.get(i);
                            p[0] += dx; p[1] += dy;
                        }
                        sch = true;
                    }
                }
            }
            // v15 §3.2 / §4.4(f): the arrow fix-up rides in the same frame as "upd". WebSink.objMoved carries
            // (seq, ids, dx, dy) only (design §8.4 - no upd list reaches the tablet), so the server's upd
            // entries cannot be written verbatim here; recomputeAttachedArrows() runs the same pure function
            // (arrowEnds, r1-rounded) against the already-shifted bboxes, so the local result equals upd,
            // and the objectsChanged() refetch that follows every obj move overwrites the mirror with the
            // stored values anyway. Our own preview offset is dropped FIRST: with it still active the
            // recompute would add dragDx/dragDy a second time (v14 bug - arrow left shifted by 2x the move).
            if (mine) clearMovePending();
            if (recomputeAttachedArrows()) och = true;
            for (long id : idl) if (bboxOf(id, false, b)) boxAdd(region, b[0], b[1], b[2], b[3]);
            addAttachedArrowBox(region, objects);
            if (fseq > 0L && fseq > objsSeq) objsSeq = fseq;
            if (nch || och || sch) modelVersion++;
            Log.i(TAG, "OBJ_MOVE ids=" + idl.length + " dx=" + dx + " dy=" + dy
                    + " seq=" + fseq + " strokes=" + sch + " notes=" + nch + " objs=" + och);
            if (!boxEmpty(region)) repaintRegionOrWorldBox(region);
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
            if (active) { end(lastX, lastY); if (board != null) board.strokeEnd(); pushUndo(curStrokeId); curStrokeId = 0L; }   // domknij kreske w toku
            cancelSelDrag();                                                          // v14: drop a SEL gesture in flight
            cancelArrowDrag();                                                        // v16: drop a STRZALKA preview in flight
            cancelShapeDrag();                                                        // v16: drop a RECT/OWAL/LINIA preview in flight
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
            camDirty = true;                         // v15-fix: the render loop repaints (UI thread stays free)
            if (now - lastCamMs >= 120) {            // e-ink: ~8 Hz in-gesture updates
                lastCamMs = now;
                notifyView();
            }
        }

        private void endGesture() {
            gesturing = false;
            gestureActive = false;
            camDirty = true;
            notifyView();
            try {                                    // #v15-fix: remember the camera across app restarts
                getContext().getSharedPreferences("cam", Context.MODE_PRIVATE).edit()
                        .putFloat("x", camX).putFloat("y", camY).putFloat("s", camScale).apply();
            } catch (Throwable t) { Log.w(TAG, "CAMSAVE fail " + t); }
            Log.i(TAG, "GESTURE end cam=" + camX + "," + camY + " s=" + camScale);
        }

        /** #v15-fix: set by the gesture handlers; the InkRender loop does repaintWorld()+pushDirty(). */
        private volatile boolean camDirty = false;

        /** #v15-fix: pull the persisted strokes from our own server and merge them into the buffer. */
        void loadInkFromServer() {
            final int port = boardPort;
            if (port <= 0) return;
            new Thread(() -> {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                            new java.net.URL("http://127.0.0.1:" + port + "/api/strokes").openConnection();
                    c.setConnectTimeout(2000); c.setReadTimeout(3000); c.setUseCaches(false);
                    java.io.InputStream in = c.getInputStream();
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192]; int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    in.close(); c.disconnect();
                    org.json.JSONArray arr = new org.json.JSONObject(bos.toString("UTF-8")).optJSONArray("strokes");
                    if (arr == null) return;
                    int added = 0;
                    synchronized (strokes) {
                        for (int i = 0; i < arr.length(); i++) {
                            org.json.JSONObject o = arr.getJSONObject(i);
                            long id = o.optLong("id", 0);
                            boolean dup = false;
                            for (WStroke x : strokes) if (x.id == id) { dup = true; break; }
                            if (dup) continue;
                            WStroke s = new WStroke();
                            s.id = id;
                            s.w = (float) o.optDouble("w", 3.0);
                            try { s.color = Color.parseColor(o.optString("c", "#000000")); } catch (Throwable ignore) {}
                            s.alpha = (float) o.optDouble("a", 1.0);
                            s.hl = o.optInt("hl", 0) == 1;
                            org.json.JSONArray p = o.optJSONArray("pts");
                            if (p != null) for (int k = 0; k + 1 < p.length(); k += 2) {
                                s.pts.add(new float[]{(float) p.getDouble(k), (float) p.getDouble(k + 1)});
                            }
                            if (s.pts.isEmpty()) continue;
                            strokes.add(s);
                            added++;
                        }
                    }
                    Log.i(TAG, "LOAD_INK added=" + added + " total=" + strokes.size());
                    if (added > 0) {
                        ui.post(() -> { repaintWorld(); pushDirty(); });
                    }
                } catch (Throwable t) { Log.w(TAG, "LOAD_INK fail " + t); }
            }, "InkLoad").start();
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
            // v14 §7.7: also drop notes/objects ids from the mirror (cheap); objectsChanged() makes it exact
            List<Note> ns = notes;
            if (ns != null && !ns.isEmpty()) {
                boolean nc = false;
                List<Note> out = new ArrayList<>(ns.size());
                for (Note n : ns) { if (n != null && kill.contains(n.id)) nc = true; else out.add(n); }
                if (nc) { notes = out; changed = true; }
            }
            List<Obj> os = objects;
            if (os != null && !os.isEmpty()) {
                boolean oc = false;
                List<Obj> out = new ArrayList<>(os.size());
                for (Obj o : os) { if (o != null && kill.contains(o.id)) oc = true; else out.add(o); }
                if (oc) { objects = out; changed = true; }
            }
            dropSel(kill);
            if (changed) { repaintWorld(); pushDirty(); }
        }

        /** v14: a deleted id can no longer stay selected. */
        private void dropSel(java.util.HashSet<Long> kill) {
            long[] cur = selSnapshot();
            if (cur.length == 0) return;
            long[] out = new long[cur.length];
            int n = 0;
            for (long v : cur) if (!kill.contains(v)) out[n++] = v;
            if (n == cur.length) return;
            long[] trim = new long[n];
            System.arraycopy(out, 0, trim, 0, n);
            synchronized (selLock) { sel = trim; }
            updateSelHud();
        }

        void remoteClear() {
            synchronized (strokes) { strokes.clear(); }
            synchronized (remote) { remote.clear(); }
            MainActivity.this.clearUndo();               // v16: an external clear empties the COFNIJ stack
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

        /** Test hook: synthetic two-finger pan (used by `--ez pantest true`). */
        void syntheticPan() {
            final Handler h = new Handler(Looper.getMainLooper());
            final long t0 = SystemClock.uptimeMillis();
            final float x0 = 700, x1 = 1000, y = 1500;
            final MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[2];
            for (int i = 0; i < 2; i++) { pp[i] = new MotionEvent.PointerProperties(); pp[i].id = i; pp[i].toolType = MotionEvent.TOOL_TYPE_FINGER; }
            final MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[2];
            for (int i = 0; i < 2; i++) { pc[i] = new MotionEvent.PointerCoords(); pc[i].pressure = 1f; pc[i].size = 1f; }
            pc[0].x = x0; pc[0].y = y; pc[1].x = x1; pc[1].y = y;
            MotionEvent d0 = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 1, new MotionEvent.PointerProperties[]{pp[0]}, new MotionEvent.PointerCoords[]{pc[0]}, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
            onTouchEvent(d0); d0.recycle();
            MotionEvent p1 = MotionEvent.obtain(t0, t0 + 10, MotionEvent.ACTION_POINTER_DOWN | (1 << 8), 2, pp, pc, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
            onTouchEvent(p1); p1.recycle();
            Log.i(TAG, "PANTEST start cam=" + camX + "," + camY + " s=" + camScale);
            for (int i = 1; i <= 12; i++) {
                final int step = i;
                h.postDelayed(() -> {
                    pc[0].x = x0 - step * 20; pc[1].x = x1 - step * 20;
                    MotionEvent mv = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 2, pp, pc, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
                    onTouchEvent(mv); mv.recycle();
                }, i * 60L);
            }
            h.postDelayed(() -> {
                MotionEvent pu = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_UP | (1 << 8), 2, pp, pc, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
                onTouchEvent(pu); pu.recycle();
                MotionEvent up = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, new MotionEvent.PointerProperties[]{pp[0]}, new MotionEvent.PointerCoords[]{pc[0]}, 0, 0, 1f, 1f, 0, 0, 0x1002, 0);
                onTouchEvent(up); up.recycle();
                Log.i(TAG, "PANTEST done cam=" + camX + "," + camY + " s=" + camScale);
            }, 800);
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
