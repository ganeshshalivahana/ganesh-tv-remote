package com.ganesh.tvremote;

import android.text.TextUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Roku TVs/players via the External Control Protocol (ECP):
 * plain HTTP on port 8060, no pairing required when the TV's
 * "Network remote" control is enabled (Settings > System > Control).
 */
final class RokuBackend implements TvBackend {

    private final String host;
    private final int port;
    private volatile boolean connectedFlag;
    private String model = "";
    private String serial = "";
    private String mac = "";
    private final Map<String, String> appIdByName = new HashMap<>();
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();

    RokuBackend(String host, int port) {
        this.host = host;
        this.port = port;
    }

    @Override public String type() { return "roku"; }
    @Override public boolean isConnected() { return connectedFlag; }
    @Override public String model() { return model; }
    @Override public String deviceId() { return serial.isEmpty() ? ("roku@" + host) : serial; }
    @Override public String macAddress() { return mac; }

    private String url(String path) {
        return "http://" + host + ":" + port + path;
    }

    private String get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url(path)).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "GaneshTVRemote");
        boolean ok = false;
        try {
            int code = c.getResponseCode();
            StringBuilder sb = new StringBuilder();
            java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                try {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append("\n");
                } finally {
                    br.close();
                }
            }
            if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code + " on " + path);
            ok = true; // fully drained: connection returns to the keep-alive pool
            return sb.toString();
        } finally {
            if (!ok) c.disconnect();
        }
    }

    private void post(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url(path)).openConnection();
        c.setRequestMethod("POST");
        // Keys must fail fast: on the single-threaded sender a 5 s TV stall
        // backlogged every following key into a late burst.
        c.setConnectTimeout(2500);
        c.setReadTimeout(4000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Length", "0");
        boolean ok = false;
        try {
            int code = c.getResponseCode();
            // Drain the (tiny) response so the connection is reusable:
            // keep-alive saves a TCP handshake per keypress/text char.
            try {
                java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (in != null) {
                    byte[] buf = new byte[256];
                    while (in.read(buf) >= 0) { }
                    in.close();
                }
            } catch (Throwable ignored) { }
            if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code + " on " + path);
            ok = true;
        } finally {
            if (!ok) c.disconnect();
        }
    }

    @Override
    public void connect() throws Exception {
        String info = get("/query/device-info");
        model = tag(info, "model-name");
        serial = tag(info, "serial-number");
        mac = tag(info, "network-mac-address");
        if (mac.isEmpty()) mac = tag(info, "mac-address");
        try {
            String apps = get("/query/apps");
            Matcher m = Pattern.compile("<app\\s+[^>]*id=\"([^\"]+)\"[^>]*>([^<]+)</app>").matcher(apps);
            while (m.find()) {
                appIdByName.put(m.group(2).trim().toLowerCase(), m.group(1));
            }
        } catch (Throwable ignored) { }
        connectedFlag = true;
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + Pattern.quote(name) + ">([^<]*)</" + Pattern.quote(name) + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    @Override
    public void disconnect() {
        connectedFlag = false;
    }

    @Override
    public void heartbeat() throws Exception {
        get("/query/device-info");
    }

    private static String rokuKey(int androidCode) {
        switch (androidCode) {
            case 19: return "Up";
            case 20: return "Down";
            case 21: return "Left";
            case 22: return "Right";
            case 23: return "Select";
            case 66: return "Enter";
            case 4: return "Back";
            case 3: return "Home";
            case 82: return "Options";
            case 24: return "VolumeUp";
            case 25: return "VolumeDown";
            case 164: return "VolumeMute";
            case 26: return "PowerOff";
            case 224: return "PowerOn";
            case 85: return "PlayPause";
            case 89: return "Rev";
            case 90: return "Fwd";
            case 88: return "InstantReplay"; // prev-ish on Roku
            case 172: return "Home"; // Guide -> Home list
            case 166: return "ChannelUp";
            case 167: return "ChannelDown";
            case 111: return "Backspace";
            case 67: return "Backspace";
            default: return null;
        }
    }

    @Override
    public void sendKey(int androidCode) {
        String key = rokuKey(androidCode);
        if (key == null) return;
        // Network on a background thread (button taps arrive on the main thread).
        netExec.execute(() -> {
            try {
                post("/keypress/" + key);
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "roku keypress failed: " + t.getMessage());
            }
        });
    }

    @Override
    public void sendText(String text) {
        if (text == null) return;
        netExec.execute(() -> sendTextSync(text));
    }

    private void sendTextSync(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            String enc;
            if (ch == ' ') enc = "%20";
            else if (Character.isLetterOrDigit(ch)) enc = String.valueOf(ch);
            else {
                try {
                    enc = java.net.URLEncoder.encode(String.valueOf(ch), "UTF-8");
                } catch (Throwable ignored) {
                    enc = String.valueOf(ch);
                }
            }
            try {
                post("/keypress/Lit_" + enc);
            } catch (Throwable ignored) { }
        }
    }

    @Override
    public void launch(String pkgOrName) {
        String id = TextUtils.isEmpty(pkgOrName) ? "" : pkgOrName;
        String mapped = mapKnown(id);
        if (mapped != null) id = mapped;
        String found = null;
        for (Map.Entry<String, String> e : appIdByName.entrySet()) {
            if (e.getKey().contains(id.toLowerCase())) {
                found = e.getValue();
                break;
            }
        }
        if (found == null) {
            // pkg like com.google.android.youtube.tv -> search by segment
            String seg = id;
            int dot = seg.lastIndexOf('.');
            if (dot >= 0) seg = seg.substring(dot + 1);
            for (Map.Entry<String, String> e : appIdByName.entrySet()) {
                if (e.getKey().contains(seg.toLowerCase())) {
                    found = e.getValue();
                    break;
                }
            }
        }
        if (found == null) return;
        final String launchId = found;
        netExec.execute(() -> {
            try {
                post("/launch/" + launchId);
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "roku launch failed: " + t.getMessage());
            }
        });
    }

    private static String mapKnown(String pkg) {
        if (pkg == null) return null;
        switch (pkg) {
            case "com.google.android.youtube.tv": return "837";
            case "com.netflix.mediaclient": return "12";
            case "in.startv.hotstar": return "686522";
            default: return null;
        }
    }
}
