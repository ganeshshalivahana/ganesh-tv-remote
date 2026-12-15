package com.ganesh.tvremote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import android.util.Base64;
import java.util.List;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal WebSocket client (RFC6455) for TV remote protocols
 * (Samsung Tizen wss, LG webOS ws). Supports text frames, ping/pong,
 * fragmentation and masked client frames. No external dependencies.
 */
final class WsClient {

    interface Listener {
        void onMessage(String text);
        void onClosed(String reason);
    }

    private Socket socket;
    private OutputStream out;
    private InputStream in;
    private volatile boolean open;
    private Thread reader;
    private Listener listener;
    private final Object writeLock = new Object();
    private final SecureRandom random = new SecureRandom();

    void setListener(Listener l) {
        listener = l;
    }

    void connect(String url) throws Exception {
        // url like ws://192.168.x.x:3000/ or wss://192.168.x.x:8001/api/v2/channels/x
        boolean tls = url.startsWith("wss://");
        String rest = url.substring(tls ? 6 : 5);
        String hostPort = rest;
        String path = "/";
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            hostPort = rest.substring(0, slash);
            path = rest.substring(slash);
        }
        String host = hostPort;
        int port = tls ? 443 : 80;
        int colon = hostPort.lastIndexOf(':');
        if (colon >= 0) {
            host = hostPort.substring(0, colon);
            port = Integer.parseInt(hostPort.substring(colon + 1));
        }

        Socket plain = new Socket(host, port);
        plain.setSoTimeout(30000);
        if (tls) {
            // Samsung/LG TVs use self-signed certificates on the LAN; the
            // pairing token/PIN afterwards is the actual authentication.
            TrustManager trustAll = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{trustAll}, new SecureRandom());
            SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = plain;
        }
        socket.setSoTimeout(0);
        out = socket.getOutputStream();
        in = new BufferedInputStream(socket.getInputStream());

        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostPort + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        synchronized (writeLock) {
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
        // read handshake response headers
        String headers = readHeaders(in);
        if (!headers.contains("101")) {
            closeInternal();
            throw new java.io.IOException("websocket upgrade refused: " + firstLine(headers));
        }
        open = true;
        reader = new Thread(this::readLoop, "ws-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private static String firstLine(String headers) {
        int nl = headers.indexOf('\n');
        return nl >= 0 ? headers.substring(0, nl).trim() : headers;
    }

    private String readHeaders(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] tail = new byte[4];
        int b;
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while ((b = in.read()) != -1) {
            bos.write(b);
            if (b == end[matched]) {
                matched++;
                if (matched == 4) break;
            } else {
                matched = (b == '\r') ? 1 : 0;
            }
            if (bos.size() > 65536) break;
        }
        return bos.toString("ISO-8859-1");
    }

    boolean isOpen() {
        return open && socket != null && !socket.isClosed();
    }

    private final java.util.concurrent.ExecutorService sendExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    void sendText(String text) {
        // Socket writes must never run on the main thread (StrictMode kills
        // them silently on some builds): queue onto a writer thread in-order.
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        sendExec.execute(() -> sendFrame(0x1, payload));
    }

    private void sendFrame(int opcode, byte[] payload) {
        if (!open) return;
        try {
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            // Exact-size frame assembled in one buffer (was BAOS + a
            // copy + per-byte writes): header + mask + masked payload.
            int len = payload.length;
            int hdrLen = len < 126 ? 2 : (len <= 0xffff ? 4 : 10);
            byte[] frame = new byte[hdrLen + 4 + len];
            frame[0] = (byte) (0x80 | opcode);
            int p = 1;
            if (len < 126) {
                frame[p++] = (byte) (0x80 | len);
            } else if (len <= 0xffff) {
                frame[p++] = (byte) (0x80 | 126);
                frame[p++] = (byte) ((len >> 8) & 0xff);
                frame[p++] = (byte) (len & 0xff);
            } else {
                frame[p++] = (byte) (0x80 | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) frame[p++] = (byte) ((l >> (8 * i)) & 0xff);
            }
            System.arraycopy(mask, 0, frame, p, 4);
            p += 4;
            for (int i = 0; i < len; i++) frame[p + i] = (byte) (payload[i] ^ mask[i & 3]);
            synchronized (writeLock) {
                out.write(frame);
                out.flush();
            }
        } catch (Throwable ignored) {
            closeInternal();
        }
    }

    private void readLoop() {
        StringBuilder fragmented = null;
        try {
            while (open) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = (readByte() << 8) | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask, 0, 4);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload, 0, (int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                }
                switch (opcode) {
                    case 0x9: // ping -> pong
                        sendFrame(0xA, payload);
                        break;
                    case 0xA: // pong ignore
                        break;
                    case 0x8: // close
                        open = false;
                        break;
                    case 0x1: // text
                    case 0x2: // binary (treat as text for our protocols)
                    case 0x0: { // continuation
                        String chunk = new String(payload, StandardCharsets.UTF_8);
                        if (opcode != 0x0) fragmented = new StringBuilder();
                        if (fragmented == null) fragmented = new StringBuilder();
                        fragmented.append(chunk);
                        if (fin) {
                            String msg = fragmented.toString();
                            fragmented = null;
                            if (listener != null) listener.onMessage(msg);
                        }
                        break;
                    }
                    default:
                        break;
                }
                if (!open) break;
            }
        } catch (Throwable ignored) {
        } finally {
            boolean wasOpen = open;
            open = false;
            try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
            if (wasOpen && listener != null) {
                try { listener.onClosed("closed"); } catch (Throwable ignored) { }
            }
        }
    }

    private int readByte() throws java.io.IOException {
        int b = in.read();
        if (b < 0) throw new java.io.IOException("eof");
        return b;
    }

    private void readFully(byte[] buf, int off, int len) throws java.io.IOException {
        int read = 0;
        while (read < len) {
            int r = in.read(buf, off + read, len - read);
            if (r < 0) throw new java.io.IOException("eof");
            read += r;
        }
    }

    void close() {
        try { sendFrame(0x8, new byte[0]); } catch (Throwable ignored) { }
        sendExec.shutdownNow();
        closeInternal();
    }

    private void closeInternal() {
        open = false;
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
    }

    // helper for callers that need raw socket streams only
    static List<String> unused() {
        return new ArrayList<>();
    }
}
