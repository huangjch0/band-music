package com.firefly.bandmusic;

import android.content.Context;
import android.util.Log;

import com.xiaomi.xms.wearable.Wearable;
import com.xiaomi.xms.wearable.auth.Permission;
import com.xiaomi.xms.wearable.message.MessageApi;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.Node;
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener;

import java.nio.charset.StandardCharsets;

/**
 * Official Xiaomi Wear third-party SDK channel (xms-wearable-lib 1.4).
 *
 * The SDK is publicly downloadable from the appendix of Xiaomi's Vela
 * interconnect documentation (interconnect development/test demo zip,
 * containing libs/xms-wearable-lib_1.4_release.aar) — no application needed.
 * It talks to the Xiaomi Wear / Mi Fitness app on the phone, which relays
 * messages to the band quick-app over BLE interconnect. Prerequisites:
 *  - Xiaomi Wear （小米运动健康） installed and the band bound in it;
 *  - this app and the band quick-app share package name com.firefly.bandmusic
 *    and the same signing certificate;
 *  - the user grants DEVICE_MANAGER / NOTIFY permission when prompted.
 *
 * Wire format: one JSON string per message (see {@link Protocol}), sent as
 * UTF-8 bytes via MessageApi.sendMessage; the band receives it as the String
 * payload of interconnect onmessage, and its replies arrive here as UTF-8
 * bytes through OnMessageReceivedListener.
 */
public class XiaomiWearTransport implements BandTransport {

    private static final String TAG = "BandMusicWear";

    public static final String NOT_CONNECTED_MESSAGE =
            "小米穿戴通道未连接：请确认已安装小米运动健康并绑定手环、"
            + "手环端 BandMusic 已安装且在前台，然后点「连接手环」授权；"
            + "也可切换到「模拟手环」验证协议逻辑。";

    private final Context context;
    private volatile Listener listener;
    private volatile Node node;
    private volatile boolean connected;
    private volatile boolean connecting;
    private MessageApi messageApi;
    /** Node id the message listener is currently registered for, or null. */
    private volatile String registeredNodeId;
    private volatile java.util.function.Consumer<String> diag;
    public void setDiagListener(java.util.function.Consumer<String> d) { diag = d; }
    private void diag(String s) {
        Log.i(TAG, s);
        java.util.function.Consumer<String> d = diag;
        if (d != null) d.accept(s);
    }

    private final OnMessageReceivedListener messageListener = (nodeId, message) -> {
        if (message != null) {
            String raw = new String(message, StandardCharsets.UTF_8);
            diag("收到手环原始消息 " + message.length + "B: "
                    + (raw.length() > 160 ? raw.substring(0, 160) + "…" : raw));
        }
        Listener l = listener;
        if (l != null && message != null) {
            l.onMessage(new String(message, StandardCharsets.UTF_8));
        }
    };

