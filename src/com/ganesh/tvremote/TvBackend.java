package com.ganesh.tvremote;

/**
 * One network-remote protocol for a TV family. Implementations must be
 * safe to call from the service loop thread (connect/heartbeat) and the
 * UI dispatch thread (keys). Keycodes are Android KEYCODE_* constants.
 */
interface TvBackend {
    /** Backend type id: "adb", "roku", "samsung", "lg", "sony". */
    String type();

    /** Blocking connect + pairing handshake. Throws on failure. */
    void connect() throws Exception;

    void disconnect();

    boolean isConnected();

    /** Lightweight liveness check used by the service heartbeat. */
    void heartbeat() throws Exception;

    /** Send one Android keycode to the TV (best effort mapping). */
    void sendKey(int androidKeyCode);

    /** Type text (best effort; unsupported backends ignore). */
    void sendText(String text);

    /** Launch an app best-effort by Android package or well-known name. */
    void launch(String pkgOrName);

    /** Human readable model, may be empty before connect(). */
    String model();

    /** Stable device id for profiles (serial, or type+address fallback). */
    String deviceId();

    /** MAC address for Wake-on-LAN if known, else "". */
    default String macAddress() { return ""; }
}
