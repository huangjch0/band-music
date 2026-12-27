package com.firefly.bandmusic.carrier;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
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
import com.firefly.bandmusic.install.AuthkeyStore;
import com.firefly.bandmusic.install.WearInstaller;
import com.firefly.bandmusic.install.WearProtocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 「表盘传歌（推荐）」与「安装探针表盘」共用页：
 * 选已配对设备 + 密钥（复用 AuthkeyStore 已存密钥）→ SPP 连接 →
 * authenticate → pushWatchface，进度与日志同 InstallActivity 风格。
 *
 * <p>carrier 模式：把主页队列中待传歌曲用 {@link CarrierPacker} 打包进
 * 载歌 Lua 表盘（模板 assets/carrier/main.lua）后直装；传完引导用户在
 * 手环切换到「BandMusic传歌」表盘，等释放完成再打开 BandMusic。
 * probe 模式：把 assets/install/bandmusic-probe.bin 原样直装，引导切到
 * 探针表盘拍照反馈（验证 Lua 表盘在真机上能跑/能写文件）。
 */
public class CarrierActivity extends Activity {

    public static final String EXTRA_MODE = "mode";
    public static final String MODE_CARRIER = "carrier";
    public static final String MODE_PROBE = "probe";
    /** 进程被杀时靠 Uri 兜底重读歌曲（主页交接走 CarrierQueue）。 */
    public static final String EXTRA_URIS = "uris";

    private static final int REQ_BT = 2002;
    private static final String ASSET_TEMPLATE = "carrier/main.lua";
    private static final String ASSET_PROBE = "install/bandmusic-probe.bin";

    private static final int BG = Color.parseColor("#121212");
    private static final int CARD = Color.parseColor("#1E1E1E");
    private static final int TEXT = Color.parseColor("#EEEEEE");
    private static final int MUTED = Color.parseColor("#B0BEC5");
    private static final int ACCENT = Color.parseColor("#4FC3F7");
    private static final int WARN = Color.parseColor("#FFB74D");

    private boolean probeMode;
    private boolean busy;
    private List<SongItem> songs = new ArrayList<>();

