package com.duan.lynkmanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 空接收器：切换它的 enabled 状态会触发一次 PACKAGE_CHANGED，
 * 让 OneOS 桌面重新读取应用商城 Provider 的 appInfo 表。
 */
public final class LauncherSyncDummy extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
    }
}
