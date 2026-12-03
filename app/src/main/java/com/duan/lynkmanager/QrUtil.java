package com.duan.lynkmanager;

import android.graphics.Bitmap;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

/**
 * 二维码生成工具。
 *
 * 输出深色模块 + 白色背景的 Bitmap，手机相机 / 微信扫一扫可直接识别。
 *
 * 用途：
 *   · 传文件页的「扫码连热点」和「扫码上传」两个码
 *   · 赞赏页的收款码
 *
 * 注意：授权命令弹窗已不再使用二维码（改由 LynkAdbTool 一键授权），
 * 但本类仍需保留给上面两处功能使用。
 */
final class QrUtil {

    private QrUtil() {
    }

    /**
     * @param text 要编码的文本（UTF-8）
     * @param size 输出正方形的边长（像素）
     * @return 生成失败时返回 null
     */
    static Bitmap make(String text, int size) {
        if (text == null || text.isEmpty() || size <= 0) {
            return null;
        }
        try {
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size);
            int[] px = new int[size * size];
            for (int y = 0; y < size; y++) {
                int off = y * size;
                for (int x = 0; x < size; x++) {
                    px[off + x] = m.get(x, y) ? 0xFF0C1014 : 0xFFFFFFFF;
                }
            }
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
    }
}
