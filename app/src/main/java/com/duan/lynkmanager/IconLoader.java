package com.duan.lynkmanager;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;

/**
 * 应用图标加载器。
 *
 * 背景：本应用把 UI 密度放大了 1.75 倍（BaseActivity.UI_SCALE），
 * 主界面图标框 84dp 在屏幕上实际是 147px。而系统默认按当前密度
 * （280dpi）取图标，只会挑到 xhdpi 的 96px 资源，再被 ImageView
 * 放大到 147px，边缘就发虚。
 *
 * 做法：
 *   1. 直接向目标应用的资源要 xxxhdpi（640dpi，192px）的图标；
 *   2. 按目标像素尺寸一次性栅格化成 Bitmap，让 ImageView 原尺寸绘制，
 *      不再发生第二次放大。
 *
 * 这样 192px → 147px 是缩小，比原来的 96px → 147px 放大清晰得多。
 */
final class IconLoader {

    private IconLoader() {
    }

    /**
     * @param sizePx 图标最终显示的像素尺寸（应与 ImageView 的实测宽高一致）
     */
    static Drawable load(PackageManager pm, ApplicationInfo ai, int sizePx, Resources res) {
        if (pm == null || ai == null || sizePx <= 0) {
            return null;
        }
        Drawable d = null;

        // ① 优先取最高密度资源。adaptive icon / 矢量图标在这一步就已是无限清晰
        if (ai.icon != 0) {
            try {
                Resources appRes = pm.getResourcesForApplication(ai);
                d = appRes.getDrawableForDensity(ai.icon, DisplayMetrics.DENSITY_XXXHIGH);
            } catch (Throwable ignored) {
                // 个别应用的 icon 不是可解析资源，退回下一档
            }
        }

        // ② 兜底：系统常规加载（会按当前密度取，可能偏小）
        if (d == null) {
            try {
                d = ai.loadIcon(pm);
            } catch (Throwable ignored) {
            }
        }
        if (d == null) {
            return null;
        }

        // ③ 栅格化到目标尺寸，避免 ImageView 二次放大
        try {
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(c);
            bmp.setDensity(res.getDisplayMetrics().densityDpi);
            return new BitmapDrawable(res, bmp);
        } catch (Throwable t) {
            // 栅格化失败就直接用原 Drawable，至少不影响显示
            return d;
        }
    }
}
