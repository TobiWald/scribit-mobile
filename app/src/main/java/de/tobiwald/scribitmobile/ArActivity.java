package de.tobiwald.scribitmobile;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.res.ColorStateList;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.google.ar.core.Anchor;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.DepthPoint;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Plane;
import com.google.ar.core.Point;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.Trackable;
import com.google.ar.core.TrackingFailureReason;
import com.google.ar.core.TrackingState;
import com.google.ar.core.exceptions.UnavailableException;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Locale;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.opengles.GL10;

/**
 * Live-AR: Aufhängepunkte an der echten Wand setzen, Motiv in Originalgröße an der Wand sehen,
 * verschieben, skalieren und den Zeichenablauf abspielen.
 *
 * Wandkoordinaten wie in kinematics.js: Millimeter, Ursprung linker Haken, x nach rechts, y nach unten.
 */
public class ArActivity extends Activity implements GLSurfaceView.Renderer {
    private static final String TAG = "ScribitAR";
    private static final int REQ_CAMERA = 21;
    public static final String EXTRA_RESULT = "result";
    /** Daten aus der Web-App; für einen Intent zu groß. */
    static volatile String payload;

    private static final int LEFT = 0, RIGHT = 1, CONFIRM = 2, ROBOT = 3, VIEW = 4;
    private static final int ACCENT = 0xFFFF5B2E, INK = 0xFFEEF2F6, MUTED = 0xFF9AA5B1;

    private GLSurfaceView gl;
    private Session session;
    private boolean installRequested, sessionRunning, asked;
    private String fatal;

    // ---- Daten aus der App ----
    private float[] tl;               // je Schritt x, y, Zeit(s), Durchgang (oder -1 = Leerfahrt)
    private int steps;
    private int[] passColor;
    private float total;
    private double anchorMm = 2250, gondola = 105;
    private double cx, cy, width, rotation;     // aktuelle Platzierung
    private double cx0, cy0, width0, rotation0; // Platzierung, für die die Linien gerechnet sind
    private double aspect = 1;                  // Höhe / Breite
    private double startX, startY;
    private float penWidth = 1.5f;
    private double side = 150, top = 200, bottom = 1800;
    private boolean hasDesign;
    private boolean adopted, robotSet;

    // ---- Zustand ----
    private volatile int state = LEFT;
    private final float[] ret = new float[3];
    private boolean retValid;
    private float[] wallNormal;          // aus dem ersten Haken, falls bekannt
    private boolean normalFromPlane, retPlane;
    private final float[] retNormal = new float[3];
    private boolean retHasNormal;
    private Anchor aLeft, aRight;
    private volatile double measuredMm;
    /** Nur für den Emulator-Test: feste Wand statt Tracking (Datei „ar-demo“ im App-Ordner). */
    private boolean demo;
    private double robotMeasX, robotMeasY;
    private final Object lock = new Object();
    private final float[] view = new float[16], proj = new float[16], wall = new float[16];
    private boolean wallReady;
    private volatile boolean outside;

    // ---- Wiedergabe ----
    private volatile float time;
    private volatile boolean playing;
    private float speed = 60;
    private long lastNs;

