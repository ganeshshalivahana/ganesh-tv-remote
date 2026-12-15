package com.ganesh.tvremote;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.TimePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ganesh TV Remote v3 — premium phone remote for the paired Android TV.
 * Liquid-glass UI with living background + tilt parallax, theme packs,
 * tick sounds/haptics, circular D-pad, rotary volume dial, touchpad,
 * voice search, media transport keys, fetched TV app grid with real
 * icons, Share-to-TV, macros, sleep timer, scheduled actions,
 * Wake-on-LAN, multi-TV profiles and live TV preview.
 * Connection lifetime is handled by RemoteService.
 */
public final class MainActivity extends Activity {

    private static final int TXT = Color.WHITE;
    private static final int SUB = 0xFFA8B3BF;
    private static final int GLASS = 0x2BFFFFFF;
    private static final int GLASS_STROKE = 0x3DFFFFFF;
    private static final int GREEN = 0xFF35C26B;
    private static final int GREY = 0xFF95A5A6;

    private static final class Theme {
        final String name;
        final int[] grad;
        final int blobA, blobB, acc1, acc2;
        Theme(String n, int[] g, int bA, int bB, int a1, int a2) {
            name = n; grad = g; blobA = bA; blobB = bB; acc1 = a1; acc2 = a2;
        }
    }

    private static final Theme[] THEMES = {
            new Theme("Aurora", new int[]{0xFF0B1020, 0xFF1B1035, 0xFF0B1020}, 0xFF2E7CD6, 0xFF7B5CFF, 0xFF2E7CD6, 0xFF7B5CFF),
            new Theme("Sunset", new int[]{0xFF1A0E14, 0xFF3A1428, 0xFF120A10}, 0xFFFF7A45, 0xFFFFB347, 0xFFFF7A45, 0xFFFFB347),
            new Theme("Ocean", new int[]{0xFF04121E, 0xFF0B2A3A, 0xFF041018}, 0xFF00C2A8, 0xFF2E7CD6, 0xFF00C2A8, 0xFF2E7CD6),
            new Theme("Rose", new int[]{0xFF1A0E18, 0xFF33182E, 0xFF140A12}, 0xFFFF5C8A, 0xFFB45CFF, 0xFFFF5C8A, 0xFFB45CFF),
    };

    private Theme theme = THEMES[0];
    private AdbClient client;
    private TextView statusTv;
    private View statusDot;
    private EditText ipEt;
    private EditText portEt;
    private EditText textEt;
    private Button connectBtn;
    private android.widget.Switch autoSwitch;
    private boolean suppressAutoListener = false;
    private Button okBtn;
    private ImageView shotView;
    private LinearLayout dpadPanel;
    private TouchpadView touchpadView;
    private MousePadView mousePadView;
    private LinearLayout mousePanel;
    private Button dpadModeBtn;
    private Button touchModeBtn;
    private Button mouseModeBtn;
    private float mousePendDx = 0f;
    private float mousePendDy = 0f;

    private void flushMouseNow() {
        int dx = (int) mousePendDx;
        int dy = (int) mousePendDy;
        mousePendDx -= dx;
        mousePendDy -= dy;
        if (dx != 0 || dy != 0) client.mouseMove(dx, dy);
    }
    private LinearLayout appsGrid;
    private TextView appsStatusTv;
    private TextView sleepStatusTv;
    private TextView schedulesTv;
    private LinearLayout profilesRow;
    private View blob1, blob2;
    private boolean soundOn = true;

    private WifiManager.MulticastLock multicastLock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<NsdManager.DiscoveryListener> discoveries = new ArrayList<>();
    private SpeechRecognizer recognizer;
    private ToneGenerator toneGen;
    private long lastTickMs = 0;
    // Cached hot-path services/effects: getSystemService + effect/enum
    // allocation per key tick was pure main-thread churn.
    private float density = 1f;
    private Vibrator vibrator;
    private VibrationEffect tickEffect;
    private static final OvershootInterpolator OVER_22 = new OvershootInterpolator(2.2f);
    private static final OvershootInterpolator OVER_2 = new OvershootInterpolator(2f);
    private static final long[] TICK_PATTERN = {0, 10};
    // statusPoll dedupe: setText/setBackground every 2 s even when nothing
    // changed forced redundant measure/layout passes.
    private String lastStatusText = null;
    private int lastStatusColor = Integer.MIN_VALUE;
    private String lastConnectBtnText = null;
    private final java.util.concurrent.ExecutorService decodeExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private Bitmap lastShotBmp = null;
    private ValueAnimator okPulse;
    private boolean wasConnected = false;
    private boolean liveOn = false;
    private int tvW = 1280;
    private int tvH = 720;
    private String lastProfilesStr = "";
    private String lastSchedulesStr = "";
    private final Map<String, ImageView> appIconViews = new HashMap<>();
    private SensorManager sensorManager;
    private final SensorEventListener tiltListener = new SensorEventListener() {
        private float lastX, lastY;
        private long lastTiltMs = 0;
        @Override public void onSensorChanged(SensorEvent e) {
            if (blob1 == null || blob2 == null) return;
            float gx = e.values[0];
            float gy = e.values[1];
            float dx = Math.max(-1f, Math.min(1f, gx / 9.8f)) * dp(18);
            float dy = Math.max(-1f, Math.min(1f, gy / 9.8f)) * dp(14);
            if (Math.abs(dx - lastX) < 2.5f && Math.abs(dy - lastY) < 2.5f) return;
            long now = System.currentTimeMillis();
            if (now - lastTiltMs < 50) return; // 20 Hz: parallax is subtle; cheaper composites
            lastTiltMs = now;
            lastX = dx;
            lastY = dy;
            blob1.setTranslationX(dx);
            blob1.setTranslationY(dy * 0.6f);
            blob2.setTranslationX(-dx * 0.8f);
            blob2.setTranslationY(-dy * 0.5f);
        }
        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };

    private final Runnable sleepRunnable = () -> {
        sendKey(26);
        if (sleepStatusTv != null) sleepStatusTv.setText("Sleep timer: off");
        Toast.makeText(this, "TV turned off (sleep timer)", Toast.LENGTH_LONG).show();
    };
    private final java.util.concurrent.atomic.AtomicBoolean decodeBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Decodes a screencap PNG downsampled to the preview width (full-res
     *  1080p decode for a ~350dp view wasted ~90% of the pixels + GC). */
    private Bitmap decodeDownsampled(byte[] data) {
        try {
            int targetW = shotView != null ? shotView.getWidth() : 0;
            if (targetW <= 0) targetW = getResources().getDisplayMetrics().widthPixels;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= targetW && sample < 32) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Main-thread only: installs a new preview bitmap, recycles the old. */
    private void showShotBitmap(Bitmap bmp) {
        if (shotView != null) shotView.setImageBitmap(bmp);
        Bitmap old = lastShotBmp;
        lastShotBmp = bmp;
        if (old != null && old != bmp) {
            try { old.recycle(); } catch (Throwable ignored) { }
        }
    }

    private final Runnable liveLoop = new Runnable() {
        @Override public void run() {
            if (!liveOn) return;
            client.execAsync("exec:screencap -p", (data, err) -> {
                if (data != null && decodeBusy.compareAndSet(false, true)) {
                    // Single serialized decode worker; if a prior frame is
                    // still decoding, drop this one (preview is periodic).
                    decodeExec.execute(() -> {
                        try {
                            Bitmap bmp = decodeDownsampled(data);
                            if (bmp != null) main.post(() -> showShotBitmap(bmp));
                        } finally {
                            decodeBusy.set(false);
                        }
                    });
                }
                if (liveOn) main.postDelayed(this, 1800);
            });
        }
    };
    private final Runnable statusPoll = new Runnable() {
        @Override public void run() {
            String s = RemoteService.stateText;
            boolean conn = client.isConnected();
            if (s != null) {
                setStatus(s, conn ? GREEN : GREY);
                if (connectBtn != null) {
                    String bt = conn ? "Disconnect" : ((!RemoteService.autoEnabled || RemoteService.manualOff) ? "Connect" : "Connecting…");
                    if (!bt.equals(lastConnectBtnText)) {
                        lastConnectBtnText = bt;
                        connectBtn.setText(bt);
                    }
                }
            }
            if (autoSwitch != null && autoSwitch.isChecked() != RemoteService.autoEnabled) {
                suppressAutoListener = true;
                autoSwitch.setChecked(RemoteService.autoEnabled);
                suppressAutoListener = false;
            }
            if (conn && !wasConnected) {
                startOkPulse();
                buzz(new long[]{0, 18, 60, 18});
                playTick(2);
            }
            if (!conn && wasConnected) {
                stopOkPulse();
                buzz(new long[]{0, 120});
            }
            wasConnected = conn;
            refreshProfilesChipsIfChanged();
            refreshSchedulesTextIfChanged();
            main.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        SharedPreferences sp0 = getSharedPreferences("state", MODE_PRIVATE);
        int ti = sp0.getInt("theme_idx", 0);
        theme = THEMES[Math.max(0, Math.min(THEMES.length - 1, ti))];
        soundOn = sp0.getBoolean("sound_on", true);
        RemoteService.start(this);
        client = RemoteService.client(this);
        buildUi();
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        ipEt.setText(sp.getString("tv_ip", ""));
        portEt.setText(sp.getString("tv_port", "5555"));
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 77);
        }
        main.post(statusPoll);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        handleShareIntent(getIntent());
        if (client.isConnected()) fetchModel();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (liveOn) main.post(liveLoop);
        try {
            if (sensorManager != null) {
                sensorManager.registerListener(tiltListener,
                        sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY),
                        SensorManager.SENSOR_DELAY_GAME);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(liveLoop);
        try {
            if (sensorManager != null) sensorManager.unregisterListener(tiltListener);
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        main.removeCallbacks(statusPoll);
        main.removeCallbacks(liveLoop);
        main.removeCallbacks(sleepRunnable);
        try { decodeExec.shutdownNow(); } catch (Throwable ignored) { }
        try { iconExec.shutdownNow(); } catch (Throwable ignored) { }
        if (lastShotBmp != null) {
            try { lastShotBmp.recycle(); } catch (Throwable ignored) { }
            lastShotBmp = null;
        }
        stopOkPulse();
        try { if (recognizer != null) recognizer.destroy(); } catch (Throwable ignored) { }
        try { if (toneGen != null) toneGen.release(); } catch (Throwable ignored) { }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ share-to-TV

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String type = intent.getType() != null ? intent.getType() : "";
            if (type.startsWith("text/")) {
                String txt = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (txt != null && !txt.isEmpty()) {
                    if (textEt != null) textEt.setText(txt);
                    main.postDelayed(() -> {
                        if (client.isConnected()) sendText(txt);
                        else Toast.makeText(this, "TV not connected yet — it will auto-connect, then resend", Toast.LENGTH_LONG).show();
                    }, 1800);
                }
            } else if (type.startsWith("image/")) {
                Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (uri != null) shareImage(uri);
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null && !uris.isEmpty()) shareImage(uris.get(0));
        }
    }

    private void shareImage(Uri uri) {
        new Thread(() -> {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) return;
                File tmp = new File(getCacheDir(), "shared-" + System.currentTimeMillis() + ".img");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[32768];
                    int r;
                    while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                }
                in.close();
                String remote = "/sdcard/Download/ganesh-shared-" + System.currentTimeMillis() + ".jpg";
                client.pushFileSync(tmp, remote);
                client.shellAsync("am start -a android.intent.action.VIEW -d file://" + remote + " -t image/*",
                        (ok, m) -> main.post(() -> Toast.makeText(this,
                                ok ? "Photo sent to TV" : "Photo send failed: " + m, Toast.LENGTH_LONG).show()));
            } catch (Throwable t) {
                main.post(() -> Toast.makeText(this, "Photo send failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "share-image").start();
    }

    // ------------------------------------------------------------------ helpers

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    private GradientDrawable roundedFill(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable glassBg(int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(GLASS);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), GLASS_STROKE);
        return g;
    }

    private GradientDrawable accentBg(int radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{theme.acc1, theme.acc2});
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable circleBg(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    /** Soft-edged filled circle rasterised once (see blob comment in buildUi). */
    private Drawable blurredCircle(int color, int sizePx) {
        try {
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(color);
            p.setMaskFilter(new BlurMaskFilter(dp(24), BlurMaskFilter.Blur.NORMAL));
            float r = Math.max(1f, sizePx / 2f - dp(26));
            new Canvas(bmp).drawCircle(sizePx / 2f, sizePx / 2f, r, p);
            // Background fills the view's fixed bounds, so bitmap density
            // scaling cannot distort it (square bitmap -> square view).
            return new BitmapDrawable(getResources(), bmp);
        } catch (Throwable t) {
            return circleBg(color);
        }
    }

    private Vibrator vibrator() {
        Vibrator v = vibrator;
        if (v == null) {
            try { vibrator = v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE); }
            catch (Throwable ignored) { }
        }
        return v;
    }

    private void buzz(long[] pattern) {
        try {
            Vibrator v = vibrator();
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    v.vibrate(pattern, -1);
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Hot-path tick: cached service + cached one-shot effect, no allocs. */
    private void buzzTick() {
        try {
            Vibrator v = vibrator();
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                VibrationEffect fx = tickEffect;
                if (fx == null) {
                    tickEffect = fx = VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE);
                }
                v.vibrate(fx);
            } else {
                v.vibrate(TICK_PATTERN, -1);
            }
        } catch (Throwable ignored) { }
    }

    private void playTick(int kind) {
        if (!soundOn) return;
        try {
            if (toneGen == null) {
                toneGen = new ToneGenerator(AudioManager.STREAM_MUSIC, 55);
            }
            toneGen.startTone(kind == 2 ? ToneGenerator.TONE_PROP_ACK : ToneGenerator.TONE_PROP_BEEP, 40);
        } catch (Throwable ignored) { }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        if (now - lastTickMs < 45) return;
        lastTickMs = now;
        buzzTick();
        playTick(1);
    }

    private void sendKey(int code) {
        // Dispatch first: tick sound/haptics must never delay the key.
        RemoteService.dispatchKey(this, code);
        tick();
    }

    private void pressAnim(View v) {
        v.setOnTouchListener((view, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).start();
            } else if (ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(220)
                        .setInterpolator(OVER_22).start();
            }
            return false;
        });
    }

    private Button btn(String text, int sp, int bgColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(sp);
        b.setTextColor(TXT);
        b.setAllCaps(false);
        b.setBackground(roundedFill(bgColor, 16));
        b.setMinHeight(dp(54));
        b.setFocusable(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        pressAnim(b);
        return b;
    }

    private Button glassBtn(String text, int sp) {
        return btn(text, sp, GLASS);
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return l;
    }

    private LinearLayout panel(String title) {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackground(glassBg(22));
        p.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        p.setLayoutParams(lp);
        if (title != null) {
            TextView h = label(title.toUpperCase(Locale.US), 12, SUB);
            h.setLetterSpacing(0.18f);
            p.addView(h);
        }
        return p;
    }

    private TextView label(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(dp(4), dp(6), dp(4), dp(4));
        return t;
    }

    private View spacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        return v;
    }

