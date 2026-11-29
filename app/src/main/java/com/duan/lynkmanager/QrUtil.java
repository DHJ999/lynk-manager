package com.duan.lynkmanager;

import android.graphics.Bitmap;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

/**
 * 二维码生成工具。
 *
 * 输出深色模块 + 白色背景的 Bitmap，手机相机 / 微信扫一扫可直接识别。
 * 目前用于「首次授权命令」页，扫码拿到 adb 命令后复制，避免手抄出错。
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
