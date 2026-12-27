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
 * Send engine implementing the phone side of {@link Protocol}:
 *  - queue is processed one song at a time; chunks are pipelined with
 *    a small window ({@link #WINDOW} in flight) so interconnect
 *    round-trip latency does not serialise the whole transfer
 *  - timeouts are progress-based, not whole-song: begin ack
 *    {@link #BEGIN_TIMEOUT_MS}, chunk phase only fails after
 *    {@link #MAX_STALLS} consecutive {@link #CHUNK_STALL_MS} windows
 *    with no ack progress, end/done {@link #END_TIMEOUT_MS} (the band
 *    re-reads and CRCs the whole file before replying)
 *  - on failure an abort is sent so the band resets its session
 *    (keeping .part for resume) instead of wedging the next begin
 *  - begin's ack{next} is the resume point, so an interrupted song continues
 *    where the band left off (ids are content-derived, see Protocol.songId)
 *  - progress / state changes are reported via {@link Callback}
 *    (called from background threads; the UI must post to the main thread)
 */
public class TransferEngine implements BandTransport.Listener {

    public static final long BEGIN_TIMEOUT_MS = 15000;
    public static final long CHUNK_STALL_MS = 20000;
    public static final long END_TIMEOUT_MS = 90000;
    public static final int MAX_ATTEMPTS = 5;
    public static final int MAX_STALLS = 5;
    public static final int WINDOW = 4;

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
    private String pongReqId; private String pongVersion; private long pongVersionSeq;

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

    private boolean pingGate(BandTransport t) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            String reqId = "g" + reqCounter.incrementAndGet();
            long before;
            synchronized (lock) { before = pongVersionSeq; }
            try {
                t.send(Protocol.ping(reqId));
            } catch (Exception e) {
                callback.onLog("ping 发送失败: " + e.getMessage());
                return false;
            }
            long deadline = System.currentTimeMillis() + 6000;
            synchronized (lock) {
                while (pongVersionSeq == before) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    try { lock.wait(remain); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
                }
                if (pongVersionSeq != before) {
                    callback.onLog("ping 通过，手环版本=" + pongVersion);
                    return true;
                }
            }
            callback.onLog("ping 无 pong（第 " + attempt + "/2 次）");
            if (t instanceof XiaomiWearTransport) ((XiaomiWearTransport) t).launchWearApp();
            try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
        }
        return false;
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
            // Version/channel gate: ping first. A pong proves the band
            // app is running the expected build and both directions
            // work; no pong means begin would silently time out, so
            // fail fast with an actionable message instead.
            if (t instanceof XiaomiWearTransport && !pingGate(t)) {
                throw new IOException("ping 无 pong：手环应用未响应。"
                        + "请看手环 BandMusic 歌单页诊断行（版本号/收条数/监听✓/诊断码），"
                        + "确认一键安装已把手环端更新到最新，并保持手环应用在前台后重试");
            }
            // begin -> ack{next} gives the resume point (or done if complete).
            int seq = -1;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS && seq < 0; attempt++) {
                Snapshot snap = snapshot();
                t.send(Protocol.begin(song));
                // nackSeq=0: a band nack for begin (invalid begin /
                // meta write failed / handler timeout) must surface
                // with its reason instead of looking like silence.
                WaitResult r = waitFor(song.id, -1, 0, snap, BEGIN_TIMEOUT_MS, true);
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

            // Pipelined chunk phase: keep up to WINDOW chunks in
            // flight, advance on ack{next}. A stall window with no
            // ack progress resends from the last acked seq (the band
            // dedupes already-written chunks); progress resets the
            // stall counter, so a slow-but-moving transfer is never
            // declared dead.
            int acked = seq;
            int sent = seq;
            int stalls = 0;
            int lastLoggedPercent = song.progressPercent;
            long transferStartMs = System.currentTimeMillis();
            while (acked < chunks) {
                if (abortRequested) {
                    song.status = SongItem.Status.ABORTED;
                    callback.onLog("已中止《" + song.title + "》（手环保留已传部分，可续传）");
                    callback.onSongUpdated(song);
                    return;
                }
                Snapshot snap = snapshot();
                while (sent < Math.min(acked + WINDOW, chunks)) {
                    byte[] data = readChunk(song, sent);
                    String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
                    long crc = Protocol.crc32(data, 0, data.length);
                    t.send(Protocol.chunk(song.id, sent, b64, crc));
                    sent++;
                }
                // nackSeq=-2: any nack for this song (expected-seq
                // mismatches name a later seq when a chunk was lost).
                WaitResult r = waitFor(song.id, acked, -2, snap, CHUNK_STALL_MS, false);
                switch (r.kind) {
                    case ACK:
                        acked = Math.max(acked + 1, Math.min(r.next, chunks));
                        sent = Math.max(sent, acked);
                        stalls = 0;
                        song.progressPercent = acked * 100 / chunks;
                        callback.onSongUpdated(song);
                        if (song.progressPercent >= lastLoggedPercent + 10) {
                            lastLoggedPercent = song.progressPercent;
                            long elapsed = Math.max(1,
                                    (System.currentTimeMillis() - transferStartMs) / 1000);
                            long doneBytes = (long) acked * Protocol.CHUNK_SIZE;
                            callback.onLog("传输进度 " + song.progressPercent + "%（"
                                    + SongItem.formatBytes(doneBytes) + "，约 "
                                    + SongItem.formatBytes(doneBytes / elapsed) + "/s）");
                        }
                        break;
                    case DONE:
                        finishFromDone(song, r);
                        return;
                    case NACK:
                        stalls++;
                        callback.onLog("手环拒绝分片（" + r.error + "），从第 " + acked
                                + " 片重发（停滞 " + stalls + "/" + MAX_STALLS + "）");
                        sent = acked;
                        break;
                    default: // TIMEOUT: no ack progress in the window
                        stalls++;
                        callback.onLog("分片 ack 停滞，从第 " + acked + " 片重发（停滞 "
                                + stalls + "/" + MAX_STALLS + "）");
                        sent = acked;
                        if (stalls >= 2 && t instanceof XiaomiWearTransport) {
                            // Band app may have been backgrounded /
                            // screen-off suspended mid-transfer.
                            ((XiaomiWearTransport) t).launchWearApp();
                        }
                        break;
                }
                if (stalls > MAX_STALLS) {
                    throw new IOException("第 " + acked + " 片多次无 ack 进展，传输停滞");
                }
            }

            // end -> done{ok,error}; the band re-reads + CRCs the
            // whole file first, so this wait is long. Resend end on
            // timeout (band replays done{ok} for a duplicate end).
            for (int attempt = 1; attempt <= 3; attempt++) {
                Snapshot snap = snapshot();
                t.send(Protocol.end(song.id));
                WaitResult r = waitFor(song.id, Integer.MAX_VALUE, -1, snap, END_TIMEOUT_MS, true);
                if (r.kind == WaitResult.Kind.DONE) {
                    finishFromDone(song, r);
                    return;
                }
                callback.onLog("end 无 done（第 " + attempt + "/3 次）");
            }
            throw new IOException("end 多次无响应，未收到 done");
        } catch (Exception e) {
            song.status = SongItem.Status.FAILED;
            song.error = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
            callback.onLog("《" + song.title + "》失败：" + song.error);
            callback.onSongUpdated(song);
            // Tell the band to reset its session (it keeps .part for
            // resume). Without this the band stayed "receiving" and
            // the next begin went unanswered.
            if (!song.id.isEmpty()) {
                try { sendControl(Protocol.abort(song.id), "abort(失败复位)"); }
                catch (Exception ignored) {}
            }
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
                synchronized (lock) {
                    pongReqId = msg.optString("reqId");
                    pongVersion = msg.optString("version", "旧版(无版本号)");
                    pongVersionSeq++;
                    lock.notifyAll();
                }
                callback.onLog("收到 pong reqId=" + msg.optString("reqId")
                        + " 手环版本=" + msg.optString("version", "旧版(无版本号)")
                        + " 已收=" + msg.optInt("msgCount", -1)
                        + " 状态=" + msg.optInt("readyState", -1)
                        + " 诊断=" + msg.optInt("diagnosis", -1)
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
     * Wait for a response for {@code id}: ack with next &gt; ackAfterSeq,
     * nack for {@code nackSeq} (&gt;= 0 exact seq, -2 any seq, -1 none),
     * or done. Snapshot must be taken before sending, so a fast reply
     * is never missed. {@code ackNeedsFresh} requires the ack to have
     * arrived after the snapshot (begin/end, where a stale ack from a
     * previous attempt of the same song must not count); in the chunk
     * phase the current ack state is authoritative and monotonic, so
     * an ack that landed just before the snapshot still counts.
     */
    private WaitResult waitFor(String id, int ackAfterSeq, int nackSeq,
                               Snapshot snap, long timeoutMs, boolean ackNeedsFresh) {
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
                if (nackSeq != -1 && nackVersion > snap.nack
                        && id.equals(nackId)
                        && (nackSeq == -2 || nackSeq == this.nackSeq)) {
                    r.kind = WaitResult.Kind.NACK;
                    r.error = nackError == null ? "" : nackError;
                    return r;
                }
                if (id.equals(ackId) && ackNext > ackAfterSeq
                        && (!ackNeedsFresh || ackVersion > snap.ack)) {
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
