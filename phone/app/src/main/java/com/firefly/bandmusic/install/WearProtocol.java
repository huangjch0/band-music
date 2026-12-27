package com.firefly.bandmusic.install;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * minstall 直装协议的纯 Java 移植（无 Android 依赖，JVM 可测）。
 *
 * 来源：minstall/src-tauri/src/protocol/{consts,encoding,watchface,quickapp}.rs
 * （真机验证值，见 band-music/docs/no-astrobox-install.md §1）。改协议数值先对源文件。
 */
public final class WearProtocol {
    private WearProtocol() {}

    // ---- consts.rs ----
    public static final String SPP_UUID = "00001101-0000-1000-8000-00805f9b34fb";
    public static final byte[] V1_HELLO = {
            (byte) 0xba, (byte) 0xdc, (byte) 0xfe, 0x00, (byte) 0xc0, 0x03,
            0x00, 0x00, 0x01, 0x00, (byte) 0xef};
    public static final int PKT_ACK = 1, PKT_SESSION_CONFIG = 2, PKT_DATA = 3;
    public static final int HEADER_LEN = 8;
    public static final int CH_PROTOBUF = 1, CH_DATA = 2;
    public static final int OP_PLAINTEXT = 1, OP_ENCRYPTED = 2;
    public static final int TYPE_WATCH_FACE = 4, TYPE_THIRDPARTY_APP = 20, TYPE_MASS = 22;
    public static final int PAYLOAD_THIRDPARTY_APP = 22, PAYLOAD_MASS = 24; // 注意与 type 区分
    public static final int ID_GET_INSTALLED_LIST = 0, ID_PREPARE_WATCHFACE = 4,
            ID_PREPARE_APP = 1, ID_REPORT_APP_RESULT = 2, ID_REPORT_RESULT = 5, ID_MASS_PREPARE = 0;
    public static final int MASS_TYPE_WATCHFACE = 16, MASS_TYPE_APP = 64;
    public static final int MASS_FRAME_OVERHEAD = 6, DEFAULT_SLICE_LENGTH = 12288, MASS_BATCH = 18;
    public static final int RESULT_SUCCESS = 2, RESULT_USED = 3; // 表盘 InstallResult
    public static final int APP_INSTALL_VERSION_MARKER = 114514; // quickapp.rs 同款非零标记

    // ---- CRC-16/ARC ----
    public static int crc16Arc(byte[] data) {
        int crc = 0;
        for (byte b : data) {
            crc ^= b & 0xFF;
            for (int i = 0; i < 8; i++) {
                crc = (crc & 1) == 1 ? (crc >> 1) ^ 0xA001 : crc >> 1;
            }
        }
        return crc & 0xFFFF;
    }

    // ---- V2 帧 ----
    public static final class Frame {
        public final int type, seq;
        public final byte[] payload;
        Frame(int type, int seq, byte[] payload) { this.type = type; this.seq = seq; this.payload = payload; }
    }

    public static byte[] encodeFrame(int type, int seq, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_LEN + payload.length);
        out.write(0xA5); out.write(0xA5);
        out.write(type & 0x0F); out.write(seq & 0xFF);
        out.write(payload.length & 0xFF); out.write((payload.length >> 8) & 0xFF);
        int crc = crc16Arc(payload);
        out.write(crc & 0xFF); out.write((crc >> 8) & 0xFF);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    public static byte[] ackFrame(int seq) { return encodeFrame(PKT_ACK, seq, new byte[0]); }

    public static byte[] sessionConfigFrame(int opcode) {
        // TLV 照抄 encoding.rs build_session_config（golden 验证）
        int[][] tlvs = {{1, 0x01, 0x00, 0x00}, {2, 0x00, 0xFC}, {3, 0x20, 0x00}, {4, 0x10, 0x27}};
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(opcode);
        for (int[] t : tlvs) {
            p.write(t[0]);
            int len = t.length - 1;
            p.write(len & 0xFF); p.write((len >> 8) & 0xFF);
            for (int i = 1; i < t.length; i++) p.write(t[i]);
        }
        return encodeFrame(PKT_SESSION_CONFIG, 0, p.toByteArray());
    }

