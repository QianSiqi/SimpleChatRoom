package com.qiansiqi.chatroom

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * 图片工具（对应 client.py 中使用 PIL 生成缩略图预览的逻辑）
 */
object ImageUtil {

    /**
     * 解码图片并等比缩小（inSampleSize 采样，内存友好），
     * 长边不超过 maxDim 像素。失败返回 null。
     */
    fun decodeScaled(data: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxDim ||
                bounds.outHeight / (sample * 2) >= maxDim
            ) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        } catch (e: Exception) {
            null
        }
    }
}
