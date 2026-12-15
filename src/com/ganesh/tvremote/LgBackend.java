package com.ganesh.tvremote;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * LG webOS TVs: SSAP over ws://<ip>:3000.
 * First connect shows a PIN on the TV; enter it in the app once and the
 * returned client-key is stored per-IP (lifetime pairing thereafter).
 * Requires the TV setting "LG Connect Apps" (webOS: General > Mobile TV On / Connect Apps).
 */
final class LgBackend implements TvBackend {

    private final Context appCtx;
    private final String host;
    private WsClient mainSocket;
    private WsClient inputSocket;
    private String clientKey = "";
    private String model = "";
    private int volume = -1;
    private volatile String pinSubmitted = null;
    private final Object pinLock = new Object();
    private final Map<String, String> appIdByName = new HashMap<>();

    LgBackend(Context c, String host) {
        this.appCtx = c.getApplicationContext();
        this.host = host;
        clientKey = prefs().getString("lg_key_" + host, "");
    }

    @Override public String type() { return "lg"; }
    @Override public boolean isConnected() { return mainSocket != null && mainSocket.isOpen(); }
    @Override public String model() { return model; }
    @Override public String deviceId() { return "lg@" + host; }

    private SharedPreferences prefs() {
        return appCtx.getSharedPreferences("backends", Context.MODE_PRIVATE);
    }

    /** Called from the UI when the user types the PIN shown on the TV. */
    void submitPin(String pin) {
        synchronized (pinLock) {
            pinSubmitted = pin;
            pinLock.notifyAll();
        }
    }

    private JSONObject manifest() throws Exception {
        JSONObject signed = new JSONObject();
        signed.put("created", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .format(new Date()));
        signed.put("appId", "com.ganesh.remote");
        signed.put("vendorId", "com.ganesh");
        signed.put("softwareVersion", "1.0.0");
        signed.put("signed", new JSONObject());
        JSONObject inner = new JSONObject();
        inner.put("manifestVersion", "1.0");
        inner.put("appVersion", "1.0.0");
        inner.put("signed", signed);
        inner.put("permissions", new JSONArray()
                .put("LAUNCH")
                .put("LAUNCH_NATIVE_APP")
                .put("TITLE")
                .put("PROMPT")
                .put("INPUT_KEYBOARD")
                .put("READ_INSTALLED_APPS")
                .put("GET_APP_INFO")
                .put("CONTROL_AUDIO")
                .put("CONTROL_DISPLAY")
                .put("CONTROL_INPUT_MEDIA_PLAYBACK")
                .put("CONTROL_INPUT_TEXT")
                .put("CONTROL_POWER")
                .put("READ_CURRENT_CHANNEL")
                .put("CONTROL_CURRENT_CHANNEL"));
        inner.put("signature", "");
        JSONObject manifest = new JSONObject();
        manifest.put("manifestVersion", "1.0");
        manifest.put("appVersion", "1.0.0");
        manifest.put("signed", signed);
        manifest.put("signature", "");
        manifest.put("permissions", new JSONArray()
                .put("LAUNCH").put("TITLE").put("PROMPT").put("GET_APP_INFO")
                .put("CONTROL_AUDIO").put("CONTROL_POWER").put("READ_CURRENT_CHANNEL"));
        return manifest;
    }

