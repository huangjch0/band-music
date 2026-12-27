package com.firefly.bandmusic.connect;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * CPC2 信封 + CanopusConnect 线格式的纯 Java 编解码（无 Android 依赖，JVM 可测）。
 *
 * <p>来源（改数值先对源文件）：
 * <ul>
 *   <li>native/Canopus/abi/schema/transport-v2.json（36B 头字段表）</li>
 *   <li>native/Canopus/manager/protocol/canopus_protocol.{h,c}（编解码实现、opcode、状态码）</li>
 *   <li>native/Canopus/sdk/c/canopus_abi.h（ABI 2.0、CANOPUS_RESULT_*）</li>
 *   <li>native/Canopus/adr/ADR-CAN-008（L2 0x43 通道）/ ADR-CAN-009（CanopusConnect）</li>
 * </ul>
 *
 * <p>36B 头（全部小端）：magic u32@0（0x43504332，线上字节 "2CPC"）、header_size u16@4=36、
 * message_kind u16@6（1=REQUEST 2=RESPONSE 3=EVENT）、abi_major u16@8=2、abi_minor u16@10=0、
 * total_size u32@12、opcode u32@16、request_id u32@20（EVENT 为 0）、flags u32@24
 * （bit0=NO_REPLY，仅 CONNECT_SEND 可用）、result u32@28（仅 RESPONSE）、payload_size u32@32。
 */
public final class Cpc2 {
    private Cpc2() {}

    public static final int HEADER_SIZE = 36;
    public static final int MAGIC = 0x43504332; // "CPC2"，小端线上字节 32 43 50 43
    public static final int ABI_MAJOR = 2;
    public static final int ABI_MINOR = 0;

    public static final int KIND_REQUEST = 1;
    public static final int KIND_RESPONSE = 2;
    public static final int KIND_EVENT = 3;

    // canopus_command（canopus_protocol.h 枚举顺序）
    public static final int OP_QUERY_DEVICE = 9;
    public static final int OP_CONNECT_SEND = 19;
    public static final int OP_CONNECT_LISTEN = 20;
    public static final int OP_CONNECT_MESSAGE = 21;

    public static final int FLAG_NO_REPLY = 0x00000001;

    // CANOPUS_RESULT_*（canopus_abi.h）
    public static final int RESULT_REJECTED = 1;
    public static final int RESULT_ACCEPTED = 2;
    public static final int RESULT_QUEUED = 3;
    public static final int RESULT_RUNNING = 4;
    public static final int RESULT_COMPLETED = 5;
    public static final int RESULT_FAILED = 6;
    public static final int RESULT_DISALLOWED = 7;
    public static final int RESULT_REBOOT_REQUIRED = 8;

    /** /dev/canopus 与响应/事件的载荷上限；L2 0x43 请求可达 L2_MAX_PAYLOAD（QUERY_DEVICE +88 协商）。 */
    public static final int PROTO_MAX_PAYLOAD = 512;
    public static final int L2_MAX_PAYLOAD = 2048;

    // CanopusConnect（ADR-CAN-009）
    public static final int CONNECT_TEXT = 1;
    public static final int CONNECT_BINARY = 2;
    public static final int CONNECT_ID_MAX = 16;
    /** 模块→手机单条 data 上限（CANOPUS_CONNECT_DATA_MAX）。 */
    public static final int CONNECT_DATA_MAX = 480;
    public static final int CONNECT_STATUS_OK = 0;
    public static final int CONNECT_STATUS_MODULE = 1;        // 无此模块
    public static final int CONNECT_STATUS_NOT_LISTENING = 2; // 模块未注册监听
    public static final int CONNECT_STATUS_FULL = 3;          // 设备监听表已满
    public static final int CONNECT_STATUS_FORMAT = 4;        // 格式错误

    /** 传歌目标模块 id（native/Canopus-Module-BluetoothAudio/Canopus.toml）。 */
    public static final String MODULE_ID = "bluetooth_audio";

    /** 解码后的信封；payload 为独立副本。 */
    public static final class Envelope {
        public final int kind;
        public final int opcode;
        public final int requestId;
        public final int flags;
        public final int result; // 仅 RESPONSE 有意义
        public final byte[] payload;

        Envelope(int kind, int opcode, int requestId, int flags, int result, byte[] payload) {
            this.kind = kind;
            this.opcode = opcode;
            this.requestId = requestId;
            this.flags = flags;
            this.result = result;
            this.payload = payload;
        }
    }