    public static byte[] protobufFrame(int seq, byte[] cmd, boolean encrypt, byte[] key) {
        byte[] body = encrypt ? encryptV2(key, cmd) : cmd;
        byte[] payload = new byte[2 + body.length];
        payload[0] = CH_PROTOBUF;
        payload[1] = (byte) (encrypt ? OP_ENCRYPTED : OP_PLAINTEXT);
        System.arraycopy(body, 0, payload, 2, body.length);
        return encodeFrame(PKT_DATA, seq, payload);
    }

    /** 字节流切帧 + 非法前缀重同步（encoding.rs V2Accumulator 语义）。 */
    public static final class Accumulator {
        private byte[] buf = new byte[0];

        public synchronized void feed(byte[] data, int off, int len) {
            byte[] next = Arrays.copyOf(buf, buf.length + len);
            System.arraycopy(data, off, next, buf.length, len);
            buf = next;
        }

        public synchronized List<Frame> drain() {
            List<Frame> frames = new ArrayList<>();
            while (true) {
                if (buf.length < HEADER_LEN) break;
                if (buf[0] != (byte) 0xA5 || buf[1] != (byte) 0xA5) { resync(); continue; }
                int payloadLen = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
                if (buf.length < HEADER_LEN + payloadLen) break;
                byte[] payload = Arrays.copyOfRange(buf, HEADER_LEN, HEADER_LEN + payloadLen);
                int given = (buf[6] & 0xFF) | ((buf[7] & 0xFF) << 8);
                if (crc16Arc(payload) != given) { resync(); continue; }
                frames.add(new Frame(buf[2] & 0x0F, buf[3] & 0xFF, payload));
                buf = Arrays.copyOfRange(buf, HEADER_LEN + payloadLen, buf.length);
            }
            return frames;
        }

        private void resync() {
            for (int i = 1; i + 1 < buf.length; i++) {
                if (buf[i] == (byte) 0xA5 && buf[i + 1] == (byte) 0xA5) {
                    buf = Arrays.copyOfRange(buf, i, buf.length);
                    return;
                }
            }
            // 只保留可能的半个 preamble
            buf = buf.length > 0 && buf[buf.length - 1] == (byte) 0xA5
                    ? new byte[]{(byte) 0xA5} : new byte[0];
        }
    }

