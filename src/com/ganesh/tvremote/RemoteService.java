package com.ganesh.tvremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Lifetime connection service.
 *
 * Keeps the ADB connection to the paired TV alive permanently:
 *  - auto-discovers the TV via mDNS (_adb._tcp) whenever the cached
 *    IP fails, so DHCP address changes do not matter;
 *  - verifies the TV serial number after connecting (learned on first
 *    successful connect) so it never drives a different device;
 *  - heartbeats every 20 s and reconnects with backoff automatically;
 *  - runs as a foreground service (persistent notification) so Android
 *    does not kill it in the background, and restarts after phone reboot
 *    via BootReceiver.
 *
 * The TV-side pairing (RSA key in the TV's adb_keys) and the TV's
 * "Network debugging" developer option are one-time settings that
 * persist across reboots on both devices.
 */
public final class RemoteService extends Service {

    private static final String CHANNEL = "tv_remote";
    private static final int NOTIF_ID = 1;

    static volatile RemoteService instance;
    static volatile String stateText = "Starting…";
    static volatile boolean manualOff = false;
    /** Master switch: when false the service does no discovery/connecting at all. */
    static volatile boolean autoEnabled = true;
    static volatile String backendType = "adb";
    static volatile TvBackend currentBackend = null;

    private static AdbClient sharedClient;

    static synchronized AdbClient client(Context c) {
        if (sharedClient == null) sharedClient = new AdbClient(c);
        return sharedClient;
    }

    private AdbClient adb;
    private volatile boolean running;
    private Thread loopThread;
    private final Object wakeLock = new Object();
    private String lastNotifText = "";

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        autoEnabled = getSharedPreferences("state", MODE_PRIVATE)
                .getBoolean("auto_connect_enabled", true);
        backendType = getSharedPreferences("state", MODE_PRIVATE)
                .getString("backend_type", "adb");
        adb = client(this);
        createChannel();
        startForeground(NOTIF_ID, buildNotification(stateText));
        running = true;
        loopThread = new Thread(this::runLoop, "tv-remote-loop");
        loopThread.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        synchronized (wakeLock) { wakeLock.notifyAll(); }
        try { adb.disconnect(); } catch (Throwable ignored) { }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** Master toggle: ON = search & connect automatically; OFF = fully idle (disconnected). */
    static void setAutoEnabled(Context c, boolean on) {
        c.getSharedPreferences("state", MODE_PRIVATE).edit()
                .putBoolean("auto_connect_enabled", on).apply();
        autoEnabled = on;
        if (on) {
            manualOff = false;
            if (instance != null) {
                instance.wake();
            } else {
                start(c);
            }
        } else {
            if (instance != null) {
                try { instance.adb.disconnect(); } catch (Throwable ignored) { }
                if (currentBackend != null) {
                    try { currentBackend.disconnect(); } catch (Throwable ignored) { }
                    currentBackend = null;
                }
                instance.setState("Auto-connect OFF");
                instance.wake();
            }
        }
    }

    /** Switches protocol family (adb/roku/samsung/lg/sony) and reconnects. */
    static void setBackendType(Context c, String type) {
        SharedPreferences sp = c.getSharedPreferences("state", MODE_PRIVATE);
        sp.edit().putString("backend_type", type).remove("active_serial").apply();
        backendType = type;
        int dp = defaultPort(type);
        sp.edit().putString("tv_port", String.valueOf(dp)).apply();
        if (instance != null) {
            try { instance.adb.disconnect(); } catch (Throwable ignored) { }
            if (currentBackend != null) {
                try { currentBackend.disconnect(); } catch (Throwable ignored) { }
                currentBackend = null;
            }
            instance.wake();
        }
    }

    static void dispatchKey(Context c, int code) {
        if ("adb".equals(backendType)) { client(c).keyevent(code); return; }
        TvBackend b = currentBackend;
        if (b != null && b.isConnected()) b.sendKey(code);
    }

    static void dispatchText(Context c, String text) {
        if ("adb".equals(backendType)) { client(c).text(text); return; }
        TvBackend b = currentBackend;
        if (b != null && b.isConnected()) b.sendText(text);
    }

    static void dispatchLaunch(Context c, String pkg, String category) {
        if ("adb".equals(backendType)) { client(c).launchPackage(pkg, category); return; }
        TvBackend b = currentBackend;
        if (b != null && b.isConnected()) b.launch(pkg);
    }

    static void submitLgPin(Context c, String pin) {
        TvBackend b = currentBackend;
        if (b instanceof LgBackend) ((LgBackend) b).submitPin(pin);
    }

    /** UI entry point: (re)connect now to host:port (also saved as preferred). */
    static void requestConnectNow(Context c, String host, int port) {
        if (!autoEnabled) {
            // Auto-connect toggle is OFF: save preference only, do not search/connect.
            c.getSharedPreferences("state", MODE_PRIVATE).edit()
                    .putString("tv_ip", host).putString("tv_port", String.valueOf(port)).apply();
            return;
        }
        c.getSharedPreferences("state", MODE_PRIVATE).edit()
                .putString("tv_ip", host).putString("tv_port", String.valueOf(port)).apply();
        manualOff = false;
        if (instance != null) {
            instance.wake();
        } else {
            start(c);
        }
    }

    /** Selects which TV (by serial) the service should stay connected to. */
    static void selectProfile(Context c, String serial) {
        selectProfile(c, serial, null, null, -1);
    }

    static void selectProfile(Context c, String serial, String type, String host, int port) {
        SharedPreferences sp = c.getSharedPreferences("state", MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit().putString("active_serial", serial);
        if (type != null && !type.isEmpty()) {
            ed.putString("backend_type", type);
            backendType = type;
        }
        if (host != null && !host.isEmpty()) ed.putString("tv_ip", host);
        if (port > 0) ed.putString("tv_port", String.valueOf(port));
        ed.apply();
        manualOff = false;
        if (instance != null) {
            try { instance.adb.disconnect(); } catch (Throwable ignored) { }
            if (currentBackend != null) {
                try { currentBackend.disconnect(); } catch (Throwable ignored) { }
                currentBackend = null;
            }
            instance.wake();
        } else {
            start(c);
        }
    }
    static void manualDisconnect(Context c) {
        manualOff = true;
        if (instance != null) {
            try { instance.adb.disconnect(); } catch (Throwable ignored) { }
            if (currentBackend != null) {
                try { currentBackend.disconnect(); } catch (Throwable ignored) { }
                currentBackend = null;
            }
            instance.setState("Disconnected");
            instance.wake();
        }
    }

    static void start(Context c) {
        try {
            Intent i = new Intent(c, RemoteService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable ignored) { }
    }

    private void wake() {
        synchronized (wakeLock) { wakeLock.notifyAll(); }
    }

    private void setState(String text) {
        stateText = text;
        if (!text.equals(lastNotifText)) {
            lastNotifText = text;
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
            } catch (Throwable ignored) { }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL, "TV Remote connection", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Shows when Ganesh TV Remote is connected to your TV");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Ganesh TV Remote")
                .setContentText(text)
                .setOngoing(true)
                .build();
    }

    private void startFg(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    // ------------------------------------------------------------------ loop

    private void runLoop() {
        int fails = 0;
        while (running) {
            try {
                if (!autoEnabled) {
                    setState("Auto-connect OFF");
                    synchronized (wakeLock) { wakeLock.wait(1000); }
                    continue;
                }
                if (manualOff) {
                    setState("Disconnected");
                    synchronized (wakeLock) { wakeLock.wait(1000); }
                    continue;
                }
                if (!"adb".equals(backendType)) {
                    if (currentBackend == null || !currentBackend.isConnected()) {
                        setState("Searching for TV\u2026");
                        if (connectNonAdb()) {
                            fails = 0;
                        } else {
                            backoff(fails++);
                        }
                    } else {
                        try {
                            currentBackend.heartbeat();
                            checkSchedules();
                        } catch (Throwable t) {
                            try { currentBackend.disconnect(); } catch (Throwable ignored) { }
                            currentBackend = null;
                            backoff(fails++);
                        }
                        synchronized (wakeLock) { wakeLock.wait(20000); }
                    }
                    continue;
                }
                if (!adb.isConnected()) {
                    setState("Searching for TV…");
                    String hp = tryConnect();
                    if (hp == null) {
                        backoff(fails++);
                        continue;
                    }
                    fails = 0;
                    setState("Connected");
                } else {
                    // heartbeat
                    try {
                        adb.sendLineSync("echo ok");
                        // Keep the evdev fast-key daemon alive (restart if it
                        // died; re-probe if the cached input node went stale).
                        adb.verifyEvdevDaemon();
                        checkSchedules();
                    } catch (Throwable t) {
                        adb.invalidate();
                        continue;
                    }
                    synchronized (wakeLock) { wakeLock.wait(20000); }
                }
            } catch (InterruptedException e) {
                // wake() called: loop around immediately
            } catch (Throwable t) {
                try { adb.invalidate(); } catch (Throwable ignored) { }
                try { backoff(fails++); } catch (InterruptedException ignored) { }
            }
        }
    }

    private void backoff(int fails) throws InterruptedException {
        long ms = Math.min(30000L, 2000L << Math.min(fails, 4));
        synchronized (wakeLock) { wakeLock.wait(ms); }
    }

    /** Try cached IP first, then mDNS discovery. Returns "host:port" on verified success. */
    private String tryConnect() throws Exception {
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        String cachedIp = sp.getString("tv_ip", "");
        int cachedPort = parsePort(sp.getString("tv_port", "5555"));
        List<String[]> candidates = new ArrayList<>();
        if (!cachedIp.isEmpty()) candidates.add(new String[]{cachedIp, String.valueOf(cachedPort)});

        for (String[] c : candidates) {
            if (tryOne(c[0], Integer.parseInt(c[1]))) return c[0] + ":" + c[1];
            if (!running) return null;
        }

        // Wake-on-LAN attempt, then retry the cached address once.
        SharedPreferences sp2 = getSharedPreferences("state", MODE_PRIVATE);
        String mac = sp2.getString("tv_mac", "");
        if (!mac.isEmpty() && !candidates.isEmpty()) {
            setState("Waking TV (network)…");
            sendWol(this, mac);
            try { synchronized (wakeLock) { wakeLock.wait(3000); } } catch (InterruptedException ignored) { }
            for (String[] c : candidates) {
                if (tryOne(c[0], Integer.parseInt(c[1]))) return c[0] + ":" + c[1];
                if (!running) return null;
            }
        }

        setState("Searching Wi-Fi for TV…");
        List<String[]> found = discover(7000);
        for (String[] ep : found) {
            String key = ep[0] + ":" + ep[1];
            boolean dup = false;
            for (String[] c : candidates) if ((c[0] + ":" + c[1]).equals(key)) dup = true;
            if (dup) continue;
            if (tryOne(ep[0], Integer.parseInt(ep[1]))) return key;
            if (!running) return null;
        }

        // Fallback for phones whose NSD/mDNS stack drops _adb._tcp resolves
        // (observed on Samsung Android 12): sweep the subnet for port 5555.
        // tryOne verifies the TV serial, so a wrong host can't be adopted.
        setState("Scanning Wi-Fi for TV\u2026");
        for (String host : scanSubnet("adb")) {
            try {
                if (tryOne(host, 5555)) return host + ":5555";
            } catch (Throwable ignored) { }
            if (!running) return null;
        }
        return null;
    }

    private boolean tryOne(String host, int port) {
        try {
            setState("Connecting to " + host + ":" + port + "…");
            if (!adb.connectSync(host, port)) return false;
            // verify it is OUR tv (serial learned on first good connect)
            String serial = "";
            String model = "";
            try {
                // Single combined call: this TV's adbd lags output on reused
                // shell streams, so gather everything in the FIRST stream
                // after connect (serial / model / MAC, one per line).
                String info = adb.shell("getprop ro.serialno; getprop ro.product.model; "
                        + "cat /sys/class/net/eth0/address 2>/dev/null; cat /sys/class/net/wlan0/address 2>/dev/null");
                String[] lines = info.split("\n");
                if (lines.length > 0) serial = lines[0].trim();
                if (lines.length > 1) model = lines[1].trim();
                if (lines.length > 2) {
                    java.util.regex.Matcher mm = java.util.regex.Pattern
                            .compile("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}").matcher(info);
                    if (mm.find()) {
                        getSharedPreferences("state", MODE_PRIVATE).edit()
                                .putString("tv_mac", mm.group().toLowerCase(java.util.Locale.US)).apply();
                    }
                }
            } catch (Throwable ignored) { }
            SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
            // learn MAC first (for profile + Wake-on-LAN)
            String mac = sp.getString("tv_mac", "");
            try {
                String macOut = adb.shell("cat /sys/class/net/eth0/address 2>/dev/null; cat /sys/class/net/wlan0/address 2>/dev/null");
                java.util.regex.Matcher mm = java.util.regex.Pattern
                        .compile("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}").matcher(macOut);
                if (mm.find()) mac = mm.group().toLowerCase(java.util.Locale.US);
            } catch (Throwable ignored) { }
            // desired TV: explicit profile selection wins, else last-connected serial
            String desired = sp.getString("active_serial", "");
            if (desired.isEmpty()) desired = sp.getString("tv_serial", "");
            if (!serial.isEmpty()) {
                // learn/update this TV's profile (serial|model|ip|port|mac)
                java.util.Set<String> profs = new java.util.HashSet<>(sp.getStringSet("tv_profiles", new java.util.HashSet<>()));
                final String sSerial = serial;
                profs.removeIf(s -> s.startsWith(sSerial + "|"));
                profs.add(serial + "|" + safe(model) + "|" + host + "|" + port + "|" + mac + "|adb");
                sp.edit().putStringSet("tv_profiles", profs)
                        .putString("tv_serial", serial)
                        .putString("tv_mac", mac).apply();
                if (desired.isEmpty()) desired = serial;
            }
            if (!desired.isEmpty() && !serial.isEmpty() && !desired.equals(serial)) {
                setState("Found " + (model.isEmpty() ? serial : model) + " — not the selected TV");
                adb.invalidate();
                return false;
            }
            sp.edit().putString("tv_ip", host).putString("tv_port", String.valueOf(port)).apply();
            setState(model.isEmpty() ? ("Connected to " + host) : ("Connected to " + model));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.replace("|", "/").trim();
    }

    /** Sends a Wake-on-LAN magic packet for mac (best effort). */
    static void sendWol(Context ctx, String mac) {
        try {
            byte[] macBytes = new byte[6];
            String[] parts = mac.split(":");
            if (parts.length != 6) return;
            for (int i = 0; i < 6; i++) macBytes[i] = (byte) Integer.parseInt(parts[i], 16);
            byte[] payload = new byte[102];
            for (int i = 0; i < 6; i++) payload[i] = (byte) 0xff;
            for (int i = 0; i < 16; i++) System.arraycopy(macBytes, 0, payload, 6 + i * 6, 6);
            java.net.DatagramSocket sock = new java.net.DatagramSocket();
            sock.setBroadcast(true);
            java.util.List<java.net.InetAddress> targets = new java.util.ArrayList<>();
            targets.add(java.net.InetAddress.getByName("255.255.255.255"));
            SharedPreferences sp = ctx.getSharedPreferences("state", MODE_PRIVATE);
            String ip = sp.getString("tv_ip", "");
            if (ip != null && ip.contains(".")) {
                targets.add(java.net.InetAddress.getByName(ip.substring(0, ip.lastIndexOf('.') + 1) + "255"));
                targets.add(java.net.InetAddress.getByName(ip));
            }
            for (java.net.InetAddress a : targets) {
                for (int port : new int[]{9, 7}) {
                    sock.send(new java.net.DatagramPacket(payload, payload.length, a, port));
                }
            }
            sock.close();
        } catch (Throwable ignored) { }
    }

    private void executeAction(String action) throws Exception {
        if ("adb".equals(backendType)) {
            if ("youtube".equals(action)) {
                adb.shell("monkey -p com.google.android.youtube.tv -c android.intent.category.LEANBACK_LAUNCHER 1 >/dev/null 2>&1");
            } else if ("goodnight".equals(action)) {
                adb.shell("input keyevent 3");
                Thread.sleep(900);
                adb.shell("input keyevent 26");
            } else if ("power".equals(action)) {
                adb.shell("input keyevent 26");
            }
        } else {
            TvBackend b = currentBackend;
            if (b == null || !b.isConnected()) return;
            if ("youtube".equals(action)) {
                b.launch("com.google.android.youtube.tv");
            } else if ("goodnight".equals(action)) {
                b.sendKey(3);
                Thread.sleep(900);
                b.sendKey(26);
            } else if ("power".equals(action)) {
                b.sendKey(26);
            }
        }
    }

    private boolean connectNonAdb() {
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        String type = backendType;
        int port = parsePort(sp.getString("tv_port", String.valueOf(defaultPort(type))));
        String cached = sp.getString("tv_ip", "");
        if (!cached.isEmpty() && tryBackend(cached, port)) return true;
        if (!running) return false;
        String mac = sp.getString("tv_mac", "");
        if (!mac.isEmpty() && !cached.isEmpty()) {
            setState("Waking TV (network)\u2026");
            sendWol(this, mac);
            try { synchronized (wakeLock) { wakeLock.wait(3000); } } catch (InterruptedException ignored) { }
            if (tryBackend(cached, port)) return true;
            if (!running) return false;
        }
        setState("Searching Wi-Fi for TV\u2026");
        List<String> found = scanSubnet(type);
        for (String h : found) {
            if (tryBackend(h, port)) return true;
            if (!running) return false;
        }
        return false;
    }

    private boolean tryBackend(String host, int port) {
        TvBackend b = createBackend(host, port);
        if (b == null) return false;
        currentBackend = b; // LG PIN submission needs this during connect()
        try {
            b.connect();
        } catch (Throwable t) {
            try { b.disconnect(); } catch (Throwable ignored) { }
            if (currentBackend == b) currentBackend = null;
            android.util.Log.w("TVRemote", "backend connect failed " + backendType + "@" + host + ": " + t.getMessage());
            return false;
        }
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        String devId = b.deviceId();
        String mac = b.macAddress();
        if (mac == null || mac.isEmpty()) mac = sp.getString("tv_mac", "");
        try {
            java.util.Set<String> profs = new java.util.HashSet<>(sp.getStringSet("tv_profiles", new java.util.HashSet<>()));
            final String sid = devId;
            profs.removeIf(s -> s.startsWith(sid + "|"));
            profs.add(devId + "|" + safe(b.model()) + "|" + host + "|" + port + "|" + mac + "|" + backendType);
            SharedPreferences.Editor ed = sp.edit().putStringSet("tv_profiles", profs);
            if (!mac.isEmpty()) ed.putString("tv_mac", mac);
            ed.apply();
        } catch (Throwable ignored) { }
        String desired = sp.getString("active_serial", "");
        if (!desired.isEmpty() && devId != null && !desired.equals(devId)) {
            try { b.disconnect(); } catch (Throwable ignored) { }
            if (currentBackend == b) currentBackend = null;
            setState("Found " + (b.model().isEmpty() ? devId : b.model()) + " \u2014 not the selected TV");
            return false;
        }
        sp.edit().putString("tv_ip", host).putString("tv_port", String.valueOf(port)).apply();
        setState(b.model().isEmpty() ? ("Connected to " + host) : ("Connected to " + b.model()));
        return true;
    }

    private TvBackend createBackend(String host, int port) {
        SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
        switch (backendType) {
            case "roku": return new RokuBackend(host, port > 0 ? port : 8060);
            case "samsung": return new SamsungBackend(this, host);
            case "lg": return new LgBackend(this, host);
            case "sony": return new SonyBackend(host, port > 0 ? port : 80, sp.getString("sony_psk", ""));
            default: return null;
        }
    }

    static int defaultPort(String type) {
        switch (type) {
            case "roku": return 8060;
            case "samsung": return 8001;
            case "lg": return 3000;
            case "sony": return 80;
            default: return 5555;
        }
    }

    /** NsdServiceInfo host, compat: getHostAddresses() needs API 34
     *  (added in Android 14; absent on API 31-33 — verified crash on a
     *  Galaxy A21s/API 31 with a >=31 guard). Older: reflective legacy getter. */
    static InetAddress firstHost(NsdServiceInfo r) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                java.util.List<InetAddress> list = r.getHostAddresses();
                return (list == null || list.isEmpty()) ? null : list.get(0);
            }
        } catch (Throwable ignored) { }
        try {
            // Legacy singular getter, removed from API 34 stubs: use reflection.
            Object a = r.getClass().getMethod("getHostAddress").invoke(r);
            return a instanceof InetAddress ? (InetAddress) a : null;
        } catch (Throwable ignored) { return null; }
    }

    /** Wi-Fi IPv4 without location permission (WifiInfo IP is restricted on Android 12+). */
    private String wifiIpv4() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities cap = cm.getNetworkCapabilities(n);
                    if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        LinkProperties lp = cm.getLinkProperties(n);
                        if (lp != null) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress a = la.getAddress();
                                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                                    return a.getHostAddress();
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip != 0) {
                return String.format(Locale.US, "%d.%d.%d.%d", ip & 0xff, (ip >> 8) & 0xff,
                        (ip >> 16) & 0xff, (ip >> 24) & 0xff);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private Network wifiNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities cap = cm.getNetworkCapabilities(n);
                    if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private List<String> scanSubnet(String type) {
        List<String> found = Collections.synchronizedList(new ArrayList<>());
        String base = null;
        String v4 = wifiIpv4();
        if (v4 != null && v4.contains(".")) {
            base = v4.substring(0, v4.lastIndexOf('.'));
        }
        if (base == null) return found;
        final int port = defaultPort(type);
        final Network wifiNet = wifiNetwork();
        ExecutorService pool = Executors.newFixedThreadPool(32);
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(254);
        for (int i = 1; i <= 254; i++) {
            final String host = base + "." + i;
            pool.execute(() -> {
                try (Socket sock = new Socket()) {
                    try { if (wifiNet != null) wifiNet.bindSocket(sock); } catch (Throwable ignored) { }
                    sock.connect(new InetSocketAddress(host, port), 400);
                    found.add(host);
                } catch (Throwable ignored) { }
                finally { latch.countDown(); }
            });
        }
        try { latch.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        pool.shutdownNow();
        return found;
    }

    /** Fires scheduled macros whose HH:MM matches now (once per day per entry). */
    private void checkSchedules() {
        try {
            SharedPreferences sp = getSharedPreferences("state", MODE_PRIVATE);
            java.util.Set<String> entries = sp.getStringSet("schedules", new java.util.HashSet<>());
            if (entries.isEmpty()) return;
            java.util.Calendar cal = java.util.Calendar.getInstance();
            String now = String.format(java.util.Locale.US, "%02d:%02d", cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE));
            String today = String.format(java.util.Locale.US, "%04d-%02d-%02d",
                    cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH));
            java.util.Set<String> fired = new java.util.HashSet<>(sp.getStringSet("sched_fired", new java.util.HashSet<>()));
            for (String e : entries) {
                String[] parts = e.split("\\|", 2);
                if (parts.length != 2 || !parts[0].equals(now)) continue;
                String key = e + "@" + today;
                if (fired.contains(key)) continue;
                fired.add(key);
                sp.edit().putStringSet("sched_fired", fired).apply();
                String action = parts[1];
                executeAction(action);
            }
        } catch (Throwable ignored) { }
    }

    private static int parsePort(String s) {
        try {
            int p = Integer.parseInt(s);
            return (p > 0 && p <= 65535) ? p : 5555;
        } catch (Throwable ignored) {
            return 5555;
        }
    }

    private List<String[]> discover(long timeoutMs) {
        List<String[]> results = new ArrayList<>();
        WifiManager.MulticastLock lock = null;
        NsdManager nsd = null;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("ganesh_tv_remote_discovery");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return results;
            final NsdManager nsdRef = nsd;
            final CountDownLatch latch = new CountDownLatch(1);
            NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { latch.countDown(); }
                @Override public void onStartDiscoveryFailed(String t, int e) { latch.countDown(); }
                @Override public void onStopDiscoveryFailed(String t, int e) { latch.countDown(); }
                @Override public void onServiceLost(NsdServiceInfo i) { }
                @Override public void onServiceFound(NsdServiceInfo info) {
                    try {
                        nsdRef.resolveService(info, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo i, int e) { }
                            @Override public void onServiceResolved(NsdServiceInfo r) {
                                InetAddress a = firstHost(r);
                                if (a != null) {
                                    synchronized (results) {
                                        results.add(new String[]{a.getHostAddress(), String.valueOf(r.getPort())});
                                    }
                                }
                                latch.countDown();
                            }
                        });
                    } catch (Throwable ignored) { }
                }
            };
            nsd.discoverServices("_adb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            try { nsd.stopServiceDiscovery(listener); } catch (Throwable ignored) { }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (lock != null && lock.isHeld()) lock.release();
            } catch (Throwable ignored) { }
        }
        // stable order: port 5555 first (Collections.sort: List.sort needs API 24)
        Collections.sort(results, (a, b) -> {
            boolean a5555 = "5555".equals(a[1]);
            boolean b5555 = "5555".equals(b[1]);
            return a5555 == b5555 ? 0 : (a5555 ? -1 : 1);
        });
        return results;
    }
}