    /** 编 REQUEST 信封。requestId 必须非 0；payload 不得超过 L2_MAX_PAYLOAD。 */
    public static byte[] encodeRequest(int opcode, int requestId, int flags, byte[] payload) {
        if (requestId == 0) throw new IllegalArgumentException("request_id 0 reserved for events");
        if ((flags & ~FLAG_NO_REPLY) != 0) throw new IllegalArgumentException("unknown flags " + flags);
        if (payload == null) payload = new byte[0];
        if (payload.length > L2_MAX_PAYLOAD)
            throw new IllegalArgumentException("payload " + payload.length + " > " + L2_MAX_PAYLOAD);
        return encode(KIND_REQUEST, opcode, requestId, flags, 0, payload);
    }

    /** 编 RESPONSE 信封（自测 mock 设备用；手机侧正常不发）。 */
    public static byte[] encodeResponse(int opcode, int requestId, int result, byte[] payload) {
        if (payload == null) payload = new byte[0];
        if (payload.length > PROTO_MAX_PAYLOAD)
            throw new IllegalArgumentException("response payload " + payload.length + " > 512");
        return encode(KIND_RESPONSE, opcode, requestId, 0, result, payload);
    }

    /** 编 EVENT 信封（自测 mock 设备用；request_id 恒 0）。 */
    public static byte[] encodeEvent(int opcode, byte[] payload) {
        if (payload == null) payload = new byte[0];
        if (payload.length > PROTO_MAX_PAYLOAD)
            throw new IllegalArgumentException("event payload " + payload.length + " > 512");
        return encode(KIND_EVENT, opcode, 0, 0, 0, payload);
    }

