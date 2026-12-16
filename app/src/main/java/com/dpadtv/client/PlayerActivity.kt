package com.dpadtv.client

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * 原生播放页（Media3 / ExoPlayer）。
 *
 * 按键逻辑（电视遥控器）：
 *   · OK           暂停 / 播放
 *   · 上           打开倍速菜单
 *   · 下 / 菜单键   呼出底部操作栏（选集/上下集/倍速/解码/画幅/重播/刷新）
 *   · 左右         按设置里的步长快退 / 快进，按住连发
 *   · 返回         退出播放
 *
 * 操作栏出现时，按键交给操作栏自己处理（左右移动、OK 执行），不再触发 seek。
 * 选集面板打开时，按键交给网格（方向键选择、OK 跳转、返回关闭）。
 *
 * 片名默认隐藏，只在暂停、操作栏打开、或出错时出现；切集时会短暂闪一下。
 * 缓冲时在「缓冲中…」下面显示实时网速（DataSource 层实测网络吞吐，见 NetSpeed.kt）。
 */
class PlayerActivity : Activity() {

    private var coverUrl: String = ""

    companion object {
        const val EXTRA_URLS = "urls"
        const val EXTRA_INDEX = "index"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"

        /** 「从头播放」：忽略续播记录，从 0 开始 */
        const val EXTRA_FROM_START = "from_start"

        /** 直播频道：不走磁盘缓存，出错自动重连 */
        const val EXTRA_IS_LIVE = "is_live"

        /** 直播走服务端代理时要带的会话 cookie */
        const val EXTRA_COOKIE = "cookie"

        /** 首页点海报直进播放器：只带片名，进来后再后台搜片源/详情，页面立刻显示缓冲中 */
        const val EXTRA_PENDING_TITLE = "pending_title"

        /** 每一集 / 每个频道各自的标题，切台后片名跟着变 */
        const val EXTRA_ITEM_TITLES = "item_titles"

        /** 当前播放对应的采集源标识：自动换源时用来跳过已经失败的源 */
        const val EXTRA_VOD_ID = "vod_id"
        const val EXTRA_SOURCE_URL = "source_url"
        const val EXTRA_SOURCE_NAME = "source_name"

        private const val SAVE_INTERVAL_MS = 5_000L
        private const val HIDE_UI_DELAY_MS = 4_000L
        private const val HIDE_ACTIONS_DELAY_MS = 6_000L
        private const val TITLE_HOLD_MS = 3_000L

        /** 自动换源：同一部片最多连续尝试的片源数（再多也会按序号跳过，不会死循环） */
        private const val MAX_AUTO_SWITCH = 12
        /** 自动换源：同时探测的候选源上限，以及等待单个源的预算 */
        private const val MAX_CANDIDATE_PROBES = 12
        private const val CANDIDATE_WAIT_MS = 9_000L
        private const val PREFERRED_CANDIDATE_WAIT_MS = 2_000L

        /** 一集里第一次互动问答：播到 2 分钟；之后每 10 分钟一次 */
        private const val QUIZ_FIRST_MS = 120_000L
        private const val QUIZ_EVERY_MS = 600_000L

        /** 互动卡片出现后自动继续的倒计时：家长不按键也不会卡住看动画 */
        private const val QUIZ_AUTO_MS = 7_000L
        /** 家长按键作答后，鼓励提示停留多久再继续播放 */
        private const val QUIZ_FEEDBACK_MS = 1_400L
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var titleText: TextView
    private lateinit var speedBadge: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var playPauseIcon: ImageView
    private lateinit var seekBar: SeekView
    private lateinit var progressTitle: TextView
    private lateinit var progressSub: TextView
    private lateinit var bufferingBox: LinearLayout
    private lateinit var bufferingSpinner: ProgressBar
    private lateinit var bufferingText: TextView
    private lateinit var speedText: TextView
    private lateinit var actionBar: LinearLayout
    private lateinit var speedActionBtn: TextView
    private lateinit var decodeActionBtn: TextView
    private lateinit var aspectActionBtn: TextView
    /** 操作栏里的大号播放/暂停按钮；随播放状态换文字 */
    private var playPauseActionBtn: TextView? = null
    private lateinit var actionScroll: HorizontalScrollView
    private lateinit var seekHint: TextView
    private lateinit var pickerOverlay: FrameLayout
    private lateinit var pickerPanel: LinearLayout
    private lateinit var pickerGrid: GridView
    private lateinit var pickerTitle: TextView
    private lateinit var pickerSubtitle: TextView
    private lateinit var pickerCountBadge: TextView
    private lateinit var pickerGroupScroll: HorizontalScrollView
    private lateinit var pickerGroupBar: LinearLayout
    private lateinit var pickerHint: TextView
    private var pickerGroup = 0
    private var pickerRangeStart = 0
    private var pickerRangeEnd = 0
    private var pickerSelectedCell: View? = null
    private val pickerPageSize = 30
    private lateinit var prefs: Prefs
    private lateinit var rootView: FrameLayout

    /* ---------------- 看动画互动问答 ---------------- */
    private var quizShowing = false
    private var quizWasPlaying = false
    /** 只累计「真正在播」的毫秒数；拖动进度条造成的跳变不计入 */
    private var quizPlayedMs = 0L
    private var quizLastPos = -1L
    private var quizTargetMs = QUIZ_FIRST_MS
    private var quizNumber = 0
    private var quizCountdownStart = 0L
    /** 家长已经按键作答：不再走自动倒计时 */
    private var quizAnswered = false

    private var quizOverlay: FrameLayout? = null
    private var quizBubble: TextView? = null
    private var quizNumberText: TextView? = null
    private var quizDots: LinearLayout? = null
    private var quizCountBar: ProgressBar? = null
    private var quizTimerText: TextView? = null
    private var quizOptions: LinearLayout? = null
    private var quizFlipCard: FrameLayout? = null
    private var quizAudio: MediaPlayer? = null

    /** 首页直进模式：只有片名，进来后后台搜片源 */
    private var pendingTitle = ""
    /** 当前播放来自哪个片源（首页直进 / 详情页传入），自动换源时用来避开已失败的源 */
    private var currentVodId = ""
    private var currentSourceUrl = ""
    private var currentSourceName = ""
    /** 自动换源：本轮已经试过（播放出错 / 解析失败 / 没有分集）的「源地址|vodId」 */
    private val triedSources: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    /** 同一部片自动换源的连续次数，播放正常（STATE_READY）后清零 */
    private var autoSwitchDepth = 0
    private var autoSwitching = false
    private var autoRetryCount = 0
    /** 换源后要落到的播放位置；-1 表示没有指定（走续播逻辑） */
    private var pendingStartPosition = -1L
    /** 候选源列表缓存（同片名只搜一次，避免每次失败都等一轮搜索） */
    @Volatile private var candidateTitleCached = ""
    @Volatile private var candidatesCached: List<SourceCandidate> = emptyList()
    /** 每次起播新剧集列表递增；旧列表上还在跑的解析结果据此作废，避免写进新源的分集 */
    private var urlsGeneration = 0
    /** 每一集的地址是否已经是可直接播放的直链（.m3u8/.mp4）；分享页需要后台解析 */
    private var urlsResolved = BooleanArray(0)
    private val resolvingIndices = HashSet<Int>()
    private val resolvingCallbacks = HashMap<Int, MutableList<(Boolean) -> Unit>>()
    private var resolverPool: java.util.concurrent.ExecutorService? = null
    private var pendingSwitchToken: Any? = null

    private var urls: MutableList<String> = mutableListOf()
    private var itemTitles: List<String> = emptyList()
    private var currentIndex = 0
    private var seriesTitle = ""
    private var requestTitle = ""
    private var baseText = ""
    private var pendingSeek = -1L
    private var hasError = false
    private var aspectMode = 0
    private var fromStart = false
    private var isLive = false
    /** 直播流断流后自动重连的次数，连上就清零 */
    private var liveRetry = 0
    private var cookieHeader = ""
    private var seekStepMs = 15_000L
    private var pickerVisible = false

    private val handler = Handler(Looper.getMainLooper())

    /** 网速实测：统计真正走网络（缓存未命中）的读取吞吐，见 NetSpeed.kt */
    private val netSpeedMeter = NetSpeedMeter()

    /** 上一次结算观看时长的时间点（elapsedRealtime，不受系统改时间影响） */
    private var watchLastTick = 0L

    /** 已经跳过片头 / 片尾的播放地址：每集只跳一次 */
    private var skipIntroDoneFor = ""
    private var skipOutroDoneFor = ""

    private val saveTick = object : Runnable {
        override fun run() {
            persistProgress()
            accrueWatchTime()
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    /** 片头片尾跳过：每 500ms 看一眼位置，到点就跳。每集只跳一次，按地址记，不会来回弹 */
    private val skipTick = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && !isLive && !hasError) {
                val title = skipTitleKey()
                val url = currentUrl()
                val introMs = prefs.effectiveIntroSec(title) * 1000L
                val outroMs = prefs.effectiveOutroSec(title) * 1000L
                val pos = p.currentPosition
                val dur = p.duration
                val index = p.currentMediaItemIndex
                if (introMs > 0L && pos < introMs && dur > introMs * 2 && skipIntroDoneFor != url) {
                    skipIntroDoneFor = url
                    p.seekTo(index, introMs)
                    toast("已跳过片头 ${introMs / 1000} 秒")
                } else if (outroMs > 0L && dur > 0L && dur - pos <= outroMs &&
                    dur > outroMs * 2 && skipOutroDoneFor != url
                ) {
                    skipOutroDoneFor = url
                    val next = index + 1
                    if (prefs.autoNext && next in urls.indices) {
                        toast("已跳过片尾，自动播放第 ${next + 1} 集")
                        switchEpisode(next)
                    } else {
                        // 不自动连播：停在片尾前一点点，把操作栏亮出来让用户自己选
                        p.seekTo(index, (dur - 300L).coerceAtLeast(0L))
                        p.pause()
                        showActions()
                    }
                }
            }
            handler.postDelayed(this, 500L)
        }
    }

    /** 片头片尾标记按片名记：首页片名和采集站命中名哪个有值用哪个 */
    private fun skipTitleKey(): String = seriesTitle.ifBlank { requestTitle }

    /**
     * 记「今天看了多久」。
     *
     * 跟着 saveTick 每 5 秒结一次账，用两次 tick 的真实间隔而不是写死 5 秒：
     * 主线程被卡一下（切集、解码器重建）时写死 5 秒会多记，用 elapsedRealtime 差值才准。
     * 只记 isPlaying 的那段 —— 暂停、缓冲、退到后台都不算，家长要的是「孩子看了多久」。
     */
    private fun accrueWatchTime() {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = watchLastTick
        watchLastTick = now
        if (last == 0L) return
        val p = player ?: return
        if (!p.isPlaying) return
        // 间隔超过两个周期说明中间被系统挂起/息屏过，按两个周期封顶，别凭空多记几分钟
        val delta = (now - last).coerceIn(0L, SAVE_INTERVAL_MS * 2)
        if (delta > 200L) prefs.addWatchMs(delta)
    }

    private val uiTick = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    private val speedTick = object : Runnable {
        override fun run() {
            if (!::speedText.isInitialized) return
            val bps = netSpeedMeter.bitsPerSecond()
            if (bps != null) {
                speedText.text = "网速 " + formatSpeed(bps)
                speedText.visibility = View.VISIBLE
            } else {
                // 还没采到样本就不要显示「测速中…」——会和「缓冲中…」叠成两行
                speedText.visibility = View.GONE
            }
            handler.postDelayed(this, 500)
        }
    }

    private val clearPendingSeek = Runnable { pendingSeek = -1L }

    /** 片名胶囊的「临时展示」计时：切集时闪 3 秒，之后跟着暂停/控制条状态走 */
    private var titleHold = 0L

    private val hideTitle = Runnable {
        titleHold = 0L
        updateChrome()
    }

    private val hideSeekHint = Runnable {
        if (::seekHint.isInitialized) seekHint.visibility = View.GONE
    }

    private val hideUi = Runnable {
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        // 暂停时控制条常驻；操作栏/选集中也不隐藏
        if (!paused && !isActionBarVisible() && !pickerVisible) {
            progressRow.visibility = View.GONE
            // 只有进度条真的收起来，500ms 刷新循环才能停 ——
            // 暂停时条子常驻，后台还在继续缓冲，secondaryProgress 得跟着长
            handler.removeCallbacks(uiTick)
        }
        updateChrome()
    }

