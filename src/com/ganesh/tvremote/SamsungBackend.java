package com.ganesh.tvremote;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Samsung Tizen TVs: remote control over wss://<ip>:8001/api/v2/channels/
 * samsung.remote.control. First connect shows an access prompt on the TV;
 * the returned token is stored per-IP and reused (lifetime pairing).
 * "IP Remote" may need enabling on the TV (Settings > General > Network > IP Remote).
 */
final class SamsungBackend implements TvBackend {

    private final Context appCtx;
    private final String host;
    private WsClient ws;
    private String token = "";
    private String model = "";
    private volatile String pendingToken = null;
    private final CountDownLatch firstMessage = new CountDownLatch(1);

    SamsungBackend(Context c, String host) {
        this.appCtx = c.getApplicationContext();
        this.host = host;
    }

    @Override public String type() { return "samsung"; }
    @Override public boolean isConnected() { return ws != null && ws.isOpen(); }
    @Override public String model() { return model; }
    @Override public String deviceId() { return "samsung@" + host; }

    private SharedPreferences prefs() {
        return appCtx.getSharedPreferences("backends", Context.MODE_PRIVATE);
    }

    @Override
    public void connect() throws Exception {
        token = prefs().getString("samsung_token_" + host, "");
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":8001/api/v2/").openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(6000);
            if (c.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String body = sb.toString();
                Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
                if (m.find()) model = m.group(1);
                Matcher t = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
                if (t.find() && token.isEmpty()) token = t.group(1);
            }
            c.disconnect();
        } catch (Throwable ignored) { }

        String appName = android.util.Base64.encodeToString(
                "GaneshTVRemote".getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
        String url = "wss://" + host + ":8001/api/v2/channels/samsung.remote.control?name=" + appName
                + (token.isEmpty() ? "" : "&token=" + token);
        ws = new WsClient();
        ws.setListener(new WsClient.Listener() {
            @Override public void onMessage(String text) {
                try {
                    JSONObject o = new JSONObject(text);
                    JSONObject data = o.optJSONObject("data");
                    if (data != null) {
                        String t = data.optString("token", "");
                        if (!t.isEmpty()) {
                            pendingToken = t;
                            prefs().edit().putString("samsung_token_" + host, t).apply();
                            token = t;
                        }
                    }
                } catch (Throwable ignored) { }
                firstMessage.countDown();
            }
            @Override public void onClosed(String reason) {
                firstMessage.countDown();
            }
        });
        ws.connect(url);
        // Wait briefly for the token/access response; socket staying open is enough.
        firstMessage.await(6, TimeUnit.SECONDS);
        if (!ws.isOpen()) throw new java.io.IOException("Samsung remote socket closed (allow access on TV?)");
    }

    @Override
    public void disconnect() {
        if (ws != null) ws.close();
        ws = null;
    }

    @Override
    public void heartbeat() throws Exception {
        if (!isConnected()) throw new java.io.IOException("samsung socket closed");
        // WsClient auto-pongs server pings; socket-open is the liveness signal.
        // (Sending ms.channel.client.disconnect as a heartbeat would end the session!)
    }

    private static String keyName(int code) {
        switch (code) {
            case 19: return "KEY_UP";
            case 20: return "KEY_DOWN";
            case 21: return "KEY_LEFT";
            case 22: return "KEY_RIGHT";
            case 23: return "KEY_ENTER";
            case 66: return "KEY_ENTER";
            case 4: return "KEY_RETURN";
            case 3: return "KEY_HOME";
            case 82: return "KEY_MENU";
            case 24: return "KEY_VOLUP";
            case 25: return "KEY_VOLDOWN";
            case 164: return "KEY_MUTE";
            case 26: return "KEY_POWER";
            case 224: return "KEY_POWER";
            case 85: return "KEY_PAUSE";
            case 89: return "KEY_REWIND";
            case 90: return "KEY_FF";
            case 166: return "KEY_CHUP";
            case 167: return "KEY_CHDOWN";
            case 165: return "KEY_INFO";
            case 172: return "KEY_GUIDE";
            case 111: return "KEY_BACKSPACE";
            case 67: return "KEY_BACKSPACE";
            default: return null;
        }
    }

    @Override
    public void sendKey(int androidCode) {
        String key = keyName(androidCode);
        if (key == null || ws == null || !ws.isOpen()) return;
        try {
            JSONObject o = new JSONObject();
            o.put("method", "ms.remote.control");
            JSONObject p = new JSONObject();
            p.put("Cmd", "Click");
            p.put("DataOfCmd", key);
            p.put("Option", "false");
            p.put("TypofofRemote", "SendRemoteKey");
            o.put("params", p);
            ws.sendText(o.toString());
        } catch (Throwable t) {
            android.util.Log.w("TVRemote", "samsung sendKey failed: " + t);
        }
    }

    @Override
    public void sendText(String text) {
        if (text == null || ws == null || !ws.isOpen()) return;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 32 || ch > 126) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("method", "ms.remote.control");
                JSONObject p = new JSONObject();
                p.put("Cmd", "SendText");
                p.put("DataOfCmd", String.valueOf(ch));
                p.put("Option", "false");
                p.put("TypofofRemote", "SendRemoteKey");
                o.put("params", p);
                ws.sendText(o.toString());
            } catch (Throwable ignored) { }
        }
    }

    @Override
    public void launch(String pkgOrName) {
        if (ws == null || !ws.isOpen()) return;
        String appId = mapApp(pkgOrName);
        if (appId == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("method", "ms.channel.emit");
            JSONObject p = new JSONObject();
            p.put("to", "host");
            JSONObject data = new JSONObject();
            data.put("event", "ed.apps.launch");
            JSONObject inner = new JSONObject();
            inner.put("appId", appId);
            inner.put("app_type", 4);
            data.put("data", inner.toString());
            p.put("data", data);
            o.put("params", p);
            ws.sendText(o.toString());
        } catch (Throwable ignored) { }
    }

    private static String mapApp(String pkg) {
        if (pkg == null) return null;
        switch (pkg) {
            case "com.google.android.youtube.tv": return "11101200001";
            case "com.netflix.mediaclient": return "11101200001";
            default:
                return pkg.contains(".") ? null : pkg;
        }
    }
}
