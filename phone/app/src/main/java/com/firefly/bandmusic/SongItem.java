package com.firefly.bandmusic;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.zip.CRC32;

/** One queued music file picked via SAF, with its metadata and transfer state. */
public class SongItem {

    public enum Status {
        QUEUED("待传输"),
        HASHING("校验中"),
        SENDING("传输中"),
        DONE("已完成"),
        FAILED("失败"),
        UNSUPPORTED("格式不支持"),
        ABORTED("已中止");

        public final String label;
        Status(String label) { this.label = label; }
    }

    /** Formats the band player is expected to decode directly (no transcode). */
    public static boolean isDirectFormat(String ext) {
        return "mp3".equals(ext) || "aac".equals(ext) || "m4a".equals(ext);
    }

    /** Above this, warn: storage/transfer cost is high for a band. */
    public static final int HIGH_BITRATE_KBPS = 320;

    public final Uri uri;
    public String displayName = "";
    public String title = "";
    public String artist = "";
    public String album = "";
    public String ext = "";
    public long size = 0;
    public long durationMs = 0;
    public int bitrateKbps = 0;

    /** Whole-file crc32; -1 until computed. id is derived from it + size. */
    public long fileCrc32 = -1;
    public String id = "";

    public volatile Status status = Status.QUEUED;
    /** 0..100 while sending. */
    public volatile int progressPercent = 0;
    public volatile String error = "";
    /** Non-fatal warning (high bitrate, unknown duration, ...). */
    public String warning = "";

    public SongItem(Uri uri) {
        this.uri = uri;
    }

    public boolean needsTranscode() {
        return !isDirectFormat(ext);
    }

    /** Fill metadata via OpenableColumns + MediaMetadataRetriever. Blocking IO. */
    public void loadMetadata(Context ctx) {
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) displayName = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Exception ignored) {
            // Fall through to retriever / stream sizing below.
        }
        if (displayName.isEmpty()) {
            String last = uri.getLastPathSegment();
            displayName = last == null ? "unknown" : last;
        }
        ext = extensionOf(displayName);
        title = stripExtension(displayName);

        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String t = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            String a = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            String al = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String b = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            if (t != null && !t.trim().isEmpty()) title = t.trim();
            if (a != null) artist = a.trim();
            if (al != null) album = al.trim();
            if (d != null) durationMs = parseLong(d);
            if (b != null) bitrateKbps = (int) (parseLong(b) / 1000);
            if (ext.isEmpty()) {
                String mime = mmr.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
                ext = extensionForMime(mime);
            }
        } catch (Exception ignored) {
            // Metadata is best-effort; filename-derived fields remain.
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }

        if (size <= 0) {
            // Last resort: count bytes (also proves the grant is readable).
            try (InputStream in = cr.openInputStream(uri)) {
                if (in != null) {
                    byte[] buf = new byte[65536];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) total += n;
                    size = total;
                }
            } catch (IOException ignored) {}
        }

        StringBuilder warn = new StringBuilder();
        if (needsTranscode()) {
            warn.append("非直传格式 .").append(ext.isEmpty() ? "?" : ext)
                .append("，需转码为 AAC（转码尚未实现）");
        }
        if (bitrateKbps > HIGH_BITRATE_KBPS) {
            if (warn.length() > 0) warn.append("；");
            warn.append("码率 ").append(bitrateKbps)
                .append(" kbps 偏高，占手环空间且传输慢，建议转码降码率");
        }
        warning = warn.toString();
        if (needsTranscode()) status = Status.UNSUPPORTED;
    }

    /** Stream the file once to compute crc32 + stable id. Blocking IO. */
    public void computeCrcAndId(Context ctx) throws IOException {
        if (fileCrc32 >= 0 && !id.isEmpty()) return;
        CRC32 crc = new CRC32();
        long total = 0;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开文件: " + displayName);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                crc.update(buf, 0, n);
                total += n;
            }
        }
        if (size <= 0) size = total;
        fileCrc32 = crc.getValue();
        id = Protocol.songId(fileCrc32, size);
    }

    public String listLine() {
        StringBuilder sb = new StringBuilder();
        sb.append(title.isEmpty() ? displayName : title);
        if (!artist.isEmpty()) sb.append(" - ").append(artist);
        sb.append('\n');
        sb.append(status.label);
        if (status == Status.SENDING) sb.append(' ').append(progressPercent).append('%');
        sb.append("  ·  ").append(formatBytes(size));
        if (durationMs > 0) sb.append("  ·  ").append(formatDuration(durationMs));
        if (bitrateKbps > 0) sb.append("  ·  ").append(bitrateKbps).append(" kbps");
        if (!ext.isEmpty()) sb.append("  ·  .").append(ext);
        if (!album.isEmpty()) sb.append("  ·  《").append(album).append('》');
        if (!warning.isEmpty()) sb.append("\n⚠ ").append(warning);
        if (!error.isEmpty() && status == Status.FAILED) sb.append("\n✗ ").append(error);
        return sb.toString();
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024)
            return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    public static String formatDuration(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.US);
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String extensionForMime(String mime) {
        if (mime == null) return "";
        switch (mime.toLowerCase(Locale.US)) {
            case "audio/mpeg": return "mp3";
            case "audio/mp4":
            case "audio/m4a":
            case "audio/x-m4a": return "m4a";
            case "audio/aac":
            case "audio/aacp": return "aac";
            case "audio/flac": return "flac";
            case "audio/ogg": return "ogg";
            case "audio/wav":
            case "audio/x-wav": return "wav";
            default: return "";
        }
    }
}