    private val hideActions = Runnable {
        // 操作栏到点只收自己；进度条/标题走 collapseToProgress() 再挂 4 秒
        if (isActionBarVisible()) collapseToProgress()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        prefs = Prefs(this)
        PlaybackCache.purgeExpiredAsync(this)
        UiSound.init(this)
        UiSound.enabled = prefs.soundEffects
        urls = intent.getStringArrayListExtra(EXTRA_URLS)?.toMutableList() ?: mutableListOf()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        seriesTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        // 首页点海报进来时用的片名：后面会被采集站命中的名字覆盖，总集数要按首页片名也记一份
        requestTitle = seriesTitle
        itemTitles = intent.getStringArrayListExtra(EXTRA_ITEM_TITLES)?.toList().orEmpty()
        coverUrl = intent.getStringExtra(EXTRA_COVER).orEmpty()
        pendingTitle = intent.getStringExtra(EXTRA_PENDING_TITLE).orEmpty()
        currentVodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
        currentSourceUrl = intent.getStringExtra(EXTRA_SOURCE_URL).orEmpty()
        currentSourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        fromStart = intent.getBooleanExtra(EXTRA_FROM_START, false)
        isLive = intent.getBooleanExtra(EXTRA_IS_LIVE, false)
        cookieHeader = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        seekStepMs = prefs.seekStepSeconds.coerceIn(5, 120) * 1000L
        if (com.dpadtv.client.BuildConfig.DEBUG) {
            android.util.Log.d("DpadTV", "onCreate urls=$urls live=$isLive cookie=${cookieHeader.isNotEmpty()}")
        }

        val root = FrameLayout(this)
        rootView = root
        root.setBackgroundColor(android.graphics.Color.BLACK)
        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // 片名：默认隐藏，暂停 / 操作栏 / 出错时才显示。做成半透明胶囊，
        // 直接铺白字在亮画面上会看不清（原来的做法）。
        titleText = TextView(this).apply {
            baseText = labelFor(currentIndex)
            setText(baseText)
            setTextColor(Ui.TEXT)
            setTextSize(15f)
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = Ui.bg(this@PlayerActivity, 0x99000000.toInt(), Ui.R_BTN)
            visibility = View.GONE
        }
        val titleWrap = FrameLayout(this).apply {
            isFocusable = false
            setPadding(dp(28), dp(24), dp(28), 0)
            addView(titleText, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        root.addView(
            titleWrap,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        // 右上角倍速角标：非 1.0 倍速时常驻，避免用户忘了自己开过倍速
        speedBadge = TextView(this).apply {
            setTextColor(Ui.ACCENT)
            setTextSize(13f)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = Ui.bg(this@PlayerActivity, 0x99000000.toInt(), Ui.R_BTN)
            visibility = View.GONE
        }
        root.addView(
            speedBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.RIGHT,
            ).apply {
                topMargin = dp(24)
                rightMargin = dp(28)
            },
        )

        // 底部进度浮层：直接浮在画面上，无底板；靠文字阴影/发光保证亮画面也看得清
        // 第一行片名，第二行清晰度 + 缓冲进度，下面自绘渐变进度条（圆点上有小人奔跑）
        progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
        }
        val pHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pTitleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        progressTitle = OutlineTextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(18f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        progressSub = OutlineTextView(this).apply {
            setTextColor(0xF2FFFFFF.toInt())
            setTextSize(12f)
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
        }
        pTitleCol.addView(progressTitle)
        pTitleCol.addView(progressSub)
        pHeader.addView(
            pTitleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        playPauseIcon = ImageView(this).apply {
            setPadding(dp(12), 0, 0, 0)
        }
        pHeader.addView(
            playPauseIcon,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        progressRow.addView(
            pHeader,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        seekBar = SeekView(this).apply {
            max = 1000
        }
        progressRow.addView(
            seekBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(94),
            ).apply { topMargin = dp(4) },
        )
        root.addView(
            progressRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                leftMargin = dp(56); rightMargin = dp(56); bottomMargin = dp(26)
            },
        )

        // 底部操作栏（默认隐藏）。单集影片没有「选集/上下集」，只留播放相关的项，
        // 免得点了一圈都是「已是最后一集」的提示。
        actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        populateActionBar()

        actionScroll = HorizontalScrollView(this).apply {
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setPadding(dp(28), 0, dp(28), 0)
            addView(actionBar)
            visibility = View.GONE
        }
        root.addView(
            actionScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { bottomMargin = dp(176) },
        )

        // 缓冲提示：转圈 + 文案 + 网速。原来只有一行字，看不出「是在转还是卡死了」
        bufferingText = TextView(this).apply {
            setText("缓冲中…")
            setTextColor(Ui.TEXT)
            setTextSize(17f)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.VISIBLE
        }
        speedText = TextView(this).apply {
            setText("")
            setTextColor(Ui.TEXT_DIM)
            setTextSize(13f)
            setPadding(0, dp(6), 0, 0)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        bufferingSpinner = ProgressBar(this@PlayerActivity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            }
            bufferingBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(
                    bufferingSpinner,
                    LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        bottomMargin = dp(10)
                    },
                )
            // 必须显式给 WRAP_CONTENT：LinearLayout 竖直方向的默认 LayoutParams 宽度是
            // MATCH_PARENT，会让两行文字被按上面转圈的 40dp 宽度裁掉（实测只剩两个字）
            val wrap = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            addView(bufferingText, wrap)
            addView(speedText, LinearLayout.LayoutParams(wrap))
        }
        root.addView(
            bufferingBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        // 快进/快退提示：屏幕正中的大号气泡
        seekHint = TextView(this).apply {
            setTextSize(22f)
            setTextColor(Ui.BRIGHT)
            setPadding(dp(30), dp(16), dp(30), dp(16))
            background = Ui.bg(this@PlayerActivity, 0xCC1B1250.toInt(), Ui.R_CARD)
            visibility = View.GONE
        }
        root.addView(
            seekHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { bottomMargin = dp(90) },   // 抬高一点，别和中央的「缓冲中」叠在一起
        )

        buildPicker(root)

        setContentView(root)

        if (urls.isEmpty()) {
            if (pendingTitle.isNotEmpty()) {
                seriesTitle = pendingTitle
                requestTitle = pendingTitle
                baseText = pendingTitle
                titleText.text = pendingTitle
                bufferingText.text = "正在加载片源…"
                bufferingBox.visibility = View.VISIBLE
                resolvePendingTitle(pendingTitle)
            } else {
                Toast.makeText(this, "没有播放地址", Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }
        beginPlayback(urls.toList(), currentIndex)
    }

    /* ------------------------------------------------------------ 片源解析与起播 */

    /** 自动换源用的一条候选：同一部片在某个采集源上的条目 */
    private data class SourceCandidate(
        val sourceName: String,
        val sourceUrl: String,
        val vodId: String,
        val hitName: String,
        val pic: String,
    )

    /** 已经选定的可播放源：候选 + 分集列表 + 要落的集数下标 */
    private data class ResolvedSource(
        val candidate: SourceCandidate,
        val episodes: List<String>,
        val index: Int,
    )

    private fun sourceKey(sourceUrl: String, vodId: String): String = "$sourceUrl|$vodId"

    private fun apiInstance(): Api = Api(prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL })

    /** 取某个源某条片的分集：先走服务端详情，空/失败再直连采集站 */
    private fun episodesOf(api: Api, vodId: String, src: SourceConfig): List<String> {
        val viaServer = runCatching { api.detail(vodId, src).episodes }.getOrDefault(emptyList())
        if (viaServer.isNotEmpty()) return viaServer
        return runCatching { api.localDetail(vodId, src).episodes }.getOrDefault(emptyList())
    }

    private fun isSeriesHit(s: SearchItem): Boolean =
        Regex("集|完结|连载").containsMatchIn(s.remarks) ||
            Regex("第.{1,3}季|全\\d+集|TV版|动画").containsMatchIn(s.name)

    /**
     * 收集同一部片在所有启用片源里的候选（后台线程调用）。
     * 顺序：包内预置（精确 vodId）→ 优先源搜索（NAS）→ 其它源本地搜索 → 服务端聚合搜索兜底；
     * 同一档里完全同名 > 剧集动画特征 > 名称最短，防止把真人电影当成动画片。
     */
    private fun collectCandidates(title: String): List<SourceCandidate> {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return emptyList()
        val all = prefs.sources().filter { it.enabled }
        if (all.isEmpty()) return emptyList()
        val api = apiInstance()
        val priorityUrls = prefs.prioritySourceUrlSet()
        val out = ArrayList<SourceCandidate>()
        val seen = HashSet<String>()
        fun add(sourceName: String, sourceUrl: String, vodId: String, hitName: String, pic: String) {
            if (vodId.isBlank() || sourceUrl.isBlank()) return
            if (!seen.add(sourceKey(sourceUrl, vodId))) return
            out.add(SourceCandidate(sourceName, sourceUrl, vodId, hitName, pic))
        }

        // 1）包内预置：置顶动画的片源和 vodId 已经写死，最精准
        val preset = runCatching { PinnedData.find(this, cleanTitle) }.getOrNull()
        if (preset != null) {
            for (ps in preset.sources) {
                val src = all.firstOrNull { it.url == ps.url } ?: continue
                add(src.name, ps.url, ps.vodId, preset.title, "")
            }
        }

        // 2）搜索：并发直连所有启用源（优先源排前面），限时 3.5 秒收候选，不串行等服务端聚合
        val ordered = all.sortedBy { if (it.url in priorityUrls) 0 else 1 }
        val hits = runCatching { api.searchAll(cleanTitle, ordered, 3_500).items }.getOrDefault(emptyList())
        val merged = hits
            .filter { it.name.contains(cleanTitle) || cleanTitle.contains(it.name) }
            .distinctBy { sourceKey(it.sourceUrl, it.vodId) }
            .sortedWith(
                compareBy<SearchItem>(
                    { if (it.name.trim() == cleanTitle) 0 else 1 },
                    { if (isSeriesHit(it)) 0 else 1 },
                    { it.name.length },
                ),
            )
        for (it in merged) {
            val src = all.firstOrNull { s -> s.url == it.sourceUrl }
            add(src?.name ?: it.sourceName, it.sourceUrl, it.vodId, it.name, it.pic)
        }
        return out
    }

    /** 取片名对应的候选列表；搜到过就缓存，避免每次自动换源都重新等一轮搜索 */
    private fun candidatesFor(title: String): List<SourceCandidate> {
        val key = title.trim()
        if (key.isEmpty()) return emptyList()
        if (key == candidateTitleCached && candidatesCached.isNotEmpty()) return candidatesCached
        val list = runCatching { collectCandidates(key) }.getOrDefault(emptyList())
        if (list.isNotEmpty()) {
            candidatesCached = list
            candidateTitleCached = key
        }
        return list
    }

    /**
     * 按片名并发探测候选源，返回第一个真正能出分集的源（后台线程调用）。
     * 所有候选同时开跑：排序靠前的（预置/同名优先）只要在短时间内返回就用它，
     * 否则谁先给出可用分集就用谁 —— 自动换源不能让用户对着缓冲圈干等。
     * 没有可用分集的源会记进 triedSources，下一轮不再重复尝试。
     */
    private fun resolvePlayableSource(title: String, wantIndex: Int): ResolvedSource? {
        val list = candidatesFor(title)
        if (list.isEmpty()) return null
        val takes = list.filter { sourceKey(it.sourceUrl, it.vodId) !in triedSources }
            .take(MAX_CANDIDATE_PROBES)
        if (takes.isEmpty()) return null
        val all = prefs.sources().filter { it.enabled }
        val api = apiInstance()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(takes.size.coerceAtMost(6))
        val ec = java.util.concurrent.ExecutorCompletionService<Pair<SourceCandidate, List<String>>>(pool)
        val preferredKeys = takes.take(3).map { sourceKey(it.sourceUrl, it.vodId) }.toSet()
        try {
            for (c in takes) {
                ec.submit(java.util.concurrent.Callable {
                    val src = all.firstOrNull { it.url == c.sourceUrl } ?: SourceConfig(c.sourceName, c.sourceUrl)
                    c to runCatching { episodesOf(api, c.vodId, src) }.getOrDefault(emptyList())
                })
            }
            var chosen: Pair<SourceCandidate, List<String>>? = null
            var fallback: Pair<SourceCandidate, List<String>>? = null
            val start = System.currentTimeMillis()
            var received = 0
            while (received < takes.size) {
                val elapsed = System.currentTimeMillis() - start
                if (elapsed >= CANDIDATE_WAIT_MS) break
                val wait = if (fallback == null) CANDIDATE_WAIT_MS - elapsed
                else (PREFERRED_CANDIDATE_WAIT_MS - elapsed).coerceAtLeast(1L)
                val f = ec.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                received++
                val r = runCatching { f.get() }.getOrNull() ?: continue
                val key = sourceKey(r.first.sourceUrl, r.first.vodId)
                if (r.second.isEmpty()) {
                    triedSources.add(key)
                    continue
                }
                // 要落的集在这个源里不存在（集数更少）：跳过，继续找集数够的源
                if (wantIndex > 0 && wantIndex >= r.second.size) continue
                if (key in preferredKeys) {
                    chosen = r
                    break
                }
                if (fallback == null) fallback = r
            }
            if (chosen == null) chosen = fallback
            val hit = chosen ?: return null
            return ResolvedSource(
                candidate = hit.first,
                episodes = hit.second,
                index = wantIndex.coerceIn(0, hit.second.lastIndex),
            )
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * 全自动换源：当前源播放出错 / 解析失败 / 没有分集时静默切到同片的其它片源，
     * 保持当前集数与播放进度，不需要用户按任何键。
     * 全部候选都试完仍不行 → 进入后台自动重试（见 scheduleAutoRetry）。
     */
    private fun autoSwitchSource(preferIndex: Int, preferPosMs: Long = -1L) {
        if (isLive || autoSwitching || isFinishing || isDestroyed) return
        if (currentVodId.isNotEmpty() || currentSourceUrl.isNotEmpty()) {
            triedSources.add(sourceKey(currentSourceUrl, currentVodId))
        }
        val title = requestTitle.ifBlank { seriesTitle }.trim()
        val wantIndex = preferIndex.coerceAtLeast(0)
        val pos = if (preferPosMs >= 0L) preferPosMs
        else player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        if (title.isEmpty() || autoSwitchDepth >= MAX_AUTO_SWITCH) {
            scheduleAutoRetry()
            return
        }
        autoSwitching = true
        autoSwitchDepth++
        hasError = true
        bufferingBox.visibility = View.VISIBLE
        bufferingSpinner.visibility = View.VISIBLE
        bufferingText.text = "正在自动切换片源…"
        speedText.visibility = View.GONE
        handler.removeCallbacks(speedTick)
        android.util.Log.i(
            "DpadTVSwitch",
            "自动换源：title=$title idx=$wantIndex pos=$pos from=${currentSourceName.ifEmpty { currentSourceUrl }} depth=$autoSwitchDepth",
        )
        Thread {
            val resolved = runCatching { resolvePlayableSource(title, wantIndex) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                autoSwitching = false
                if (resolved == null) {
                    scheduleAutoRetry()
                    return@runOnUiThread
                }
                val c = resolved.candidate
                autoRetryCount = 0
                currentVodId = c.vodId
                currentSourceUrl = c.sourceUrl
                currentSourceName = c.sourceName
                if (c.hitName.isNotEmpty()) seriesTitle = c.hitName
                if (c.pic.isNotEmpty()) coverUrl = c.pic
                android.util.Log.i(
                    "DpadTVSwitch",
                    "换源成功：${c.sourceName.ifEmpty { c.sourceUrl }} vodId=${c.vodId} 共${resolved.episodes.size}集 → 第${resolved.index + 1}集 @${pos}ms",
                )
                pendingStartPosition = if (pos > 1_500L) pos else 0L
                beginPlayback(resolved.episodes, resolved.index)
            }
        }.start()
    }

    private val autoRetryRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || isLive) return
            if (autoSwitching) {
                handler.postDelayed(this, 1_500L)
                return
            }
            val p = player
            if (p != null && !hasError && p.isPlaying) return
            // 新一轮：清掉上一轮失败的记录，同样的源可能只是刚才网络抖了一下
            triedSources.clear()
            autoSwitchDepth = 0
            // 候选列表可能因订阅刷新过期：清空让下一轮重新搜
            candidateTitleCached = ""
            candidatesCached = emptyList()
            autoSwitchSource(currentIndex, pendingStartPosition.coerceAtLeast(0L))
        }
    }

    /** 所有源都暂时不可用：画面给出状态，后台按退避间隔自动重试，不需要用户操作 */
    private fun scheduleAutoRetry() {
        if (isFinishing || isDestroyed || isLive) return
        handler.removeCallbacks(autoRetryRunnable)
        autoRetryCount++
        val delay = when {
            autoRetryCount <= 2 -> 1_500L
            autoRetryCount <= 5 -> 4_000L
            else -> 10_000L
        }
        hasError = true
        bufferingBox.visibility = View.VISIBLE
        bufferingSpinner.visibility = View.VISIBLE
        bufferingText.text = "片源加载失败，正在自动重试…"
        speedText.visibility = View.GONE
        titleText.visibility = View.VISIBLE
        titleText.text = (seriesTitle.ifBlank { requestTitle }).ifBlank { "正在播放" }
        titleText.setTextColor(Ui.TEXT)
        updateChrome()
        handler.postDelayed(autoRetryRunnable, delay)
    }

    /** 分享页等非直链的地址不算可播，需要再抓一次页面换出 m3u8 */
    private fun isDirectMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains(".mp4") ||
            lower.contains("/api/m3u8?") || lower.endsWith("/m3u8")
    }

    private fun resolverExecutor(): java.util.concurrent.ExecutorService {
        var pool = resolverPool
        if (pool == null || pool.isShutdown) {
            pool = java.util.concurrent.Executors.newFixedThreadPool(6)
            resolverPool = pool
        }
        return pool
    }

    /** 逐集解析：已解析的不重复请求；同一集并发请求会合并回调（回调在主线程） */
    private fun ensureEpisodeResolved(index: Int, onDone: ((Boolean) -> Unit)? = null) {
        if (index !in urls.indices) {
            onDone?.invoke(false)
            return
        }
        if (urlsResolved.getOrElse(index) { false }) {
            onDone?.invoke(true)
            return
        }
        if (onDone != null) {
            resolvingCallbacks.getOrPut(index) { mutableListOf() }.add(onDone)
        }
        if (!resolvingIndices.add(index)) return
        val raw = urls[index]
        val gen = urlsGeneration
        val api = apiInstance()
        resolverExecutor().execute {
            val resolved = runCatching { api.resolvePlayUrl(raw) }.getOrDefault(raw)
            // 剔除采集站注入的赌博广告分片（ppvod-ad-injected），孩子看的画面绝不能出现广告。
            // 直播不走这条解析链；净化失败会自动回退原地址，不影响播放。
            val out = if (!isLive && isDirectMediaUrl(resolved)) {
                M3u8Sanitizer.sanitize(
                    resolved,
                    { u, ct, rt -> api.fetchText(u, ct, rt) },
                    cacheDir,
                )
            } else resolved
            handler.post {
                if (isFinishing || isDestroyed) return@post
                // 期间已经换源/换了整季列表：这次结果属于旧源，丢弃
                if (gen != urlsGeneration) return@post
                resolvingIndices.remove(index)
                val ok = index in urls.indices && isDirectMediaUrl(out)
                if (ok) {
                    urls[index] = out
                    if (index < urlsResolved.size) urlsResolved[index] = true
                    val p = player
                    if (p != null && index < p.mediaItemCount) {
                        runCatching { p.replaceMediaItem(index, liveItem(out)) }
                    }
                }
                val cbs = resolvingCallbacks.remove(index).orEmpty()
                cbs.forEach { it(ok) }
            }
        }
    }

    /** 后台把整季剩下的分享页地址慢慢解析完，换集/自动连播时就不用再等 */
    private fun preResolveEpisodes(priority: Int) {
        if (isLive) return
        val order = ArrayList<Int>(urls.size)
        if (priority in urls.indices) order.add(priority)
        for (i in urls.indices) if (i != priority) order.add(i)
        for (i in order) {
            if (!urlsResolved.getOrElse(i) { false }) ensureEpisodeResolved(i)
        }
    }

    private fun beginPlayback(episodes: List<String>, startIndex: Int) {
        if (episodes.isEmpty()) {
            if (isLive) showFatalMessage("没有可播放的地址") else autoSwitchSource(startIndex, 0L)
            return
        }
        // 换了一整季列表：作废旧列表上还在跑的解析任务
        urlsGeneration++
        resolvingIndices.clear()
        resolvingCallbacks.clear()
        pendingSwitchToken = null
        // 记下总集数：首页「继续看」大卡要写「第 6 集 / 共 26 集」。
        // 首页片名和采集站命中名可能不同，两个都记，首页按自己的片名才查得到。
        prefs.saveEpisodeTotal(seriesTitle, episodes.size)
        prefs.saveEpisodeTotal(requestTitle, episodes.size)
        urls = episodes.toMutableList()
        // 点播即使已是 m3u8 直链也要走一遍解析：里面可能嵌着 ppvod 注入的广告分片，
        // 必须经 M3u8Sanitizer 净化。直播不解析（地址走代理，且没有这种广告注入）。
        urlsResolved = BooleanArray(urls.size) { isLive && isDirectMediaUrl(urls[it]) }
        currentIndex = startIndex.coerceIn(0, urls.lastIndex)
        populateActionBar()
        hasError = false
        titleText.setTextColor(Ui.TEXT)
        baseText = labelFor(currentIndex)
        titleText.text = baseText
        bufferingText.text = "正在加载本集…"
        bufferingBox.visibility = View.VISIBLE
        bufferingSpinner.visibility = View.VISIBLE
        preResolveEpisodes(currentIndex)
        val startPos = pendingStartPosition
        ensureEpisodeResolved(currentIndex) { ok ->
            if (isFinishing || isDestroyed) return@ensureEpisodeResolved
            if (ok) {
                setupPlayerAndPlay()
            } else if (!isLive) {
                // 这个源这一集解析不出来：自动换下一个源，位置保持
                pendingStartPosition = startPos
                autoSwitchSource(currentIndex, startPos.coerceAtLeast(0L))
            } else {
                showFatalMessage("播放地址解析失败")
            }
        }
    }

    /** 切集：已解析好的直接 seek；还没解析完的先显示缓冲中，解析完自动跳过去 */
    private fun switchEpisode(index: Int, positionMs: Long = 0L) {
        if (index !in urls.indices) return
        if (index != currentIndex) {
            // 用户主动换了一集：给当前源一次重新证明自己的机会（上次可能只是那一集解析失败）
            triedSources.remove(sourceKey(currentSourceUrl, currentVodId))
            autoSwitchDepth = 0
        }
        val p = player
        if (urlsResolved.getOrElse(index) { false }) {
            pendingSwitchToken = null
            p?.playWhenReady = true
            p?.seekTo(index, positionMs)
            bufferingText.text = "缓冲中…"
            bufferingBox.visibility = View.VISIBLE
            return
        }
        bufferingText.text = "正在加载本集…"
        bufferingBox.visibility = View.VISIBLE
        val token = Any()
        pendingSwitchToken = token
        ensureEpisodeResolved(index) { ok ->
            if (pendingSwitchToken !== token) return@ensureEpisodeResolved
            pendingSwitchToken = null
            if (isFinishing || isDestroyed) return@ensureEpisodeResolved
            if (!ok) {
                bufferingBox.visibility = View.GONE
                if (!isLive) autoSwitchSource(index, 0L) else toast("这一集暂时解析失败，换一集试试")
                return@ensureEpisodeResolved
            }
            val exo = player
            if (exo != null) {
                exo.playWhenReady = true
                exo.seekTo(index, 0L)
            }
        }
    }

    /** 首页直进模式：立刻显示播放器页面，后台按片名找第一个能出分集的片源，再交给分集解析 */
    private fun resolvePendingTitle(title: String) {
        val sources = prefs.sources().filter { it.enabled }
        if (sources.isEmpty()) {
            showFatalMessage("请让家长在设置里配置片源")
            return
        }
        Thread {
            val resolved = runCatching { resolvePlayableSource(title, 0) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (resolved == null) {
                    // 一个源都没出分集：不让人手动返回重选，后台自动重试
                    scheduleAutoRetry()
                    return@runOnUiThread
                }
                val c = resolved.candidate
                currentVodId = c.vodId
                currentSourceUrl = c.sourceUrl
                currentSourceName = c.sourceName
                seriesTitle = c.hitName.ifEmpty { title }
                if (c.pic.isNotEmpty()) coverUrl = c.pic
                if (urls.size <= 1) {
                    itemTitles = List(resolved.episodes.size) { "第${it + 1}集" }
                }
                pendingStartPosition = -1L
                beginPlayback(resolved.episodes, resolved.index)
            }
        }.start()
    }

    /** 还没进到正常播放就失败的提示：停在播放器页面中央 */
    private fun showFatalMessage(msg: String) {
        hasError = true
        bufferingSpinner.visibility = View.GONE
        speedText.visibility = View.GONE
        bufferingText.text = msg
        bufferingBox.visibility = View.VISIBLE
        titleText.visibility = View.VISIBLE
        titleText.text = seriesTitle.ifEmpty { "正在播放" }
        titleText.setTextColor(Ui.TEXT)
    }

    private fun populateActionBar() {
        if (::actionBar.isInitialized) actionBar.removeAllViews()
        playPauseActionBtn = null
        // 大图标优先：上一集 / 大号播放暂停 / 下一集 / 选集 / 倍速 / 小问答 / 返回，
        // 家长用的解码、画幅、重播、刷新排在后面。
        if (urls.size > 1) {
            if (isLive) {
                actionBar.addView(actionButton("上一频道") {
                    switchLiveChannel(-1)
                    showActions()
                })
                actionBar.addView(actionButton("下一频道") {
                    switchLiveChannel(1)
                    showActions()
                })
            } else {
                actionBar.addView(actionButton("上一集") {
                    val target = currentIndex - 1
                    if (target in urls.indices) switchEpisode(target) else toast("已是第一集")
                    showActions()
                })
            }
        }
        if (!isLive) {
            playPauseActionBtn = actionButton("播放", big = true) {
                val p = player
                if (p != null) {
                    if (p.isPlaying) p.pause() else p.play()
                }
                updatePlayPauseIcon()
                showActions()
            }
            actionBar.addView(playPauseActionBtn)
        }
        if (urls.size > 1 && !isLive) {
            actionBar.addView(actionButton("下一集") {
                val target = currentIndex + 1
                if (target in urls.indices) switchEpisode(target) else toast("已是最后一集")
                showActions()
            })
            actionBar.addView(actionButton("选集") { showEpisodePicker() })
        }
        if (!isLive) {
            speedActionBtn = actionButton("倍速 X1.00") { showSpeedMenu() }
            actionBar.addView(speedActionBtn)
            actionBar.addView(actionButton("小问答") {
                if (!prefs.quizEnabled) {
                    toast("互动问答已在设置里关闭")
                } else {
                    // 家长手动出题：同样走 7 秒自动继续，不按也不会卡住
                    showQuiz()
                }
            })
        }
        actionBar.addView(actionButton("返回") { finish() })
        decodeActionBtn = actionButton(decodeLabel()) { showDecodeMenu() }
        actionBar.addView(decodeActionBtn)
        aspectActionBtn = actionButton(aspectLabel()) { showAspectMenu() }
        actionBar.addView(aspectActionBtn)
        actionBar.addView(actionButton("重播") {
            player?.seekTo(currentIndex, 0L)
            player?.play()
            showActions()
        })
        if (!isLive) {
            // 片头片尾标记：播到片头/片尾结束时按一次，这部片以后自动跳
            actionBar.addView(actionButton("记片头") {
                val pos = player?.currentPosition ?: 0L
                if (pos < 3_000L) {
                    toast("片头还没播完，先播到片头结束再标记")
                } else {
                    val sec = (pos / 1000L).toInt()
                    prefs.saveIntroSec(skipTitleKey(), sec)
                    toast("已记住《${skipTitleKey()}》片头 $sec 秒，以后自动跳过")
                }
                showActions()
            })
            actionBar.addView(actionButton("记片尾") {
                val p = player
                val remain = if (p != null) p.duration - p.currentPosition else -1L
                if (p == null || remain <= 0L || remain > 600_000L) {
                    toast("片尾还没出来，播到片尾开始时再标记")
                } else {
                    val sec = (remain / 1000L).toInt()
                    prefs.saveOutroSec(skipTitleKey(), sec)
                    toast("已记住《${skipTitleKey()}》片尾 $sec 秒，以后自动跳过")
                }
                showActions()
            })
            actionBar.addView(actionButton("取消跳过") {
                prefs.clearSkipMarks(skipTitleKey())
                toast("已取消《${skipTitleKey()}》的片头片尾标记（全局设置仍然生效）")
                showActions()
            })
        }
        actionBar.addView(actionButton("刷新") {
            player?.let {
                it.seekTo(currentIndex, it.currentPosition)
                it.prepare()
            }
            toast("已重新加载")
            showActions()
        })
        updatePlayPauseIcon()
    }

    private fun setupPlayerAndPlay() {
        if (player != null) {
            applyMediaItemsToExistingPlayer()
            return
        }
        bufferingText.text = "缓冲中…"
        bufferingSpinner.visibility = View.VISIBLE
        bufferingBox.visibility = View.VISIBLE
        // 直播和点播的缓冲目标不能共用一套。点播 20s/60s 是「多缓一点更稳」，
        // 但芒果这类直播 HLS 的窗口只有 3 个分片（6 秒一段 ≈ 18 秒）：
        // 缓冲目标比整个窗口还大，播放器永远追不上，还得被窗口一路推着走。
        // 直播改成小缓冲（约两个分片），贴着直播边缘走，回边/换台也更快。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLive) 3_000 else 20_000,
                if (isLive) 15_000 else 60_000,
                if (isLive) 800 else 1_500,
                if (isLive) 1_500 else 3_000,
            )
            .build()

        // 分片级磁盘缓存：看过的片段落盘，回拖/重看不再重复下载
        val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("DpadTV-Android")
            .setConnectTimeoutMs(if (isLive) 20_000 else 15_000)
            .setReadTimeoutMs(if (isLive) 30_000 else 15_000)
            // 直播地址大量存在 http→https 的 302 跳转，Media3 默认禁止跨协议重定向，
            // 被拒绝时抛的就是 ERROR_CODE_IO_UNSPECIFIED —— 这是这个错误最常见的一种来源
            .setAllowCrossProtocolRedirects(true)
            .apply {
                // 直播分片走 /api/proxy，需要会话 cookie
                if (cookieHeader.isNotEmpty()) {
                    setDefaultRequestProperties(mapOf("Cookie" to cookieHeader))
                }
            }
        val cacheFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(PlaybackCache.get(this))
            .setUpstreamDataSourceFactory(MeteredDataSource.Factory(httpFactory, netSpeedMeter))
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // 播放列表可能被 M3u8Sanitizer 换成 file:// 的本地净化版（见 M3u8Sanitizer.kt）。
        // 裸 DefaultHttpDataSource 见到 file:// 会把 FileURLConnection 强转 HttpURLConnection，
        // 直接 ClassCastException → ERROR_CODE_IO_UNSPECIFIED，所以最外层按 scheme 分发：
        // file:// 走 FileDataSource（不进缓存、不计网速），http(s) 仍走原来的缓存/计数/自定义 HTTP 链。
        // 直播不挂磁盘缓存：直播分片写进缓存既没用，分片被回收/304 时还会抛 IO 错，
        // 表现出来就是正在看的时候突然 ERROR_CODE_IO_UNSPECIFIED
        val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(
            this,
            if (isLive) MeteredDataSource.Factory(httpFactory, netSpeedMeter) else cacheFactory,
        )
        val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
            dataSourceFactory,
        ).apply {
            if (isLive) {
                // HlsMediaSource 默认把播放起点放在「窗口最老端 + 3×分片时长」，
                // 6 秒分片就是 18 秒 —— 恰好是短窗口的全部内容。一刷新清单就掉出窗口。
                // 改成离直播边缘 2 秒，并允许以 1.5 倍速追赶、0.9 倍速退让
                setLiveTargetOffsetMs(2_000L)
                setLiveMinOffsetMs(1_000L)
                setLiveMaxOffsetMs(8_000L)
                setLiveMinSpeed(0.9f)
                setLiveMaxSpeed(1.5f)
            }
        }

        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setRenderersFactory(buildRenderers())
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { exo ->
                playerView.player = exo
                // 直播恒为 1.0：上回点播开的 1.5 倍不该带到直播里
                exo.setPlaybackSpeed(if (isLive) 1f else prefs.playbackSpeed)
                exo.pauseAtEndOfMediaItems = !prefs.autoNext
                // 调试包挂 EventLogger：直播这种短窗口源出问题时，光一个错误码没法定位，
                // 得知道出错前发生了什么（清单刷新 / 分片加载 / 时间轴变化 / seek）。
                if (com.dpadtv.client.BuildConfig.DEBUG) {
                    exo.addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger())
                }

                exo.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        currentIndex = exo.currentMediaItemIndex
                        hasError = false
                        // 换集后重新计时：新的一集也该在开场两分钟后有一次互动
                        quizPlayedMs = 0L
                        quizLastPos = -1L
                        quizTargetMs = prefs.quizFirstMs.toLong()
                        if (quizShowing) dismissQuiz(false)
                        baseText = labelFor(currentIndex)
                        if (!hasError) {
                            titleText.text = baseText
                            titleText.setTextColor(Ui.TEXT)
                        }
                        bufferingText.text = "缓冲中…"
                        bufferingBox.visibility = View.VISIBLE
                        updateChrome()
                        // 切集时把片名闪一下：不然自动连播时用户不知道放到第几集了
                        flashTitle()
                        if (urls.size > 1 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            toast("自动播放：第 ${currentIndex + 1} 集")
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            liveRetry = 0
                            // 真的播起来了：自动换源/自动重试的计数清零，下次再出问题还能重新自动选源
                            autoSwitchDepth = 0
                            autoRetryCount = 0
                            handler.removeCallbacks(autoRetryRunnable)
                        }
                        val buffering = playbackState == Player.STATE_BUFFERING
                        bufferingBox.visibility = if (buffering) View.VISIBLE else View.GONE
                        speedText.visibility = View.GONE
                        handler.removeCallbacks(speedTick)
                        if (buffering) {
                            bufferingText.text = "缓冲中…"
                            bufferingSpinner.visibility = View.VISIBLE
                            handler.post(speedTick)
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            prefs.clearProgress(currentUrl())
                            // 全部放完后把操作栏亮出来，直接就能选集/换片
                            showActions()
                        }
                        updateChrome()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayPauseIcon()
                        updateChrome()
                        // 缓冲时 isPlaying 同样会变 false：那种时刻只要中央的转圈 + 网速，
                        // 不要把进度条和标题也拉起来。只有用户主动暂停才展示控制条。
                        val pausedByUser = player?.playWhenReady == false
                        if (!isPlaying && pausedByUser && !quizShowing) showProgress()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // 直播的错误基本都不是「台挂了」，而是分片层面的问题（短窗口滑走、
                        // 某个分片的编码数据让解析器翻车、临时抖动）。处理原则只有一条：
                        // 尽快回到直播边缘继续播，别把画面停在错误页上。
                        //
                        // 这里最容易搞错的是重连方式：只调 prepare() 会从「出错的那个位置」
                        // 重新来一遍，而坏分片每次都在同一个位置炸 —— 于是原地重试变成死循环，
                        // 用户看到的就是「一直在重连、就是连不上」。所以必须先 seekToDefaultPosition()
                        // 把位置挪到直播边缘，换个分片重来。
                        if (isLive && !error.errorCodeName.contains("DECODER", true)) {
                            // 404 是「这条线路已经没了」，重试多少次都一样。原来要重试 8 次，
                            // 用户对着黑屏等 35 秒才看到提示；这里直接快速失败。
                            val deadLine = isHttp404(error)
                            val maxRetry = if (deadLine) 0 else 3
                            if (liveRetry >= maxRetry) {
                                showPlaybackError(error)
                                return
                            }
                            liveRetry++
                            // 前两次几乎无感（用户顶多看到一下缓冲圈），从第三次起才提示
                            if (liveRetry >= 2) toast("直播不稳，正在重连（$liveRetry/$maxRetry）…")
                            val delay = if (liveRetry == 1) 250L else (600L * liveRetry).coerceAtMost(4_000L)
                            handler.postDelayed({
                                val p = player ?: return@postDelayed
                                // 不能 setMediaItem：那会把整条频道列表替换成单条，
                                // currentIndex 归零、片名跳回第一个台，上一/下一频道也随之失效
                                p.prepare()
                                runCatching { p.seekToDefaultPosition() }
                                p.playWhenReady = true
                            }, delay)
                            return
                        }
                        if (!isLive) {
                            // 点播出错（源失效/404/超时/编码不支持）：不做任何提示，静默换到同片的其它源，
                            // 并保持当前集数和播放位置。换源也失败会自动重试。
                            val pos = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                            android.util.Log.i(
                                "DpadTVSwitch",
                                "播放出错 ${error.errorCodeName}，自动换源，ep=${currentIndex + 1} pos=$pos",
                            )
                            autoSwitchSource(currentIndex, pos)
                            return
                        }
                        showPlaybackError(error)
                    }

