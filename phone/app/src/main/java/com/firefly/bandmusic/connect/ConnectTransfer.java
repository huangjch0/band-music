package com.firefly.bandmusic.connect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * CanopusConnect 传歌会话引擎（纯 Java，无 Android 依赖，mock 传输可测）。
 *
 * <p>会话前置（调用方完成）：SPP 连接 + AuthKey 认证（install/WearInstaller），
 * 本引擎只在已认证会话上收发 L2 0x43 加密帧里的 CPC2 信封（{@link Transport}）。
 *
 * <p>流程：QUERY_DEVICE 读 request_slots(+84)/max_payload(+88) 定分片与窗口 →
 * CONNECT_LISTEN 注册监听 bluetooth_audio → 逐首 BEGIN / 窗口 DATA / 累积 ack 流控 /
 * go-back-N 重传 / END / DONE。DATA 带 NO_REPLY（设备支持时）；接收环满会静默丢帧，
 * 故靠模块累积 ack（nextOffset）推进，3s 无 ack 进展从 nextOffset 重发整个窗口。
 *
 * <p>应用协议（与原生模块约定，见 native/Canopus-Module-BluetoothAudio/docs/transfer-protocol.md）：
 * 手机→模块 BEGIN type1 [u8][JSON{id,ext,size,crc32,title,artist,album,durationMs,chunkSize}]；
 * DATA type2 [u8][seq u32LE][offset u32LE][payload]；END type3 [u8][JSON{id}]；
 * ABORT type4 [u8][JSON{id}]；QUERY type5 [u8]。
 * 模块→手机 ACK129 [u8][JSON{id,nextOffset,window}]；DONE130 [u8][JSON{id,ok,error}]；
 * STATE131 [u8][JSON{...}]。模块→手机单条 data ≤480B。
 */
public final class ConnectTransfer {

    /** 已认证会话上的 CPC2 信封收发（信封明文字节；加密/分帧由会话层负责）。 */
    public interface Transport {
        void send(byte[] cpc2Envelope) throws IOException;
        /** 返回下一条收到的 CPC2 信封；超时返回 null；连接断开抛 IOException。 */
        byte[] poll(long timeoutMs) throws IOException;
    }

    /** 一首待传歌曲；readAt 按偏移读（引擎只顺序/重传读，不整首载入也可）。 */
    public interface SongSource {
        String id();
        String ext();
        String title();
        String artist();
        String album();
        long size();
        long crc32();
        long durationMs();
        byte[] readAt(long offset, int length) throws IOException;
    }

    public interface Listener {
        void onLog(String line);
        /** ackedBytes 为模块累积确认到的偏移（真实进度）。 */
        void onProgress(int songIndex, int songCount, long ackedBytes, long totalBytes);
        void onSongDone(int songIndex, boolean ok, String error);
    }

    public static final class TransferException extends Exception {
        public TransferException(String msg) { super(msg); }
    }

    // 应用消息 type
    static final int MSG_BEGIN = 1;
    static final int MSG_DATA = 2;
    static final int MSG_END = 3;
    static final int MSG_ABORT = 4;
    static final int MSG_QUERY = 5;
    static final int MSG_ACK = 129;
    static final int MSG_DONE = 130;
    static final int MSG_STATE = 131;

    /** DATA 头：type u8 + seq u32LE + offset u32LE。 */
    static final int DATA_HEADER = 9;

    private final Transport transport;
    private final Listener listener;
    private int nextRequestId = 1;
    private volatile boolean cancelled;

    // 可调超时（自测缩短）；默认值即生产值
    long ackStallMs = 3000;       // 无 ack 进展多久 go-back-N 重发
    long rpcTimeoutMs = 10000;    // QUERY_DEVICE / CONNECT_LISTEN 应答等待
    long beginAckTimeoutMs = 5000;
    long doneTimeoutMs = 30000;   // END 后等 DONE 总时长（期间每 ackStallMs 重发 END）
    int maxStalls = 20;           // 连续无进展重发次数上限（约 60s）

    private Cpc2.DeviceCaps caps;
    private int chunkSize;
    private int window;