    private final List<BluetoothDevice> devices = new ArrayList<>();
    private Spinner deviceSpinner;
    private EditText authkeyInput;
    private TextView guideView;
    private TextView summaryView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button mainButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        probeMode = MODE_PROBE.equals(getIntent().getStringExtra(EXTRA_MODE));
        songs = CarrierQueue.get();
        setContentView(buildUi());
        String saved = AuthkeyStore.readSaved(this);
        if (saved != null) {
            authkeyInput.setText(saved);
            log("已读取本机保存的密钥（加密保存，仅本机使用）。");
        }
        refreshDevices();
        refreshSummary();
        if (!probeMode && songs.isEmpty()) reloadSongsFromIntent();
    }

    // ---- UI ----

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        root.addView(text(probeMode ? "安装探针表盘" : "表盘传歌（推荐）", 22, TEXT, true));
        root.addView(text(probeMode
                ? "把探针表盘直装到手环，验证 Lua 表盘在真机上的运行情况。"
                : "把歌曲打包进「BandMusic传歌」表盘直装到手环，不走 interconnect。",
                13, MUTED, false));

        guideView = text(probeMode
                ? "传完后在手环上切换到探针表盘，把屏幕显示的内容拍照反馈。"
                : "传完后在手环上切换到「BandMusic传歌」表盘，等它显示释放完成，"
                        + "再打开手环上的 BandMusic，歌曲就会出现在曲库里。",
                14, ACCENT, true);
        guideView.setBackground(cardBg());
        guideView.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams guideLp = wrap();
        guideLp.topMargin = dp(12);
        root.addView(guideView, guideLp);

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
        mainButton = button(probeMode ? "安装探针表盘" : "打包并传到手环",
                v -> onMainAction());
        actionRow.addView(mainButton);
        root.addView(actionRow);
        root.addView(text("传输前请先退出「小米运动健康」（它会占用手环连接），"
                + "保持手环靠近手机。单批上限约 "
                + SongItem.formatBytes(CarrierPacker.MAX_CARRIER_BYTES)
                + "，超了请分批传（每批切一次表盘释放）。", 12, MUTED, false));

        logView = text("", 12, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(cardBg());
        logScroll.addView(logView);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170));
        logLp.topMargin = dp(8);
        root.addView(logScroll, logLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(root);
        return scroll;
    }

    private void refreshSummary() {
        if (probeMode) {
            byte[] probe = readAsset(ASSET_PROBE);
            summaryView.setText(WearProtocol.parseWatchfaceId(probe) != null
                    ? "探针表盘文件已就绪（" + SongItem.formatBytes(probe.length) + "）。"
                    : "提示：探针表盘文件尚未放入安装包（assets/" + ASSET_PROBE
                            + "），暂时无法安装。");
            return;
        }
        if (songs.isEmpty()) {
            summaryView.setText("还没有待传歌曲：回主页点「选择音乐」选歌后，"
                    + "再点「表盘传歌（推荐）」。");
            return;
        }
        long total = 0;
        StringBuilder sb = new StringBuilder();
        sb.append("待传 ").append(songs.size()).append(" 首：");
        for (SongItem s : songs) {
            total += s.size;
            sb.append("\n· ").append(s.title.isEmpty() ? s.displayName : s.title)
              .append("  ").append(SongItem.formatBytes(s.size));
        }
        sb.append("\n合计 ").append(SongItem.formatBytes(total))
          .append("，打包后约 ").append(SongItem.formatBytes(total + 700 * 1024))
          .append("（含表盘预览图）。");
        if (total + 700L * 1024 > CarrierPacker.MAX_CARRIER_BYTES)
            sb.append("\n⚠ 已超过单批上限，请回主页减少歌曲、分批传输。");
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
        }, "carrier-reload").start();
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
        if (!probeMode && songs.isEmpty()) {
            toast("没有待传歌曲：回主页先选择音乐");
            return;
        }
        busy = true;
        mainButton.setEnabled(false);
        progressBar.setProgress(0);
        new Thread(() -> runTransfer(device, authkey), "carrier-transfer").start();
    }

    private void runTransfer(BluetoothDevice device, String authkey) {
        BluetoothSocket socket = null;
        try {
            byte[] watchface = probeMode ? loadProbe() : packCarrier();
            log("正在连接手环…（请保持手环靠近手机）");
            BluetoothAdapter adapter = adapter();
            if (adapter != null) {
                try { adapter.cancelDiscovery(); } catch (SecurityException ignored) {}
            }
            socket = device.createRfcommSocketToServiceRecord(
                    UUID.fromString(WearProtocol.SPP_UUID));
            socket.connect();
            WearInstaller installer = new WearInstaller(
                    socket.getInputStream(), socket.getOutputStream(),
                    new WearInstaller.Progress() {
                        @Override public void onLog(String line) { log(line); }
                        @Override public void onProgress(int sent, int total) {
                            runOnUiThread(() -> progressBar.setProgress(
                                    total > 0 ? sent * 100 / total : 0));
                        }
                    });
            installer.authenticate(authkey, Build.MODEL, Build.VERSION.SDK_INT);
            WearInstaller.Outcome outcome = installer.pushWatchface(watchface);
            if (outcome == WearInstaller.Outcome.CONFIRMED) {
                log((probeMode ? "探针表盘" : "载歌表盘") + "已确认安装到手环。");
            } else {
                log("已传输完成，手环未回确认，请在手环表盘列表里看看是否已出现；"
                        + "没有的话可重试。");
            }
            if (probeMode) {
                log("下一步：在手环上切换到探针表盘，把屏幕显示的内容拍照反馈。");
            } else {
                for (SongItem s : songs) {
                    s.status = SongItem.Status.DONE;
                    s.progressPercent = 100;
                    s.error = "";
                }
                CarrierQueue.clear();
                log("下一步：在手环上切换到「BandMusic传歌」表盘，等它显示释放完成，"
                        + "再打开手环上的 BandMusic 听歌。");
            }
            runOnUiThread(() -> {
                progressBar.setProgress(100);
                refreshSummary();
            });
        } catch (Exception e) {
            log("失败：" + friendlyError(e));
            if (!probeMode) {
                for (SongItem s : songs) {
                    if (s.status != SongItem.Status.DONE) {
                        s.status = SongItem.Status.FAILED;
                        s.error = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                }
            }
        } finally {
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
            runOnUiThread(() -> {
                busy = false;
                mainButton.setEnabled(true);
            });
        }
    }

    /** 读模板 + 歌曲字节，打包载歌表盘（后台线程）。 */
    private byte[] packCarrier() throws IOException {
        byte[] templateBytes = readAsset(ASSET_TEMPLATE);
        if (templateBytes.length == 0)
            throw new CarrierPacker.CarrierException(
                    "载歌表盘模板尚未放入安装包（assets/" + ASSET_TEMPLATE
                            + "），无法打包。请等放入模板的新版本。");
        String template = new String(templateBytes, StandardCharsets.UTF_8);

        // 补齐 id（主页导入时已算；兜底重读的也已算），映射为打包描述
        List<CarrierPacker.Song> packSongs = new ArrayList<>();
        for (SongItem s : songs) {
            if (s.id.isEmpty()) s.computeCrcAndId(this);
            packSongs.add(new CarrierPacker.Song(s.id, s.title, s.artist, s.album,
                    s.ext, s.size, s.durationMs));
            s.status = SongItem.Status.SENDING;
            s.progressPercent = 0;
        }
        log("正在打包 " + packSongs.size() + " 首歌曲进载歌表盘…");
        byte[] bin = CarrierPacker.pack(template, packSongs, (song, index) -> {
            byte[] data = readUriBytes(songs.get(index).uri);
            log("已读入《" + song.title + "》" + SongItem.formatBytes(data.length));
            return data;
        });
        log("打包完成：载歌表盘 " + SongItem.formatBytes(bin.length)
                + "（ID " + CarrierPacker.PACKAGE_ID + "）。");
        return bin;
    }

    private byte[] loadProbe() throws IOException {
        byte[] probe = readAsset(ASSET_PROBE);
        if (WearProtocol.parseWatchfaceId(probe) == null)
            throw new CarrierPacker.CarrierException(
                    "探针表盘文件尚未放入安装包（assets/" + ASSET_PROBE
                            + "），无法安装。请等放入文件的新版本。");
        log("探针表盘 " + SongItem.formatBytes(probe.length) + "，准备传输…");
        return probe;
    }

    private String friendlyError(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof WearInstaller.InstallException
                || e instanceof CarrierPacker.CarrierException) return msg;
        return msg + "（连接不上时：确认手环在附近、已退出小米运动健康，再重试）";
    }

    // ---- 设备与密钥（同 InstallActivity） ----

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

    private byte[] readAsset(String path) {
        try (InputStream in = getAssets().open(path)) {
            return readAll(in);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private byte[] readUriBytes(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开歌曲文件");
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[65536];
        int n;
        while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        return buf.toByteArray();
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