    private void repeatOnHold(View v, Runnable action) {
        final Runnable[] repeater = new Runnable[1];
        v.setOnTouchListener((view, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(70).start();
                action.run();
                repeater[0] = new Runnable() {
                    @Override public void run() {
                        action.run();
                        main.postDelayed(this, 120);
                    }
                };
                main.postDelayed(repeater[0], 400);
                return true;
            } else if (ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(OVER_2).start();
                if (repeater[0] != null) main.removeCallbacks(repeater[0]);
                return true;
            }
            return false;
        });
    }

    private void startOkPulse() {
        if (okBtn == null || (okPulse != null && okPulse.isRunning())) return;
        okPulse = ValueAnimator.ofFloat(1f, 1.06f);
        okPulse.setDuration(900);
        // Finite pulse (was INFINITE: forced a full-screen composite
        // every frame forever, ~15 ms GPU/frame at idle).
        okPulse.setRepeatCount(5);
        okPulse.setRepeatMode(ValueAnimator.REVERSE);
        okPulse.addUpdateListener(a -> {
            float s = (Float) a.getAnimatedValue();
            if (okBtn != null) { okBtn.setScaleX(s); okBtn.setScaleY(s); }
        });
        okPulse.start();
    }

    private void stopOkPulse() {
        try {
            if (okPulse != null && okPulse.isRunning()) okPulse.cancel();
            if (okBtn != null) { okBtn.setScaleX(1f); okBtn.setScaleY(1f); }
        } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------------ UI build

    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);

        View bg = new View(this);
        GradientDrawable grad = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, theme.grad);
        bg.setBackground(grad);
        frame.addView(bg, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        blob1 = new View(this);
        blob2 = new View(this);
        // Pre-blurred bitmaps (one-time software raster) instead of a live
        // RenderEffect blur: the GPU re-blurred these layers on every
        // scroll/tilt composite (~15 ms/frame on low-end GPUs, the main
        // cause of scroll jank). Static bitmaps composite for free and
        // look identical on every API level (pre-31 previously got hard
        // circles).
        blob1.setBackground(blurredCircle(theme.blobA, dp(240)));
        blob2.setBackground(blurredCircle(theme.blobB, dp(260)));
        blob1.setAlpha(0.35f);
        blob2.setAlpha(0.30f);
        FrameLayout.LayoutParams lp1 = new FrameLayout.LayoutParams(dp(240), dp(240));
        lp1.gravity = Gravity.TOP | Gravity.END;
        lp1.setMargins(0, dp(-60), dp(-70), 0);
        blob1.setLayoutParams(lp1);
        frame.addView(blob1);
        FrameLayout.LayoutParams lp2 = new FrameLayout.LayoutParams(dp(260), dp(260));
        lp2.gravity = Gravity.BOTTOM | Gravity.START;
        lp2.setMargins(dp(-80), 0, 0, dp(-60));
        blob2.setLayoutParams(lp2);
        frame.addView(blob2);
        // Blobs are static (alpha set above): animating alpha on
        // 70px-blurred views forced a GPU re-blur every frame (~15 ms),
        // saturating the GPU even at idle. Tilt parallax still moves them.

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(16), dp(14), dp(24));
        scroll.addView(root);
        frame.addView(scroll);

        TextView title = label("Ganesh TV Remote", 26, TXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        // ---- connection panel
        LinearLayout connPanel = panel("Connection");
        LinearLayout statusRow = row();
        statusDot = new View(this);
        statusDot.setBackground(circleBg(GREY));
        statusDot.setLayoutParams(new LinearLayout.LayoutParams(dp(10), dp(10)));
        LinearLayout.LayoutParams dotLp = (LinearLayout.LayoutParams) statusDot.getLayoutParams();
        dotLp.gravity = Gravity.CENTER_VERTICAL;
        dotLp.setMargins(dp(6), 0, dp(8), 0);
        statusRow.addView(statusDot);
        statusTv = label("Not connected", 15, SUB);
        statusRow.addView(statusTv);
        connPanel.addView(statusRow);

        LinearLayout autoRow = row();
        TextView autoLabel = label("Auto-connect", 15, TXT);
        autoRow.addView(autoLabel);
        autoSwitch = new android.widget.Switch(this);
        autoSwitch.setTextOn("ON");
        autoSwitch.setTextOff("OFF");
        autoSwitch.setChecked(getSharedPreferences("state", MODE_PRIVATE)
                .getBoolean("auto_connect_enabled", true));
        autoSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (suppressAutoListener) return;
            tick();
            RemoteService.setAutoEnabled(this, checked);
            if (checked) {
                Toast.makeText(this, "Auto-connect ON \u2014 searching for TV\u2026", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Auto-connect OFF \u2014 remote will not search or connect", Toast.LENGTH_LONG).show();
            }
        });
        autoRow.addView(autoSwitch);
        connPanel.addView(autoRow);

        // ---- TV brand / protocol selector
        String curType = getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb");
        HorizontalScrollView brandScroll = new HorizontalScrollView(this);
        LinearLayout brandRow = row();
        brandRow.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        String[][] brands = {{"adb", "Android TV"}, {"roku", "Roku"}, {"samsung", "Samsung"}, {"lg", "LG webOS"}, {"sony", "Sony"}};
        for (String[] binfo : brands) {
            final String btype = binfo[0];
            Button chip = glassBtn(binfo[1], 13);
            if (btype.equals(curType)) chip.setBackground(accentBg(20));
            chip.setOnClickListener(v -> {
                tick();
                RemoteService.setBackendType(MainActivity.this, btype);
                portEt.setText(String.valueOf(RemoteService.defaultPort(btype)));
                recreate();
            });
            brandRow.addView(chip);
        }
        brandScroll.addView(brandRow);
        connPanel.addView(brandScroll);



        profilesRow = row();
        connPanel.addView(profilesRow);

        LinearLayout connRow = row();
        ipEt = new EditText(this);
        ipEt.setHint("TV IP (e.g. 192.168.x.x)");
        ipEt.setTextColor(TXT);
        ipEt.setHintTextColor(SUB);
        ipEt.setSingleLine(true);
        ipEt.setInputType(InputType.TYPE_CLASS_TEXT);
        ipEt.setBackground(glassBg(12));
        ipEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f);
        ipLp.setMargins(dp(4), dp(6), dp(4), dp(6));
        ipEt.setLayoutParams(ipLp);
        connRow.addView(ipEt);
        portEt = new EditText(this);
        portEt.setHint("5555");
        portEt.setTextColor(TXT);
        portEt.setHintTextColor(SUB);
        portEt.setSingleLine(true);
        portEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEt.setBackground(glassBg(12));
        portEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
        portLp.setMargins(dp(4), dp(6), dp(4), dp(6));
        portEt.setLayoutParams(portLp);
        connRow.addView(portEt);
        connPanel.addView(connRow);

        LinearLayout connBtns = row();
        Button discoverBtn = glassBtn("Discover TV", 15);
        discoverBtn.setOnClickListener(v -> { tick(); discover(); });
        connBtns.addView(discoverBtn);
        connectBtn = btn("Connect", 15, ACCENT_FALLBACK);
        connectBtn.setBackground(accentBg(16));
        connectBtn.setOnClickListener(v -> { tick(); toggleConnect(); });
        connBtns.addView(connectBtn);
        connPanel.addView(connBtns);
        // Sony PSK row (visible only for Sony)
        LinearLayout pskRow = row();
        pskRow.setVisibility("sony".equals(curType) ? View.VISIBLE : View.GONE);
        EditText pskEt = new EditText(this);
        pskEt.setHint("Sony PSK (set on TV)");
        pskEt.setTextColor(TXT);
        pskEt.setHintTextColor(SUB);
        pskEt.setSingleLine(true);
        pskEt.setText(getSharedPreferences("state", MODE_PRIVATE).getString("sony_psk", ""));
        pskEt.setBackground(glassBg(12));
        pskEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams pskLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
        pskLp.setMargins(dp(4), dp(6), dp(4), dp(6));
        pskEt.setLayoutParams(pskLp);
        pskRow.addView(pskEt);
        Button pskBtn = glassBtn("Save PSK", 14);
        pskBtn.setOnClickListener(v -> {
            tick();
            getSharedPreferences("state", MODE_PRIVATE).edit()
                    .putString("sony_psk", pskEt.getText().toString().trim()).apply();
            RemoteService.setBackendType(MainActivity.this, "sony");
            Toast.makeText(this, "Sony PSK saved — reconnecting", Toast.LENGTH_SHORT).show();
        });
        pskRow.addView(pskBtn);
        connPanel.addView(pskRow);

        // LG PIN row (visible only for LG)
        LinearLayout pinRow = row();
        pinRow.setVisibility("lg".equals(curType) ? View.VISIBLE : View.GONE);
        EditText pinEt = new EditText(this);
        pinEt.setHint("LG PIN shown on TV");
        pinEt.setTextColor(TXT);
        pinEt.setHintTextColor(SUB);
        pinEt.setSingleLine(true);
        pinEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinEt.setBackground(glassBg(12));
        pinEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
        pinLp.setMargins(dp(4), dp(6), dp(4), dp(6));
        pinEt.setLayoutParams(pinLp);
        pinRow.addView(pinEt);
        Button pinBtn = glassBtn("Send PIN", 14);
        pinBtn.setOnClickListener(v -> {
            tick();
            String pin = pinEt.getText().toString().trim();
            if (pin.isEmpty()) {
                Toast.makeText(this, "Enter the PIN shown on the TV first", Toast.LENGTH_LONG).show();
                return;
            }
            RemoteService.submitLgPin(this, pin);
            Toast.makeText(this, "PIN sent — tap ALLOW on the TV if asked", Toast.LENGTH_LONG).show();
        });
        pinRow.addView(pinBtn);
        connPanel.addView(pinRow);

        LinearLayout themeRow = row();
        themeRow.addView(label("Theme", 13, SUB));
        for (int i = 0; i < THEMES.length; i++) {
            final int idx = i;
            Button dot = new Button(this);
            dot.setText(THEMES[i].name.substring(0, 1));
            dot.setTextSize(13);
            dot.setTextColor(TXT);
            dot.setBackground(circleBg(THEMES[i].acc1));
            dot.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
            LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dot.getLayoutParams();
            dlp.setMargins(dp(5), dp(4), dp(5), dp(4));
            dot.setOnClickListener(v -> {
                tick();
                getSharedPreferences("state", MODE_PRIVATE).edit().putInt("theme_idx", idx).apply();
                recreate();
            });
            themeRow.addView(dot);
        }
        final Button soundBtn = glassBtn(soundOn ? "Sound: On" : "Sound: Off", 13);
        soundBtn.setOnClickListener(v -> {
            soundOn = !soundOn;
            getSharedPreferences("state", MODE_PRIVATE).edit().putBoolean("sound_on", soundOn).apply();
            soundBtn.setText(soundOn ? "Sound: On" : "Sound: Off");
            if (soundOn) tick();
        });
        themeRow.addView(soundBtn);
        connPanel.addView(themeRow);
        Button battBtn = glassBtn("🔋 Battery unrestricted (keep-alive)", 13);
        battBtn.setBackground(glassBg(16));
        LinearLayout.LayoutParams battLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        battLp.setMargins(0, dp(8), 0, dp(8));
        battBtn.setLayoutParams(battLp);
        battBtn.setOnClickListener(v -> requestBatteryExemption());
        connPanel.addView(battBtn);
        connPanel.addView(label("Auto-connects on launch once paired (Always allow).", 12, SUB));
        root.addView(connPanel);

        // ---- power panel
        LinearLayout powerPanel = panel("Power");
        LinearLayout powerRow = row();
        Button powerBtn = btn("⏻ Power", 16, RED_FALLBACK);
        powerBtn.setOnClickListener(v -> sendKey(26));
        powerRow.addView(powerBtn);
        Button wakeBtn = glassBtn("Wake", 16);
        wakeBtn.setOnClickListener(v -> sendKey(224));
        powerRow.addView(wakeBtn);
        Button wolBtn = glassBtn("Wake LAN", 16);
        wolBtn.setOnClickListener(v -> sendWol());
        powerRow.addView(wolBtn);
        powerPanel.addView(powerRow);
        root.addView(powerPanel);

        // ---- navigation panel (dpad / touchpad + transport)
        LinearLayout navPanel = panel("Navigation");
        LinearLayout modeRow = row();
        dpadModeBtn = btn("D-Pad", 14, ACCENT_FALLBACK);
        dpadModeBtn.setBackground(accentBg(16));
        dpadModeBtn.setOnClickListener(v -> setNavMode(0));
        modeRow.addView(dpadModeBtn);
        touchModeBtn = glassBtn("Touchpad", 14);
        touchModeBtn.setOnClickListener(v -> setNavMode(1));
        modeRow.addView(touchModeBtn);
        mouseModeBtn = glassBtn("Mouse", 14);
        mouseModeBtn.setOnClickListener(v -> setNavMode(2));
        modeRow.addView(mouseModeBtn);
        navPanel.addView(modeRow);

        Button micBtn = btn("🎤 Google Mic — search on TV", 15, ACCENT_FALLBACK);
        micBtn.setBackground(accentBg(16));
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        micLp.setMargins(0, dp(8), 0, 0);
        micBtn.setLayoutParams(micLp);
        micBtn.setOnClickListener(v -> startVoice());
        navPanel.addView(micBtn);

        dpadPanel = new LinearLayout(this);
        dpadPanel.setOrientation(LinearLayout.VERTICAL);
        dpadPanel.setBackground(glassBg(20));
        dpadPanel.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams dpadLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dpadLp.setMargins(0, dp(8), 0, dp(8));
        dpadPanel.setLayoutParams(dpadLp);

        LinearLayout r1 = row();
        r1.addView(spacer());
        Button up = circleBtn("▲");
        repeatOnHold(up, () -> sendKey(19));
        r1.addView(up);
        r1.addView(spacer());
        dpadPanel.addView(r1);

        LinearLayout r2 = row();
        Button left = circleBtn("◀");
        repeatOnHold(left, () -> sendKey(21));
        r2.addView(left);
        okBtn = circleBtn("OK");
        okBtn.setTextSize(21);
        okBtn.setBackground(accentBg(60));
        okBtn.setElevation(dp(6));
        okBtn.setOnClickListener(v -> sendKey(23));
        r2.addView(okBtn);
        Button right = circleBtn("▶");
        repeatOnHold(right, () -> sendKey(22));
        r2.addView(right);
        dpadPanel.addView(r2);

        LinearLayout r3 = row();
        r3.addView(spacer());
        Button down = circleBtn("▼");
        repeatOnHold(down, () -> sendKey(20));
        r3.addView(down);
        r3.addView(spacer());
        dpadPanel.addView(r3);
        navPanel.addView(dpadPanel);

        touchpadView = new TouchpadView(this);
        touchpadView.setBackground(glassBg(20));
        LinearLayout.LayoutParams touchLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220));
        touchLp.setMargins(0, dp(8), 0, dp(8));
        touchpadView.setLayoutParams(touchLp);
        touchpadView.setVisibility(View.GONE);
        touchpadView.setListener(new TouchpadView.Listener() {
            @Override public void onTap(float nx, float ny) {
                tick();
                int x = Math.round(nx * (tvW - 1));
                int y = Math.round(ny * (tvH - 1));
                // Persistent-shell queue: no head-of-line blocking behind
                // screencap/exec work on the single async executor.
                client.sendLine("input tap " + x + " " + y);
            }
            @Override public void onSwipe(float x1, float y1, float x2, float y2, int durationMs) {
                tick();
                if (client.isFastKeysReady()) {
                    // Fast path: D-pad steps through the daemon (instant)
                    // instead of a ~1 s JVM `input swipe` fork per gesture.
                    swipeToDpad(x1, y1, x2, y2);
                } else {
                    client.sendLine("input swipe " + Math.round(x1 * (tvW - 1)) + " " + Math.round(y1 * (tvH - 1))
                            + " " + Math.round(x2 * (tvW - 1)) + " " + Math.round(y2 * (tvH - 1)) + " " + durationMs);
                }
            }
        });
        navPanel.addView(touchpadView);

        mousePanel = new LinearLayout(this);
        mousePanel.setOrientation(LinearLayout.VERTICAL);
        mousePanel.setBackground(glassBg(20));
        mousePanel.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams mouseLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mouseLp.setMargins(0, dp(8), 0, dp(8));
        mousePanel.setLayoutParams(mouseLp);
        mousePadView = new MousePadView(this);
        mousePadView.setBackground(glassBg(12));
        LinearLayout.LayoutParams mpLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220));
        mousePadView.setLayoutParams(mpLp);
        mousePadView.setListener(new MousePadView.Listener() {
            @Override public void onMouseMove(float dxPx, float dyPx) {
                if (!client.isMouseReady()) return;
                mousePendDx += dxPx * 0.9f;
                mousePendDy += dyPx * 0.9f;
                // Flush straight into the shell writer queue (it drains
                // queued lines into single packets, which is the right
                // coalescing point). The old 10 ms Handler delay added
                // visible cursor latency to every move event. Fractional
                // remainders stay in mousePend* for slow drags.
                flushMouseNow();
            }
            @Override public void onTap(float nx, float ny, boolean longPress) {
                tick();
                if (client.isMouseReady()) {
                    flushMouseNow();
                    client.mouseClick(longPress);
                } else if (longPress) {
                    sendKey(4); // right-click ~ Back
                } else {
                    int x = Math.round(nx * (tvW - 1));
                    int y = Math.round(ny * (tvH - 1));
                    client.sendLine("input tap " + x + " " + y);
                }
            }
            @Override public void onDragEnd(float nx1, float ny1, float nx2, float ny2) {
                if (client.isMouseReady()) {
                    flushMouseNow();
                } else {
                    swipeToDpad(nx1, ny1, nx2, ny2);
                }
            }
        });
        mousePanel.addView(mousePadView);
        LinearLayout clickRow = row();
        Button leftClickBtn = glassBtn("Left Click", 14);
        leftClickBtn.setOnClickListener(v -> { tick(); if (client.isMouseReady()) client.mouseClick(false); else sendKey(23); });
        clickRow.addView(leftClickBtn);
        Button rightClickBtn = glassBtn("Right Click", 14);
        rightClickBtn.setOnClickListener(v -> { tick(); if (client.isMouseReady()) client.mouseClick(true); else sendKey(4); });
        clickRow.addView(rightClickBtn);
        Button wheelUpBtn = glassBtn("Scroll ▲", 14);
        wheelUpBtn.setOnClickListener(v -> { tick(); if (client.isMouseReady()) client.mouseWheel(3); else sendKey(19); });
        clickRow.addView(wheelUpBtn);
        Button wheelDownBtn = glassBtn("Scroll ▼", 14);
        wheelDownBtn.setOnClickListener(v -> { tick(); if (client.isMouseReady()) client.mouseWheel(-3); else sendKey(20); });
        clickRow.addView(wheelDownBtn);
        mousePanel.addView(clickRow);
        mousePanel.setVisibility(View.GONE);
        navPanel.addView(mousePanel);

        LinearLayout navRow = row();
        Button back = glassBtn("Back", 16);
        back.setOnClickListener(v -> sendKey(4));
        navRow.addView(back);
        Button home = glassBtn("Home", 16);
        home.setOnClickListener(v -> sendKey(3));
        navRow.addView(home);
        Button menu = glassBtn("Menu", 16);
        menu.setOnClickListener(v -> sendKey(82));
        navRow.addView(menu);
        navPanel.addView(navRow);

        // media transport row
        LinearLayout tRow1 = row();
        tRow1.addView(transportBtn("⏮ Prev", 88));
        tRow1.addView(transportBtn("▶❚❚ Play/Pause", 85));
        tRow1.addView(transportBtn("Next ⏭", 87));
        tRow1.addView(transportBtn("⏹ Stop", 86));
        navPanel.addView(tRow1);
        LinearLayout tRow2 = row();
        tRow2.addView(transportBtn("⏪ Rew", 89));
        tRow2.addView(transportBtn("⏩ FF", 90));
        tRow2.addView(transportBtn("CH−", 167));
        tRow2.addView(transportBtn("CH+", 166));
        tRow2.addView(transportBtn("Guide", 172));
        navPanel.addView(tRow2);
        root.addView(navPanel);

        // ---- volume panel (rotary dial + buttons)
        LinearLayout volPanel = panel("Volume");
        VolumeDialView dial = new VolumeDialView(this);
        dial.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)));
        dial.setListener(new VolumeDialView.Listener() {
            @Override public void onVolumeStep(int dir) {
                sendKey(dir > 0 ? 24 : 25);
            }
            @Override public void onMuteTap() {
                sendKey(164);
            }
        });
        volPanel.addView(dial);
        LinearLayout volRow = row();
        Button volDown = glassBtn("Vol −", 16);
        repeatOnHold(volDown, () -> sendKey(25));
        volRow.addView(volDown);
        Button mute = glassBtn("Mute", 15);
        mute.setOnClickListener(v -> sendKey(164));
        volRow.addView(mute);
        Button volUp = glassBtn("Vol +", 16);
        repeatOnHold(volUp, () -> sendKey(24));
        volRow.addView(volUp);
        volPanel.addView(volRow);
        root.addView(volPanel);

        // ---- numbers panel
        LinearLayout numPanel = panel("Numbers");
        int[][] digits = {{1, 2, 3, 4, 5}, {6, 7, 8, 9, 0}};
        for (int[] r : digits) {
            LinearLayout numRow = row();
            for (int d : r) {
                Button b = glassBtn(String.valueOf(d), 16);
                final int code = d == 0 ? 7 : d + 7;
                b.setOnClickListener(v -> sendKey(code));
                numRow.addView(b);
            }
            numPanel.addView(numRow);
        }
        root.addView(numPanel);

        // ---- text + voice panel
        LinearLayout textPanel = panel("Type / Voice on TV");
        LinearLayout textRow = row();
        textEt = new EditText(this);
        textEt.setHint("Search text…");
        textEt.setTextColor(TXT);
        textEt.setHintTextColor(SUB);
        textEt.setSingleLine(true);
        textEt.setImeOptions(EditorInfo.IME_ACTION_SEND);
        textEt.setBackground(glassBg(12));
        textEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f);
        textLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        textEt.setLayoutParams(textLp);
        textRow.addView(textEt);
        Button sendBtn = btn("Send", 15, ACCENT_FALLBACK);
        sendBtn.setBackground(accentBg(16));
        sendBtn.setOnClickListener(v -> sendText(textEt.getText().toString()));
        textRow.addView(sendBtn);
        textPanel.addView(textRow);
        LinearLayout voiceRow = row();
        Button voiceBtn = glassBtn("🎤 Google Mic", 15);
        voiceBtn.setOnClickListener(v -> startVoice());
        voiceRow.addView(voiceBtn);
        Button enterBtn = glassBtn("Enter ↵", 15);
        enterBtn.setOnClickListener(v -> sendKey(66));
        voiceRow.addView(enterBtn);
        textPanel.addView(voiceRow);
        root.addView(textPanel);

        // ---- apps panel
        LinearLayout appsPanel = panel("Apps on TV");
        appsStatusTv = label("Tap refresh to load TV apps. Long-press a tile to favourite it.", 13, SUB);
        appsPanel.addView(appsStatusTv);
        LinearLayout apps1 = row();
        apps1.addView(shortcut("YouTube", "com.google.android.youtube.tv", "android.intent.category.LEANBACK_LAUNCHER"));
        apps1.addView(shortcut("JioHotstar", "in.startv.hotstar", "android.intent.category.LEANBACK_LAUNCHER"));
        apps1.addView(shortcut("Netflix", "com.netflix.mediaclient", "android.intent.category.LEANBACK_LAUNCHER"));
        appsPanel.addView(apps1);
        LinearLayout apps2 = row();
        apps2.addView(shortcut("Pioneer TV", "com.onnet.systems.iptv.pioneer", "android.intent.category.LEANBACK_LAUNCHER"));
        apps2.addView(shortcut("tvOS Launcher", "com.techgenius.tvoslauncher", "android.intent.category.LEANBACK_LAUNCHER"));
        apps2.addView(shortcut("Stock Home", "com.gathin.tvhome", "android.intent.category.HOME"));
        appsPanel.addView(apps2);
        LinearLayout apps3 = row();
        Button settingsBtn = glassBtn("TV Settings", 15);
        settingsBtn.setOnClickListener(v -> { tick(); client.shellAsync("am start -a android.settings.SETTINGS", (ok, m) -> { }); });
        apps3.addView(settingsBtn);
        Button refreshBtn = glassBtn("Refresh app list", 15);
        refreshBtn.setOnClickListener(v -> { tick(); refreshApps(); });
        apps3.addView(refreshBtn);
        appsPanel.addView(apps3);
        appsGrid = new LinearLayout(this);
        appsGrid.setOrientation(LinearLayout.VERTICAL);
        appsPanel.addView(appsGrid);
        root.addView(appsPanel);

        // ---- macros panel
        LinearLayout macroPanel = panel("Macros");
        LinearLayout macroRow = row();
        Button mYt = glassBtn("▶ YouTube", 14);
        mYt.setOnClickListener(v -> { tick(); RemoteService.dispatchLaunch(this, "com.google.android.youtube.tv", "android.intent.category.LEANBACK_LAUNCHER"); });
        macroRow.addView(mYt);
        Button mCricket = glassBtn("🏏 Cricket", 14);
        mCricket.setOnClickListener(v -> {
            tick();
            RemoteService.dispatchLaunch(this, "in.startv.hotstar", "android.intent.category.LEANBACK_LAUNCHER");
            main.postDelayed(() -> sendKey(24), 1800);
            main.postDelayed(() -> sendKey(24), 2150);
            main.postDelayed(() -> sendKey(24), 2500);
        });
        macroRow.addView(mCricket);
        Button mNight = glassBtn("🌙 Good night", 14);
        mNight.setOnClickListener(v -> {
            tick();
            sendKey(3);
            main.postDelayed(() -> sendKey(26), 900);
        });
        macroRow.addView(mNight);
        macroPanel.addView(macroRow);
        root.addView(macroPanel);

        // ---- sleep timer panel
        LinearLayout sleepPanel = panel("Sleep timer");
        sleepStatusTv = label("Sleep timer: off", 14, SUB);
        sleepPanel.addView(sleepStatusTv);
        LinearLayout sleepRow = row();
        for (int mins : new int[]{15, 30, 60}) {
            Button b = glassBtn(mins + " min", 15);
            b.setOnClickListener(v -> setSleepTimer(mins));
            sleepRow.addView(b);
        }
        Button sleepOff = glassBtn("Off", 15);
        sleepOff.setOnClickListener(v -> setSleepTimer(0));
        sleepRow.addView(sleepOff);
        sleepPanel.addView(sleepRow);
        root.addView(sleepPanel);

        // ---- scheduled actions panel
        LinearLayout schedPanel = panel("Scheduled actions");
        schedulesTv = label("No schedules.", 13, SUB);
        schedPanel.addView(schedulesTv);
        LinearLayout schedRow = row();
        Button sNight = glassBtn("23:00 Good night", 13);
        sNight.setOnClickListener(v -> toggleSchedule("23:00|goodnight"));
        schedRow.addView(sNight);
        Button sTube = glassBtn("09:00 YouTube", 13);
        sTube.setOnClickListener(v -> toggleSchedule("09:00|youtube"));
        schedRow.addView(sTube);
        schedPanel.addView(schedRow);
        LinearLayout schedRow2 = row();
        Button sAdd = glassBtn("+ Custom time…", 13);
        sAdd.setOnClickListener(v -> addCustomSchedule());
        schedRow2.addView(sAdd);
        Button sClear = glassBtn("Clear all", 13);
        sClear.setOnClickListener(v -> {
            tick();
            getSharedPreferences("state", MODE_PRIVATE).edit().remove("schedules").apply();
            refreshSchedulesTextIfChanged(true);
        });
        schedRow2.addView(sClear);
        schedPanel.addView(schedRow2);
        root.addView(schedPanel);

        // ---- live preview panel
        LinearLayout prevPanel = panel("TV screen");
        LinearLayout prevRow = row();
        final Button liveBtn = glassBtn("Live preview: Off", 15);
        liveBtn.setOnClickListener(v -> {
            if (!"adb".equals(getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb"))) {
                Toast.makeText(this, "Live preview needs Android TV (ADB)", Toast.LENGTH_LONG).show();
                return;
            }
            liveOn = !liveOn;
            liveBtn.setText(liveOn ? "Live preview: On" : "Live preview: Off");
            if (liveOn) {
                main.post(liveLoop);
            } else {
                main.removeCallbacks(liveLoop);
            }
        });
        prevRow.addView(liveBtn);
        Button shotBtn = glassBtn("Screenshot", 15);
        shotBtn.setOnClickListener(v -> screenshot());
        prevRow.addView(shotBtn);
        Button recBtn = glassBtn("Record 10s", 15);
        recBtn.setOnClickListener(v -> recordTv());
        prevRow.addView(recBtn);
        prevPanel.addView(prevRow);
        shotView = new ImageView(this);
        shotView.setBackground(glassBg(12));
        shotView.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190)));
        shotView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        prevPanel.addView(shotView);
        root.addView(prevPanel);

        setContentView(frame);
    }

    private static final int ACCENT_FALLBACK = 0xFF2E7CD6;
    private static final int RED_FALLBACK = 0xFFC0392B;

    private Button transportBtn(String text, int code) {
        Button b = glassBtn(text, 13);
        b.setOnClickListener(v -> sendKey(code));
        return b;
    }

    private Button circleBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(20);
        b.setTextColor(TXT);
        b.setAllCaps(false);
        b.setBackground(circleBg(GLASS));
        int s = dp(72);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s, 1f);
        lp.setMargins(dp(6), dp(6), dp(6), dp(6));
        lp.gravity = Gravity.CENTER;
        b.setLayoutParams(lp);
        b.setFocusable(false);
        return b;
    }

    /** Convert a pad swipe (normalised) into instant D-pad steps. */
    private void swipeToDpad(float nx1, float ny1, float nx2, float ny2) {
        float dx = (nx2 - nx1) * tvW;
        float dy = (ny2 - ny1) * tvH;
        float dist = (float) Math.hypot(dx, dy);
        if (dist < 20f) return;
        int code;
        if (Math.abs(dx) > Math.abs(dy)) {
            code = dx > 0 ? 22 : 21; // DPAD_RIGHT / LEFT
        } else {
            code = dy > 0 ? 20 : 19; // DPAD_DOWN / UP
        }
        int steps = (int) Math.max(1, Math.min(6, Math.round(dist / 140f)));
        for (int i = 0; i < steps; i++) sendKey(code);
    }

    /** mode: 0 = D-pad, 1 = Touchpad, 2 = Mouse pad */
    private void setNavMode(int mode) {
        tick();
        if (mode != 0 && !"adb".equals(getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb"))) {
            Toast.makeText(this, "Touchpad/Mouse needs Android TV (ADB)", Toast.LENGTH_LONG).show();
            return;
        }
        dpadPanel.setVisibility(mode == 0 ? View.VISIBLE : View.GONE);
        touchpadView.setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
        if (mousePanel != null) mousePanel.setVisibility(mode == 2 ? View.VISIBLE : View.GONE);
        dpadModeBtn.setBackground(mode == 0 ? accentBg(16) : roundedFill(GLASS, 16));
        touchModeBtn.setBackground(mode == 1 ? accentBg(16) : roundedFill(GLASS, 16));
        if (mouseModeBtn != null) {
            mouseModeBtn.setBackground(mode == 2 ? accentBg(16) : roundedFill(GLASS, 16));
        }
    }

    private Button shortcut(String label, String pkg, String category) {
        Button b = glassBtn(label, 14);
        b.setOnClickListener(v -> { tick(); RemoteService.dispatchLaunch(this, pkg, category); });
        return b;
    }

    // ------------------------------------------------------------------ actions

    private void setStatus(String text, int color) {
        if (text != null && text.equals(lastStatusText) && color == lastStatusColor) return;
        lastStatusText = text;
        lastStatusColor = color;
        if (statusTv != null) {
            statusTv.setText(text);
            statusTv.setTextColor(color);
        }
        if (statusDot != null) {
            int dotColor = color == GREEN ? GREEN : (color == Color.RED ? RED_FALLBACK : GREY);
            statusDot.setBackground(circleBg(dotColor));
        }
    }

    /** Ask Android to exempt this app from battery optimization so the
     *  lifetime-connection foreground service isn't killed by OEM power
     *  managers (Xiaomi/Oppo/Vivo/Samsung). No-op pre-API 23 (no Doze). */
    private void requestBatteryExemption() {
        tick();
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) { }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Throwable t) {
            Toast.makeText(this, "In Settings > Battery, set Ganesh TV Remote to Unrestricted", Toast.LENGTH_LONG).show();
        }
    }

    private void toggleConnect() {
        if (!RemoteService.autoEnabled && !client.isConnected()) {
            Toast.makeText(this, "Turn ON the Auto-connect toggle first", Toast.LENGTH_LONG).show();
            return;
        }
        if (client.isConnected()) {
            RemoteService.manualDisconnect(this);
            return;
        }
        String host = ipEt.getText().toString().trim();
        String portStr = portEt.getText().toString().trim();
        if (host.isEmpty()) {
            Toast.makeText(this, "Enter the TV IP or tap Discover", Toast.LENGTH_LONG).show();
            return;
        }
        int port;
        try {
            port = Integer.parseInt(portStr.isEmpty() ? "5555" : portStr);
        } catch (NumberFormatException e) {
            port = 5555;
        }
        RemoteService.requestConnectNow(this, host, port);
    }

    private void fetchModel() {
        client.execFreshAsync("shell:getprop ro.product.model; wm size", (data, err) -> {
            if (data != null) {
                String out = new String(data, StandardCharsets.UTF_8);
                String[] lines = out.trim().split("\n");
                if (lines.length > 0 && !lines[0].trim().isEmpty()) {
                    setStatus("Connected to " + lines[0].trim(), GREEN);
                }
                Matcher m = Pattern.compile("(\\d{3,5})x(\\d{3,5})").matcher(out);
                if (m.find()) {
                    try {
                        tvW = Integer.parseInt(m.group(1));
                        tvH = Integer.parseInt(m.group(2));
                    } catch (Throwable ignored) { }
                }
            }
        });
    }

    private void screenshot() {
        if (!"adb".equals(getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb"))) {
            Toast.makeText(this, "Screenshot needs Android TV (ADB)", Toast.LENGTH_LONG).show();
            return;
        }
        setStatus("Capturing TV screenshot…", GREY);
        client.execFreshAsync("exec:screencap -p", (data, err) -> {
            if (data == null) {
                setStatus("Screenshot failed: " + err, Color.RED);
                return;
            }
            decodeExec.execute(() -> {
                Bitmap bmp = decodeDownsampled(data);
                main.post(() -> {
                    if (bmp != null) {
                        showShotBitmap(bmp);
                        setStatus("Connected — screenshot received", GREEN);
                    } else {
                        setStatus("Screenshot received but could not decode", Color.RED);
                    }
                });
            });
        });
    }

    private void recordTv() {
        tick();
        if (!"adb".equals(getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb"))) {
            Toast.makeText(this, "Recording needs Android TV (ADB)", Toast.LENGTH_LONG).show();
            return;
        }
        String ts = String.valueOf(System.currentTimeMillis());
        final String remote = "/sdcard/Download/ganesh-rec-" + ts + ".mp4";
        Toast.makeText(this, "Recording TV for 10s…", Toast.LENGTH_SHORT).show();
        client.shellAsync("screenrecord --time-limit 10 " + remote, (ok, m) -> {
            File dir = getExternalFilesDir("Movies");
            if (dir == null) dir = getFilesDir();
            try { dir.mkdirs(); } catch (Throwable ignored) { }
            final File local = new File(dir, "ganesh-rec-" + ts + ".mp4");
            client.pullAsync(remote, local, 250L * 1024 * 1024, (pok, pm) -> {
                if (pok) {
                    saveToGallery(local);
                    Toast.makeText(this, "Saved recording: " + local.getName(), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Record pull failed: " + pm, Toast.LENGTH_LONG).show();
                }
                client.shellAsync("rm -f " + remote, (o2, m2) -> { });
            });
        });
    }

    private void saveToGallery(File local) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, local.getName());
                cv.put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(android.provider.MediaStore.Video.Media.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_MOVIES);
                Uri uri = getContentResolver().insert(
                        android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                         java.io.FileInputStream fis = new java.io.FileInputStream(local)) {
                        byte[] buf = new byte[32768];
                        int r;
                        while ((r = fis.read(buf)) > 0) os.write(buf, 0, r);
                    }
                }
            }
        } catch (Throwable ignored) { }
    }

    private void sendText(String t) {
        if (t == null || t.isEmpty()) return;
        tick();
        RemoteService.dispatchText(this, t);
        main.postDelayed(() -> sendKey(66), 700);
    }

    private void setSleepTimer(int mins) {
        tick();
        main.removeCallbacks(sleepRunnable);
        if (mins <= 0) {
            sleepStatusTv.setText("Sleep timer: off");
            Toast.makeText(this, "Sleep timer cancelled", Toast.LENGTH_SHORT).show();
            return;
        }
        sleepStatusTv.setText("Sleep timer: TV off in " + mins + " min");
        main.postDelayed(sleepRunnable, mins * 60_000L);
        Toast.makeText(this, "Sleep timer set: " + mins + " min", Toast.LENGTH_SHORT).show();
    }

    private void sendWol() {
        tick();
        String mac = getSharedPreferences("state", MODE_PRIVATE).getString("tv_mac", "");
        if (mac.isEmpty()) {
            client.execAsync("shell:cat /sys/class/net/eth0/address 2>/dev/null; cat /sys/class/net/wlan0/address 2>/dev/null",
                    (data, err) -> {
                        if (data != null) {
                            Matcher mm = Pattern.compile("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
                                    .matcher(new String(data, StandardCharsets.UTF_8));
                            if (mm.find()) {
                                getSharedPreferences("state", MODE_PRIVATE).edit()
                                        .putString("tv_mac", mm.group().toLowerCase(Locale.US)).apply();
                            }
                        }
                        RemoteService.sendWol(this,
                                getSharedPreferences("state", MODE_PRIVATE).getString("tv_mac", ""));
                        Toast.makeText(this, "Wake packet sent (works only if TV standby network allows)", Toast.LENGTH_LONG).show();
                    });
            return;
        }
        RemoteService.sendWol(this, mac);
        Toast.makeText(this, "Wake packet sent (works only if TV standby network allows)", Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------------ schedules

    private void toggleSchedule(String entry) {
        tick();
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        Set<String> set = new HashSet<>(sp.getStringSet("schedules", new HashSet<>()));
        if (set.contains(entry)) set.remove(entry); else set.add(entry);
        sp.edit().putStringSet("schedules", set).apply();
        Toast.makeText(this, (set.contains(entry) ? "Scheduled: " : "Removed: ") + entry.replace("|", " · "), Toast.LENGTH_SHORT).show();
        refreshSchedulesTextIfChanged(true);
    }

    private void addCustomSchedule() {
        tick();
        java.util.Calendar cal = java.util.Calendar.getInstance();
        TimePickerDialog dlg = new TimePickerDialog(this, (view, hour, minute) -> {
            String time = String.format(Locale.US, "%02d:%02d", hour, minute);
            String[] actions = {"YouTube", "Good night (Home + power)", "Power toggle"};
            String[] codes = {"youtube", "goodnight", "power"};
            new android.app.AlertDialog.Builder(this)
                    .setTitle("Action at " + time)
                    .setItems(actions, (d, which) -> {
                        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
                        Set<String> set = new HashSet<>(sp.getStringSet("schedules", new HashSet<>()));
                        set.add(time + "|" + codes[which]);
                        sp.edit().putStringSet("schedules", set).apply();
                        refreshSchedulesTextIfChanged(true);
                    })
                    .show();
        }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), true);
        dlg.show();
    }

    /** String.join needs API 26; manual join keeps API 21 compat. */
    private static String joinCompat(String delim, Iterable<String> parts) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String p : parts) {
            if (!first) sb.append(delim);
            sb.append(p);
            first = false;
        }
        return sb.toString();
    }

    private void refreshSchedulesTextIfChanged() {
        refreshSchedulesTextIfChanged(false);
    }

    private void refreshSchedulesTextIfChanged(boolean force) {
        if (schedulesTv == null) return;
        Set<String> set = getSharedPreferences("state", MODE_PRIVATE)
                .getStringSet("schedules", new HashSet<>());
        String joined = joinCompat(";", new java.util.TreeSet<>(set));
        if (force || !joined.equals(lastSchedulesStr)) {
            lastSchedulesStr = joined;
            if (set.isEmpty()) {
                schedulesTv.setText("No schedules.");
            } else {
                StringBuilder sb = new StringBuilder();
                for (String e : new java.util.TreeSet<>(set)) {
                    String[] p = e.split("\\|", 2);
                    sb.append(p[0]).append(" → ").append(p.length > 1 ? p[1] : "").append("\n");
                }
                schedulesTv.setText(sb.toString().trim());
            }
        }
    }

    // ------------------------------------------------------------------ profiles

    private void refreshProfilesChipsIfChanged() {
        if (profilesRow == null) return;
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        Set<String> profs = sp.getStringSet("tv_profiles", new HashSet<>());
        String joined = joinCompat(";", profs) + "|" + sp.getString("active_serial", "");
        if (joined.equals(lastProfilesStr)) return;
        lastProfilesStr = joined;
        profilesRow.removeAllViews();
        if (profs.isEmpty()) return;
        String active = sp.getString("active_serial", "");
        if (active.isEmpty()) active = sp.getString("tv_serial", "");
        List<String> sorted = new ArrayList<>(profs);
        Collections.sort(sorted);
        for (String entry : sorted) {
            String[] p = entry.split("\\|", -1);
            if (p.length < 1) continue;
            final String serial = p[0];
            String label = p.length > 1 && !p[1].isEmpty() ? p[1] : serial;
            Button chip = new Button(this);
            chip.setText(label);
            chip.setTextSize(12);
            chip.setAllCaps(false);
            chip.setTextColor(TXT);
            chip.setBackground(serial.equals(active) ? accentBg(20) : roundedFill(GLASS, 20));
            chip.setMinHeight(dp(38));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
            clp.setMargins(dp(4), dp(4), dp(4), dp(4));
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                tick();
                String[] pp = entry.split("\\|", -1);
                String t = pp.length > 5 ? pp[5] : "adb";
                String ip = pp.length > 2 ? pp[2] : "";
                int pr = -1;
                try { if (pp.length > 3) pr = Integer.parseInt(pp[3]); } catch (Throwable ignored) { }
                RemoteService.selectProfile(MainActivity.this, serial, t, ip, pr);
                main.postDelayed(() -> recreate(), 500);
            });
            profilesRow.addView(chip);
        }
    }

    // ------------------------------------------------------------------ voice

    /** Google voice-search dialog first; embedded SpeechRecognizer as fallback. */
    private void startVoice() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 78);
            return;
        }
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            String loc = Locale.getDefault().toString();
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, loc);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, loc);
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Search on TV");
            startActivityForResult(i, 79);
            return;
        } catch (RuntimeException e) { // includes ActivityNotFoundException
            android.util.Log.w("TVRemote", "Google voice dialog unavailable, embedded fallback: " + e);
        }
        startEmbeddedVoice();
    }

    private void startEmbeddedVoice() {
        try {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                Toast.makeText(this, "Voice recognition not available on this phone — type instead", Toast.LENGTH_LONG).show();
                return;
            }
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                recognizer.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle p) { }
                    @Override public void onBeginningOfSpeech() { }
                    @Override public void onRmsChanged(float r) { }
                    @Override public void onBufferReceived(byte[] b) { }
                    @Override public void onEndOfSpeech() { }
                    @Override public void onError(int e) {
                        String m;
                        switch (e) {
                            case SpeechRecognizer.ERROR_NO_MATCH: m = "No match — try again"; break;
                            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: m = "Didn't hear anything — try again"; break;
                            case SpeechRecognizer.ERROR_NETWORK:
                            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: m = "Network error — type instead"; break;
                            case SpeechRecognizer.ERROR_AUDIO: m = "Mic audio error — type instead"; break;
                            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: m = "Recognizer busy — try again"; break;
                            case SpeechRecognizer.ERROR_CLIENT: m = "Voice client error — type instead"; break;
                            default: m = "Voice error " + e + " — type instead";
                        }
                        Toast.makeText(MainActivity.this, m, Toast.LENGTH_SHORT).show();
                    }
                    @Override public void onResults(Bundle results) {
                        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) {
                            textEt.setText(matches.get(0));
                            sendText(matches.get(0));
                        }
                    }
                    @Override public void onPartialResults(Bundle p) {
                        ArrayList<String> matches = p.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) textEt.setText(matches.get(0));
                    }
                    @Override public void onEvent(int t, Bundle p) { }
                });
            }
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Say what to search on TV");
            recognizer.startListening(i);
        } catch (Throwable t) {
            Toast.makeText(this, "Voice unavailable: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode,permissions, grantResults);
        if (requestCode == 78 && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startVoice();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 79 && resultCode == RESULT_OK && data != null) {
            ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (matches != null && !matches.isEmpty()) {
                textEt.setText(matches.get(0));
                sendText(matches.get(0));
            }
        }
    }

    // ------------------------------------------------------------------ TV apps grid + icons

    private void refreshApps() {
        if (appsStatusTv != null) appsStatusTv.setText("Loading TV apps…");
        String cmd = "for p in $(pm list packages -3 | cut -d: -f2); do L=$(dumpsys package $p 2>/dev/null | grep -m1 application-label | head -1); echo \"$p|$L\"; done";
        client.execFreshAsync("shell:" + cmd, (data, err) -> {
            android.util.Log.i("TVRemote", "apps exec1 bytes=" + (data == null ? "null" : data.length) + " err=" + err);
            Map<String, String> apps = new LinkedHashMap<>();
            if (data != null) {
                String out = new String(data, StandardCharsets.UTF_8);
                for (String line : out.split("\n")) {
                    int bar = line.indexOf('|');
                    if (bar <= 0) continue;
                    String pkg = line.substring(0, bar).trim();
                    String label = cleanLabel(line.substring(bar + 1), pkg);
                    if (!pkg.isEmpty()) apps.put(pkg, label);
                }
            }
            client.execFreshAsync("shell:cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER 2>/dev/null",
                    (data2, err2) -> {
                        android.util.Log.i("TVRemote", "apps exec2 bytes=" + (data2 == null ? "null" : data2.length) + " err=" + err2);
                        if (data2 != null) {
                            String out2 = new String(data2, StandardCharsets.UTF_8);
                            Set<String> seen = new HashSet<>();
                            for (String line : out2.split("\n")) {
                                line = line.trim();
                                int slash = line.indexOf('/');
                                if (slash <= 0) continue;
                                String pkg = line.substring(0, slash).trim();
                                if (pkg.contains(".") && seen.add(pkg) && !apps.containsKey(pkg)) {
                                    apps.put(pkg, cleanLabel("", pkg));
                                }
                            }
                        }
                        buildAppsGrid(apps);
                        fetchMissingIcons(new ArrayList<>(apps.keySet()));
                    });
        });
    }

    private static String cleanLabel(String raw, String pkg) {
        String s = raw == null ? "" : raw.trim();
        int eq = Math.max(s.lastIndexOf('='), s.lastIndexOf(':'));
        if (eq >= 0) s = s.substring(eq + 1).trim();
        s = s.replace("'", "").trim();
        int q = s.indexOf('\'');
        if (q >= 0) s = s.substring(0, q).trim();
        if (s.isEmpty()) {
            String last = pkg;
            int dot = last.lastIndexOf('.');
            if (dot >= 0) last = last.substring(dot + 1);
            s = last.isEmpty() ? pkg : Character.toUpperCase(last.charAt(0)) + last.substring(1);
        }
        return s;
    }

    private File iconCacheFile(String pkg) {
        File dir = new File(getCacheDir(), "appicons");
        try { dir.mkdirs(); } catch (Throwable ignored) { }
        return new File(dir, pkg.replaceAll("[^A-Za-z0-9_.]", "_") + ".png");
    }

    // 2 workers: pulling whole APKs (up to 45 MB each) on 4 threads
    // saturated the TV's CPU/disk and starved key injection during the
    // icon sweep. 2 keeps the sweep quick without the contention.
    private final java.util.concurrent.ExecutorService iconExec =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    private void fetchMissingIcons(List<String> pkgs) {
        // Parallel per-icon fetch (was: sequential chain with 3 fresh
        // reconnects per icon on the single exec thread). One combined
        // pm-path+stat exec, one sync pull, decode off the UI thread.
        // The cache exists() check runs INSIDE the worker (filesystem
        // stat on the UI thread per app during grid build = jank).
        for (String pkg : pkgs) {
            iconExec.execute(() -> {
                try {
                    if (iconCacheFile(pkg).exists()) return;
                    if (!client.isConnected()) return;
                    String out = client.shell("p=$(pm path " + pkg + " | head -1 | cut -d: -f2); echo PATH:$p; stat -c %s $p 2>/dev/null");
                    String apkPath = "";
                    long size = Long.MAX_VALUE;
                    for (String ln : out.split("\n")) {
                        String t = ln.trim();
                        if (t.startsWith("PATH:")) apkPath = t.substring(5).trim().split("\\s+")[0];
                        else if (t.matches("\\d+")) {
                            try { size = Long.parseLong(t); } catch (Throwable ignored) { }
                        }
                    }
                    if (apkPath.isEmpty() || size > 45L * 1024 * 1024) return;
                    File tmpApk = new File(getCacheDir(), "icon-" + pkg.replaceAll("[^A-Za-z0-9_.]", "_") + ".apk");
                    try {
                        if (!client.pullFileSync(apkPath, tmpApk, 48L * 1024 * 1024)) return;
                        PackageManager pm = getPackageManager();
                        ApplicationInfo ai = pm.getPackageArchiveInfo(tmpApk.getAbsolutePath(), 0).applicationInfo;
                        if (ai == null) return;
                        ai.sourceDir = tmpApk.getAbsolutePath();
                        ai.publicSourceDir = tmpApk.getAbsolutePath();
                        Drawable d = ai.loadIcon(pm);
                        if (d == null) return;
                        Bitmap bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
                        d.setBounds(0, 0, 96, 96);
                        d.draw(c);
                        File out2 = iconCacheFile(pkg);
                        try (FileOutputStream fos = new FileOutputStream(out2)) {
                            bmp.compress(Bitmap.CompressFormat.PNG, 90, fos);
                        }
                        main.post(() -> {
                            ImageView iv = appIconViews.get(pkg);
                            if (iv != null) iv.setImageBitmap(bmp);
                        });
                    } finally {
                        try { tmpApk.delete(); } catch (Throwable ignored) { }
                    }
                } catch (Throwable ignored) { }
            });
        }
    }

    private void buildAppsGrid(Map<String, String> apps) {
        if (appsGrid == null) return;
        appsGrid.removeAllViews();
        appIconViews.clear();
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        Set<String> favs = new HashSet<>();
        String favStr = sp.getString("fav_apps", "");
        if (!favStr.isEmpty()) Collections.addAll(favs, favStr.split(","));

        List<Map.Entry<String, String>> list = new ArrayList<>(apps.entrySet());
        Collections.sort(list, (a, b) -> {
            boolean fa = favs.contains(a.getKey());
            boolean fb = favs.contains(b.getKey());
            if (fa != fb) return fa ? -1 : 1;
            return a.getValue().compareToIgnoreCase(b.getValue());
        });
        if (appsStatusTv != null) {
            appsStatusTv.setText(list.size() + " apps on TV — long-press a tile to favourite/unfavourite.");
        }
        int[] palette = {0xFF2E7CD6, 0xFF7B5CFF, 0xFF27AE60, 0xFFE67E22, 0xFFC0392B, 0xFF16A3A0, 0xFFD35400, 0xFF8E44AD};

        LinearLayout rowLayout = null;
        int col = 0;
        for (Map.Entry<String, String> e : list) {
            if (col == 0) {
                rowLayout = row();
                appsGrid.addView(rowLayout);
            }
            final String pkg = e.getKey();
            final String label = e.getValue();
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER_HORIZONTAL);
            tile.setPadding(dp(6), dp(10), dp(6), dp(10));
            tile.setBackground(glassBg(16));
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tileLp.setMargins(dp(4), dp(4), dp(4), dp(4));
            tile.setLayoutParams(tileLp);

            FrameLayout avatarBox = new FrameLayout(this);
            avatarBox.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
            TextView avatarText = new TextView(this);
            avatarText.setText(label.isEmpty() ? "?" : label.substring(0, 1).toUpperCase(Locale.US));
            avatarText.setTextSize(20);
            avatarText.setTextColor(Color.WHITE);
            avatarText.setGravity(Gravity.CENTER);
            int color = palette[Math.abs(pkg.hashCode()) % palette.length];
            avatarText.setBackground(circleBg(color));
            avatarText.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            avatarBox.addView(avatarText);
            ImageView avatarImg = new ImageView(this);
            avatarImg.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            avatarImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
            avatarBox.addView(avatarImg);
            appIconViews.put(pkg, avatarImg);
            File cached = iconCacheFile(pkg);
            if (cached.exists()) {
                // Decode off the UI thread: buildAppsGrid runs on the main
                // thread and a decode-per-tile stall froze scrolling here.
                final String cachedPath = cached.getAbsolutePath();
                iconExec.execute(() -> {
                    Bitmap bmp = BitmapFactory.decodeFile(cachedPath);
                    if (bmp == null) return;
                    main.post(() -> {
                        ImageView iv = appIconViews.get(pkg);
                        if (iv != null) iv.setImageBitmap(bmp);
                        else try { bmp.recycle(); } catch (Throwable ignored) { }
                    });
                });
            }
            tile.addView(avatarBox);

            TextView name = new TextView(this);
            boolean fav = favs.contains(pkg);
            name.setText((fav ? "★ " : "") + label);
            name.setTextSize(12);
            name.setTextColor(TXT);
            name.setGravity(Gravity.CENTER);
            name.setMaxLines(2);
            name.setPadding(dp(2), dp(6), dp(2), 0);
            tile.addView(name);

            tile.setOnClickListener(v -> {
                tick();
                if ("com.android.tv.settings".equals(pkg)) {
                    client.shellAsync("am start -a android.settings.SETTINGS", (ok, m) -> { });
                } else {
                    RemoteService.dispatchLaunch(this, pkg, "android.intent.category.LEANBACK_LAUNCHER");
                }
            });
            tile.setOnLongClickListener(v -> {
                tick();
                SharedPreferences s = getSharedPreferences("state", MODE_PRIVATE);
                Set<String> f = new HashSet<>();
                String fs = s.getString("fav_apps", "");
                if (!fs.isEmpty()) Collections.addAll(f, fs.split(","));
                if (f.contains(pkg)) f.remove(pkg); else f.add(pkg);
                s.edit().putString("fav_apps", joinCompat(",", f)).apply();
                buildAppsGrid(apps);
                return true;
            });
            rowLayout.addView(tile);
            col++;
            if (col == 3) col = 0;
        }
        while (col != 0 && rowLayout != null) {
            rowLayout.addView(spacer());
            col++;
            if (col == 3) break;
        }
    }

    // ------------------------------------------------------------------ discovery

    private void discover() {
        String btype = getSharedPreferences("state", MODE_PRIVATE).getString("backend_type", "adb");
        if (!"adb".equals(btype)) {
            if (!RemoteService.autoEnabled) {
                Toast.makeText(this, "Turn ON the Auto-connect toggle first", Toast.LENGTH_LONG).show();
                return;
            }
            String h = ipEt.getText().toString().trim();
            if (h.isEmpty()) {
                h = getSharedPreferences("state", MODE_PRIVATE).getString("tv_ip", "");
            }
            int p = RemoteService.defaultPort(btype);
            try { p = Integer.parseInt(portEt.getText().toString().trim()); } catch (Throwable ignored) { }
            RemoteService.requestConnectNow(this, h.isEmpty() ? "0.0.0.0" : h, p);
            Toast.makeText(this, "Scanning Wi-Fi for TV…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!RemoteService.autoEnabled) {
            Toast.makeText(this, "Turn ON the Auto-connect toggle first", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("ganesh_tv_remote_discovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsd == null) {
                Toast.makeText(this, "mDNS discovery unavailable on this phone", Toast.LENGTH_LONG).show();
                return;
            }
            setStatus("Searching Wi-Fi for the TV (adb service)…", GREY);
            NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String serviceType) { }
                @Override public void onDiscoveryStopped(String serviceType) { }
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) { stopDiscovery(); }
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) { }
                @Override public void onServiceFound(NsdServiceInfo info) {
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) { }
                        @Override public void onServiceResolved(NsdServiceInfo resolved) {
                            InetAddress addr = RemoteService.firstHost(resolved);
                            if (addr != null) {
                                final String host = addr.getHostAddress();
                                main.post(() -> {
                                    ipEt.setText(host);
                                    portEt.setText(String.valueOf(resolved.getPort()));
                                    RemoteService.requestConnectNow(MainActivity.this, host, resolved.getPort());
                                    stopDiscovery();
                                });
                            }
                        }
                    });
                }
                @Override public void onServiceLost(NsdServiceInfo info) { }
            };
            discoveries.add(listener);
            nsd.discoverServices("_adb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
            main.postDelayed(this::stopDiscovery, 9000);
        } catch (Throwable t) {
            Toast.makeText(this, "Discovery failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void stopDiscovery() {
        try {
            NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsd != null) {
                for (NsdManager.DiscoveryListener l : discoveries) {
                    try { nsd.stopServiceDiscovery(l); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) { }
        discoveries.clear();
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) { }
        multicastLock = null;
    }
}
