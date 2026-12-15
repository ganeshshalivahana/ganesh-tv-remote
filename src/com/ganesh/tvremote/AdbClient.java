package com.ganesh.tvremote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

import javax.crypto.Cipher;

/**
 * Minimal pure-Java ADB (Android Debug Bridge) client for talking to a
 * TV/box that exposes adbd on TCP port 5555 (classic network debugging).
 *
 * This is the same wire protocol the desktop `adb` tool uses:
 *   CNXN handshake -> AUTH (RSA sign token, then send public key once;
 *   the user approves on the TV screen) -> CNXN ok -> OPEN shell/exec.
 *
 * The RSA keypair is generated once and stored in app-private prefs, so
 * the TV only needs to approve this phone once (tick "always allow").
 * Treat this app like a physical remote: anyone holding the unlocked
 * phone can control the TV while it is connected.
 *
 * Transport (latency-critical): after the handshake a SINGLE reader
 * thread owns the socket input and demultiplexes packets to per-stream
 * queues by local id, ACKing WRTE packets immediately. Writers only
 * take a brief lock to flush a packet, so a slow screencap/shell exec
 * can never block key delivery. (The previous design had several
 * threads calling readPacket() on the same stream concurrently,
 * which corrupted packets and caused multi-second stalls.)
 *
 * Fast keys: on TVs with a uinput-style IR device (e.g. Pioneer runs
 * "sunxi-ir-uinput") a tiny resident daemon (assets/evinjectd, source
 * in native/evinject.c) holds the input node open and writes evdev
 * events from FIFO lines. A key then costs one `echo` builtin in the
 * persistent shell (~1-2 ms on the TV) instead of forking the JVM
 * `input` command (~1 s on a low-RAM TV). Any failure permanently
 * falls back to `input keyevent` via the persistent shell.
 */
final class AdbClient {

    private static final int A_CNXN = 0x4e584e43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_OPEN = 0x4e45504f; // "OPEN"
    private static final int A_OKAY = 0x59414b4f; // "OKAY"
    private static final int A_CLSE = 0x45534c43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"

    private static final int A_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 262144;

    // Correct DER DigestInfo prefix for SHA-1 (OID 1.3.14.3.2.26 = ...03 02 1a,
    // OCTET STRING length 0x14 = 20). Verified empirically: this TV's adbd
    // strictly DER-parses and rejects the 0x02/0x10 variant found in some
    // third-party ADB client code.
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    interface Callback {
        void onDone(boolean ok, String message);
    }

    interface BytesCallback {
        void onBytes(byte[] data, String error);
    }

    private final Context appCtx;
    // Small pool: demuxed streams make concurrent shell/exec/pull safe.
    // (Previously single-threaded, so a 1-2 s screencap blocked every
    // other async op behind it.)
    private final ExecutorService exec = Executors.newFixedThreadPool(4);
    /** Serializes socket writes and handshake/connect state changes only. */
    private final Object lock = new Object();
    private final Object shellOpenLock = new Object();

    // Persistent interactive shell for low-latency key/text commands.
    private final BlockingQueue<String> shellQueue = new LinkedBlockingQueue<>(64);
    private volatile boolean shellOpen = false;
    private volatile Stream shellStream = null;
    private volatile Thread shellWriterThread = null;

    // Demultiplexed streams (single reader thread) keyed by local id.
    private final ConcurrentHashMap<Integer, Stream> streams = new ConcurrentHashMap<>();
    private volatile int connGen = 0;

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private int remoteMaxPayload = 4096;
    // Atomic: openStream is called concurrently (probe thread, shell
    // writer, service loop). A duplicated id would misroute packets.
    private final AtomicInteger nextLocalId = new AtomicInteger(1);

    volatile boolean connected = false;
    private String lastHost = null;
    private int lastPort = 5555;
    volatile String remoteName = "";

    // ---- evdev fast-key state (see ensureEvdevFastPath) ----
    private static final String EV_BIN = "/data/local/tmp/evinjectd";
    private static final String EV_FIFO = "/data/local/tmp/evinject.fifo";
    private static final String EV_PIDFILE = "/data/local/tmp/evinjectd.pid";
    private static final String EV_NODEFILE = "/data/local/tmp/evinjectd.node";
    private static final String EV_SUPPID = "/data/local/tmp/evinject-sup.pid";
    private static final String EV_MOUSEFILE = "/data/local/tmp/evinjectd.mouse";
    /** Android keycode -> keylayout NAME (map values are filled from the TV's .kl). */
    private static final int[] EV_KEY_ANDROID = {
            3, 4, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25, 26, 66, 82, 85, 86, 87, 88, 89, 90,
            164, 166, 167, 172,
            29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41,
            42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54,
            59, 62, 55, 56, 69, 70, 76, 73, 74, 75, 71, 72, 68
    };
    private static final String[] EV_KEY_NAMES = {
            "HOME", "BACK", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_CENTER",
            "VOLUME_UP", "VOLUME_DOWN", "POWER", "ENTER", "MENU",
            "MEDIA_PLAY_PAUSE", "MEDIA_STOP", "MEDIA_NEXT", "MEDIA_PREVIOUS",
            "MEDIA_REWIND", "MEDIA_FAST_FORWARD",
            "VOLUME_MUTE", "CHANNEL_UP", "CHANNEL_DOWN", "GUIDE",
            "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
            "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z",
            "SHIFT_LEFT", "SPACE", "COMMA", "PERIOD", "MINUS", "EQUALS",
            "SLASH", "BACKSLASH", "SEMICOLON", "APOSTROPHE",
            "LEFT_BRACKET", "RIGHT_BRACKET", "GRAVE"
    };

    private volatile boolean fastKeysReady = false;
    private volatile boolean mouseReady = false;
    private volatile String evdevNode = null;
    private volatile Map<Integer, Integer> evdevMap = null;
    private final AtomicBoolean evdevProbing = new AtomicBoolean(false);
    private final Object evdevChainLock = new Object();
    /** Bumped on external disconnects so a stale probe thread aborts.
     *  Internal fresh reconnects (probe's own shellFresh) do not bump it. */
    private volatile int probeAbortGen = 0;

    AdbClient(Context c) {
        this.appCtx = c.getApplicationContext();
    }

    // ------------------------------------------------------------------ keys

