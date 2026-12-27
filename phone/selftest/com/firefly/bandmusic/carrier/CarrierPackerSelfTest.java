package com.firefly.bandmusic.carrier;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM 自测：打包假歌后回读校验 magic/ID/资源数/歌曲字节一致，
 * 以及 CONFIG 注入、容量上限、占位兼容。
 * 运行（在 phone/ 目录）：
 *   javac -encoding UTF-8 -d /tmp/bm-selftest \
 *       app/src/main/java/com/firefly/bandmusic/carrier/CarrierPacker.java \
 *       selftest/com/firefly/bandmusic/carrier/CarrierPackerSelfTest.java
 *   java -cp /tmp/bm-selftest com.firefly.bandmusic.carrier.CarrierPackerSelfTest
 */
public final class CarrierPackerSelfTest {
    private static int passed = 0;

    private static final String TEMPLATE =
            "-- carrier template (test)\n"
            + "local SONGS = __BANDMUSIC_SONGS__\n"
            + "local IMPORT_JSON = __BANDMUSIC_IMPORT_JSON__\n"
            + "print(#SONGS, IMPORT_JSON)\n";

    public static void main(String[] args) throws Exception {
        // 两首假歌：奇数长度验 4B 对齐；标题含引号/反斜杠/换行/中文验转义
        byte[] song0 = pattern(100003, 7);
        byte[] song1 = pattern(54321, 13);
        List<CarrierPacker.Song> songs = new ArrayList<>();
        songs.add(new CarrierPacker.Song("aaaa0001-100003", "歌\"名\\测试\n第二行",
                "歌手甲", "专辑《乙》", "mp3", song0.length, 180000));
        songs.add(new CarrierPacker.Song("bbbb0002-54321", "Second Song",
                "", "", "m4a", song1.length, 0));
        byte[][] data = {song0, song1};

        byte[] bin = CarrierPacker.pack(TEMPLATE, songs, (s, i) -> data[i]);

        // ---- 头 ----
        check(bin[0] == 0x5A && bin[1] == (byte) 0xA5 && bin[2] == 0x34 && bin[3] == 0x12,
                "magic 5A A5 34 12");
        check(bin[5] == 12, "ID 长度字节 = 12");
        check(le32(bin, 0x10) == 0x800, "protocol word 0x800");
        check(bin[0x1C] == 1, "face count = 1");
        check("000000000042".equals(cstr(bin, 0x28, 64)), "package-id @0x28");
        check("BandMusic传歌".equals(cstr(bin, 0x68, 64)), "name @0x68");
        int previewOffset = le32(bin, 0x20);
        check(previewOffset > 0 && previewOffset % 4 == 0, "preview offset @0x20 对齐");

        // ---- descriptor：kind0 count=1，kind5 count=3（main.lua+2 歌）----
        check(le32(bin, 168) == 0 && le32(bin, 172) == previewOffset,
                "descriptor reserved+preview");
        check(le32(bin, 176) == 1 && le32(bin, 180) == 256, "kind0 {1, elementTable}");
        check(le32(bin, 176 + 5 * 8) == 3 && le32(bin, 180 + 5 * 8) == 272,
                "kind5 {3, fileTable}");

        // ---- index + layout element ----
        check(le32(bin, 256) == 0 && le32(bin, 264) == 272 + 3 * 16
                && le32(bin, 268) == 16, "element index entry");
        int elementPayload = le32(bin, 264);
        // 文件按名排序 main.lua, song0.bin, song1.bin -> lua index 0
        check(le32(bin, elementPayload) == 0x05000000, "layout element 引用 main.lua 资源");

        // ---- file resources 回读 ----
        Map<String, byte[]> resources = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            int entry = 272 + i * 16;
            check(le32(bin, entry) == (0x05000000 | i), "file index id kind5|" + i);
            int off = le32(bin, entry + 8);
            int size = le32(bin, entry + 12);
            int head = le32(bin, off);
            int nameLen = head >>> 24;
            int fileLen = head & 0xFFFFFF;
            check(size == 20 + nameLen + fileLen, "resource size = 20+name+data (" + i + ")");
            for (int z = 0; z < 16; z++)
                check(bin[off + 4 + z] == 0, "resource 头 16 零字节");
            String name = new String(bin, off + 20, nameLen, StandardCharsets.US_ASCII);
            byte[] payload = Arrays.copyOfRange(bin, off + 20 + nameLen,
                    off + 20 + nameLen + fileLen);
            resources.put(name, payload);
            int next = off + ((size + 3) & ~3);
            check(i == 2 ? next == previewOffset : next == le32(bin, entry + 16 + 8),
                    "resource 4B 对齐衔接 (" + name + ")");
        }
        check(resources.keySet().containsAll(
                Arrays.asList("main.lua", "song0.bin", "song1.bin")), "资源名集合");
        check(Arrays.equals(resources.get("song0.bin"), song0), "song0 字节一致");
        check(Arrays.equals(resources.get("song1.bin"), song1), "song1 字节一致");

