package com.firefly.bandmusic.connect;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * JVM 自测：CPC2 信封编解码 golden（对 native/Canopus canopus_protocol.c 布局）+
 * CanopusConnect 载荷 + QUERY_DEVICE 协商字段。
 * 运行（在 phone/ 目录）：
 *   javac -encoding UTF-8 -d /tmp/bm-selftest app/src/main/java/com/firefly/bandmusic/connect/Cpc2.java \
 *       selftest/com/firefly/bandmusic/connect/Cpc2SelfTest.java
 *   java -cp /tmp/bm-selftest com.firefly.bandmusic.connect.Cpc2SelfTest
 */
public final class Cpc2SelfTest {
    private static int passed = 0;

    public static void main(String[] args) {
        // golden：CONNECT_SEND 请求 reqId=1 flags=NO_REPLY，载荷 kind=2 id=bluetooth_audio data=[1]
        // 头布局照 canopus_transport_v2_encode_request：magic 小端 "2CPC"、header36、kind1、
        // abi 2.0、total=36+18=54、opcode19、reqId1、flags1、result0、payload18
        byte[] payload = Cpc2.connectSendPayload("bluetooth_audio", new byte[]{1});
        checkEq(hex(payload), "020f" + hex("bluetooth_audio".getBytes(StandardCharsets.US_ASCII)) + "01",
                "CONNECT_SEND 载荷 golden");
        byte[] req = Cpc2.encodeRequest(Cpc2.OP_CONNECT_SEND, 1, Cpc2.FLAG_NO_REPLY, payload);
        String goldenHeader = "32435043"   // magic 0x43504332 小端
                + "2400"                   // header_size 36
                + "0100"                   // kind REQUEST
                + "0200"                   // abi_major 2
                + "0000"                   // abi_minor 0
                + "36000000"               // total 54
                + "13000000"               // opcode 19
                + "01000000"               // request_id 1
                + "01000000"               // flags NO_REPLY
                + "00000000"               // result 0
                + "12000000";              // payload_size 18
        checkEq(hex(Arrays.copyOf(req, 36)), goldenHeader, "CPC2 请求头 golden");
        check(req.length == 54, "CPC2 请求总长");

        // QUERY_DEVICE 空载荷请求
        byte[] q = Cpc2.encodeRequest(Cpc2.OP_QUERY_DEVICE, 7, 0, new byte[0]);
        check(q.length == 36 && q[16] == 9 && q[20] == 7, "QUERY_DEVICE 请求");

        // LISTEN 载荷
        checkEq(hex(Cpc2.connectListenPayload("bluetooth_audio", true)),
                "010f" + hex("bluetooth_audio".getBytes(StandardCharsets.US_ASCII)),
                "CONNECT_LISTEN 载荷 golden");

        // 往返：请求/响应/事件
        Cpc2.Envelope e1 = Cpc2.decode(req);
        check(e1 != null && e1.kind == 1 && e1.opcode == 19 && e1.requestId == 1
                && e1.flags == 1 && Arrays.equals(e1.payload, payload), "请求往返");
        byte[] resp = Cpc2.encodeResponse(Cpc2.OP_CONNECT_SEND, 1,
                Cpc2.RESULT_COMPLETED, new byte[]{0});
        Cpc2.Envelope e2 = Cpc2.decode(resp);
        check(e2 != null && e2.kind == 2 && e2.result == 5 && e2.payload[0] == 0, "响应往返");
        byte[] eventPayload = Cpc2.connectSendPayload("bluetooth_audio",
                new byte[]{(byte) 129, '{', '}'});
        Cpc2.Envelope e3 = Cpc2.decode(Cpc2.encodeEvent(Cpc2.OP_CONNECT_MESSAGE, eventPayload));
        check(e3 != null && e3.kind == 3 && e3.requestId == 0 && e3.opcode == 21, "事件往返");
        Cpc2.ConnectMessage msg = Cpc2.parseConnectMessage(e3.payload);
        check(msg != null && msg.kind == 2 && "bluetooth_audio".equals(msg.moduleId)
                && msg.data.length == 3 && (msg.data[0] & 0xFF) == 129, "CONNECT_MESSAGE 解析");

        // 畸形拒绝
        check(Cpc2.decode(new byte[10]) == null, "短帧拒绝");
        byte[] bad = req.clone(); bad[0] ^= 1;
        check(Cpc2.decode(bad) == null, "magic 错误拒绝");
        bad = req.clone(); bad[24] = 2; // 未知 flag bit
        check(Cpc2.decode(bad) == null, "未知 flags 拒绝");
        bad = req.clone(); bad[12] ^= 1; // total_size 不符
        check(Cpc2.decode(bad) == null, "total_size 不符拒绝");
        bad = resp.clone(); bad[20] = 0; bad[21] = 0; bad[22] = 0; bad[23] = 0;
        check(Cpc2.decode(bad) == null, "响应 request_id=0 拒绝");
        check(Cpc2.parseConnectMessage(new byte[]{2, 20, 'a'}) == null, "id 超长拒绝");
        check(Cpc2.parseConnectMessage(new byte[]{9, 1, 'a'}) == null, "kind 非法拒绝");

        // QUERY_DEVICE 协商：大帧（slots16/max2048）、小环（84B 旧载荷）、88B 无 max
        byte[] cqd = new byte[92];
        Cpc2.putU32(cqd, 0, 0x43514431);
        Cpc2.putU32(cqd, 84, 16);
        Cpc2.putU32(cqd, 88, 2048);
        Cpc2.DeviceCaps caps = Cpc2.parseQueryDevice(cqd);
        check(caps != null && caps.requestSlots == 16 && caps.maxPayload == 2048
                && caps.noReplySupported, "QUERY_DEVICE 大帧协商");
        check(caps.maxConnectData("bluetooth_audio") == 2031, "大帧 binary data 上限 2031");
        check(caps.window() == 12, "窗口 min(16-1,12)=12");

        Cpc2.DeviceCaps small = Cpc2.parseQueryDevice(Arrays.copyOf(cqd, 84));
        check(small != null && small.requestSlots == 4 && small.maxPayload == 512
                && !small.noReplySupported, "QUERY_DEVICE 旧载荷默认小环");
        check(small.maxConnectData("bluetooth_audio") == 495, "小环 binary data 上限 495");
        check(small.window() == 3, "小环窗口 3");

        byte[] cqd88 = Arrays.copyOf(cqd, 88); // 有 slots 无 max_payload
        Cpc2.DeviceCaps mid = Cpc2.parseQueryDevice(cqd88);
        check(mid != null && mid.requestSlots == 16 && mid.maxPayload == 512
                && !mid.noReplySupported && mid.window() == 12, "QUERY_DEVICE 88B 载荷");

        check(Cpc2.parseQueryDevice(new byte[92]) == null, "CQD1 magic 错误拒绝");
        check(Cpc2.parseQueryDevice(new byte[80]) == null, "QUERY_DEVICE 载荷太短拒绝");

        System.out.println("ALL " + passed + " CHECKS PASSED");
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("ok - " + name);
    }

    private static void checkEq(String actual, String expected, String name) {
        if (!actual.equals(expected))
            throw new AssertionError("FAILED: " + name + "\n  actual  =" + actual
                    + "\n  expected=" + expected);
        passed++;
        System.out.println("ok - " + name);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
