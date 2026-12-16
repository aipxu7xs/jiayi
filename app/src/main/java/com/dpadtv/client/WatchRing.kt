package com.dpadtv.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * 「今天看动画」胶囊左边那个小环：底环 + 进度弧 + 中间分钟数。
 *
 * 为什么不放一张图：分钟数每天都变、进度一整晚都在动，写死图跟不上；
 * Canvas 画一个环只要二十行，还省掉一张拖慢启动的位图。
 *
 * 环从 12 点方向顺时针长（-90° 起画），和时钟的直觉一致：
 * 看了一半就是半个环，不用看数字也大概知道还剩多少。
 */
class WatchRing(context: Context) : View(context) {

    /** 0f..1f：今天已看时长占每日上限的比例；不设上限时传 0，只显示底环 */
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    /** 环中间的字，通常是分钟数 */
    var label: String = "0"
        set(value) {
            field = value
            invalidate()
        }

    /** 进度弧颜色：正常蓝 / 快到上限暖黄 / 超了红 */
    var tint: Int = Ui.ACCENT
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val strokeWidth = 3.4f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@WatchRing.strokeWidth
        color = 0xFF4C3BB0.toInt()
    }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@WatchRing.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val oval = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (46 * density).toInt()
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(size, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val inset = strokeWidth / 2f
        oval.set(inset, inset, width - inset, height - inset)
        // 底环永远画：全是 0 的时候也得让人看出「这是个环」，不是一块圆点
        canvas.drawArc(oval, 0f, 360f, false, trackPaint)
        if (progress > 0f) {
            arcPaint.color = tint
            canvas.drawArc(oval, -90f, 360f * progress, false, arcPaint)
        }
        textPaint.color = Ui.TEXT
        // 字号跟着环大小走：首页 46dp 的环和设置页 72dp 的环用同一个控件，
        // 写死 13sp 的话大环中间会空出一大圈白
        textPaint.textSize = minOf(width, height) * 0.30f
        // 居中对齐要扣掉 ascent/descent 的一半，否则数字会偏下
        val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, width / 2f, baseline, textPaint)
    }
}