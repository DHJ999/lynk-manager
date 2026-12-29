package com.duan.lynkmanager;

import android.app.Application;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用入口。两件事：
 *
 * 1. UI 密度放大放在 {@link BaseActivity} 里做，因为 Application 层改 Configuration
 *    不会传递给 Activity。
 * 2. 启动时把本应用登记进 OneOS 应用商城 Provider 的 appInfo 表，让桌面「我的应用」
 *    的第三方应用区能显示 车机管家（与 EasyDash / lynk-music 同一条路径）。
 *
 * OneOS 桌面「我的应用」= 已安装 ∩（桌面资产白名单 ∪ 应用商城 appInfo 表）。
 * 本应用不在桌面资产白名单里，但应用商城 Provider 的普通权限
 * com.geely.appstore.APPSTORE_PROVIDER 允许第三方应用写入自身条目；
 * 写入后桌面会使用 APK 自己的名称与图标显示在「第三方应用」分区。
 * 不依赖 root、系统签名，也不改 /system。
 */
public class LynkApp extends Application {
    private static final String TAG = "LynkManagerReg";
    private static final String AUTHORITY = "com.geely.appstore.AppstoreProvider";
    private static final Uri APP_INFO = Uri.parse("content://" + AUTHORITY + "/appInfo");
    private static final String PREFS = "geely_launcher_reg";
    private static final String KEY_REFRESHED_PKG = "refreshed_pkg";
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    @Override public void onCreate() {
        super.onCreate();
        if (!STARTED.compareAndSet(false, true)) return;
        final Context context = getApplicationContext();
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                registerToAppStore(context);
            }
        }, "lynk-manager-reg");
        thread.setDaemon(true);
        thread.start();
    }

    private static void registerToAppStore(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            if (pm.resolveContentProvider(AUTHORITY, 0) == null) {
                Log.i(TAG, "AppstoreProvider absent, skip");
                return;
            }
            String pkg = context.getPackageName();
            ContentResolver resolver = context.getContentResolver();
            boolean exists = false;
            Cursor cursor = null;
            try {
                cursor = resolver.query(APP_INFO, new String[]{"_id", "package_name"},
                        "package_name=?", new String[]{pkg}, null);
                exists = cursor != null && cursor.getCount() > 0;
            } finally {
                if (cursor != null) {
                    try {
                        cursor.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            boolean inserted = false;
            if (!exists) {
                inserted = resolver.insert(APP_INFO,
                        buildValues(pm, pkg, context.getString(R.string.app_name))) != null;
                Log.i(TAG, "register " + pkg + " inserted=" + inserted);
            } else {
                // 已有记录不回写：该 Provider 不支持 update（只会返回 0 行），
                // 桌面按 package_name 匹配后直接读 APK 的 android:label 显示名称。
                // 改名/换图标后重启一次桌面即可生效。
                Log.i(TAG, "register " + pkg + " exists");
            }

            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean refreshed = pkg.equals(prefs.getString(KEY_REFRESHED_PKG, null));
            if (inserted || (exists && !refreshed)) {
                try {
                    ComponentName dummy = new ComponentName(context, LauncherSyncDummy.class);
                    int next = pm.getComponentEnabledSetting(dummy)
                            == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
                    pm.setComponentEnabledSetting(dummy, next, PackageManager.DONT_KILL_APP);
                    prefs.edit().putString(KEY_REFRESHED_PKG, pkg).apply();
                    Log.i(TAG, "register refresh toggle=" + next);
                } catch (Throwable t) {
                    Log.w(TAG, "register refresh failed", t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "register failed", t);
        }
    }

    private static ContentValues buildValues(PackageManager pm, String pkg, String fallbackName) {
        String name = fallbackName; // 取不到 label 时的兜底（R.string.app_name）
        String versionName = "";
        long versionCode = 0;
        try {
            PackageInfo info = pm.getPackageInfo(pkg, 0);
            if (info != null) {
                ApplicationInfo appInfo = info.applicationInfo;
                if (appInfo != null) {
                    CharSequence label = pm.getApplicationLabel(appInfo);
                    if (!TextUtils.isEmpty(label)) name = label.toString();
                }
                if (!TextUtils.isEmpty(info.versionName)) versionName = info.versionName;
                versionCode = Build.VERSION.SDK_INT >= 28
                        ? info.getLongVersionCode() : info.versionCode;
            }
        } catch (Throwable ignored) {
        }
        ContentValues values = new ContentValues();
        values.put("package_name", pkg);
        values.put("apk_name", name);
        values.put("apk_icon", "");       // 桌面实际取 APK 自己的 android:icon
        values.put("apk_size", "");
        values.put("apk_version_name", versionName);
        values.put("apk_version_code", versionCode);
        values.put("apk_type", "1");
        values.put("apk_type_name", "工具");  // 不含“游戏”→ 归入第三方应用
        values.put("display_screen", "1");
        return values;
    }
}