    // ---- GL ----
    private int vw = 1, vh = 1;
    private boolean geomChanged = true;
    private int camTex, bgProg, inkProg, solidProg, inkVbo, inkIbo, solidVbo;
    private int[] passFirst, passCount;
    private final FloatBuffer bgPos = fb(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
    private final FloatBuffer bgUv = fb(new float[8]);
    private final float[] batch = new float[6 * 4096 * 6];
    private int batchN;
    private FloatBuffer batchBuf;

    // ---- Oberfläche ----
    private TextView hint, title, timeText, speedText, playBtn, sizeText, measure;
    private LinearLayout panel;
    private SeekBar seek, speedBar;
    private Cross cross;
    private Typeface font, fontBold;
    private float dp;
    private long lastUi;
    private String shownHint = "";

    // ================= Lebenszyklus =================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dp = getResources().getDisplayMetrics().density;
        try {
            font = Typeface.createFromAsset(getAssets(), "www/fonts/ui/Barlow-Medium.ttf");
            fontBold = Typeface.createFromAsset(getAssets(), "www/fonts/ui/Barlow-SemiBold.ttf");
        } catch (Exception e) {
            font = Typeface.DEFAULT;
            fontBold = Typeface.DEFAULT_BOLD;
        }
        try {
            readPayload();
        } catch (Exception e) {
            Log.e(TAG, "Daten", e);
            fatal = "Das Motiv konnte nicht gelesen werden.";
        }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0A0C0F);
        gl = new GLSurfaceView(this);
        gl.setPreserveEGLContextOnPause(true);
        gl.setEGLContextClientVersion(3);
        gl.setEGLConfigChooser(new Chooser());
        gl.setRenderer(this);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        gl.setOnTouchListener(new Touch());
        root.addView(gl, new FrameLayout.LayoutParams(-1, -1));
        buildUi(root);
        setContentView(root);
        demo = new java.io.File(getExternalFilesDir(null), "ar-demo").exists();
        if (demo) {
            measuredMm = 2400;
            state = CONFIRM;
        }
        showState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!asked) {
                asked = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            } else fail("Ohne Kamera-Erlaubnis geht die Live-Ansicht nicht. Du kannst sie in den Android-Einstellungen erteilen.");
            return;
        }
        if (session == null) {
            try {
                ArCoreApk.InstallStatus st = ArCoreApk.getInstance().requestInstall(this, !installRequested);
                if (st == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true;
                    return;
                }
                session = new Session(this);
                Config c = new Config(session);
                c.setPlaneFindingMode(Config.PlaneFindingMode.VERTICAL);
                c.setFocusMode(Config.FocusMode.AUTO);
                c.setLightEstimationMode(Config.LightEstimationMode.DISABLED);
                c.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE);
                if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) c.setDepthMode(Config.DepthMode.AUTOMATIC);
                session.configure(c);
            } catch (UnavailableException e) {
                Log.e(TAG, "ARCore", e);
                session = null;
                fail("Dieses Handy unterstützt Google ARCore nicht, oder „Google Play-Dienste für AR“ fehlt.");
                return;
            } catch (Exception e) {
                Log.e(TAG, "Session", e);
                session = null;
                fail("AR konnte nicht starten: " + e.getClass().getSimpleName());
                return;
            }
        }
        try {
            session.resume();
            sessionRunning = true;
        } catch (Exception e) {
            Log.e(TAG, "Kamera", e);
            fail("Die Kamera ist gerade von einer anderen App belegt.");
            return;
        }
        lastNs = 0;
        geomChanged = true;
        gl.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        gl.onPause();
        if (session != null && sessionRunning) session.pause();
        sessionRunning = false;
    }

    @Override
    protected void onDestroy() {
        if (session != null) session.close();
        session = null;
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        // onResume läuft danach von selbst und prüft erneut
    }

    private void fail(String msg) {
        fatal = msg;
        runOnUiThread(this::showState);
    }

    private void readPayload() throws Exception {
        if (payload == null) return;
        JSONObject o = new JSONObject(payload);
        anchorMm = o.getDouble("anchor");
        gondola = o.optDouble("gondola", 105);
        startX = o.getDouble("startX");
        startY = o.getDouble("startY");
        side = o.optDouble("side", 150);
        top = o.optDouble("top", 200);
        bottom = o.optDouble("bottom", 1800);
        penWidth = (float) o.optDouble("pen", 1.5);
        hasDesign = o.has("data");
        if (!hasDesign) return;
        JSONObject p = o.getJSONObject("placement");
        cx = cx0 = p.getDouble("cx");
        cy = cy0 = p.getDouble("cy");
        width = width0 = p.getDouble("width");
        rotation = rotation0 = p.optDouble("rotation", 0);
        aspect = o.getDouble("aspect");
        JSONArray c = o.getJSONArray("colors");
        passColor = new int[c.length()];
        for (int i = 0; i < passColor.length; i++) {
            try {
                passColor[i] = Color.parseColor(c.getString(i));
            } catch (Exception e) {
                passColor[i] = 0xFF1B1B1F;
            }
        }
        byte[] raw = Base64.decode(o.getString("data"), Base64.DEFAULT);
        tl = new float[raw.length / 4];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(tl);
        steps = tl.length / 4;
        total = steps > 0 ? tl[(steps - 1) * 4 + 2] : 0;
        time = total;
        speed = Math.max(1, total / 20f);
    }

    private void finishWith(boolean apply) {
        if (apply && state == VIEW) {
            try {
                JSONObject o = new JSONObject();
                o.put("anchor", anchorMm);
                o.put("adopted", adopted);
                o.put("measured", measuredMm);
                if (hasDesign) {
                    o.put("placement", new JSONObject().put("cx", cx).put("cy", cy).put("width", width).put("rotation", rotation));
                }
                if (robotSet) o.put("robot", new JSONObject().put("x", startX).put("y", startY));
                setResult(RESULT_OK, new Intent().putExtra(EXTRA_RESULT, o.toString()));
            } catch (Exception ignored) {
            }
        } else setResult(RESULT_CANCELED);
        finish();
    }

    // ================= Oberfläche =================
    private int px(float v) {
        return Math.round(v * dp);
    }

    private GradientDrawable box(int color, float r, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(r * dp);
        if (stroke != 0) d.setStroke(Math.max(1, px(1)), stroke);
        return d;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(bold ? fontBold : font);
        t.setIncludeFontPadding(false);
        return t;
    }

    private TextView button(String s, boolean primary, Runnable r) {
        TextView t = text(s, 16, primary ? 0xFF0A0C0F : INK, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(px(52));
        t.setPadding(px(16), px(8), px(16), px(8));
        t.setBackground(box(primary ? 0xFFF4F6F8 : 0x1FFFFFFF, 14, 0));
        t.setClickable(true);
        t.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            r.run();
        });
        return t;
    }

    private LinearLayout row(View... v) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < v.length; i++) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
            if (i > 0) p.leftMargin = px(8);
            l.addView(v[i], p);
        }
        return l;
    }

    private void buildUi(FrameLayout root) {
        cross = new Cross(this);
        root.addView(cross, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView close = text("\u2715", 20, INK, true);
        close.setGravity(Gravity.CENTER);
        close.setBackground(box(0xB30E1216, 24, 0x22FFFFFF));
        close.setContentDescription("AR schließen");
        close.setOnClickListener(v -> finishWith(false));
        head.addView(close, new LinearLayout.LayoutParams(px(48), px(48)));
        hint = text("", 15, INK, false);
        hint.setLineSpacing(0, 1.15f);
        hint.setPadding(px(16), px(12), px(16), px(12));
        hint.setMinHeight(px(48));
        hint.setGravity(Gravity.CENTER_VERTICAL);
        hint.setBackground(box(0xB30E1216, 24, 0x22FFFFFF));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, -2, 1);
        hp.leftMargin = px(8);
        head.addView(hint, hp);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        root.addView(head, tp);

        measure = text("", 30, 0xFFFFFFFF, true);
        measure.setShadowLayer(px(6), 0, 0, 0xAA000000);
        FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        mp.topMargin = px(76);
        root.addView(measure, mp);

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(16), px(16), px(16), px(16));
        panel.setBackground(box(0xE60E1216, 24, 0x22FFFFFF));
        panel.setClickable(true);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(panel, pp);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            tp.setMargins(px(12), in.getSystemWindowInsetTop() + px(12), px(12), 0);
            pp.setMargins(px(12), 0, px(12), in.getSystemWindowInsetBottom() + px(12));
            head.setLayoutParams(tp);
            panel.setLayoutParams(pp);
            return in;
        });
        tp.setMargins(px(12), px(36), px(12), 0);
        pp.setMargins(px(12), 0, px(12), px(24));
    }

    private void add(View v, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = px(topDp);
        panel.addView(v, p);
    }

    private void showState() {
        panel.removeAllViews();
        measure.setText("");
        if (fatal != null) {
            cross.setVisibility(View.GONE);
            setHint("AR-Ansicht");
            TextView t = text(fatal, 16, INK, false);
            t.setLineSpacing(0, 1.2f);
            add(t, 0);
            add(button("Zurück", true, () -> finishWith(false)), 16);
            return;
        }
        int s = state;
        cross.setVisibility(s == LEFT || s == RIGHT || s == ROBOT ? View.VISIBLE : View.GONE);
        if (s == LEFT || s == RIGHT) {
            title = text(s == LEFT ? "Linker Haken" : "Rechter Haken", 22, INK, true);
            add(title, 0);
            TextView t = text(s == LEFT
                    ? "Richte das Kreuz auf den Punkt, an dem der linke Faden hängt oder hängen soll."
                    : "Jetzt auf den Punkt für den rechten Faden. Die Strecke wird dabei gemessen.", 15, MUTED, false);
            t.setLineSpacing(0, 1.2f);
            add(t, 8);
            if (s == LEFT) add(button("Hier setzen", true, this::placePoint), 16);
            else add(row(button("Zurück", false, this::restart), button("Hier setzen", true, this::placePoint)), 16);
        } else if (s == CONFIRM) {
            add(text(fmt(measuredMm / 1000, 2) + " m zwischen den Haken", 22, INK, true), 0);
            TextView t = text("In der App stehen " + fmt(anchorMm / 1000, 2) + " m. AR misst auf ein bis zwei Zentimeter genau. "
                    + "Vor dem echten Malen bitte mit dem Maßband nachmessen.", 15, MUTED, false);
            t.setLineSpacing(0, 1.2f);
            add(t, 8);
            add(button("Gemessenen Abstand übernehmen", true, () -> confirm(true)), 16);
            add(button("Bei " + fmt(anchorMm / 1000, 2) + " m bleiben", false, () -> confirm(false)), 8);
        } else if (s == ROBOT) {
            add(text("Hängt der Scribit schon?", 22, INK, true), 0);
            TextView t = text("Dann richte das Kreuz auf seine Mitte. So startet die Vorschau dort, wo er wirklich hängt.", 15, MUTED, false);
            t.setLineSpacing(0, 1.2f);
            add(t, 8);
            add(row(button("Überspringen", false, () -> go(VIEW)), button("Hier hängt er", true, this::placeRobot)), 16);
        } else buildPlayer();
    }

    private void buildPlayer() {
        if (!hasDesign) {
            add(text("Haken gesetzt", 22, INK, true), 0);
            add(text("Wähle in der App ein Motiv, dann erscheint es hier an der Wand.", 15, MUTED, false), 8);
            add(row(button("Neu setzen", false, this::restart), button("Übernehmen", true, () -> finishWith(true))), 16);
            return;
        }
        LinearLayout a = new LinearLayout(this);
        a.setGravity(Gravity.BOTTOM);
        timeText = text("", 26, INK, true);
        a.addView(timeText, new LinearLayout.LayoutParams(0, -2, 1));
        sizeText = text("", 15, MUTED, false);
        a.addView(sizeText);
        add(a, 0);
        seek = bar(1000, ACCENT);
        seek.setContentDescription("Zeitpunkt der Zeichnung");
        seek.setOnSeekBarChangeListener(new Seek(v -> {
            playing = false;
            time = total * v / 1000f;
            updatePlayer();
        }));
        add(seek, 10);
        playBtn = button("Abspielen", true, () -> {
            if (!playing && time >= total - 0.01f) time = 0;
            playing = !playing;
            updatePlayer();
        });
        add(row(playBtn, button("Endbild", false, () -> {
            playing = false;
            time = total;
            updatePlayer();
        })), 10);
        LinearLayout sp = new LinearLayout(this);
        sp.setGravity(Gravity.CENTER_VERTICAL);
        sp.addView(text("Tempo", 15, MUTED, false));
        speedBar = bar(100, 0xFFEEF2F6);
        speedBar.setContentDescription("Wiedergabetempo");
        double max = Math.log(Math.max(10, total / 3f));
        speedBar.setProgress((int) Math.round(100 * Math.log(Math.max(1, speed)) / max));
        speedBar.setOnSeekBarChangeListener(new Seek(v -> {
            speed = (float) Math.exp(max * v / 100.0);
            updatePlayer();
        }));
        sp.addView(speedBar, new LinearLayout.LayoutParams(0, -2, 1));
        speedText = text("", 15, INK, true);
        speedText.setMinWidth(px(64));
        speedText.setGravity(Gravity.END);
        sp.addView(speedText);
        add(sp, 10);
        add(row(button("Haken neu", false, this::restart), button("Übernehmen", false, () -> finishWith(true))), 10);
        updatePlayer();
    }

    private SeekBar bar(int max, int color) {
        SeekBar s = new SeekBar(this);
        s.setMax(max);
        s.setProgressTintList(ColorStateList.valueOf(color));
        s.setThumbTintList(ColorStateList.valueOf(color));
        s.setProgressBackgroundTintList(ColorStateList.valueOf(0x66FFFFFF));
        s.setMinimumHeight(px(40));
        return s;
    }

    private static String fmt(double v, int d) {
        return String.format(Locale.GERMANY, "%." + d + "f", v);
    }

    private static String dur(double s) {
        long m = Math.round(s / 60);
        if (s < 60) return Math.round(s) + " s";
        return m >= 60 ? (m / 60) + " h " + (m % 60) + " min" : m + " min";
    }

    private double timeScale() {
        return width0 > 0 ? width / width0 : 1;
    }

    private void updatePlayer() {
        if (state != VIEW || !hasDesign || timeText == null) return;
        double k = timeScale();
        boolean end = time >= total - 0.01f;
        put(timeText, end ? dur(total * k) + " Malzeit" : dur(time * k) + " von " + dur(total * k));
        put(sizeText, fmt(width / 10, 0) + " \u00d7 " + fmt(width * aspect / 10, 0) + " cm");
        put(playBtn, playing ? "Pause" : "Abspielen");
        put(speedText, "\u00d7" + Math.round(speed));
        int p = total > 0 ? Math.round(1000 * time / total) : 1000;
        if (seek.getProgress() != p) seek.setProgress(p);
    }

    private static void put(TextView t, String s) {
        if (!s.contentEquals(t.getText())) t.setText(s);
    }

    private void setHint(String s) {
        if (s.equals(shownHint)) return;
        shownHint = s;
        hint.setText(s);
    }

    private interface IntCb {
        void on(int v);
    }

    private static class Seek implements SeekBar.OnSeekBarChangeListener {
        final IntCb cb;

        Seek(IntCb c) {
            cb = c;
        }

        @Override
        public void onProgressChanged(SeekBar s, int v, boolean user) {
            if (user) cb.on(v);
        }

        @Override
        public void onStartTrackingTouch(SeekBar s) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar s) {
        }
    }

    /** Zielkreuz in der Bildmitte. */
    private class Cross extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean ok;

        Cross(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas c) {
            float x = getWidth() / 2f, y = getHeight() / 2f, r = (ok ? 18 : 26) * dp;
            for (int i = 0; i < 2; i++) {
                p.setColor(i == 0 ? 0x88000000 : ok ? ACCENT : 0xCCFFFFFF);
                p.setStrokeWidth((i == 0 ? 5 : 2.5f) * dp);
                c.drawCircle(x, y, r, p);
                float a = r + 5 * dp, b = r + 16 * dp;
                c.drawLine(x - b, y, x - a, y, p);
                c.drawLine(x + a, y, x + b, y, p);
                c.drawLine(x, y - b, x, y - a, p);
                c.drawLine(x, y + a, x, y + b, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(ok ? ACCENT : 0xCCFFFFFF);
            c.drawCircle(x, y, 2.5f * dp, p);
            p.setStyle(Paint.Style.STROKE);
        }
    }

    // ================= Punkte setzen =================
    private void go(int s) {
        state = s;
        showState();
    }

    private void restart() {
        gl.queueEvent(() -> {
            synchronized (lock) {
                if (aLeft != null) aLeft.detach();
                if (aRight != null) aRight.detach();
                aLeft = aRight = null;
                wallNormal = null;
                wallReady = false;
                retValid = false;
            }
            runOnUiThread(() -> {
                playing = false;
                go(LEFT);
            });
        });
    }

    private void placePoint() {
        final int s = state;
        gl.queueEvent(() -> {
            float[] p;
            synchronized (lock) {
                if (!retValid || session == null) {
                    runOnUiThread(() -> setHint("Noch keine Wand erkannt. Geh ein, zwei Schritte seitlich und schwenke langsam."));
                    return;
                }
                p = ret.clone();
            }
            try {
                Anchor a = session.createAnchor(Pose.makeTranslation(p));
                synchronized (lock) {
                    if (s == LEFT) {
                        aLeft = a;
                        wallNormal = retHasNormal ? retNormal.clone() : null;
                        normalFromPlane = retPlane;
                        retValid = false;
                    } else {
                        float[] l = aLeft.getPose().getTranslation();
                        double d = Math.hypot(p[0] - l[0], p[2] - l[2]);
                        if (d < 0.3) {
                            a.detach();
                            runOnUiThread(() -> setHint("Die Haken liegen zu nah beieinander. Schwenke weiter nach rechts."));
                            return;
                        }
                        measuredMm = d * 1000;
                        aRight = a;
                        // vertauscht gesetzt? Dann drehen wir es um.
                        float[] cam = camPos();
                        double dx = p[0] - l[0], dz = p[2] - l[2];
                        double nx = -dz, nz = dx; // x-Achse × oben
                        if ((cam[0] - l[0]) * nx + (cam[2] - l[2]) * nz < 0) {
                            Anchor t = aLeft;
                            aLeft = aRight;
                            aRight = t;
                        }
                    }
                }
                runOnUiThread(() -> go(s == LEFT ? RIGHT : CONFIRM));
            } catch (Exception e) {
                Log.e(TAG, "Anker", e);
                runOnUiThread(() -> setHint("Das hat nicht geklappt. Halte das Handy kurz ruhig und versuch es noch mal."));
            }
        });
    }

    private void confirm(boolean measured) {
        synchronized (lock) {
            if (measured) {
                double d = (Math.round(measuredMm) - anchorMm) / 2;
                anchorMm = Math.round(measuredMm);
                adopted = true;
                // Motiv und Start bleiben gegenüber der Wandmitte, wo sie waren
                cx += d;
                cx0 += d;
                startX += d;
                if (tl != null) for (int i = 0; i < steps; i++) tl[i * 4] += (float) d;
                gl.queueEvent(this::uploadInk);
            }
        }
        go(ROBOT);
    }

    private void placeRobot() {
        if (!retValid) {
            setHint("Noch nicht erkannt. Beweg das Handy etwas.");
            return;
        }
        synchronized (lock) {
            double x = robotMeasX, y = robotMeasY;
            if (x < 50 || x > anchorMm - 50 || y < 50) {
                setHint("Der Scribit muss unterhalb und zwischen den Haken hängen.");
                return;
            }
            startX = x;
            startY = y;
            robotSet = true;
            if (tl != null) {
                // Leerfahrt am Ende führt zurück zum Start
                int e = (steps - 1) * 4;
                if (steps > 0 && tl[e + 3] < 0) {
                    tl[e] = (float) x;
                    tl[e + 1] = (float) y;
                }
            }
        }
        go(VIEW);
    }

    // ================= Gesten =================
    private class Touch implements View.OnTouchListener {
        double[] w0;
        double bx, by, bw, br, d0, a0;
        int n;

        void begin(MotionEvent e, int skip) {
            n = 0;
            float x = 0, y = 0, x1 = 0, y1 = 0;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (i == skip) continue;
                if (n == 0) {
                    x = e.getX(i);
                    y = e.getY(i);
                } else if (n == 1) {
                    x1 = e.getX(i);
                    y1 = e.getY(i);
                }
                n++;
            }
            if (n > 1) {
                d0 = Math.max(1, Math.hypot(x1 - x, y1 - y));
                a0 = Math.atan2(y1 - y, x1 - x);
                x = (x + x1) / 2;
                y = (y + y1) / 2;
            }
            w0 = n > 0 ? toWall(x, y) : null;
            bx = cx;
            by = cy;
            bw = width;
            br = rotation;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            if (state != VIEW || !hasDesign) return true;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN:
                    begin(e, -1);
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    begin(e, e.getActionIndex());
                    break;
                case MotionEvent.ACTION_MOVE: {
                    if (w0 == null) break;
                    float x = e.getX(0), y = e.getY(0);
                    double nw = bw, nr = br;
                    if (n > 1 && e.getPointerCount() > 1) {
                        float x1 = e.getX(1), y1 = e.getY(1);
                        nw = Math.max(40, Math.min(anchorMm * 1.2, bw * Math.hypot(x1 - x, y1 - y) / d0));
                        nr = br + Math.toDegrees(Math.atan2(y1 - y, x1 - x) - a0);
                        double snap = Math.round(nr / 90) * 90;
                        if (Math.abs(nr - snap) < 7) nr = snap;
                        x = (x + x1) / 2;
                        y = (y + y1) / 2;
                    }
                    double[] w = toWall(x, y);
                    if (w == null) break;
                    synchronized (lock) {
                        cx = bx + w[0] - w0[0];
                        cy = by + w[1] - w0[1];
                        width = nw;
                        rotation = nr;
                    }
                    updatePlayer();
                    break;
                }
                default:
            }
            return true;
        }
    }

    /** Bildschirmpunkt -> Wandkoordinaten in mm. */
    private double[] toWall(float sx, float sy) {
        float[] m = new float[16], inv = new float[16], a = new float[4], b = new float[4];
        synchronized (lock) {
            if (!wallReady) return null;
            Matrix.multiplyMM(m, 0, view, 0, wall, 0);
            Matrix.multiplyMM(inv, 0, proj, 0, m, 0);
        }
        if (!Matrix.invertM(m, 0, inv, 0)) return null;
        float nx = 2 * sx / vw - 1, ny = 1 - 2 * sy / vh;
        Matrix.multiplyMV(a, 0, m, 0, new float[]{nx, ny, -1, 1}, 0);
        Matrix.multiplyMV(b, 0, m, 0, new float[]{nx, ny, 1, 1}, 0);
        double az = a[2] / a[3], bz = b[2] / b[3];
        if (Math.abs(az - bz) < 1e-9) return null;
        double t = az / (az - bz);
        if (t < 0 || t > 1) return null;
        double ax = a[0] / a[3], ay = a[1] / a[3];
        return new double[]{ax + (b[0] / b[3] - ax) * t, ay + (b[1] / b[3] - ay) * t};
    }

    private float[] camPos() {
        float[] inv = new float[16];
        Matrix.invertM(inv, 0, view, 0);
        return new float[]{inv[12], inv[13], inv[14]};
    }

    // ================= Zeichnen =================
    @Override
    public void onSurfaceCreated(GL10 g, EGLConfig c) {
        int[] id = new int[3];
        GLES30.glGenTextures(1, id, 0);
        camTex = id[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        for (int[] p : new int[][]{{GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR}, {GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR},
                {GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE}, {GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE}}) {
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p[0], p[1]);
        }
        bgProg = program("#version 300 es\nlayout(location=0) in vec2 p; layout(location=1) in vec2 u; out vec2 v;\n"
                        + "void main(){ v=u; gl_Position=vec4(p,0.,1.); }",
                "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision mediump float;\n"
                        + "in vec2 v; uniform samplerExternalOES t; out vec4 o; void main(){ o=vec4(texture(t,v).rgb,1.); }");
        // Striche sind echte Flächen in mm; aus der Ferne nie dünner als gut ein Pixel
        inkProg = program("#version 300 es\nprecision highp float;\nlayout(location=0) in vec2 p; layout(location=1) in vec2 n; layout(location=2) in float t;\n"
                        + "uniform mat4 m; uniform float h; uniform vec2 s; out float vt; out float va;\n"
                        + "void main(){ vec4 a=m*vec4(p,0.,1.); vec4 b=m*vec4(p+n,0.,1.);\n"
                        + " float q=length((b.xy/b.w-a.xy/a.w)*s*.5)/max(length(n),.001);\n"
                        + " float w=max(h,.65/max(q,1e-5)); va=clamp(h/w*1.35,.25,1.); vt=t; gl_Position=m*vec4(p+n*w,0.,1.); }",
                "#version 300 es\nprecision highp float; in float vt; in float va; uniform float T; uniform vec4 c; out vec4 o;\n"
                        + "void main(){ if(vt>T) discard; o=vec4(c.rgb,c.a*va); }");
        solidProg = program("#version 300 es\nlayout(location=0) in vec2 p; layout(location=1) in vec4 c; uniform mat4 m; out vec4 v;\n"
                        + "void main(){ v=c; gl_Position=m*vec4(p,0.,1.); }",
                "#version 300 es\nprecision mediump float; in vec4 v; out vec4 o; void main(){ o=v; }");
        GLES30.glGenBuffers(3, id, 0);
        inkVbo = id[0];
        inkIbo = id[1];
        solidVbo = id[2];
        batchBuf = ByteBuffer.allocateDirect(batch.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        uploadInk();
    }

    @Override
    public void onSurfaceChanged(GL10 g, int w, int h) {
        vw = w;
        vh = h;
        geomChanged = true;
        GLES30.glViewport(0, 0, w, h);
    }

    private static FloatBuffer fb(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    private static int program(String vs, String fs) {
        int p = GLES30.glCreateProgram();
        for (int i = 0; i < 2; i++) {
            int s = GLES30.glCreateShader(i == 0 ? GLES30.GL_VERTEX_SHADER : GLES30.GL_FRAGMENT_SHADER);
            GLES30.glShaderSource(s, i == 0 ? vs : fs);
            GLES30.glCompileShader(s);
            int[] ok = new int[1];
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) Log.e(TAG, "Shader: " + GLES30.glGetShaderInfoLog(s));
            GLES30.glAttachShader(p, s);
        }
        GLES30.glLinkProgram(p);
        return p;
    }

    /** Aus dem Ablauf Striche machen: je Strecke ein Rechteck, je Stift ein zusammenhängender Bereich. */
    private void uploadInk() {
        if (tl == null || passColor == null || inkVbo == 0) return;
        float[] v;
        int[] ix;
        int segs = 0;
        synchronized (lock) {
            for (int i = 1; i < steps; i++) if (tl[i * 4 + 3] >= 0) segs++;
            v = new float[segs * 20];
            ix = new int[segs * 6];
            passFirst = new int[passColor.length];
            passCount = new int[passColor.length];
            int k = 0;
            for (int ps = 0; ps < passColor.length; ps++) {
                passFirst[ps] = k * 6;
                for (int i = 1; i < steps; i++) {
                    if ((int) tl[i * 4 + 3] != ps) continue;
                    float x0 = tl[i * 4 - 4], y0 = tl[i * 4 - 3], t0 = tl[i * 4 - 2], x1 = tl[i * 4], y1 = tl[i * 4 + 1], t1 = tl[i * 4 + 2];
                    float dx = x1 - x0, dy = y1 - y0, l = (float) Math.hypot(dx, dy);
                    if (l < 1e-4f) {
                        dx = 1;
                        dy = 0;
                    } else {
                        dx /= l;
                        dy /= l;
                    }
                    for (int q = 0; q < 4; q++) {
                        boolean e = q >= 2;
                        float sgn = (q & 1) == 0 ? 1 : -1, al = e ? .5f : -.5f;
                        int o = (k * 4 + q) * 5;
                        v[o] = e ? x1 : x0;
                        v[o + 1] = e ? y1 : y0;
                        v[o + 2] = -dy * sgn + dx * al;
                        v[o + 3] = dx * sgn + dy * al;
                        v[o + 4] = e ? t1 : t0;
                    }
                    int b = k * 4, o = k * 6;
                    ix[o] = b;
                    ix[o + 1] = b + 1;
                    ix[o + 2] = b + 2;
                    ix[o + 3] = b + 2;
                    ix[o + 4] = b + 1;
                    ix[o + 5] = b + 3;
                    k++;
                }
                passCount[ps] = k * 6 - passFirst[ps];
            }
        }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, inkVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, v.length * 4, fb(v), GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, inkIbo);
        IntBuffer ib = ByteBuffer.allocateDirect(ix.length * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        ib.put(ix).position(0);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, ix.length * 4, ib, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0);
    }

    @Override
    public void onDrawFrame(GL10 g) {
        GLES30.glClearColor(0.04f, 0.05f, 0.06f, 1);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);
        Session s = session;
        if (s == null || !sessionRunning) return;
        try {
            s.setCameraTextureName(camTex);
            if (geomChanged) {
                s.setDisplayGeometry(getWindowManager().getDefaultDisplay().getRotation(), vw, vh);
                geomChanged = false;
            }
            Frame f = s.update();
            if (f.hasDisplayGeometryChanged() || f.getTimestamp() == 0) uv(f);
            if (f.getTimestamp() == 0) return;
            drawCamera();
            Camera cam = f.getCamera();
            boolean ok = cam.getTrackingState() == TrackingState.TRACKING;
            if (demo) ok = true;
            if (ok) {
                synchronized (lock) {
                    if (demo) {
                        Matrix.perspectiveM(proj, 0, 62, (float) vw / vh, 0.05f, 50);
                        Matrix.setLookAtM(view, 0, 0.7f, 0.1f, 3.2f, 0, 0, 0, 0, 1, 0);
                    } else {
                        cam.getProjectionMatrix(proj, 0, 0.05f, 50f);
                        cam.getViewMatrix(view, 0);
                    }
                    updateWall();
                    if (state == LEFT || state == RIGHT || state == ROBOT) aim(f, cam);
                }
                advance();
                drawScene();
            }
            ui(ok, cam);
        } catch (Throwable t) {
            Log.e(TAG, "Bild", t);
        }
    }

    private void uv(Frame f) {
        bgPos.position(0);
        bgUv.position(0);
        f.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, bgPos, Coordinates2d.TEXTURE_NORMALIZED, bgUv);
    }

    private void drawCamera() {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glUseProgram(bgProg);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        bgPos.position(0);
        bgUv.position(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, bgPos);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, bgUv);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        GLES30.glDisableVertexAttribArray(0);
        GLES30.glDisableVertexAttribArray(1);
    }

    /** Wandebene aus den zwei Haken und der Schwerkraft; folgt den Ankern, wenn ARCore nachbessert. */
    private void updateWall() {
        if (!demo && (aLeft == null || aRight == null)) return;
        float[] l = demo ? new float[]{-1.2f, 0.9f, 0} : aLeft.getPose().getTranslation();
        float[] r = demo ? new float[]{1.2f, 0.9f, 0} : aRight.getPose().getTranslation();
        double dx = r[0] - l[0], dz = r[2] - l[2], d = Math.hypot(dx, dz);
        if (d < 0.05) return;
        dx /= d;
        dz /= d;
        // Passt der eingestellte Abstand nicht zur AR-Messung, zählt der Haken in der Wand
        float k = (float) (d / (anchorMm / 1000) * 0.001);
        float nx = (float) -dz, nz = (float) dx;
        float[] w = wall;
        w[0] = (float) dx * k;
        w[1] = 0;
        w[2] = (float) dz * k;
        w[3] = 0;
        w[4] = 0;
        w[5] = -k;
        w[6] = 0;
        w[7] = 0;
        w[8] = nx * k;
        w[9] = 0;
        w[10] = nz * k;
        w[11] = 0;
        w[12] = l[0] + nx * 0.004f;
        w[13] = (l[1] + r[1]) / 2;
        w[14] = l[2] + nz * 0.004f;
        w[15] = 1;
        wallReady = true;
    }

    private static float[] yAxis(Pose p) {
        return p.getYAxis();
    }

    /** Wo trifft das Zielkreuz die Wand? */
    private void aim(Frame f, Camera cam) {
        if (state == ROBOT) {
            double[] w = wallReady ? toWall(vw / 2f, vh / 2f) : null;
            retValid = w != null;
            if (w != null) {
                robotMeasX = w[0];
                robotMeasY = w[1];
            }
            return;
        }
        Pose best = null;
        boolean plane = false, normal = false;
        for (HitResult h : f.hitTest(vw / 2f, vh / 2f)) {
            Trackable t = h.getTrackable();
            if (t instanceof Plane) {
                Plane p = (Plane) t;
                if (p.getType() == Plane.Type.VERTICAL && p.isPoseInPolygon(h.getHitPose())) {
                    best = h.getHitPose();
                    plane = normal = true;
                    break;
                }
            } else if (best == null && h.getDistance() > 0.2f && h.getDistance() < 8) {
                if (t instanceof DepthPoint) {
                    best = h.getHitPose();
                    normal = Math.abs(yAxis(best)[1]) < 0.35f;
                } else if (t instanceof Point) {
                    best = h.getHitPose();
                    normal = ((Point) t).getOrientationMode() == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                            && Math.abs(yAxis(best)[1]) < 0.35f;
                }
            }
        }
        float[] p = best != null ? best.getTranslation() : null;
        if (state == RIGHT && !plane && wallNormal != null && aLeft != null && (normalFromPlane || p == null)) {
            // Wand ist vom ersten Haken bekannt: Blickstrahl mit dieser Ebene schneiden
            float[] o = cam.getPose().getTranslation(), z = cam.getPose().getZAxis(), l = aLeft.getPose().getTranslation();
            float nx = wallNormal[0], nz = wallNormal[2], q = (float) Math.hypot(nx, nz);
            nx /= q;
            nz /= q;
            float den = -(z[0] * nx + z[2] * nz), num = (l[0] - o[0]) * nx + (l[2] - o[2]) * nz;
            float t = Math.abs(den) > 1e-3f ? num / den : -1;
            if (t > 0.1f && t < 15) p = new float[]{o[0] - z[0] * t, o[1] - z[1] * t, o[2] - z[2] * t};
        }
        if (p == null) {
            retValid = false;
            return;
        }
        double jump = Math.sqrt(sq(p[0] - ret[0]) + sq(p[1] - ret[1]) + sq(p[2] - ret[2]));
        float a = !retValid || jump > 0.15 ? 1 : 0.3f;
        for (int i = 0; i < 3; i++) ret[i] += (p[i] - ret[i]) * a;
        retValid = true;
        retPlane = plane;
        retHasNormal = normal && best != null;
        if (retHasNormal) System.arraycopy(yAxis(best), 0, retNormal, 0, 3);
    }

    private static double sq(double v) {
        return v * v;
    }

    private void advance() {
        long now = System.nanoTime();
        float dt = lastNs == 0 ? 0 : Math.min(0.1f, (now - lastNs) / 1e9f);
        lastNs = now;
        if (state == VIEW && playing) {
            time = Math.min(total, time + dt * speed);
            if (time >= total) playing = false;
        }
    }

    private void ui(boolean tracking, Camera cam) {
        long now = System.currentTimeMillis();
        if (now - lastUi < 90) return;
        lastUi = now;
        final boolean ok = tracking && retValid;
        final int s = state;
        String h;
        if (!tracking) {
            TrackingFailureReason r = cam.getTrackingFailureReason();
            if (r == TrackingFailureReason.INSUFFICIENT_LIGHT) h = "Zu dunkel. Mach etwas mehr Licht an.";
            else if (r == TrackingFailureReason.EXCESSIVE_MOTION) h = "Etwas langsamer schwenken.";
            else if (r == TrackingFailureReason.INSUFFICIENT_FEATURES) h = "Zu wenig Struktur im Bild. Nimm Möbel, Kanten oder den Boden mit ins Bild.";
            else h = "Handy langsam seitlich bewegen, damit der Raum erkannt wird.";
        } else if (s == LEFT || s == RIGHT) h = ok ? "Wand erkannt" : "Wand wird gesucht. Bei glatten Wänden hilft ein Zettel oder Klebeband am Hakenpunkt.";
        else if (s == VIEW && hasDesign && outside) h = "Das Motiv ragt aus dem sicheren Bereich. Verschieb es oder mach es kleiner.";
        else if (s == VIEW && hasDesign) h = "Ein Finger verschiebt, zwei Finger ändern Größe und Drehung.";
        else if (s == ROBOT) h = "Kreuz auf die Mitte des Roboters";
        else h = "Haken gesetzt";
        String m = "";
        if (s == RIGHT && ok) {
            synchronized (lock) {
                if (aLeft != null) {
                    float[] l = aLeft.getPose().getTranslation();
                    m = fmt(Math.hypot(ret[0] - l[0], ret[2] - l[2]), 2) + " m";
                }
            }
        }
        final String fh = h, fm = m;
        runOnUiThread(() -> {
            if (fatal != null) return;
            setHint(fh);
            if (!fm.contentEquals(measure.getText())) measure.setText(fm);
            if (cross.ok != ok) {
                cross.ok = ok;
                cross.invalidate();
            }
            if (s == VIEW) updatePlayer();
        });
    }

    // ---- Flächen sammeln und in einem Rutsch zeichnen ----
    private void vert(double x, double y, int c, float a) {
        if (batchN + 6 > batch.length) return;
        batch[batchN++] = (float) x;
        batch[batchN++] = (float) y;
        batch[batchN++] = Color.red(c) / 255f;
        batch[batchN++] = Color.green(c) / 255f;
        batch[batchN++] = Color.blue(c) / 255f;
        batch[batchN++] = a;
    }

    private void line(double x0, double y0, double x1, double y1, double w, int c, float a) {
        double dx = x1 - x0, dy = y1 - y0, l = Math.max(1e-6, Math.hypot(dx, dy)), nx = -dy / l * w / 2, ny = dx / l * w / 2;
        vert(x0 + nx, y0 + ny, c, a);
        vert(x0 - nx, y0 - ny, c, a);
        vert(x1 + nx, y1 + ny, c, a);
        vert(x1 + nx, y1 + ny, c, a);
        vert(x0 - nx, y0 - ny, c, a);
        vert(x1 - nx, y1 - ny, c, a);
    }

    private void dash(double x0, double y0, double x1, double y1, double w, double on, int c, float a) {
        double l = Math.hypot(x1 - x0, y1 - y0), dx = (x1 - x0) / l, dy = (y1 - y0) / l;
        for (double q = 0; q < l; q += on * 2) {
            double e = Math.min(l, q + on);
            line(x0 + dx * q, y0 + dy * q, x0 + dx * e, y0 + dy * e, w, c, a);
        }
    }

    private void disc(double x, double y, double r0, double r1, int c, float aIn, float aOut) {
        int n = 48;
        for (int i = 0; i < n; i++) {
            double a = 2 * Math.PI * i / n, b = 2 * Math.PI * (i + 1) / n;
            double ca = Math.cos(a), sa = Math.sin(a), cb = Math.cos(b), sb = Math.sin(b);
            vert(x + r0 * ca, y + r0 * sa, c, aIn);
            vert(x + r1 * ca, y + r1 * sa, c, aOut);
            vert(x + r1 * cb, y + r1 * sb, c, aOut);
            vert(x + r0 * ca, y + r0 * sa, c, aIn);
            vert(x + r1 * cb, y + r1 * sb, c, aOut);
            vert(x + r0 * cb, y + r0 * sb, c, aIn);
        }
    }

    private void flush(float[] mvp) {
        if (batchN == 0) return;
        batchBuf.position(0);
        batchBuf.put(batch, 0, batchN).position(0);
        GLES30.glUseProgram(solidProg);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(solidProg, "m"), 1, false, mvp, 0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, solidVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, batchN * 4, batchBuf, GLES30.GL_STREAM_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 24, 0);
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, 24, 8);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, batchN / 6);
        GLES30.glDisableVertexAttribArray(0);
        GLES30.glDisableVertexAttribArray(1);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        batchN = 0;
    }

    private void drawInk(float[] mvp, float until, float alpha, float half) {
        GLES30.glUseProgram(inkProg);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(inkProg, "m"), 1, false, mvp, 0);
        GLES30.glUniform1f(GLES30.glGetUniformLocation(inkProg, "h"), half);
        GLES30.glUniform2f(GLES30.glGetUniformLocation(inkProg, "s"), vw, vh);
        GLES30.glUniform1f(GLES30.glGetUniformLocation(inkProg, "T"), until);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, inkVbo);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, inkIbo);
        for (int i = 0; i < 3; i++) GLES30.glEnableVertexAttribArray(i);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 20, 0);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 8);
        GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, 20, 16);
        int c = GLES30.glGetUniformLocation(inkProg, "c");
        for (int i = 0; i < passColor.length; i++) {
            if (passCount[i] == 0) continue;
            GLES30.glUniform4f(c, Color.red(passColor[i]) / 255f, Color.green(passColor[i]) / 255f, Color.blue(passColor[i]) / 255f, alpha);
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, passCount[i], GLES30.GL_UNSIGNED_INT, passFirst[i] * 4);
        }
        for (int i = 0; i < 3; i++) GLES30.glDisableVertexAttribArray(i);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0);
    }

    /** Index des Schritts, der zur Zeit t läuft. */
    private int stepAt(float t) {
        int a = 0, b = steps - 1;
        while (a < b) {
            int m = (a + b) >>> 1;
            if (tl[m * 4 + 2] < t) a = m + 1;
            else b = m;
        }
        return a;
    }

    private void drawScene() {
        float[] vp = new float[16], mvp = new float[16];
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFuncSeparate(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA, GLES30.GL_ONE, GLES30.GL_ONE);
        synchronized (lock) {
            int st = state;
            if (st == RIGHT && aLeft != null) {
                // Maßband vom linken Haken zum Zielkreuz
                float[] l = aLeft.getPose().getTranslation();
                double dx = ret[0] - l[0], dz = ret[2] - l[2], d = Math.hypot(dx, dz);
                float[] m = new float[16];
                Matrix.setIdentityM(m, 0);
                if (d < 0.02) {
                    dx = 1;
                    dz = 0;
                    d = 1;
                }
                m[0] = (float) (dx / d * 0.001);
                m[2] = (float) (dz / d * 0.001);
                m[5] = -0.001f;
                m[12] = l[0];
                m[13] = l[1];
                m[14] = l[2];
                Matrix.multiplyMM(mvp, 0, vp, 0, m, 0);
                if (retValid) dash(0, 0, d * 1000, (l[1] - ret[1]) * 1000, 6, 25, 0xFFFFFFFF, .95f);
                hook(0, 0);
                flush(mvp);
                return;
            }
            if (!wallReady) return;
            Matrix.multiplyMM(mvp, 0, vp, 0, wall, 0);
            if (st != VIEW) {
                dash(0, 0, anchorMm, 0, 5, 25, 0xFFFFFFFF, .85f);
                hook(0, 0);
                hook(anchorMm, 0);
                flush(mvp);
                return;
            }
            double rx = startX, ry = startY;
            int penColor = 0xFF6B7280;
            if (hasDesign && steps > 1) {
                // Linien liegen für die alte Platzierung vor; Unterschied per Matrix
                float k = (float) (width / width0);
                float[] d = new float[16], dm = new float[16];
                Matrix.setIdentityM(d, 0);
                Matrix.translateM(d, 0, (float) cx, (float) cy, 0);
                Matrix.rotateM(d, 0, (float) (rotation - rotation0), 0, 0, 1);
                Matrix.scaleM(d, 0, k, k, 1);
                Matrix.translateM(d, 0, (float) -cx0, (float) -cy0, 0);
                Matrix.multiplyMM(dm, 0, mvp, 0, d, 0);
                boolean end = time >= total - 0.01f;
                frame(end);
                flush(mvp);
                if (!end) drawInk(dm, 1e9f, .16f, penWidth / 2 / k);
                drawInk(dm, end ? 1e9f : time, .94f, penWidth / 2 / k);
                if (!end) {
                    int i = Math.max(1, stepAt(time));
                    float t0 = tl[i * 4 - 2], t1 = tl[i * 4 + 2];
                    float u = t1 > t0 ? Math.max(0, Math.min(1, (time - t0) / (t1 - t0))) : 1;
                    float x = tl[i * 4 - 4] + (tl[i * 4] - tl[i * 4 - 4]) * u, y = tl[i * 4 - 3] + (tl[i * 4 + 1] - tl[i * 4 - 3]) * u;
                    float[] o = new float[4];
                    Matrix.multiplyMV(o, 0, d, 0, new float[]{x, y, 0, 1}, 0);
                    rx = o[0];
                    ry = o[1];
                    int ps = (int) tl[i * 4 + 3];
                    if (ps >= 0 && ps < passColor.length) penColor = passColor[ps];
                    startMark(d);
                }
            }
            robot(rx, ry, penColor);
            hook(0, 0);
            hook(anchorMm, 0);
            flush(mvp);
        }
    }

    /** Rahmen ums Motiv, rot sobald er den sicheren Bereich verlässt. */
    private void frame(boolean quiet) {
        double a = Math.toRadians(rotation), c = Math.cos(a), s = Math.sin(a), hw = width / 2 + 12, hh = width * aspect / 2 + 12;
        double[] x = new double[4], y = new double[4];
        boolean out = false;
        for (int i = 0; i < 4; i++) {
            double u = (i == 0 || i == 3) ? -hw : hw, v = i < 2 ? -hh : hh;
            x[i] = cx + u * c - v * s;
            y[i] = cy + u * s + v * c;
            if (x[i] < side - 12 || x[i] > anchorMm - side + 12 || y[i] < top - 12 || y[i] > bottom + 12) out = true;
        }
        outside = out;
        int col = out ? 0xFFFF3B30 : 0xFFFFFFFF;
        float al = out ? .95f : quiet ? .35f : .5f;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            double lx = x[j] - x[i], ly = y[j] - y[i], l = Math.hypot(lx, ly), e = Math.min(l * .3, 60) / l;
            line(x[i], y[i], x[i] + lx * e, y[i] + ly * e, 4, col, al);
            line(x[j], y[j], x[j] - lx * e, y[j] - ly * e, 4, col, al);
        }
        if (out) {
            dash(side, top, anchorMm - side, top, 4, 20, 0xFFFFFFFF, .6f);
            dash(side, bottom, anchorMm - side, bottom, 4, 20, 0xFFFFFFFF, .6f);
            dash(side, top, side, bottom, 4, 20, 0xFFFFFFFF, .6f);
            dash(anchorMm - side, top, anchorMm - side, bottom, 4, 20, 0xFFFFFFFF, .6f);
        }
    }

    private void startMark(float[] d) {
        for (int i = 1; i < steps; i++) {
            if (tl[i * 4 + 3] < 0) continue;
            float[] o = new float[4];
            Matrix.multiplyMV(o, 0, d, 0, new float[]{tl[i * 4 - 4], tl[i * 4 - 3], 0, 1}, 0);
            disc(o[0], o[1], 13, 19, ACCENT, 1, 1);
            disc(o[0], o[1], 0, 5, ACCENT, 1, 1);
            return;
        }
    }

    private void hook(double x, double y) {
        disc(x, y, 0, 40, 0xFF000000, .35f, 0);
        disc(x, y, 14, 21, 0xFFFFFFFF, 1, 1);
        disc(x, y, 0, 9, ACCENT, 1, 1);
    }

    private void robot(double x, double y, int pen) {
        double w = gondola / 2;
        line(0, 0, x - w, y - w, 3, 0xFFF2EFE8, .95f);
        line(anchorMm, 0, x + w, y - w, 3, 0xFFF2EFE8, .95f);
        disc(x, y + 14, 60, 128, 0xFF000000, .38f, 0);
        disc(x, y, 34, 96, 0xFF171B21, .9f, .9f);
        disc(x, y, 92, 96, 0xFF58626E, 1, 1);
        disc(x, y, 27, 34, pen, 1, 1);
        disc(x, y, 0, 4, pen, 1, 1);
    }

    /** RGBA8 mit 4x Kantenglättung, sonst ohne. */
    private static class Chooser implements GLSurfaceView.EGLConfigChooser {
        @Override
        public EGLConfig chooseConfig(EGL10 egl, EGLDisplay d) {
            for (int samples : new int[]{4, 2, 0}) {
                int[] a = {EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_DEPTH_SIZE, 16,
                        0x3040 /* EGL_RENDERABLE_TYPE */, 0x40 /* ES3 */, EGL10.EGL_SAMPLE_BUFFERS, samples > 0 ? 1 : 0,
                        EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE};
                EGLConfig[] c = new EGLConfig[1];
                int[] n = new int[1];
                if (egl.eglChooseConfig(d, a, c, 1, n) && n[0] > 0) return c[0];
            }
            throw new IllegalStateException("Keine passende Grafikeinstellung");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        finishWith(false);
    }
}
