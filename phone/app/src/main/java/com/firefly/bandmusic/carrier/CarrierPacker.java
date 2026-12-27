package com.firefly.bandmusic.carrier;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「表盘传歌」打包器：把歌曲塞进一个 Lua 表盘 .bin，靠已有直装协议
 * （install/WearInstaller.pushWatchface，SPP + AuthKey）装到手环；用户切到
 * 该表盘后，载歌 main.lua 把歌曲资源释放到快应用目录。
 *
 * <p>纯 Java、无 Android 依赖，可在 JVM 上自测（phone/selftest/）。
 * 输入是与 SongItem 字段对应的 {@link Song} 描述 + 歌曲字节读取回调
 * （SongItem 本身依赖 Android Uri/Context，不能进纯 JVM 自测，故这里用
 * 独立描述类，CarrierActivity 负责 SongItem -&gt; Song 的映射）。
 *
 * <p>容器格式与 scripts/package_lua_watchface.py 逐字节一致：
 * 168B 头（magic 5A A5 34 12、preview offset@0x20、ID@0x28、name@0x68）+
 * 88B descriptor（preview offset + 10 组 {count,indexOffset}）+
 * 16B index entries（kind0 layout element ×1、kind5 file resources ×N）+
 * payloads（4B 对齐）：layout element（kind0，引用 main.lua 的 kind5 资源）
 * + 每文件一个 file resource（20B 头：(nameLen&lt;&lt;24)|fileLen + 16 零字节
 * + name + data）+ preview（12B 头 + BGRA8888 336×480 纯色）。
 * 文件资源按文件名排序（与 Python 版 sorted 一致）：main.lua、song0.bin…
 *
 * <p>载歌 main.lua 模板占位约定（模板源文件 watchface/carrier/main.lua，
 * 构建时拷贝为 assets/carrier/main.lua；已与实际模板对齐）：
 * 模板顶部有 BM-CONFIG-BEGIN / BM-CONFIG-END 标记行，打包时把两行之间
 * 整体替换为生成的 {@code local SONGS = …} / {@code local IMPORT_JSON = …}。
 * SONGS 是 Lua 表字面量：
 * {@code {{id="…",file="<id>.<ext>",res="song0.bin",size=123,title="…"},…}}
 * （file = 释放到快应用 music/ 目录的目标文件名，res = 表盘内资源名）；
 * IMPORT_JSON 是 Lua 字符串字面量，其内容是 JSON 数组
 * {@code [{"id","title","artist","album","file","size","durationMs","ext"},…]}，
 * 与快应用 library.js 的 importCarrier() 读取的 bandmusic-import.json 一致。
 * 兼容写法（无 BM-CONFIG 标记时）：__BANDMUSIC_SONGS__ /
 * __BANDMUSIC_IMPORT_JSON__ 占位符、{@code SONGS = {}} /
 * {@code IMPORT_JSON = "[]"} 空占位也会被替换；都没有时本类在模板顶部
 * 前置注入全局 {@code SONGS = …} / {@code IMPORT_JSON = …}。
 */
public final class CarrierPacker {

    /** 固定表盘 package-id（12 位数字）：同 ID 重装即覆盖上一批载歌表盘。 */
    public static final String PACKAGE_ID = "000000000042";
    /** 表盘显示名（用户在手环上按此名切换）。 */
    public static final String WATCHFACE_NAME = "BandMusic传歌";
    /** 单个载歌表盘总大小上限（含 preview 约 0.62MB）；超限须分批传。 */
    public static final int MAX_CARRIER_BYTES = 16 * 1024 * 1024;
    /** 手环 10 Pro 屏幕 / preview 尺寸。 */
    public static final int PREVIEW_WIDTH = 336;
    public static final int PREVIEW_HEIGHT = 480;
    /** preview 纯色（BGRA 字节序）：深青灰，A=0xFF。 */
    private static final byte[] PREVIEW_PIXEL = {0x2B, 0x22, 0x10, (byte) 0xFF};

