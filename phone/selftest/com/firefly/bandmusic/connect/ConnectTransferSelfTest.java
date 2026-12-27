package com.firefly.bandmusic.connect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.zip.CRC32;

/**
 * JVM 自测：ConnectTransfer 窗口流控状态机 mock（模拟 Supervisor + bluetooth_audio 模块）。
 * 覆盖：大帧协商/窗口上限/NO_REPLY、丢帧 go-back-N 重传、小环逐帧应答、
 * 断点续传、DONE 失败继续下一首、模块未监听报错。
 * 运行（在 phone/ 目录）：
 *   javac -encoding UTF-8 -d /tmp/bm-selftest app/src/main/java/com/firefly/bandmusic/connect/Cpc2.java \
 *       app/src/main/java/com/firefly/bandmusic/connect/ConnectTransfer.java \
 *       selftest/com/firefly/bandmusic/connect/ConnectTransferSelfTest.java
 *   java -cp /tmp/bm-selftest com.firefly.bandmusic.connect.ConnectTransferSelfTest
 */
public final class ConnectTransferSelfTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        largeFrameWithDrop();
        smallRing();
        resume();
        doneErrorContinues();
        alreadyOnBand();
        notListening();
        System.out.println("ALL " + passed + " CHECKS PASSED");
    }

    // ---- 场景 ----

    private static void largeFrameWithDrop() throws Exception {
        MockBand band = new MockBand(16, 2048);
        band.dropSeqOnce = 5;
        byte[] song = pattern(100_000);
        Results r = run(band, List.of(new StubSong("s1", song)));
        check(r.done.equals(List.of(true)), "大帧: 完成");
        check(Arrays.equals(band.received(), song), "大帧: 丢帧重传后字节一致");
        check(band.beginChunkSize == 2016, "大帧: chunkSize=2016 (原生推荐)");
        check(band.maxConnectData <= 2031, "大帧: CONNECT data ≤2031");
        check(band.maxBurst <= 8, "大帧: 在途窗口 ≤8 模块窗 (实际 " + band.maxBurst + ")");
        check(band.dataNoReply && !band.beginNoReply, "大帧: DATA 带 NO_REPLY、BEGIN 不带");
        check(band.listenOn && band.listenOff, "大帧: LISTEN 注册/注销");
        check(band.retransmits > 0, "大帧: 发生 go-back-N 重传");
    }

    private static void smallRing() throws Exception {
        MockBand band = new MockBand(4, 0); // max_payload=0 → 512、无 NO_REPLY
        byte[] song = pattern(5_000);
        Results r = run(band, List.of(new StubSong("s1", song)));
        check(r.done.equals(List.of(true)), "小环: 完成");
        check(Arrays.equals(band.received(), song), "小环: 字节一致");
        check(band.beginChunkSize == 486, "小环: chunkSize=486 (495-9)");
        check(band.maxConnectData <= 495, "小环: CONNECT data ≤495");
        check(band.maxBurst <= 3, "小环: 窗口 ≤3 (实际 " + band.maxBurst + ")");
        check(!band.dataNoReply, "小环: DATA 不带 NO_REPLY");
    }

    private static void resume() throws Exception {
        MockBand band = new MockBand(16, 2048);
        byte[] song = pattern(50_000);
        band.presetPrefix = Arrays.copyOf(song, 2016 * 2);
        Results r = run(band, List.of(new StubSong("s1", song)));
        check(r.done.equals(List.of(true)), "续传: 完成");
        check(band.firstDataOffset == 2016 * 2, "续传: 首片从断点偏移发");
        check(Arrays.equals(band.received(), song), "续传: 字节一致");
    }

    private static void doneErrorContinues() throws Exception {
        MockBand band = new MockBand(16, 2048);
        band.doneErrorForId = "bad";
        Results r = run(band, List.of(new StubSong("bad", pattern(3_000)),
                new StubSong("good", pattern(4_000))));
        check(r.done.equals(List.of(false, true)), "DONE 失败: 记失败并继续下一首");
    }

    private static void alreadyOnBand() throws Exception {
        MockBand band = new MockBand(16, 2048);
        band.beginDoneOk = true; // 手环已有完整同歌：BEGIN 直接 DONE ok
        Results r = run(band, List.of(new StubSong("s1", pattern(3_000))));
        check(r.done.equals(List.of(true)), "已入库: BEGIN 直接 DONE 视为完成");
        check(band.firstDataOffset == -1, "已入库: 不发 DATA");
    }

    private static void notListening() throws Exception {
        MockBand band = new MockBand(16, 2048);
        band.listenStatus = Cpc2.CONNECT_STATUS_NOT_LISTENING;
        try {
            run(band, List.of(new StubSong("s1", pattern(1_000))));
            check(false, "未监听: 应抛异常");
        } catch (ConnectTransfer.TransferException e) {
            check(e.getMessage().contains("未在监听"), "未监听: 友好报错");
        }
    }

    // ---- harness ----

    private static final class Results {
        final List<Boolean> done = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
    }

    private static Results run(MockBand band, List<ConnectTransfer.SongSource> songs)
            throws Exception {
        Results r = new Results();
        ConnectTransfer t = new ConnectTransfer(band, new ConnectTransfer.Listener() {
            @Override public void onLog(String line) { r.logs.add(line); }
            @Override public void onProgress(int i, int c, long acked, long size) {}
            @Override public void onSongDone(int i, boolean ok, String error) { r.done.add(ok); }
        });
        t.ackStallMs = 250; // 缩短停滞重发，测试不等 3s
        t.beginAckTimeoutMs = 1000;
        t.doneTimeoutMs = 5000;
        t.run(songs);
        return r;
    }

    private static byte[] pattern(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + (i >> 8));
        return b;
    }

    private static final class StubSong implements ConnectTransfer.SongSource {
        private final String id;
        private final byte[] data;
        StubSong(String id, byte[] data) { this.id = id; this.data = data; }
        @Override public String id() { return id; }
        @Override public String ext() { return "mp3"; }
        @Override public String title() { return "歌\"名\\" + id; } // 顺带测 JSON 转义
        @Override public String artist() { return "artist"; }
        @Override public String album() { return ""; }
        @Override public long size() { return data.length; }
        @Override public long crc32() {
            CRC32 c = new CRC32(); c.update(data); return c.getValue();
        }
        @Override public long durationMs() { return 123000; }
        @Override public byte[] readAt(long offset, int length) {
            return Arrays.copyOfRange(data, (int) offset, (int) offset + length);
        }
    }

    /**
     * 模拟 Supervisor + 模块：QUERY_DEVICE 应答协商值；CONNECT_SEND 按应用协议
     * 累积接收（乱序/缺口丢弃，重复忽略），每帧回累积 ACK；END 回 DONE。
     */
    private static final class MockBand implements ConnectTransfer.Transport {
        private final int slots;
        private final int maxPayload;
        private final Deque<byte[]> inbox = new ArrayDeque<>();

        int dropSeqOnce = -1;
        byte[] presetPrefix;
        String doneErrorForId;
        int listenStatus = 0;
        boolean beginDoneOk;

        boolean listenOn, listenOff, dataNoReply, beginNoReply;
        int beginChunkSize = -1;
        int maxConnectData = 0;
        int maxBurst = 0;
        int retransmits = 0;
        long firstDataOffset = -1;

        private int burst = 0;
        private String curId;
        private long curSize;
        private byte[] buf;
        private long contiguous;
        private final java.util.Set<Long> seenOffsets = new java.util.HashSet<>();

        MockBand(int slots, int maxPayload) { this.slots = slots; this.maxPayload = maxPayload; }

        byte[] received() { return Arrays.copyOf(buf, (int) curSize); }

        @Override public void send(byte[] envelope) {
            Cpc2.Envelope env = Cpc2.decode(envelope);
            if (env == null || env.kind != Cpc2.KIND_REQUEST)
                throw new AssertionError("mock 收到非法请求帧");
            switch (env.opcode) {
                case Cpc2.OP_QUERY_DEVICE: {
                    byte[] cqd = new byte[92];
                    Cpc2.putU32(cqd, 0, 0x43514431);
                    Cpc2.putU32(cqd, 84, slots);
                    Cpc2.putU32(cqd, 88, maxPayload);
                    inbox.add(Cpc2.encodeResponse(env.opcode, env.requestId,
                            Cpc2.RESULT_COMPLETED, cqd));
                    break;
                }
                case Cpc2.OP_CONNECT_LISTEN: {
                    boolean enable = env.payload[0] == 1;
                    if (enable) listenOn = true; else listenOff = true;
                    int result = listenStatus == 0
                            ? Cpc2.RESULT_COMPLETED : Cpc2.RESULT_DISALLOWED;
                    inbox.add(Cpc2.encodeResponse(env.opcode, env.requestId, result,
                            new byte[]{(byte) listenStatus}));
                    break;
                }
                case Cpc2.OP_CONNECT_SEND: {
                    Cpc2.ConnectMessage msg = Cpc2.parseConnectMessage(env.payload);
                    if (msg == null || !"bluetooth_audio".equals(msg.moduleId))
                        throw new AssertionError("mock 收到非法 CONNECT_SEND");
                    maxConnectData = Math.max(maxConnectData, msg.data.length);
                    boolean noReply = (env.flags & Cpc2.FLAG_NO_REPLY) != 0;
                    if (!noReply) inbox.add(Cpc2.encodeResponse(env.opcode, env.requestId,
                            Cpc2.RESULT_COMPLETED, new byte[]{0}));
                    onAppMessage(msg.data, noReply);
                    break;
                }
                default:
                    throw new AssertionError("mock 收到未知 opcode " + env.opcode);
            }
        }

        private void onAppMessage(byte[] data, boolean noReply) {
            int type = data[0] & 0xFF;
            switch (type) {
                case 5: // QUERY → STATE
                    event(131, "{\"songs\":0,\"usedBytes\":0}");
                    break;
                case 1: { // BEGIN
                    beginNoReply = noReply;
                    String json = new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
                    curId = ConnectTransfer.jsonString(json, "id");
                    curSize = ConnectTransfer.jsonLong(json, "size", -1);
                    beginChunkSize = (int) ConnectTransfer.jsonLong(json, "chunkSize", -1);
                    if (ConnectTransfer.jsonLong(json, "crc32", -1) < 0
                            || ConnectTransfer.jsonString(json, "title") == null)
                        throw new AssertionError("BEGIN JSON 字段缺失: " + json);
                    if (beginDoneOk) {
                        buf = new byte[(int) curSize];
                        contiguous = curSize;
                        event(130, "{\"id\":\"" + curId + "\",\"ok\":true,\"error\":\"\"}");
                        break;
                    }
                    buf = new byte[(int) curSize];
                    contiguous = 0;
                    seenOffsets.clear();
                    firstDataOffset = -1;
                    if (presetPrefix != null) {
                        System.arraycopy(presetPrefix, 0, buf, 0, presetPrefix.length);
                        contiguous = presetPrefix.length;
                        presetPrefix = null;
                    }
                    ack();
                    break;
                }
                case 2: { // DATA
                    dataNoReply = noReply;
                    burst++;
                    maxBurst = Math.max(maxBurst, burst);
                    long seq = Cpc2.u32(data, 1) & 0xFFFFFFFFL;
                    long offset = Cpc2.u32(data, 5) & 0xFFFFFFFFL;
                    if (firstDataOffset < 0) firstDataOffset = offset;
                    if (!seenOffsets.add(offset)) retransmits++;
                    if (seq == dropSeqOnce) { dropSeqOnce = -1; ack(); break; } // 静默丢帧
                    int len = data.length - 9;
                    if (offset == contiguous) {
                        System.arraycopy(data, 9, buf, (int) offset, len);
                        contiguous += len;
                    }
                    // offset<contiguous 重复、offset>contiguous 缺口：都只回累积 ack
                    ack();
                    break;
                }
                case 3: { // END
                    if (contiguous >= curSize) {
                        if (curId.equals(doneErrorForId)) {
                            event(130, "{\"id\":\"" + curId
                                    + "\",\"ok\":false,\"error\":\"disk full\"}");
                        } else {
                            event(130, "{\"id\":\"" + curId + "\",\"ok\":true,\"error\":\"\"}");
                        }
                    } else {
                        ack();
                    }
                    break;
                }
                case 4: // ABORT
                    break;
                default:
                    throw new AssertionError("mock 收到未知应用 type " + type);
            }
        }

        private void ack() {
            // 原生模块 window 报字节数：WINDOW_CHUNKS(8) × chunkSize
            event(129, "{\"id\":\"" + curId + "\",\"nextOffset\":" + contiguous
                    + ",\"window\":" + (8 * Math.max(1, beginChunkSize)) + "}");
        }

        private void event(int type, String json) {
            byte[] data = new byte[1 + json.getBytes(StandardCharsets.UTF_8).length];
            data[0] = (byte) type;
            System.arraycopy(json.getBytes(StandardCharsets.UTF_8), 0, data, 1, data.length - 1);
            if (data.length > Cpc2.CONNECT_DATA_MAX)
                throw new AssertionError("模块→手机 data 超 480");
            inbox.add(Cpc2.encodeEvent(Cpc2.OP_CONNECT_MESSAGE,
                    Cpc2.connectSendPayload("bluetooth_audio", data)));
        }

        @Override public byte[] poll(long timeoutMs) throws IOException {
            byte[] env = inbox.poll();
            if (env != null) { burst = 0; return env; }
            try { Thread.sleep(Math.min(timeoutMs, 5)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return null;
        }
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("ok - " + name);
    }
}
