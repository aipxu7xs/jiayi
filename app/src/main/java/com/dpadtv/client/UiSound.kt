package com.dpadtv.client

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.view.KeyEvent

/**
 * 遥控器按键音：焦点移动一声很短的「嗒」，确认一声「叮」。
 *
 * 为什么不用 View.playSoundEffect：那套声音来自系统「触摸音效」，
 * 电视盒子经常没开、也没法单独调音量，很多机器干脆是静音。
 * 这里自带两个几十毫秒的 wav（res/raw），SoundPool 预加载后直接混音播放，
 * 走媒体音量，遥控器调音量就能一起调。
 *
 * 音量压得很低（移动 0.22 / 确认 0.3）：孩子看动画时按键音只是「反馈」，
 * 不能盖过对白；设置里有「按键音」开关，晚上可以关掉。
 */
object UiSound {

    private var pool: SoundPool? = null
    private var moveId = 0
    private var okId = 0
    private var moveReady = false
    private var okReady = false

    /** 由设置页控制；主界面和播放器共用 */
    var enabled = true

    fun init(ctx: Context) {
        if (pool != null) return
        val p = SoundPool.Builder()
            .setMaxStreams(4)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
        p.setOnLoadCompleteListener { _, sampleId, status ->
            if (status != 0) return@setOnLoadCompleteListener
            if (sampleId == moveId) moveReady = true
            if (sampleId == okId) okReady = true
        }
        moveId = p.load(ctx, R.raw.ui_move, 1)
        okId = p.load(ctx, R.raw.ui_ok, 1)
        pool = p
    }

    /** 统一入口：只在「按下」且不是长按重复时响，避免连按刷出一串噪音 */
    fun onKey(event: KeyEvent) {
        if (!enabled) return
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> move()

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> ok()
        }
    }

    fun move() = play(moveId, moveReady, 0.22f)

    fun ok() = play(okId, okReady, 0.30f)

    private fun play(id: Int, ready: Boolean, volume: Float) {
        if (!enabled || !ready || id == 0) return
        pool?.play(id, volume, volume, 1, 0, 1f)
    }
}