    public static final String TOKEN_SONGS = "__BANDMUSIC_SONGS__";
    public static final String TOKEN_IMPORT_JSON = "__BANDMUSIC_IMPORT_JSON__";

    private static final int HEADER_LEN = 168;
    private static final int DESCRIPTOR_LEN = 88;

    private CarrierPacker() {}

    /** 一首待打包歌曲的描述（字段对应 SongItem 同名字段）。 */
    public static final class Song {
        public String id = "";        // 稳定 id（crc32-size）；空则自动生成
        public String title = "";
        public String artist = "";
        public String album = "";
        public String ext = "mp3";    // 小写扩展名，决定释放后的文件名后缀
        public long size = 0;         // 声明大小（容量预检用；以实际字节为准）
        public long durationMs = 0;

        public Song() {}

        public Song(String id, String title, String artist, String album,
                    String ext, long size, long durationMs) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.album = album == null ? "" : album;
            this.ext = ext == null ? "" : ext;
            this.size = size;
            this.durationMs = durationMs;
        }
    }

    /** 歌曲字节读取回调（Android 侧从 SAF Uri 读；自测从内存读）。 */
    public interface SongBytes {
        byte[] read(Song song, int index) throws IOException;
    }

    /** 打包失败（容量超限、模板/输入不合法等），message 可直接给用户看。 */
    public static final class CarrierException extends IOException {
        public CarrierException(String msg) { super(msg); }
    }

    /** 资源名：第 i 首歌在表盘内的 file resource 名。 */
    public static String resourceName(int index) {
        return "song" + index + ".bin";
    }

    /**
     * 打包载歌表盘。
     *
     * @param templateLua 载歌 main.lua 模板全文（含占位，见类注释）
     * @param songs       待传歌曲（顺序即 song0.bin、song1.bin… 的顺序）
     * @param bytes       歌曲字节读取回调
     * @return 表盘 .bin 全字节，可直接交给 WearInstaller.pushWatchface
     * @throws CarrierException 队列为空、id 重复、总大小超
     *         {@link #MAX_CARRIER_BYTES}（提示分批）等
     */
    public static byte[] pack(String templateLua, List<Song> songs, SongBytes bytes)
            throws IOException {
        if (templateLua == null || templateLua.trim().isEmpty())
            throw new CarrierException("载歌表盘模板 main.lua 缺失或为空，无法打包");
        if (songs == null || songs.isEmpty())
            throw new CarrierException("没有待传歌曲：先选择音乐再点「表盘传歌」");
        if (bytes == null)
            throw new CarrierException("内部错误：缺少歌曲字节读取回调");

        // 归一化 + 容量预检（用声明大小，超限时不读任何歌曲字节）
        List<Song> norm = new ArrayList<>(songs.size());
        Set<String> seenIds = new HashSet<>();
        long declaredTotal = 0;
        for (int i = 0; i < songs.size(); i++) {
            Song s = normalize(songs.get(i), i);
            if (!seenIds.add(s.id))
                throw new CarrierException("歌曲 id 重复（" + s.id + "），请去重后再传");
            declaredTotal += Math.max(0, s.size);
            norm.add(s);
        }
        long estimate = estimateBytes(templateLua, norm, declaredTotal);
        if (estimate > MAX_CARRIER_BYTES)
            throw new CarrierException("这批歌曲打包后约 " + mb(estimate)
                    + "，超过单个载歌表盘上限 " + mb(MAX_CARRIER_BYTES)
                    + "。请减少歌曲、分批传输（每批传完切一次表盘释放）。");

        // 读歌曲字节；实际长度为 SONGS/IMPORT_JSON 里的 size
        List<byte[]> songData = new ArrayList<>(norm.size());
        long actualTotal = 0;
        for (int i = 0; i < norm.size(); i++) {
            byte[] data = bytes.read(norm.get(i), i);
            if (data == null || data.length == 0)
                throw new CarrierException("读取歌曲失败或文件为空：《"
                        + norm.get(i).title + "》");
            norm.get(i).size = data.length;
            actualTotal += data.length;
            songData.add(data);
        }
        if (estimateBytes(templateLua, norm, actualTotal) > MAX_CARRIER_BYTES)
            throw new CarrierException("这批歌曲实际打包后超过单个载歌表盘上限 "
                    + mb(MAX_CARRIER_BYTES) + "。请减少歌曲、分批传输。");

        String mainLua = injectConfig(templateLua, norm);

        // 文件资源：main.lua + songN.bin，按文件名排序（同 Python 版）
        List<FileRes> files = new ArrayList<>(norm.size() + 1);
        files.add(new FileRes("main.lua", mainLua.getBytes(StandardCharsets.UTF_8)));
        for (int i = 0; i < norm.size(); i++)
            files.add(new FileRes(resourceName(i), songData.get(i)));
        files.sort(Comparator.comparing(f -> f.name));
        int luaIndex = -1;
        for (int i = 0; i < files.size(); i++)
            if ("main.lua".equals(files.get(i).name)) luaIndex = i;

        return assemble(files, luaIndex);
    }

    /** 粗估打包总大小（头/descriptor/index/element/preview/资源头/对齐）。 */
    public static long estimateBytes(String templateLua, List<Song> songs, long songsBytes) {
        int n = (songs == null ? 0 : songs.size()) + 1; // + main.lua
        long total = HEADER_LEN + DESCRIPTOR_LEN + 16L * (1 + n) + 16;
        total += 20 + "main.lua".length()
                + (templateLua == null ? 0
                        : templateLua.getBytes(StandardCharsets.UTF_8).length + 4096);
        for (int i = 0; i < n - 1; i++) total += 20 + resourceName(i).length() + 4;
        total += songsBytes;
        total += 12L + (long) PREVIEW_WIDTH * PREVIEW_HEIGHT * 4;
        return total;
    }

    // ---- CONFIG 注入 ---------------------------------------------------------

    /** 把 SONGS / IMPORT_JSON 注入模板（占位约定见类注释）。 */
    public static String injectConfig(String templateLua, List<Song> songs) {
        String songsLua = buildSongsLua(songs);
        String importLua = luaString(buildImportJson(songs));

        // 首选：实际模板的 BM-CONFIG-BEGIN/END 标记，整段替换两行之间
        int begin = templateLua.indexOf("BM-CONFIG-BEGIN");
        int end = templateLua.indexOf("BM-CONFIG-END");
        if (begin >= 0 && end > begin) {
            int beginLineEnd = templateLua.indexOf('\n', begin);
            int endLineStart = templateLua.lastIndexOf('\n', end);
            if (beginLineEnd >= 0 && endLineStart > beginLineEnd) {
                return templateLua.substring(0, beginLineEnd + 1)
                        + "local SONGS = " + songsLua + "\n"
                        + "local IMPORT_JSON = " + importLua + "\n"
                        + templateLua.substring(endLineStart + 1);
            }
        }

        String out = templateLua;
        boolean songsDone = false, importDone = false;
        if (out.contains(TOKEN_SONGS)) {
            out = out.replace(TOKEN_SONGS, songsLua);
            songsDone = true;
        }
        if (out.contains(TOKEN_IMPORT_JSON)) {
            out = out.replace(TOKEN_IMPORT_JSON, importLua);
            importDone = true;
        }
        if (!songsDone) { // 兼容 SONGS = {} 空占位
            Matcher m = Pattern.compile("(?m)^(\\s*(?:local\\s+)?SONGS\\s*=\\s*)\\{\\s*\\}")
                    .matcher(out);
            if (m.find()) {
                out = m.replaceFirst(Matcher.quoteReplacement(m.group(1) + songsLua));
                songsDone = true;
            }
        }
        if (!importDone) { // 兼容 IMPORT_JSON = "" / '' / "[]" 空占位
            Matcher m = Pattern.compile(
                    "(?m)^(\\s*(?:local\\s+)?IMPORT_JSON\\s*=\\s*)(\"\"|''|\"\\[\\]\")")
                    .matcher(out);
            if (m.find()) {
                out = m.replaceFirst(Matcher.quoteReplacement(m.group(1) + importLua));
                importDone = true;
            }
        }
        if (!songsDone || !importDone) {
            // 无占位：顶部前置注入全局（模板须以全局 SONGS/IMPORT_JSON 读取）
            StringBuilder head = new StringBuilder();
            head.append("-- BandMusic carrier config (injected by CarrierPacker)\n");
            if (!songsDone) head.append("SONGS = ").append(songsLua).append('\n');
            if (!importDone) head.append("IMPORT_JSON = ").append(importLua).append('\n');
            out = head + out;
        }
        return out;
    }

    /** SONGS 的 Lua 表字面量：{{id=…,file=…,res=…,size=…,title=…},…} */
    public static String buildSongsLua(List<Song> songs) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < songs.size(); i++) {
            Song s = songs.get(i);
            if (i > 0) sb.append(',');
            sb.append("{id=").append(luaString(s.id))
              .append(",file=").append(luaString(targetFile(s)))
              .append(",res=").append(luaString(resourceName(i)))
              .append(",size=").append(s.size)
              .append(",title=").append(luaString(s.title))
              .append('}');
        }
        return sb.append('}').toString();
    }

    /** IMPORT_JSON 内容：与快应用 importCarrier() 约定的 JSON 数组。 */
    public static String buildImportJson(List<Song> songs) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < songs.size(); i++) {
            Song s = songs.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(jsonString(s.id))
              .append(",\"title\":").append(jsonString(s.title))
              .append(",\"artist\":").append(jsonString(s.artist))
              .append(",\"album\":").append(jsonString(s.album))
              .append(",\"file\":").append(jsonString(targetFile(s)))
              .append(",\"size\":").append(s.size)
              .append(",\"durationMs\":").append(s.durationMs)
              .append(",\"ext\":").append(jsonString(s.ext))
              .append('}');
        }
        return sb.append(']').toString();
    }

    /** 释放到快应用 music/ 目录的目标文件名。 */
    public static String targetFile(Song s) {
        return s.id + "." + s.ext;
    }

    private static Song normalize(Song raw, int index) {
        Song s = new Song(raw.id, raw.title, raw.artist, raw.album,
                raw.ext, raw.size, raw.durationMs);
        s.id = s.id.trim().replaceAll("[^A-Za-z0-9_-]", "-");
        if (s.id.isEmpty()) s.id = "carrier-" + index + "-" + Math.max(0, s.size);
        s.ext = s.ext.trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
        if (s.ext.isEmpty()) s.ext = "mp3";
        if (s.title.trim().isEmpty()) s.title = s.id;
        return s;
    }

    // ---- 字符串转义 ------------------------------------------------------------

    /** Lua 双引号字符串字面量（UTF-8 字节原样保留，控制字符 \ddd）。 */
    public static String luaString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x7F)
                        sb.append(String.format(Locale.US, "\\%03d", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** JSON 字符串字面量（标题等字段转义；非 ASCII 原样保留）。 */
    public static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20)
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    // ---- 容器组装（与 package_lua_watchface.py pack() 一致） --------------------

    private static final class FileRes {
        final String name;
        final byte[] data;
        int offset;
        int size; // 20 + nameLen + dataLen（不含对齐填充）
        FileRes(String name, byte[] data) { this.name = name; this.data = data; }
    }

    private static byte[] assemble(List<FileRes> files, int luaIndex) {
        int n = files.size();
        int elementTable = HEADER_LEN + DESCRIPTOR_LEN;   // 256
        int fileTable = elementTable + 16;                // 272
        int payloadStart = fileTable + n * 16;
        int elementPayload = payloadStart;                // 16B，已对齐
        int cur = elementPayload + 16;
        for (FileRes f : files) {
            f.offset = cur;
            f.size = 20 + f.name.length() + f.data.length;
            cur = align4(cur + f.size);
        }
        int previewOffset = cur;
        int previewBytes = PREVIEW_WIDTH * PREVIEW_HEIGHT * 4;

        ByteArrayOutputStream out =
                new ByteArrayOutputStream(previewOffset + 12 + previewBytes);

        // Header (168B)
        out.write(new byte[]{0x5A, (byte) 0xA5, 0x34, 0x12}, 0, 4); // magic
        out.write(0);
        out.write(PACKAGE_ID.length());                              // [5] ID 长度
        writeZeros(out, 10);
        writeLe32(out, 0x800);                                       // protocol/version
        writeZeros(out, 8);
        out.write(new byte[]{1, 0, 0, 0}, 0, 4);                    // face count=1
        writeLe32(out, previewOffset);                               // 0x20
        writeZeros(out, 4);
        writePadded(out, PACKAGE_ID.getBytes(StandardCharsets.US_ASCII), 64); // 0x28
        byte[] nameBytes = WATCHFACE_NAME.getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length > 63) {
            byte[] cut = new byte[63];
            System.arraycopy(nameBytes, 0, cut, 0, 63);
            nameBytes = cut;
        }
        writePadded(out, nameBytes, 64);                             // 0x68

        // Face descriptor (88B)：reserved, preview, 10 组 kind {count, offset}
        writeLe32(out, 0);
        writeLe32(out, previewOffset);
        int[][] pairs = {
                {1, elementTable}, {0, fileTable}, {0, fileTable},
                {0, fileTable}, {0, fileTable}, {n, fileTable},
                {0, payloadStart}, {0, payloadStart}, {0, payloadStart},
                {0, payloadStart}};
        for (int[] p : pairs) { writeLe32(out, p[0]); writeLe32(out, p[1]); }

        // Index tables：element entry，然后 file entries
        writeLe32(out, 0x00000000); writeLe32(out, 0);
        writeLe32(out, elementPayload); writeLe32(out, 16);
        for (int i = 0; i < n; i++) {
            FileRes f = files.get(i);
            writeLe32(out, 0x05000000 | i); writeLe32(out, 0);
            writeLe32(out, f.offset); writeLe32(out, f.size);
        }

        // Layout element：引用 main.lua 的 kind5 资源（固件据此启动 Lua）
        writeLe32(out, 0x05000000 | luaIndex);
        writeLe16(out, 0); writeLe16(out, 0);
        writeLe32(out, 0); writeLe32(out, 0);

        // File resources
        for (FileRes f : files) {
            byte[] nb = f.name.getBytes(StandardCharsets.US_ASCII);
            writeLe32(out, (nb.length << 24) | f.data.length);
            writeZeros(out, 16);
            out.write(nb, 0, nb.length);
            out.write(f.data, 0, f.data.length);
            writeZeros(out, align4(f.offset + f.size) - (f.offset + f.size));
        }

        // Preview：12B 头 + BGRA8888 纯色
        writeLe32(out, 0);
        writeLe16(out, PREVIEW_WIDTH);
        writeLe16(out, PREVIEW_HEIGHT);
        writeLe32(out, previewBytes);
        byte[] row = new byte[PREVIEW_WIDTH * 4];
        for (int x = 0; x < PREVIEW_WIDTH; x++)
            System.arraycopy(PREVIEW_PIXEL, 0, row, x * 4, 4);
        for (int y = 0; y < PREVIEW_HEIGHT; y++) out.write(row, 0, row.length);

        return out.toByteArray();
    }

    private static int align4(int x) { return x + ((-x) & 3); }

    private static void writeLe16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeZeros(ByteArrayOutputStream out, int count) {
        for (int i = 0; i < count; i++) out.write(0);
    }

    private static void writePadded(ByteArrayOutputStream out, byte[] data, int total) {
        out.write(data, 0, Math.min(data.length, total));
        writeZeros(out, total - Math.min(data.length, total));
    }

    private static String mb(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
    }
}
