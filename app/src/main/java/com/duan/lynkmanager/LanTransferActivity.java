package com.duan.lynkmanager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class LanTransferActivity extends BaseActivity {

    private static final int BG = 0xFF101418;
    private static final int CARD = 0xFF1B2128;
    private static final int TEXT = 0xFFE8EDF2;
    private static final int MUTED = 0xFF8A97A6;
    private static final int OK = 0xFF4CAF50;
    private static final int WARN = 0xFFE6A23C;
    private static final int LINE = 0xFF2C343E;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SimpleHttpServer server;
    private ImageView qrView;
    private TextView urlView;
    private TextView statusView;
    /** 安装权限自检条：权限被系统设成 deny 时显示，点开给出修复命令。 */
    private TextView permBar;
    private TextView logView;
    /** 多网段候选地址提示，只有一个候选时隐藏。 */
    private TextView candView;
    /** WiFi 直连状态行。 */
    private TextView wifiState;
    /** 车机开热点 / 连手机热点的执行者。 */
    private WifiDirect wifiDirect;
    private android.net.ConnectivityManager.NetworkCallback netCallback;
    /** ① 连热点用的二维码（WIFI: 协议）。 */
    private ImageView qrWifiView;
    private TextView qrWifiCaption;
    /** ② 上传页二维码（http://ip:port）。 */
    private TextView qrHttpCaption;
    /** 当前热点凭据，用于生成 WiFi 二维码；停止服务时清空。 */
    private String hotSsid;
    private String hotPass;
    private Button startBtn;
    private File uploadDir;
    private File exportDir;
    private LinearLayout listBox;
    private TextView listSummary;
    private LinearLayout exportBox;
    private TextView exportSummary;

    // ---------------- 安装状态跟踪 ----------------

    /**
     * 正在安装的 APK 文件名（null 表示当前没有安装任务）。
     *
     * 为什么需要：安装过程要经历「启用无障碍 → 写会话 → commit → 等系统回传」，
     * 大包可能十几秒。原来这期间界面没有任何变化，用户以为没点成功，会重复点。
     * 加上这个字段后，列表项会显示「安装中…」并禁用点击与删除。
     */
    private volatile String installingName;

    /** 当前安装会话 id，用于过滤不属于本次的广播回传。 */
    private volatile int currentSessionId = -1;

    /** 等系统确认超时的保护计时器：超过这个时间没回传就解锁界面。 */
    private Runnable installTimeoutTask;

    /** 是否已注册 PACKAGE_ADDED 监听。 */
    private boolean installReceiverRegistered = false;

    /** 监听 PACKAGE_ADDED，只有收到它才是真的装完了。 */
    private final BroadcastReceiver pkgAddedReceiver = new BroadcastReceiver() {        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            String action = intent.getAction();
            if (!Intent.ACTION_PACKAGE_ADDED.equals(action)
                    && !Intent.ACTION_PACKAGE_REPLACED.equals(action)) {
                return;
            }
            // 只有当前有安装任务时才关心
            if (installingName == null) {
                return;
            }
            String pkg = intent.getData() == null ? null : intent.getData().getSchemeSpecificPart();
            Log.i("LynkMgr", "PACKAGE_ADDED/REPLACED: " + pkg);
            clearInstallState("安装完成：" + (pkg == null ? installingName : pkg));
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 新路径：公共下载目录下的「上传文件」「导出文件」，
        // 用户能用系统文件管理器/文件管理器页面直接看到，不用再翻
        // Android/data 私有目录。targetSdk=25 走 legacy storage，可直接写。
        File downloadRoot = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (downloadRoot == null) {
            // 极少数机型取不到，退回私有目录保证功能不崩
            downloadRoot = getExternalFilesDir(null);
        }
        uploadDir = new File(downloadRoot, DIR_UPLOAD);
        exportDir = new File(downloadRoot, DIR_EXPORT);
        if (!uploadDir.exists()) {
            uploadDir.mkdirs();
        }
        if (!exportDir.exists()) {
            exportDir.mkdirs();
        }
        // 老版本把文件放在 Android/data/<包名>/files/{uploads,export}，
        // 升级后搬到新位置，避免用户的文件"消失"。
        File oldBase = getExternalFilesDir(null);
        migrateOldDir(new File(oldBase, "uploads"), uploadDir);
        migrateOldDir(new File(oldBase, "export"), exportDir);
        setContentView(buildUi());
        statusView.setText("未启动");
        ensureWifiDirect();
        server = TransferService.getServer();
        if (wifiDirect != null && wifiDirect.isHotspotActive()) {
            hotSsid = wifiDirect.getHotSsid();
            hotPass = wifiDirect.getHotPass();
        }
        log("上传目录：" + uploadDir.getAbsolutePath());
        log("导出目录：" + exportDir.getAbsolutePath());
        registerNetCallback();
        // 监听应用安装完成：只有 PACKAGE_ADDED / PACKAGE_REPLACED 才是真装完，
        // PackageInstaller 的 STATUS_SUCCESS 只代表会话提交成功，语义不同。
        try {
            IntentFilter af = new IntentFilter();
            af.addAction(Intent.ACTION_PACKAGE_ADDED);
            af.addAction(Intent.ACTION_PACKAGE_REPLACED);
            af.addDataScheme("package");
            registerReceiver(pkgAddedReceiver, af);
            installReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w("LynkMgr", "注册 PACKAGE_ADDED 失败", t);
        }
        refreshAll();
        requestWifiPermissionsIfNeeded();
        refreshWifiState();
    }

    /** 公共下载目录下的两个子目录名。 */
    private static final String DIR_UPLOAD = "上传文件";
    private static final String DIR_EXPORT = "导出文件";

    /** 把老版本私有目录里的文件搬到新公共目录，搬完删掉空目录。 */
    private void migrateOldDir(File src, File dst) {
        try {
            if (src == null || !src.isDirectory()) {
                return;
            }
            File[] fs = src.listFiles();
            if (fs == null || fs.length == 0) {
                src.delete();
                return;
            }
            for (File f : fs) {
                if (!f.isFile()) {
                    continue;
                }
                File target = new File(dst, f.getName());
                if (target.exists()) {
                    continue;
                }
                if (f.renameTo(target)) {
                    continue;
                }
                // 跨挂载点 rename 会失败，退回流拷贝
                java.io.InputStream in = null;
                java.io.OutputStream out = null;
                try {
                    in = new java.io.FileInputStream(f);
                    out = new java.io.FileOutputStream(target);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                } finally {
                    if (in != null) {
                        try {
                            in.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (out != null) {
                        try {
                            out.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                f.delete();
            }
            src.delete();
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "迁移旧目录失败", t);
        }
    }

    /** Android 10+ 开热点/连热点必须给定位权限，这里主动申请一次。 */
    private void requestWifiPermissionsIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            return;
        }
        if (wifiDirect != null && wifiDirect.hasLocationPermission()) {
            return;
        }
        try {
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION}, 1001);
        } catch (Throwable t) {
            log("申请定位权限失败：" + t.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 1001) {
            boolean ok = results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            log(ok ? "已获得定位权限，可以开热点/连热点" : "未授予定位权限，热点功能不可用");
            refreshWifiState();
        }
    }

    /** 刷新 WiFi 状态行，告诉用户当前该点哪个按钮。 */
    private void refreshWifiState() {
        if (wifiState == null) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String[]> ips = listLocalIps();
                boolean hasWifi = false;
                final StringBuilder sb = new StringBuilder();
                for (String[] c : ips) {
                    String n = c[0];
                    if (isWifiNic(n)) {
                        hasWifi = true;
                        sb.append(n).append(" = ").append(c[1]).append('\n');
                    }
                }
                // WiFi 硬件开着但没拿到 IP：这属于「开着却没连上」，
                // 和「WiFi 整个关闭」是两回事，提示要分开写，
                // 否则用户会以为自己明明连着热点、软件却瞎报。
                final boolean wifiEnabled = isWifiEnabled();
                final boolean ok = hasWifi;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ok) {
                            wifiState.setText("已连接：" + sb.toString().trim());
                            wifiState.setTextColor(OK);
                        } else if (wifiEnabled) {
                            wifiState.setText("WiFi 已开启，但没有连上任何热点，"
                                    + "所以拿不到局域网地址。\n"
                                    + "点「连手机热点」输入热点名和密码，或点「车机开热点」。");
                            wifiState.setTextColor(WARN);
                        } else {
                            wifiState.setText("WiFi 未开启。点「车机开热点」让手机连车机，"
                                    + "或点「连手机热点」让车机连手机。");
                            wifiState.setTextColor(WARN);
                        }
                    }
                });
            }
        }).start();
    }

    private WifiDirect ensureWifiDirect() {
        if (wifiDirect == null) {
            wifiDirect = TransferService.getOrCreateWifi(this);
        }
        return wifiDirect;
    }

    private boolean isWifiNic(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        return n.startsWith("wlan") || n.startsWith("ap")
                || n.startsWith("swlan") || n.startsWith("softap")
                || n.startsWith("wifi");
    }

    /** WiFi 硬件是否处于开启状态。 */
    private boolean isWifiEnabled() {
        try {
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) getApplicationContext()
                            .getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 生成「扫码连 WiFi」二维码。
     *
     * 内容用标准 WIFI: 协议，手机自带相机/微信扫一扫能直接弹出「加入网络」，
     * 不用手输那串随机密码。
     * 格式：WIFI:T:WPA;S:<ssid>;P:<pass>;;
     */
    private void showWifiQr() {
        if (qrWifiView == null) {
            return;
        }
        if (hotSsid == null || hotSsid.isEmpty() || hotPass == null || hotPass.isEmpty()) {
            // 拿不到凭据时不显示半残的二维码，改为文字提示
            qrWifiView.setVisibility(View.GONE);
            if (qrWifiCaption != null) {
                qrWifiCaption.setVisibility(View.VISIBLE);
                qrWifiCaption.setText("热点：" + (hotSsid == null ? "(未知)" : hotSsid)
                        + "\n在手机 WiFi 列表里手动连接");
            }
            return;
        }
        String payload = "WIFI:T:WPA;S:" + escapeWifi(hotSsid)
                + ";P:" + escapeWifi(hotPass) + ";;";
        Bitmap bm = QrUtil.make(payload, Math.min(720, dp(220)));
        qrWifiView.setImageBitmap(bm);
        qrWifiView.setVisibility(View.VISIBLE);
        if (qrWifiCaption != null) {
            qrWifiCaption.setVisibility(View.VISIBLE);
            qrWifiCaption.setText("① 扫码连热点\n" + hotSsid);
        }
        log("WiFi 二维码已生成：" + hotSsid);
    }

    /** WIFI: 协议里 ; , : \ " 需要转义。 */
    private String escapeWifi(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == ';' || c == ',' || c == ':' || c == '"') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private void hideWifiQr() {
        hotSsid = null;
        hotPass = null;
        if (qrWifiView != null) {
            qrWifiView.setImageDrawable(null);
            qrWifiView.setVisibility(View.GONE);
        }
        if (qrWifiCaption != null) {
            qrWifiCaption.setText("");
            qrWifiCaption.setVisibility(View.GONE);
        }
    }

    /** 车机开热点：手机扫屏幕上的 WiFi 码即可连上。 */
    private void startCarHotspot() {
        WifiDirect wd = ensureWifiDirect();
        if (wd == null) {
            return;
        }
        log("正在开热点…");
        toast("正在开热点…");
        wd.startHotspot(new WifiDirect.Callback() {
            @Override
            public void onHotspotStarted(String ssid, String pass) {
                hotSsid = ssid;
                hotPass = pass;
                log("热点已开启：" + ssid + (pass == null ? "（密码未知）" : " / " + pass));
                showWifiQr();
                refreshWifiState();
                waitForIpThenStart(20);
            }

            @Override
            public void onJoined(String ssid) {
                // 不会走到这里
            }

            @Override
            public void onError(String reason) {
                log("热点失败：" + reason);
                toast(reason);
                refreshWifiState();
            }
        });
    }

    /**
     * 等网卡拿到 IP 再启动服务。
     *
     * 开热点后 DHCP 分配 IP 有几百毫秒到几秒的延迟，
     * 立刻取 localIp() 往往还是 null。这里每秒重试一次，
     * 拿到就启动，超过次数就如实报错。
     */
    private void waitForIpThenStart(final int retriesLeft) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                String ip = localIp();
                if (ip != null) {
                    log("网络就绪：" + ip);
                    refreshWifiState();
                    SimpleHttpServer cur = TransferService.getServer();
                    if (cur == null || !cur.isRunning()) {
                        startServer();
                    }
                    return;
                }
                if (retriesLeft <= 0) {
                    log("等了很久仍未拿到局域网地址");
                    toast("没拿到局域网地址，请检查热点是否真的开启");
                    refreshWifiState();
                    return;
                }
                waitForIpThenStart(retriesLeft - 1);
            }
        }, 1000);
    }

    /** 车机连手机热点：输入 SSID 和密码。 */
    private void showJoinDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(6));

        EditText ssidEt = new EditText(this);
        ssidEt.setHint("热点名称（SSID）");
        ssidEt.setSingleLine(true);
        box.addView(ssidEt);

        EditText passEt = new EditText(this);
        passEt.setHint("密码");
        passEt.setSingleLine(true);
        passEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(passEt);

        new AlertDialog.Builder(this)
                .setTitle("连手机热点")
                .setView(box)
                .setPositiveButton("连接", (d, w) -> {
                    String ssid = ssidEt.getText().toString().trim();
                    String pass = passEt.getText().toString();
                    joinHotspot(ssid, pass);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void joinHotspot(String ssid, String pass) {
        WifiDirect wd = ensureWifiDirect();
        if (wd == null) {
            return;
        }
        log("正在连接 " + ssid + " …");
        wd.joinNetwork(ssid, pass, new WifiDirect.Callback() {
            @Override
            public void onHotspotStarted(String s, String p) {
            }

            @Override
            public void onJoined(String s) {
                log("已连上 " + s);
                toast("已连接 " + s + "，正在启动服务…");
                refreshWifiState();
                waitForIpThenStart(15);
            }

            @Override
            public void onError(String reason) {
                log("连接失败：" + reason);
                toast(reason);
                refreshWifiState();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
        refreshWifiState();
        // 挂上安装结果监听：Receiver 收到回传后转到这里处理
        InstallResultReceiver.setListener(installListener);
        // 每次回到页面在后台线程查一次安装权限，兼顾红条提示与无障碍预启用，避免重复 IPC 卡主线程
        refreshPermBar(true);

        server = TransferService.getServer();
        if (server != null && server.isRunning()) {
            attachRunningServer();
        } else {
            // 一进页面就尝试自动拉起服务：有地址就起服务，没地址就引导去连网。
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    SimpleHttpServer cur = TransferService.getServer();
                    if (cur != null && cur.isRunning()) {
                        server = cur;
                        attachRunningServer();
                        return;
                    }
                    if (localIp() != null) {
                        startServer();
                    }
                }
            }, 600);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 摘掉监听，避免 Activity 不在前台时还被回调
        InstallResultReceiver.clearListener(installListener);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        unregisterNetCallback();
        // 注意：服务正在运行时不再主动停服或释放热点，
        // 只摘除 Activity 的日志监听（避免内存泄漏）；
        // 真正的停服由用户点「停止服务」或 TransferService 被系统销毁时统一收尾。
        if (server != null) {
            server.setListener(null);
        }
        SimpleHttpServer cur = TransferService.getServer();
        if (cur == null || !cur.isRunning()) {
            TransferService.stopAll();
            stopForegroundShell();
        }
        wifiDirect = null;
        // 注销 PACKAGE_ADDED 监听
        if (installReceiverRegistered) {
            try {
                unregisterReceiver(pkgAddedReceiver);
            } catch (Throwable ignored) {
            }
            installReceiverRegistered = false;
        }
        InstallResultReceiver.clearListener(installListener);
        installTimeoutTask = null;
    }

    /**
     * 处理 PackageInstaller 的回传结果。
     *
     * 三种情况：
     *   PENDING_USER_ACTION → 界面马上要弹确认框，状态保持「安装中」
     *   SUCCESS             → 会话提交成功，但仍要等 PACKAGE_ADDED 才算装完
     *   其它                 → 失败，立即解锁并提示原因
     */
    private final InstallResultReceiver.Listener installListener =
            new InstallResultReceiver.Listener() {
        @Override
        public void onInstallResult(int status, String message, int sessionId) {
            // 过滤不属于本次任务的回传
            int expected = currentSessionId;
            if (sessionId >= 0 && expected >= 0 && sessionId != expected) {
                Log.i("LynkMgr", "忽略非本次会话的回传 session=" + sessionId
                        + " 期望=" + expected);
                return;
            }
            if (status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // 确认框即将弹出，保持「安装中」不要解锁
                log("系统请求确认，正在自动点击安装…");
                return;
            }
            if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                // 会话成功但还没装完，继续等 PACKAGE_ADDED
                log("系统已接受安装请求，等待实际安装完成…");
                return;
            }
            // 其它都是失败，直接解锁
            String hint;
            switch (status) {
                case android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED:
                    hint = "安装被中止";
                    break;
                case android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED:
                    hint = "被系统拦截（可能缺授权）";
                    break;
                case android.content.pm.PackageInstaller.STATUS_FAILURE_CONFLICT:
                    hint = "与已安装版本冲突，需先卸载旧版";
                    break;
                case android.content.pm.PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                    hint = "与当前系统不兼容";
                    break;
                case android.content.pm.PackageInstaller.STATUS_FAILURE_INVALID:
                    hint = "APK 无效或已损坏";
                    break;
                case android.content.pm.PackageInstaller.STATUS_FAILURE_STORAGE:
                    hint = "存储空间不足";
                    break;
                default:
                    hint = "安装失败（" + status + "）";
                    break;
            }
            clearInstallState(hint + (message == null || message.isEmpty()
                    ? "" : "：" + message));
        }
    };

    /** 拉起前台 Service，把进程优先级钉住，避免后台被回收导致上传卡死。 */
    private void startForegroundShell() {
        try {
            Intent i = new Intent(this, TransferService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
            android.util.Log.i("LynkMgr", "前台服务已启动");
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "前台服务启动失败", t);
        }
    }

    private void stopForegroundShell() {
        try {
            stopService(new Intent(this, TransferService.class));
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 服务 ----------------

    private final Runnable refreshRecordsTask = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()) {
                refreshAll();
            }
        }
    };

    private final SimpleHttpServer.Listener serverListener = new SimpleHttpServer.Listener() {
        @Override
        public void onEvent(final String msg) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    log(msg);
                    if (msg != null && msg.startsWith("收到 ")) {
                        ui.removeCallbacks(refreshRecordsTask);
                        ui.postDelayed(refreshRecordsTask, 400);
                    }
                }
            });
        }
    };

    private void attachRunningServer() {
        if (server == null || !server.isRunning()) {
            return;
        }
        server.setListener(serverListener);
        WifiDirect wd = ensureWifiDirect();
        if (wd != null && wd.isHotspotActive()) {
            hotSsid = wd.getHotSsid();
            hotPass = wd.getHotPass();
            showWifiQr();
        }
        List<String[]> cands = listLocalIps();
        String ip = cands.isEmpty() ? null : cands.get(0)[1];
        if (ip != null) {
            String url = "http://" + ip + ":" + server.getPort();
            urlView.setText(url);
            qrView.setImageBitmap(QrUtil.make(url, Math.min(720, dp(220))));
            showCandidates(server.getPort(), cands);
        }
        statusView.setText(hotSsid != null
                ? "运行中 · 手机①扫码连热点（若弹无网络选「继续使用无线局域网」）→ ②扫码上传"
                : "运行中 · 手机连同一个 WiFi 后访问上面的地址");
        statusView.setTextColor(OK);
        if (qrHttpCaption != null) {
            qrHttpCaption.setVisibility(View.VISIBLE);
            qrHttpCaption.setText("② 扫码上传");
        }
        startBtn.setText("停止服务");
        startBtn.setBackground(box(WARN, 12));
    }

    private void startServer() {
        SimpleHttpServer cur = TransferService.getServer();
        if (cur != null && cur.isRunning()) {
            server = cur;
            attachRunningServer();
            return;
        }
        // 不再因为「没检测到 WiFi 地址」就拒绝启动。
        // 实测这台车机：WiFi 断开后 wlan0 没有 IP，但用户以为一直连着，
        // 弹「先打开 WiFi」只会让人困惑。改为：能启动就启动（绑通配地址），
        // 地址栏如实显示当前可用的地址或明确的不可达提示。
        List<String[]> cands = listLocalIps();
        String ip = cands.isEmpty() ? null : cands.get(0)[1];
        if (ip == null) {
            // 没有可用局域网地址：直接开热点，屏幕上出 WiFi 二维码。
            // 手机扫码连上 -> 车机拿到 IP -> 自动启动服务并换成上传二维码。
            // 不需要用户理解网络概念，也不用先弹一堆选项。
            log("当前无局域网地址，自动开启热点");
            startCarHotspot();
            return;
        }
        try {
            server = TransferService.startServer(uploadDir, exportDir, serverListener);
        } catch (Throwable t) {
            server = null;
            toast("启动失败：" + t.getMessage());
            log("启动失败：" + t.getMessage());
            return;
        }
        String url = "http://" + ip + ":" + server.getPort();
        urlView.setText(url);
        statusView.setText(hotSsid != null
                ? "运行中 · 手机①扫码连热点（若弹无网络选「继续使用无线局域网」）→ ②扫码上传"
                : "运行中 · 手机连同一个 WiFi 后访问上面的地址");
        statusView.setTextColor(OK);
        qrView.setImageBitmap(QrUtil.make(url, Math.min(720, dp(220))));
        if (qrHttpCaption != null) {
            qrHttpCaption.setVisibility(View.VISIBLE);
            qrHttpCaption.setText("② 扫码上传");
        }
        startBtn.setText("停止服务");
        startBtn.setBackground(box(WARN, 12));
        log("服务地址：" + url);
        showCandidates(server.getPort(), cands);
        // 服务起来就把进程钉住：否则退到后台被系统回收后，
        // 手机上再点上传会一直卡在进度条（请求连不上）。
        startForegroundShell();
    }

    private void stopServer() {
        TransferService.stopAll();
        server = null;
        wifiDirect = null;
        hideWifiQr();
        statusView.setText("未启动");
        statusView.setTextColor(MUTED);
        urlView.setText("—");
        qrView.setImageDrawable(null);
        if (qrHttpCaption != null) {
            qrHttpCaption.setText("");
            qrHttpCaption.setVisibility(View.GONE);
        }
        if (candView != null) {
            candView.setVisibility(View.GONE);
        }
        startBtn.setText("启动服务");
        startBtn.setBackground(box(OK, 12));
        // 用户主动停止：连前台 Service 一起收掉
        stopForegroundShell();
        refreshWifiState();
        log("已停止服务并关闭热点");
    }

    /** 判断网卡是不是虚拟设备（virtio / vdevs）。 */
    private boolean isVirtualNic(String name) {
        try {
            String link = new java.io.File("/sys/class/net/" + name).getCanonicalPath();
            if (link.contains("virtio") || link.contains("vdevs")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 选一个手机能访问到的局域网地址。
     *
     * 实车教训：车机上有 eth1 = 192.168.8.2/24，那是 virtio 虚拟网卡
     * （/sys/devices/platform/vdevs/.../virtio18/net/eth1），对端 192.168.8.1
     * 的 MAC 是 AA:AA:AA:AA:AA:AA，手机根本路由不到。
     * 旧逻辑「eth 开头优先」正好选中它，导致地址栏显示一个永远打不开的 IP。
     *
     * 现在按网卡类型打分：
     *   wlan/ap/swlan/softap/wifi  → 100（真正的 WiFi，最可能是手机所在网段）
     *   eth                         → 50（有线，可能是真 LAN）
     *   其它                        → 10
     *   rmnet/ppp/ccmni/tun 等蜂窝 → 直接排除
     *   virtio 虚拟网卡            → 直接排除
     * 同时把全部候选记录下来给界面展示，避免只押一个地址。
     */
    private String localIp() {
        List<String[]> cands = listLocalIps();
        return cands.isEmpty() ? null : cands.get(0)[1];
    }

    /** @return 按优先级排序的 [网卡名, IP] 列表 */
    private List<String[]> listLocalIps() {
        List<String[]> scored = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                // 蜂窝 / 隧道 / 点对点链路一律跳过
                if (name.startsWith("rmnet") || name.startsWith("ppp")
                        || name.startsWith("ccmni") || name.startsWith("tun")
                        || name.startsWith("dummy") || name.startsWith("sit")) {
                    continue;
                }
                // 虚拟网卡（virtio）也要排除：
                // 车机上 eth1=192.168.8.2 就是 virtio18 虚拟链路，手机到不了。
                if (isVirtualNic(name)) {
                    continue;
                }
                int score;
                if (name.startsWith("wlan") || name.startsWith("ap")
                        || name.startsWith("swlan") || name.startsWith("softap")
                        || name.startsWith("wifi")) {
                    score = 100;
                } else if (name.startsWith("eth")) {
                    score = 50;
                } else {
                    score = 10;
                }
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    if (!addr.isSiteLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null) {
                        continue;
                    }
                    scored.add(new String[]{name, ip, String.valueOf(score)});
                }
            }
        } catch (Throwable ignored) {
        }
        scored.sort(new java.util.Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                return Integer.parseInt(b[2]) - Integer.parseInt(a[2]);
            }
        });
        // 去掉重复 IP
        List<String[]> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String[] c : scored) {
            if (seen.add(c[1])) {
                out.add(c);
            }
        }
        android.util.Log.i("LynkMgr", "localIps=" + describeIps(out));
        return out;
    }

    private String describeIps(List<String[]> list) {
        StringBuilder sb = new StringBuilder();
        for (String[] c : list) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(c[0]).append('=').append(c[1]);
        }
        return sb.length() == 0 ? "(无)" : sb.toString();
    }

    /**
     * 监听网络变化：车机连上热点、或打开热点后，地址会自动变。
     * 服务在跑的时候把新地址刷到界面上，免得用户看着一个过期地址打不开。
     */
    private void registerNetCallback() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            netCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    refreshAddrIfRunning();
                }

                @Override
                public void onLost(android.net.Network network) {
                    refreshAddrIfRunning();
                }

                @Override
                public void onLinkPropertiesChanged(android.net.Network network,
                                                    android.net.LinkProperties lp) {
                    refreshAddrIfRunning();
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Throwable t) {
            log("网络监听注册失败：" + t.getMessage());
        }
    }

    private void unregisterNetCallback() {
        if (netCallback == null) {
            return;
        }
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.unregisterNetworkCallback(netCallback);
            }
        } catch (Throwable ignored) {
        }
        netCallback = null;
    }

    /** 服务在跑时，按当前网卡重算地址并刷新界面。 */
    private void refreshAddrIfRunning() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (server == null || !server.isRunning()) {
                    return;
                }
                List<String[]> cands = listLocalIps();
                String ip = cands.isEmpty() ? null : cands.get(0)[1];
                if (ip == null) {
                    // 网卡还没拿到地址，稍后再试
                    ui.postDelayed(this, 1500);
                    return;
                }
                String url = "http://" + ip + ":" + server.getPort();
                if (!url.equals(urlView.getText().toString())) {
                    urlView.setText(url);
                    qrView.setImageBitmap(QrUtil.make(url, Math.min(720, dp(220))));
                    log("地址已更新：" + url);
                    showCandidates(server.getPort(), cands);
                }
            }
        });
    }

    /** Wi-Fi 是否处于可用状态（连上 AP 或开了热点）。 */
    private boolean wifiUsable(List<String[]> cands) {
        for (String[] c : cands) {
            String name = c[0];
            if (name.startsWith("wlan") || name.startsWith("ap")
                    || name.startsWith("swlan") || name.startsWith("softap")
                    || name.startsWith("wifi")) {
                return true;
            }
        }
        return false;
    }

    /** 跳到车机的 WiFi 设置页。不同 ROM 的入口不一样，逐个试。 */
    private void openWifiSettings() {
        String[] candidates = {
                "com.geely.settings/com.geely.settings.GlySettingsActivity",
                "com.android.settings/.Settings$WifiSettingsActivity",
                "com.android.settings/.wifi.WifiSettings",
        };
        for (String c : candidates) {
            try {
                android.content.ComponentName cn = android.content.ComponentName.unflattenFromString(c);
                Intent i = new Intent();
                i.setComponent(cn);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            toast("打不开设置，请手动进车机设置里的 WiFi");
        }
    }

    /**
     * 把所有候选地址都列出来。
     *
     * 车机上常有多个私有网段（4G 模块、车厂内部网），只有一个手机能访问。
     * 只显示一个地址时用户没法判断，全列出来逐个试最快。
     */
    private void showCandidates(int port, List<String[]> cands) {
        if (candView == null) {
            return;
        }
        if (cands.size() <= 1) {
            candView.setVisibility(View.GONE);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("其它候选地址（打不开就换一个试）：\n");
        for (String[] c : cands) {
            sb.append("· ").append(c[0]).append("  http://").append(c[1])
                    .append(':').append(port).append('\n');
        }
        if (!wifiUsable(cands)) {
            sb.append("\n当前 Wi-Fi 未连接，上车手机只有连到车机同一网络才能访问。");
        }
        candView.setText(sb.toString());
        candView.setVisibility(View.VISIBLE);
    }

    // ---------------- 界面 ----------------

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private GradientDrawable box(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(null, Typeface.BOLD);
        }
        return t;
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 标题行：返回 + 标题，返回固定在左上角，避免只能靠系统手势退出
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        Button backBtn = new Button(this);
        backBtn.setAllCaps(false);
        backBtn.setText("← 返回");
        backBtn.setTextSize(14);
        backBtn.setTextColor(TEXT);
        backBtn.setMinWidth(0);
        backBtn.setMinimumWidth(0);
        backBtn.setMinHeight(0);
        backBtn.setMinimumHeight(0);
        backBtn.setIncludeFontPadding(false);
        backBtn.setPadding(dp(16), 0, dp(16), 0);
        backBtn.setBackground(box(LINE, 10));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        blp.rightMargin = dp(14);
        head.addView(backBtn, blp);
        backBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        head.addView(tv("传文件", 24, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(head);

        TextView sub = tv("手机扫码上传 APK 到车机；上传后点记录即可安装，记录可随时删除",
                13, MUTED, false);
        sub.setPadding(0, dp(10), 0, dp(14));
        root.addView(sub);

        // 安装权限自检条：默认隐藏，权限被系统设成 deny 时显示成红色。
        // 为什么需要：车机 PackageInstaller 有厂商改过的来源校验，
        // 用户在弹窗上点一次「取消」就会把 REQUEST_INSTALL_PACKAGES 写成 deny，
        // 之后所有安装都静默失败，界面只显示"已提交安装"，看不出原因。
        permBar = tv("", 13, 0xFFFFFFFF, true);
        permBar.setPadding(dp(16), dp(12), dp(16), dp(12));
        permBar.setBackground(box(0xFFE05B5B, 12));
        permBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pblp.bottomMargin = dp(12);
        root.addView(permBar, pblp);
        permBar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPermFixDialog();
            }
        });

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(box(CARD, 14));
        int cp = dp(18);
        card.setPadding(cp, cp, cp, cp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(14);
        root.addView(card, clp);

        statusView = tv("未启动", 14, MUTED, true);
        card.addView(statusView);

        // 两个二维码并排：
        //   ① WiFi 码——手机相机扫它直接连上热点，不用手输密码
        //   ② 上传码——连上热点后扫它打开上传页
        LinearLayout qrRow = new LinearLayout(this);
        qrRow.setOrientation(LinearLayout.HORIZONTAL);
        // TOP 对齐：两列说明文字行数不同时，二维码仍在同一水平线上
        qrRow.setGravity(Gravity.TOP);
        // 宽度用 WRAP_CONTENT，靠 card 的 CENTER_HORIZONTAL 整体居中，
        // 两个码才不会分别贴到卡片左右两端
        LinearLayout.LayoutParams qrRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrRowLp.topMargin = dp(12);
        qrRowLp.bottomMargin = dp(12);
        card.addView(qrRow, qrRowLp);

        qrWifiView = new ImageView(this);
        qrWifiView.setVisibility(View.GONE);
        LinearLayout wifiCol = new LinearLayout(this);
        wifiCol.setOrientation(LinearLayout.VERTICAL);
        wifiCol.setGravity(Gravity.CENTER_HORIZONTAL);
        // 两列固定同宽，间距一致；二维码尺寸固定，说明文字最少两行，
        // 这样左右两列的二维码必然在同一水平线上。
        LinearLayout.LayoutParams wcolLp = new LinearLayout.LayoutParams(
                dp(240), ViewGroup.LayoutParams.WRAP_CONTENT);
        wcolLp.rightMargin = dp(20);
        qrRow.addView(wifiCol, wcolLp);
        wifiCol.addView(qrWifiView, new LinearLayout.LayoutParams(dp(220), dp(220)));
        qrWifiCaption = tv("① 扫码连热点", 12, MUTED, false);
        qrWifiCaption.setGravity(Gravity.CENTER);
        qrWifiCaption.setPadding(0, dp(8), 0, 0);
        qrWifiCaption.setMinLines(2);
        qrWifiCaption.setVisibility(View.GONE);
        wifiCol.addView(qrWifiCaption);

        qrView = new ImageView(this);
        LinearLayout httpCol = new LinearLayout(this);
        httpCol.setOrientation(LinearLayout.VERTICAL);
        httpCol.setGravity(Gravity.CENTER_HORIZONTAL);
        qrRow.addView(httpCol, new LinearLayout.LayoutParams(
                dp(240), ViewGroup.LayoutParams.WRAP_CONTENT));
        httpCol.addView(qrView, new LinearLayout.LayoutParams(dp(220), dp(220)));
        qrHttpCaption = tv("② 扫码上传", 12, MUTED, false);
        qrHttpCaption.setGravity(Gravity.CENTER);
        qrHttpCaption.setPadding(0, dp(8), 0, 0);
        qrHttpCaption.setMinLines(2);
        qrHttpCaption.setVisibility(View.GONE);
        httpCol.addView(qrHttpCaption);

        urlView = tv("—", 15, OK, true);
        urlView.setTextIsSelectable(true);
        urlView.setGravity(Gravity.CENTER);
        card.addView(urlView);

        TextView hint = tv("上传直接打开上面的地址 · 下载在地址后加 /dl", 12, MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, 0);
        card.addView(hint);

        // 多网段候选：车机上常有 4G 模块内部网段，只有一个手机能访问，
        // 只给一个地址用户没法判断，全部列出来逐个试最快。
        candView = tv("", 12, MUTED, false);
        candView.setVisibility(View.GONE);
        candView.setPadding(0, dp(10), 0, 0);
        card.addView(candView);

        Button copyBtn = new Button(this);
        copyBtn.setAllCaps(false);
        copyBtn.setText("复制地址");
        copyBtn.setTextSize(14);
        copyBtn.setTextColor(TEXT);
        copyBtn.setBackground(box(LINE, 10));
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        cblp.topMargin = dp(10);
        card.addView(copyBtn, cblp);
        copyBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("url", urlView.getText().toString()));
                toast("已复制");
            }
        });

        startBtn = new Button(this);
        startBtn.setAllCaps(false);
        startBtn.setText("启动服务");
        startBtn.setTextSize(18);
        startBtn.setTextColor(0xFFFFFFFF);
        startBtn.setBackground(box(OK, 12));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
        slp.bottomMargin = dp(14);
        root.addView(startBtn, slp);
        startBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (server != null && server.isRunning()) {
                    stopServer();
                } else {
                    startServer();
                }
            }
        });

        // ---- 上传记录 ----
        LinearLayout recHead = new LinearLayout(this);
        recHead.setOrientation(LinearLayout.HORIZONTAL);
        recHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rhlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rhlp.bottomMargin = dp(2);
        root.addView(recHead, rhlp);

        TextView recTitle = tv("上传记录", 16, TEXT, true);
        recHead.addView(recTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        listSummary = tv("", 12, MUTED, false);
        recHead.addView(listSummary);

        TextView dir = tv(uploadDir == null ? "" : uploadDir.getAbsolutePath(), 11, 0xFF6B7785, false);
        dir.setTextIsSelectable(true);
        dir.setPadding(0, dp(2), 0, dp(8));
        root.addView(dir);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 导出的 APK ----
        LinearLayout expHead = new LinearLayout(this);
        expHead.setOrientation(LinearLayout.HORIZONTAL);
        expHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ehlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ehlp.topMargin = dp(18);
        ehlp.bottomMargin = dp(2);
        root.addView(expHead, ehlp);

        TextView expTitle = tv("导出的 APK", 16, TEXT, true);
        expHead.addView(expTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        exportSummary = tv("", 12, MUTED, false);
        expHead.addView(exportSummary);

        TextView expHint = tv("启动服务后，在浏览器打开地址 + /dl 即可下载到电脑或手机", 11, 0xFF6B7785, false);
        expHint.setPadding(0, dp(2), 0, dp(8));
        root.addView(expHint);

        exportBox = new LinearLayout(this);
        exportBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(exportBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        logView = tv("", 12, 0xFFA8B4C0, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setBackground(box(0xFF0C1014, 10));
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(logView);

        return sv;
    }

    private void log(String msg) {
        // 同时写 logcat：现场排障时 adb 能直接看到，不用盯着车机屏幕滚动
        android.util.Log.i("LynkMgr", msg);
        if (logView != null) {
            logView.append("· " + msg + "\n");
        }
    }

    // ---------------- 安装权限自检 ----------------

    /**
     * 检查 REQUEST_INSTALL_PACKAGES 是否仍然放行，并刷新顶部提示条。
     *
     * 三种状态：
     *   放行        → 隐藏提示条
     *   deny/ignored → 红色提示条，点开给修复命令
     *   未知        → 隐藏（不去打扰）
     */
    private void refreshPermBar() {
        refreshPermBar(false);
    }

    private void refreshPermBar(final boolean preEnableAccessibility) {
        if (permBar == null) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String mode = readInstallOpMode();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed() || permBar == null) {
                            return;
                        }
                        if ("deny".equals(mode) || "ignored".equals(mode)) {
                            permBar.setVisibility(View.VISIBLE);
                            permBar.setText("⚠ 安装权限已被关闭（" + mode
                                    + "），点这里查看修复方法");
                            permBar.setBackground(box(0xFFE05B5B, 12));
                        } else {
                            permBar.setVisibility(View.GONE);
                            if (preEnableAccessibility
                                    && ("allow".equals(mode) || "default".equals(mode))) {
                                // 提前启用无障碍助手（未武装），让点安装时能立刻代点
                                ui.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing() || isDestroyed()) {
                                            return;
                                        }
                                        new Thread(new Runnable() {
                                            @Override
                                            public void run() {
                                                enableInstallClickService(false);
                                                android.util.Log.i("LynkMgr",
                                                        "无障碍助手已预启用（未武装）");
                                            }
                                        }).start();
                                    }
                                }, 500);
                            }
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * 判断安装权限是否被关掉。
     *
     * 不能用 `cmd appops get`：那是 shell 命令，普通应用调用拿不到结果
     * （实测返回空，导致红条永不出现）。
     * 改用 AppOpsManager.checkOpNoThrow —— 这是给应用读自己 appops 状态的正式 API，
     * 不需要任何权限。
     */
    private String readInstallOpMode() {
        try {
            android.app.AppOpsManager aom =
                    (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) {
                return "unknown";
            }
            // compileSdk 36 上公开的只有字符串版 checkOpNoThrow(
            // String op, int uid, String packageName)。用 op 名字查即可，
            // 不需要知道 op code。
            int mode = aom.checkOpNoThrow(
                    "android:request_install_packages",
                    android.os.Process.myUid(), getPackageName());
            switch (mode) {
                case android.app.AppOpsManager.MODE_ALLOWED:
                    return "allow";
                case android.app.AppOpsManager.MODE_IGNORED:
                    return "ignored";
                case android.app.AppOpsManager.MODE_ERRORED:
                    return "deny";
                default:
                    return "default";
            }
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "读 appops 失败", t);
            return "unknown";
        }
    }

    /** 展示修复命令，可一键复制。 */
    private void showPermFixDialog() {
        String pkg = getPackageName();
        String cmd = "adb shell appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow";
        showCmdQrDialog("安装权限被关闭",
                "系统把「安装未知应用」关掉了，所以点记录只会显示"
                        + "「已提交安装」但没有后续。\n\n"
                        + "这通常是因为之前在安装弹窗上点了「取消」或「设置」。"
                        + "在电脑上执行下面这条命令即可恢复。",
                new String[]{cmd},
                "执行后不用重装，回到本页点记录即可安装。重启车机也不会失效。");
    }

    // ---------------- 安装状态 ----------------

    /**
     * 标记开始安装：列表项显示「安装中…」，禁用点击与删除。
     *
     * 必须放在 installApk 的最前面同步调用，让用户点下去立刻看到反应。
     */
    private void markInstalling(final String name) {
        installingName = name;
        ui.post(new Runnable() {
            @Override
            public void run() {
                refreshAll();
                toast("开始安装：" + name);
            }
        });
        // 保护：90 秒后无论有没有回传都解锁，避免界面永久卡在"安装中"
        if (installTimeoutTask != null) {
            ui.removeCallbacks(installTimeoutTask);
        }
        installTimeoutTask = new Runnable() {
            @Override
            public void run() {
                if (installingName != null && installingName.equals(name)) {
                    Log.w("LynkMgr", "安装状态超时未回传，强制解锁");
                    clearInstallState("安装状态未知，请检查应用是否已装上");
                }
            }
        };
        ui.postDelayed(installTimeoutTask, 90_000);
    }

    /**
     * 结束安装状态：清空标记、刷新列表、取消超时计时器。
     */
    private void clearInstallState(final String message) {
        installingName = null;
        currentSessionId = -1;
        if (installTimeoutTask != null) {
            ui.removeCallbacks(installTimeoutTask);
            installTimeoutTask = null;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                refreshAll();
                if (message != null && !message.isEmpty()) {
                    log(message);
                    toast(message);
                }
            }
        });
    }

    /** 直接扫描目录，文件在即在记录在，无需额外持久化。 */
    private void refreshAll() {
        refreshSection(listBox, listSummary, uploadDir, "还没有上传记录");
        refreshSection(exportBox, exportSummary, exportDir, "还没有导出的文件");
    }

    private void refreshSection(LinearLayout box, TextView summary, File folder, String emptyText) {
        if (box == null) {
            return;
        }
        box.removeAllViews();
        List<File> files = listFiles(folder);

        long total = 0;
        for (File f : files) {
            total += f.length();
        }
        if (summary != null) {
            summary.setText(files.isEmpty() ? "" : files.size() + " 个 · " + FileEntry.sizeText(total));
        }

        if (files.isEmpty()) {
            TextView empty = tv(emptyText, 13, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(26), 0, dp(26));
            box.addView(empty);
            return;
        }
        for (File f : files) {
            box.addView(recordRow(f));
        }
    }

    private List<File> listFiles(File folder) {
        List<File> files = new ArrayList<>();
        File[] fs = folder == null ? null : folder.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && !f.getName().startsWith(".")) {
                    files.add(f);
                }
            }
        }
        files.sort(new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return files;
    }

    private View recordRow(final File f) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(box(CARD, 12));
        int p = dp(14);
        row.setPadding(p, dp(12), p, dp(12));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = tv(f.getName(), 14, TEXT, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        col.addView(name);

        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        final boolean isApk = f.getName().toLowerCase(Locale.US).endsWith(".apk");
        // 这个文件是否正在安装
        final boolean isInstalling = installingName != null && installingName.equals(f.getName());

        String metaText;
        int metaColor;
        if (isInstalling) {
            metaText = "安装中…  请稍候，系统正在处理";
            metaColor = WARN;
        } else {
            metaText = FileEntry.sizeText(f.length()) + " · " + fmt.format(new Date(f.lastModified()))
                    + (isApk ? " · 点击安装" : "");
            metaColor = isApk ? OK : MUTED;
        }
        TextView meta = tv(metaText, 11, metaColor, isInstalling);
        meta.setPadding(0, dp(3), 0, 0);
        col.addView(meta);

        Button del = new Button(this);
        del.setAllCaps(false);
        del.setText("删除");
        del.setTextSize(13);
        del.setTextColor(0xFFE86C6C);
        del.setMinWidth(0);
        del.setMinimumWidth(0);
        del.setPadding(dp(14), 0, dp(14), 0);
        del.setBackground(box(LINE, 9));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        dlp.leftMargin = dp(12);
        row.addView(del, dlp);
        if (isInstalling) {
            // 安装中禁止删除：文件正在被系统读取，删了会让安装失败
            del.setEnabled(false);
            del.setAlpha(0.35f);
            del.setText("安装中");
            del.setTextColor(WARN);
        } else {
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmDelete(f);
                }
            });
        }

        // 整行点击即安装（仅 APK）。删除按钮自己消费点击，不会误触。
        if (isApk && !isInstalling) {
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    installApk(f);
                }
            });
        } else if (isInstalling) {
            // 安装中整行不可点，避免重复触发
            row.setClickable(false);
            row.setAlpha(0.85f);
        }
        return row;
    }

    /** 点记录直接拉起系统安装器。 */
    private void installApk(final File f) {
        if (!f.getName().toLowerCase(Locale.US).endsWith(".apk")) {
            toast("只能安装 .apk 文件");
            return;
        }
        // 防止重复点击：已有任务在跑就忽略
        if (installingName != null) {
            toast("正在安装 " + installingName + "，请稍候");
            return;
        }
        // 立刻标记，让用户点下去就看到「安装中…」，而不是十几秒空白
        markInstalling(f.getName());
        // 先在后台线程查真实 appops 状态，避免在主线程跑命令卡界面。
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String mode = readInstallOpMode();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if ("deny".equals(mode) || "ignored".equals(mode)) {
                            // 权限被拒，清掉安装中状态，否则列表永远卡在「安装中」
                            clearInstallState(null);
                            refreshPermBar();
                            showPermFixDialog();
                            return;
                        }
                        // 主路径用 PackageInstaller 会话（MODE_FULL_INSTALL）。
                        //
                        // 为什么不用 ACTION_VIEW + content://：
                        // 实测这台车机的 InstallStart 会把 file:// 判成 staged 安装，
                        // 走 DeleteStagedFileOnResult → 最终 InstallFailed「未安装应用。」，
                        // 而同一个 APK 用 pm install 是 Success，说明 APK 没问题，
                        // 是 ROM 的 staged 分支装不上。
                        // 会话机制不经过 InstallStart，能正常装；
                        // 确认界面上的「安装」按钮由无障碍助手代点。
                        installBySession(f);
                    }
                });
            }
        }).start();
    }

    /**
     * 安装前先查一次权限。
     *
     * 已经碰到过实例：用户在 PackageInstaller 弹窗上点了取消，
     * 系统把 REQUEST_INSTALL_PACKAGES 写成 deny，
     * 之后点记录只显示「已提交安装」但没有任何后续，且不再弹窗。
     * 这里提前拦住，直接把原因和修复命令摆出来。
     */
    private boolean ensureInstallAllowed() {
        String mode = readInstallOpMode();
        if ("deny".equals(mode) || "ignored".equals(mode)) {
            refreshPermBar();
            showPermFixDialog();
            return false;
        }
        return true;
    }

    /**
     * 授权缺失时的提示（两条命令都缺）。
     *
     * 不弹「去设置」——车机上那个页面不存在，点了只会 Toast「打不开设置页」，
     * 用户白折腾。也不提供「复制命令」按钮和二维码：
     *   · 车机上复制了没有终端可以粘贴
     *   · 二维码那套（手机扫码 → 发给电脑）已被 LynkAdbTool 的一键授权取代
     */
    private void showInstallPermHelp() {
        String pkg = getPackageName();
        String cmdA = "adb shell appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow";
        String cmdB = "adb shell pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS";
        showCmdQrDialog("首次使用：两条授权命令",
                "系统还没允许本应用安装 APK，也缺少写系统设置的权限。\n"
                        + "这台车机的原厂设置里没有「安装未知应用」这一页，"
                        + "只能在电脑上执行一次下面的命令。",
                new String[]{cmdA, cmdB},
                "两条都要执行。执行完回来自动恢复，重启车机也不会失效。");
    }

    /**
     * 通用「授权命令」弹窗。
     *
     * 设计要点：
     *   · 不放二维码 —— LynkAdbTool 已有一键授权按钮，扫码再去电脑粘贴这一步多余。
     *   · 不提供复制按钮 —— 车机上复制无法粘贴执行，只会误导。
     *   · 命令按条展示，方便人眼核对包名与权限名，也可手动选中复制到任意终端。
     *
     * @param lines 逐条展示的命令（1 条或 2 条）
     */
    private void showCmdQrDialog(String title, String intro,
                                 String[] lines, String tail) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(10), dp(20), dp(6));

        TextView introTv = tv(intro, 12, TEXT, false);
        introTv.setLineSpacing(dp(3), 1f);
        content.addView(introTv);

        // 首选：ADB 工具一键授权。扫码那一套已经多余了，不再提供二维码。
        TextView recommended = tv(
                "推荐：用 LynkAdbTool 的「⚡ 一键授权 " + getString(R.string.app_name)
                        + "」按钮，点一下就好。",
                12, OK, false);
        recommended.setPadding(0, dp(10), 0, dp(6));
        recommended.setLineSpacing(dp(3), 1f);
        content.addView(recommended);

        TextView steps = tv("也可以手动执行下面的命令：\n"
                + "① 车机连电脑，车机上弹「允许 USB 调试」→ 点允许\n"
                + "② 把命令粘到对应终端执行\n"
                + "③ 回到本页点「重新检测」", 12, MUTED, false);
        steps.setPadding(0, dp(4), 0, dp(4));
        steps.setLineSpacing(dp(3), 1f);
        content.addView(steps);

        // 逐条命令展示（便于核对，不可点复制）
        for (int i = 0; i < lines.length; i++) {
            if (lines.length > 1) {
                TextView label = tv("命令 " + (i + 1), 11, WARN, true);
                label.setPadding(0, dp(8), 0, dp(4));
                content.addView(label);
            }
            TextView code = tv(lines[i], 11, 0xFF9BE08A, false);
            code.setTypeface(android.graphics.Typeface.MONOSPACE);
            code.setTextIsSelectable(true);
            code.setBackground(box(0xFF0C1014, 8));
            int p = dp(10);
            code.setPadding(p, dp(9), p, dp(9));
            code.setLineSpacing(dp(3), 1f);
            content.addView(code);
        }

        if (tail != null && !tail.isEmpty()) {
            TextView tailTv = tv(tail, 11, MUTED, false);
            tailTv.setPadding(0, dp(10), 0, dp(4));
            tailTv.setLineSpacing(dp(2), 1f);
            content.addView(tailTv);
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("重新检测", (d, w) -> refreshPermBar())
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 用 PackageInstaller 会话安装。
     *
     * 为什么不用 ACTION_VIEW + content:// ：
     * 这台车机的 PackageInstaller 虽然存在（/system/priv-app/PackageInstaller），
     * 但实测 query-activities 查不到任何处理 apk 的 VIEW 入口，
     * startActivity 会直接 "unable to resolve Intent"。
     * PackageInstaller 会话是 API 21+ 的正规通道，直接与系统安装器对话，
     * 不依赖 Intent 解析，也不受 file:// 限制。
     *
     * 失败时回退到 ACTION_VIEW，两条路都走到才算真失败。
     */
    private void installBySession(final File f) {
        toast("正在准备安装…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 正常情况下服务已由 onResume 预启用，这里通常立刻 ready。
                // 若是 force-stop 后首次进入，服务可能还在重绑，给足 12 秒。
                enableInstallClickService();
                for (int i = 0; i < 40 && !InstallClickService.isReady(); i++) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignored) {
                    }
                    if (i == 8 || i == 20 || i == 32) {
                        // 再 toggle 一次，加大重新绑定的机会
                        enableInstallClickService();
                    }
                }
                if (InstallClickService.isReady()) {
                    android.util.Log.i("LynkMgr", "无障碍助手就绪");
                } else {
                    // 兜底：助手没就绪就坚决不提交会话。
                    // 否则会弹出确认框，而 ROM 的「安装」按钮被防点击劫持过滤，
                    // 用户手指点不动，只能干等到超时被判取消——非常困惑。
                    // 改为明确失败 + 可重试。
                    android.util.Log.w("LynkMgr", "无障碍助手未就绪，取消本次提交");
                    clearInstallState(null);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            toast("安装助手正在启动，请等两秒后重新点一次记录");
                            log("安装助手未就绪，请重新点击");
                        }
                    });
                    return;
                }
                String err = null;
                int sessionId = -1;
                android.content.pm.PackageInstaller.Session session = null;
                try {
                    android.content.pm.PackageInstaller pi =
                            getPackageManager().getPackageInstaller();
                    android.content.pm.PackageInstaller.SessionParams params =
                            new android.content.pm.PackageInstaller.SessionParams(
                                    android.content.pm.PackageInstaller.SessionParams
                                            .MODE_FULL_INSTALL);
                    params.setAppPackageName(null);
                    sessionId = pi.createSession(params);
                    session = pi.openSession(sessionId);

                    java.io.InputStream in = new java.io.FileInputStream(f);
                    java.io.OutputStream out = session.openWrite("base.apk", 0, f.length());
                    try {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        long total = 0;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            total += n;
                        }
                        session.fsync(out);
                        android.util.Log.i("LynkMgr", "会话写入完成 " + total + " B");
                    } finally {
                        try {
                            in.close();
                        } catch (Throwable ignored) {
                        }
                        try {
                            out.close();
                        } catch (Throwable ignored) {
                        }
                    }

                    // commit 需要一个 PendingIntent 接收结果
                    Intent cb = new Intent(LanTransferActivity.this, InstallResultReceiver.class);
                    cb.setAction(InstallResultReceiver.ACTION_INSTALL_RESULT);
                    int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                            ? android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_MUTABLE
                            : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
                    android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(
                            LanTransferActivity.this, sessionId, cb, flags);
                    // 记下本次会话 id，Receiver 用它过滤不属于本次的回传
                    currentSessionId = sessionId;
                    session.commit(pending.getIntentSender());
                    android.util.Log.i("LynkMgr", "会话已提交 id=" + sessionId);
                } catch (Throwable t) {
                    err = t.getClass().getSimpleName() + ": " + t.getMessage();
                    android.util.Log.w("LynkMgr", "会话安装失败", t);
                    if (sessionId >= 0) {
                        try {
                            getPackageManager().getPackageInstaller()
                                    .abandonSession(sessionId);
                        } catch (Throwable ignored) {
                        }
                    }
                } finally {
                    if (session != null) {
                        try {
                            session.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                final String e = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e == null) {
                            // 会话提交成功，但应用还没装上。
                            // 状态保持「安装中」，等 PACKAGE_ADDED 才算完成。
                            log("已提交系统安装：" + f.getName() + "（等待系统处理）");
                        } else {
                            // 会话失败时不再回头调 installByIntent，
                            // 否则两条路互相兜底会无限递归。
                            log("会话安装失败：" + e);
                            clearInstallState("安装启动失败：" + e);
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * 启用并武装无障碍安装助手。
     *
     * 必须自己写 Settings.Secure：这台车机的无障碍设置页同样是
     * com.android.car.frameworkpackagestubs 的空壳，用户无处勾选。
     * 本应用持有 WRITE_SECURE_SETTINGS（adb 授过），可直接写入启用列表。
     * 写入时保留已有服务，不覆盖车机自带的百度语音助手等。
     */
    private void enableInstallClickService() {
        enableInstallClickService(true);
    }

    /**
     * @param arm true=同时武装（准备代点）；false=只确保服务启用（预启用用）
     */
    private void enableInstallClickService(boolean arm) {
        final String me = getPackageName() + "/" + InstallClickService.class.getName();
        try {
            android.content.ContentResolver cr = getContentResolver();
            String cur = android.provider.Settings.Secure.getString(cr,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) {
                cur = "";
            }
            boolean present = cur.contains(me);
            String merged;
            if (present) {
                merged = cur;
            } else {
                merged = cur.isEmpty() ? me : cur + ":" + me;
            }
            // 关键：应用被 force-stop / 被系统回收后，无障碍服务会掉线，
            // 而 AccessibilityManagerService 只在值真正变化时才重新评估绑定。
            // 直接重写相同值不生效（实测无效），所以先摘掉、再挂回，制造一次真实变化。
            if (present) {
                String without = removeService(cur, me);
                android.provider.Settings.Secure.putString(cr,
                        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without);
            }
            android.provider.Settings.Secure.putString(cr,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged);
            android.provider.Settings.Secure.putString(cr,
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, "1");
            android.util.Log.i("LynkMgr", present
                    ? "无障碍服务已重挂（摘除再挂回以触发重绑）"
                    : "已启用安装助手无障碍服务");
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "启用无障碍失败", t);
        }
        if (arm) {
            // 武装：服务和本 Activity 在同一进程，直接用静态标志，避免广播时序问题
            // （实测广播会在服务绑定完成之前发出，服务收不到）
            InstallClickService.trigger();
        }
    }

    /** 从冒号分隔的服务列表里去掉指定项。 */
    private static String removeService(String list, String target) {
        StringBuilder sb = new StringBuilder();
        for (String s : list.split(":")) {
            if (s == null || s.isEmpty() || s.equals(target)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(s);
        }
        return sb.toString();
    }

    private void confirmDelete(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("删除上传记录")
                .setMessage(f.getName() + "\n\n删除上传记录的同时删除本地文件。")
                .setPositiveButton("删除", (d, w) -> {
                    boolean ok = f.delete();
                    toast(ok ? "已删除：" + f.getName() : "删除失败，文件可能被占用");
                    refreshAll();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