    // ---- protobuf 手写编解码 ----
    public static byte[] varint(long n) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            int b = (int) (n & 0x7F);
            n >>>= 7;
            if (n == 0) { out.write(b); return out.toByteArray(); }
            out.write(b | 0x80);
        }
    }

    public static byte[] fieldVarint(long num, long value) {
        return concat(varint(num << 3), varint(value));
    }

    public static byte[] fieldBytes(long num, byte[] data) {
        return concat(varint((num << 3) | 2), varint(data.length), data);
    }

    public static byte[] fieldFixed32(long num, float value) {
        int bits = Float.floatToIntBits(value);
        return concat(varint((num << 3) | 5),
                new byte[]{(byte) bits, (byte) (bits >> 8), (byte) (bits >> 16), (byte) (bits >> 24)});
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    public static final class ProtoField {
        public final long num;
        public final Long varint;   // wire type 0
        public final byte[] bytes;  // wire type 2（及 1/5 原始字节）
        ProtoField(long num, Long varint, byte[] bytes) {
            this.num = num; this.varint = varint; this.bytes = bytes;
        }
    }

    /** 解析失败返回 null（与 Rust parse_proto_fields 的 Err 对应）。 */
    public static List<ProtoField> parseProto(byte[] data) {
        List<ProtoField> fields = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < data.length) {
            Long tag = readVarint(data, pos);
            if (tag == null) return null;
            long num = tag >> 3;
            int wt = (int) (tag & 7);
            switch (wt) {
                case 0: {
                    Long v = readVarint(data, pos);
                    if (v == null) return null;
                    fields.add(new ProtoField(num, v, null));
                    break;
                }
                case 2: {
                    Long len = readVarint(data, pos);
                    if (len == null || len < 0 || pos[0] + len > data.length) return null;
                    fields.add(new ProtoField(num, null,
                            Arrays.copyOfRange(data, pos[0], pos[0] + len.intValue())));
                    pos[0] += len.intValue();
                    break;
                }
                case 1: case 5: {
                    int n = wt == 1 ? 8 : 4;
                    if (pos[0] + n > data.length) return null;
                    fields.add(new ProtoField(num, null,
                            Arrays.copyOfRange(data, pos[0], pos[0] + n)));
                    pos[0] += n;
                    break;
                }
                default: return null;
            }
        }
        return fields;
    }

    private static Long readVarint(byte[] data, int[] pos) {
        long result = 0;
        int shift = 0;
        while (true) {
            if (pos[0] >= data.length) return null;
            int b = data[pos[0]++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
            if (shift > 63) return null;
        }
    }

    // ---- 认证算法 ----
    public static byte[] hmacSha256(byte[] key, byte[] msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(msg);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** 派生 64B：decKey[0..16] encKey[16..32] decNonce[32..36] encNonce[36..40]。 */
    public static byte[] deriveSession(byte[] secret, byte[] phoneNonce, byte[] watchNonce) {
        byte[] intermediate = hmacSha256(concat(phoneNonce, watchNonce), secret);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] tmp = new byte[0];
        int counter = 1;
        while (out.size() < 64) {
            tmp = hmacSha256(intermediate,
                    concat(tmp, "miwear-auth".getBytes(StandardCharsets.US_ASCII),
                            new byte[]{(byte) counter}));
            out.write(tmp, 0, tmp.length);
            counter++;
        }
        return Arrays.copyOf(out.toByteArray(), 64);
    }

    public static boolean verifyWatchHmac(byte[] decKey, byte[] watchNonce, byte[] phoneNonce,
                                          byte[] watchHmac) {
        byte[] expected = hmacSha256(decKey, concat(watchNonce, phoneNonce));
        return MessageDigest.isEqual(expected, watchHmac);
    }

    public static byte[] phoneAck(byte[] encKey, byte[] phoneNonce, byte[] watchNonce) {
        return hmacSha256(encKey, concat(phoneNonce, watchNonce));
    }

    private static byte[] aesBlock(byte[] key, byte[] block16) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(block16);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /**
     * AES-128-CCM（nonce=encNonce4||0*4||counter u32LE，tag 4B，无 AAD），
     * 基于 AES/ECB 手写，避免依赖 Android 上 AES/CCM 的可用性（方案文档 §1.5）。
     * 输出 ct||tag，与 encoding.rs encrypt_v1 对拍（golden 见自测）。
     */
    public static byte[] encryptV1(byte[] key, byte[] encNonce4, int counter, byte[] plain) {
        byte[] nonce = new byte[12];
        System.arraycopy(encNonce4, 0, nonce, 0, 4);
        nonce[8] = (byte) counter; nonce[9] = (byte) (counter >> 8);
        nonce[10] = (byte) (counter >> 16); nonce[11] = (byte) (counter >> 24);
        // L = 15-12 = 3；B0 flags: Adata=0, M'=(4-2)/2=1, L'=L-1=2
        byte[] b0 = new byte[16];
        b0[0] = (1 << 3) | 2;
        System.arraycopy(nonce, 0, b0, 1, 12);
        b0[13] = (byte) (plain.length >> 16); b0[14] = (byte) (plain.length >> 8);
        b0[15] = (byte) plain.length;
        byte[] mac = aesBlock(key, b0);
        for (int off = 0; off < plain.length; off += 16) {
            byte[] block = new byte[16];
            int n = Math.min(16, plain.length - off);
            System.arraycopy(plain, off, block, 0, n);
            for (int i = 0; i < 16; i++) block[i] ^= mac[i];
            mac = aesBlock(key, block);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int off = 0, ctr = 1; off < plain.length; off += 16, ctr++) {
            byte[] ks = aesBlock(key, ctrBlock(nonce, ctr));
            int n = Math.min(16, plain.length - off);
            for (int i = 0; i < n; i++) out.write(plain[off + i] ^ ks[i]);
        }
        byte[] mask = aesBlock(key, ctrBlock(nonce, 0));
        for (int i = 0; i < 4; i++) out.write(mac[i] ^ mask[i]);
        return out.toByteArray();
    }

    private static byte[] ctrBlock(byte[] nonce12, int ctr) {
        byte[] block = new byte[16];
        block[0] = 2; // L' = 2
        System.arraycopy(nonce12, 0, block, 1, 12);
        block[13] = (byte) (ctr >> 16); block[14] = (byte) (ctr >> 8); block[15] = (byte) ctr;
        return block;
    }

    /** AES-128-CTR，key 即 IV（legacy quirk）。加解密对称。 */
    public static byte[] encryptV2(byte[] key, byte[] data) {
        try {
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
            return c.doFinal(data);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** 32 hex（可带 0x）→ 16 字节；非法返回 null。 */
    public static byte[] parseAuthkey(String hex) {
        if (hex == null) return null;
        String s = hex.trim();
        if (s.length() >= 2 && s.substring(0, 2).equalsIgnoreCase("0x")) s = s.substring(2);
        if (s.length() != 32) return null;
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            int v;
            try { v = Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16); }
            catch (NumberFormatException e) { return null; }
            out[i] = (byte) v;
        }
        return out;
    }

    private static final Pattern FIELD_KEY =
            Pattern.compile("\"(encryptKey|token)\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");
    private static final Pattern HEX32 = Pattern.compile("(?:0[xX])?[0-9a-fA-F]{32}");

    /** 从日志文本提取最后一次 encryptKey/token（当前绑定）；无则 null。authKey 恒 null 勿用。 */
    public static String extractAuthkeyFromLog(String text) {
        if (text == null) return null;
        Matcher m = FIELD_KEY.matcher(text);
        String last = null;
        while (m.find()) {
            String v = m.group(2).toLowerCase();
            if (!v.equals("00000000000000000000000000000000")) last = v;
        }
        return last;
    }

    /** 从任意文本（剪贴板/粘贴）提取 32hex；优先 encryptKey 字段形态。 */
    public static String extractAuthkey(String text) {
        String fromLog = extractAuthkeyFromLog(text);
        if (fromLog != null) return fromLog;
        if (text == null) return null;
        Matcher m = HEX32.matcher(text.trim());
        if (!m.find()) return null;
        String v = m.group();
        if (v.length() > 32) v = v.substring(2);
        return v.toLowerCase();
    }

    // ---- Command（认证） ----
    public static byte[] encodeCommandPhoneNonce(byte[] nonce) {
        byte[] auth = fieldBytes(30, fieldBytes(1, nonce));
        return concat(fieldVarint(1, 1), fieldVarint(2, 26), fieldBytes(3, auth));
    }

    public static byte[] encodeCommandWatchNonce(byte[] nonce, byte[] hmac) {
        byte[] auth = fieldBytes(31, concat(fieldBytes(1, nonce), fieldBytes(2, hmac)));
        return concat(fieldVarint(1, 1), fieldVarint(2, 26), fieldBytes(3, auth));
    }

    public static byte[] encodeAuthDeviceInfo(long unknown1, float phoneApiLevel, byte[] phoneName,
                                              long unknown3, byte[] region) {
        return concat(fieldVarint(1, unknown1), fieldFixed32(2, phoneApiLevel),
                fieldBytes(3, phoneName), fieldVarint(4, unknown3), fieldBytes(5, region));
    }

    public static byte[] encodeCommandAuthStep3(byte[] encryptedNonces, byte[] encryptedDeviceInfo) {
        byte[] auth = fieldBytes(32,
                concat(fieldBytes(1, encryptedNonces), fieldBytes(2, encryptedDeviceInfo)));
        return concat(fieldVarint(1, 1), fieldVarint(2, 27), fieldBytes(3, auth));
    }

    public static final class Command {
        public Integer type, subtype;
        public byte[] phoneNonce, watchNonce, watchHmac;
    }

    public static Command parseCommand(byte[] data) {
        List<ProtoField> fields = parseProto(data);
        if (fields == null) return null;
        Command cmd = new Command();
        byte[] auth = null;
        for (ProtoField f : fields) {
            if (f.num == 1 && f.varint != null) cmd.type = f.varint.intValue();
            else if (f.num == 2 && f.varint != null) cmd.subtype = f.varint.intValue();
            else if (f.num == 3 && f.bytes != null) auth = f.bytes;
        }
        if (auth == null) return cmd; // 认证完成帧可能无 auth（Rust 版此处返回 None，谓词等价）
        List<ProtoField> af = parseProto(auth);
        if (af == null) return cmd;
        for (ProtoField f : af) {
            if (f.bytes == null) continue;
            List<ProtoField> inner = parseProto(f.bytes);
            if (inner == null) continue;
            if (f.num == 30) {
                for (ProtoField p : inner) if (p.num == 1) cmd.phoneNonce = p.bytes;
            } else if (f.num == 31) {
                for (ProtoField p : inner) {
                    if (p.num == 1) cmd.watchNonce = p.bytes;
                    else if (p.num == 2) cmd.watchHmac = p.bytes;
                }
            }
        }
        return cmd;
    }

    // ---- WearPacket ----
    private static byte[] wearPacket(int type, int id, long payloadField, byte[] body) {
        return concat(fieldVarint(1, type), fieldVarint(2, id), fieldBytes(payloadField, body));
    }

    public static byte[] encodeWatchfacePrepare(String watchfaceId, int size) {
        byte[] info = concat(fieldBytes(1, watchfaceId.getBytes(StandardCharsets.UTF_8)),
                fieldVarint(2, size), fieldVarint(3, 65536));
        return wearPacket(TYPE_WATCH_FACE, ID_PREPARE_WATCHFACE, 6, fieldBytes(6, info));
    }

    public static byte[] encodeMassPrepare(byte[] md5, int size, int dataType) {
        byte[] req = concat(fieldVarint(1, dataType), fieldBytes(2, md5), fieldVarint(3, size));
        return wearPacket(TYPE_MASS, ID_MASS_PREPARE, PAYLOAD_MASS, fieldBytes(1, req));
    }

    public static byte[] encodeGetInstalledList() {
        return concat(fieldVarint(1, TYPE_WATCH_FACE), fieldVarint(2, ID_GET_INSTALLED_LIST));
    }

    public static byte[] encodeAppInstallRequest(String pkg, int versionCode, int packageSize) {
        byte[] install = concat(fieldBytes(1, pkg.getBytes(StandardCharsets.UTF_8)),
                fieldVarint(2, versionCode), fieldVarint(3, packageSize));
        return wearPacket(TYPE_THIRDPARTY_APP, ID_PREPARE_APP, PAYLOAD_THIRDPARTY_APP,
                fieldBytes(2, install));
    }

    public static byte[] encodeGetAppList() {
        return concat(fieldVarint(1, TYPE_THIRDPARTY_APP), fieldVarint(2, 0));
    }

    public static final class WearPacket {
        public Integer type, id, prepareStatus, sliceLength, installResultCode;
    }

    /** 照抄 encoding.rs parse_wear_packet 的字段路径。 */
    public static WearPacket parseWearPacket(byte[] data) {
        List<ProtoField> fields = parseProto(data);
        if (fields == null) return null;
        WearPacket wp = new WearPacket();
        for (ProtoField f : fields) {
            if (f.num == 1 && f.varint != null) wp.type = f.varint.intValue();
            else if (f.num == 2 && f.varint != null) wp.id = f.varint.intValue();
        }
        for (ProtoField f : fields) {
            if (f.bytes == null) continue;
            if (f.num == 6) { // WatchFace payload
                List<ProtoField> wf = parseProto(f.bytes);
                if (wf == null) return null;
                for (ProtoField w : wf) {
                    if (w.num == 5 && w.varint != null) {
                        wp.prepareStatus = w.varint.intValue();
                    } else if (w.num == 7 && w.bytes != null) { // install_result{id,code=2}
                        List<ProtoField> ir = parseProto(w.bytes);
                        if (ir != null) for (ProtoField i : ir)
                            if (i.num == 2 && i.varint != null)
                                wp.installResultCode = i.varint.intValue();
                    } else if (w.num == 9 && w.bytes != null) { // prepare_reply
                        List<ProtoField> pr = parseProto(w.bytes);
                        if (pr != null) for (ProtoField p : pr) {
                            if (p.varint == null) continue;
                            if (p.num == 2) wp.prepareStatus = p.varint.intValue();
                            if (p.num == 4 || p.num == 5) wp.sliceLength = p.varint.intValue();
                        }
                    }
                }
            } else if (f.num == PAYLOAD_MASS) {
                List<ProtoField> m = parseProto(f.bytes);
                if (m == null) return null;
                for (ProtoField mf : m) {
                    if (mf.num == 2 && mf.bytes != null) { // prepare_response
                        List<ProtoField> pr = parseProto(mf.bytes);
                        if (pr != null) for (ProtoField p : pr) {
                            if (p.varint == null) continue;
                            if (p.num == 2) wp.prepareStatus = p.varint.intValue();
                            if (p.num == 5) wp.sliceLength = p.varint.intValue();
                        }
                    }
                }
            } else if (f.num == PAYLOAD_THIRDPARTY_APP) {
                List<ProtoField> tp = parseProto(f.bytes);
                if (tp == null) return null;
                for (ProtoField t : tp) {
                    if (t.bytes == null) continue;
                    if (t.num == 3) { // response{status=1, slice=2}
                        List<ProtoField> r = parseProto(t.bytes);
                        if (r != null) for (ProtoField p : r) {
                            if (p.varint == null) continue;
                            if (p.num == 1) wp.prepareStatus = p.varint.intValue();
                            else if (p.num == 2) wp.sliceLength = p.varint.intValue();
                        }
                    } else if (t.num == 4) { // result{code=1}
                        List<ProtoField> r = parseProto(t.bytes);
                        if (r != null) for (ProtoField p : r)
                            if (p.num == 1 && p.varint != null)
                                wp.installResultCode = p.varint.intValue();
                    }
                }
            }
        }
        return wp;
    }

    /** GET_INSTALLED_LIST 响应 → 表盘 id 列表（字段 6→1→1→1）。 */
    public static List<String> parseWatchfaceList(byte[] data) {
        List<String> ids = new ArrayList<>();
        List<ProtoField> fields = parseProto(data);
        if (fields == null) return ids;
        for (ProtoField f : fields) {
            if (f.num != 6 || f.bytes == null) continue;
            List<ProtoField> wf = parseProto(f.bytes);
            if (wf == null) continue;
            for (ProtoField w : wf) {
                if (w.num != 1 || w.bytes == null) continue;
                List<ProtoField> container = parseProto(w.bytes);
                if (container == null) continue;
                for (ProtoField c : container) {
                    if (c.num != 1 || c.bytes == null) continue;
                    List<ProtoField> entry = parseProto(c.bytes);
                    if (entry == null) continue;
                    for (ProtoField e : entry) {
                        if (e.num == 1 && e.bytes != null)
                            ids.add(new String(e.bytes, StandardCharsets.UTF_8));
                    }
                }
            }
        }
        return ids;
    }

    /** 快应用已装列表响应 → 包名列表（quickapp.rs parse_quick_app_packages）。 */
    public static List<String> parseQuickAppPackages(byte[] data) {
        List<String> pkgs = new ArrayList<>();
        List<ProtoField> fields = parseProto(data);
        if (fields == null) return pkgs;
        boolean isList = false;
        byte[] thirdparty = null;
        for (ProtoField f : fields) {
            if (f.num == 1 && f.varint != null && f.varint == TYPE_THIRDPARTY_APP) isList = true;
            if (f.num == 2 && f.varint != null && f.varint == 0) isList = true;
            if (f.num == PAYLOAD_THIRDPARTY_APP) thirdparty = f.bytes;
        }
        if (!isList || thirdparty == null) return pkgs;
        List<ProtoField> tp = parseProto(thirdparty);
        if (tp == null) return pkgs;
        byte[] list = null;
        for (ProtoField f : tp) if (f.num == 1) list = f.bytes;
        if (list == null) return pkgs;
        List<ProtoField> entries = parseProto(list);
        if (entries == null) return pkgs;
        for (ProtoField e : entries) {
            if (e.num != 1 || e.bytes == null) continue;
            List<ProtoField> app = parseProto(e.bytes);
            if (app == null) continue;
            for (ProtoField a : app) {
                if (a.num == 1 && a.bytes != null) {
                    pkgs.add(new String(a.bytes, StandardCharsets.UTF_8));
                    break;
                }
            }
        }
        return pkgs;
    }

    // ---- 表盘 bin / rpk ----
    /** 表盘 ID：magic 5A A5，offset 0x28 起 null 结尾纯数字。非法返回 null。 */
    public static String parseWatchfaceId(byte[] data) {
        if (data == null || data.length < 0x40
                || data[0] != 0x5A || data[1] != (byte) 0xA5) return null;
        int start = 0x28, end = start;
        while (end < data.length && data[end] != 0 && end < start + 32) end++;
        if (end == start) return null;
        String id = new String(data, start, end - start, StandardCharsets.US_ASCII);
        for (int i = 0; i < id.length(); i++)
            if (!Character.isDigit(id.charAt(i))) return null;
        return id;
    }

    /** rpk manifest.json 的 package；不是 watch 快应用或解析失败返回 null。 */
    public static String parseRpkPackage(byte[] data) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!"manifest.json".equals(entry.getName())) continue;
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = zip.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 1024 * 1024) return null;
                }
                String manifest = buf.toString(StandardCharsets.UTF_8.name());
                if (!manifest.contains("\"watch\"")) return null;
                Matcher m = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"").matcher(manifest);
                return m.find() ? m.group(1) : null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    public static byte[] md5(byte[] data) {
        try { return MessageDigest.getInstance("MD5").digest(data); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /**
     * MASS 分片帧 payload 列表（watchface.rs build_mass_frames_with_type）：
     * 待传流 [0x00, data_type, MD5, len u32LE, 文件, CRC32 u32LE]，
     * 按 slice_length-6 切片，每片 [2, 1, total u16LE, cur u16LE(从1), fragment]。
     */
    public static List<byte[]> buildMassFrames(byte[] data, int sliceLength, int dataType) {
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        framed.write(0);
        framed.write(dataType);
        byte[] md5 = md5(data);
        framed.write(md5, 0, md5.length);
        writeU32Le(framed, data.length);
        framed.write(data, 0, data.length);
        byte[] framedBytes = framed.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(framedBytes);
        ByteArrayOutputStream withCrc = new ByteArrayOutputStream();
        withCrc.write(framedBytes, 0, framedBytes.length);
        writeU32Le(withCrc, crc.getValue());
        byte[] stream = withCrc.toByteArray();

        int fragmentMax = Math.max(64, sliceLength - MASS_FRAME_OVERHEAD);
        int total = (stream.length + fragmentMax - 1) / fragmentMax;
        List<byte[]> frames = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            int start = i * fragmentMax;
            int len = Math.min(fragmentMax, stream.length - start);
            ByteArrayOutputStream payload = new ByteArrayOutputStream(6 + len);
            payload.write(CH_DATA);
            payload.write(1); // op=Write
            payload.write(total & 0xFF); payload.write((total >> 8) & 0xFF);
            payload.write((i + 1) & 0xFF); payload.write(((i + 1) >> 8) & 0xFF);
            payload.write(stream, start, len);
            frames.add(payload.toByteArray());
        }
        return frames;
    }

    private static void writeU32Le(ByteArrayOutputStream out, long v) {
        out.write((int) v & 0xFF); out.write((int) (v >> 8) & 0xFF);
        out.write((int) (v >> 16) & 0xFF); out.write((int) (v >> 24) & 0xFF);
    }
}
