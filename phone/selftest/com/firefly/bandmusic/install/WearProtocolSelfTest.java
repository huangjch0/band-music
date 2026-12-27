package com.firefly.bandmusic.install;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * JVM 自测：与 minstall encoding.rs / quickapp.rs 的 golden 向量对拍。
 * 运行（在 phone/ 目录）：
 *   javac -d /tmp/bm-selftest app/src/main/java/com/firefly/bandmusic/install/WearProtocol.java \
 *       selftest/com/firefly/bandmusic/install/WearProtocolSelfTest.java
 *   java -cp /tmp/bm-selftest com.firefly.bandmusic.install.WearProtocolSelfTest
 */
public final class WearProtocolSelfTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        // golden 值抄自 minstall encoding.rs tests（POC self_test 验证过）
        String gSessionPayload = "0101030001000002020000fc03020020000402001027";
        String gPhoneNonceCmd = "0801101a1a15f201120a1000000000000000000000000000000000";
        String gWatchNonceCmd = "0801101a1a37fa01340a10000000000000000000000000000000001220"
                + "11".repeat(32);
        String gAuthStep3Cmd = "0801101b1a378202340a10000000000000000000000000000000001220"
                + "11".repeat(32);
        String gDeviceInfo = "080015000008421a03504f4320e0012a02434e";
        String gCcmOut = "eed3267521be8d33e40d8b9a42022d3cb1f7d769";
        String gCtrOut = "14f42f3141958835925097f1ac005c504d271f9022197c014f5a8dee8f83adaf";

        check(WearProtocol.crc16Arc("123456789".getBytes(StandardCharsets.US_ASCII)) == 0xBB3D,
                "crc16_arc 标准向量");

        byte[] frame = WearProtocol.sessionConfigFrame(1);
        checkEq(hex(frame), "a5a5020016001d4d" + gSessionPayload, "SESSION_CONFIG 帧 golden");

        byte[] zeros16 = new byte[16];
        byte[] ones32 = new byte[32];
        Arrays.fill(ones32, (byte) 0x11);
        checkEq(hex(WearProtocol.encodeCommandPhoneNonce(zeros16)), gPhoneNonceCmd, "PhoneNonce 命令");
        checkEq(hex(WearProtocol.encodeCommandWatchNonce(zeros16, ones32)), gWatchNonceCmd,
                "WatchNonce 命令");
        checkEq(hex(WearProtocol.encodeCommandAuthStep3(zeros16, ones32)), gAuthStep3Cmd,
                "AuthStep3 命令");
        checkEq(hex(WearProtocol.encodeAuthDeviceInfo(0, 34.0f,
                "POC".getBytes(StandardCharsets.US_ASCII), 224,
                "CN".getBytes(StandardCharsets.US_ASCII))), gDeviceInfo, "AuthDeviceInfo");

        byte[] key = unhex("2b7e151628aed2a6abf7158809cf4f3c");
        byte[] plain = unhex("6bc1bee22e409f96e93d7e117393172a");
        checkEq(hex(WearProtocol.encryptV1(key, unhex("deadbeef"), 7, plain)), gCcmOut,
                "AES-128-CCM golden");
        byte[] plain32 = WearProtocol.concat(plain, plain);
        checkEq(hex(WearProtocol.encryptV2(key, plain32)), gCtrOut, "AES-128-CTR golden");
        check(Arrays.equals(WearProtocol.encryptV2(key, WearProtocol.encryptV2(key, plain32)), plain32),
                "CTR 对称往返");

        // derive_session 确定性 + HMAC 正反例（encoding.rs 同款断言）
        byte[] secret = unhex("00112233445566778899aabbccddeeff");
        byte[] pn = unhex("000102030405060708090a0b0c0d0e0f");
        byte[] wn = unhex("101112131415161718191a1b1c1d1e1f");
        byte[] d1 = WearProtocol.deriveSession(secret, pn, wn);
        check(d1.length == 64 && Arrays.equals(d1, WearProtocol.deriveSession(secret, pn, wn)),
                "derive_session 64B 确定性");
        byte[] decKey = Arrays.copyOfRange(d1, 0, 16);
        byte[] wh = WearProtocol.hmacSha256(decKey, WearProtocol.concat(wn, pn));
        check(WearProtocol.verifyWatchHmac(decKey, wn, pn, wh), "watch HMAC 正例");
        wh[0] ^= 1;
        check(!WearProtocol.verifyWatchHmac(decKey, wn, pn, wh), "watch HMAC 反例");

        // 累积器：1 字节切块 + 非法前缀重同步
        WearProtocol.Accumulator acc = new WearProtocol.Accumulator();
        byte[] stream = WearProtocol.concat(frame,
                WearProtocol.encodeFrame(WearProtocol.PKT_DATA, 3, new byte[]{1, 1, 8, 1}),
                WearProtocol.ackFrame(9));
        int count = 0;
        for (byte b : stream) { acc.feed(new byte[]{b}, 0, 1); count += acc.drain().size(); }
        check(count == 3, "累积器逐字节切帧");
        WearProtocol.Accumulator acc2 = new WearProtocol.Accumulator();
        byte[] junk = WearProtocol.concat(new byte[]{(byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef}, stream);
        acc2.feed(junk, 0, junk.length);
        List<WearProtocol.Frame> frames = acc2.drain();
        check(frames.size() == 3 && frames.get(0).type == WearProtocol.PKT_SESSION_CONFIG,
                "累积器非法前缀重同步");

        // authkey 解析/提取
        check(WearProtocol.parseAuthkey("abababababababababababababababab") != null, "authkey 解析");
        check(WearProtocol.parseAuthkey("0xabababababababababababababababab") != null, "authkey 0x 前缀");
        check(WearProtocol.parseAuthkey("zzababababababababababababababab") == null, "authkey 非法");
        check("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".equals(WearProtocol.extractAuthkeyFromLog(
                "{\"encryptKey\": \"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\"} x "
                        + "{\"encryptKey\": \"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\", \"authKey\": null}")),
                "日志取最后一次 encryptKey");
        check("abababababababababababababababab".equals(
                WearProtocol.extractAuthkey("  ABABABABABABABABABABABABABABABAB ")), "剪贴板提取");

        // WearPacket 编码（encoding.rs wearpacket_encode_parse / quickapp.rs 同款）
        byte[] wfPrepare = WearProtocol.encodeWatchfacePrepare("167210067", 2492348);
        check(wfPrepare[0] == 0x08 && wfPrepare[1] == 0x04 && wfPrepare[2] == 0x10 && wfPrepare[3] == 0x04,
                "WatchFace prepare 头");
        byte[] mass = WearProtocol.encodeMassPrepare(new byte[16], 100, WearProtocol.MASS_TYPE_WATCHFACE);
        check(mass[0] == 0x08 && mass[1] == 0x16 && ((mass[4] & 0xFF) >> 3) == 24,
                "Mass prepare type=22 payload字段=24");
        byte[] appReq = WearProtocol.encodeAppInstallRequest("com.example.test", 7, 42);
        checkEq(hex(appReq), "08141001b2011812160a10" + hex("com.example.test".getBytes(StandardCharsets.US_ASCII))
                + "1007182a", "快应用安装请求 golden");

        // MASS 分片结构：小 slice 强行多片，校验头与重组
        byte[] data = new byte[500];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        List<byte[]> massFrames = WearProtocol.buildMassFrames(data, 128, WearProtocol.MASS_TYPE_APP);
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        for (int i = 0; i < massFrames.size(); i++) {
            byte[] p = massFrames.get(i);
            check(p[0] == 2 && p[1] == 1
                    && (p[2] & 0xFF) + ((p[3] & 0xFF) << 8) == massFrames.size()
                    && (p[4] & 0xFF) + ((p[5] & 0xFF) << 8) == i + 1, "MASS 分片头 " + i);
            reassembled.write(p, 6, p.length - 6);
        }
        byte[] joined = reassembled.toByteArray();
        check(joined[0] == 0 && joined[1] == 64
                && Arrays.equals(Arrays.copyOfRange(joined, 2, 18), WearProtocol.md5(data))
                && joined.length == 1 + 1 + 16 + 4 + data.length + 4, "MASS 待传流结构");

        // 表盘 ID / rpk 包名
        byte[] bin = new byte[256];
        bin[0] = 0x5A; bin[1] = (byte) 0xA5;
        System.arraycopy("000000000031".getBytes(StandardCharsets.US_ASCII), 0, bin, 0x28, 12);
        check("000000000031".equals(WearProtocol.parseWatchfaceId(bin)), "表盘 ID 解析");
        bin[0x28] = 'x';
        check(WearProtocol.parseWatchfaceId(bin) == null, "表盘 ID 非数字拒绝");
        check("com.firefly.bandmusic".equals(WearProtocol.parseRpkPackage(makeRpk())), "rpk 包名解析");

        // 列表解析往返构造
        byte[] entry = WearProtocol.fieldBytes(1, "12345".getBytes(StandardCharsets.UTF_8));
        byte[] container = WearProtocol.fieldBytes(1, entry);
        byte[] wfList = WearProtocol.concat(WearProtocol.fieldVarint(1, 4),
                WearProtocol.fieldVarint(2, 0),
                WearProtocol.fieldBytes(6, WearProtocol.fieldBytes(1, container)));
        check(WearProtocol.parseWatchfaceList(wfList).equals(List.of("12345")), "表盘列表解析");
        byte[] appEntry = WearProtocol.fieldBytes(1,
                WearProtocol.fieldBytes(1, "com.firefly.bandmusic".getBytes(StandardCharsets.UTF_8)));
        byte[] appList = WearProtocol.concat(WearProtocol.fieldVarint(1, 20),
                WearProtocol.fieldVarint(2, 0),
                WearProtocol.fieldBytes(22, WearProtocol.fieldBytes(1, appEntry)));
        check(WearProtocol.parseQuickAppPackages(appList).equals(List.of("com.firefly.bandmusic")),
                "快应用列表解析");

        System.out.println("ALL " + passed + " CHECKS PASSED");
    }

    private static byte[] makeRpk() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos)) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(("{\"package\":\"com.firefly.bandmusic\",\"name\":\"BandMusic\","
                    + "\"versionName\":\"0.2.0\",\"versionCode\":2,"
                    + "\"deviceTypeList\":[\"watch\"]}").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bos.toByteArray();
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

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
