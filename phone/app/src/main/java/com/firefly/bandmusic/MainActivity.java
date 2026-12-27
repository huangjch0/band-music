package com.firefly.bandmusic;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Single-Activity programmatic UI (dark theme, no AndroidX / no layouts).
 *
 * Flow: pick music via SAF -&gt; queue with metadata + capacity estimate -&gt;
 * transfer over the selected channel. The real channel
 * ({@link XiaomiWearTransport}) uses the official Xiaomi Wear SDK
 * (xms-wearable-lib 1.4) via the Mi Fitness app; {@link LoopbackTransport}
 * ("模拟手环") exercises the full queue/chunk/resume logic locally.
 */
public class MainActivity extends Activity implements TransferEngine.Callback {

    private static final int REQ_PICK_MUSIC = 1001;

    private static final int BG = Color.parseColor("#121212");
    private static final int CARD = Color.parseColor("#1E1E1E");
    private static final int TEXT = Color.parseColor("#EEEEEE");
    private static final int MUTED = Color.parseColor("#B0BEC5");
    private static final int ACCENT = Color.parseColor("#4FC3F7");
    private static final int WARN = Color.parseColor("#FFB74D");

    private final List<SongItem> queue = new ArrayList<>();
    private List<Protocol.BandSong> bandSongs = new ArrayList<>();
    private long bandUsedBytes = -1;
    private int selectedIndex = -1;

    private TransferEngine engine;
    private XiaomiWearTransport xiaomiTransport;
    private final LoopbackTransport loopbackTransport = new LoopbackTransport();

