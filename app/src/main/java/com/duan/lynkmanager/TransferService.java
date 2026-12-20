package com.duan.lynkmanager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.io.File;
import java.io.IOException;

/**
 * 传文件服务的前台壳与会话托管。
 *
 * 为什么需要它：SimpleHttpServer 与 WifiDirect 若只挂在 Activity 实例上，
 * 用户按返回暂离页面时热点会被销毁、ServerSocket 还会泄漏并占死端口；
 * 且应用退到后台后车机省电策略会杀进程，手机上传进度会卡死。
 * 这里把前台 Service 与 HTTP/热点的生命周期绑定到一起：
 * 用户切走时页面只摘除 UI 回调，服务与热点保持运行；
 * 点「停止服务」或服务本身被销毁时再统一收尾。
 */
public class TransferService extends Service {

    public static final String CHANNEL_ID = "lynk_transfer";
    public static final int NOTIF_ID = 0x4C4B;

    private static SimpleHttpServer sharedServer;
    private static WifiDirect sharedWifi;

    public static synchronized SimpleHttpServer getServer() {
        return sharedServer;
    }

    public static synchronized WifiDirect getOrCreateWifi(Context ctx) {
        if (sharedWifi == null && ctx != null) {
            sharedWifi = new WifiDirect(ctx.getApplicationContext());
        }
        return sharedWifi;
    }

    public static synchronized SimpleHttpServer startServer(
            File uploadDir, File exportDir, SimpleHttpServer.Listener listener) throws IOException {
        if (sharedServer != null && sharedServer.isRunning()) {
            sharedServer.setListener(listener);
            return sharedServer;
        }
        SimpleHttpServer s = new SimpleHttpServer(uploadDir, exportDir, listener);
        s.start();
        sharedServer = s;
        return s;
    }

    public static synchronized void stopAll() {
        if (sharedServer != null) {
            sharedServer.setListener(null);
            sharedServer.stop();
            sharedServer = null;
        }
        if (sharedWifi != null) {
            sharedWifi.release();
            sharedWifi = null;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification());
        // START_NOT_STICKY：若进程真被强杀，ServerSocket 已不复存在，
        // 不再空壳重启，避免通知栏显示「运行中」但端口已关。
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopAll();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "传文件服务",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("局域网传文件时保持后台运行");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, LanTransferActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("传文件服务运行中")
                .setContentText("手机可继续上传 APK")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