    @Override
    public void connect() throws Exception {
        mainSocket = new WsClient();
        final CountDownLatch registered = new CountDownLatch(1);
        final String[] error = new String[1];
        mainSocket.setListener(new WsClient.Listener() {
            @Override public void onMessage(String text) {
                try {
                    JSONObject o = new JSONObject(text);
                    // request/response correlation for requestSync()
                    String rid = o.optString("id", "");
                    if (pendingRequests.containsKey(rid)) {
                        JSONObject[] slot = pendingResults.get(rid);
                        if (slot != null) slot[0] = o.optJSONObject("payload");
                        CountDownLatch l = pendingRequests.get(rid);
                        if (l != null) l.countDown();
                        return;
                    }
                    String type = o.optString("type");
                    JSONObject payload = o.optJSONObject("payload");
                    if ("registered".equals(type) && payload != null) {
                        String key = payload.optString("client-key", "");
                        if (!key.isEmpty()) {
                            clientKey = key;
                            prefs().edit().putString("lg_key_" + host, key).apply();
                        }
                        registered.countDown();
                    } else if ("response".equals(type) && payload != null
                            && "register".equals(o.optString("id"))) {
                        String key = payload.optString("client-key", "");
                        if (!key.isEmpty()) {
                            clientKey = key;
                            prefs().edit().putString("lg_key_" + host, key).apply();
                            registered.countDown();
                        }
                    } else if ("error".equals(type)) {
                        error[0] = o.optString("payload");
                        registered.countDown();
                    }
                } catch (Throwable ignored) { }
            }
            @Override public void onClosed(String reason) {
                registered.countDown();
            }
        });
        mainSocket.connect("ws://" + host + ":3000/");
        sendRegister(false);
        if (!clientKey.isEmpty()) {
            // trusted re-register: wait briefly for registered response
            if (!registered.await(6, TimeUnit.SECONDS)) {
                // fall through: many TVs answer quickly; proceed best-effort
            }
        } else {
            // First pairing: wait for the user to type the TV PIN (UI calls submitPin).
            long deadlinePin = System.currentTimeMillis() + 180000;
            while (System.currentTimeMillis() < deadlinePin && clientKey.isEmpty()) {
                String pin;
                synchronized (pinLock) {
                    if (pinSubmitted == null) {
                        pinLock.wait(2000);
                    }
                    pin = pinSubmitted;
                }
                if (pin != null && !pin.isEmpty()) {
                    JSONObject resp = new JSONObject();
                    resp.put("type", "response");
                    resp.put("id", "register");
                    JSONObject pl = new JSONObject();
                    pl.put("pin", pin);
                    resp.put("payload", pl);
                    mainSocket.sendText(resp.toString());
                    synchronized (pinLock) { pinSubmitted = null; }
                }
                if (registered.await(1, TimeUnit.MILLISECONDS)) break;
            }
            registered.await(10, TimeUnit.SECONDS);
        }
        if (!mainSocket.isOpen()) throw new java.io.IOException("LG socket closed during pairing");
        if (clientKey.isEmpty()) {
            // Some TVs accept requests after PIN allow even before the
            // registered frame arrives; treat open socket as connected.
        }
        // best-effort model + app list (async-friendly, failures ignored)
        try {
            JSONObject info = requestSync("ssap://deviceInfo/getDeviceInfo", new JSONObject(), 4000);
            if (info != null) model = info.optString("modelName", "");
        } catch (Throwable ignored) { }
        try {
            JSONObject apps = requestSync("ssap://applicationManager/listApps", new JSONObject(), 6000);
            if (apps != null) {
                JSONArray arr = apps.optJSONArray("apps");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject a = arr.optJSONObject(i);
                        if (a != null) {
                            appIdByName.put(a.optString("title", "").toLowerCase(Locale.US),
                                    a.optString("id", ""));
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        openInputSocket();
    }

    private void sendRegister(boolean forcePin) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "register");
        o.put("id", "register");
        JSONObject p = new JSONObject();
        p.put("forcedPairing", forcePin);
        p.put("pairingType", "PIN");
        p.put("manifest", manifest());
        if (!clientKey.isEmpty()) p.put("client-key", clientKey);
        o.put("payload", p);
        mainSocket.sendText(o.toString());
    }

    /** Minimal request/response correlation by random id (best effort). */
    private JSONObject requestSync(String uri, JSONObject payload, long timeoutMs) throws Exception {
        final String id = "req" + System.nanoTime();
        final CountDownLatch latch = new CountDownLatch(1);
        final JSONObject[] result = new JSONObject[1];
        WsClient.Listener prev = null;
        // NOTE: main listener already installed in connect(); chain by wrapping:
        // (implemented via pendingRequests map in onMessage would be cleaner;
        // here we use a lightweight poll on a shared field populated below.)
        pendingRequests.put(id, latch);
        pendingResults.put(id, result);
        JSONObject o = new JSONObject();
        o.put("type", "request");
        o.put("id", id);
        o.put("uri", uri);
        o.put("payload", payload);
        mainSocket.sendText(o.toString());
        latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        pendingRequests.remove(id);
        JSONObject r = pendingResults.remove(id) != null ? result[0] : null;
        return r;
    }

    private final Map<String, CountDownLatch> pendingRequests = new HashMap<>();
    private final Map<String, JSONObject[]> pendingResults = new HashMap<>();

    private void openInputSocket() {
        try {
            inputSocket = new WsClient();
            inputSocket.setListener(new WsClient.Listener() {
                @Override public void onMessage(String text) { }
                @Override public void onClosed(String reason) { }
            });
            inputSocket.connect("ws://" + host + ":3000/");
            JSONObject o = new JSONObject();
            o.put("type", "register");
            o.put("id", "register");
            JSONObject p = new JSONObject();
            p.put("forcedPairing", false);
            p.put("pairingType", "PIN");
            p.put("manifest", manifest());
            if (!clientKey.isEmpty()) p.put("client-key", clientKey);
            o.put("payload", p);
            inputSocket.sendText(o.toString());
        } catch (Throwable ignored) {
            inputSocket = null;
        }
    }

    @Override
    public void disconnect() {
        if (mainSocket != null) mainSocket.close();
        if (inputSocket != null) inputSocket.close();
        mainSocket = null;
        inputSocket = null;
    }

    @Override
    public void heartbeat() throws Exception {
        if (!isConnected()) throw new java.io.IOException("lg socket closed");
    }

    private static String buttonName(int code) {
        switch (code) {
            case 19: return "UP";
            case 20: return "DOWN";
            case 21: return "LEFT";
            case 22: return "RIGHT";
            case 23: return "ENTER";
            case 66: return "ENTER";
            case 4: return "BACK";
            case 3: return "HOME";
            case 82: return "MENU";
            case 111: return "BACK";
            case 67: return "DELETE";
            default: return null;
        }
    }

    @Override
    public void sendKey(int androidCode) {
        // Hot keys (volume repeat, dpad) build frames as plain strings:
        // this runs on the UI thread per tap/repeat.
        // volume via main socket requests
        if (androidCode == 24 || androidCode == 25) {
            int vol = volume < 0 ? 50 : volume + (androidCode == 24 ? 2 : -2);
            if (vol < 0) vol = 0;
            if (vol > 100) vol = 100;
            volume = vol;
            if (mainSocket != null && mainSocket.isOpen()) {
                mainSocket.sendText("{\"type\":\"request\",\"id\":\"req" + System.nanoTime()
                        + "\",\"uri\":\"ssap://audio/setVolume\",\"payload\":{\"volume\":" + vol + "}}");
            }
            return;
        }
        if (androidCode == 164) {
            if (mainSocket != null && mainSocket.isOpen()) {
                mainSocket.sendText("{\"type\":\"request\",\"id\":\"req" + System.nanoTime()
                        + "\",\"uri\":\"ssap://audio/setMute\",\"payload\":{\"mute\":true}}");
            }
            return;
        }
        if (androidCode == 26 || androidCode == 224) {
            try { sendRequestFire("ssap://system/turnOff", new JSONObject()); } catch (Throwable ignored) { }
            return;
        }
        String name = buttonName(androidCode);
        if (name == null) return;
        String frame = "{\"type\":\"button\",\"name\":\"" + name + "\"}";
        if (inputSocket != null && inputSocket.isOpen()) {
            inputSocket.sendText(frame);
        } else if (mainSocket != null && mainSocket.isOpen()) {
            mainSocket.sendText(frame);
        }
    }

    private void sendRequestFire(String uri, JSONObject payload) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "request");
        o.put("id", "req" + System.nanoTime());
        o.put("uri", uri);
        o.put("payload", payload);
        mainSocket.sendText(o.toString());
    }

    @Override
    public void sendText(String text) {
        // best effort: per-character input via main socket text input request is not
        // officially exposed; send key events for letters/digits as button names is not
        // valid on webOS, so we only forward digits/space via ENTER-less diffs: no-op.
        // (Typing on webOS typically goes through the Magic Remote pointer keyboard.)
    }

    @Override
    public void launch(String pkgOrName) {
        String id = mapApp(pkgOrName);
        if (id == null) return;
        try {
            JSONObject p = new JSONObject();
            p.put("id", id);
            sendRequestFire("ssap://applicationManager/launch", p);
        } catch (Throwable ignored) { }
    }

    private String mapApp(String pkg) {
        if (pkg == null) return null;
        String low = pkg.toLowerCase(Locale.US);
        if (low.contains("youtube")) return "youtube.10";
        if (low.contains("netflix")) return "netflix";
        if (low.contains("hotstar")) return "in.startv.hotstar";
        if (appIdByName.containsKey(low)) return appIdByName.get(low);
        for (Map.Entry<String, String> e : appIdByName.entrySet()) {
            if (e.getKey().contains(low)) return e.getValue();
        }
        return pkg.contains(".") ? null : pkg;
    }
}
