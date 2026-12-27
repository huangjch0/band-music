package com.firefly.bandmusic;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Wire protocol shared with the band quick-app (package com.firefly.bandmusic,
 * which is the interconnect prerequisite: both ends must use the same package).
 *
 * Every message is one JSON string:
 *   {"app":"bandmusic","v":1,"type":<type>, ...}
 *
 * Phone -&gt; band:
 *   hello
 *   query  {reqId}
 *   begin  {id,title,artist,album,ext,size,chunks,chunkSize,crc32,durationMs}
 *   chunk  {id,seq,data(base64 of up to CHUNK_SIZE raw bytes),crc(crc32 of this chunk)}
 *   end    {id}
 *   abort  {id}          (band keeps the partial file so a later begin resumes)
 *   delete {id}
 *
 * Band -&gt; phone:
 *   hello_ack {songs:[{id,title,artist,size,...}],usedBytes}
 *   state     {reqId,songs:[...],usedBytes}
 *   ack       {id,next}  (next = seq of the next chunk the band expects;
 *                         after begin this is the resume point)
 *   done      {id,ok,error}
 *   nack      {id,seq,error}
 *
 * Song id is stable across sessions: hex(crc32(file)) + "-" + size, so a
 * re-selected identical file matches the partial copy already on the band.
 */
public final class Protocol {
    public static final String APP = "bandmusic";
    public static final int VERSION = 1;
    /**
     * Raw bytes per chunk before base64. 7680 raw -&gt; 10240 base64 chars,
     * ~10.4 KiB JSON on the wire, inside the ~12 KiB interconnect
     * single-message budget with headroom. (Was 6144; fewer, larger
     * chunks = fewer ack round trips on a slow link.)
     */
    public static final int CHUNK_SIZE = 7680;

    private Protocol() {}

    public static long crc32(byte[] data, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(data, off, len);
        return crc.getValue();
    }

    public static String songId(long fileCrc32, long size) {
        return String.format("%08x-%d", fileCrc32, size);
    }

    public static int chunkCount(long size) {
        if (size <= 0) return 0;
        return (int) ((size + CHUNK_SIZE - 1) / CHUNK_SIZE);
    }

    private static JSONObject base(String type) {
        JSONObject o = new JSONObject();
        try {
            o.put("app", APP);
            o.put("v", VERSION);
            o.put("type", type);
        } catch (JSONException ignored) {
            // JSONObject.put(String, Object) only throws on null key / NaN.
        }
        return o;
    }

    public static String ping(String reqId) throws JSONException {
        return base("ping").put("reqId", reqId).toString();
    }

    public static String hello() {
        return base("hello").toString();
    }

    public static String query(String reqId) throws JSONException {
        return base("query").put("reqId", reqId).toString();
    }

    public static String begin(SongItem s) throws JSONException {
        JSONObject o = base("begin");
        o.put("id", s.id);
        o.put("title", s.title == null ? "" : s.title);
        o.put("artist", s.artist == null ? "" : s.artist);
        o.put("album", s.album == null ? "" : s.album);
        o.put("ext", s.ext == null ? "" : s.ext);
        o.put("size", s.size);
        o.put("chunks", chunkCount(s.size));
        o.put("chunkSize", CHUNK_SIZE);
        o.put("crc32", s.fileCrc32);
        o.put("durationMs", s.durationMs);
        return o.toString();
    }

    public static String chunk(String id, int seq, String base64Data, long chunkCrc)
            throws JSONException {
        JSONObject o = base("chunk");
        o.put("id", id);
        o.put("seq", seq);
        o.put("data", base64Data);
        o.put("crc", chunkCrc);
        return o.toString();
    }

    public static String end(String id) throws JSONException {
        return base("end").put("id", id).toString();
    }

    public static String abort(String id) throws JSONException {
        return base("abort").put("id", id).toString();
    }

    public static String delete(String id) throws JSONException {
        return base("delete").put("id", id).toString();
    }

    /**
     * Parse an inbound message; returns null if it is not ours.
     * Tolerant about transport wrapping: the band runtime may deliver
     * the object as-is, or wrapped as {"data": {...}} / {"data": "<json>"}.
     * A missing app/v tag is tolerated (type is what routes), a wrong
     * app tag is not.
     */
    public static JSONObject parse(String json) {
        if (json == null) return null;
        String text = json.trim();
        // Strip BOM / NUL padding some runtimes add.
        while (!text.isEmpty() && (text.charAt(0) == '\uFEFF' || text.charAt(0) == 0)) {
            text = text.substring(1).trim();
        }
        if (text.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(text);
            for (int depth = 0; depth < 3 && o.optString("type").isEmpty(); depth++) {
                Object data = o.opt("data");
                if (data instanceof JSONObject) {
                    o = (JSONObject) data;
                } else if (data instanceof String) {
                    o = new JSONObject(((String) data).trim());
                } else {
                    break;
                }
            }
            String app = o.optString("app");
            if (!app.isEmpty() && !APP.equals(app)) return null;
            if (o.optString("type").isEmpty()) return null;
            return o;
        } catch (JSONException e) {
            return null;
        }
    }

    /** One song as reported by the band in hello_ack / state. */
    public static final class BandSong {
        public String id = "";
        public String title = "";
        public String artist = "";
        public long size = 0;
        public boolean complete = true;

        @Override public String toString() {
            String name = title.isEmpty() ? id : title;
            if (!artist.isEmpty()) name += " - " + artist;
            return name + "  (" + SongItem.formatBytes(size) + ")"
                    + (complete ? "" : "  [未传完]");
        }
    }

    /** Parse the songs array tolerantly (objects, or bare id strings). */
    public static List<BandSong> parseBandSongs(JSONObject msg) {
        List<BandSong> out = new ArrayList<>();
        JSONArray arr = msg.optJSONArray("songs");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            Object e = arr.opt(i);
            BandSong bs = new BandSong();
            if (e instanceof JSONObject) {
                JSONObject so = (JSONObject) e;
                bs.id = so.optString("id");
                bs.title = so.optString("title");
                bs.artist = so.optString("artist");
                bs.size = so.optLong("size", 0);
                bs.complete = so.optBoolean("complete", true);
            } else if (e != null) {
                bs.id = String.valueOf(e);
            }
            if (!bs.id.isEmpty()) out.add(bs);
        }
        return out;
    }
}
