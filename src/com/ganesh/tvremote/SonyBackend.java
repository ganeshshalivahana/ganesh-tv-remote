package com.ganesh.tvremote;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sony Bravia (IRCC over HTTP SOAP, port 80) with a Pre-Shared Key.
 * Enable on the TV: Settings > Network > Home network setup > IP control
 * (auth: authentication by PSK) and set the same PSK here.
 */
final class SonyBackend implements TvBackend {

    private final String host;
    private final int port;
    private final String psk;
    private String model = "";
    private volatile boolean ok;
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();

    SonyBackend(String host, int port, String psk) {
        this.host = host;
        this.port = port;
        this.psk = psk == null ? "" : psk;
    }

    @Override public String type() { return "sony"; }
    @Override public boolean isConnected() { return ok; }
    @Override public String model() { return model; }
    @Override public String deviceId() { return "sony@" + host; }

    private String soap(String serviceUrn, String action, String innerXml) throws Exception {
        return soap(serviceUrn, action, innerXml, 5000, 8000);
    }

    private String soap(String serviceUrn, String action, String innerXml,
                        int connectTimeoutMs, int readTimeoutMs) throws Exception {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:" + action + " xmlns:u=\"urn:schemas-sony-com:service:" + serviceUrn + ":1\">"
                + innerXml
                + "</u:" + action + ">"
                + "</s:Body></s:Envelope>";
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + "/soapapi").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(connectTimeoutMs);
        c.setReadTimeout(readTimeoutMs);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/xml; charset=UTF-8");
        c.setRequestProperty("SOAPACTION", "\"urn:schemas-sony-com:service:" + serviceUrn + ":1#" + action + "\"");
        if (!psk.isEmpty()) c.setRequestProperty("X-Auth-PSK", psk);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = c.getOutputStream()) {
            os.write(bytes);
        }
        int code = c.getResponseCode();
        StringBuilder sb = new StringBuilder();
        java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in != null) {
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
        }
        c.disconnect();
        if (code < 200 || code >= 300) throw new java.io.IOException("Sony HTTP " + code + " (wrong PSK?)");
        return sb.toString();
    }

    @Override
    public void connect() throws Exception {
        String resp = soap("System", "X_GetSystemInformation", "");
        Matcher m = Pattern.compile("<ModelName>([^<]+)</ModelName>").matcher(resp);
        if (m.find()) model = m.group(1).trim();
        if (model.isEmpty()) {
            m = Pattern.compile("<FriendlyName>([^<]+)</FriendlyName>").matcher(resp);
            if (m.find()) model = m.group(1).trim();
        }
        ok = true;
    }

    @Override
    public void disconnect() {
        ok = false;
    }

    @Override
    public void heartbeat() throws Exception {
        soap("System", "X_GetSystemInformation", "");
    }

    private static String irccCode(int androidCode) {
        switch (androidCode) {
            case 26: return "AAAAAQAAAAEAAABkAw=="; // Power
            case 224: return "AAAAAQAAAAEAAABkAw==";
            case 3: return "AAAAAQAAAAEAAAZgAw=="; // Home
            case 19: return "AAAAAQAAAAEAAAB0Aw=="; // Up
            case 20: return "AAAAAQAAAAEAAAB1Aw=="; // Down
            case 21: return "AAAAAQAAAAEAAAB2Aw=="; // Left
            case 22: return "AAAAAQAAAAEAAAB3Aw=="; // Right
            case 23: return "AAAAAQAAAAEAAABlAw=="; // Confirm/Enter
            case 66: return "AAAAAQAAAAEAAABlAw==";
            case 4: return "AAAAAQAAAAEAAABjAw=="; // Return/Back
            case 82: return "AAAAAgAAAJcAAABNAw=="; // Options/Menu (best effort)
            case 24: return "AAAAAQAAAAEAAABzAw=="; // Volume+
            case 25: return "AAAAAQAAAAEAAAB4Aw=="; // Volume-
            case 164: return "AAAAAQAAAAEAAABpAw=="; // Mute
            case 85: return "AAAAAgAAAJcAAAAoAw=="; // Play
            case 86: return "AAAAAgAAAJcAAAAaAw=="; // Stop (best effort)
            case 89: return "AAAAAmQAAABJAw=="; // Rewind (best effort)
            case 90: return "AAAAAmQAAABIAw=="; // FastForward (best effort)
            case 165: return "AAAAAQAAAAEAAABlAw=="; // Info -> Confirm fallback
            case 172: return "AAAAAQAAAAEAAAZgAw=="; // Guide -> Home fallback
            default: return null;
        }
    }

    @Override
    public void sendKey(int androidCode) {
        String code = irccCode(androidCode);
        if (code == null) return;
        // Network on a background thread (button taps arrive on the main thread).
        netExec.execute(() -> {
            try {
                // Fail fast on keys: a stalled TV must not backlog stale
                // keypresses on the single-threaded sender.
                soap("IRCC", "X_SendRemoteCommand", "<IRCCCode>" + code + "</IRCCCode>", 2500, 4000);
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "sony sendKey failed: " + t.getMessage());
            }
        });
    }

    @Override
    public void sendText(String text) {
        // IRCC has no text entry; ignore.
    }

    @Override
    public void launch(String pkgOrName) {
        // Sony app launch uses app-specific URIs via startApp; best effort for YouTube.
        if (pkgOrName == null) return;
        netExec.execute(() -> {
            try {
                if (pkgOrName.contains("youtube")) {
                    soap("AppControl", "X_StartApp",
                            "<AppURI>com.google.android.youtube.tv</AppURI><AppParam></AppParam>");
                }
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "sony launch failed: " + t.getMessage());
            }
        });
    }
}
