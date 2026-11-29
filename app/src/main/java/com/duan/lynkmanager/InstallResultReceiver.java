package com.duan.lynkmanager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/**
 * 接收 PackageInstaller 会话的提交结果。
 *
 * 重要语义纠正：
 *   STATUS_SUCCESS 只代表「系统接受了这次安装请求」，不代表应用已经装上。
 *   在正常 Android 上它会等 pm install 完成才回传，但这台车机的 ROM
 *   被改造过（InstallStart 有来源校验、staged 分支损坏），
 *   实测可能在会话被接受的瞬间就回传 SUCCESS。
 *
 * 所以这里的 Toast 文案改成了「已提交系统安装」而不是「安装成功」。
 * 真正的安装完成判定在 LanTransferActivity 里监听
 * ACTION_PACKAGE_ADDED / ACTION_PACKAGE_REPLACED。
 *
 * sessionId 校验：
 *   用户可能连续点多个 APK，旧会话的回传会串到新任务上。
 *   这里只处理 sessionId 与当前任务匹配的回传。
 */
public class InstallResultReceiver extends BroadcastReceiver {

    public static final String ACTION_INSTALL_RESULT =
            "com.duan.lynkmanager.INSTALL_RESULT";

    /**
     * 转发给 Activity 的回调。
     *
     * 为什么用静态字段：BroadcastReceiver 是系统实例化的，
     * 拿不到正在运行的 Activity 引用。Activity 在 onResume 里挂上自己，
     * onPause 里摘掉。没有挂载时（Activity 不在前台）就只写日志。
     */
    public interface Listener {
        /** @param sessionId 本次会话 id，-1 表示未知 */
        void onInstallResult(int status, String message, int sessionId);
    }

    private static volatile Listener listener;

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void clearListener(Listener l) {
        if (listener == l) {
            listener = null;
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_INSTALL_RESULT.equals(intent.getAction())) {
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);

        android.util.Log.i("LynkMgr", "安装回传 status=" + status
                + " session=" + sessionId + " msg=" + msg);

        // 先交给 Activity 处理（它负责过滤 sessionId、更新界面状态）
        Listener l = listener;
        if (l != null) {
            try {
                l.onInstallResult(status, msg, sessionId);
            } catch (Throwable t) {
                android.util.Log.w("LynkMgr", "转发安装结果失败", t);
            }
        }

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // 系统要求用户确认：把安装器自己的确认界面拉起来
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                // 先武装无障碍助手再拉起界面：
                // 这个 ROM 的「安装」按钮带防点击劫持，真实触摸和 input tap 都无效，
                // 只能靠无障碍 performAction 点。
                try {
                    InstallClickService.trigger();
                } catch (Throwable ignored) {
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                    android.util.Log.i("LynkMgr", "已拉起系统安装确认界面");
                } catch (Throwable t) {
                    android.util.Log.w("LynkMgr", "拉起确认界面失败", t);
                }
            }
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            // 注意：这是「系统接受了安装请求」，不是「应用已装上」。
            // 真正的完成判定靠 ACTION_PACKAGE_ADDED，在 Activity 里。
            // 所以这里不弹「安装成功」，避免误导。
            android.util.Log.i("LynkMgr", "会话提交成功，等待系统实际安装");
            if (l == null) {
                // Activity 不在前台时才给个轻提示，避免用户完全没反馈
                android.widget.Toast.makeText(context,
                        "已提交系统安装，正在处理…",
                        android.widget.Toast.LENGTH_SHORT).show();
            }
            return;
        }

        android.util.Log.w("LynkMgr", "安装失败 status=" + status + " msg=" + msg);
        String hint;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                hint = "安装被中止";
                break;
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                hint = "被系统拦截（可能缺授权）";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                hint = "与已安装版本冲突（签名不一致，需先卸载）";
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                hint = "与当前系统不兼容";
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                hint = "APK 无效或已损坏";
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                hint = "存储空间不足";
                break;
            default:
                hint = "安装失败（" + status + "）";
                break;
        }
        // Activity 挂载时由它负责提示（避免重复 Toast）
        if (l == null) {
            android.widget.Toast.makeText(context,
                    hint + "\n" + (msg == null ? "" : msg),
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }
}