    private KeyPair loadOrCreateKeyPair() throws Exception {
        SharedPreferences sp = appCtx.getSharedPreferences("adb_key", Context.MODE_PRIVATE);
        String saved = sp.getString("private_pkcs8_b64", null);
        if (saved != null) {
            try {
                byte[] der = Base64.decode(saved, Base64.NO_WRAP);
                RSAPrivateKey priv = (RSAPrivateKey) KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(der));
                // CRITICAL: derive the public key FROM the private key (CRT
                // params) instead of trusting a separately stored public key.
                // A mismatched stored pair (e.g. prefs write interrupted by
                // force-stop on first run) previously caused signatures that
                // never verify against the pubkey sent to the TV.
                java.security.interfaces.RSAPrivateCrtKey crt =
                        (java.security.interfaces.RSAPrivateCrtKey) priv;
                RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                        .generatePublic(new java.security.spec.RSAPublicKeySpec(
                                crt.getModulus(), crt.getPublicExponent()));
                android.util.Log.i("TVRemote", "loaded keypair, derived pubkey head="
                        + new String(publicKeyBytes(new KeyPair(pub, priv)), StandardCharsets.US_ASCII).substring(0, 44));
                return new KeyPair(pub, priv);
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "stored keypair unusable (" + t + "), regenerating");
            }
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        sp.edit()
                .putString("private_pkcs8_b64", Base64.encodeToString(kp.getPrivate().getEncoded(), Base64.NO_WRAP))
                .putString("public_x509_b64", Base64.encodeToString(kp.getPublic().getEncoded(), Base64.NO_WRAP))
                .commit();
        return kp;
    }

    private byte[] signToken(KeyPair kp, byte[] token) throws Exception {
        // NOTE (verified empirically against this TV's adbd): the 20-byte AUTH
        // token IS the expected SHA-1 digest. Signing prefix+token directly is
        // accepted; signing prefix+SHA1(token) is rejected by adbd.
        byte[] digestInfo = new byte[SHA1_DIGEST_INFO_PREFIX.length + token.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.length, token.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, kp.getPrivate());
        return cipher.doFinal(digestInfo);
    }

    /** Android adbkey.pub text format: base64(524-byte RSAPublicKey struct) + " ganesh@tvremote". */
    private byte[] publicKeyBytes(KeyPair kp) {
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        BigInteger n = pub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(2048).pow(2).mod(n);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeU32LE(bos, 64);
        writeU32LE(bos, n0inv.longValue());
        try {
            bos.write(toLittleEndian256(n));
            bos.write(toLittleEndian256(rr));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        writeU32LE(bos, pub.getPublicExponent().longValue());
        String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        return (b64 + " ganesh@tvremote\0").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] toLittleEndian256(BigInteger val) {
        byte[] be = val.toByteArray();
        byte[] le = new byte[256];
        int copyLen = Math.min(256, be.length);
        for (int i = 0; i < copyLen; i++) {
            le[i] = be[be.length - 1 - i];
        }
        return le;
    }

    private static void writeU32LE(ByteArrayOutputStream bos, long v) {
        bos.write((int) (v & 0xff));
        bos.write((int) ((v >> 8) & 0xff));
        bos.write((int) ((v >> 16) & 0xff));
        bos.write((int) ((v >> 24) & 0xff));
    }

    // ------------------------------------------------------------------ wire

    private static final class Packet {
        int cmd, arg0, arg1;
        byte[] data = new byte[0];
    }

    private void sendPacket(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        if (data == null) data = new byte[0];
        CRC32 crc = new CRC32();
        crc.update(data);
        byte[] header = new byte[24];
        putU32(header, 0, cmd);
        putU32(header, 4, arg0);
        putU32(header, 8, arg1);
        putU32(header, 12, data.length);
        putU32(header, 16, (int) crc.getValue());
        putU32(header, 20, cmd ^ 0xffffffff);
        synchronized (lock) {
            OutputStream o = out;
            if (o == null) throw new IOException("socket closed");
            o.write(header);
            o.write(data);
            o.flush();
        }
    }

    private static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >> 8) & 0xff);
        b[off + 2] = (byte) ((v >> 16) & 0xff);
        b[off + 3] = (byte) ((v >> 24) & 0xff);
    }

    private static int getU32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8) | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private Packet readPacket(InputStream src) throws IOException {
        byte[] header = new byte[24];
        readFully(src, header, 0, 24);
        Packet p = new Packet();
        p.cmd = getU32(header, 0);
        p.arg0 = getU32(header, 4);
        p.arg1 = getU32(header, 8);
        int len = getU32(header, 12);
        if (len < 0 || len > 64 * 1024 * 1024) throw new IOException("bad packet length " + len);
        p.data = new byte[len];
        if (len > 0) readFully(src, p.data, 0, len);
        return p;
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int r = in.read(b, off + read, len - read);
            if (r < 0) throw new IOException("connection closed");
            read += r;
        }
    }

    /** One demultiplexed ADB stream. The single reader thread fills inbox. */
    private static final class Stream {
        final int localId;
        final boolean discard; // shell stream: ACK + drop payloads
        volatile int remoteId = -1;
        volatile boolean failed = false;
        volatile boolean closedByRemote = false;
        final BlockingQueue<Packet> inbox = new LinkedBlockingQueue<>();

        Stream(int localId, boolean discard) {
            this.localId = localId;
            this.discard = discard;
        }
    }

    private static Packet clsePacket() {
        Packet p = new Packet();
        p.cmd = A_CLSE;
        return p;
    }

    /** Caller should hold lock (reentrant if it already does). */
    private void closeQuietly() {
        closeQuietlyInternal(true);
    }

    private void closeQuietlyInternal(boolean abortProbe) {
        synchronized (lock) {
            if (abortProbe) probeAbortGen++;
            connGen++;
            connected = false;
            shellOpen = false;
            shellStream = null;
            shellQueue.clear();
            fastKeysReady = false;
            mouseReady = false;
            Packet clse = clsePacket();
            for (Stream s : streams.values()) {
                s.failed = true;
                s.inbox.offer(clse);
            }
            streams.clear();
            try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
            socket = null;
            in = null;
            out = null;
        }
    }

    private void failAllStreams(int gen) {
        if (gen != connGen) return;
        probeAbortGen++;
        connected = false;
        shellOpen = false;
        shellStream = null;
        shellQueue.clear();
        fastKeysReady = false;
        mouseReady = false;
        Packet clse = clsePacket();
        for (Stream s : streams.values()) {
            s.failed = true;
            s.inbox.offer(clse);
        }
        streams.clear();
    }

    /** The ONLY thread that reads from the socket after the handshake. */
    private void readerLoop(int gen, DataInputStream src) {
        android.util.Log.i("TVRemote", "adb reader start gen=" + gen);
        try {
            while (gen == connGen) {
                Packet p = readPacket(src);
                Stream s = streams.get(p.arg1);
                if (s == null) continue;
                if (p.cmd == A_OKAY) {
                    if (s.remoteId < 0) s.remoteId = p.arg0;
                    if (!s.discard) s.inbox.offer(p);
                } else if (p.cmd == A_WRTE) {
                    try { sendPacket(A_OKAY, s.localId, p.arg0, null); } catch (Throwable ignored) { }
                    if (!s.discard) s.inbox.offer(p);
                } else if (p.cmd == A_CLSE) {
                    s.closedByRemote = true;
                    streams.remove(p.arg1, s);
                    if (s == shellStream) {
                        shellStream = null;
                        shellOpen = false;
                    }
                    if (!s.discard) s.inbox.offer(p);
                    try { sendPacket(A_CLSE, s.localId, p.arg0, null); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) {
            // socket closed / IO error: fall through to fail streams
        }
        if (gen == connGen) failAllStreams(gen);
        android.util.Log.i("TVRemote", "adb reader exit gen=" + gen);
    }

    private Stream openStream(String service, boolean discard) throws Exception {
        if (!isConnected()) throw new IOException("not connected");
        Stream s = new Stream(nextLocalId.getAndIncrement(), discard);
        streams.put(s.localId, s);
        try {
            sendPacket(A_OPEN, s.localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
            long deadline = System.currentTimeMillis() + 10000;
            if (discard) {
                while (s.remoteId < 0) {
                    if (s.failed) throw new IOException("connection lost opening " + service);
                    if (s.closedByRemote) throw new IOException("stream refused: " + service);
                    if (System.currentTimeMillis() > deadline) throw new IOException("open timeout: " + service);
                    Thread.sleep(5);
                }
            } else {
                while (true) {
                    Packet p = s.inbox.poll(200, TimeUnit.MILLISECONDS);
                    if (p == null) {
                        if (s.failed) throw new IOException("connection lost opening " + service);
                        if (System.currentTimeMillis() > deadline) throw new IOException("open timeout: " + service);
                        continue;
                    }
                    if (p.cmd == A_OKAY) break;
                    if (p.cmd == A_CLSE) throw new IOException("stream refused: " + service);
                }
            }
        } catch (Throwable t) {
            streams.remove(s.localId, s);
            try { sendPacket(A_CLSE, s.localId, Math.max(0, s.remoteId), null); } catch (Throwable ignored) { }
            if (t instanceof Exception) throw (Exception) t;
            throw new IOException(t);
        }
        return s;
    }

    private void closeStream(Stream s) {
        if (s == null) return;
        streams.remove(s.localId, s);
        if (s == shellStream) {
            shellStream = null;
            shellOpen = false;
        }
        try { sendPacket(A_CLSE, s.localId, Math.max(0, s.remoteId), null); } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------------ connect

    void connect(String host, int port, Callback cb) {
        exec.execute(() -> {
            String err = null;
            boolean ok = false;
            try {
                synchronized (lock) {
                    closeQuietly();
                    connectLocked(host, port);
                }
                ok = true;
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.toString();
                closeQuietly();
            }
            final boolean fOk = ok;
            final String fErr = err;
            mainPost(() -> cb.onDone(fOk, fOk ? "Connected to " + remoteName : ("Connect failed: " + fErr)));
        });
    }

    private void connectLocked(String host, int port) throws Exception {
        lastHost = host;
        lastPort = port;
        Exception last = null;
        for (int attempt = 0; attempt < 3 && !connected; attempt++) {
            try {
                socket = new Socket();
                bindToWifi(socket);
                socket.connect(new InetSocketAddress(host, port), 3000);
                socket.setSoTimeout(20000);
                socket.setTcpNoDelay(true);
                in = new DataInputStream(socket.getInputStream());
                out = socket.getOutputStream();
                DataInputStream src = in;

                KeyPair kp = loadOrCreateKeyPair();
                byte[] banner = "host::GaneshTVRemote\0".getBytes(StandardCharsets.US_ASCII);
                sendPacket(A_CNXN, A_VERSION, MAX_PAYLOAD, banner);

                // State machine (matches adbd):
                //  token -> sign -> token -> send pubkey (TV prompts user)
                //        -> token (after approval) -> sign again -> CNXN
                boolean sentSignature = false;
                boolean sentPubkey = false;
                android.util.Log.i("TVRemote", "handshake attempt " + attempt + " cnxn banner sent");
                for (int i = 0; i < 16; i++) {
                    Packet p = readPacket(src);
                    android.util.Log.i("TVRemote", "packet cmd=0x" + Integer.toHexString(p.cmd) + " arg0=" + p.arg0 + " len=" + p.data.length + " sentSig=" + sentSignature + " sentPub=" + sentPubkey);
                    if (p.cmd == A_CNXN) {
                        remoteMaxPayload = p.arg1 > 0 ? p.arg1 : 4096;
                        remoteName = new String(p.data, StandardCharsets.UTF_8).replaceAll("\0.*$", "");
                        connected = true;
                        // Reader thread blocks indefinitely; dead peers are
                        // detected via read failure / write failure, not timeout.
                        socket.setSoTimeout(0);
                        final int gen = ++connGen;
                        Thread rt = new Thread(() -> readerLoop(gen, src), "adb-reader");
                        rt.setDaemon(true);
                        rt.start();
                        startProbeAsync();
                        return;
                    } else if (p.cmd == A_AUTH) {
                        if (p.arg0 == 3) {
                            // server explicitly requests the public key
                            android.util.Log.i("TVRemote", "sending pubkey (server request), len=" + publicKeyBytes(kp).length);
                            sendPacket(A_AUTH, 3, 0, publicKeyBytes(kp));
                            sentPubkey = true;
                            socket.setSoTimeout(20000); // adbd sends nothing after approval: timeout -> reconnect -> sign
                        } else if (p.arg0 == 1) {
                            if (!sentSignature) {
                                sentSignature = true;
                                byte[] sig = signToken(kp, p.data);
                                android.util.Log.i("TVRemote", "sending signature len=" + sig.length);
                                sendPacket(A_AUTH, 2, 0, sig);
                            } else if (!sentPubkey) {
                                sentPubkey = true;
                                byte[] pub = publicKeyBytes(kp);
                                android.util.Log.i("TVRemote", "sending pubkey len=" + pub.length + " FULL=" + new String(pub, StandardCharsets.US_ASCII));
                                sendPacket(A_AUTH, 3, 0, pub);
                                socket.setSoTimeout(20000); // adbd sends nothing after approval: timeout -> reconnect -> sign
                            } else {
                                android.util.Log.i("TVRemote", "token after pubkey: signing again");
                                sendPacket(A_AUTH, 2, 0, signToken(kp, p.data));
                            }
                        } else {
                            android.util.Log.i("TVRemote", "unexpected AUTH arg0=" + p.arg0 + ", sending pubkey");
                            sendPacket(A_AUTH, 3, 0, publicKeyBytes(kp));
                            sentPubkey = true;
                            socket.setSoTimeout(20000);
                        }
                    } else {
                        throw new IOException("unexpected packet 0x" + Integer.toHexString(p.cmd));
                    }
                }
                throw new IOException("handshake timed out (did you allow this phone on the TV?)");
            } catch (Exception e) {
                last = e;
                closeQuietly();
                if (attempt == 2) break;
                Thread.sleep(600);
            }
        }
        throw last != null ? last : new IOException("connect failed");
    }

    boolean isConnected() {
        return connected && socket != null && socket.isConnected() && !socket.isClosed();
    }

    /**
     * Bind the socket to Wi-Fi before connecting so a device-wide VPN
     * (e.g. Cloudflare WARP, source 172.16.0.2) cannot capture/block
     * LAN traffic to the TV. Best effort: falls back to default routing.
     */
    private void bindToWifi(Socket s) {
        try {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities cap = cm.getNetworkCapabilities(n);
                if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    n.bindSocket(s);
                    return;
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Synchronous connect for the background service loop. Returns true if connected. */
    boolean connectSync(String host, int port) {
        synchronized (lock) {
            if (isConnected()) return true;
            try {
                connectLocked(host, port);
                return connected;
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "connectSync failed: " + t.getMessage());
                closeQuietly();
                return false;
            }
        }
    }

    /** Drop the socket immediately (next connectSync will re-handshake). */
    void invalidate() {
        closeQuietly();
    }

    void disconnect() {
        exec.execute(() -> closeQuietly());
    }

    // ------------------------------------------------------------------ remote shell / exec

    /** Runs a shell command on the TV and returns its stdout text. */
    String shell(String command) throws Exception {
        byte[] data = execStream("shell:" + command, true);
        return new String(data, StandardCharsets.UTF_8);
    }

    /** Runs an exec service and returns raw bytes (e.g. screencap PNG). */
    byte[] execRaw(String service) throws Exception {
        return execStream(service, false);
    }

    private byte[] execStream(String service, boolean textShell) throws Exception {
        Stream s = openStream(service, false);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            long deadline = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < deadline) {
                Packet p = s.inbox.poll(200, TimeUnit.MILLISECONDS);
                if (p == null) {
                    if (s.failed) throw new IOException("connection lost during " + service);
                    continue;
                }
                if (p.cmd == A_WRTE) {
                    bos.write(p.data);
                } else if (p.cmd == A_OKAY) {
                    // stray ack, ignore
                } else if (p.cmd == A_CLSE) {
                    break;
                }
            }
        } finally {
            closeStream(s);
        }
        return bos.toByteArray();
    }

    /**
     * Pull a file from the TV via the ADB sync protocol.
     * Returns false if the file exceeds maxBytes or transfer fails.
     */
    boolean pullFileSync(String remotePath, java.io.File outFile, long maxBytes) throws Exception {
        // No fresh reconnect: with single-reader demux a sync stream on
        // the live connection is reliable (verified via evinjectd pushes).
        if (!isConnected()) throw new IOException("not connected");
        Stream s = openStream("sync:", false);
        try {
            SyncStream sync = new SyncStream(s);
            ByteArrayOutputStream reqBuf = new ByteArrayOutputStream();
            reqBuf.write("RECV".getBytes(StandardCharsets.US_ASCII));
            byte[] lenBytes = new byte[4];
            putU32(lenBytes, 0, remotePath.length() + 1);
            reqBuf.write(lenBytes);
            reqBuf.write((remotePath + "\0").getBytes(StandardCharsets.UTF_8));
            sync.writePacket(reqBuf.toByteArray());
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                long total = 0;
                while (true) {
                    byte[] header = sync.readFully(8);
                    String id = new String(header, 0, 4, StandardCharsets.US_ASCII);
                    int len = getU32(header, 4);
                    if ("DONE".equals(id)) break;
                    if (!"DATA".equals(id)) throw new IOException("sync pull: unexpected " + id);
                    if (total + len > maxBytes) throw new IOException("file too large");
                    byte[] chunk = sync.readFully(len);
                    fos.write(chunk);
                    total += len;
                }
            }
            return true;
        } finally {
            closeStream(s);
        }
    }

    /** Push a local file to the TV via the ADB sync protocol (0644). */
    boolean pushFileSync(java.io.File localFile, String remotePath) throws Exception {
        return pushFileSyncInternal(localFile, remotePath, false);
    }

    private boolean pushFileSyncInternal(java.io.File localFile, String remotePath, boolean freshFirst) throws Exception {
        if (freshFirst) reconnectFreshLocked();
        if (!isConnected()) throw new IOException("not connected");
        Stream s = openStream("sync:", false);
        try {
            SyncStream sync = new SyncStream(s);
            String dest = remotePath + ",33188";
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            head.write("SEND".getBytes(StandardCharsets.US_ASCII));
            byte[] lb = new byte[4];
            putU32(lb, 0, dest.length());
            head.write(lb);
            head.write(dest.getBytes(StandardCharsets.UTF_8));
            sync.writePacket(head.toByteArray());
            try (java.io.FileInputStream fis = new java.io.FileInputStream(localFile)) {
                byte[] buf = new byte[32768];
                int r;
                while ((r = fis.read(buf)) >= 0) {
                    ByteArrayOutputStream pkt = new ByteArrayOutputStream();
                    pkt.write("DATA".getBytes(StandardCharsets.US_ASCII));
                    byte[] ll = new byte[4];
                    putU32(ll, 0, r);
                    pkt.write(ll);
                    pkt.write(buf, 0, r);
                    sync.writePacket(pkt.toByteArray());
                }
            }
            ByteArrayOutputStream done = new ByteArrayOutputStream();
            done.write("DONE".getBytes(StandardCharsets.US_ASCII));
            done.write(new byte[]{0, 0, 0, 0});
            sync.writePacket(done.toByteArray());
            return true;
        } finally {
            closeStream(s);
        }
    }

    private final class SyncStream {
        private final Stream s;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        SyncStream(Stream s) {
            this.s = s;
        }

        void writePacket(byte[] data) throws Exception {
            sendPacket(A_WRTE, s.localId, s.remoteId, data);
            // wait for OKAY ack (reader ACKs incoming WRTE; adbd ACKs ours)
            long deadline = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < deadline) {
                Packet p = s.inbox.poll(200, TimeUnit.MILLISECONDS);
                if (p == null) {
                    if (s.failed) throw new IOException("connection lost");
                    continue;
                }
                if (p.cmd == A_OKAY) return;
                if (p.cmd == A_WRTE) {
                    buffer.write(p.data);
                } else if (p.cmd == A_CLSE) {
                    throw new IOException("sync closed by device");
                }
            }
            throw new IOException("sync write ack timeout");
        }

        byte[] readFully(int n) throws Exception {
            long deadline = System.currentTimeMillis() + 30000;
            while (buffer.size() < n) {
                Packet p = s.inbox.poll(200, TimeUnit.MILLISECONDS);
                if (p == null) {
                    if (s.failed) throw new IOException("connection lost");
                    if (System.currentTimeMillis() > deadline) throw new IOException("sync read timeout");
                    continue;
                }
                if (p.cmd == A_WRTE) {
                    buffer.write(p.data);
                } else if (p.cmd == A_CLSE) {
                    throw new IOException("sync closed early");
                }
                // OKAY stray ack: ignore
            }
            byte[] all = buffer.toByteArray();
            byte[] out = java.util.Arrays.copyOf(all, n);
            buffer.reset();
            buffer.write(all, n, all.length - n);
            return out;
        }
    }

    void pullAsync(String remotePath, java.io.File outFile, long maxBytes, Callback cb) {
        exec.execute(() -> {
            boolean ok = true;
            String msg = "";
            try {
                if (!pullFileSync(remotePath, outFile, maxBytes)) ok = false;
            } catch (Throwable t) {
                ok = false;
                msg = t.getMessage() != null ? t.getMessage() : t.toString();
                if (!isConnected()) closeQuietly();
            }
            final boolean fOk = ok;
            final String fMsg = msg;
            mainPost(() -> cb.onDone(fOk, fMsg));
        });
    }

    void pushAsync(java.io.File localFile, String remotePath, Callback cb) {
        exec.execute(() -> {
            boolean ok = true;
            String msg = "";
            try {
                if (!pushFileSync(localFile, remotePath)) ok = false;
            } catch (Throwable t) {
                ok = false;
                msg = t.getMessage() != null ? t.getMessage() : t.toString();
                if (!isConnected()) closeQuietly();
            }
            final boolean fOk = ok;
            final String fMsg = msg;
            mainPost(() -> cb.onDone(fOk, fMsg));
        });
    }

    /** Close and re-handshake on a fresh socket (first stream on a connection
     *  delivers output reliably on this TV's adbd; reused streams lag). */
    private void reconnectFreshLocked() throws Exception {
        if (lastHost == null) throw new IOException("no known TV endpoint yet");
        synchronized (lock) {
            // Internal reconnect (e.g. probe's shellFresh): do not abort probe.
            closeQuietlyInternal(false);
            connectLocked(lastHost, lastPort);
        }
    }

    /**
     * Run a shell command on a FRESH connection and return stdout.
     * This TV's adbd delivers output/CLSE very slowly on reused-stream
     * execs (observed multi-second/30 s stalls), while the first stream
     * on a fresh connection returns promptly — the same reason the
     * original code used fresh connections for output fetches.
     */
    private String shellFresh(String command) throws Exception {
        reconnectFreshLocked();
        return shell(command);
    }

    private void ensureConnectedSync() throws Exception {
        if (isConnected()) return;
        if (lastHost == null) throw new IOException("not connected");
        connectSync(lastHost, lastPort);
        if (!isConnected()) throw new IOException("not connected");
    }

    /** Run a service (shell:/exec:) on the live demuxed connection.
     *  (Name kept for callers; the old fresh-reconnect-per-call churn is
     *  gone now that a single reader thread demultiplexes streams.) */
    void execFreshAsync(String service, BytesCallback cb) {
        exec.execute(() -> {
            try {
                ensureConnectedSync();
                byte[] data = execStream(service, false);
                mainPost(() -> cb.onBytes(data, null));
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "execFreshAsync failed service=" + service + " err=" + t);
                if (!isConnected()) closeQuietly();
                String m = t.getMessage() != null ? t.getMessage() : t.toString();
                mainPost(() -> cb.onBytes(null, m));
            }
        });
    }

    boolean isShellAlive() {
        Stream s = shellStream;
        return shellOpen && s != null && !s.failed && !s.closedByRemote && isConnected();
    }

    /** Queue a line for the persistent shell (used for keyevents/text: fast path). */
    void sendLine(String cmd) {
        ensureShellWriter();
        if (!shellQueue.offer(cmd)) {
            shellQueue.poll();
            shellQueue.offer(cmd);
        }
    }

    /** Synchronous variant used by the service heartbeat. */
    void sendLineSync(String cmd) throws Exception {
        ensureShellOpen();
        Stream s = shellStream;
        if (s == null || s.failed || s.closedByRemote) throw new IOException("shell stream failed");
        sendPacket(A_WRTE, s.localId, s.remoteId, (cmd + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void ensureShellWriter() {
        if (shellWriterThread != null && shellWriterThread.isAlive()) return;
        synchronized (this) {
            if (shellWriterThread != null && shellWriterThread.isAlive()) return;
            Thread th = new Thread(this::shellWriterLoop, "adb-shell-writer");
            th.setDaemon(true);
            shellWriterThread = th;
            th.start();
        }
    }

    private void shellWriterLoop() {
        while (true) {
            String cmd;
            try {
                cmd = shellQueue.take();
            } catch (InterruptedException e) {
                return;
            }
            int tries = 0;
            while (true) {
                try {
                    ensureShellOpen();
                    Stream s = shellStream;
                    if (s == null || s.failed || s.closedByRemote) {
                        throw new IOException("shell stream stale");
                    }
                    sendPacket(A_WRTE, s.localId, s.remoteId,
                            (cmd + "\n").getBytes(StandardCharsets.UTF_8));
                    break;
                } catch (Throwable e) {
                    shellOpen = false;
                    Stream s = shellStream;
                    if (s != null && (s.failed || s.closedByRemote)) shellStream = null;
                    android.util.Log.w("TVRemote", "shell write failed (" + e + "), retrying");
                    if (++tries >= 3) break;
                    try { Thread.sleep(150); } catch (InterruptedException ignored) { return; }
                }
            }
        }
    }

    private void ensureShellOpen() throws Exception {
        Stream cur = shellStream;
        if (cur != null && shellOpen && !cur.failed && !cur.closedByRemote && isConnected()) return;
        synchronized (shellOpenLock) {
            cur = shellStream;
            if (cur != null && shellOpen && !cur.failed && !cur.closedByRemote && isConnected()) return;
            if (!isConnected()) reconnectFreshLocked();
            Stream s = openStream("shell:", true);
            shellStream = s;
            shellOpen = true;
            android.util.Log.i("TVRemote", "persistent shell open local=" + s.localId + " remote=" + s.remoteId);
        }
    }

    void shellAsync(String command, Callback cb) {
        exec.execute(() -> {
            boolean ok = true;
            String msg = "";
            try {
                shell(command);
            } catch (Throwable t) {
                ok = false;
                msg = t.getMessage() != null ? t.getMessage() : t.toString();
                if (!isConnected()) closeQuietly();
            }
            final boolean fOk = ok;
            final String fMsg = msg;
            mainPost(() -> cb.onDone(fOk, fMsg));
        });
    }

    void execAsync(String service, BytesCallback cb) {
        exec.execute(() -> {
            try {
                byte[] data = execRaw(service);
                mainPost(() -> cb.onBytes(data, null));
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "execAsync failed service=" + service + " err=" + t);
                if (!isConnected()) closeQuietly();
                String m = t.getMessage() != null ? t.getMessage() : t.toString();
                mainPost(() -> cb.onBytes(null, m));
            }
        });
    }

    // ------------------------------------------------------------------ evdev fast keys

    private void startProbeAsync() {
        if (!evdevProbing.compareAndSet(false, true)) return;
        Thread th = new Thread(() -> {
            try {
                // Let RemoteService.tryOne's serial/MAC verification execs
                // finish on this connection first; probe's fresh
                // reconnects would otherwise race them.
                try { Thread.sleep(2500); } catch (InterruptedException ignored) { return; }
                ensureEvdevFastPath();
            } finally {
                evdevProbing.set(false);
            }
        }, "evdev-probe");
        th.setDaemon(true);
        th.start();
    }

    /**
     * Probe the TV for an injectable uinput device + its keylayout, make
     * sure the resident evinjectd daemon is running against it, and only
     * then enable the fast path. Runs on a background thread after every
     * (re)connect; cached probe results survive reconnects and just
     * re-verify the daemon. All failures leave fastKeysReady=false and
     * keys fall back to `input keyevent` (correct, just slower).
     */
    private void ensureEvdevFastPath() {
        final int abort0 = probeAbortGen;
        try {
            if (abort0 != probeAbortGen || !isConnected()) return;
            String node = evdevNode;
            Map<Integer, Integer> map = evdevMap;
            if (node != null && map != null) {
                if (checkDaemonAlive(node)) {
                    fastKeysReady = true;
                    android.util.Log.i("TVRemote", "evdev fast keys ON (cached probe, daemon alive) node=" + node);
                    return;
                }
                if (abort0 != probeAbortGen || !isConnected()) return;
                if (ensureDaemonChain(node)) {
                    if (abort0 != probeAbortGen) { fastKeysReady = false; return; }
                    fastKeysReady = true;
                    android.util.Log.i("TVRemote", "evdev fast keys ON (cached probe, daemon restarted) node=" + node);
                    return;
                }
                android.util.Log.w("TVRemote", "evdev daemon restart with cached node failed, re-probing");
                evdevNode = null;
                evdevMap = null;
                fastKeysReady = false;
                if (abort0 != probeAbortGen || !isConnected()) return;
            }

            // Full probe: find a *uinput* input device (evdev writes to
            // real hardware devices like sunxi-ir are ignored by the
            // kernel; writes to the uinput virtual device are injected).
            String ge = shellFresh("getevent -p 2>/dev/null");
            String foundNode = null;
            String foundName = null;
            String[] lines = ge.split("\n");
            for (int i = 0; i < lines.length; i++) {
                Matcher m = Pattern.compile("add device \\d+: (/dev/input/event\\d+)").matcher(lines[i]);
                if (!m.find()) continue;
                String candNode = m.group(1);
                String candName = "";
                if (i + 1 < lines.length) {
                    Matcher nm = Pattern.compile("name:\\s*\"([^\"]+)\"").matcher(lines[i + 1]);
                    if (nm.find()) candName = nm.group(1);
                }
                if (candName.toLowerCase(Locale.US).contains("uinput")) {
                    foundNode = candNode;
                    foundName = candName;
                    break;
                }
            }
            if (foundNode == null) {
                android.util.Log.i("TVRemote", "evdev probe: no uinput device, staying on input binary");
                return;
            }
            if (abort0 != probeAbortGen || !isConnected()) return;

            String kl = shellFresh("cat /system/usr/keylayout/" + foundName + ".kl 2>/dev/null; "
                    + "cat /vendor/usr/keylayout/" + foundName + ".kl 2>/dev/null; "
                    + "cat /odm/usr/keylayout/" + foundName + ".kl 2>/dev/null");
            Map<String, Integer> byName = new HashMap<>();
            for (String ln : kl.split("\n")) {
                Matcher km = Pattern.compile("^\\s*key\\s+(\\d+)\\s+([A-Z0-9_]+)").matcher(ln.trim());
                if (km.find()) byName.put(km.group(2), Integer.parseInt(km.group(1)));
            }
            Map<Integer, Integer> built = new HashMap<>();
            for (int i = 0; i < EV_KEY_NAMES.length; i++) {
                Integer ev = byName.get(EV_KEY_NAMES[i]);
                if (ev != null) built.put(EV_KEY_ANDROID[i], ev);
            }
            int[] essential = {19, 20, 21, 22, 23}; // DPAD_UP/DOWN/LEFT/RIGHT/CENTER
            for (int c : essential) {
                if (!built.containsKey(c)) {
                    android.util.Log.w("TVRemote", "evdev probe: kl for " + foundName + " lacks DPAD keys, staying on input binary");
                    return;
                }
            }
            evdevMap = built;
            evdevNode = foundNode;
            if (abort0 != probeAbortGen || !isConnected()) return;
            if (ensureDaemonChain(foundNode)) {
                if (abort0 != probeAbortGen) { fastKeysReady = false; return; }
                fastKeysReady = true;
                android.util.Log.i("TVRemote", "evdev fast keys ENABLED node=" + foundNode + " device=" + foundName + " keys=" + built.size());
            } else {
                fastKeysReady = false;
                android.util.Log.w("TVRemote", "evdev daemon start failed, staying on input binary");
            }
        } catch (Throwable t) {
            fastKeysReady = false;
            android.util.Log.w("TVRemote", "evdev probe failed: " + t);
        }
    }

    private boolean checkDaemonAlive(String node) {
        try {
            String out = shellFresh("p=$(cat " + EV_PIDFILE + " 2>/dev/null); "
                    + "n=$(cat " + EV_NODEFILE + " 2>/dev/null); "
                    + "echo \"DNODE:$n\"; "
                    + "if [ -n \"$p\" ] && grep -aq evinjectd /proc/$p/cmdline 2>/dev/null; then echo DALIVE:1; else echo DALIVE:0; fi; "
                    + "m=$(cat " + EV_MOUSEFILE + " 2>/dev/null); echo \"MOUSE:$m\"");
            boolean alive = out.contains("DALIVE:1") && out.contains("DNODE:" + node);
            mouseReady = alive && out.contains("MOUSE:ok");
            return alive;
        } catch (Throwable t) {
            mouseReady = false;
            return false;
        }
    }

    boolean isFastKeysReady() {
        return fastKeysReady && evdevMap != null;
    }

    /** True when the daemon's virtual mouse device was created on the TV. */
    boolean isMouseReady() {
        return fastKeysReady && mouseReady;
    }

    /** (Re)starts the supervisor+daemon chain for node. Returns true if daemon is up.
     *  Serialized on evdevChainLock; uses fresh-connection execs (see shellFresh). */
    private boolean ensureDaemonChain(String node) {
        synchronized (evdevChainLock) {
            try {
                // Kill any previous chain incarnation (marker-checked so a
                // stale pidfile after a TV reboot can't kill an innocent pid;
                // the supervisor's cmdline contains "evinjectd" in its script),
                // then report the on-TV binary size for the push decision.
                String pre = shellFresh("for f in " + EV_PIDFILE + " " + EV_SUPPID + "; do "
                        + "p=$(cat $f 2>/dev/null); "
                        + "if [ -n \"$p\" ] && grep -aq evinjectd /proc/$p/cmdline 2>/dev/null; then kill $p 2>/dev/null; echo killed:$p; fi; done; "
                        + "chmod 755 " + EV_BIN + " 2>/dev/null; "
                        + "stat -c %s " + EV_BIN + " 2>/dev/null; echo PREOK");
                android.util.Log.i("TVRemote", "evdev chain pre: " + pre.trim().replace("\n", " | "));
                Thread.sleep(300);

                byte[] bin = readAssetBytes("evinjectd");
                if (bin == null) return false;
                String sz = "";
                for (String ln : pre.split("\n")) {
                    String t = ln.trim();
                    if (t.matches("\\d+")) sz = t;
                }
                if (!String.valueOf(bin.length).equals(sz)) {
                    File tmp = new File(appCtx.getCacheDir(), "evinjectd");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(bin);
                    }
                    // Push on the current (fresh) connection, no reconnect.
                    if (!pushFileSyncInternal(tmp, EV_BIN, false)) {
                        android.util.Log.w("TVRemote", "evinjectd push failed");
                        return false;
                    }
                    android.util.Log.i("TVRemote", "evdev chain pushed evinjectd " + bin.length + "B");
                }
                // Launch the binary supervisor via the persistent shell.
                // It daemonizes itself (own session); we then idle briefly
                // with NO socket activity before the wait-check's fresh
                // reconnect. Launching via a one-shot exec instead loses
                // the child to adbd teardown (stream CLSE / socket close
                // catches it before setsid on this loaded TV, long before
                // it can write pidfiles - verified empirically).
                sendLine("nohup " + EV_BIN + " sup " + node + " " + EV_FIFO + " "
                        + EV_PIDFILE + " " + EV_NODEFILE + " " + EV_SUPPID
                        + " >/data/local/tmp/evinject-sup.log 2>&1 &");
                android.util.Log.i("TVRemote", "evdev chain launch sent via persistent shell");
                Thread.sleep(700);
                String out = shellFresh("i=0; while [ $i -lt 20 ]; do "
                        + "p=$(cat " + EV_PIDFILE + " 2>/dev/null); n=$(cat " + EV_NODEFILE + " 2>/dev/null); "
                        + "if [ -n \"$p\" ] && [ \"$n\" = \"" + node + "\" ] && grep -aq evinjectd /proc/$p/cmdline 2>/dev/null; then echo UP:$p; break; fi; "
                        + "i=$((i+1)); sleep 0.2; done; echo WAITDONE");
                android.util.Log.i("TVRemote", "evdev chain launch: " + out.trim().replace("\n", " | "));
                return out.contains("UP:");
            } catch (Throwable t) {
                android.util.Log.w("TVRemote", "ensureDaemonChain failed: " + t);
                return false;
            }
        }
    }

    /**
     * Heartbeat-time daemon health check (called from RemoteService loop).
     * Restarts the chain if the daemon died; if the cached node no longer
     * works (TV reboot renumbered /dev/input/eventN) clears the cache and
     * re-probes from scratch. Never throws into the heartbeat path.
     */
    void verifyEvdevDaemon() {
        // Never race a running probe (its fresh reconnects would also
        // suppress/retrigger probes confusingly). Taking the probing
        // flag here also suppresses probe launches from our own
        // shellFresh reconnects while we work.
        if (!evdevProbing.compareAndSet(false, true)) return;
        boolean reprobe = false;
        try {
            synchronized (evdevChainLock) {
                if (evdevMap == null || evdevNode == null) return;
                if (!isConnected()) return;
                if (checkDaemonAlive(evdevNode)) {
                    fastKeysReady = true;
                    return;
                }
                fastKeysReady = false;
                android.util.Log.w("TVRemote", "evdev daemon not alive at heartbeat, restarting");
                if (ensureDaemonChain(evdevNode)) {
                    fastKeysReady = true;
                    return;
                }
                evdevNode = null;
                evdevMap = null;
                reprobe = true;
            }
        } catch (Throwable ignored) { }
        finally {
            evdevProbing.set(false);
        }
        if (reprobe) startProbeAsync();
    }

    private byte[] readAssetBytes(String name) {
        try (InputStream is = appCtx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        } catch (Throwable t) {
            android.util.Log.w("TVRemote", "asset read failed " + name + ": " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------ key dispatch

    void keyevent(int code) {
        Map<Integer, Integer> m = evdevMap;
        if (fastKeysReady && m != null) {
            Integer ev = m.get(code);
            if (ev != null) {
                // exec 3<> opens the FIFO O_RDWR (never blocks, even if the
                // daemon is mid-restart); echo is a shell builtin (~1 ms).
                sendLine("exec 3<>" + EV_FIFO + "; echo " + ev + " >&3; exec 3>&-");
                return;
            }
        }
        sendLine("input keyevent " + code);
    }

    void keyeventLongPress(int code) {
        Map<Integer, Integer> m = evdevMap;
        if (fastKeysReady && m != null) {
            Integer ev = m.get(code);
            if (ev != null) {
                sendLine("exec 3<>" + EV_FIFO + "; echo L " + ev + " 600 >&3; exec 3>&-");
                return;
            }
        }
        sendLine("input keyevent --longpress " + code);
    }

    /** Relative mouse move via the daemon's virtual mouse (counts, post-acceleration on TV). */
    void mouseMove(int dx, int dy) {
        if ((dx != 0 || dy != 0) && isMouseReady()) {
            sendLine("exec 3<>" + EV_FIFO + "; echo M " + dx + " " + dy + " >&3; exec 3>&-");
        }
    }

    void mouseClick(boolean rightButton) {
        if (isMouseReady()) {
            sendLine("exec 3<>" + EV_FIFO + "; echo " + (rightButton ? "R" : "C") + " >&3; exec 3>&-");
        }
    }

    void mouseWheel(int steps) {
        if (steps != 0 && isMouseReady()) {
            sendLine("exec 3<>" + EV_FIFO + "; echo W " + steps + " >&3; exec 3>&-");
        }
    }

    void text(String text) {
        Map<Integer, Integer> m = evdevMap;
        if (fastKeysReady && m != null) {
            String line = buildTypedLine(text, m);
            if (line != null) {
                sendLine(line);
                return;
            }
        }
        String escaped = text.replace("\\", "\\\\").replace("'", "'\\''").replace("\n", " ");
        sendLine("input text '" + escaped + "'");
    }

    /** Whole string typed as daemon key events in ONE shell line
     *  (typ. ~50 ms) instead of JVM `input text` fork (~1 s on TV).
     *  Returns null if any char/shift is unmappable (caller falls back). */
    private String buildTypedLine(String text, Map<Integer, Integer> m) {
        Integer shiftEv = m.get(59); // SHIFT_LEFT
        StringBuilder sb = new StringBuilder("exec 3<>").append(EV_FIFO).append("; ");
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            Integer ev = null;
            boolean shift = false;
            if (c >= 'a' && c <= 'z') ev = m.get(29 + (c - 'a'));
            else if (c >= 'A' && c <= 'Z') { ev = m.get(29 + (c - 'A')); shift = true; }
            else if (c >= '0' && c <= '9') ev = m.get(c == '0' ? 7 : 7 + (c - '0'));
            else if (c == ' ' || c == '\n') ev = m.get(62);
            else if (c == ',') ev = m.get(55);
            else if (c == '.') ev = m.get(56);
            else if (c == '-') ev = m.get(69);
            else if (c == '=') ev = m.get(70);
            else if (c == '/') ev = m.get(76);
            else if (c == '\\') ev = m.get(73);
            else if (c == ';') ev = m.get(74);
            else if (c == '\'') ev = m.get(75);
            else if (c == '[') ev = m.get(71);
            else if (c == ']') ev = m.get(72);
            else if (c == '`') ev = m.get(68);
            else if (c == '_') { ev = m.get(69); shift = true; }
            else if (c == '+') { ev = m.get(70); shift = true; }
            else if (c == '!') { ev = m.get(8); shift = true; }
            else if (c == '@') { ev = m.get(9); shift = true; }
            else if (c == '#') { ev = m.get(10); shift = true; }
            else if (c == '$') { ev = m.get(11); shift = true; }
            else if (c == '%') { ev = m.get(12); shift = true; }
            else if (c == '^') { ev = m.get(13); shift = true; }
            else if (c == '&') { ev = m.get(14); shift = true; }
            else if (c == '*') { ev = m.get(15); shift = true; }
            else if (c == '(') { ev = m.get(16); shift = true; }
            else if (c == ')') { ev = m.get(7); shift = true; }
            else if (c == ':') { ev = m.get(74); shift = true; }
            else if (c == '"') { ev = m.get(75); shift = true; }
            else if (c == '<') { ev = m.get(55); shift = true; }
            else if (c == '>') { ev = m.get(56); shift = true; }
            else if (c == '?') { ev = m.get(76); shift = true; }
            else if (c == '{') { ev = m.get(71); shift = true; }
            else if (c == '}') { ev = m.get(72); shift = true; }
            else if (c == '|') { ev = m.get(73); shift = true; }
            else if (c == '~') { ev = m.get(68); shift = true; }
            if (ev == null) return null;
            if (shift && shiftEv == null) return null;
            if (shift) sb.append("echo D ").append(shiftEv).append(" >&3; ");
            sb.append("echo ").append(ev).append(" >&3; ");
            if (shift) sb.append("echo U ").append(shiftEv).append(" >&3; ");
            any = true;
        }
        if (!any) return null;
        sb.append("exec 3>&-");
        return sb.toString();
    }

    void launchPackage(String pkg, String category) {
        sendLine("monkey -p " + pkg + " -c " + category + " 1 >/dev/null 2>&1");
    }

    private static void mainPost(Runnable r) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(r);
    }

    // kept for potential file saving helpers
    @SuppressWarnings("unused")
    private static void writeAll(FileOutputStream fos, byte[] data) throws IOException {
        fos.write(data);
    }

    @SuppressWarnings("unused")
    private static byte[] signUnused(RSAPrivateKey k, byte[] d) {
        return Arrays.copyOf(d, d.length);
    }
}
