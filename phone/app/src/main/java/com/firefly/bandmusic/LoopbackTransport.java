package com.firefly.bandmusic;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * In-memory simulated band for local protocol self-testing.
 *
 * It implements the band side of {@link Protocol} faithfully enough to verify
 * the phone's queue / chunking / resume / retry logic without hardware:
 *  - hello/query -&gt; hello_ack/state with the simulated song list + usedBytes
 *  - begin -&gt; ack{next} where next is the contiguous resume point, so
 *    aborting mid-song and re-sending resumes instead of restarting
 *  - chunk -&gt; per-chunk crc32 is verified; mismatch -&gt; nack, else ack{next}
 *  - end -&gt; whole-file crc32 + size verified -&gt; done{ok,error}
 *  - abort -&gt; partial data is KEPT (that is what makes resume work)
 *  - delete -&gt; song removed, fresh state pushed
 *
 * Replies are delivered on a background thread with a small delay so the
 * transfer engine exercises its real wait/ack path. Chunk bytes are kept in
 * memory (capped) purely to verify the whole-file crc on end.
 */
public class LoopbackTransport implements BandTransport {

    private static final long MAX_STORED_BYTES = 128L * 1024 * 1024;
    private static final long REPLY_DELAY_MS = 2;

    private static final class SimSong {
        String id, title, artist, album, ext;
        long size, crc32, durationMs;
        int chunks, chunkSize;
        final TreeSet<Integer> received = new TreeSet<>();
        byte[] data; // null if too large to keep; crc check then skipped
        boolean complete;

        int nextExpected() {
            int n = 0;
            while (received.contains(n)) n++;
            return n;
        }

        long storedBytes() {
            if (complete) return size;
            long bytes = 0;
            for (int seq : received) {
                long off = (long) seq * chunkSize;
                bytes += Math.min(chunkSize, Math.max(0, size - off));
            }
            return bytes;
        }
    }

    private final Map<String, SimSong> songs = new HashMap<>();
    private volatile Listener listener;

    @Override public boolean isConnected() { return true; }
    @Override public String name() { return "模拟手环（Loopback）"; }
    @Override public void setListener(Listener listener) { this.listener = listener; }

    @Override
    public void send(String json) {
        JSONObject msg = Protocol.parse(json);
        if (msg == null) return;
        // Reply asynchronously, like a real radio link would.
        new Thread(() -> {
            try {
                Thread.sleep(REPLY_DELAY_MS);
                handle(msg);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "loopback-band").start();
    }

    private synchronized void handle(JSONObject msg) {
        String type = msg.optString("type");
        try {
            switch (type) {
                case "hello":
                    reply(stateLike("hello_ack", null));
                    break;
                case "query":
                    reply(stateLike("state", msg.optString("reqId")));
                    break;
                case "begin":
                    onBegin(msg);
                    break;
                case "chunk":
                    onChunk(msg);
                    break;
                case "end":
                    onEnd(msg);
                    break;
                case "abort":
                    // Keep the partial song: next begin resumes from ack.next.
                    break;
                case "delete":
                    songs.remove(msg.optString("id"));
                    reply(stateLike("state", null));
                    break;
                default:
                    break;
            }
        } catch (JSONException ignored) {
            // Simulated band drops malformed messages, like the real one should.
        }
    }

    private void onBegin(JSONObject msg) throws JSONException {
        String id = msg.optString("id");
        SimSong s = songs.get(id);
        if (s == null || s.size != msg.optLong("size") || s.crc32 != msg.optLong("crc32")) {
            s = new SimSong();
            s.id = id;
            s.size = msg.optLong("size");
            s.crc32 = msg.optLong("crc32");
            s.chunks = msg.optInt("chunks");
            s.chunkSize = msg.optInt("chunkSize", Protocol.CHUNK_SIZE);
            s.data = s.size <= MAX_STORED_BYTES ? new byte[(int) s.size] : null;
            songs.put(id, s);
        }
        s.title = msg.optString("title");
        s.artist = msg.optString("artist");
        s.album = msg.optString("album");
        s.ext = msg.optString("ext");
        s.durationMs = msg.optLong("durationMs");
        reply(ack(id, s.nextExpected()));
    }

    private void onChunk(JSONObject msg) throws JSONException {
        String id = msg.optString("id");
        int seq = msg.optInt("seq", -1);
        SimSong s = songs.get(id);
        if (s == null) {
            reply(nack(id, seq, "unknown id, send begin first"));
            return;
        }
        byte[] raw;
        try {
            raw = Base64.decode(msg.optString("data"), Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            reply(nack(id, seq, "bad base64"));
            return;
        }
        if (Protocol.crc32(raw, 0, raw.length) != msg.optLong("crc")) {
            reply(nack(id, seq, "chunk crc mismatch"));
            return;
        }
        if (seq < 0 || seq >= s.chunks) {
            reply(nack(id, seq, "seq out of range"));
            return;
        }
        if (s.data != null) {
            int off = seq * s.chunkSize;
            System.arraycopy(raw, 0, s.data, off,
                    Math.min(raw.length, s.data.length - off));
        }
        s.received.add(seq);
        reply(ack(id, s.nextExpected()));
    }

    private void onEnd(JSONObject msg) throws JSONException {
        String id = msg.optString("id");
        SimSong s = songs.get(id);
        JSONObject done = base("done").put("id", id);
        if (s == null) {
            reply(done.put("ok", false).put("error", "unknown id"));
            return;
        }
        if (s.nextExpected() < s.chunks) {
            reply(done.put("ok", false)
                    .put("error", "missing chunks from seq " + s.nextExpected()));
            return;
        }
        if (s.data != null && Protocol.crc32(s.data, 0, s.data.length) != s.crc32) {
            reply(done.put("ok", false).put("error", "whole-file crc mismatch"));
            return;
        }
        s.complete = true;
        s.data = null; // free the verification buffer; size accounting remains
        reply(done.put("ok", true).put("error", ""));
    }

    private JSONObject stateLike(String type, String reqId) throws JSONException {
        JSONObject o = base(type);
        if (reqId != null) o.put("reqId", reqId);
        JSONArray arr = new JSONArray();
        long used = 0;
        for (SimSong s : songs.values()) {
            JSONObject so = new JSONObject();
            so.put("id", s.id);
            so.put("title", s.title == null ? "" : s.title);
            so.put("artist", s.artist == null ? "" : s.artist);
            so.put("size", s.size);
            so.put("complete", s.complete);
            arr.put(so);
            used += s.storedBytes();
        }
        o.put("songs", arr);
        o.put("usedBytes", used);
        return o;
    }

    private JSONObject ack(String id, int next) throws JSONException {
        return base("ack").put("id", id).put("next", next);
    }

    private JSONObject nack(String id, int seq, String error) throws JSONException {
        return base("nack").put("id", id).put("seq", seq).put("error", error);
    }

    private JSONObject base(String type) throws JSONException {
        return new JSONObject()
                .put("app", Protocol.APP)
                .put("v", Protocol.VERSION)
                .put("type", type);
    }

    private void reply(JSONObject msg) {
        Listener l = listener;
        if (l != null) l.onMessage(msg.toString());
    }
}