    public ConnectTransfer(Transport transport, Listener listener) {
        this.transport = transport;
        this.listener = listener;
    }

    /** 请求中止：引擎在下一个轮询点发 ABORT 并抛 TransferException("已取消")。 */
    public void cancel() { cancelled = true; }

    public int chunkSize() { return chunkSize; }
    public int window() { return window; }

    /** 跑完整队列；单首失败记 onSongDone(false) 后继续下一首，会话级失败抛异常。 */
    public void run(List<SongSource> songs) throws TransferException {
        try {
            negotiate();
            listen(true);
        } catch (IOException e) {
            throw new TransferException("蓝牙通信失败：" + e.getMessage());
        }
        try {
            queryState();
            for (int i = 0; i < songs.size(); i++) {
                if (cancelled) throw new TransferException("已取消");
                SongSource song = songs.get(i);
                try {
                    transferSong(song, i, songs.size());
                    listener.onSongDone(i, true, "");
                } catch (TransferException e) {
                    if (cancelled) throw e;
                    listener.onLog("《" + song.title() + "》失败：" + e.getMessage());
                    listener.onSongDone(i, false, e.getMessage());
                } catch (IOException e) {
                    throw new TransferException("蓝牙通信失败：" + e.getMessage());
                }
            }
        } finally {
            try { listen(false); } catch (Exception ignored) { /* 会话即将关闭，尽力而为 */ }
        }
    }

    // ---- 会话建立 ----

