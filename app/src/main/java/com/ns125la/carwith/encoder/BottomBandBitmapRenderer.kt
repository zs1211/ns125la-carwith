package com.ns125la.carwith.encoder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import com.ns125la.carwith.R

/**
 * Renders the decorated bottom safe-area band for NWG150 and NWT150 dashboards.
 *
 * Both panels are 1024×600. Firmware overlays a centered white speedometer pill over the middle ~76% of the
 * bottom 16% band, leaving two side pockets (~12% width each). This renderer fills the band
 * with a clean cool-white tone matching the instrument pill and draws a cute panda peeking up
 * in both left and right pockets.
 */
object BottomBandBitmapRenderer {

    fun render(
        context: Context,
        width: Int,
        height: Int
    ): Bitmap {
        val w = width.coerceAtLeast(320)
        val h = height.coerceAtLeast(48)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // 1. Soft cool-white background matching NWG150's daytime white instrument pill
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.parseColor("#E6F0F8"),
                    Color.parseColor("#F3F8FC"),
                    Color.parseColor("#FFFFFF")
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Subtle top separator line between Amap navigation area and the bottom bar
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C7D7E6")
            strokeWidth = (h * 0.025f).coerceAtLeast(2f)
        }
        canvas.drawLine(0f, dividerPaint.strokeWidth / 2f, w.toFloat(), dividerPaint.strokeWidth / 2f, dividerPaint)

        // 2. Left & right peeking pandas (positioned cleanly outside the centered white pill)
        val panda = runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.ic_nwg150_panda)
        }.getOrNull()

        if (panda != null) {
            try {
                val aspect = panda.width.toFloat() / panda.height.coerceAtLeast(1).toFloat()
                val slotW = w * 0.122f
                val slotH = h * 0.94f
                val drawW = minOf(slotW, slotH * aspect)
                val drawH = drawW / aspect
                val sideMargin = (w * 0.005f).coerceAtLeast(2f)
                val top = (h - drawH).coerceAtLeast(2f)
                val pandaPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

                // Left panda: horizontally mirrored so it faces slightly inward toward the pill
                val leftRect = RectF(sideMargin, top, sideMargin + drawW, top + drawH)
                canvas.save()
                canvas.scale(-1f, 1f, leftRect.centerX(), leftRect.centerY())
                canvas.drawBitmap(panda, null, leftRect, pandaPaint)
                canvas.restore()

                // Right panda: original orientation, naturally facing slightly inward
                val rightRect = RectF(w - sideMargin - drawW, top, w - sideMargin, top + drawH)
                canvas.drawBitmap(panda, null, rightRect, pandaPaint)
            } finally {
                panda.recycle()
            }
        }

        return bmp
    }
}
