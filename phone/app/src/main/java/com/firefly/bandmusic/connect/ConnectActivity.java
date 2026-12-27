package com.firefly.bandmusic.connect;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.firefly.bandmusic.SongItem;
import com.firefly.bandmusic.carrier.CarrierQueue;
import com.firefly.bandmusic.install.AuthkeyStore;
import com.firefly.bandmusic.install.WearInstaller;
import com.firefly.bandmusic.install.WearProtocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 「直连传歌（推荐）」页：选已配对设备 + 密钥（复用 AuthkeyStore）→ SPP 连接 →
 * authenticate → {@link ConnectTransfer} 在同一会话经 CanopusConnect 把队列歌曲
 * 分片发给手环 bluetooth_audio 模块。传完打开手环 BandMusic 即可看到。
 *
 * <p>歌曲交接与表盘传歌相同：主页 {@link CarrierQueue} 传 SongItem 引用，
 * 状态写回 DONE/FAILED；进程被杀时靠 Intent 里的 Uri 兜底重读。
 */
public class ConnectActivity extends Activity {

    /** 进程被杀时靠 Uri 兜底重读歌曲（主页交接走 CarrierQueue）。 */
    public static final String EXTRA_URIS = "uris";

    private static final int REQ_BT = 2003;

    private static final int BG = Color.parseColor("#121212");
    private static final int CARD = Color.parseColor("#1E1E1E");
    private static final int TEXT = Color.parseColor("#EEEEEE");
    private static final int MUTED = Color.parseColor("#B0BEC5");
    private static final int ACCENT = Color.parseColor("#4FC3F7");
    private static final int WARN = Color.parseColor("#FFB74D");

    private boolean busy;
    private List<SongItem> songs = new ArrayList<>();
    private volatile ConnectTransfer activeTransfer;
    private volatile BluetoothSocket activeSocket;

