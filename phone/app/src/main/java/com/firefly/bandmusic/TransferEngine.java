package com.firefly.bandmusic;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serial send engine implementing the phone side of {@link Protocol}:
 *  - queue is processed one song at a time, one chunk at a time
 *  - each chunk waits for ack{next}; 8 s timeout or nack -&gt; resend,
 *    up to {@link #MAX_ATTEMPTS} attempts per chunk
 *  - begin's ack{next} is the resume point, so an interrupted song continues
 *    where the band left off (ids are content-derived, see Protocol.songId)
 *  - progress / state changes are reported via {@link Callback}
 *    (called from background threads; the UI must post to the main thread)
 */
public class TransferEngine implements BandTransport.Listener {

    public static final long ACK_TIMEOUT_MS = 8000;
    public static final int MAX_ATTEMPTS = 5;

    public interface Callback {
        void onSongUpdated(SongItem song);
        void onBandState(List<Protocol.BandSong> songs, long usedBytes);
        void onLog(String line);
        void onQueueIdle();
    }

    private final Context appContext;
    private final Callback callback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicInteger pendingTasks = new AtomicInteger(0);
    private final AtomicInteger reqCounter = new AtomicInteger(0);

    private volatile BandTransport transport;
    private volatile boolean abortRequested;
    private volatile SongItem current;

    // Inbound ack/nack/done bookkeeping, guarded by lock.
    private final Object lock = new Object();
    private String ackId; private int ackNext; private long ackVersion;
    private String nackId; private int nackSeq; private String nackError; private long nackVersion;
    private String doneId; private boolean doneOk; private String doneError; private long doneVersion;

    public TransferEngine(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
    }

    public void setTransport(BandTransport newTransport) {
        BandTransport old = this.transport;
        if (old != null) old.setListener(null);
        this.transport = newTransport;
        if (newTransport != null) newTransport.setListener(this);
    }

    public BandTransport transport() { return transport; }
    public boolean isBusy() { return pendingTasks.get() > 0; }
    public SongItem current() { return current; }

    // ---- fire-and-forget control messages ---------------------------------

    public void hello() { sendControl(Protocol.hello(), "hello"); }

    public void ping() {
        try {
            String reqId = "p" + reqCounter.incrementAndGet();
            callback.onLog("发送 ping " + reqId + "（手环应回 pong，手环诊断行收条数+1）");
            sendControl(Protocol.ping(reqId), "ping");
        } catch (Exception e) {
            callback.onLog("ping 构造失败: " + e.getMessage());
        }
    }

    public void query() {
        try {
            sendControl(Protocol.query("q" + reqCounter.incrementAndGet()), "query");
        } catch (Exception e) {
            callback.onLog("query 构造失败: " + e.getMessage());
        }
    }

    public void deleteFromBand(String id) {
        try {
            sendControl(Protocol.delete(id), "delete " + id);
            query();
        } catch (Exception e) {
            callback.onLog("delete 构造失败: " + e.getMessage());
        }
    }

    /** Abort the song currently sending; the band keeps the partial file. */
    public void abortCurrent() {
        abortRequested = true;
        SongItem c = current;
        if (c != null && !c.id.isEmpty()) {
            try {
                sendControl(Protocol.abort(c.id), "abort " + c.title);
            } catch (Exception ignored) {}
        }
    }

    private void sendControl(String json, String what) {
        BandTransport t = transport;
        if (t == null) {
            callback.onLog(what + " 未发送：无通道");
            return;
        }
        try {
            t.send(json);
        } catch (RuntimeException e) {
            callback.onLog(what + " 未发送：" + e.getMessage());
        }
    }

    // ---- queue -------------------------------------------------------------

    public void enqueue(List<SongItem> songs) {
        for (SongItem song : songs) {
            pendingTasks.incrementAndGet();
            executor.execute(() -> {
                try {
                    sendOne(song);
                } finally {
                    if (pendingTasks.decrementAndGet() == 0) callback.onQueueIdle();
                }
            });
        }
    }

    private void sendOne(SongItem song) {
        current = song;
        abortRequested = false;
        try {
            if (song.needsTranscode()) {
                song.status = SongItem.Status.UNSUPPORTED;
                song.error = "格式 ." + song.ext + " 需转码为 AAC，转码尚未实现";
                callback.onSongUpdated(song);
                return;
            }
            BandTransport t = transport;
            if (t == null || !t.isConnected()) {
                throw new IllegalStateException(t instanceof XiaomiWearTransport
                        ? XiaomiWearTransport.NOT_CONNECTED_MESSAGE
                        : "通道未连接：" + (t == null ? "无" : t.name()));
            }

            song.status = SongItem.Status.HASHING;
            song.error = "";
            callback.onSongUpdated(song);
            song.computeCrcAndId(appContext);
            int chunks = Protocol.chunkCount(song.size);
            if (chunks == 0) throw new IOException("文件为空");

            song.status = SongItem.Status.SENDING;
            song.progressPercent = 0;
            callback.onSongUpdated(song);
            callback.onLog("开始传输《" + song.title + "》"
                    + SongItem.formatBytes(song.size) + "，" + chunks + " 片");

            if (t instanceof XiaomiWearTransport) {
                ((XiaomiWearTransport) t).launchWearApp();
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
            }
            // begin -> ack{next} gives the resume point (or done if complete).
            int seq = -1;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS && seq < 0; attempt++) {
                Snapshot snap = snapshot();
                t.send(Protocol.begin(song));
                // nackSeq=0: a band nack for begin (invalid begin /
                // meta write failed / handler timeout) must surface
                // with its reason instead of looking like silence.
                WaitResult r = waitFor(song.id, -1, 0, snap, ACK_TIMEOUT_MS);
                if (r.kind == WaitResult.Kind.ACK) {
                    seq = Math.min(r.next, chunks);
                } else if (r.kind == WaitResult.Kind.DONE) {
                    finishFromDone(song, r);
                    return;
                } else if (r.kind == WaitResult.Kind.NACK) {
                    throw new IOException("手环拒绝 begin：" + r.error
                            + "（请确认手环端 BandMusic 在前台后重试）");
                } else {
                    callback.onLog("begin 无 ack（第 " + attempt + "/" + MAX_ATTEMPTS + " 次）");
                }
            }
            if (seq < 0) throw new IOException("begin 多次无响应，手环未确认");
            if (seq > 0) callback.onLog("断点续传：从第 " + seq + "/" + chunks + " 片继续");
            song.progressPercent = seq * 100 / chunks;
            callback.onSongUpdated(song);

            while (seq < chunks) {
                if (abortRequested) {
                    song.status = SongItem.Status.ABORTED;
                    callback.onLog("已中止《" + song.title + "》（手环保留已传部分，可续传）");
                    callback.onSongUpdated(song);
                    return;
                }
                byte[] data = readChunk(song, seq);
                String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                long crc = Protocol.crc32(data, 0, data.length);
                boolean acked = false;
                for (int attempt = 1; attempt <= MAX_ATTEMPTS && !acked; attempt++) {
                    Snapshot snap = snapshot();
                    t.send(Protocol.chunk(song.id, seq, b64, crc));
                    WaitResult r = waitFor(song.id, seq, seq, snap, ACK_TIMEOUT_MS);
                    switch (r.kind) {
                        case ACK:
                            seq = Math.max(seq + 1, Math.min(r.next, chunks));
                            acked = true;
                            break;
                        case DONE:
                            finishFromDone(song, r);
                            return;
                        case NACK:
                            callback.onLog("第 " + seq + " 片被拒（" + r.error
                                    + "），重发 " + attempt + "/" + MAX_ATTEMPTS);
                            break;
                        default: // TIMEOUT
                            callback.onLog("第 " + seq + " 片 ack 超时，重发 "
                                    + attempt + "/" + MAX_ATTEMPTS);
                            break;
                    }
                }
                if (!acked) {
                    throw new IOException("第 " + seq + " 片重发 " + MAX_ATTEMPTS + " 次仍失败");
                }
                song.progressPercent = seq * 100 / chunks;
                callback.onSongUpdated(song);
            }

            // end -> done{ok,error}; resend end on timeout.
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                Snapshot snap = snapshot();
                t.send(Protocol.end(song.id));
                WaitResult r = waitFor(song.id, Integer.MAX_VALUE, -1, snap, ACK_TIMEOUT_MS);
                if (r.kind == WaitResult.Kind.DONE) {
                    finishFromDone(song, r);
                    return;
                }
                callback.onLog("end 无 done（第 " + attempt + "/" + MAX_ATTEMPTS + " 次）");
            }
            throw new IOException("end 多次无响应，未收到 done");
        } catch (Exception e) {
            song.status = SongItem.Status.FAILED;
            song.error = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
            callback.onLog("《" + song.title + "》失败：" + song.error);
            callback.onSongUpdated(song);
        } finally {
            current = null;
            query(); // refresh band song list / usedBytes (best effort)
        }
    }

    private void finishFromDone(SongItem song, WaitResult r) {
        if (r.ok) {
            song.status = SongItem.Status.DONE;
            song.progressPercent = 100;
            song.error = "";
            callback.onLog("《" + song.title + "》传输完成 ✓");
        } else {
            song.status = SongItem.Status.FAILED;
            song.error = "手环报告失败：" + r.error;
            callback.onLog("《" + song.title + "》" + song.error);
        }
        callback.onSongUpdated(song);
    }

    private byte[] readChunk(SongItem song, int seq) throws IOException {
        long offset = (long) seq * Protocol.CHUNK_SIZE;
        int len = (int) Math.min(Protocol.CHUNK_SIZE, song.size - offset);
        byte[] data = new byte[len];
        try (ParcelFileDescriptor pfd =
                     appContext.getContentResolver().openFileDescriptor(song.uri, "r")) {
            if (pfd == null) throw new IOException("无法打开文件: " + song.displayName);
            try (FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
                FileChannel ch = in.getChannel();
                ByteBuffer buf = ByteBuffer.wrap(data);
                long pos = offset;
                while (buf.hasRemaining()) {
                    int n = ch.read(buf, pos);
                    if (n < 0) throw new IOException("文件提前结束（第 " + seq + " 片）");
                    pos += n;
                }
            }
        }
        return data;
    }

    // ---- inbound -----------------------------------------------------------

    @Override
    public void onMessage(String json) {
        JSONObject msg = Protocol.parse(json);
        if (msg == null) {
            // Never swallow an unparsable reply silently: it is the
            // first clue when acks seem to vanish on real hardware.
            String raw = json == null ? "null" : json.trim();
            if (raw.length() > 160) raw = raw.substring(0, 160) + "…";
            callback.onLog("收到无法解析的手环消息：" + raw);
            return;
        }
        String type = msg.optString("type");
        switch (type) {
            case "pong":
                callback.onLog("收到 pong reqId=" + msg.optString("reqId")
                        + " 手环已收消息数=" + msg.optInt("msgCount", -1)
                        + " ✓ 双向通道通");
                break;
            case "hello_ack":
            case "state":
                callback.onBandState(Protocol.parseBandSongs(msg),
                        msg.optLong("usedBytes", -1));
                break;
            case "ack":
                synchronized (lock) {
                    ackId = msg.optString("id");
                    ackNext = msg.optInt("next", -1);
                    ackVersion++;
                    lock.notifyAll();
                }
                break;
            case "nack":
                synchronized (lock) {
                    nackId = msg.optString("id");
                    nackSeq = msg.optInt("seq", -1);
                    nackError = msg.optString("error");
                    nackVersion++;
                    lock.notifyAll();
                }
                break;
            case "done":
                synchronized (lock) {
                    doneId = msg.optString("id");
                    doneOk = msg.optBoolean("ok", false);
                    doneError = msg.optString("error");
                    doneVersion++;
                    lock.notifyAll();
                }
                break;
            default:
                break;
        }
    }

    @Override
    public void onConnectionChanged(boolean connected, String detail) {
        callback.onLog("通道" + (connected ? "已连接" : "已断开")
                + (detail == null || detail.isEmpty() ? "" : "：" + detail));
        if (connected) hello();
    }

    // ---- wait machinery ------------------------------------------------------

    private static final class Snapshot {
        long ack, nack, done;
    }

    private Snapshot snapshot() {
        synchronized (lock) {
            Snapshot s = new Snapshot();
            s.ack = ackVersion;
            s.nack = nackVersion;
            s.done = doneVersion;
            return s;
        }
    }

    private static final class WaitResult {
        enum Kind { ACK, NACK, DONE, TIMEOUT }
        Kind kind = Kind.TIMEOUT;
        int next = -1;
        boolean ok;
        String error = "";
    }

    /**
     * Wait for a fresh response for {@code id}: ack with next &gt; ackAfterSeq,
     * nack for {@code nackSeq} (if &gt;= 0), or done. Snapshot must be taken
     * before sending, so a fast reply is never missed and a stale one from a
     * previous chunk is never mistaken for this chunk's ack.
     */
    private WaitResult waitFor(String id, int ackAfterSeq, int nackSeq,
                               Snapshot snap, long timeoutMs) {
        WaitResult r = new WaitResult();
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while (true) {
                if (doneVersion > snap.done && id.equals(doneId)) {
                    r.kind = WaitResult.Kind.DONE;
                    r.ok = doneOk;
                    r.error = doneError == null ? "" : doneError;
                    return r;
                }
                if (nackSeq >= 0 && nackVersion > snap.nack
                        && id.equals(nackId) && nackSeq == this.nackSeq) {
                    r.kind = WaitResult.Kind.NACK;
                    r.error = nackError == null ? "" : nackError;
                    return r;
                }
                if (ackVersion > snap.ack && id.equals(ackId) && ackNext > ackAfterSeq) {
                    r.kind = WaitResult.Kind.ACK;
                    r.next = ackNext;
                    return r;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) return r; // TIMEOUT
                try {
                    lock.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return r;
                }
            }
        }
    }
}