    private static byte[] encode(int kind, int opcode, int requestId, int flags, int result,
                                 byte[] payload) {
        int total = HEADER_SIZE + payload.length;
        byte[] out = new byte[total];
        putU32(out, 0, MAGIC);
        putU16(out, 4, HEADER_SIZE);
        putU16(out, 6, kind);
        putU16(out, 8, ABI_MAJOR);
        putU16(out, 10, ABI_MINOR);
        putU32(out, 12, total);
        putU32(out, 16, opcode);
        putU32(out, 20, requestId);
        putU32(out, 24, flags);
        putU32(out, 28, result);
        putU32(out, 32, payload.length);
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.length);
        return out;
    }

    /**
     * 解任意 kind 的信封；畸形返回 null（与设备端 decode 的 fail-closed 语义对应：
     * magic/header_size/kind/abi_major/total_size/payload_size/flags 任一不符即拒）。
     * abi_minor 大于本端也拒（append-only，未知新 minor 不猜）。
     */
    public static Envelope decode(byte[] buf) {
        if (buf == null || buf.length < HEADER_SIZE) return null;
        if (u32(buf, 0) != MAGIC) return null;
        int headerSize = u16(buf, 4);
        int kind = u16(buf, 6);
        if (headerSize < HEADER_SIZE || headerSize > buf.length) return null;
        if (kind != KIND_REQUEST && kind != KIND_RESPONSE && kind != KIND_EVENT) return null;
        if (u16(buf, 8) != ABI_MAJOR || u16(buf, 10) > ABI_MINOR) return null;
        long totalSize = u32(buf, 12) & 0xFFFFFFFFL;
        long payloadSize = u32(buf, 32) & 0xFFFFFFFFL;
        if (totalSize != headerSize + payloadSize || totalSize != buf.length) return null;
        if (payloadSize > L2_MAX_PAYLOAD) return null;
        int flags = u32(buf, 24);
        if ((flags & ~FLAG_NO_REPLY) != 0) return null;
        int requestId = u32(buf, 20);
        if (kind == KIND_EVENT && requestId != 0) return null;
        if (kind != KIND_EVENT && requestId == 0) return null;
        byte[] payload = Arrays.copyOfRange(buf, headerSize, buf.length);
        return new Envelope(kind, u32(buf, 16), requestId, flags, u32(buf, 28), payload);
    }

    // ---- CanopusConnect 载荷：kind/enable u8 | id_len u8 | id | data ----

    /** CONNECT_SEND 载荷（binary）。data 上限 = 协商 maxPayload - (2 + id 长度)。 */
    public static byte[] connectSendPayload(String moduleId, byte[] data) {
        byte[] id = idBytes(moduleId);
        byte[] out = new byte[2 + id.length + data.length];
        out[0] = CONNECT_BINARY;
        out[1] = (byte) id.length;
        System.arraycopy(id, 0, out, 2, id.length);
        System.arraycopy(data, 0, out, 2 + id.length, data.length);
        return out;
    }

    /** CONNECT_LISTEN 载荷（无 data）。 */
    public static byte[] connectListenPayload(String moduleId, boolean enable) {
        byte[] id = idBytes(moduleId);
        byte[] out = new byte[2 + id.length];
        out[0] = (byte) (enable ? 1 : 0);
        out[1] = (byte) id.length;
        System.arraycopy(id, 0, out, 2, id.length);
        return out;
    }

    /** CONNECT_MESSAGE 事件载荷解析结果。 */
    public static final class ConnectMessage {
        public final int kind;
        public final String moduleId;
        public final byte[] data;

        ConnectMessage(int kind, String moduleId, byte[] data) {
            this.kind = kind;
            this.moduleId = moduleId;
            this.data = data;
        }
    }

    /** 解析 CONNECT_MESSAGE 载荷；畸形返回 null。 */
    public static ConnectMessage parseConnectMessage(byte[] payload) {
        if (payload == null || payload.length < 2) return null;
        int kind = payload[0] & 0xFF;
        int idLen = payload[1] & 0xFF;
        if (kind != CONNECT_TEXT && kind != CONNECT_BINARY) return null;
        if (idLen < 1 || idLen > CONNECT_ID_MAX || payload.length < 2 + idLen) return null;
        String id = new String(payload, 2, idLen, StandardCharsets.US_ASCII);
        byte[] data = Arrays.copyOfRange(payload, 2 + idLen, payload.length);
        return new ConnectMessage(kind, id, data);
    }

    private static byte[] idBytes(String moduleId) {
        byte[] id = moduleId.getBytes(StandardCharsets.US_ASCII);
        if (id.length < 1 || id.length > CONNECT_ID_MAX)
            throw new IllegalArgumentException("module id length " + id.length);
        for (byte b : id) {
            boolean ok = (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9') || b == '_';
            if (!ok) throw new IllegalArgumentException("module id charset: " + moduleId);
        }
        return id;
    }

    // ---- QUERY_DEVICE（CQD1）协商字段 ----

    /**
     * QUERY_DEVICE 响应载荷里与传歌相关的协商结果。
     * +84 u32 request_slots（L2 接收环深，0/缺失=未知按 4）；+88 u32 max_payload
     * （仅 L2 响应有，0/缺失=未知按 512；非 0 同时表示支持 NO_REPLY）。
     * 旧 Supervisor 载荷只有 84/88 字节，尾部字段缺失按未知处理。
     */
    public static final class DeviceCaps {
        public final int requestSlots;
        public final int maxPayload;
        public final boolean noReplySupported;

        DeviceCaps(int requestSlots, int maxPayload, boolean noReplySupported) {
            this.requestSlots = requestSlots;
            this.maxPayload = maxPayload;
            this.noReplySupported = noReplySupported;
        }

        /** CONNECT_SEND binary data 上限：maxPayload - (kind+id_len+id)。大帧 2031 / 小环 495。 */
        public int maxConnectData(String moduleId) {
            return maxPayload - (2 + moduleId.length());
        }

        /** 在途窗口：min(slots-1, 12)，至少 1（留一槽给管理器/应答，ADR-CAN-009 Lyra 先例）。 */
        public int window() {
            return Math.max(1, Math.min(requestSlots - 1, 12));
        }
    }

    /** 解析 QUERY_DEVICE 载荷；载荷太短（<84）返回 null。magic 不符也返回 null。 */
    public static DeviceCaps parseQueryDevice(byte[] payload) {
        if (payload == null || payload.length < 84) return null;
        if (u32(payload, 0) != 0x43514431) return null; // "CQD1"，小端线上字节 31 44 51 43
        int slots = payload.length >= 88 ? u32(payload, 84) : 0;
        int maxPayload = payload.length >= 92 ? u32(payload, 88) : 0;
        boolean noReply = maxPayload != 0;
        if (slots <= 0) slots = 4;
        if (maxPayload <= 0) maxPayload = PROTO_MAX_PAYLOAD;
        if (maxPayload > L2_MAX_PAYLOAD) maxPayload = L2_MAX_PAYLOAD;
        return new DeviceCaps(slots, maxPayload, noReply);
    }

    // ---- 小端读写 ----

    public static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static int u32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    public static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
    }

    public static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }
}
