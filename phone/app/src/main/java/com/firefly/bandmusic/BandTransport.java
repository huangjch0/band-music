package com.firefly.bandmusic;

/**
 * Channel abstraction between the phone app and the band quick-app.
 *
 * Implementations:
 *  - {@link XiaomiWearTransport}: the official Xiaomi Wear third-party SDK
 *    channel (xms-wearable-lib 1.4, via the Mi Fitness app).
 *  - {@link LoopbackTransport}: in-memory simulated band for local protocol
 *    self-testing (queue / chunking / resume logic) without hardware.
 *
 * Messages are the JSON strings defined in {@link Protocol}.
 */
public interface BandTransport {

    interface Listener {
        /** One inbound JSON message string from the band. */
        void onMessage(String json);
        /** Connection state changed (e.g. SDK link up/down). */
        void onConnectionChanged(boolean connected, String detail);
    }

    /** Send one JSON message. Throws IllegalStateException if not connected. */
    void send(String json);

    void setListener(Listener listener);

    boolean isConnected();

    /** Human-readable channel name for the UI. */
    String name();
}
