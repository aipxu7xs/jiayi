package com.dpadtv.client

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable

/**
 * 全站视觉规范：颜色、间距、圆角只在这里定义一次。
 *
 * 为什么单独抽出来：原先同一个「面板色」以 #1F2937 / #111827 / #1a2233 三个近似值
 * 散落在各处，改一次配色要全文搜索，还容易改漏。现在只动这一个文件。
 *
 * 控件组装仍留在 MainActivity —— 那里有 applyFocusStyle 负责焦点态与 padding 还原，
 * 两者职责分开：这里管「长什么样」，那里管「聚焦时怎么变」。
 */
object Ui {

    /* 背景分三层：页面底 / 卡片 / 浮起的控件 —— 儿童版换成葡萄紫夜空，比纯黑活泼 */
    val BG = 0xFF1B1250.toInt()
    val SURFACE = 0xFF271C6B.toInt()
    val SURFACE_HI = 0xFF352887.toInt()
    val STROKE = 0xFF4C3BB0.toInt()

    /* 文字按重要程度分三级（再加一级极弱用于页脚） */
    val TEXT = 0xFFFFF8E7.toInt()
    val TEXT_DIM = 0xFFC9C2F0.toInt()
    val TEXT_FAINT = 0xFF8E88C7.toInt()

    /* 强调色与语义色：糖纸色系，给孩子看的界面不用灰蓝 */
    val ACCENT = 0xFFFFC93C.toInt()
    val ON_ACCENT = 0xFF2A1B00.toInt()
    val BRIGHT = 0xFFFFE9A8.toInt()
    val DANGER = 0xFFFF6B6B.toInt()
    val OK = 0xFF4ADE80.toInt()

    /* 分类各自一色：动画片珊瑚、电影柠檬、剧集天蓝、综艺葡萄 */
    val CORAL = 0xFFFF7A45.toInt()
    val SUN = 0xFFFFC93C.toInt()
    val SKY = 0xFF4CC9F0.toInt()
    val PURPLE = 0xFFA78BFA.toInt()
    val PINK = 0xFFFF6FA5.toInt()

    /* 间距（dp） */
    const val PAD_H = 40
    const val PAD_V = 24
    const val GAP_S = 10
    const val GAP_M = 16

    /* 圆角（dp）：卡片 16–18、海报 12、头像 22，亲和不尖锐 */
    const val R_CARD = 18
    const val R_POSTER = 12
    const val R_AVATAR = 22
    const val R_BTN = 12

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 整屏底色：左上偏亮、右下压暗的紫罗兰渐变，比平涂更有层次 */
    fun screenBg(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xFF2E1D86.toInt(), 0xFF1B1250.toInt(), 0xFF120B3C.toInt()),
    )

    /** 圆角纯色背景；insetDp > 0 时四周留白，相邻控件之间自然有缝 */
    fun bg(
        ctx: Context,
        color: Int,
        radiusDp: Int = R_BTN,
        insetDp: Int = 0,
        strokeDp: Int = 0,
        strokeColor: Int = 0,
    ): Drawable {
        val shape = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(ctx, strokeDp), strokeColor)
        }
        return if (insetDp > 0) InsetDrawable(shape, dp(ctx, insetDp)) else shape
    }
}