    private void negotiate() throws IOException, TransferException {
        int reqId = nextRequestId++;
        transport.send(Cpc2.encodeRequest(Cpc2.OP_QUERY_DEVICE, reqId, 0, new byte[0]));
        long deadline = System.currentTimeMillis() + rpcTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled) throw new TransferException("已取消");
            Cpc2.Envelope env = pollEnvelope(200);
            if (env == null) continue;
            if (env.kind == Cpc2.KIND_RESPONSE && env.opcode == Cpc2.OP_QUERY_DEVICE
                    && env.requestId == reqId) {
                if (env.result != Cpc2.RESULT_COMPLETED)
                    throw new TransferException("手环拒绝设备查询（result=" + env.result
                            + "），确认已安装 Canopus 框架");
                caps = Cpc2.parseQueryDevice(env.payload);
                if (caps == null)
                    throw new TransferException("手环设备查询应答异常，确认已安装 Canopus 框架");
                // 大帧采用原生推荐 2016（docs/transfer-protocol.md）；小环 495-9=486
                chunkSize = Math.min(caps.maxConnectData(Cpc2.MODULE_ID) - DATA_HEADER, 2016);
                if (chunkSize < 64)
                    throw new TransferException("手环报告的帧上限太小（max_payload="
                            + caps.maxPayload + "）");
                window = caps.window();
                listener.onLog("手环 Canopus 就绪：接收环 " + caps.requestSlots
                        + " 槽，单帧载荷上限 " + caps.maxPayload + "B，分片 "
                        + chunkSize + "B，窗口 " + window
                        + (caps.noReplySupported ? "" : "（旧框架：逐帧应答模式）"));
                return;
            }
            handleUnsolicited(env, null);
        }
        throw new TransferException("手环未响应 Canopus 查询：确认手环已安装 Canopus 框架"
                + "与 bluetooth_audio 模块、已退出小米运动健康、保持手环靠近后重试");
    }

    private void listen(boolean enable) throws IOException, TransferException {
        int reqId = nextRequestId++;
        transport.send(Cpc2.encodeRequest(Cpc2.OP_CONNECT_LISTEN, reqId, 0,
                Cpc2.connectListenPayload(Cpc2.MODULE_ID, enable)));
        if (!enable) return; // 注销不等应答
        long deadline = System.currentTimeMillis() + rpcTimeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled) throw new TransferException("已取消");
            Cpc2.Envelope env = pollEnvelope(200);
            if (env == null) continue;
            if (env.kind == Cpc2.KIND_RESPONSE && env.opcode == Cpc2.OP_CONNECT_LISTEN
                    && env.requestId == reqId) {
                checkConnectStatus(env, "注册监听");
                listener.onLog("已注册监听模块 " + Cpc2.MODULE_ID);
                return;
            }
            handleUnsolicited(env, null);
        }
        throw new TransferException("注册模块监听超时：确认 bluetooth_audio 模块已启用");
    }

    /** QUERY → STATE，仅日志展示手环曲库状态；无应答不阻塞传歌。 */
    private void queryState() {
        try {
            sendApp(new byte[]{MSG_QUERY, '{', '}'}, false);
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                Cpc2.Envelope env = pollEnvelope(200);
                if (env == null) continue;
                if (isModuleMessage(env, MSG_STATE)) {
                    listener.onLog("手环状态：" + jsonOf(env));
                    return;
                }
                handleUnsolicited(env, null);
            }
        } catch (IOException ignored) {
            // 状态查询失败不影响传歌；真断连会在 BEGIN 阶段暴露
        }
    }

    // ---- 单首传输 ----

    private void transferSong(SongSource song, int index, int count)
            throws IOException, TransferException {
        long size = song.size();
        listener.onLog("开始传《" + song.title() + "》（" + size + "B）…");
        long acked = beginSong(song);
        if (acked > 0) listener.onLog("断点续传：手环已有 " + acked + "B");
        listener.onProgress(index, count, acked, size);

        long nextToSend = acked;
        int curWindow = songWindow;
        long lastProgressAt = System.currentTimeMillis();
        long lastAcked = acked;
        int stalls = 0;
        boolean endSent = false;
        long endSentAt = 0;
        long doneDeadline = 0;

        while (true) {
            if (cancelled) {
                sendAbortQuietly(song);
                throw new TransferException("已取消");
            }
            long now = System.currentTimeMillis();

            if (acked >= size) {
                // 全部确认 → END，等 DONE；超时重发 END
                if (!endSent) {
                    sendApp(endMessage(song), false);
                    endSent = true;
                    endSentAt = now;
                    doneDeadline = now + doneTimeoutMs;
                } else if (now - endSentAt >= ackStallMs) {
                    if (now > doneDeadline)
                        throw new TransferException("手环未确认收尾（DONE 超时），"
                                + "打开手环 BandMusic 看看是否已入库");
                    sendApp(endMessage(song), false);
                    endSentAt = now;
                }
            } else {
                // 窗口内发 DATA（在途帧数 = 已发未确认的片数）
                while (nextToSend < size
                        && framesInFlight(acked, nextToSend) < curWindow) {
                    int len = (int) Math.min(chunkSize, size - nextToSend);
                    sendApp(dataMessage(song, nextToSend, len), caps.noReplySupported);
                    nextToSend += len;
                }
                if (now - lastProgressAt >= ackStallMs) {
                    // 接收环满静默丢帧或 ack 丢失：go-back-N 从累积 ack 处重发
                    if (++stalls > maxStalls)
                        throw new TransferException("手环长时间无确认（已重发 " + maxStalls
                                + " 次），保持手环靠近后重试可断点续传");
                    listener.onLog("无确认进展，从 " + acked + "B 重发（第 " + stalls + " 次）…");
                    nextToSend = acked;
                    lastProgressAt = now;
                    continue;
                }
            }

            Cpc2.Envelope env = pollEnvelope(100);
            if (env == null) continue;
            if (env.kind == Cpc2.KIND_RESPONSE) {
                // BEGIN/END/DATA（无 NO_REPLY 时）的 CPC2 应答：只查交付状态
                checkConnectStatus(env, "投递");
                continue;
            }
            if (!isModuleEvent(env)) continue;
            byte[] data = moduleData(env);
            if (data.length == 0) continue;
            int type = data[0] & 0xFF;
            if (type == MSG_ACK) {
                String json = new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
                if (!song.id().equals(jsonString(json, "id"))) continue;
                long nextOffset = jsonLong(json, "nextOffset", -1);
                int ackChunks = ackWindowChunks(jsonLong(json, "window", 0));
                if (ackChunks > 0)
                    curWindow = Math.max(1, Math.min(window, ackChunks));
                if (nextOffset > acked) {
                    acked = Math.min(nextOffset, size);
                    if (nextToSend < acked) nextToSend = acked;
                    listener.onProgress(index, count, acked, size);
                }
                if (acked > lastAcked) {
                    lastAcked = acked;
                    lastProgressAt = System.currentTimeMillis();
                    stalls = 0;
                } else if (endSent && nextOffset >= 0 && nextOffset < size) {
                    // END 后模块报告还缺数据（尾部丢失）：回到 DATA 阶段补发
                    acked = nextOffset;
                    lastAcked = acked;
                    nextToSend = acked;
                    endSent = false;
                    lastProgressAt = System.currentTimeMillis();
                    listener.onLog("手环还缺 " + (size - acked) + "B，补发中…");
                }
            } else if (type == MSG_DONE) {
                String json = new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
                if (!song.id().equals(jsonString(json, "id"))) continue;
                if (jsonBool(json, "ok", false)) {
                    listener.onProgress(index, count, size, size);
                    listener.onLog("《" + song.title() + "》传输完成");
                    return;
                }
                String error = jsonString(json, "error");
                throw new TransferException("手环入库失败"
                        + (error == null || error.isEmpty() ? "" : "：" + error));
            } else if (type == MSG_STATE) {
                listener.onLog("手环状态：" + new String(data, 1, data.length - 1,
                        StandardCharsets.UTF_8));
            }
        }
    }

    /** 本首的在途窗口（片）：传输层上限与模块 ACK window 取小，BEGIN 应答时定下。 */
    private int songWindow;

    /**
     * ACK 的 window 字段：原生模块报字节数（WINDOW_CHUNKS × chunkSize），
     * 换算成片数；若报的是小整数则按片数理解。0/缺失返回 0（不调整）。
     */
    private int ackWindowChunks(long ackWindow) {
        if (ackWindow <= 0) return 0;
        if (ackWindow >= chunkSize) return (int) Math.max(1, ackWindow / chunkSize);
        return (int) ackWindow;
    }

    /** BEGIN 并等模块 ACK（nextOffset 为断点）；超时重发 BEGIN。返回已确认偏移。 */
    private long beginSong(SongSource song) throws IOException, TransferException {
        songWindow = window;
        byte[] begin = beginMessage(song);
        long deadline = System.currentTimeMillis() + beginAckTimeoutMs * 3;
        long nextSendAt = 0;
        while (System.currentTimeMillis() < deadline) {
            if (cancelled) throw new TransferException("已取消");
            long now = System.currentTimeMillis();
            if (now >= nextSendAt) {
                sendApp(begin, false);
                nextSendAt = now + beginAckTimeoutMs;
            }
            Cpc2.Envelope env = pollEnvelope(100);
            if (env == null) continue;
            if (env.kind == Cpc2.KIND_RESPONSE) {
                checkConnectStatus(env, "投递 BEGIN");
                continue;
            }
            if (!isModuleEvent(env)) continue;
            byte[] data = moduleData(env);
            if (data.length == 0) continue;
            int type = data[0] & 0xFF;
            if (type == MSG_ACK) {
                String json = new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
                if (!song.id().equals(jsonString(json, "id"))) continue;
                int ackChunks = ackWindowChunks(jsonLong(json, "window", 0));
                if (ackChunks > 0)
                    songWindow = Math.max(1, Math.min(window, ackChunks));
                long nextOffset = jsonLong(json, "nextOffset", 0);
                return Math.max(0, Math.min(nextOffset, song.size()));
            }
            if (type == MSG_DONE) {
                String json = new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
                String doneId = jsonString(json, "id");
                if (song.id().equals(doneId) && jsonBool(json, "ok", false)) {
                    // 手环已有完整同歌：BEGIN 直接 DONE，视为全部确认（随后 END 再确认一次）
                    return song.size();
                }
                // BEGIN 解析失败时模块回 DONE ok=false 且 id 为空，同样算拒绝
                if ((song.id().equals(doneId) || doneId == null || doneId.isEmpty())
                        && !jsonBool(json, "ok", false)) {
                    String error = jsonString(json, "error");
                    throw new TransferException("手环拒绝接收"
                            + (error == null || error.isEmpty() ? "" : "：" + error));
                }
            } else if (type == MSG_STATE) {
                listener.onLog("手环状态：" + new String(data, 1, data.length - 1,
                        StandardCharsets.UTF_8));
            }
        }
        throw new TransferException("手环模块未响应 BEGIN：确认 bluetooth_audio 模块已启用、"
                + "手环上 BandMusic 已打开后重试");
    }

    private int framesInFlight(long acked, long nextToSend) {
        if (nextToSend <= acked) return 0;
        return (int) ((nextToSend - acked + chunkSize - 1) / chunkSize);
    }

    // ---- 应用消息编解码 ----

    private void sendApp(byte[] data, boolean noReply) throws IOException {
        int flags = noReply ? Cpc2.FLAG_NO_REPLY : 0;
        transport.send(Cpc2.encodeRequest(Cpc2.OP_CONNECT_SEND, nextRequestId++, flags,
                Cpc2.connectSendPayload(Cpc2.MODULE_ID, data)));
    }

    private void sendAbortQuietly(SongSource song) {
        try {
            sendApp(concat(new byte[]{MSG_ABORT},
                    ("{\"id\":\"" + jsonEscape(song.id()) + "\"}")
                            .getBytes(StandardCharsets.UTF_8)), false);
        } catch (Exception ignored) {}
    }

    byte[] beginMessage(SongSource song) {
        // 原生模块元数据上限（字节）：title 96、artist/album 64，超长整首拒绝，故先截断
        String json = "{"
                + "\"id\":\"" + jsonEscape(song.id()) + "\","
                + "\"ext\":\"" + jsonEscape(song.ext().toLowerCase(java.util.Locale.US)) + "\","
                + "\"size\":" + song.size() + ","
                + "\"crc32\":" + song.crc32() + ","
                + "\"title\":\"" + jsonEscape(truncateUtf8(song.title(), 96)) + "\","
                + "\"artist\":\"" + jsonEscape(truncateUtf8(song.artist(), 64)) + "\","
                + "\"album\":\"" + jsonEscape(truncateUtf8(song.album(), 64)) + "\","
                + "\"durationMs\":" + song.durationMs() + ","
                + "\"chunkSize\":" + chunkSize
                + "}";
        return concat(new byte[]{MSG_BEGIN}, json.getBytes(StandardCharsets.UTF_8));
    }

    /** 按 UTF-8 字节上限截断，不切碎多字节字符。 */
    static String truncateUtf8(String s, int maxBytes) {
        if (s == null) return "";
        if (s.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return s;
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            int n = new String(Character.toChars(cp))
                    .getBytes(StandardCharsets.UTF_8).length;
            if (bytes + n > maxBytes) break;
            sb.appendCodePoint(cp);
            bytes += n;
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    private byte[] dataMessage(SongSource song, long offset, int len) throws IOException {
        byte[] payload = song.readAt(offset, len);
        if (payload.length != len)
            throw new IOException("读取歌曲数据失败（offset=" + offset + "）");
        byte[] out = new byte[DATA_HEADER + len];
        out[0] = MSG_DATA;
        Cpc2.putU32(out, 1, (int) (offset / chunkSize));
        Cpc2.putU32(out, 5, (int) offset);
        System.arraycopy(payload, 0, out, DATA_HEADER, len);
        return out;
    }

    private byte[] endMessage(SongSource song) {
        return concat(new byte[]{MSG_END},
                ("{\"id\":\"" + jsonEscape(song.id()) + "\"}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ---- 收包分发 ----

    private Cpc2.Envelope pollEnvelope(long timeoutMs) throws IOException {
        byte[] raw = transport.poll(timeoutMs);
        if (raw == null) return null;
        Cpc2.Envelope env = Cpc2.decode(raw);
        if (env == null) listener.onLog("收到无法解析的 Canopus 帧，已忽略");
        return env;
    }

    private boolean isModuleEvent(Cpc2.Envelope env) {
        if (env.kind != Cpc2.KIND_EVENT || env.opcode != Cpc2.OP_CONNECT_MESSAGE) return false;
        Cpc2.ConnectMessage msg = Cpc2.parseConnectMessage(env.payload);
        return msg != null && Cpc2.MODULE_ID.equals(msg.moduleId);
    }

    private byte[] moduleData(Cpc2.Envelope env) {
        Cpc2.ConnectMessage msg = Cpc2.parseConnectMessage(env.payload);
        return msg == null ? new byte[0] : msg.data;
    }

    private boolean isModuleMessage(Cpc2.Envelope env, int type) {
        if (!isModuleEvent(env)) return false;
        byte[] data = moduleData(env);
        return data.length > 0 && (data[0] & 0xFF) == type;
    }

    private String jsonOf(Cpc2.Envelope env) {
        byte[] data = moduleData(env);
        return data.length <= 1 ? "" : new String(data, 1, data.length - 1,
                StandardCharsets.UTF_8);
    }

    /** 非目标帧的兜底处理（协商/监听阶段）：STATE 日志，其余忽略。 */
    private void handleUnsolicited(Cpc2.Envelope env, Object unused) {
        if (isModuleMessage(env, MSG_STATE))
            listener.onLog("手环状态：" + jsonOf(env));
    }

    /** CONNECT_SEND/LISTEN 的 CPC2 应答：COMPLETED+status0 才算交付。 */
    private void checkConnectStatus(Cpc2.Envelope env, String what) throws TransferException {
        if (env.opcode != Cpc2.OP_CONNECT_SEND && env.opcode != Cpc2.OP_CONNECT_LISTEN) return;
        int status = env.payload.length > 0 ? env.payload[0] & 0xFF : -1;
        if (env.result == Cpc2.RESULT_COMPLETED && status == Cpc2.CONNECT_STATUS_OK) return;
        String reason;
        switch (status) {
            case Cpc2.CONNECT_STATUS_MODULE:
                reason = "手环上没有 bluetooth_audio 模块（先一键安装）";
                break;
            case Cpc2.CONNECT_STATUS_NOT_LISTENING:
                reason = "bluetooth_audio 模块未在监听（在手环上打开 BandMusic 后重试）";
                break;
            case Cpc2.CONNECT_STATUS_FULL:
                reason = "手环监听表已满（重启手环后重试）";
                break;
            case Cpc2.CONNECT_STATUS_FORMAT:
                reason = "帧格式被手环拒绝";
                break;
            default:
                reason = "result=" + env.result + " status=" + status;
        }
        throw new TransferException(what + "失败：" + reason);
    }

    // ---- 最小 JSON（只够本协议的扁平对象） ----

    static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 取 "key":"..."（含转义还原）；无则 null。 */
    static String jsonString(String json, String key) {
        int i = findKey(json, key);
        if (i < 0) return null;
        i = skipWs(json, i);
        if (i >= json.length() || json.charAt(i) != '"') return null;
        StringBuilder sb = new StringBuilder();
        for (i++; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') return sb.toString();
            if (c == '\\' && i + 1 < json.length()) {
                char e = json.charAt(++i);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ex) { sb.append('u'); }
                        } else sb.append('u');
                        break;
                    default: sb.append(e);
                }
            } else sb.append(c);
        }
        return null;
    }

    static long jsonLong(String json, String key, long fallback) {
        int i = findKey(json, key);
        if (i < 0) return fallback;
        i = skipWs(json, i);
        int start = i;
        if (i < json.length() && json.charAt(i) == '-') i++;
        while (i < json.length() && Character.isDigit(json.charAt(i))) i++;
        if (i == start) return fallback;
        try { return Long.parseLong(json.substring(start, i)); }
        catch (NumberFormatException e) { return fallback; }
    }

    static boolean jsonBool(String json, String key, boolean fallback) {
        int i = findKey(json, key);
        if (i < 0) return fallback;
        i = skipWs(json, i);
        if (json.startsWith("true", i)) return true;
        if (json.startsWith("false", i)) return false;
        return fallback;
    }

    /** 返回 "key": 之后的位置；无则 -1。 */
    private static int findKey(String json, String key) {
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int i = json.indexOf(needle, from);
            if (i < 0) return -1;
            int j = skipWs(json, i + needle.length());
            if (j < json.length() && json.charAt(j) == ':') return j + 1;
            from = i + needle.length();
        }
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t'
                || s.charAt(i) == '\n' || s.charAt(i) == '\r')) i++;
        return i;
    }
}