        // ---- main.lua 注入 ----
        String lua = new String(resources.get("main.lua"), StandardCharsets.UTF_8);
        check(!lua.contains("__BANDMUSIC_"), "占位已被替换");
        check(lua.contains("res=\"song0.bin\"") && lua.contains("res=\"song1.bin\""),
                "SONGS 含 res 资源名");
        check(lua.contains("file=\"aaaa0001-100003.mp3\"")
                && lua.contains("file=\"bbbb0002-54321.m4a\""), "SONGS 含目标 file");
        check(lua.contains("size=100003") && lua.contains("size=54321"), "SONGS 含 size");
        check(lua.contains("title=\"歌\\\"名\\\\测试\\n第二行\""),
                "SONGS 标题 Lua 转义（引号/反斜杠/换行）");
        check(lua.contains("\\\"id\\\":\\\"aaaa0001-100003\\\""),
                "IMPORT_JSON 是转义后的 JSON 字符串");
        check(lua.contains("\\\"durationMs\\\":180000")
                && lua.contains("\\\"ext\\\":\\\"m4a\\\""), "IMPORT_JSON 字段齐全");

        // ---- preview ----
        check(le32(bin, previewOffset) == 0
                && le16(bin, previewOffset + 4) == 336
                && le16(bin, previewOffset + 6) == 480
                && le32(bin, previewOffset + 8) == 336 * 480 * 4,
                "preview 12B 头 336x480");
        check(bin.length == previewOffset + 12 + 336 * 480 * 4, "总长 = preview 末尾");
        int px = previewOffset + 12;
        check(bin[px] == 0x2B && bin[px + 1] == 0x22 && bin[px + 2] == 0x10
                && bin[px + 3] == (byte) 0xFF, "preview 首像素 BGRA 纯色");
        int lastPx = bin.length - 4;
        check(bin[lastPx] == 0x2B && bin[lastPx + 3] == (byte) 0xFF,
                "preview 末像素 BGRA 纯色");

        // ---- 占位兼容：实际模板的 BM-CONFIG 标记（watchface/carrier/main.lua）----
        String realTpl = "local lvgl = require(\"lvgl\")\n"
                + "-- BM-CONFIG-BEGIN (phone-generated)\n"
                + "local SONGS = {\n}\n"
                + "local IMPORT_JSON = \"[]\"\n"
                + "-- BM-CONFIG-END\n"
                + "print(#SONGS, IMPORT_JSON)\n";
        String realInjected = CarrierPacker.injectConfig(realTpl, songs);
        check(realInjected.contains("-- BM-CONFIG-BEGIN")
                && realInjected.contains("-- BM-CONFIG-END")
                && realInjected.contains("local SONGS = {{id=")
                && realInjected.contains("local IMPORT_JSON = \"[{")
                && !realInjected.contains("\"[]\"")
                && realInjected.endsWith("print(#SONGS, IMPORT_JSON)\n"),
                "BM-CONFIG 标记整段替换（实际模板形态）");

        // ---- 占位兼容：空占位与无占位前置注入 ----
        String emptyTpl = "local SONGS = {}\nlocal IMPORT_JSON = \"[]\"\nprint(SONGS)\n";
        String injected = CarrierPacker.injectConfig(emptyTpl, songs);
        check(injected.contains("res=\"song0.bin\"")
                && injected.contains("\\\"id\\\""), "空占位 SONGS={}/IMPORT_JSON=\"\" 被替换");
        String bareTpl = "print(SONGS, IMPORT_JSON)\n";
        String prepended = CarrierPacker.injectConfig(bareTpl, songs);
        check(prepended.startsWith("-- BandMusic carrier config")
                && prepended.contains("\nSONGS = {")
                && prepended.contains("\nIMPORT_JSON = \"")
                && prepended.endsWith(bareTpl), "无占位时顶部前置注入全局");

        // ---- 容量上限：声明超限不读字节直接抛错并提示分批 ----
        List<CarrierPacker.Song> huge = new ArrayList<>();
        huge.add(new CarrierPacker.Song("huge-1", "大文件", "", "", "mp3",
                CarrierPacker.MAX_CARRIER_BYTES, 0));
        boolean[] readCalled = {false};
        try {
            CarrierPacker.pack(TEMPLATE, huge, (s, i) -> {
                readCalled[0] = true;
                return new byte[1];
            });
            check(false, "超限应抛错");
        } catch (CarrierPacker.CarrierException e) {
            check(e.getMessage().contains("分批"), "超限提示分批: " + e.getMessage());
            check(!readCalled[0], "超限预检不读歌曲字节");
        }

        // ---- 空队列 / 重复 id ----
        try {
            CarrierPacker.pack(TEMPLATE, new ArrayList<>(), (s, i) -> new byte[1]);
            check(false, "空队列应抛错");
        } catch (CarrierPacker.CarrierException e) {
            check(true, "空队列抛错");
        }
        List<CarrierPacker.Song> dup = new ArrayList<>();
        dup.add(new CarrierPacker.Song("same-1", "A", "", "", "mp3", 10, 0));
        dup.add(new CarrierPacker.Song("same-1", "B", "", "", "mp3", 10, 0));
        try {
            CarrierPacker.pack(TEMPLATE, dup, (s, i) -> pattern(10, 1));
            check(false, "重复 id 应抛错");
        } catch (CarrierPacker.CarrierException e) {
            check(true, "重复 id 抛错");
        }

        System.out.println("CarrierPackerSelfTest: " + passed + " checks passed, bin="
                + bin.length + " bytes");
    }

    private static byte[] pattern(int len, int seed) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) (i * 31 + seed);
        return b;
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static String cstr(byte[] b, int off, int max) {
        int end = off;
        while (end < off + max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
    }
}
