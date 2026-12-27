package com.firefly.bandmusic.install;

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

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 「一键安装到手环」分步引导：选已配对手环 → 填密钥 → 依次上传
 * 框架安装器表盘 / 耳机功能组件安装器表盘 / BandMusic 应用，
 * 中间穿插手环上的点按提示。全程直连手环，不经第三方工具。
 */
public class InstallActivity extends Activity {

    private static final int REQ_BT = 2001;
    private static final String ASSET_FRAMEWORK = "install/framework-installer.bin";
    private static final String ASSET_MODULE = "install/bluetooth-module-installer.bin";
    private static final String ASSET_RPK = "install/bandmusic.rpk";

    private static final int BG = Color.parseColor("#121212");
    private static final int CARD = Color.parseColor("#1E1E1E");
    private static final int TEXT = Color.parseColor("#EEEEEE");
    private static final int MUTED = Color.parseColor("#B0BEC5");
    private static final int ACCENT = Color.parseColor("#4FC3F7");
    private static final int WARN = Color.parseColor("#FFB74D");

    // 步骤：0 准备，1 传框架表盘，2 手环点 Run，3 传组件表盘，4 切到组件表盘，
    //       5 启用组件，6 传应用，7 完成
    private int step = 0;
    private boolean busy;

    private final List<BluetoothDevice> devices = new ArrayList<>();
    private Spinner deviceSpinner;
    private EditText authkeyInput;
    private TextView stepView;
    private TextView assetView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button mainButton;
    private Button skipButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        String saved = AuthkeyStore.readSaved(this);
        if (saved != null) {
            authkeyInput.setText(saved);
            log("已读取本机保存的密钥（加密保存，仅本机使用）。");
        }
        refreshDevices();
        refreshStep();
    }

    // ---- UI ----

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        root.addView(text("一键安装到手环", 22, TEXT, true));
        root.addView(text("把耳机功能组件和 BandMusic 直接装进手环，跟着提示一步步来即可。", 13, MUTED, false));

        stepView = text("", 15, ACCENT, true);
        stepView.setBackground(cardBg());
        stepView.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams stepLp = wrap();
        stepLp.topMargin = dp(12);
        root.addView(stepView, stepLp);

        root.addView(label("1. 选择你的手环（已配对设备）"));
        deviceSpinner = new Spinner(this);
        deviceSpinner.setBackground(cardBg());
        root.addView(deviceSpinner, wrap());
        LinearLayout devRow = buttonRow();
        devRow.addView(button("刷新设备列表", v -> refreshDevices()));
        root.addView(devRow);

        root.addView(label("2. 填写手环密钥（32 位，只需填一次）"));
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
        keyRow.addView(button("清除", v -> {
            AuthkeyStore.clear(this);
            authkeyInput.setText("");
            log("已清除保存的密钥。");
        }));
        root.addView(keyRow);
        root.addView(text("密钥怎么找：打开「小米运动健康」→ 我的 → 关于 → 连续点按 App 图标，"
                + "会导出日志到手机的 Download/wearablelog 文件夹。解开最新的日志压缩包，"
                + "打开里面的 XiaomiFit.main.log，搜索 encryptKey，"
                + "把后面引号里的 32 位字符复制过来（取最后一次出现的那个）。"
                + "注意：手环重新绑定后密钥会变，需要重新找一次。", 12, MUTED, false));

        assetView = text("", 12, WARN, false);
        assetView.setPadding(0, dp(8), 0, 0);
        root.addView(assetView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        LinearLayout.LayoutParams pbLp = wrap();
        pbLp.topMargin = dp(10);
        root.addView(progressBar, pbLp);

        LinearLayout actionRow = buttonRow();
        mainButton = button("开始安装", v -> onMainAction());
        skipButton = button("跳过这步", v -> advance());
        actionRow.addView(mainButton);
        actionRow.addView(skipButton);
        root.addView(actionRow);
        root.addView(text("安装前请先退出「小米运动健康」（它会占用手环连接），装完再打开即可。"
                + "每次重启手环后，需要打开框架安装器表盘点一次 Run，耳机功能才会恢复。",
                12, MUTED, false));

        logView = text("", 12, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(cardBg());
        logScroll.addView(logView);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150));
        logLp.topMargin = dp(8);
        root.addView(logScroll, logLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(root);
        return scroll;
    }

    private void refreshStep() {
        String[] titles = {
                "准备：选好手环、填好密钥，然后点「开始安装」。",
                "第 1 步：把框架安装器表盘传到手环。",
                "第 2 步：在手环上切换到框架安装器表盘，点 Run。\n"
                        + "（只点一次；如果失败，先重启手环再重试，不要连点。）\n点好后回来点下面的按钮。",
                "第 3 步：把耳机功能组件安装器表盘传到手环。",
                "第 4 步：在手环上切换到耳机功能组件安装器表盘，打开后会自动安装，"
                        + "等它显示安装完成。\n完成后回来点下面的按钮。",
                "第 5 步：在手环应用列表里打开管理器，进入模块页，"
                        + "把耳机功能组件设为「启用」，再点「立即激活」。\n完成后回来点下面的按钮。",
                "第 6 步：把 BandMusic 应用传到手环。",
                "完成！在手环上打开 BandMusic，去耳机页搜索并连接你的耳机，"
                        + "然后就能听歌了。\n以后每次重启手环，先打开框架安装器表盘点一次 Run。",
        };
        stepView.setText(titles[step]);
        String[] actions = {"开始安装", "开始传输", "已点 Run，继续", "开始传输",
                "已安装完成，继续", "已启用，继续", "开始传输", "重新开始"};
        mainButton.setText(actions[step]);
        mainButton.setEnabled(!busy);
        skipButton.setVisibility(step == 0 || step == 7 ? View.GONE : View.VISIBLE);
        skipButton.setEnabled(!busy);
        assetView.setText(assetStatus());
    }

    private String assetStatus() {
        StringBuilder sb = new StringBuilder();
        if (WearProtocol.parseWatchfaceId(readAsset(ASSET_FRAMEWORK)) == null)
            sb.append("提示：框架安装器文件尚未放入安装包，这一步会无法传输（可先跳过）。\n");
        if (WearProtocol.parseWatchfaceId(readAsset(ASSET_MODULE)) == null)
            sb.append("提示：耳机功能组件安装器文件尚未放入安装包，这一步会无法传输（可先跳过）。\n");
        if (WearProtocol.parseRpkPackage(readAsset(ASSET_RPK)) == null)
            sb.append("提示：BandMusic 应用文件尚未放入安装包，这一步会无法传输（可先跳过）。\n");
        return sb.toString().trim();
    }

    // ---- 动作 ----

    private void onMainAction() {
        if (busy) return;
        switch (step) {
            case 0:
                if (selectedDevice() == null) { toast("先选择你的手环"); return; }
                if (!saveAuthkey(false)) { toast("密钥不对：应为 32 位十六进制字符"); return; }
                advance();
                break;
            case 1: upload(ASSET_FRAMEWORK, true, "框架安装器表盘"); break;
            case 3: upload(ASSET_MODULE, true, "耳机功能组件安装器表盘"); break;
            case 6: upload(ASSET_RPK, false, "BandMusic 应用"); break;
            case 7: step = 0; refreshStep(); break;
            default: advance(); break;
        }
    }

    private void advance() {
        if (step < 7) step++;
        progressBar.setProgress(0);
        refreshStep();
    }

    private void upload(String asset, boolean watchface, String label) {
        BluetoothDevice device = selectedDevice();
        String authkey = WearProtocol.extractAuthkey(authkeyInput.getText().toString());
        if (device == null || authkey == null) { toast("先选好手环并填好密钥"); return; }
        byte[] data = readAsset(asset);
        boolean valid = watchface
                ? WearProtocol.parseWatchfaceId(data) != null
                : WearProtocol.parseRpkPackage(data) != null;
        if (!valid) {
            log(label + "文件尚未放入安装包，无法传输。可以点「跳过这步」，"
                    + "或等放入文件的新版本。");
            toast("安装文件缺失，见下方日志");
            return;
        }
        if (!ensureBluetoothPermission()) return;
        busy = true;
        refreshStep();
        progressBar.setProgress(0);
        log("正在连接手环，传输" + label + "…（请保持手环靠近手机）");
        new Thread(() -> {
            BluetoothSocket socket = null;
            try {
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
                WearInstaller.Outcome outcome = watchface
                        ? installer.pushWatchface(data) : installer.pushQuickApp(data);
                if (outcome == WearInstaller.Outcome.CONFIRMED) {
                    log(label + "已确认安装到手环。");
                } else {
                    log(label + "已传输完成，手环未回确认，请在手环上看看是否已出现；"
                            + "没有的话可重试这一步。");
                }
                runOnUiThread(() -> { busy = false; advance(); });
            } catch (Exception e) {
                log("传输失败：" + friendlyError(e));
                runOnUiThread(() -> { busy = false; refreshStep(); });
            } finally {
                if (socket != null) {
                    try { socket.close(); } catch (Exception ignored) {}
                }
            }
        }, "band-install").start();
    }

    private String friendlyError(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof WearInstaller.InstallException) return msg;
        return msg + "（连接不上时：确认手环在附近、已退出小米运动健康，再重试）";
    }

    // ---- 设备与密钥 ----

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
        // 预选名字像手环的设备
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
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        } catch (Exception e) {
            return new byte[0];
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