                    /** ExoPlayer 把 HTTP 状态码包在 cause 链里，这里往下找 404 */
                    private fun isHttp404(error: Throwable): Boolean {
                        var c: Throwable? = error
                        var guard = 0
                        while (c != null && guard < 8) {
                            if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException &&
                                c.responseCode == 404
                            ) return true
                            c = c.cause
                            guard++
                        }
                        return false
                    }

                    /** 直播重连次数用尽（或直播解码失败）：把错误摆到画面上 */
                    private fun showPlaybackError(error: PlaybackException) {
                        val msg = when {
                            error.errorCodeName.contains("DECODER", true) ->
                                "解码失败：这个片源可能是 H.265 / 不支持的编码"
                            // 直播重试 3 次都连不上，基本就是台挂了/被地区限制，别甩错误码给用户。
                            // 带上频道名，用户才知道是哪个台的问题，切走了也认得回来
                            isLive -> "${nameOf(currentIndex)} 线路不可用 · 左右键换台 / 返回选台"
                            else -> "播放暂时不可用，正在自动重试…"
                        }
                        hasError = true
                        baseText = msg
                        titleText.text = baseText
                        titleText.setTextColor(if (isLive) Ui.DANGER else Ui.TEXT)
                        bufferingBox.visibility = if (isLive) View.GONE else View.VISIBLE
                        speedText.visibility = View.GONE
                        updateChrome()
                        if (isLive) showActions() else scheduleAutoRetry()
                    }
                })

                val items = urls.map { liveItem(it) }
                // 「从头播放」要真的从头：清掉这一集的历史进度，否则下次还会续播
                if (fromStart) prefs.clearProgress(currentUrl())
                // 自动换源时会带上指定位置（pendingStartPosition），优先用它
                val forced = pendingStartPosition
                pendingStartPosition = -1L
                // 直播没有「上次位置」这回事，别弹「从上次位置继续」
                val resume = if (!isLive && prefs.resumeEnabled && !fromStart) prefs.progressOf(currentUrl()) else 0L
                val threshold = prefs.resumeThresholdSeconds * 1000L
                val startAt = when {
                    forced >= 0L -> forced
                    resume > threshold -> resume
                    else -> 0L
                }
                exo.setMediaItems(items, currentIndex, startAt)
                exo.prepare()
                if (forced < 0L && resume > threshold) {
                    toast("从上次位置继续（${formatTime(resume)}）")
                }
                exo.playWhenReady = true
            }

        updateSpeedAction()
        if (!isLive && kotlin.math.abs(prefs.playbackSpeed - 1f) > 0.01f) {
            toast("当前倍速 ${speedLabel(prefs.playbackSpeed)}（在上键菜单里可改回 X1.00）")
        }
        // 已经看满今天的额度还点进来：不拦着（拦了孩子只会反复点），只轻声提一句
        if (prefs.dailyLimitMinutes > 0 &&
            prefs.todayWatchMs() >= prefs.dailyLimitMinutes * 60_000L
        ) {
            toast("今天已经看满 ${prefs.dailyLimitMinutes} 分钟啦，看完这集就休息吧")
        }
        handler.postDelayed(saveTick, SAVE_INTERVAL_MS)
        handler.post(skipTick)
        updatePlayPauseIcon()
        updateChrome()
        flashTitle()
    }

    /**
     * 自动换源后复用已有播放器：只替换媒体列表，从之前的位置/集数接着播，
     * 不再重建 ExoPlayer（重开会黑屏一下、多一次解码器初始化）。
     */
    private fun applyMediaItemsToExistingPlayer() {
        val exo = player ?: return
        bufferingText.text = "缓冲中…"
        bufferingSpinner.visibility = View.VISIBLE
        bufferingBox.visibility = View.VISIBLE
        speedText.visibility = View.GONE
        handler.removeCallbacks(autoRetryRunnable)
        // 「从头播放」要真的从头：清掉这一集的历史进度
        if (fromStart) prefs.clearProgress(currentUrl())
        val forced = pendingStartPosition
        pendingStartPosition = -1L
        val startAt = if (forced >= 0L) {
            forced
        } else {
            val resume = if (!isLive && prefs.resumeEnabled && !fromStart) prefs.progressOf(currentUrl()) else 0L
            val threshold = prefs.resumeThresholdSeconds * 1000L
            if (resume > threshold) resume else 0L
        }
        exo.setPlaybackSpeed(if (isLive) 1f else prefs.playbackSpeed)
        exo.pauseAtEndOfMediaItems = !prefs.autoNext
        exo.setMediaItems(urls.map { liveItem(it) }, currentIndex, startAt)
        exo.prepare()
        exo.playWhenReady = true
        // 换源成功：问答计时重新开始，避免带着旧源的播放时长
        quizPlayedMs = 0L
        quizLastPos = -1L
        if (quizShowing) dismissQuiz(false)
        updateSpeedAction()
        updatePlayPauseIcon()
        updateChrome()
        flashTitle()
    }

    /* ------------------------------------------------------------ 选集面板 */

    /**
     * 选集面板（参考爱奇艺 / 腾讯视频 TV 端的右侧抽屉）：
     *   · 固定在屏幕右侧，不盖中间画面，也不加全屏黑幕
     *   · 顶部：标题 + 剧名 + 「共 N 集」胶囊
     *   · 超过 30 集自动分段（1-30 / 31-60 …），分段胶囊横向切换
     *   · 剧集卡片：两位数大编号 + 正在播放的集带 ▶ 播放中 标记和珊瑚色描边
     *   · 遥控器焦点：亮黄实心 + 白描边 + 轻微放大，和整机糖果色风格一致
     */
    private fun buildPicker(root: FrameLayout) {
        pickerOverlay = FrameLayout(this).apply {
            // 不加全屏遮罩：遮罩会把画面压暗、挡在中间，选集时看不到演到哪了
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF22C2173.toInt(), 0xF51B1250.toInt()),
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x99FFFFFF.toInt())
            }
            elevation = dp(18).toFloat()
            isFocusable = false
        }
        pickerPanel = panel

        /* ---------------- 顶部：选集 + 剧名 + 集数胶囊 ---------------- */
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        pickerTitle = TextView(this).apply {
            setText("选集")
            setTextSize(22f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
        }
        titleCol.addView(pickerTitle)
        pickerSubtitle = TextView(this).apply {
            setTextSize(12f)
            setTextColor(Ui.TEXT_DIM)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        titleCol.addView(pickerSubtitle)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pickerCountBadge = TextView(this).apply {
            setTextSize(12f)
            setTextColor(Ui.ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = Ui.bg(this@PlayerActivity, 0x33FFC93C, 14)
        }
        header.addView(pickerCountBadge)
        panel.addView(header)

        /* ---------------- 分段胶囊（集数多时才出现） ---------------- */
        pickerGroupBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pickerGroupScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            visibility = View.GONE
            addView(pickerGroupBar)
        }
        panel.addView(
            pickerGroupScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )

        /* ---------------- 剧集卡片网格 ---------------- */
        pickerGrid = GridView(this).apply {
            numColumns = 5
            horizontalSpacing = dp(10)
            verticalSpacing = dp(10)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), dp(6), dp(2), dp(4))
            // 格子焦点样式自己画，不要系统默认的矩形框
            setSelector(ColorDrawable(Color.TRANSPARENT))
            adapter = pickerAdapter()
        }
        pickerGrid.setOnItemClickListener { _, _, position, _ ->
            val index = pickerRangeStart + position
            if (index != currentIndex) {
                switchEpisode(index)
            }
            hideEpisodePicker()
        }
        pickerGrid.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long,
            ) {
                val old = pickerSelectedCell
                if (old != null && old !== view) {
                    val oldIdx = old.tag as? Int
                    if (oldIdx != null) styleEpisodeCell(old, oldIdx, false)
                }
                pickerSelectedCell = view
                if (view != null) {
                    val idx = view.tag as? Int ?: (pickerRangeStart + position)
                    styleEpisodeCell(view, idx, pickerGrid.hasFocus())
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                val old = pickerSelectedCell
                if (old != null) {
                    val oldIdx = old.tag as? Int
                    if (oldIdx != null) styleEpisodeCell(old, oldIdx, false)
                }
                pickerSelectedCell = null
            }
        })
        pickerGrid.setOnFocusChangeListener { _, hasFocus ->
            val cell = pickerSelectedCell
            if (cell != null) {
                val idx = cell.tag as? Int
                if (idx != null) styleEpisodeCell(cell, idx, hasFocus)
            }
        }
        pickerGrid.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_DPAD_UP && ev.action == KeyEvent.ACTION_DOWN &&
                pickerGroupCount() > 1
            ) {
                val pos = pickerGrid.selectedItemPosition
                if (pos == AdapterView.INVALID_POSITION || pos < pickerGrid.numColumns) {
                    // 第一排再往上 = 切到分段胶囊
                    val chip = pickerGroupBar.getChildAt(pickerGroup)
                    if (chip != null) {
                        chip.requestFocus()
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }
        panel.addView(
            pickerGrid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62),
            ).apply { topMargin = dp(6) },
        )

        /* ---------------- 底部按键提示 ---------------- */
        pickerHint = TextView(this).apply {
            setText("方向键 选择  ·  OK 确认  ·  返回 关闭")
            setTextSize(11f)
            setTextColor(Ui.TEXT_FAINT)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        panel.addView(pickerHint)

        // 紧贴右侧：只占右边一列，屏幕中间和左侧画面完全露出来
        // 面板高度跟着实际集数走（WRAP_CONTENT），集数少时不再拖着一大片空底
        pickerOverlay.addView(
            panel,
            FrameLayout.LayoutParams(
                dp(400),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ).apply {
                topMargin = dp(26)
                bottomMargin = dp(94)
                rightMargin = dp(22)
            },
        )
        root.addView(
            pickerOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun pickerGroupCount(): Int =
        ((urls.size + pickerPageSize - 1) / pickerPageSize).coerceAtLeast(1)

    private fun pickerAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount(): Int = (pickerRangeEnd - pickerRangeStart).coerceAtLeast(0)
        override fun getItem(position: Int): Any = pickerRangeStart + position
        override fun getItemId(position: Int): Long = (pickerRangeStart + position).toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            makeEpisodeCell(pickerRangeStart + position)
    }

    /** 一张剧集卡片：两位数大编号（01、02…），正在播放的那一集下方带「▶ 播放中」 */
    private fun makeEpisodeCell(index: Int): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = android.widget.AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62),
            )
            isFocusable = false
            isClickable = false
            tag = index
        }
        val num = TextView(this).apply {
            setText(String.format(java.util.Locale.US, "%02d", index + 1))
            setTextSize(19f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val status = TextView(this).apply {
            setTextSize(9.5f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, dp(3), 0, 0)
        }
        cell.addView(num)
        cell.addView(status)
        styleEpisodeCell(cell, index, false)
        return cell
    }

    /** 正常 / 正在播放 / 遥控器焦点 三种状态共用一套画法，避免样式散落在各处 */
    private fun styleEpisodeCell(cell: View, index: Int, focused: Boolean) {
        val group = cell as? ViewGroup ?: return
        val num = group.getChildAt(0) as? TextView ?: return
        val status = group.getChildAt(1) as? TextView ?: return
        val isCurrent = index == currentIndex
        val bgColor: Int
        val strokeColor: Int
        if (focused) {
            bgColor = Ui.ACCENT
            strokeColor = Color.WHITE
            num.setTextColor(Ui.ON_ACCENT)
            status.setTextColor(Ui.ON_ACCENT)
        } else if (isCurrent) {
            bgColor = 0xFF3B2D91.toInt()
            strokeColor = Ui.CORAL
            num.setTextColor(Ui.ACCENT)
            status.setTextColor(Ui.CORAL)
        } else {
            bgColor = 0xFF2B2073.toInt()
            strokeColor = Ui.STROKE
            num.setTextColor(Ui.TEXT)
            status.setTextColor(Ui.TEXT_DIM)
        }
        status.text = if (isCurrent) "▶ 播放中" else ""
        status.visibility = if (isCurrent) View.VISIBLE else View.INVISIBLE
        cell.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(if (focused) 2 else 1), strokeColor)
        }
        cell.scaleX = if (focused) 1.06f else 1f
        cell.scaleY = if (focused) 1.06f else 1f
    }

    /** 分段胶囊：1-30 / 31-60 …，选中是亮黄实心，焦点是描边 + 放大 */
    private fun refreshPickerGroupChips() {
        pickerGroupBar.removeAllViews()
        val groupCount = pickerGroupCount()
        for (g in 0 until groupCount) {
            val start = g * pickerPageSize + 1
            val end = minOf(urls.size, (g + 1) * pickerPageSize)
            val chip = TextView(this).apply {
                text = "$start-$end"
                setTextSize(13f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(34),
                ).apply { rightMargin = dp(8) }
            }
            fun paintChip(focused: Boolean) {
                val selected = g == pickerGroup
                val bgColor = when {
                    selected -> Ui.ACCENT
                    focused -> Ui.SURFACE_HI
                    else -> 0xFF2B2073.toInt()
                }
                val fgColor = when {
                    selected -> Ui.ON_ACCENT
                    focused -> Ui.ACCENT
                    else -> Ui.TEXT_DIM
                }
                chip.setTextColor(fgColor)
                chip.background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = dp(17).toFloat()
                    setStroke(
                        dp(if (focused) 2 else 1),
                        if (selected || focused) Ui.ACCENT else Ui.STROKE,
                    )
                }
                chip.scaleX = if (focused) 1.05f else 1f
                chip.scaleY = if (focused) 1.05f else 1f
            }
            paintChip(false)
            chip.setOnFocusChangeListener { _, hasFocus -> paintChip(hasFocus) }
            chip.setOnClickListener { selectPickerGroup(g, true) }
            chip.setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.action == KeyEvent.ACTION_DOWN) {
                    focusPickerGrid()
                    true
                } else {
                    false
                }
            }
            pickerGroupBar.addView(chip)
        }
    }

    private fun highlightPickerSelection(rel: Int) {
        if (!pickerGrid.hasFocus()) return
        val child = pickerGrid.getChildAt(rel - pickerGrid.firstVisiblePosition)
        if (child != null) {
            pickerSelectedCell = child
            styleEpisodeCell(child, pickerRangeStart + rel, true)
        }
    }

    private fun focusPickerGrid() {
        pickerGrid.requestFocus()
        if (pickerGrid.selectedItemPosition == AdapterView.INVALID_POSITION &&
            pickerGrid.count > 0
        ) {
            pickerGrid.setSelection(0)
        }
    }

    private fun updatePickerGridHeight() {
        val count = (pickerRangeEnd - pickerRangeStart).coerceAtLeast(0)
        // 最多露 4 行（20 集），再多就在网格里滚动；集数少时面板自动收窄，不空一大块底
        val rows = minOf(((count + 4) / 5).coerceAtLeast(1), 4)
        val lp = pickerGrid.layoutParams as? LinearLayout.LayoutParams ?: return
        lp.height = rows * dp(62) + (rows - 1) * dp(10) + dp(10)
        pickerGrid.layoutParams = lp
    }

    private fun selectPickerGroup(group: Int, focusGrid: Boolean) {
        pickerGroup = group.coerceIn(0, pickerGroupCount() - 1)
        pickerRangeStart = pickerGroup * pickerPageSize
        pickerRangeEnd = minOf(urls.size, pickerRangeStart + pickerPageSize)
        pickerSelectedCell = null
        refreshPickerGroupChips()
        updatePickerGridHeight()
        (pickerGrid.adapter as? BaseAdapter)?.notifyDataSetChanged()
        val rel = if (currentIndex in pickerRangeStart until pickerRangeEnd) {
            currentIndex - pickerRangeStart
        } else 0
        pickerGrid.post {
            pickerGrid.setSelection(rel)
            if (focusGrid) pickerGrid.requestFocus()
            pickerGrid.postDelayed({
                if (focusGrid && pickerGrid.hasFocus()) highlightPickerSelection(rel)
            }, 60)
        }
    }

    private fun showEpisodePicker() {
        if (urls.size <= 1) return
        setActionBarVisible(false)
        pickerTitle.text = "选集"
        val st = seriesTitle.trim()
        pickerSubtitle.text = st.ifEmpty { "选择要看的集数" }
        pickerCountBadge.text = "共 ${urls.size} 集"
        pickerGroupScroll.visibility = if (pickerGroupCount() > 1) View.VISIBLE else View.GONE
        pickerGroup = (currentIndex / pickerPageSize).coerceIn(0, pickerGroupCount() - 1)
        pickerRangeStart = pickerGroup * pickerPageSize
        pickerRangeEnd = minOf(urls.size, pickerRangeStart + pickerPageSize)
        pickerSelectedCell = null
        refreshPickerGroupChips()
        updatePickerGridHeight()
        (pickerGrid.adapter as? BaseAdapter)?.notifyDataSetChanged()
        pickerOverlay.alpha = 0f
        pickerOverlay.visibility = View.VISIBLE
        pickerOverlay.animate().alpha(1f).setDuration(160).start()
        pickerVisible = true
        progressRow.visibility = View.GONE
        handler.removeCallbacks(hideUi)
        val rel = (currentIndex - pickerRangeStart).coerceAtLeast(0)
        pickerGrid.post {
            pickerGrid.setSelection(rel)
            pickerGrid.requestFocus()
            pickerGrid.postDelayed({ highlightPickerSelection(rel) }, 60)
        }
        updateChrome()
    }

    private fun hideEpisodePicker() {
        pickerOverlay.animate().cancel()
        pickerOverlay.visibility = View.GONE
        pickerVisible = false
        showProgress()
    }

    /* ------------------------------------------------------------ 显示逻辑 */

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 片名可见性：出错 / 暂停 / 控制条或操作栏显示中 / 切集后的 3 秒 */
    private fun updateChrome() {
        if (!::titleText.isInitialized) return
        // 互动卡片盖住画面时，底部进度条和片名都不该露在卡片外面
        if (quizShowing) {
            titleText.visibility = View.GONE
            if (::speedBadge.isInitialized) speedBadge.visibility = View.GONE
            return
        }
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        val cardVisible = ::progressRow.isInitialized && progressRow.visibility == View.VISIBLE
        val chromeVisible = cardVisible || isActionBarVisible() || pickerVisible || titleHold > 0
        // 底部卡片已经自带片名，显示卡片时不再重复顶上那枚片名胶囊
        titleText.visibility = if (hasError || ((paused || chromeVisible) && !cardVisible)) View.VISIBLE else View.GONE
        updateSpeedBadge()
    }

    /** 切集时把片名胶囊亮 3 秒，然后交回给 updateChrome 的常态判断 */
    private fun flashTitle() {
        if (!::titleText.isInitialized) return
        titleHold = TITLE_HOLD_MS
        updateChrome()
        handler.removeCallbacks(hideTitle)
        handler.postDelayed(hideTitle, TITLE_HOLD_MS)
    }

    private fun updateSpeedBadge() {
        if (!::speedBadge.isInitialized) return
        // 直播恒 1.0，不显示倍速角标
        if (isLive) {
            speedBadge.visibility = View.GONE
            return
        }
        val s = player?.playbackParameters?.speed ?: prefs.playbackSpeed
        val show = kotlin.math.abs(s - 1f) > 0.01f
        speedBadge.text = speedLabel(s)
        speedBadge.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun updateProgress() {
        val p = player ?: return
        if (::progressTitle.isInitialized) progressTitle.text = progressCardTitle()
        if (::progressSub.isInitialized) {
            if (isLive) {
                progressSub.text = "直播"
            } else if (p.duration > 0) {
                val bufPct = (p.bufferedPosition.coerceAtMost(p.duration) * 100 / p.duration)
                    .toInt().coerceIn(0, 100)
                progressSub.text = "${videoResLabel()} · 已缓冲 $bufPct%"
            } else {
                progressSub.text = "${videoResLabel()} · 正在缓冲"
            }
        }
        if (isLive) {
            // 直播没有可跳转的时间轴：不画进度条，副标题显示「直播」。
            seekBar.visibility = View.GONE
            updatePlayPauseIcon()
            return
        }
        seekBar.visibility = View.VISIBLE
        val dur = p.duration
        // 连续快进时进度条要跟着目标点走，否则按三下右键、条子才挪一下
        val pos = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        if (dur > 0) {
            seekBar.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            // 已缓冲部分画在已播放之后（secondaryProgress）
            seekBar.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt().coerceIn(0, 1000)
            seekBar.currentText = formatTime(pos)
            seekBar.totalText = formatTime(dur)
        } else {
            seekBar.progress = 0
            seekBar.secondaryProgress = 0
            seekBar.currentText = formatTime(pos)
            seekBar.totalText = "--:--"
        }
        seekBar.running = p.isPlaying
        updatePlayPauseIcon()
    }

    /** 卡片顶部片名：优先「剧名 · 第 N 集」，已有集数样式就不重复拼 */
    private fun progressCardTitle(): String {
        if (isLive) {
            return nameOf(currentIndex).ifBlank { seriesTitle.ifEmpty { "正在播放" } }
        }
        val base = seriesTitle.trim().ifEmpty { labelFor(currentIndex) }
        if (urls.size > 1 && !Regex("第.{1,4}集").containsMatchIn(base)) {
            return "$base · 第 ${currentIndex + 1} 集"
        }
        return base
    }

    /** 从当前视频轨道猜一个清晰度标签：1080P / 720P / 480P / 高清 */
    private fun videoResLabel(): String {
        val tracks = player?.currentTracks ?: return "高清"
        for (group in tracks.groups) {
            if (group.type != androidx.media3.common.C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                val h = group.getTrackFormat(i).height
                if (h >= 1000) return "1080P"
                if (h >= 700) return "720P"
                if (h >= 480) return "480P"
                if (h > 0) return "${h}P"
            }
        }
        return "高清"
    }

    /**
     * 自绘进度面板主体：
     *   · 珊瑚红→橙→亮黄渐变播放条 + 柔和外发光，灰色已缓冲段，深灰未播轨道
     *   · 轨道上的小节点圆点、白色发光大圆点
     *   · 圆点上方显示百分比气泡 + 按「加一」头像设计的奔跑小人（两帧轮播）
     *   · 下方左右分别是当前时间与总时长
     */
    private inner class SeekView(context: android.content.Context) : View(context) {
        var max = 1000
        var progress = 0
            set(v) { field = v; invalidate() }
        var secondaryProgress = 0
            set(v) { field = v; invalidate() }
        var currentText = "00:00"
        var totalText = "--:--"
        var running = false

        private val density = resources.displayMetrics.density
        private fun d(v: Float) = v * density
        private val scaled = resources.displayMetrics.scaledDensity
        private val runnerA = android.graphics.BitmapFactory.decodeResource(resources, R.drawable.runner_a)
        private val runnerB = android.graphics.BitmapFactory.decodeResource(resources, R.drawable.runner_b)
        private var phase = 0f
        private var grad: android.graphics.LinearGradient? = null

        private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC444250.toInt()
            setShadowLayer(d(4f), 0f, d(1.5f), 0x99000000.toInt())
        }
        private val bufferPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE09F9EAC.toInt()
        }
        private val playedPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            setShadowLayer(d(7f), 0f, 0f, 0x99FF7659.toInt())
        }
        private val tickPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99000000.toInt()
        }
        private val thumbHaloPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x26FFFFFF
            setShadowLayer(d(10f), 0f, 0f, 0x99FFFFFF.toInt())
        }
        private val thumbPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(d(4f), 0f, d(1f), 0x66000000.toInt())
        }
        private val bubblePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC25232F.toInt()
            setShadowLayer(d(5f), 0f, d(2f), 0x66000000.toInt())
        }
        private val bubbleTextPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 10.5f * scaled
            typeface = Typeface.DEFAULT_BOLD
            textAlign = android.graphics.Paint.Align.CENTER
        }
        private val timeCurrentPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * scaled
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(d(4f), 0f, d(1.5f), 0xCC000000.toInt())
        }
        private val timeTotalPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            textSize = 13f * scaled
            textAlign = android.graphics.Paint.Align.RIGHT
            setShadowLayer(d(4f), 0f, d(1.5f), 0xCC000000.toInt())
        }
        private val timeCurrentStroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xD9000000.toInt()
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = d(2.2f)
            strokeJoin = android.graphics.Paint.Join.ROUND
            textSize = 13f * scaled
            typeface = Typeface.DEFAULT_BOLD
        }
        private val timeTotalStroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xD9000000.toInt()
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = d(2.2f)
            strokeJoin = android.graphics.Paint.Join.ROUND
            textSize = 13f * scaled
            textAlign = android.graphics.Paint.Align.RIGHT
        }
        private val rect = android.graphics.RectF()
        private val dstRect = android.graphics.RectF()

        private val frameHandler = Handler(Looper.getMainLooper())
        private val frameTick = object : Runnable {
            override fun run() {
                if (running && isShown && visibility == View.VISIBLE) {
                    phase += 0.36f
                    if (phase > 62.8f) phase -= 62.8f
                    invalidate()
                }
                frameHandler.postDelayed(this, 45)
            }
        }

        init {
            // 发光需要软件层，控件本身不大，开销可接受
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            frameHandler.removeCallbacks(frameTick)
            frameHandler.post(frameTick)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            frameHandler.removeCallbacks(frameTick)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0) {
                grad = android.graphics.LinearGradient(
                    0f, 0f, w.toFloat(), 0f,
                    intArrayOf(0xFFFF5F62.toInt(), 0xFFFF9B4A.toInt(), 0xFFFFD766.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    android.graphics.Shader.TileMode.CLAMP,
                )
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            if (w <= 0f || max <= 0) return
            val inset = d(17f)
            val l = inset
            val r = w - inset
            val span = (r - l).coerceAtLeast(1f)
            val cy = d(65f)
            val th = d(9f)
            val top = cy - th / 2f
            val bottom = cy + th / 2f
            val tr = th / 2f

            // 轨道底层
            rect.set(l, top, r, bottom)
            canvas.drawRoundRect(rect, tr, tr, trackPaint)

            // 已缓冲段
            val fracB = (secondaryProgress.toFloat() / max).coerceIn(0f, 1f)
            if (fracB > 0f) {
                val bw = (span * fracB).coerceAtLeast(th).coerceAtMost(span)
                rect.set(l, top, l + bw, bottom)
                canvas.drawRoundRect(rect, tr, tr, bufferPaint)
            }

            // 已播放渐变段（带外发光）
            val fracP = (progress.toFloat() / max).coerceIn(0f, 1f)
            if (fracP > 0f) {
                val pw = (span * fracP).coerceAtLeast(th).coerceAtMost(span)
                playedPaint.shader = grad
                rect.set(l, top, l + pw, bottom)
                canvas.drawRoundRect(rect, tr, tr, playedPaint)
            }

            // 轨道上的小节点圆点
            val tickR = d(2.2f)
            for (f in floatArrayOf(0.22f, 0.52f, 0.82f)) {
                canvas.drawCircle(l + span * f, cy, tickR, tickPaint)
            }

            // 圆点位置
            val tx = l + span * fracP
            val thumbR = d(11f)
            val thumbTop = cy - thumbR

            // 百分比气泡（在圆点/小人上方）
            val pct = (fracP * 100f + 0.5f).toInt().coerceIn(0, 100)
            val pctLabel = "$pct%"
            val bwPill = bubbleTextPaint.measureText(pctLabel) + d(20f)
            val bhPill = d(20f)
            val bx = (tx - bwPill / 2f).coerceIn(d(2f), (w - bwPill - d(2f)).coerceAtLeast(d(2f)))
            rect.set(bx, 0f, bx + bwPill, bhPill)
            canvas.drawRoundRect(rect, bhPill / 2f, bhPill / 2f, bubblePaint)
            val bBase = bhPill / 2f - (bubbleTextPaint.descent() + bubbleTextPaint.ascent()) / 2f
            canvas.drawText(pctLabel, bx + bwPill / 2f, bBase, bubbleTextPaint)

            // 小人：站在圆点上，跑动时两帧切换 + 轻微弹跳
            val frame = if (running) {
                if (((phase / Math.PI).toInt() % 2) == 0) runnerA else runnerB
            } else runnerA
            val bounce = if (running) -kotlin.math.abs(kotlin.math.sin(phase)) * d(2.4f) else 0f
            val rh = d(31f)
            val rw = rh
            val rx = (tx - rw / 2f).coerceIn(0f, (w - rw).coerceAtLeast(0f))
            val rBottom = thumbTop + d(1f) + bounce
            dstRect.set(rx, rBottom - rh, rx + rw, rBottom)
            if (frame != null && !frame.isRecycled) {
                canvas.drawBitmap(frame, null, dstRect, null)
            }

            // 圆点（柔光晕 + 白色大圆点）
            canvas.drawCircle(tx, cy, thumbR + d(3.5f), thumbHaloPaint)
            canvas.drawCircle(tx, cy, thumbR, thumbPaint)

            // 底部时间：当前时间左对齐，总时长右对齐；先描边再填白，亮画面也清楚
            val baseY = height - d(4f)
            canvas.drawText(currentText, l, baseY, timeCurrentStroke)
            canvas.drawText(totalText, r, baseY, timeTotalStroke)
            canvas.drawText(currentText, l, baseY, timeCurrentPaint)
            canvas.drawText(totalText, r, baseY, timeTotalPaint)
        }
    }

    /** 无底板文字：自行按布局画一遍「深色描边 + 白色填充」，亮色画面上不靠黑底也清晰 */
    private inner class OutlineTextView(context: android.content.Context) : TextView(context) {
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeJoin = android.graphics.Paint.Join.ROUND
            color = 0xE6000000.toInt()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val l = layout ?: return
            if (l.lineCount <= 0) return
            val raw = l.text
            val line = raw.subSequence(l.getLineStart(0), l.getLineEnd(0)).toString()
            if (line.isEmpty()) return
            val tp = paint
            fillPaint.color = currentTextColor
            fillPaint.textSize = tp.textSize
            fillPaint.typeface = tp.typeface
            strokePaint.textSize = tp.textSize
            strokePaint.typeface = tp.typeface
            val baseY = l.getLineBaseline(0).toFloat() + paddingTop
            val x = paddingLeft.toFloat()
            canvas.drawText(line, x, baseY, strokePaint)
            canvas.drawText(line, x, baseY, fillPaint)
        }
    }

    /** 用 Canvas 画播放/暂停图标，省掉两张 png */
    private fun drawPauseIcon(paused: Boolean): android.graphics.Bitmap {
        val size = dp(22)
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }
        val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC000000.toInt()
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        if (paused) {
            val w = size * 0.19f
            val gap = size * 0.18f
            val top = size * 0.12f
            val l1 = size / 2f - gap / 2f - w
            val r1 = size / 2f - gap / 2f
            val l2 = size / 2f + gap / 2f
            val r2 = size / 2f + gap / 2f + w
            val bot = size - top
            c.drawRect(l1, top, r1, bot, stroke)
            c.drawRect(l2, top, r2, bot, stroke)
            c.drawRect(l1, top, r1, bot, fill)
            c.drawRect(l2, top, r2, bot, fill)
        } else {
            val path = android.graphics.Path()
            path.moveTo(size * 0.26f, size * 0.10f)
            path.lineTo(size * 0.88f, size * 0.5f)
            path.lineTo(size * 0.26f, size * 0.90f)
            path.close()
            c.drawPath(path, stroke)
            c.drawPath(path, fill)
        }
        return bmp
    }

    private fun updatePlayPauseIcon() {
        if (!::playPauseIcon.isInitialized) return
        val playing = player?.isPlaying == true
        playPauseIcon.setImageBitmap(drawPauseIcon(paused = playing))
        playPauseActionBtn?.text = if (playing) "暂停" else "播放"
    }

    private fun formatSpeed(bitsPerSecond: Long): String {
        if (bitsPerSecond <= 0L) return "测速中…"
        val kbps = bitsPerSecond / 1000.0
        return if (kbps < 1000) "${kbps.toInt()} KB/s"
        else String.format(java.util.Locale.US, "%.1f MB/s", kbps / 1000.0)
    }

    /* ------------------------------------------------------------ 控制条 */

    private fun showProgress() {
        progressRow.visibility = View.VISIBLE
        updateProgress()
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        if (!isActionBarVisible() && !pickerVisible) {
            handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
        }
        updateChrome()
    }

    private fun isActionBarVisible(): Boolean =
        ::actionScroll.isInitialized && actionScroll.visibility == View.VISIBLE

    private fun setActionBarVisible(visible: Boolean) {
        if (!::actionScroll.isInitialized) return
        actionScroll.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            actionBar.clearFocus()
        }
    }

    /** 下键 / 菜单键：呼出操作栏，焦点落到第一个按钮 */
    private fun showActions() {
        if (pickerVisible) return
        setActionBarVisible(true)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        updateChrome()
        if (actionBar.childCount > 0) {
            actionBar.post {
                actionBar.getChildAt(0).requestFocus()
            }
        }
        handler.removeCallbacks(hideActions)
        handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
    }

    /**
     * 收起操作栏，控制条退到「只显示进度条」的中间态 —— 也就是按 OK 暂停后那种状态，
     * 4 秒后由 hideUi 把进度条和标题一起收掉。
     *
     * 之前的 bug：菜单键/返回键收起操作栏时只藏了操作栏，而 hideUi 在 showActions()
     * 里被移除后没人再排上，进度条和标题从此常驻屏幕（6 秒超时路径同样中招）。
     */
    private fun collapseToProgress() {
        setActionBarVisible(false)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        handler.removeCallbacks(hideUi)
        handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
        updateChrome()
    }

    private fun actionButton(label: String, big: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Ui.TEXT)
            setTextSize(if (big) 19f else 16f)
            if (big) paint.isFakeBoldText = true
            setPadding(dp(if (big) 34 else 24), dp(if (big) 15 else 13), dp(if (big) 34 else 24), dp(if (big) 15 else 13))
            // 常态磨砂深色胶囊，聚焦 = 亮黄填充 + 深色文字 + 3dp 暖白描边。
            // 视频画面上背景是黑的，反色比细描边更容易在 3 米外看清焦点。
            val normal = Ui.bg(this@PlayerActivity, Ui.GLASS, Ui.R_BTN)
            val focused = Ui.bg(this@PlayerActivity, Ui.ACCENT, Ui.R_BTN, 0, 3, Ui.BRIGHT)
            background = normal
            isFocusable = true
            isFocusableInTouchMode = true
            setOnFocusChangeListener { v, has ->
                v.background = if (has) focused else normal
                (v as TextView).setTextColor(if (has) Ui.ON_ACCENT else Ui.TEXT)
            }
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.rightMargin = dp(12)
            layoutParams = lp
        }

    /** 倍速显示成 X1.00 这种形式（大写 X + 两位小数） */
    private fun speedLabel(v: Float): String =
        "X" + String.format(java.util.Locale.US, "%.2f", v)

    private fun updateSpeedAction() {
        if (!::speedActionBtn.isInitialized) return
        val s = player?.playbackParameters?.speed ?: prefs.playbackSpeed
        speedActionBtn.text = "倍速 " + speedLabel(s)
        updateSpeedBadge()
    }

    /** 把当前值写进按钮标签：不点开菜单也知道现在是「自动解码、适应屏幕」 */
    private fun decodeLabel(): String = "解码 " + when (prefs.decodeMode) {
        1 -> "软解"
        2 -> "硬解"
        else -> "自动"
    }

    private fun aspectLabel(): String = "画幅 " + when (aspectMode) {
        1 -> "裁切"
        2 -> "拉伸"
        else -> "适应"
    }

    private fun showSpeedMenu() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { speedLabel(it) }
        val cur = speeds.indexOfFirst {
            kotlin.math.abs(it - (player?.playbackParameters?.speed ?: 1f)) < 0.01f
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("播放倍速")
            .setSingleChoiceItems(labels.toTypedArray(), cur.coerceAtLeast(-1)) { d, which ->
                player?.setPlaybackSpeed(speeds[which])
                prefs.playbackSpeed = speeds[which]
                updateSpeedAction()
                d.dismiss()
                showProgress()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDecodeMenu() {
        val names = arrayOf("自动（推荐）", "强制软解", "强制硬解")
        android.app.AlertDialog.Builder(this)
            .setTitle("解码方式（下次打开视频生效）")
            .setSingleChoiceItems(names, prefs.decodeMode.coerceIn(0, 2)) { d, which ->
                prefs.decodeMode = which
                decodeActionBtn.text = decodeLabel()
                d.dismiss()
                toast("已设为：${names[which]}，重新打开视频生效")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAspectMenu() {
        val names = arrayOf("适应屏幕", "裁切铺满", "拉伸铺满")
        android.app.AlertDialog.Builder(this)
            .setTitle("显示比例")
            .setSingleChoiceItems(names, aspectMode) { d, which ->
                aspectMode = which
                playerView.resizeMode = when (which) {
                    1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                aspectActionBtn.text = aspectLabel()
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解 */
    private fun buildRenderers(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val mode = prefs.decodeMode
        if (mode != 0) {
            factory.setMediaCodecSelector { mime, secure, tunneling ->
                val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
                if (mode == 1) {
                    all.filterNot { it.hardwareAccelerated }
                } else {
                    all.filter { it.hardwareAccelerated }.ifEmpty { all }
                }
            }
        }
        return factory
    }

    /* ------------------------------------------------------------ 进度与退出 */

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0)
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        val raw = base + deltaMs
        val target = if (dur > 0) raw.coerceIn(0, dur) else raw.coerceAtLeast(0)
        pendingSeek = target
        p.seekTo(target)
        handler.removeCallbacks(clearPendingSeek)
        handler.postDelayed(clearPendingSeek, 1_500)
        showProgress()
        flashSeekHint(target, deltaMs)
    }

    /** 快进/快退时在屏幕正中给出「跳了多少、落到几分几秒」——底部小字 3 米外看不清 */
    private fun flashSeekHint(targetMs: Long, deltaMs: Long) {
        if (!::seekHint.isInitialized) return
        val secs = kotlin.math.abs(deltaMs) / 1000
        val arrow = if (deltaMs >= 0) "▶▶" else "◀◀"
        val action = if (deltaMs >= 0) "快进" else "快退"
        seekHint.text = "$arrow  $action $secs 秒    " + formatTime(targetMs)
        seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHint)
        handler.postDelayed(hideSeekHint, 900L)
    }

    /**
     * 构造播放条目。直播必须显式声明是 HLS：
     * 直播走 /api/proxy?url=... 之后地址里没有 .m3u8 后缀，ExoPlayer 判断不出格式，
     * 会当普通文件去解，报 UnrecognizedInputFormatException（表现就是一播就"流中断"）。
     */
    private fun liveItem(url: String): MediaItem {
        val builder = MediaItem.Builder().setUri(url)
        val lower = url.lowercase()
        // 服务端 /api/m3u8?url=... 代理地址路径里没有 .m3u8 后缀，ExoPlayer 会误判成普通文件；
        // 统一按内容识别：只要 URL 命中 m3u8 特征（含代理接口）或本身就是 m3u8 直链，就显式声明 HLS。
        val hls = isLive || lower.contains(".m3u8") || lower.contains("/api/m3u8?") || lower.contains("/m3u8?")
        if (hls) builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    private fun currentUrl(): String = urls.getOrNull(currentIndex).orEmpty()

    private fun labelFor(index: Int): String {
        // 有逐项标题（直播的频道名 / 分集标题）时优先用它，切台后片名才会跟着变
        val own = itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() }
        if (own != null) {
            return if (urls.size > 1) "$own · ${index + 1}/${urls.size}" else own
        }
        if (urls.size <= 1) return seriesTitle.ifEmpty { "正在播放" }
        return "$seriesTitle · 第 ${index + 1}/${urls.size} 集"
    }

    /** 列表里某一项的纯名字（不加序号），切台 toast 用 */
    private fun nameOf(index: Int): String =
        itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() } ?: seriesTitle

    /**
     * 直播切台。播放列表在直播场景下就是频道列表（MainActivity.playLive 传的整表），
     * 所以直接 seekTo + prepare 即可；切台后重试计数清零，别把上一个台的失败次数带过来。
     */
    private fun switchLiveChannel(delta: Int) {
        val p = player ?: return
        val target = currentIndex + delta
        if (target !in urls.indices) {
            toast(if (delta > 0) "已是最后一个频道" else "已是第一个频道")
            return
        }
        liveRetry = 0
        hasError = false
        titleText.setTextColor(Ui.TEXT)
        // 只 seekTo：播放器已 prepared，切 item 会自动重新准备。
        // 再补一次 prepare() 会把刚发起的加载取消掉重建，HLS 加载器会抛
        // UnexpectedLoaderException: IllegalArgumentException（表面又是「流中断」）
        p.playWhenReady = true
        p.seekTo(target, 0L)
        bufferingBox.visibility = View.VISIBLE
        toast(if (delta > 0) "下一个频道：${nameOf(target)}" else "上一个频道：${nameOf(target)}")
        showProgress()
    }

    /** 历史标题：剧名 + 当前集数；单集影片只存片名 */
    private fun buildHistoryTitle(): String {
        val base = seriesTitle.ifBlank { labelFor(currentIndex) }
        if (isLive || urls.size <= 1) return base
        // itemTitles 可能是「第1集」，也可能自带「· 2/14」；统一成简洁的「第N集」
        return if (Regex("第.{1,4}集").containsMatchIn(base)) {
            base
        } else {
            "$base · 第${currentIndex + 1}集"
        }
    }

    private fun persistProgress() {
        // 直播不记进度/历史：位置对直播没有意义，还会让下次进来续播
        if (isLive) return
        val p = player ?: return
        if (p.isPlaying || p.playbackState == Player.STATE_READY) {
            val url = currentUrl()
            if (url.isEmpty()) return
            prefs.saveProgress(url, p.currentPosition)
            if (p.currentPosition > 5_000L) {
                prefs.upsertHistory(
                    HistoryEntry(
                        // 历史标题要存「剧名 · 第N集」，不能只存「第2集 · 2/14」：
                        // 否则首页大图会变成「第2集 · 2/14」，家长根本不知道是哪部动画。
                        title = buildHistoryTitle(),
                        playUrl = url,
                        positionMs = p.currentPosition,
                        durationMs = p.duration.coerceAtLeast(0L),
                        updatedAt = System.currentTimeMillis(),
                        cover = coverUrl,
                    ),
                )
            }
        }
    }

    /** 超过一小时要显示 1:23:20，否则「83:20」这种分钟数会让人读不出来 */
    private fun formatTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", m, s)
        }
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 播放器和主界面共用同一套按键音，进播放页手感不断档
        UiSound.onKey(event)
        // 互动问答期间返回键 = 提前结束互动，接着看
        if (quizShowing && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) dismissQuiz(true)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 互动卡片盖在画面上时，遥控器其它键一律不响应，避免误触暂停/快进
        if (quizShowing) return true
        // 选集面板打开时：返回键收起，其余（方向键 / OK）全部交给网格
        if (pickerVisible) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU ||
                    keyCode == KeyEvent.KEYCODE_M)
            ) {
                hideEpisodePicker()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        val p = player ?: return super.onKeyDown(keyCode, event)

        // 操作栏打开时：按键全部交给菜单（按钮可聚焦、可点击）
        if (isActionBarVisible()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                handler.removeCallbacks(hideActions)
                handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
                when (keyCode) {
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_M,
                    -> {
                        collapseToProgress()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // 已经在操作栏上，再按下键就收起
                        collapseToProgress()
                        return true
                    }
                }
            }
            return false
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE,
            -> {
                if (p.isPlaying) p.pause() else p.play()
                showProgress()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                // 直播没有倍速：上键和一众「呼出操作栏」的键一样用
                if (isLive) {
                    showActions()
                    toast("直播不支持倍速")
                } else {
                    showSpeedMenu()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                showActions()
                true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                showActions()
                true
            }
            // 步长取自「播放设置」：原来这里写死 10/15 秒，那个设置项其实一直是失效的
            // 直播不能跳转（没有可比对的时间轴），左右键改成切台，正好对上电视遥控器的习惯
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isLive) switchLiveChannel(1) else seekBy(seekStepMs)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isLive) switchLiveChannel(-1) else seekBy(-seekStepMs)
                true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isLive) switchLiveChannel(1) else seekBy(seekStepMs * 3)
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isLive) switchLiveChannel(-1) else seekBy(-seekStepMs * 3)
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (p.hasNextMediaItem()) {
                    p.seekToNextMediaItem()
                    showProgress()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (p.hasPreviousMediaItem()) {
                    p.seekToPreviousMediaItem()
                    showProgress()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    /* ---------------------------------------------------------- 看动画互动问答 */

    /**
     * 只累计「真正在播」的毫秒数：暂停、缓冲、拖动进度条造成的跳变都不算。
     * 这样一集 13 分钟，第一次互动稳定落在看满 2 分钟时，而不是按片长位置硬触发。
     */
    private fun trackQuiz() {
        val p = player ?: return
        if (isLive || quizShowing || !prefs.quizEnabled) {
            quizLastPos = if (p.isPlaying) p.currentPosition else -1L
            return
        }
        val pos = p.currentPosition
        val last = quizLastPos
        quizLastPos = pos
        if (!p.isPlaying) return
        val delta = pos - last
        if (delta in 1..1_500L) quizPlayedMs += delta
        if (quizPlayedMs >= quizTargetMs) showQuiz()
    }

    private val quizCountdownTick = object : Runnable {
        override fun run() {
            if (!quizShowing || quizAnswered) return
            val autoMs = prefs.quizAutoMs.toLong()
            val left = autoMs - (android.os.SystemClock.elapsedRealtime() - quizCountdownStart)
            quizCountBar?.progress = (left.coerceAtLeast(0L) * 100 / autoMs).toInt()
            quizTimerText?.text = "${((left.coerceAtLeast(0L) + 999) / 1000)} 秒后自动继续"
            if (left <= 0L) {
                // 没人按键：直接收掉卡片，无缝接着播
                dismissQuiz(true)
            } else {
                handler.postDelayed(this, 100)
            }
        }
    }

    /** 独立于控制条常驻的计时器：控制条 4 秒后自动收起，互动不能跟着停 */
    private val quizTick = object : Runnable {
        override fun run() {
            trackQuiz()
            handler.postDelayed(this, 500)
        }
    }

    /** 暂停播放，弹出「加一，加一，这是几？」；卡片出现即开始 7 秒自动继续倒计时 */
    private fun showQuiz() {
        val p = player ?: return
        if (quizShowing || isLive || !prefs.quizEnabled) return
        quizShowing = true
        quizAnswered = false
        quizWasPlaying = p.isPlaying
        p.pause()
        currentFocus?.clearFocus()
        // 把控制条收干净：互动期间只留卡片，别让进度条从卡片底下露出来
        progressRow.visibility = View.GONE
        setActionBarVisible(false)
        titleText.visibility = View.GONE
        bufferingBox.visibility = View.GONE
        quizNumber = (1..9).random()
        ensureQuizOverlay()

        quizBubble?.text = "加一，加一，这是几？"
        quizNumberText?.apply {
            text = "?"
            setTextColor(Ui.TEXT_DIM)
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            rotationY = 0f
            cameraDistance = dp(1600).toFloat()
        }
        quizFlipCard?.rotationY = 0f
        quizDots?.removeAllViews()
        populateQuizOptions()
        quizCountBar?.progress = 100
        quizCountBar?.visibility = View.VISIBLE
        quizTimerText?.visibility = View.VISIBLE
        quizTimerText?.text = "7 秒后自动继续"

        val ov = quizOverlay ?: return
        ov.visibility = View.VISIBLE
        ov.alpha = 0f
        ov.animate().alpha(1f).setDuration(200).start()
        // 倒计时从卡片出现那一刻就开始：家长不按键也不会卡住孩子看动画
        quizCountdownStart = android.os.SystemClock.elapsedRealtime()
        handler.removeCallbacks(quizCountdownTick)
        handler.post(quizCountdownTick)
        playQuizAudio(R.raw.interact_intro) { revealQuizNumber() }
        // 焦点落到第一个选项上：遥控器按 OK 就能作答
        quizOptions?.post { quizOptions?.getChildAt(0)?.requestFocus() }
    }

    /** 童声播完「这是几」之后，才把数字翻出来，孩子有时间先听问题 */
    private fun revealQuizNumber() {
        if (!quizShowing) return
        quizBubble?.text = "这是几呀？"
        val tv = quizNumberText ?: return
        val cardView = quizFlipCard ?: tv
        // 翻牌：整张牌先向外转 90° 变成一条线，再翻回正面露出数字
        cardView.rotationY = 0f
        cardView.animate()
            .rotationY(90f)
            .setDuration(160)
            .withEndAction {
                if (!quizShowing) return@withEndAction
                tv.text = quizNumber.toString()
                tv.setTextColor(Ui.SUN)
                cardView.rotationY = -90f
                cardView.animate()
                    .rotationY(0f)
                    .setDuration(300)
                    .setInterpolator(OvershootInterpolator(0.8f))
                    .start()
                populateDots(quizNumber)
                UiSound.ok()
            }
            .start()
    }

    /** 家长按键作答：立刻给鼓励，1.4 秒后自动继续播放 */
    private fun answerQuiz(correct: Boolean) {
        if (!quizShowing || quizAnswered) return
        quizAnswered = true
        handler.removeCallbacks(quizCountdownTick)
        quizCountBar?.visibility = View.GONE
        quizTimerText?.visibility = View.GONE
        quizBubble?.text = if (correct) "答对啦，真棒！" else "差一点，我们继续看动画！"
        UiSound.ok()
        handler.postDelayed({ dismissQuiz(true) }, QUIZ_FEEDBACK_MS)
    }

    /** 三个选项：正确答案 + 两个干扰项，顺序打乱 */
    private fun populateQuizOptions() {
        val row = quizOptions ?: return
        row.removeAllViews()
        val wrong = (1..9).filter { it != quizNumber }.shuffled().take(2)
        val opts = (wrong + quizNumber).shuffled()
        opts.forEach { n ->
            val normal = Ui.bg(this, Ui.SURFACE_HI, Ui.R_BTN)
            val focused = Ui.bg(this, Ui.ACCENT, Ui.R_BTN, 0, 3, Ui.BRIGHT)
            val btn = TextView(this).apply {
                text = n.toString()
                setTextSize(26f)
                gravity = Gravity.CENTER
                paint.isFakeBoldText = true
                setTextColor(Ui.TEXT)
                background = normal
                isFocusable = true
                isFocusableInTouchMode = true
                setOnFocusChangeListener { v, has ->
                    v.background = if (has) focused else normal
                    (v as TextView).setTextColor(if (has) Ui.ON_ACCENT else Ui.TEXT)
                }
                setOnClickListener { answerQuiz(n == quizNumber) }
            }
            row.addView(btn, LinearLayout.LayoutParams(dp(104), dp(58)).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
            })
        }
    }

    private fun dismissQuiz(resume: Boolean) {
        if (!quizShowing) return
        quizShowing = false
        quizAnswered = false
        handler.removeCallbacks(quizCountdownTick)
        stopQuizAudio()
        val ov = quizOverlay
        if (ov != null && ov.visibility == View.VISIBLE) {
            ov.animate().alpha(0f).setDuration(160).withEndAction {
                ov.visibility = View.GONE
                ov.alpha = 1f
            }.start()
        }
        quizPlayedMs = 0L
        quizLastPos = -1L
        quizTargetMs = prefs.quizEveryMs.toLong()
        if (resume && quizWasPlaying) player?.play()
        updateChrome()
    }

    private fun playQuizAudio(resId: Int, onDone: () -> Unit) {
        stopQuizAudio()
        val mp = try {
            MediaPlayer.create(this, resId)
        } catch (_: Exception) {
            null
        }
        if (mp == null) {
            // 音频资源万一解不出来也不能把流程卡住：按台词时长往下走
            handler.postDelayed(onDone, 3_200L)
            return
        }
        quizAudio = mp
        var finished = false
        mp.setOnCompletionListener {
            if (finished) return@setOnCompletionListener
            finished = true
            stopQuizAudio()
            onDone()
        }
        mp.setOnErrorListener { _, _, _ ->
            if (!finished) {
                finished = true
                stopQuizAudio()
                handler.postDelayed(onDone, 300L)
            }
            true
        }
        mp.start()
    }

    private fun stopQuizAudio() {
        val mp = quizAudio ?: return
        quizAudio = null
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.release() }
    }

    private fun populateDots(n: Int) {
        val row = quizDots ?: return
        row.removeAllViews()
        val colors = intArrayOf(Ui.CORAL, Ui.SUN, Ui.SKY, Ui.PURPLE, Ui.PINK, Ui.OK)
        for (i in 0 until n) {
            val dot = View(this).apply {
                background = Ui.bg(this@PlayerActivity, colors[i % colors.size], 8)
            }
            row.addView(dot, LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            })
        }
    }

    /** 互动卡片只建一次；后面每次换数字只改内容，不重复 inflate */
    private fun ensureQuizOverlay() {
        if (quizOverlay != null) return

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(40), dp(28), dp(40), dp(26))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Ui.SURFACE_HI, Ui.SURFACE),
            ).apply {
                cornerRadius = dp(28).toFloat()
                setStroke(dp(3), Ui.ACCENT)
            }
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            background = Ui.bg(this@PlayerActivity, Ui.SURFACE, 30)
        }
        head.addView(avatar, LinearLayout.LayoutParams(dp(58), dp(58)))
        val nameBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        nameBox.addView(TextView(this).apply {
            text = "加一"
            setTextSize(21f)
            setTextColor(Ui.TEXT)
            paint.isFakeBoldText = true
        })
        head.addView(nameBox)
        card.addView(head, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        val bubble = TextView(this).apply {
            text = "加一，加一，这是几？"
            setTextSize(30f)
            setTextColor(Ui.TEXT)
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
            setPadding(0, dp(18), 0, dp(2))
            maxLines = 2
        }
        card.addView(bubble)

        val number = TextView(this).apply {
            text = "?"
            setTextSize(116f)
            setTextColor(Ui.SUN)
            gravity = Gravity.CENTER
            includeFontPadding = false
            paint.isFakeBoldText = true
        }
        val flipCard = FrameLayout(this).apply {
            background = Ui.bg(this@PlayerActivity, Ui.SURFACE_HI, 24, 0, 3, 0x99FFC93C.toInt())
            clipToOutline = true
            elevation = dp(6).toFloat()
            cameraDistance = dp(2400).toFloat()
        }
        flipCard.addView(number, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER,
        ))
        card.addView(flipCard, LinearLayout.LayoutParams(dp(300), dp(208)).apply {
            topMargin = dp(8)
            bottomMargin = dp(16)
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(6))
        }
        card.addView(dots, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        // 家长可按键作答的三个选项；不按也不会卡住，7 秒后自动继续
        val options = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        card.addView(options, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        val timer = TextView(this).apply {
            text = "7 秒后自动继续"
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.CENTER
        }
        card.addView(timer)

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.SUN)
            progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            minimumHeight = dp(6)
        }
        card.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(6),
        ).apply { topMargin = dp(10) })

        val ov = FrameLayout(this).apply {
            setBackgroundColor(0xDF0E0838.toInt())
            isClickable = true
            visibility = View.GONE
        }
        ov.addView(card, FrameLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        rootView.addView(ov, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        quizOverlay = ov
        quizBubble = bubble
        quizNumberText = number
        quizDots = dots
        quizCountBar = bar
        quizTimerText = timer
        quizOptions = options
        quizFlipCard = flipCard
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(quizTick)
        handler.post(quizTick)
    }

    override fun onStop() {
        super.onStop()
        // 退到后台时把互动收掉，别让童声在后台继续念
        if (quizShowing) dismissQuiz(false)
        handler.removeCallbacks(quizTick)
        persistProgress()
        player?.pause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(saveTick)
        handler.removeCallbacks(skipTick)
        handler.removeCallbacks(uiTick)
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(speedTick)
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(clearPendingSeek)
        handler.removeCallbacks(hideSeekHint)
        handler.removeCallbacks(hideTitle)
        handler.removeCallbacks(quizCountdownTick)
        handler.removeCallbacks(quizTick)
        stopQuizAudio()
        resolverPool?.shutdownNow()
        resolverPool = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
