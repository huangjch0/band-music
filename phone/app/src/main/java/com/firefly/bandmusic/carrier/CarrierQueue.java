package com.firefly.bandmusic.carrier;

import com.firefly.bandmusic.SongItem;

import java.util.ArrayList;
import java.util.List;

/**
 * MainActivity 队列 -> CarrierActivity 的进程内交接：传 SongItem 引用本身，
 * 这样表盘传歌成功后可把状态写回 DONE，主页 onResume 刷新即见。
 * 进程被杀时交接丢失，CarrierActivity 会退回 Intent 里的 Uri 重新读元数据。
 */
public final class CarrierQueue {
    private static List<SongItem> pending = new ArrayList<>();

    private CarrierQueue() {}

    public static synchronized void set(List<SongItem> songs) {
        pending = new ArrayList<>(songs);
    }

    public static synchronized List<SongItem> get() {
        return new ArrayList<>(pending);
    }

    public static synchronized void clear() {
        pending = new ArrayList<>();
    }
}