    private TextView bannerView;
    private TextView capacityView;
    private TextView bandView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private ListView queueList;
    private ArrayAdapter<String> queueAdapter;
    private final List<String> queueLines = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = new TransferEngine(this, this);
        xiaomiTransport = new XiaomiWearTransport(this);
        xiaomiTransport.setDiagListener(this::log);
        setContentView(buildUi());
        engine.setTransport(xiaomiTransport);
        refreshBanner();
        log("就绪。包名 com.firefly.bandmusic（与手环快应用一致，interconnect 前提）。");
        log("正在通过小米穿戴 SDK 连接手环（需小米运动健康已绑定手环）…");
        xiaomiTransport.connect();
    }

    // ---- UI construction ---------------------------------------------------

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView title = text("手环音乐 BandMusic", 22, TEXT, true);
        root.addView(title);
        root.addView(text("小米手环 10 Pro 独立音乐播放 · 手机端", 13, MUTED, false));

        bannerView = text("", 13, WARN, false);
        bannerView.setBackground(cardBg());
        bannerView.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams bannerLp = wrap();
        bannerLp.topMargin = dp(10);
        root.addView(bannerView, bannerLp);

        RadioGroup modes = new RadioGroup(this);
        modes.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton rbXiaomi = radio("小米穿戴 SDK / interconnect（兜底）", 1);
        RadioButton rbLoopback = radio("模拟手环（协议自测）", 2);
        modes.addView(rbXiaomi);
        modes.addView(rbLoopback);
        modes.check(1);
        modes.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId == 2) {
                engine.setTransport(loopbackTransport);
                log("已切换到模拟手环：内存模拟 ack/续传，可完整验证队列与分片逻辑。");
            } else {
                engine.setTransport(xiaomiTransport);
                log("已切换到小米穿戴 SDK 通道，正在连接手环…");
                xiaomiTransport.connect();
            }
            refreshBanner();
            engine.hello();
            engine.query();
        });
        root.addView(modes);

        LinearLayout row1 = buttonRow();
        row1.addView(button("选择音乐", v -> pickMusic()));
        row1.addView(button("连接手环", v -> {
            if (engine.transport() == xiaomiTransport) xiaomiTransport.connect();
            engine.hello(); engine.query();
        }));
        row1.addView(button("开始传输", v -> startTransfer(false)));
        row1.addView(button("ping自检", v -> {
            if (engine.transport() == xiaomiTransport) xiaomiTransport.launchWearApp();
            engine.ping();
        }));
        root.addView(row1);

        LinearLayout row2 = buttonRow();
        row2.addView(button("重试失败", v -> startTransfer(true)));
        row2.addView(button("中止当前", v -> engine.abortCurrent()));
        row2.addView(button("从手环删除选中", v -> deleteSelectedFromBand()));
        row2.addView(button("清空队列", v -> clearQueue()));
        root.addView(row2);

        LinearLayout rowInstall = buttonRow();
        rowInstall.addView(button("一键安装到手环（首次使用点这里）", v ->
                startActivity(new Intent(this,
                        com.firefly.bandmusic.install.InstallActivity.class))));
        root.addView(rowInstall);

        // 直连传歌：CanopusConnect 原生桥（推荐通道）；表盘传歌入口已移除
        LinearLayout rowConnect = buttonRow();
        rowConnect.addView(button("直连传歌（推荐）", v -> startConnect()));
        root.addView(rowConnect);
        root.addView(text("传歌推荐用「直连传歌」：先选歌，再点它直连手环模块传输。"
                + "需退出小米运动健康、保持手环靠近；传完打开手环 BandMusic 即可看到。"
                + "上面的小米穿戴 SDK / interconnect 通道为兜底。", 12, MUTED, false));

        Switch transcodeSwitch = new Switch(this);
        transcodeSwitch.setText("转码为 AAC（未实现：MediaCodec 管线待开发，非 MP3/AAC/M4A 将被标记不支持）");
        transcodeSwitch.setTextColor(MUTED);
        transcodeSwitch.setTextSize(13);
        transcodeSwitch.setChecked(false);
        transcodeSwitch.setEnabled(false); // placeholder only; see AudioTranscoder
        root.addView(transcodeSwitch);

        capacityView = text("", 13, TEXT, false);
        capacityView.setPadding(0, dp(8), 0, 0);
        root.addView(capacityView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        root.addView(progressBar, wrap());

        root.addView(text("传输队列（点选一行后可从手环删除）", 13, MUTED, true));
        queueList = new ListView(this);
        queueList.setBackground(cardBg());
        queueAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, queueLines) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(position == selectedIndex ? ACCENT : TEXT);
                tv.setTextSize(13);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                return tv;
            }
        };
        queueList.setAdapter(queueAdapter);
        queueList.setOnItemClickListener((parent, view, position, id) -> {
            selectedIndex = position;
            queueAdapter.notifyDataSetChanged();
        });
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listLp.topMargin = dp(4);
        root.addView(queueList, listLp);

        bandView = text("手环已存：未知（点「查询手环」）", 13, TEXT, false);
        bandView.setPadding(0, dp(8), 0, 0);
        root.addView(bandView);

        logView = text("", 12, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(cardBg());
        logScroll.addView(logView);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(110));
        logLp.topMargin = dp(6);
        root.addView(logScroll, logLp);

        refreshQueue();
        return root;
    }

    private void refreshBanner() {
        BandTransport t = engine.transport();
        if (t instanceof LoopbackTransport) {
            bannerView.setText("当前通道：模拟手环（Loopback）。数据只在内存中模拟，"
                    + "用于验证队列/分片/断点续传，不会传到真手环。");
            bannerView.setTextColor(ACCENT);
        } else {
            bannerView.setText("当前通道：小米穿戴 SDK / interconnect（兜底，暂不通）。"
                    + "传歌请用下方「直连传歌（推荐）」；此通道需小米运动健康已绑定手环、"
                    + "手环端 BandMusic 已打开。");
            bannerView.setTextColor(WARN);
        }
    }

    // ---- actions -------------------------------------------------------------

    private void pickMusic() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQ_PICK_MUSIC);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MUSIC || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        for (Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // Some providers don't offer persistable grants; session grant
                // is enough for an immediate transfer.
            }
        }
        log("已选择 " + uris.size() + " 个文件，读取元数据中…");
        new Thread(() -> importSongs(uris), "import").start();
    }

    private void importSongs(List<Uri> uris) {
        for (Uri uri : uris) {
            SongItem song = new SongItem(uri);
            song.status = SongItem.Status.HASHING;
            song.loadMetadata(this);
            try {
                song.computeCrcAndId(this); // stable id -> dedupe + resume match
            } catch (Exception e) {
                song.status = SongItem.Status.FAILED;
                song.error = "读取文件失败：" + e.getMessage();
            }
            if (song.status == SongItem.Status.HASHING) {
                song.status = song.needsTranscode()
                        ? SongItem.Status.UNSUPPORTED : SongItem.Status.QUEUED;
            }
            synchronized (queue) {
                boolean duplicate = false;
                for (SongItem existing : queue) {
                    if (!song.id.isEmpty() && song.id.equals(existing.id)) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) {
                    log("跳过重复文件《" + song.title + "》（内容相同，id=" + song.id + "）");
                    continue;
                }
                queue.add(song);
            }
            log("已加入队列《" + song.title + "》" + SongItem.formatBytes(song.size)
                    + (song.warning.isEmpty() ? "" : " ⚠ " + song.warning));
            runOnUiThread(this::refreshQueue);
        }
        runOnUiThread(this::refreshQueue);
    }

    private void startTransfer(boolean retryFailedOnly) {
        if (engine.isBusy()) {
            toast("传输进行中，请等队列跑完或先中止当前");
            return;
        }
        List<SongItem> todo = new ArrayList<>();
        synchronized (queue) {
            for (SongItem s : queue) {
                if (retryFailedOnly) {
                    if (s.status == SongItem.Status.FAILED) {
                        s.status = SongItem.Status.QUEUED;
                        s.error = "";
                        todo.add(s);
                    }
                } else if (s.status == SongItem.Status.QUEUED
                        || s.status == SongItem.Status.ABORTED) {
                    s.status = SongItem.Status.QUEUED;
                    todo.add(s);
                }
            }
        }
        if (todo.isEmpty()) {
            toast(retryFailedOnly ? "没有失败的歌曲" : "队列里没有待传输的歌曲");
            return;
        }
        if (!engine.transport().isConnected()) {
            log(XiaomiWearTransport.NOT_CONNECTED_MESSAGE);
            toast("通道未连接：先点「连接手环」授权，或切换到模拟手环");
            // Still enqueue: engine marks each song FAILED with the reason,
            // and「重试失败」can resend once a channel exists.
        }
        if (engine.transport() == xiaomiTransport) xiaomiTransport.launchWearApp();
        log("开始串行传输 " + todo.size() + " 首…（已拉起手环应用，请保持手环 BandMusic 前台）");
        refreshQueue();
        engine.enqueue(todo);
    }

    private void deleteSelectedFromBand() {
        SongItem song;
        synchronized (queue) {
            if (selectedIndex < 0 || selectedIndex >= queue.size()) {
                toast("先在队列中点选一首歌");
                return;
            }
            song = queue.get(selectedIndex);
        }
        if (song.id.isEmpty()) {
            toast("该歌曲尚未计算 id，无法删除");
            return;
        }
        log("请求从手环删除《" + song.title + "》（id=" + song.id + "）");
        engine.deleteFromBand(song.id);
        if (song.status == SongItem.Status.DONE) {
            song.status = SongItem.Status.QUEUED;
            song.progressPercent = 0;
        }
        refreshQueue();
    }

    private void clearQueue() {
        if (engine.isBusy()) {
            toast("传输进行中，不能清空队列");
            return;
        }
        synchronized (queue) { queue.clear(); }
        selectedIndex = -1;
        refreshQueue();
        log("队列已清空（手环上的歌曲不受影响）");
    }

    /** 直连传歌：把队列中待传歌曲交接给 ConnectActivity（CanopusConnect）。 */
    private void startConnect() {
        List<SongItem> todo = new ArrayList<>();
        synchronized (queue) {
            for (SongItem s : queue) {
                if (s.status == SongItem.Status.QUEUED
                        || s.status == SongItem.Status.ABORTED
                        || s.status == SongItem.Status.FAILED) {
                    todo.add(s);
                }
            }
        }
        if (todo.isEmpty()) {
            toast("队列里没有待传歌曲：先点「选择音乐」选歌");
            log("直连传歌：队列里没有待传歌曲（已完成/不支持的不算），先选择音乐。");
            return;
        }
        com.firefly.bandmusic.carrier.CarrierQueue.set(todo);
        ArrayList<String> uris = new ArrayList<>();
        for (SongItem s : todo) uris.add(s.uri.toString());
        Intent intent = new Intent(this,
                com.firefly.bandmusic.connect.ConnectActivity.class);
        intent.putStringArrayListExtra(
                com.firefly.bandmusic.connect.ConnectActivity.EXTRA_URIS, uris);
        log("直连传歌：" + todo.size() + " 首待传，打开直连传输页…"
                + "（需退出小米运动健康、保持手环靠近）");
        startActivity(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 直连传歌页可能已把歌曲状态写回 DONE/FAILED，回来刷新队列
        if (queueAdapter != null) refreshQueue();
    }

    // ---- TransferEngine.Callback (background threads) ------------------------

    @Override public void onSongUpdated(SongItem song) {
        runOnUiThread(this::refreshQueue);
    }

    @Override public void onBandState(List<Protocol.BandSong> songs, long usedBytes) {
        runOnUiThread(() -> {
            bandSongs = songs;
            bandUsedBytes = usedBytes;
            refreshBand();
            refreshCapacity();
        });
    }

    @Override public void onLog(String line) { log(line); }

    @Override public void onQueueIdle() {
        log("队列处理完毕。");
        runOnUiThread(this::refreshQueue);
    }

    // ---- rendering -------------------------------------------------------------

    private void refreshQueue() {
        queueLines.clear();
        long totalBytes = 0, doneBytes = 0;
        synchronized (queue) {
            for (SongItem s : queue) {
                queueLines.add(s.listLine());
                totalBytes += s.size;
                if (s.status == SongItem.Status.DONE) doneBytes += s.size;
                else if (s.status == SongItem.Status.SENDING)
                    doneBytes += s.size * s.progressPercent / 100;
            }
        }
        queueAdapter.notifyDataSetChanged();
        progressBar.setProgress(totalBytes > 0
                ? (int) (doneBytes * 100 / totalBytes) : 0);
        refreshCapacity();
    }

    private void refreshCapacity() {
        long total = 0, pending = 0;
        int count = 0, unsupported = 0;
        synchronized (queue) {
            for (SongItem s : queue) {
                count++;
                total += s.size;
                if (s.status != SongItem.Status.DONE) pending += s.size;
                if (s.needsTranscode()) unsupported++;
            }
        }
        // Wire cost: base64 inflates each chunk by ~4/3 plus JSON overhead.
        long wire = pending / 3 * 4 + Protocol.chunkCount(pending) * 128L;
        StringBuilder sb = new StringBuilder();
        sb.append("容量估算：队列 ").append(count).append(" 首共 ")
          .append(SongItem.formatBytes(total))
          .append("，待传 ").append(SongItem.formatBytes(pending))
          .append("（含 base64 的空中流量约 ").append(SongItem.formatBytes(wire)).append("）");
        if (unsupported > 0) sb.append("；其中 ").append(unsupported).append(" 首非直传格式");
        if (bandUsedBytes >= 0) {
            sb.append("\n手环已用 ").append(SongItem.formatBytes(bandUsedBytes))
              .append("，传完预计约 ")
              .append(SongItem.formatBytes(bandUsedBytes + pending));
        }
        capacityView.setText(sb.toString());
    }

    private void refreshBand() {
        StringBuilder sb = new StringBuilder();
        sb.append("手环已存 ").append(bandSongs.size()).append(" 首");
        if (bandUsedBytes >= 0)
            sb.append("，已用 ").append(SongItem.formatBytes(bandUsedBytes));
        for (Protocol.BandSong bs : bandSongs) {
            sb.append("\n· ").append(bs.toString());
        }
        bandView.setText(sb.toString());
    }

    private void log(String line) {
        runOnUiThread(() -> {
            String text = logView.getText().toString();
            String[] lines = text.isEmpty() ? new String[0] : text.split("\n");
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, lines.length - 199);
            for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
            sb.append(line);
            logView.setText(sb.toString());
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---- small view helpers ----------------------------------------------------

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private RadioButton radio(String label, int id) {
        RadioButton rb = new RadioButton(this);
        rb.setId(id);
        rb.setText(label);
        rb.setTextColor(TEXT);
        rb.setTextSize(13);
        return rb;
    }

    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    private Button button(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(TEXT);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#263238"));
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private GradientDrawable cardBg() {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(8));
        return bg;
    }
}
