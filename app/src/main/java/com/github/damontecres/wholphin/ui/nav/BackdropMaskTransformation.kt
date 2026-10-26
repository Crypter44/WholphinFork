package com.github.damontecres.wholphin.ui.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import coil3.size.Size
import coil3.transform.Transformation

/**
 * Bakes the backdrop's edge fades (and optional top scrim) into the bitmap once when it is loaded.
 *
 * Drawing these as DstIn/Multiply gradients over an offscreen layer every frame is very expensive on
 * low-end TV GPUs, especially during the crossfade between backdrops.
 */
class BackdropMaskTransformation(
    private val topScrim: Boolean,
    private val isRtl: Boolean,
) : Transformation() {
    override val cacheKey: String
        get() = "BackdropMaskTransformation_${topScrim}_$isRtl"

    override suspend fun transform(
        input: Bitmap,
        size: Size,
    ): Bitmap {
        val width = input.width.toFloat()
        val height = input.height.toFloat()
        val output = createBitmap(input.width, input.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawBitmap(input, 0f, 0f, null)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (topScrim) {
            paint.shader =
                LinearGradient(
                    0f,
                    0f,
                    0f,
                    height * TOP_SCRIM_END_FRACTION,
                    (TOP_SCRIM_ALPHA * 255).toInt() shl 24,
                    0,
                    Shader.TileMode.CLAMP,
                )
            // Same result as multiplying with translucent black, but keeps the bitmap's alpha
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
            canvas.drawRect(0f, 0f, width, height, paint)
        }

        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        paint.shader =
            LinearGradient(
                if (isRtl) width else 0f,
                0f,
                width * 0.6f,
                0f,
                0x00000000,
                0xFF000000.toInt(),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(0f, 0f, width, height, paint)
        paint.shader =
            LinearGradient(
                0f,
                0f,
                0f,
                height,
                0xFF000000.toInt(),
                0x00000000,
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(0f, 0f, width, height, paint)
        return output
    }
}