    public XiaomiWearTransport(Context context) {
        this.context = context.getApplicationContext();
        // Reconnect automatically when the Xiaomi Wear service comes back.
        try {
            Wearable.getServiceApi(this.context)
                    .registerServiceConnectionListener(new OnServiceConnectionListener() {
                        @Override
                        public void onServiceConnected() {
                            Log.i(TAG, "wear service connected");
                            if (!connected) connect();
                        }

                        @Override
                        public void onServiceDisconnected() {
                            Log.w(TAG, "wear service disconnected");
                            // Registration may not survive service restart;
                            // force re-register on next connect (self-heal
                            // covers the already-registered case).
                            registeredNodeId = null;
                            connecting = false;
                            setConnected(false, "小米穿戴服务已断开");
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "registerServiceConnectionListener failed", e);
        }
    }

    /**
     * Find the connected band, request permission, register the message
     * listener. Safe to call repeatedly; results arrive via
     * {@link Listener#onConnectionChanged}.
     */
    public synchronized void connect() {
        if (connecting) return;
        if (connected && registeredNodeId != null) {
            // Idempotent: already connected with a live listener.
            notifyState(true, "已连接手环" + (node != null ? "：" + node.name : ""));
            return;
        }
        connecting = true;
        notifyState(false, "正在查找已连接的手环…");
        Wearable.getNodeApi(context).getConnectedNodes()
                .addOnSuccessListener(nodes -> {
                    if (nodes == null || nodes.isEmpty()) {
                        connecting = false;
                        setConnected(false, "未找到已连接设备：请在小米运动健康中绑定并连接手环");
                        return;
                    }
                    node = nodes.get(0);
                    requestPermissionAndListen(node);
                })
                .addOnFailureListener(e -> {
                    connecting = false;
                    setConnected(false, "查找设备失败：" + describe(e)
                            + "（小米运动健康是否已安装并绑定手环？）");
                });
    }

    private void requestPermissionAndListen(Node target) {
        Wearable.getAuthApi(context)
                .requestPermission(target.id, Permission.DEVICE_MANAGER, Permission.NOTIFY)
                .addOnSuccessListener(granted -> registerListener(target))
                .addOnFailureListener(e -> {
                    // Permission may already be granted; try listening anyway,
                    // sendMessage will surface a real denial if there is one.
                    Log.w(TAG, "requestPermission failed, trying listener anyway", e);
                    registerListener(target);
                });
    }

    private void registerListener(Node target) {
        registerListener(target, true);
    }

    /**
     * Register the message listener, guarding against the SDK's
     * "IllegalStateException: you have registered" on duplicate
     * registration for the same node. If registration still fails with
     * that error (stale registration from an earlier session), remove
     * the old listener and retry once instead of dropping the channel.
     */
    private void registerListener(Node target, boolean allowSelfHeal) {
        messageApi = Wearable.getMessageApi(context);
        if (target.id.equals(registeredNodeId)) {
            connecting = false;
            setConnected(true, "已连接手环：" + target.name);
            checkWearAppInstalled(target);
            return;
        }
        // Different node than before: unregister the old one first.
        String old = registeredNodeId;
        if (old != null) {
            registeredNodeId = null;
            try {
                messageApi.removeListener(old);
            } catch (Exception e) {
                Log.w(TAG, "removeListener(old) failed", e);
            }
        }
        messageApi.addListener(target.id, messageListener)
                .addOnSuccessListener(v -> {
                    registeredNodeId = target.id;
                    connecting = false;
                    setConnected(true, "已连接手环：" + target.name);
                    checkWearAppInstalled(target);
                })
                .addOnFailureListener(e -> {
                    Log.w(TAG, "addListener failed", e);
                    if (allowSelfHeal && isAlreadyRegistered(e)) {
                        // Stale registration: clear it and register again.
                        try {
                            messageApi.removeListener(target.id)
                                    .addOnSuccessListener(v2 -> registerListener(target, false))
                                    .addOnFailureListener(e2 -> registerListener(target, false));
                        } catch (Exception e2) {
                            registerListener(target, false);
                        }
                        return;
                    }
                    connecting = false;
                    setConnected(false, "注册消息监听失败：" + describe(e)
                            + "，请再点一次「连接手环」");
                });
    }

    private static boolean isAlreadyRegistered(Exception e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("you have registered");
    }

    /** Unregister the message listener and clear connection state. */
    public synchronized void disconnect() {
        String old = registeredNodeId;
        registeredNodeId = null;
        connecting = false;
        if (old != null && messageApi != null) {
            try {
                messageApi.removeListener(old);
            } catch (Exception e) {
                Log.w(TAG, "removeListener on disconnect failed", e);
            }
        }
        setConnected(false, "已断开");
    }

    private void checkWearAppInstalled(Node target) {
        Wearable.getNodeApi(context).isWearAppInstalled(target.id)
                .addOnSuccessListener(installed -> {
                    diag("isWearAppInstalled=" + installed);
                    if (!Boolean.TRUE.equals(installed)) {
                        notifyState(true, "已连接手环，但未检测到手环端 BandMusic，"
                                + "请先一键安装到手环");
                    } else {
                        launchWearApp(target);
                    }
                })
                .addOnFailureListener(e -> {
                    diag("isWearAppInstalled 失败: " + describe(e));
                    launchWearApp(target);
                });
    }

    /** Bring the band quick-app to foreground: interconnect messages are
     *  only delivered while it runs (community-verified on real hardware). */
    public void launchWearApp() {
        Node t = node;
        if (t != null) launchWearApp(t);
    }

    private void launchWearApp(Node target) {
        try {
            Wearable.getNodeApi(context).launchWearApp(target.id, "")
                    .addOnSuccessListener(v -> diag("launchWearApp 成功，手环应用已拉起"))
                    .addOnFailureListener(e -> diag("launchWearApp 失败: " + describe(e)
                            + "（请手动在手环上打开 BandMusic 并保持前台）"));
        } catch (Exception e) {
            diag("launchWearApp 异常: " + describe(e));
        }
    }

    @Override
    public void send(String json) {
        Node target = node;
        MessageApi api = messageApi;
        if (!connected || target == null || api == null) {
            throw new IllegalStateException(NOT_CONNECTED_MESSAGE);
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        String type = "?";
        try { type = new org.json.JSONObject(json).optString("type", "?"); }
        catch (Exception ignored) {}
        final String t = type;
        diag("sendMessage " + t + " " + bytes.length + "B -> node " + target.name);
        api.sendMessage(target.id, bytes)
                .addOnSuccessListener(v -> diag("sendMessage " + t + " SDK 回调成功"))
                .addOnFailureListener(e -> {
                    diag("sendMessage " + t + " 失败: " + describe(e));
                    setConnected(false, "发送失败：" + describe(e));
                });
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public String name() {
        return "小米穿戴 SDK";
    }

    private void setConnected(boolean value, String detail) {
        connected = value;
        notifyState(value, detail);
    }

    private void notifyState(boolean value, String detail) {
        Listener l = listener;
        if (l != null) l.onConnectionChanged(value, detail);
    }

    private static String describe(Exception e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
    }
}