    private final List<BluetoothDevice> devices = new ArrayList<>();
    private Spinner deviceSpinner;
    private EditText authkeyInput;
    private TextView summaryView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button mainButton;
    private Button cancelButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        songs = CarrierQueue.get();
        setContentView(buildUi());
        String saved = AuthkeyStore.readSaved(this);
        if (saved != null) {
            authkeyInput.setText(saved);
            log("已读取本机保存的密钥（加密保存，仅本机使用）。");
        }
        refreshDevices();
        refreshSummary();
        if (songs.isEmpty()) reloadSongsFromIntent();
    }

    // ---- UI ----

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        root.addView(text("直连传歌（推荐）", 22, TEXT, true));
        root.addView(text("通过 CanopusConnect 直连手环 bluetooth_audio 模块传歌，"
                + "不走 interconnect，也不用切表盘。", 13, MUTED, false));

        TextView guide = text("传输前请先退出「小米运动健康」（它会占用手环连接），"
                + "保持手环靠近手机；传完打开手环上的 BandMusic 即可看到歌曲。",
                14, ACCENT, true);
        guide.setBackground(cardBg());
        guide.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams guideLp = wrap();
        guideLp.topMargin = dp(12);
        root.addView(guide, guideLp);

        summaryView = text("", 13, WARN, false);
        summaryView.setPadding(0, dp(8), 0, 0);
        root.addView(summaryView);

        root.addView(label("1. 选择你的手环（已配对设备）"));
        deviceSpinner = new Spinner(this);
        deviceSpinner.setBackground(cardBg());
        root.addView(deviceSpinner, wrap());
        LinearLayout devRow = buttonRow();
        devRow.addView(button("刷新设备列表", v -> refreshDevices()));
        root.addView(devRow);

        root.addView(label("2. 手环密钥（32 位，装应用时填过会自动带出）"));
        authkeyInput = new EditText(this);
        authkeyInput.setHint("粘贴或输入 32 位密钥");
        authkeyInput.setTextColor(TEXT);
        authkeyInput.setHintTextColor(MUTED);
        authkeyInput.setTextSize(14);
        authkeyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        authkeyInput.setBackground(cardBg());
        authkeyInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        root.addView(authkeyInput, wrap());
        LinearLayout keyRow = buttonRow();
        keyRow.addView(button("从剪贴板粘贴", v -> pasteAuthkey()));
        keyRow.addView(button("保存密钥", v -> saveAuthkey(true)));
        root.addView(keyRow);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        LinearLayout.LayoutParams pbLp = wrap();
        pbLp.topMargin = dp(10);
        root.addView(progressBar, pbLp);

        LinearLayout actionRow = buttonRow();
        mainButton = button("开始直连传歌", v -> onMainAction());
        cancelButton = button("中止", v -> onCancel());
        cancelButton.setEnabled(false);
        actionRow.addView(mainButton);
        actionRow.addView(cancelButton);
        root.addView(actionRow);

        logView = text("", 12, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(cardBg());
        logScroll.addView(logView);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(190));
        logLp.topMargin = dp(8);
        root.addView(logScroll, logLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(root);
        return scroll;
    }

    private void refreshSummary() {
        if (songs.isEmpty()) {
            summaryView.setText("还没有待传歌曲：回主页点「选择音乐」选歌后，"
                    + "再点「直连传歌（推荐）」。");
            return;
        }
        long total = 0;
        StringBuilder sb = new StringBuilder();
        sb.append("待传 ").append(songs.size()).append(" 首：");
        for (SongItem s : songs) {
            total += s.size;
            sb.append("\n· ").append(s.title.isEmpty() ? s.displayName : s.title)
              .append("  ").append(SongItem.formatBytes(s.size))
              .append("  ").append(s.status.label);
        }
        sb.append("\n合计 ").append(SongItem.formatBytes(total));
        summaryView.setText(sb.toString());
    }

    /** CarrierQueue 为空（进程被杀等）时，按 Intent 里的 Uri 重读元数据。 */
    private void reloadSongsFromIntent() {
        ArrayList<String> uris = getIntent().getStringArrayListExtra(EXTRA_URIS);
        if (uris == null || uris.isEmpty()) return;
        log("正在重新读取 " + uris.size() + " 首歌曲信息…");
        new Thread(() -> {
            List<SongItem> loaded = new ArrayList<>();
            for (String u : uris) {
                SongItem s = new SongItem(Uri.parse(u));
                s.loadMetadata(this);
                try { s.computeCrcAndId(this); } catch (Exception ignored) {}
                if (!s.needsTranscode()) loaded.add(s);
            }
            runOnUiThread(() -> {
                songs = loaded;
                refreshSummary();
                log("已恢复 " + songs.size() + " 首待传歌曲。");
            });
        }, "connect-reload").start();
    }

    // ---- 动作 ----

    private void onMainAction() {
        if (busy) return;
        BluetoothDevice device = selectedDevice();
        String authkey = WearProtocol.extractAuthkey(authkeyInput.getText().toString());
        if (device == null) { toast("先选择你的手环"); return; }
        if (authkey == null) { toast("密钥不对：应为 32 位十六进制字符"); return; }
        saveAuthkey(false);
        if (!ensureBluetoothPermission()) return;
        if (songs.isEmpty()) {
            toast("没有待传歌曲：回主页先选择音乐");
            return;
        }
        busy = true;
        mainButton.setEnabled(false);
        cancelButton.setEnabled(true);
        progressBar.setProgress(0);
        new Thread(() -> runTransfer(device, authkey), "connect-transfer").start();
    }

    private void onCancel() {
        ConnectTransfer t = activeTransfer;
        if (t != null) t.cancel();
        log("正在中止…（已传部分保留在手环，下次可断点续传）");
    }

    private void runTransfer(BluetoothDevice device, String authkey) {
        BluetoothSocket socket = null;
        try {
            // 先读歌曲字节 + 补齐 id/crc（主页导入时已算，这里兜底）
            List<ConnectTransfer.SongSource> sources = new ArrayList<>();
            long totalBytes = 0;
            for (SongItem s : songs) {
                if (s.id.isEmpty() || s.fileCrc32 < 0) s.computeCrcAndId(this);
                byte[] data = readUriBytes(s.uri);
                if (data.length != s.size) s.size = data.length;
                sources.add(new BytesSong(s, data));
                totalBytes += data.length;
                log("已读入《" + s.title + "》" + SongItem.formatBytes(data.length));
            }
            final long total = totalBytes;
            final long[] doneBefore = {0};

            log("正在连接手环…（请退出小米运动健康，保持手环靠近手机）");
            BluetoothAdapter adapter = adapter();
            if (adapter != null) {
                try { adapter.cancelDiscovery(); } catch (SecurityException ignored) {}
            }
            socket = device.createRfcommSocketToServiceRecord(
                    UUID.fromString(WearProtocol.SPP_UUID));
            activeSocket = socket;
            socket.connect();
            WearInstaller installer = new WearInstaller(
                    socket.getInputStream(), socket.getOutputStream(),
                    new WearInstaller.Progress() {
                        @Override public void onLog(String line) { log(line); }
                        @Override public void onProgress(int sent, int totalB) {}
                    });
            installer.authenticate(authkey, Build.MODEL, Build.VERSION.SDK_INT);

            ConnectTransfer transfer = new ConnectTransfer(
                    new ConnectTransfer.Transport() {
                        @Override public void send(byte[] envelope) throws IOException {
                            try { installer.sendCanopus(envelope); }
                            catch (WearInstaller.InstallException e) {
                                throw new IOException(e.getMessage());
                            }
                        }
                        @Override public byte[] poll(long timeoutMs) throws IOException {
                            try { return installer.pollCanopus(timeoutMs); }
                            catch (WearInstaller.InstallException e) {
                                throw new IOException(e.getMessage());
                            }
                        }
                    },
                    new ConnectTransfer.Listener() {
                        @Override public void onLog(String line) { log(line); }
                        @Override public void onProgress(int index, int count,
                                                         long acked, long size) {
                            SongItem s = songs.get(index);
                            s.status = SongItem.Status.SENDING;
                            s.progressPercent = size > 0 ? (int) (acked * 100 / size) : 0;
                            long done = doneBefore[0] + acked;
                            runOnUiThread(() -> progressBar.setProgress(
                                    total > 0 ? (int) (done * 100 / total) : 0));
                        }
                        @Override public void onSongDone(int index, boolean ok, String error) {
                            SongItem s = songs.get(index);
                            doneBefore[0] += s.size;
                            if (ok) {
                                s.status = SongItem.Status.DONE;
                                s.progressPercent = 100;
                                s.error = "";
                            } else {
                                s.status = SongItem.Status.FAILED;
                                s.error = error;
                            }
                            runOnUiThread(ConnectActivity.this::refreshSummary);
                        }
                    });
            activeTransfer = transfer;
            transfer.run(sources);

            boolean allDone = true;
            for (SongItem s : songs) if (s.status != SongItem.Status.DONE) allDone = false;
            if (allDone) {
                CarrierQueue.clear();
                log("全部传完。打开手环上的 BandMusic 即可看到歌曲。");
            } else {
                log("有歌曲未传完（见上方日志），回主页可重试，支持断点续传。");
            }
            final boolean doneAll = allDone;
            runOnUiThread(() -> {
                progressBar.setProgress(doneAll ? 100 : progressBar.getProgress());
                refreshSummary();
            });
        } catch (Exception e) {
            log("失败：" + friendlyError(e));
            for (SongItem s : songs) {
                if (s.status != SongItem.Status.DONE) {
                    s.status = SongItem.Status.FAILED;
                    s.error = e.getMessage() == null ? e.toString() : e.getMessage();
                }
            }
            runOnUiThread(this::refreshSummary);
        } finally {
            activeTransfer = null;
            activeSocket = null;
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
            runOnUiThread(() -> {
                busy = false;
                mainButton.setEnabled(true);
                cancelButton.setEnabled(false);
            });
        }
    }

    /** SongItem + 已读入字节 → 引擎的 SongSource。 */
    private static final class BytesSong implements ConnectTransfer.SongSource {
        private final SongItem song;
        private final byte[] data;

        BytesSong(SongItem song, byte[] data) { this.song = song; this.data = data; }

        @Override public String id() { return song.id; }
        @Override public String ext() { return song.ext; }
        @Override public String title() { return song.title; }
        @Override public String artist() { return song.artist; }
        @Override public String album() { return song.album; }
        @Override public long size() { return data.length; }
        @Override public long crc32() { return song.fileCrc32; }
        @Override public long durationMs() { return song.durationMs; }
        @Override public byte[] readAt(long offset, int length) {
            byte[] out = new byte[length];
            System.arraycopy(data, (int) offset, out, 0, length);
            return out;
        }
    }

    private String friendlyError(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof WearInstaller.InstallException
                || e instanceof ConnectTransfer.TransferException) return msg;
        return msg + "（连接不上时：确认手环在附近、已退出小米运动健康，再重试）";
    }

    // ---- 设备与密钥（同 CarrierActivity / InstallActivity） ----

    private BluetoothAdapter adapter() {
        BluetoothManager manager =
                (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        return manager == null ? null : manager.getAdapter();
    }

    private void refreshDevices() {
        if (!ensureBluetoothPermission()) return;
        devices.clear();
        List<String> labels = new ArrayList<>();
        BluetoothAdapter adapter = adapter();
        if (adapter == null || !adapter.isEnabled()) {
            labels.add("蓝牙未开启，请先打开蓝牙");
        } else {
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice d : bonded) {
                        devices.add(d);
                        String name = d.getName();
                        labels.add((name == null ? "未知设备" : name) + "  " + d.getAddress());
                    }
                }
            } catch (SecurityException e) {
                labels.add("缺少蓝牙权限");
            }
            if (devices.isEmpty())
                labels.add("没有已配对设备：先在小米运动健康里绑定手环");
        }
        ArrayAdapter<String> adapterUi = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapterUi.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        deviceSpinner.setAdapter(adapterUi);
        for (int i = 0; i < labels.size(); i++) {
            String s = labels.get(i).toLowerCase();
            if (s.contains("band") || s.contains("xiaomi") || s.contains("手环")) {
                deviceSpinner.setSelection(i);
                break;
            }
        }
    }

    private BluetoothDevice selectedDevice() {
        int pos = deviceSpinner.getSelectedItemPosition();
        return pos >= 0 && pos < devices.size() ? devices.get(pos) : null;
    }

    private boolean ensureBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT);
            toast("请先允许蓝牙权限");
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT) refreshDevices();
    }

    private void pasteAuthkey() {
        String key = AuthkeyStore.fromClipboard(this);
        if (key == null) {
            toast("剪贴板里没有找到 32 位密钥");
        } else {
            authkeyInput.setText(key);
            saveAuthkey(true);
        }
    }

    private boolean saveAuthkey(boolean announce) {
        String key = WearProtocol.extractAuthkey(authkeyInput.getText().toString());
        if (key == null) {
            if (announce) toast("密钥不对：应为 32 位十六进制字符");
            return false;
        }
        authkeyInput.setText(key);
        boolean ok = AuthkeyStore.save(this, key);
        if (announce) log(ok ? "密钥已加密保存在本机。" : "密钥保存失败，本次仍可使用。");
        return true;
    }

    // ---- 小工具 ----

    private byte[] readUriBytes(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开歌曲文件");
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private TextView label(String s) {
        TextView tv = text(s, 13, MUTED, true);
        tv.setPadding(0, dp(12), 0, dp(4));
        return tv;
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
