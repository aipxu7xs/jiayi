package com.dpadtv.client

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * 加一 · 儿童剧场视觉规范（护眼深紫暮色夜空 + 高对比暖白文字 + 大圆角大焦点框）。
 *
 * 直接替换 app/src/main/java/com/dpadtv/client/Ui.kt。
 */
object Ui {

    /* 背景层次：护眼暮色深紫（非纯黑），卡片与浮起层依次提亮 */
    val BG = 0xFF17133B.toInt()
    val SURFACE = 0xFF251E5C.toInt()
    val SURFACE_HI = 0xFF312875.toInt()
    val GLASS = 0xCC1D174A.toInt()
    val STROKE = 0x3DB09EFF.toInt()
    val SKELETON = 0xFF241D58.toInt()

    /* 高对比文字：主文字强制暖白 #FFF8EB，避免深底黑字不可读 */
    val TEXT = 0xFFFFF8EB.toInt()
    val TEXT_DIM = 0xFFDCD6FF.toInt()
    val TEXT_FAINT = 0xFFA79EE0.toInt()

    /* 糖果强调色与语义色 */
    val ACCENT = 0xFFFFC93C.toInt()
    val ON_ACCENT = 0xFF2A1B00.toInt()
    val BRIGHT = 0xFFFFE9A8.toInt()
    val DANGER = 0xFFFF6B6B.toInt()
    val OK = 0xFF4ADE80.toInt()
    val WARN = 0xFFFBBF24.toInt()

    val CORAL = 0xFFFF7A45.toInt()
    val SUN = 0xFFFFC93C.toInt()
    val SKY = 0xFF4CC9F0.toInt()
    val PURPLE = 0xFFA78BFA.toInt()
    val PINK = 0xFFFF6FA5.toInt()

    /* 间距（dp）：宽松留白，适合 3 米外电视观看 */
    const val PAD_H = 36
    const val PAD_V = 24
    const val GAP_S = 12
    const val GAP_M = 20

    /* 圆角（dp）：20–24dp 大圆角，亲和防尖锐 */
    const val R_CARD = 22
    const val R_HERO = 24
    const val R_POSTER = 16
    const val R_AVATAR = 22
    const val R_BTN = 16

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 整屏渐变底色：柔和暮色深紫 */
    fun screenBg(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xFF1A1444.toInt(), 0xFF16113A.toInt(), 0xFF100C2B.toInt()),
    )

    /** 静态海报刮削占位骨架底色 */
    fun skeletonBg(ctx: Context, radiusDp: Int = R_POSTER): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xFF241D58.toInt(), 0xFF322974.toInt(), 0xFF241D58.toInt()),
        ).apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
        }

    /** 圆角纯色背景；insetDp > 0 时四周留白 */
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

    /**
     * 遥控器 D-pad 焦点动效：只作用于卡片/按钮外框（柔和放大 + 暖金 3dp 描边），
     * 海报封面本身保持静态，不干扰儿童识别。
     */
    fun applyKidsFocus(
        view: View,
        normalBg: Int,
        focusScale: Float = 1.06f,
        insetDp: Int = 2,
        outlineColor: Int = ACCENT,
        radiusDp: Int = R_CARD,
    ) {
        val normal = InsetDrawable(
            GradientDrawable().apply {
                setColor(normalBg)
                cornerRadius = dp(view.context, radiusDp).toFloat()
                setStroke(dp(view.context, 1), STROKE)
            },
            dp(view.context, insetDp),
        )
        val focused = InsetDrawable(
            GradientDrawable().apply {
                setColor(normalBg)
                cornerRadius = dp(view.context, radiusDp).toFloat()
                setStroke(dp(view.context, 3), outlineColor)
            },
            dp(view.context, insetDp),
        )

        val pl = view.paddingLeft
        val pt = view.paddingTop
        val pr = view.paddingRight
        val pb = view.paddingBottom
        val interp = DecelerateInterpolator(1.6f)

        fun render(hasFocus: Boolean) {
            view.background = if (hasFocus) focused else normal
            view.setPadding(pl, pt, pr, pb)
            val s = if (hasFocus) focusScale else 1f
            val z = if (hasFocus) dp(view.context, 12).toFloat() else 0f
            if (view.isAttachedToWindow) {
                view.animate()
                    .scaleX(s).scaleY(s).translationZ(z)
                    .setDuration(if (hasFocus) 180L else 120L)
                    .setInterpolator(interp)
                    .start()
            } else {
                view.scaleX = s
                view.scaleY = s
                view.translationZ = z
            }
        }

        render(view.isFocused)
        view.setOnFocusChangeListener { _, hasFocus -> render(hasFocus) }
    }
}
