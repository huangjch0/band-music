package com.firefly.bandmusic.install;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 认证握手 + 表盘/快应用直装（阻塞式，调用方放后台线程）。
 * 移植自 minstall protocol/{auth,watchface,quickapp}.rs 的 push 流程；
 * 传输层只依赖 InputStream/OutputStream（Android 侧为 SPP socket 流）。
 */
public final class WearInstaller {

    public interface Progress {
        void onLog(String line);
        void onProgress(int sentBytes, int totalBytes);
    }

    /** Confirmed=手环明确确认/列表确认；Transferred=已传完但未收到确认（手环常不推）。 */
    public enum Outcome { CONFIRMED, TRANSFERRED }

    public static final class InstallException extends Exception {
        public InstallException(String msg) { super(msg); }
    }

    private final InputStream in;
    private final OutputStream out;
    private final Progress progress;
    private final Object writeLock = new Object();
    private final WearProtocol.Accumulator acc = new WearProtocol.Accumulator();
    private final BlockingQueue<WearProtocol.Frame> inbox = new LinkedBlockingQueue<>();
    private final Deque<WearProtocol.Frame> pending = new ArrayDeque<>(); // 非目标帧保留
    private volatile boolean closed;
    private volatile String readError;

    private byte[] encKey, decKey, encNonce4;
    private int seq = 2; // PhoneNonce=0, AuthStep3=1, 之后从 2 起

