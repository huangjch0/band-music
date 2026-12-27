package com.firefly.bandmusic;

/**
 * Transcode-to-AAC placeholder — deliberately NOT implemented yet.
 *
 * MP3/AAC/M4A are sent as-is. Other formats (FLAC/WAV/OGG/...) and very high
 * bitrates would ideally be transcoded to AAC (~128-192 kbps) before sending,
 * but a correct MediaCodec pipeline (MediaExtractor -&gt; decoder -&gt; PCM -&gt;
 * AAC encoder -&gt; ADTS/MP4 muxer, handling sample-rate/channel conversion,
 * codec-specific data, timestamps and end-of-stream draining across vendor
 * codecs) is a substantial piece of work with many device-specific failure
 * modes. Rather than ship a half-working version, the UI exposes the option
 * as a disabled switch and unsupported files are flagged in the queue.
 *
 * TODO(transcode): implement with MediaCodec + MediaMuxer, writing to a cache
 * file, then queue the result as a normal .m4a SongItem. Validate on-device
 * against FLAC/WAV/OGG inputs before enabling the switch.
 */
public final class AudioTranscoder {

    private AudioTranscoder() {}

    public static boolean isImplemented() {
        return false;
    }

    /** Always throws until the MediaCodec pipeline above is implemented. */
    public static SongItem transcodeToAac(SongItem source) {
        throw new UnsupportedOperationException(
                "转码尚未实现（MediaCodec AAC 管线待开发），请先在电脑上转成 MP3/M4A 再导入");
    }
}