    public WearInstaller(InputStream in, OutputStream out, Progress progress) {
        this.in = in;
        this.out = out;
        this.progress = progress;
        Thread reader = new Thread(this::readLoop, "wear-spp-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void readLoop() {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                List<WearProtocol.Frame> frames;
                synchronized (acc) {
                    acc.feed(buf, 0, n);
                    frames = acc.drain();
                }
                for (WearProtocol.Frame f : frames) {
                    // DATA 帧必须回 ACK（同 seq），与 minstall drain_ack 语义一致
                    if (f.type == WearProtocol.PKT_DATA) {
                        try { write(WearProtocol.ackFrame(f.seq)); }
                        catch (IOException ignored) { /* 写失败由主流程感知 */ }
                    }
                    inbox.offer(f);
                }
            }
        } catch (IOException e) {
            readError = e.getMessage();
        } finally {
            closed = true;
        }
    }

    private void write(byte[] data) throws IOException {
        synchronized (writeLock) {
            out.write(data);
            out.flush();
        }
    }

    private interface FramePredicate { boolean test(WearProtocol.Frame f); }

    /** 等满足条件的帧；期间到达的非目标帧保留给后续等待（requeue 语义）。 */
    private WearProtocol.Frame waitFrame(FramePredicate pred, String label, int timeoutSec)
            throws InstallException {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (true) {
            for (WearProtocol.Frame f : pending) {
                if (pred.test(f)) { pending.remove(f); return f; }
            }
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) throw new InstallException("等待" + label + "超时");
            if (closed && inbox.isEmpty())
                throw new InstallException("等待" + label + "期间连接断开"
                        + (readError != null ? "：" + readError : ""));
            try {
                WearProtocol.Frame f = inbox.poll(Math.min(remain, 200), TimeUnit.MILLISECONDS);
                if (f != null) {
                    if (pred.test(f)) return f;
                    pending.addLast(f);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InstallException("已取消");
            }
        }
    }

    // ---- 认证（auth.rs authenticate） ----
    public void authenticate(String authkeyHex, String phoneName, float phoneApiLevel)
            throws InstallException {
        byte[] secret = WearProtocol.parseAuthkey(authkeyHex);
        if (secret == null) throw new InstallException("密钥应为 32 位十六进制字符");
        try {
            write(WearProtocol.V1_HELLO);
            write(WearProtocol.sessionConfigFrame(1));
            log("已连接，正在与手环握手…");
            waitFrame(f -> f.type == WearProtocol.PKT_SESSION_CONFIG
                    && f.payload.length > 0 && f.payload[0] == 2, "手环应答", 15);

            byte[] phoneNonce = new byte[16];
            new SecureRandom().nextBytes(phoneNonce);
            write(WearProtocol.protobufFrame(0,
                    WearProtocol.encodeCommandPhoneNonce(phoneNonce), false, null));

            WearProtocol.Frame watch = waitFrame(f -> {
                WearProtocol.Command c = commandOf(f);
                return c != null && c.type != null && c.type == 1
                        && c.subtype != null && c.subtype == 26 && c.watchNonce != null;
            }, "手环认证应答（若一直超时：确认手环已在小米运动健康绑定、且已退出该 App）", 10);
            WearProtocol.Command cmd = commandOf(watch);
            if (cmd.watchNonce.length != 16 || cmd.watchHmac == null)
                throw new InstallException("手环认证应答异常");
            byte[] derived = WearProtocol.deriveSession(secret, phoneNonce, cmd.watchNonce);
            decKey = Arrays.copyOfRange(derived, 0, 16);
            encKey = Arrays.copyOfRange(derived, 16, 32);
            encNonce4 = Arrays.copyOfRange(derived, 36, 40);
            if (!WearProtocol.verifyWatchHmac(decKey, cmd.watchNonce, phoneNonce, cmd.watchHmac))
                throw new InstallException("密钥不正确（与当前绑定不匹配，重新绑定后需重新提取）");

            byte[] info = WearProtocol.encodeAuthDeviceInfo(0, phoneApiLevel,
                    phoneName.getBytes(StandardCharsets.UTF_8), 224,
                    "CN".getBytes(StandardCharsets.US_ASCII));
            byte[] step3 = WearProtocol.encodeCommandAuthStep3(
                    WearProtocol.phoneAck(encKey, phoneNonce, cmd.watchNonce),
                    WearProtocol.encryptV1(encKey, encNonce4, 0, info));
            write(WearProtocol.protobufFrame(1, step3, false, null));

            waitFrame(f -> {
                WearProtocol.Command c = commandOf(f);
                return c != null && c.type != null && c.type == 1 && c.subtype != null
                        && (c.subtype == 27 || c.subtype == 5);
            }, "认证完成", 10);
            log("认证成功");
        } catch (IOException e) {
            throw new InstallException("蓝牙写入失败：" + e.getMessage());
        }
    }

    private WearProtocol.Command commandOf(WearProtocol.Frame f) {
        if (f.type != WearProtocol.PKT_DATA || f.payload.length < 2
                || (f.payload[0] & 0x0F) != WearProtocol.CH_PROTOBUF) return null;
        // 握手阶段明文
        return WearProtocol.parseCommand(Arrays.copyOfRange(f.payload, 2, f.payload.length));
    }

    // ---- 加密 WearPacket 通道 ----
    private void sendEncrypted(byte[] wp) throws InstallException {
        try {
            write(WearProtocol.protobufFrame(seq & 0xFF, wp, true, encKey));
            seq = (seq + 1) & 0xFF;
        } catch (IOException e) {
            throw new InstallException("蓝牙写入失败：" + e.getMessage());
        }
    }

    private byte[] protobufBody(WearProtocol.Frame f) {
        if (f.type != WearProtocol.PKT_DATA || f.payload.length < 2
                || (f.payload[0] & 0x0F) != WearProtocol.CH_PROTOBUF) return null;
        byte[] body = Arrays.copyOfRange(f.payload, 2, f.payload.length);
        if (f.payload[1] == WearProtocol.OP_PLAINTEXT) return body;
        if (f.payload[1] == WearProtocol.OP_ENCRYPTED)
            return WearProtocol.encryptV2(decKey, body); // CTR 对称
        return null;
    }

    private interface PacketPredicate { boolean test(WearProtocol.WearPacket wp); }

    private WearProtocol.WearPacket waitPacket(PacketPredicate pred, String label, int timeoutSec)
            throws InstallException {
        WearProtocol.Frame f = waitFrame(frame -> {
            byte[] body = protobufBody(frame);
            if (body == null) return false;
            WearProtocol.WearPacket wp = WearProtocol.parseWearPacket(body);
            return wp != null && pred.test(wp);
        }, label, timeoutSec);
        return WearProtocol.parseWearPacket(protobufBody(f));
    }

    /** MASS 分片上传：逐批（18 片）等最后一片 ACK 才发下一批（不等会丢数据）。 */
    private void sendMass(byte[] data, int sliceLength, int dataType) throws InstallException {
        List<byte[]> frames = WearProtocol.buildMassFrames(data, sliceLength, dataType);
        int total = frames.size();
        int idx = 0;
        while (idx < total) {
            int end = Math.min(idx + WearProtocol.MASS_BATCH, total);
            try {
                for (int j = idx; j < end; j++) {
                    write(WearProtocol.encodeFrame(WearProtocol.PKT_DATA, seq & 0xFF, frames.get(j)));
                    seq = (seq + 1) & 0xFF;
                }
            } catch (IOException e) {
                throw new InstallException("上传中断（第 " + (idx + 1) + "/" + total + " 片）："
                        + e.getMessage());
            }
            int lastSeq = (seq - 1) & 0xFF;
            waitFrame(f -> f.type == WearProtocol.PKT_ACK && f.seq == lastSeq,
                    "手环确认接收", 60);
            idx = end;
            progress.onProgress(Math.min(data.length, data.length * idx / total), data.length);
        }
    }

    private int massPrepare(byte[] data, int dataType) throws InstallException {
        sendEncrypted(WearProtocol.encodeMassPrepare(WearProtocol.md5(data), data.length, dataType));
        WearProtocol.WearPacket wp = waitPacket(w -> w.type != null
                        && w.type == WearProtocol.TYPE_MASS && w.id != null
                        && w.id == WearProtocol.ID_MASS_PREPARE && w.prepareStatus != null,
                "传输准备应答", 30);
        if (wp.prepareStatus != 0)
            throw new InstallException("手环拒绝传输（状态 " + wp.prepareStatus + "），可能空间不足");
        return wp.sliceLength != null ? wp.sliceLength : WearProtocol.DEFAULT_SLICE_LENGTH;
    }

    // ---- 表盘安装（watchface.rs push） ----
    public Outcome pushWatchface(byte[] data) throws InstallException {
        String id = WearProtocol.parseWatchfaceId(data);
        if (id == null) throw new InstallException("安装文件不是有效的表盘文件");
        sendEncrypted(WearProtocol.encodeWatchfacePrepare(id, data.length));
        WearProtocol.WearPacket wp = waitPacket(w -> w.type != null
                        && w.type == WearProtocol.TYPE_WATCH_FACE && w.id != null
                        && w.id == WearProtocol.ID_PREPARE_WATCHFACE && w.prepareStatus != null,
                "表盘安装准备应答", 15);
        if (wp.prepareStatus != 0)
            throw new InstallException("手环拒绝安装表盘（状态 " + wp.prepareStatus + "）");
        int slice = massPrepare(data, WearProtocol.MASS_TYPE_WATCHFACE);
        log("正在上传（" + data.length / 1024 + " KB）…");
        sendMass(data, slice, WearProtocol.MASS_TYPE_WATCHFACE);
        try {
            WearProtocol.WearPacket result = waitPacket(w -> w.type != null
                            && w.type == WearProtocol.TYPE_WATCH_FACE && w.id != null
                            && w.id == WearProtocol.ID_REPORT_RESULT && w.installResultCode != null,
                    "安装结果", 10);
            if (result.installResultCode == WearProtocol.RESULT_SUCCESS
                    || result.installResultCode == WearProtocol.RESULT_USED)
                return Outcome.CONFIRMED;
            log("手环返回安装结果码 " + result.installResultCode + "，再查已装列表确认…");
        } catch (InstallException e) {
            log("手环未推送安装结果（常见），查已装列表确认…");
        }
        return queryWatchfaceIds().contains(id) ? Outcome.CONFIRMED : Outcome.TRANSFERRED;
    }

    public List<String> queryWatchfaceIds() {
        try {
            sendEncrypted(WearProtocol.encodeGetInstalledList());
            WearProtocol.Frame f = waitFrame(frame -> {
                byte[] body = protobufBody(frame);
                if (body == null) return false;
                WearProtocol.WearPacket wp = WearProtocol.parseWearPacket(body);
                return wp != null && wp.type != null && wp.type == WearProtocol.TYPE_WATCH_FACE
                        && wp.id != null && wp.id == WearProtocol.ID_GET_INSTALLED_LIST;
            }, "表盘列表", 10);
            return WearProtocol.parseWatchfaceList(protobufBody(f));
        } catch (InstallException e) {
            return java.util.Collections.emptyList();
        }
    }

    // ---- 快应用安装（quickapp.rs push） ----
    public Outcome pushQuickApp(byte[] data) throws InstallException {
        String pkg = WearProtocol.parseRpkPackage(data);
        if (pkg == null) throw new InstallException("安装文件不是有效的手环应用包");
        sendEncrypted(WearProtocol.encodeAppInstallRequest(
                pkg, WearProtocol.APP_INSTALL_VERSION_MARKER, data.length));
        WearProtocol.WearPacket wp = waitPacket(w -> w.type != null
                        && w.type == WearProtocol.TYPE_THIRDPARTY_APP && w.id != null
                        && w.id == WearProtocol.ID_PREPARE_APP && w.prepareStatus != null,
                "应用安装准备应答", 30);
        if (wp.prepareStatus != 0)
            throw new InstallException("手环拒绝安装应用（状态 " + wp.prepareStatus + "）");
        int slice = massPrepare(data, WearProtocol.MASS_TYPE_APP);
        log("正在上传应用（" + data.length / 1024 + " KB）…");
        sendMass(data, slice, WearProtocol.MASS_TYPE_APP);
        try {
            WearProtocol.WearPacket result = waitPacket(w -> w.type != null
                            && w.type == WearProtocol.TYPE_THIRDPARTY_APP && w.id != null
                            && w.id == WearProtocol.ID_REPORT_APP_RESULT
                            && w.installResultCode != null,
                    "应用安装结果", 10);
            if (result.installResultCode == 0) return Outcome.CONFIRMED;
            throw new InstallException("手环返回应用安装失败（码 " + result.installResultCode + "）");
        } catch (InstallException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("手环返回")) throw e;
            log("手环未推送安装结果，查已装应用列表确认…");
        }
        return queryAppPackages().contains(pkg) ? Outcome.CONFIRMED : Outcome.TRANSFERRED;
    }

    public List<String> queryAppPackages() {
        try {
            sendEncrypted(WearProtocol.encodeGetAppList());
            WearProtocol.Frame f = waitFrame(frame -> {
                byte[] body = protobufBody(frame);
                return body != null && !WearProtocol.parseQuickAppPackages(body).isEmpty();
            }, "应用列表", 20);
            return WearProtocol.parseQuickAppPackages(protobufBody(f));
        } catch (InstallException e) {
            return java.util.Collections.emptyList();
        }
    }

    // ---- Canopus L2 0x43 通道（ADR-CAN-008，认证后同一会话） ----

    /** L2 通道号 'C'；报文 [0x43][op=2 WriteEnc][AES-128-CTR(encKey, CPC2 信封)]。 */
    public static final int CH_CANOPUS = 0x43;

    /** 发一条 CPC2 信封（明文入参，本方法加密）。须先 authenticate。 */
    public void sendCanopus(byte[] cpc2Envelope) throws InstallException {
        if (encKey == null) throw new InstallException("尚未认证，不能发 Canopus 帧");
        byte[] body = WearProtocol.encryptV2(encKey, cpc2Envelope);
        byte[] payload = new byte[2 + body.length];
        payload[0] = CH_CANOPUS;
        payload[1] = (byte) WearProtocol.OP_ENCRYPTED;
        System.arraycopy(body, 0, payload, 2, body.length);
        try {
            write(WearProtocol.encodeFrame(WearProtocol.PKT_DATA, seq & 0xFF, payload));
            seq = (seq + 1) & 0xFF;
        } catch (IOException e) {
            throw new InstallException("蓝牙写入失败：" + e.getMessage());
        }
    }

    /**
     * 等下一条手环发来的 CPC2 信封（解密后明文）；超时返回 null，断连抛 InstallException。
     * 非 Canopus 帧保留在 pending 供其它等待使用（PKT_ACK 直接丢弃，避免堆积）。
     */
    public byte[] pollCanopus(long timeoutMs) throws InstallException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            for (WearProtocol.Frame f : pending) {
                byte[] env = canopusEnvelopeOf(f);
                if (env != null) { pending.remove(f); return env; }
            }
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return null;
            if (closed && inbox.isEmpty())
                throw new InstallException("连接已断开"
                        + (readError != null ? "：" + readError : ""));
            try {
                WearProtocol.Frame f = inbox.poll(Math.min(remain, 200), TimeUnit.MILLISECONDS);
                if (f == null) continue;
                byte[] env = canopusEnvelopeOf(f);
                if (env != null) return env;
                if (f.type != WearProtocol.PKT_ACK) pending.addLast(f);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InstallException("已取消");
            }
        }
    }

    private byte[] canopusEnvelopeOf(WearProtocol.Frame f) {
        if (f.type != WearProtocol.PKT_DATA || f.payload.length < 2
                || (f.payload[0] & 0xFF) != CH_CANOPUS) return null;
        byte[] body = Arrays.copyOfRange(f.payload, 2, f.payload.length);
        if (f.payload[1] == WearProtocol.OP_ENCRYPTED && decKey != null)
            return WearProtocol.encryptV2(decKey, body); // CTR 对称
        if (f.payload[1] == WearProtocol.OP_PLAINTEXT) return body;
        return null;
    }

    private void log(String line) { progress.onLog(line); }
}
