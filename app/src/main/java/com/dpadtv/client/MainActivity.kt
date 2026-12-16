package com.dpadtv.client

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 原生客户端主界面。刻意不用 XML 布局、不引 AppCompat/Leanback：
 * 只用框架控件，D-pad 焦点是系统原生支持的，老设备上行为最可预测。
 *
 * 屏幕：设置 → 片源 → 首页（搜索 + 结果）→ 详情（选集）→ 播放器（独立 Activity）
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var api: Api
    private lateinit var imageLoader: ImageLoader
    private lateinit var root: FrameLayout
    /** 内置 Tailscale 隧道（可选）：就绪后把 NAS 请求改走本地端口，失败静默回退公网。 */
    private var tunnel: TunnelManager? = null
    /** 未启用隧道时的公网/内网服务器地址，隧道掉线时回退到这里。 */
    private var fallbackBaseUrl: String = ""

    /**
     * 首页强制置顶的 12 部动画。顺序固定，封面走内置资源，不依赖服务端推荐接口是否返回它们。
     * cover 字段以 "pin:" 开头，渲染时直接映射到本地 drawable。
     */
    private val pinnedAnimeSpecs = listOf(
        "小鸡Jaki和它的朋友" to "pin:13",
        "小鸡JaKi在哪儿" to "pin:01",
        "宝贝多米" to "pin:02",
        "工程车乐园" to "pin:03",
        "趣趣知知鸟" to "pin:04",
        "天线宝宝" to "pin:05",
        "花园宝宝" to "pin:06",
        "尼欧欧" to "pin:07",
        "瑞奇宝宝" to "pin:08",
        "玛莎和熊" to "pin:09",
        "宝贝赳赳" to "pin:10",
        "彩泥小精灵" to "pin:11",
        "依娜和恰恰" to "pin:12",
    )

    private val pinnedCoverRes = mapOf(
        "pin:13" to R.drawable.pin_13,
        "pin:01" to R.drawable.pin_01,
        "pin:02" to R.drawable.pin_02,
        "pin:03" to R.drawable.pin_03,
        "pin:04" to R.drawable.pin_04,
        "pin:05" to R.drawable.pin_05,
        "pin:06" to R.drawable.pin_06,
        "pin:07" to R.drawable.pin_07,
        "pin:08" to R.drawable.pin_08,
        "pin:09" to R.drawable.pin_09,
        "pin:10" to R.drawable.pin_10,
        "pin:11" to R.drawable.pin_11,
        "pin:12" to R.drawable.pin_12,
    )

    /** 置顶条目的大图用横版剧照，避免竖版海报铺满 hero 时过度裁切发糊；没配横版就用竖版 */
    private val pinnedHeroRes = mapOf(
        "pin:13" to R.drawable.pin_hero_13,
        "pin:01" to R.drawable.pin_hero_01,
    )

    private fun pinNormTitle(s: String): String =
        s.lowercase().replace(Regex("""[\s:：·・,，.。!！?？\-—_()（）\[\]【】]"""), "")

    /** 当前生效的清单（本地 last-good 缓存，启动时同步读一次） */
    private var manifest: Manifest? = null

    /** 首页动画推荐统一入口：指定动画固定置顶，后面的服务端推荐照原顺序保留。
     *
     *  内置的 12 部是硬性要求，永远排最前、顺序固定；清单 home.pinned 可以覆盖其中某一部的
     *  封面/搜索词/横版大图，也可以追加自己的置顶（接在 12 部之后、其它推荐之前）。
     *  清单没给、给了空数组、或者解析失败，都不会让这 12 部消失。 */
    private fun applyPinnedAnime(type: String, items: List<DoubanItem>): List<DoubanItem> {
        if (type != "anime") return items
        val fromManifest = manifest?.home?.pinned.orEmpty().associateBy { pinNormTitle(it.title) }
        val specs = ArrayList<Triple<String, String, ManifestPinned?>>()
        val seen = HashSet<String>()
        pinnedAnimeSpecs.forEach { (title, cover) ->
            val key = pinNormTitle(title)
            seen.add(key)
            val m = fromManifest[key]
            specs.add(Triple(m?.title ?: title, m?.cover ?: cover, m))
        }
        manifest?.home?.pinned.orEmpty().take(12).forEach { p ->
            if (seen.add(pinNormTitle(p.title))) specs.add(Triple(p.title, p.cover, p))
        }
        val pinnedNorms = specs.map { pinNormTitle(it.first) }.toSet()
        val rest = items.filter { pinNormTitle(it.title) !in pinnedNorms }
        val pinned = specs.map { (title, cover, spec) ->
            DoubanItem(
                title = title,
                cover = cover,
                rating = "",
                keyword = spec?.keyword.orEmpty().ifBlank { title },
                hero = spec?.hero.orEmpty(),
            )
        }
        return pinned + rest
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    private var lastResults: List<SearchItem> = emptyList()
    private var recommendItems: List<DoubanItem> = emptyList()
    private var liveChannels: List<Channel> = emptyList()
    private var liveChannelSource: String = ""

    /** 频道测活结果：url -> 能不能连上。换源时清空 */
    private val liveProbeResult = mutableMapOf<String, Boolean>()

    /** 只看测活通过的频道 */
    private var liveOnlyAlive = false

    /** 收藏夹视图：不区分直播源，列出全部收藏 */
    private var liveShowFavorites = false

    /** 当前列表里显示的频道 */
    private var liveShown: List<Channel> = emptyList()
    /** 排序后实际渲染的行，左右键要靠它把「当前行」翻回频道 */
    private var liveSorted: List<Channel> = emptyList()
    private var liveListView: ListView? = null
    /** 列表当前焦点所在的行号（selectedItemPosition 会因数据刷新失效，自己记一份） */
    private var livePos = 0
    private var mediaType = "anime"
    private var recommendPage = 0
    private var recommendTag = "动漫"
    private var recommendLoaded = false
    /** 首页当前网格：后台静默刷新推荐后直接 notifyDataSetChanged，不用整页重建 */
    private var recommendGrid: android.widget.GridView? = null
    /** 首页海报行高缓存：整页 ScrollView 里 GridView 不滚动，需要自己算总高度 */
    private var homePosterRowHeightPx = 0
    /** 片名 → 角标文案（「第 6 集」）：海报卡角标只写真实数据，看过才有 */
    private var homeEpisodeBadges: Map<String, String> = emptyMap()
    /** 分类 → 本次进程里已拉到的列表：来回切分类先秒出缓存，再后台刷新 */
    private val categoryCache = HashMap<String, List<DoubanItem>>()
    private var selectedPosterCell: View? = null
    private var isLoadingMore = false
    private var noMoreRecommend = false
    private var suppressAutoLoad = false
    private var pendingGridSelection = -1
    private var lastVisibleIndex = 0
    private var liveGroupFilter = ""
    private var sourceFilter = ""
    /** 搜索框里还没提交的文字，用于页面重建时恢复 */
    private var searchDraft = ""
    private var busyView: TextView? = null
    /** 首页右上角更新胶囊的容器：检测是异步的，结果回来时要能就地把胶囊插进去 */
    private var capsuleHost: LinearLayout? = null
    /** 首页顶栏这次画出来时有没有带更新胶囊（清单晚到时靠它决定要不要重画） */
    private var homeCapsuleShown = false
    /** 设置页页脚（版本号 + 有没有新版本），检测结果回来时同样要就地刷新 */
    private var footerView: TextView? = null

    /** 当前界面名，用于实现遥控器 BACK 的层级回退（否则任何界面按返回都会直接退出应用）。 */
    private var currentScreen = "setup"
    /** 设置页是否展开「服务器连接」区块。已连接时默认收起（低频操作不占首屏） */
    private var setupShowFields = false
    private val REQ_PICK_JSON = 1001
    private val REQ_STORAGE = 1002

    /* ---------------------------------------------------------- 焦点视觉 */

    // 电视上最致命的问题就是「看不出焦点在哪」。统一用高对比度方案：
    // 聚焦 = 2dp 亮蓝描边 + 轻微放大。颜色全部取自 Ui，避免各处手写近似色。
    private val ACCENT = Ui.ACCENT
    private val BRIGHT = Ui.BRIGHT
    private val INK = Ui.ON_ACCENT
    private val TEXT_COLOR = Ui.TEXT
    private val PANEL = Ui.SURFACE_HI
    private val BRIGHTER_TEXT = Ui.TEXT

    /**
     * 给任意可聚焦控件装上焦点视觉。
     *
     * 关键点（踩过坑）：海报格子整块被 ImageView 占满，如果只改 background，
     * 焦点色会被图片盖住 —— 真机上看起来就是「焦点还是黑的」。
     * 所以额外用 **foreground** 画一圈亮色描边，它画在内容之上，
     * 图片加载成功、失败、纯色占位都能看见焦点。
     *
     * 另外用 InsetDrawable 内缩 3dp，让相邻按钮/行之间天然有缝，
     * 不会因为 LinearLayout 没设 margin 而连成一片。
     *
     * @param textView 需要跟着变色的文字（控件本身就是文字时传它自己）
     * @param focusedBg 聚焦时的填充色（主按钮本身就是蓝色，需要更亮一档才看得出变化）
     */
    private fun applyFocusStyle(
        view: View,
        normalBg: Int,
        textView: TextView? = null,
        normalText: Int = TEXT_COLOR,
        focusedBg: Int = ACCENT,
        onFocusChanged: ((Boolean) -> Unit)? = null,
        focusScale: Float = 1.03f,
        inset: Int = 3,
        focusedOutline: Int = ACCENT,
        radiusDp: Int = Ui.R_BTN,
    ) {
        val radius = radiusDp
        val normal = InsetDrawable(
            GradientDrawable().apply {
                setColor(normalBg)
                cornerRadius = dp(radius).toFloat()
            },
            dp(inset),
        )
        // 焦点态 = 原填充 + 2dp 亮色描边。描边放在背景里而不是 foreground：
        // 实测 Button 上 foreground 不渲染（放大截图里 5 个按钮完全一样），
        // 画进背景则一定能画出来，卡片和按钮也就能共用同一套样式。
        //
        // 描边从早期的 5dp 收到 2dp：5dp 在 1080p 电视上像一圈「相框」，
        // 反而盖住了控件本身的边界；2dp 足够在 3 米外看清，也更接近成品应用的手感。
        val focused = InsetDrawable(
            GradientDrawable().apply {
                setColor(normalBg)
                cornerRadius = dp(radius).toFloat()
                setStroke(dp(2), focusedOutline)
            },
            dp(inset),
        )

        // View.setBackground() 会用背景 drawable 的 padding 覆盖控件自身的 padding！
        // InsetDrawable 会报告 inset 的 padding，于是我们设的 16dp 内边距被无声吃掉，
        // 文字直接顶到边框（真机上表现为「左边距没了、开头几个字符被裁」）。
        // 所以先把原始 padding 存下来，每次换背景后立刻还回去。
        val padLeft = view.paddingLeft
        val padTop = view.paddingTop
        val padRight = view.paddingRight
        val padBottom = view.paddingBottom

        fun render(focusedNow: Boolean) {
            // 焦点只用亮色外框表示：不改填充、不反转文字颜色。
            view.background = if (focusedNow) focused else normal
            view.setPadding(padLeft, padTop, padRight, padBottom)
            val s = if (focusedNow) focusScale else 1f
            val z = if (focusedNow) dp(10).toFloat() else 0f
            if (view.isAttachedToWindow) {
                // 放大 + 浮起阴影平滑过渡，遥控器移动时焦点不会硬跳
                view.animate().scaleX(s).scaleY(s).translationZ(z)
                    .setDuration(if (focusedNow) 150 else 110).start()
            } else {
                view.scaleX = s
                view.scaleY = s
                view.translationZ = z
            }
        }

        // 立刻按当前状态渲染一次：Adapter 复用时控件可能本来就是聚焦的，
        // 只挂监听不会触发，焦点框就会丢
        render(view.isFocused)
        view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            render(hasFocus)
            // 额外回调（例如输入框聚焦时弹软键盘）必须走这里，
            // 否则会被这里 setOnFocusChangeListener 覆盖掉
            onFocusChanged?.invoke(hasFocus)
        }
    }

    /** 横向工具栏放进可滚动容器：按钮再多也不会被挤出屏幕 */
    private fun hScroll(row: View): HorizontalScrollView =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // 关键：容器自己不能抢焦点，否则焦点会停在滚动容器上，
            // 里面一排按钮一个都不高亮（真机表现为「焦点是灰的、看不出选中哪个」）
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(row)
        }

    /** 进界面时若没有任何元素获得焦点，主动聚焦第一个可聚焦控件。 */
    private fun focusFirstAvailable(container: View) {
        container.post {
            if (root.findFocus() != null) return@post
            firstFocusable(container)?.requestFocus()
        }
    }

    private fun firstFocusable(v: View): View? {
        if (v.visibility != View.VISIBLE) return null
        if (v.isFocusable && v !is ViewGroup) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                firstFocusable(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        // 置顶动画的片源 / 集数 / 简介随包内置（assets/pins.json），启动就读好，首页和点播都不用等联网
        PinnedData.load(this)
        // 服务器、订阅、清单地址都随包内置（local.properties → BuildConfig）：第一次打开不用手输任何东西。
        // 内置订阅按顺序补齐（靠前的是第一选择），已经有的订阅和用户改过的启停状态一律不动。
        if (prefs.serverUrl.isEmpty() && BuildConfig.DEFAULT_URL.isNotBlank()) {
            prefs.serverUrl = BuildConfig.DEFAULT_URL
        }
        if (BuildConfig.DEFAULT_SUBS.isNotBlank()) {
            val builtin = BuildConfig.DEFAULT_SUBS.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val existing = prefs.subscriptions().map { it.url }.toHashSet()
            val missing = builtin.filter { it !in existing }
            if (missing.isNotEmpty()) {
                prefs.addSubscriptions(missing.map { Subscription(url = it) })
            }
            // 第一选择的订阅排到订阅列表最前面，片源管理里也一眼能看到
            val priority = prioritySubUrls()
            if (priority.isNotEmpty()) {
                val list = prefs.subscriptions()
                val ordered = list.sortedBy { if (it.url in priority) 0 else 1 }
                if (ordered != list) prefs.saveSubscriptions(ordered)
            }
        }
        UiSound.init(this)
        UiSound.enabled = prefs.soundEffects
        fallbackBaseUrl = prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL }
        api = Api(fallbackBaseUrl)
        api.restoreCookie(prefs.cookie)
        imageLoader = ImageLoader(api, coverDiskDir())
        // 内置隧道：若配置了 auth key，后台自动连接。NAS 的地址不写死在调用处，
        // 由 TunnelManager.rewriteViaTunnel 在底层按端口改写到本地端口（见 Api/Manifest）；
        // 隧道就绪后再把启动时抢跑的清单/订阅补拉一次。api.baseUrl（豆瓣/状态等基座接口）不跟着切：
        // NAS 上只有清单 + 爱奇艺采集源，没有 LibreTV 的 /api/douban、/api/status。
        if (BuildConfig.TS_AUTH_KEY.isNotBlank()) {
            tunnel = TunnelManager(this).apply {
                onStateChanged = { ready, _ -> if (ready) onTunnelReady() }
                start()
            }
        }
        // 启动后台清理两天内没再看过的视频缓存（30 分钟内只扫一次）
        PlaybackCache.purgeExpiredAsync(this)
        // 先用上次存下来的清单（last-good）把置顶/公告/家长默认值落地，保证首页第一眼就是对的
        cachedManifestMerged()?.let { applyManifestLocal(it) }
        // 每次启动都后台静默更新订阅源：片源换了地址不用手动点「刷新」
        autoRefreshSubscriptions()
        // 再后台拉一次清单（带 ETag），有变化才重新落地
        refreshManifest()
        maybeCheckUpdate()

        root = FrameLayout(this)
        root.setBackground(Ui.screenBg())
        setContentView(root)
        hideSystemUi()

        // 上次已经确认过是强制更新（比如装到一半退回来），不等网络、先把门拦住
        maybeShowPendingForceGate()

        // 冷启动统一先展示启动图：后台趁机把豆瓣推荐和封面刮削跑完再进首页，
        // 不给用户看到半成品海报墙；已有本地缓存时也至少露脸 2 秒，最多等刮削 6.5 秒。
        if (prefs.serverUrl.isEmpty()) {
            showRecommend()
        } else {
            showBoot()
        }
    }

    private var tunnelReadyHandled = false

    /**
     * 隧道就绪：启动时抢跑的清单/订阅可能还在走局域网地址或公网兜底并已经超时，
     * 这里立刻用隧道（rewriteViaTunnel 会把指向 NAS 端口的地址改到本地端口）补拉一次。
     */
    private fun onTunnelReady() {
        if (tunnelReadyHandled) return
        tunnelReadyHandled = true
        refreshManifest()
        autoRefreshSubscriptions()
    }

    private var homeRetryRunning = false

    /**
     * 首页推荐在启动图期间最多等 6.5 秒，网络稍慢就落到空态且不会自己恢复。
     * 这里在后台补拉一次（只补空态，不打断已有内容），拿到就重画首页。
     */
    private fun retryEmptyHomeIfNeeded(delayMs: Long = 1500L) {
        if (homeRetryRunning || recommendItems.isNotEmpty()) return
        homeRetryRunning = true
        scope.launch {
            delay(delayMs)
            val fresh = withContext(Dispatchers.IO) {
                runCatching { api.enrichDoubanCovers(api.douban("anime", "动漫", 0, 48)) }.getOrNull()
            }
            homeRetryRunning = false
            if (fresh.isNullOrEmpty() || isFinishing || isDestroyed) return@launch
            if (recommendItems.isNotEmpty() || mediaType != "anime") return@launch
            val items = applyPinnedAnime("anime", fresh)
            recommendTag = "动漫"
            recommendItems = items
            recommendPage = 0
            noMoreRecommend = false
            recommendLoaded = true
            categoryCache["anime"] = items
            prefs.saveRecommendCache("anime", items)
            if (currentScreen == "recommend") showRecommend()
        }
    }

    private fun coverDiskDir(): java.io.File = java.io.File(cacheDir, "cover_cache")

    override fun onDestroy() {
        forceDialog?.dismiss()
        forceDialog = null
        qrServer?.stop()
        tunnel?.stop()
        scope.cancel()
        super.onDestroy()
    }

    private var resumedOnce = false

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        // 强制更新没装完之前，每次回到前台都重新拦住
        maybeShowPendingForceGate()
        // 从系统安装器取消回来：把按钮恢复，提示可以再下一次
        if (forceDialog?.isShowing == true && !forceDownloading &&
            forceBar?.visibility == View.VISIBLE
        ) {
            forceBtn?.isEnabled = true
            forceMsg?.text = "如果刚才取消了安装，点「立即更新」可以再下一次。"
        }
        // 从播放器回来刷新「继续看」进度
        if (resumedOnce && currentScreen == "recommend") showRecommend()
        resumedOnce = true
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSetup()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * BACK 的层级回退：详情/片源/设置/直播 都退回上一层，
     * 只有最外层（推荐首页）才真的退出。以前任何界面按返回都直接杀掉应用。
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when (currentScreen) {
            "files" -> showSources()
            "qradd" -> { qrServer?.stop(); qrServer = null; showSources() }
            // 结果页回到发起搜索的那一页，而不是无条件回首页
            "results" -> backFromResults()
            "serversettings" -> showSetup()
            "subscriptions", "nassync" -> showSetup()
            "detail" -> backFromDetail()
            "live", "setup", "history" -> showRecommend()
            "sources" -> if (sourcesOrigin == "setup") showSetup() else showRecommend()
            "home" -> showRecommend()
            // 首页不再直接退出：卡片 → 顶部按钮 → 退出确认，逐级退
            // 儿童电视：首页按返回直接退出，不做二次确认弹窗
            "recommend" -> finish()
            // 导入流程内的页面：逐级退回上一级，而不是退出 App
            "input" -> showAddSource()
            "manualadd" -> showAddSource()
            "addsource" -> showSources()
            "import" -> showSources()
            "homebar", "playsettings" -> showSetup()
            "watchtime" -> showRecommend()
            "boot" -> super.onBackPressed()
            else -> showRecommend()
        }
    }

    /**
     * 首页顶部按钮栏的左右键拦截。
     * 系统在 View 层就完成了焦点搜索，等到 onKeyDown 已经太晚，
     * 所以在派发之前判断：邻居不在同一个栏里，就直接吞掉按键。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 按键音统一在这里放：Activity 最先拿到遥控器事件，
        // 不管焦点最后落在胶囊、海报还是列表行上，反馈都一致
        UiSound.onKey(event)
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            val bar = homeBar
            val focused = currentFocus
            val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) View.FOCUS_RIGHT else View.FOCUS_LEFT
            val next = focused?.focusSearch(dir)
            if (bar != null && focused != null && focused.parent === bar) {
                if (next == null || next.parent !== bar) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    /* ------------------------------------------------------------ 通用小工具 */

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setScreen(view: View, focusFirst: Boolean = true) {
        root.removeAllViews()
        root.addView(view, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (focusFirst) focusFirstAvailable(view)
    }

    /* ------------------------------------------------------------ 品牌标识 */

    /**
     * 「加一」wordmark。刻意用文字 + 形状拼出来（不引图片资源）：
     * 任意分辨率都清晰，也不给 APK 增加体积。
     */
    private fun brandRow(showTagline: Boolean = true): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        // 方块标记：播放三角
        row.addView(
            TextView(this).apply {
                setText("▶")
                setTextSize(17f)
                setTextColor(INK)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(ACCENT)
                    cornerRadius = dp(10).toFloat()
                }
            },
        )

        // 字标：中文名统一白色（拆色时「一」看着像下划线）
        row.addView(
            TextView(this).apply {
                val text = SpannableString("加一")
                text.setSpan(ForegroundColorSpan(TEXT_COLOR), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(StyleSpan(Typeface.BOLD), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setText(text)
                setTextSize(23f)
                setPadding(dp(10), 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
            },
        )

        return row
    }

    private fun hintText(text: String): TextView =
        TextView(this).apply {
            setText(text)
            setTextSize(15f)
            setTextColor(Color.parseColor("#94a3b8"))
            setPadding(0, dp(6), 0, dp(10))
        }

    private fun field(hint: String, value: String = "", password: Boolean = false): EditText =
        NoScrollEditText(this).apply {
            // 我们的焦点框会替换掉系统输入框背景，连带丢掉它自带的内边距 ——
            // 不显式给高度和内边距的话，输入框会塌成一条细线（真机已复现）
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
            minHeight = dp(52)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            gravity = Gravity.CENTER_VERTICAL
            setHint(hint)
            setTextColor(Color.parseColor("#e5e7eb"))
            setHintTextColor(Color.parseColor("#94a3b8"))
            setTextSize(18f)
            setSingleLine(true)
            inputType = if (password)
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT
            // 时序坑（真机与模拟器都复现过）：首次布局前控件宽度是 0，此时 setText 会让
            // TextView 按「文字比容器宽」算出横向滚动偏移；布局撑开宽度后这个偏移不归零，
            // 表现为开头 1~2 个字符被裁掉。post{} 无效（它在布局之前执行），
            // 所以改成**等第一次布局真正完成后再写入文字**。
            if (value.isNotEmpty()) {
                addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, left: Int, top: Int, right: Int, bottom: Int,
                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                    ) {
                        v.removeOnLayoutChangeListener(this)
                        (v as EditText).setText(value)
                        v.setSelection(value.length)
                        v.scrollTo(0, 0)
                    }
                })
            }
            // 输入框不放大：放大后它会比父容器宽出 46px，实测会导致聚焦状态首字符渲染异常
            applyFocusStyle(
                view = this,
                normalBg = Ui.SURFACE,
                focusedBg = Ui.SURFACE_HI,
                focusScale = 1f,
                onFocusChanged = { hasFocus ->
                    if (hasFocus) {
                        postDelayed({
                            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                                ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                        }, 120)
                    }
                },
            )
        }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            setText(label)
            isAllCaps = false
            setTextSize(15f)
            isSingleLine = true
            setTextColor(if (primary) INK else TEXT_COLOR)
            // 按内容自适应宽度：固定 dp 宽度在低分辨率电视上会被挤出屏幕
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { rightMargin = dp(8) }
            minWidth = dp(72)
            minimumWidth = dp(72)
            // 替换背景后按钮自带的内边距会丢，显式补上，避免文字贴边
            setPadding(dp(18), dp(8), dp(18), dp(8))
            // 去掉 Material 默认的按下抬升阴影：全站是扁平深色，阴影反而显脏
            stateListAnimator = null
            setOnClickListener { onClick() }
            applyFocusStyle(
                this,
                if (primary) ACCENT else PANEL,
                this,
                if (primary) INK else TEXT_COLOR,
                if (primary) ACCENT else PANEL,
                focusScale = 1.03f,
                inset = 3,
                focusedOutline = if (primary) BRIGHT else ACCENT,
            )
        }

    /* ------------------------------------------------------------ 视觉组件 */

    /** 页面骨架：统一留白，省得每个页面各写一遍 setPadding */
    private fun screen(padH: Int = Ui.PAD_H, padV: Int = Ui.PAD_V): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        }

    /**
     * 二级页顶栏：返回 + 页面名 + 右侧计数。
     * 原先每个页面都在左上角挂一遍 logo —— 对用户没有信息量，还占掉一行高度。
     * 现在只有首页保留 logo，二级页统一成「返回 + 你在哪一页」。
     */
    private fun topBar(title: String, back: (() -> Unit)? = null, tail: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        if (back != null) {
            row.addView(button("返回") { back() })
        } else {
            row.addView(brandRow(false))
        }
        row.addView(
            TextView(this).apply {
                text = title
                setTextSize(if (back == null) 16f else 19f)
                setTextColor(TEXT_COLOR)
                setPadding(dp(14), 0, 0, 0)
                isSingleLine = true
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (tail.isNotEmpty()) {
            row.addView(TextView(this).apply {
                text = tail
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
            })
        }
        return row
    }

    /** 分组小标题：字号小、颜色弱，只用来分段，不跟内容抢注意力 */
    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        // 必须写 this.text：参数名 text 会遮蔽 TextView.text，
        // 直接写 text = text 会被解析成「给参数赋值」→ 'val' cannot be reassigned
        this.text = text
        setTextSize(13f)
        setTextColor(Ui.TEXT_FAINT)
        setPadding(0, dp(16), 0, dp(8))
    }

    /** 卡片容器：比页面底色亮一档 + 1dp 描边，把一组设置项包成一个整体 */
    /**
     * 分组卡片：圆角面板 + 1dp 描边，里面放若干 settingRow。
     *
     * 描边画在**前景层**（foreground），不画在背景里：行是铺满的矩形，画在背景上的描边
     * 会被行整段盖住，只从行与行之间的 1dp 缝里露出一个孤立竖点（就是之前那条「短白条」）。
     * 画在前景则永远压在子 View 之上，整圈描边稳定可见。
     *
     * 圆角交给 clipToOutline 裁，行本身用直角（radiusDp = 0）：否则行自己再画一遍圆弧，
     * 会和卡片圆弧错开 1dp，看着就是「转角虚化」。
     */
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD)
        clipToOutline = true
        foreground = Ui.bg(this@MainActivity, android.graphics.Color.TRANSPARENT, Ui.R_CARD, 0, 1, Ui.STROKE)
    }

    /**
     * 卡片内的行间分隔线。
     *
     * 不要左右内缩：内缩后线两头会和卡片描边之间空出 20dp，那截被孤立的竖边
     * 在暗底上看着就像「两端各贴了一个短白条」。通到卡片边缘后是一条完整的线，
     * 和卡片边框接成 T 形，视觉上才连续。
     */
    private fun divider(): View = View(this).apply {
        setBackgroundColor(Ui.STROKE)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
        )
    }

    /**
     * 设置行：左标题、右当前值、最右箭头，整行可聚焦。
     * 取代原来「一列宽度参差的按钮」——那些按钮既看不出当前值，也看不出点进去会怎样。
     */
    private fun settingRow(
        title: String,
        value: String = "",
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), 0, dp(20), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        addView(
            TextView(this@MainActivity).apply {
                text = title
                setTextSize(16f)
                setTextColor(TEXT_COLOR)
                isSingleLine = true
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (value.isNotEmpty()) {
            addView(TextView(this@MainActivity).apply {
                text = value
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(380)
                setPadding(dp(12), 0, dp(10), 0)
            })
        }
        addView(TextView(this@MainActivity).apply {
            text = "›"
            setTextSize(20f)
            setTextColor(Ui.TEXT_FAINT)
        })
        // 行的圆角必须和卡片一致（Ui.R_CARD）：不一样的话卡片弧和行弧错开，
        // 聚焦时外面一圈圆角、里面一圈直角，看着就是「焦点态把圆角弄没了」。
        applyFocusStyle(this, Ui.SURFACE, null, focusScale = 1f, inset = 0, radiusDp = Ui.R_CARD)
    }

    /** 分类页签：选中态是实心强调色，一眼能看出「现在看的是哪一类」 */
    private fun navTab(text: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(17f)
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(26), 0, dp(26), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { rightMargin = dp(8) }
            setTextColor(if (active) INK else Ui.TEXT_DIM)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            // 打上标记：首页按返回时要把焦点还给「当前选中的那个分类」，
            // 而不是永远跳回第一个页签（正看剧集却回到电影会很懵）
            if (active) tag = TAG_ACTIVE_TAB
            applyFocusStyle(
                this,
                if (active) ACCENT else Color.TRANSPARENT,
                this,
                focusScale = 1.02f,
                inset = 2,
                focusedOutline = if (active) BRIGHT else ACCENT,
            )
        }

    /** 小胶囊：热门词、来源筛选这类「可选可不选」的次级操作 */
    private fun chip(text: String, active: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(14f)
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply { rightMargin = dp(8) }
            setTextColor(if (active) INK else Ui.TEXT_DIM)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            applyFocusStyle(
                this,
                if (active) ACCENT else Ui.SURFACE,
                this,
                focusScale = 1.02f,
                inset = 2,
                focusedOutline = if (active) BRIGHT else ACCENT,
            )
        }

    /** 海报卡的三个可变部分；用 tag 挂在根布局上，比 getChildAt 下标稳 */
    private class PosterHolder(
        val cell: LinearLayout,
        val img: ImageView,
        val badge: TextView,
        val title: TextView,
        val meta: TextView,
    )

    /** 观看历史卡：比 PosterHolder 多一条底部进度条 + 进度说明 */
    private class HistoryHolder(
        val cell: LinearLayout,
        val img: ImageView,
        val title: TextView,
        val meta: TextView,
        val fill: View,
        val rest: View,
    )

    /**
     * 儿童电视海报卡：12dp 圆角竖版封面 + 片名（14sp、单行居中）。
     * 不显示评分、年份、集数等元信息，名字固定在海报下方，长短一致不上下跳。
     */
    private fun buildPoster(): PosterHolder {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(3), 0, dp(4))
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }
        val frame = FrameLayout(this)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Ui.SURFACE_HI)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, dp(Ui.R_POSTER).toFloat(),
                    )
                }
            }
        }
        frame.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val badge = TextView(this).apply { visibility = View.GONE }
        cell.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(160)))
        val title = TextView(this).apply {
            setTextSize(14f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            isSingleLine = true
            gravity = Gravity.CENTER_HORIZONTAL
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        cell.addView(title, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val meta = TextView(this).apply { visibility = View.GONE }
        cell.addView(meta)
        val holder = PosterHolder(cell, img, badge, title, meta)
        cell.tag = holder
        return holder
    }

    private fun bindPoster(
        holder: PosterHolder,
        cover: String,
        title: String,
        meta: String = "",
        rating: String = "",
    ) {
        holder.title.text = title
        holder.meta.visibility = View.GONE
        holder.badge.visibility = View.GONE
        // 复用时要校验 URL，否则快速滚动会把上一张图贴到新卡片上
        holder.img.tag = cover
        holder.img.setImageResource(R.drawable.poster_placeholder)
        if (cover.isBlank()) return
        if (cover.startsWith("pin:")) {
            val res = pinnedCoverRes[cover] ?: 0
            if (res != 0) holder.img.setImageResource(res)
            return
        }
        imageLoader.load(cover, dp(260), dp(390)) { bmp ->
            if (holder.img.tag == cover) {
                if (bmp != null) holder.img.setImageBitmap(bmp)
                else holder.img.setImageResource(R.drawable.poster_placeholder)
            }
        }
    }

    /**
     * 首页海报墙卡片（儿童向）：2:3 大海报 + 骨架占位 + 15sp 暖白片名。
     * 封面刮削完成前只显示骨架色，不显示占位图；封面本身全程静态，焦点动画只动卡片外框。
     */
    /**
     * 首页海报墙密度（按 UI 重构交付文档）：固定单卡尺寸 + 自适应列数的 16:9 横屏静态海报墙。
     * cardWidthDp = 220dp，cols = ((availDp + gap) / (cardWidth + gap)).coerceIn(3, 8)：
     * 小屏 3~4 列，1080p 4 列，2K/4K 保持同样物理尺寸、只是多放几列，不会等比拉大。
     */
    private val posterTargetW = 220
    private val posterGap = Ui.GAP_M
    /** 焦点描边圆角 18dp（交付文档口径），海报骨架圆角用 Ui.R_POSTER */
    private val posterRadius = 18

    private fun homePosterColumns(): Int {
        val wDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val avail = wDp - Ui.PAD_H * 2
        val cols = ((avail + posterGap) / (posterTargetW + posterGap)).toInt()
        return cols.coerceIn(3, 8)
    }

    private fun buildKidsPoster(): PosterHolder {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }
        val frame = FrameLayout(this).apply {
            background = Ui.skeletonBg(this@MainActivity, Ui.R_POSTER)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, dp(Ui.R_POSTER).toFloat(),
                    )
                }
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        frame.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val badge = TextView(this).apply {
            setTextSize(11f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
            background = Ui.bg(this@MainActivity, 0xB8120E30.toInt(), 12)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
        }
        // 集数角标压在封面左上角，不占卡片高度
        frame.addView(badge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(8); topMargin = dp(8)
        })
        cell.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, kidsPosterImageHeightPx()))
        val title = TextView(this).apply {
            setTextSize(15f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), dp(10), dp(4), 0)
        }
        cell.addView(title, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val meta = TextView(this).apply { visibility = View.GONE }
        cell.addView(meta)
        val holder = PosterHolder(cell, img, badge, title, meta)
        cell.tag = holder
        return holder
    }

    /** 16:9 横版海报高度：列宽 = 屏宽 - 左右留白 - 列间距，再扣掉卡片左右内边距 */
    private fun homePosterColWidthPx(): Int {
        val w = resources.displayMetrics.widthPixels
        val cols = homePosterColumns()
        return (w - dp(Ui.PAD_H) * 2 - dp(posterGap) * (cols - 1)) / cols
    }

    private fun kidsPosterImageHeightPx(): Int {
        val imgW = (homePosterColWidthPx() - dp(16)).coerceAtLeast(dp(120))
        return (imgW * 9f / 16f).toInt().coerceAtLeast(dp(118))
    }

    private fun bindKidsPoster(holder: PosterHolder, cover: String, title: String, badgeText: String = "") {
        holder.title.text = title
        holder.meta.visibility = View.GONE
        holder.badge.text = badgeText
        holder.badge.visibility = if (badgeText.isBlank()) View.GONE else View.VISIBLE
        // 复用时要校验 URL，否则快速滚动会把上一张图贴到新卡片上
        holder.img.tag = cover
        holder.img.setImageDrawable(null)
        if (cover.isBlank()) return
        if (cover.startsWith("pin:")) {
            pinnedCoverRes[cover]?.let { holder.img.setImageResource(it) }
            return
        }
        imageLoader.load(cover, dp(400), dp(225)) { bmp ->
            if (holder.img.tag == cover && bmp != null) holder.img.setImageBitmap(bmp)
        }
    }

    /** 历史卡：海报 + 底部进度条 + 片名 + 「已看 42% · 还剩 29 分钟」 */
    private fun buildHistoryCard(): HistoryHolder {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(8))
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
        }
        applyFocusStyle(
            cell, Color.TRANSPARENT,
            focusScale = 1.03f, inset = 0,
            focusedOutline = ACCENT, radiusDp = Ui.R_POSTER,
        )
        val frame = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(Ui.R_POSTER).toFloat())
                }
            }
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, Ui.R_POSTER)
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.poster_placeholder)
        }
        frame.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(2).toFloat())
                }
            }
        }
        val fill = View(this).apply { setBackgroundColor(Ui.CORAL) }
        val rest = View(this).apply { setBackgroundColor(0x33FFFFFF) }
        track.addView(fill, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        track.addView(rest, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 0.0001f))
        cell.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(246)))
        // 进度条放在海报下沿之外：压在图上会被圆角切掉一截，10% 时几乎看不见
        cell.addView(track, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4),
        ).apply { topMargin = dp(6); leftMargin = dp(10); rightMargin = dp(10) })
        val title = TextView(this).apply {
            setTextSize(14f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            isSingleLine = true
            gravity = Gravity.CENTER_HORIZONTAL
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, 0)
        }
        cell.addView(title)
        val meta = TextView(this).apply {
            setTextSize(12f)
            setTextColor(Ui.TEXT_DIM)
            maxLines = 1
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(3), 0, 0)
        }
        cell.addView(meta)
        val holder = HistoryHolder(cell, img, title, meta, fill, rest)
        cell.tag = holder
        return holder
    }

    private fun bindHistoryCard(holder: HistoryHolder, h: HistoryEntry) {
        holder.title.text = h.title
        holder.meta.text = resumeMeta(h)
        val pct = if (h.durationMs > 0) {
            ((h.positionMs * 100) / h.durationMs).toInt().coerceIn(0, 100)
        } else 0
        (holder.fill.layoutParams as LinearLayout.LayoutParams).weight =
            pct.toFloat().coerceAtLeast(0.4f)
        (holder.rest.layoutParams as LinearLayout.LayoutParams).weight =
            (100 - pct).toFloat().coerceAtLeast(0.01f)
        holder.fill.requestLayout()
        holder.rest.requestLayout()
        holder.img.tag = h.cover
        holder.img.setImageResource(R.drawable.poster_placeholder)
        if (h.cover.isNotBlank()) {
            imageLoader.load(h.cover, dp(260), dp(390)) { bmp ->
                if (holder.img.tag == h.cover && bmp != null) holder.img.setImageBitmap(bmp)
            }
        }
    }

    private fun posterGrid(columns: Int): GridView = newGrid().apply {
        numColumns = columns
        horizontalSpacing = dp(24)
        verticalSpacing = dp(12)
        setPadding(0, dp(4), 0, 0)
        clipChildren = false
        clipToPadding = false
        // 遥控器焦点必须留在 GridView 自己身上。
        // 之前海报卡是 focusable 的，方向键进入网格后焦点落到某一个卡片上，
        // 但卡片没有焦点样式、OK 也不触发点击 —— 表现就是「首页海报墙按不动」。
        // 让 GridView 统一处理选中和点击，卡片只负责画选中框。
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        // 部分电视盒子和模拟器会被鼠标/触屏带进 touch mode，GridView 在 touch mode 下
        // 不处理 OK 键，表现为「选中框有了，按 OK 没反应」。这里显式把 OK 转成 item click，
        // 不管当前是不是 touch mode 都能进详情/续播。
        setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                if (ev.action == KeyEvent.ACTION_UP) {
                    val pos = selectedItemPosition
                    val child = selectedView
                        ?: getChildAt(pos - firstVisiblePosition)
                    if (pos >= 0 && child != null && adapter != null) {
                        performItemClick(child, pos, adapter.getItemId(pos))
                    }
                }
                true
            } else {
                false
            }
        }
    }

    /** 首页整页滚动：GridView 不自己滚，按实际行高算出总高度塞进 ScrollView */
    private fun homeGridHeight(grid: android.widget.GridView, count: Int): Int {
        if (homePosterRowHeightPx <= 0) {
            val probe = buildKidsPoster().cell
            probe.measure(
                View.MeasureSpec.makeMeasureSpec(
                    homePosterColWidthPx(), View.MeasureSpec.EXACTLY,
                ),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            homePosterRowHeightPx = probe.measuredHeight.coerceAtLeast(dp(100))
        }
        // GridView 在首次 onMeasure 前 getNumColumns() 返回 0，不能直接用，按屏宽算出来的列数兜底
        val cols = grid.numColumns.takeIf { it > 1 } ?: homePosterColumns()
        val rows = ((count + cols - 1) / cols).coerceAtLeast(1)
        return grid.paddingTop + grid.paddingBottom +
            rows * homePosterRowHeightPx + (rows - 1) * grid.verticalSpacing
    }

    private var homeGridRowCorrected = false

    private fun updateHomeGridHeight(grid: android.widget.GridView, count: Int) {
        val h = homeGridHeight(grid, count)
        val lp = grid.layoutParams
        if (lp != null && lp.height != h) {
            lp.height = h
            grid.layoutParams = lp
        }
        if (!homeGridRowCorrected) {
            grid.post {
                val c = grid.getChildAt(0)
                if (c != null && c.height > 0) {
                    homeGridRowCorrected = true
                    if (c.height != homePosterRowHeightPx) {
                        homePosterRowHeightPx = c.height
                        val hh = homeGridHeight(grid, grid.adapter?.count ?: count)
                        val p = grid.layoutParams
                        if (p != null) { p.height = hh; grid.layoutParams = p }
                    }
                    grid.scrollTo(0, 0)
                }
            }
        }
    }

    /** 海报被选中时，保证它在整页 ScrollView 的可视区域里（大图/顶栏跟着一起滚走） */
    private fun scrollHomeCellIntoView(
        scroll: android.widget.ScrollView,
        grid: android.widget.GridView,
        cell: View,
    ) {
        if (cell.top == 0 && cell.bottom == 0) return
        val topInPage = grid.top + cell.top
        val bottomInPage = grid.top + cell.bottom
        val viewTop = scroll.scrollY
        val viewBottom = viewTop + scroll.height
        val marginTop = dp(16)
        val marginBottom = dp(24)
        val target = when {
            topInPage - marginTop < viewTop -> topInPage - marginTop
            bottomInPage + marginBottom > viewBottom ->
                bottomInPage + marginBottom - scroll.height
            else -> return
        }
        scroll.smoothScrollTo(0, target.coerceAtLeast(0))
    }

    /** 把任意 View 裁成圆角（图片必须裁 View 本身，只给背景设圆角会被图盖住） */
    private fun roundClip(v: View, radiusDp: Int = Ui.R_CARD) {
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
            }
        }
    }

    /**
     * 非模态加载提示：右下角一行小字，不抢焦点、不弹窗、不挡内容。
     * 电视上频繁弹 AlertDialog 太打扰（搜索/刷新/测活都走这里），改成角标提示。
     */
    private fun progress(text: String = "加载中…") {
        dismissProgress()
        val tv = TextView(this).apply {
            setText(text)
            setTextSize(14f)
            setTextColor(Ui.TEXT)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = Ui.bg(this@MainActivity, 0xE6271C6B.toInt(), 12)
            isFocusable = false
            isClickable = false
        }
        root.addView(tv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        ).apply {
            rightMargin = dp(28); bottomMargin = dp(28)
        })
        busyView = tv
    }

    private fun dismissProgress() {
        busyView?.let { root.removeView(it) }
        busyView = null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 电视列表/网格的统一工厂。两者策略不同：
     *
     * · 网格（海报）：让**子项**获得焦点（FOCUS_AFTER_DESCENDANTS），
     *   这样每张海报能画出描边 + 标题变色的焦点样式。
     * · 列表（结果/集数/频道）：让**列表本身**持有焦点，用 AdapterView 的 selector
     *   画选中高亮，配合 onItemClickListener 响应 OK 键。
     *   若让子行抢焦点，会出现「焦点停在列表上、看不出选中哪行」或「ENTER 无反应」。
     *
     * 背景都用深蓝填充 + 亮色描边：浅色文字在上面依然清晰，深色填充也不会瞎眼。
     */
    /**
     * 列表选中高亮用 **状态选择器**：只有列表自己处于聚焦状态时才画描边。
     * 之前靠「失焦时把 selector 换成透明」不生效（AdapterView 会继续沿用旧的 drawable），
     * 导致「焦点在按钮上，集数行还亮着」两个框同时出现。
     */
    private fun listSelector(): android.graphics.drawable.Drawable {
        val ring = InsetDrawable(
            GradientDrawable().apply {
                // 极淡的强调色填充 + 2dp 描边：比纯描边更容易看出「整行被选中」
                setColor(0x1AFFC93C)
                cornerRadius = dp(Ui.R_CARD).toFloat()
                setStroke(dp(2), ACCENT)
            },
            dp(2),
        )
        val empty = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), ring)
            addState(intArrayOf(), empty)
        }
    }

    private fun newList(dividers: Boolean = true): ListView = ListView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        // 行间细分割线：纯文字列表（搜索历史、按钮排序）没有分隔会糊成一片。
        // 卡片式的列表（片源管理、添加片源）每行自带底色和描边，再加线就重复了，传 false。
        if (dividers) {
            divider = android.graphics.drawable.ColorDrawable(Ui.STROKE)
            dividerHeight = dp(1)
        } else {
            divider = null
            dividerHeight = 0
        }
        // 焦点环只靠 ListView 自己的 selector 状态绘制：AbsListView.shouldShowSelector()
        // 本身就要求 hasFocus()，失焦后不会再画，**不需要**在焦点变化时替换 selector。
        // 之前那版在 OnFocusChangeListener 里调 setSelector()，而 AbsListView.setSelector()
        // 会 requestLayout() —— 焦点一进列表就整页重排一次，观感上是列表「抖一下」（实测
        // 列表顶边 284→282→284 闪一帧）。这里保持同一个 selector 实例，只在重绘时切状态。
        val ring = listSelector()
        setSelector(ring)
        setOnFocusChangeListener { v, hasFocus ->
            // 只改 drawable 的 alpha，不触发 requestLayout（setSelector 才会重排）
            ring.alpha = if (hasFocus) 255 else 0
            v.invalidate()
        }
    }

    private fun bindList(listView: ListView, items: List<CharSequence>, onItem: (Int) -> Unit) {
        listView.adapter = simpleAdapter(items, onItem)
        listView.setOnItemClickListener { _, _, position, _ -> onItem(position) }
        // 有些遥控器/模拟器的 OK 键不走 onItemClick，这里显式兜底，保证按下去一定有反应
        listView.setOnKeyListener { v, keyCode, event ->
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (event.action == KeyEvent.ACTION_DOWN && isOk) {
                val pos = (v as ListView).selectedItemPosition
                if (pos >= 0) {
                    onItem(pos)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
    }

    /**
     * 网格自己持有焦点（和 ListView 一致）。
     * 之前让子项获得焦点，结果方向键走的是系统焦点搜索，而屏幕外的行在 GridView 里
     * 根本还没有相应的 View，焦点找不到下一行 —— 表现为「遥控器无法向下滚动」。
     * 交给 GridView 自己处理，它知道总共有多少项，才能正常换行和滚动。
     */
    private fun newGrid(): GridView = GridView(this).apply {
        isFocusable = true
        isFocusableInTouchMode = true
        setSelector(listSelector())
    }

    /** 统一切到后台线程调用 API，异常在 UI 线程上提示。 */
    private fun <T> runApi(
        loading: String? = "加载中…",
        block: () -> T,
        then: (T) -> Unit,
        onError: ((Exception) -> Unit)? = null,
    ) {
        job?.cancel()
        if (loading != null) progress(loading)
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { block() }
                dismissProgress()
                then(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dismissProgress()
                // 失败只给一条轻量 toast，不再弹「请求失败」对话框打断观看；
                // 需要重试时再点一次即可。
                onError?.invoke(e)
                toast(describe(e))
            }
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is HttpError -> {
            // 服务端的 error 文案比 "HTTP 403" 有用得多（例如防 SSRF 的说明）
            val serverMsg = try {
                org.json.JSONObject(e.body).optString("error", "")
            } catch (_: Exception) {
                ""
            }
            when {
                serverMsg.isNotEmpty() -> "$serverMsg（HTTP ${e.status}）"
                e.status == 401 -> "密码错误"
                e.status == 429 -> "尝试次数过多，请等 10 分钟"
                else -> "请求失败 HTTP ${e.status}"
            }
        }
        else -> "网络失败：${e.message ?: e.javaClass.simpleName}"
    }

    /* --------------------------------------------------------- 启动与服务器配置 */

    /** 启动页：铺满整张高清小电视插画壁纸，不叠任何文字/按钮/转圈；后台趁机做海报刮削。
     *  清单给了 branding.splash 就用下载到本地的那张，否则用内置插画。 */
    private fun showBoot() {
        currentScreen = "boot"
        val stage = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val remote = bootSplashFile()?.let {
            runCatching { android.graphics.BitmapFactory.decodeFile(it.absolutePath) }.getOrNull()
        }
        stage.addView(ImageView(this).apply {
            if (remote != null) setImageBitmap(remote) else setImageResource(R.drawable.boot_splash)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setScreen(stage)
        autoConnect()
    }

    /**
     * 启动图停留期间后台预热首页：
     * 拉豆瓣动画推荐并补齐封面（刮削），启动图至少展示 2 秒、最多等 6.5 秒；
     * 超时或失败就退回上次缓存的海报墙；能拉到新数据就当次收藏。
     */
    private fun warmStartHome() {
        job?.cancel()
        val bootStarted = android.os.SystemClock.elapsedRealtime()
        val cached = applyPinnedAnime("anime", prefs.cachedRecommend("anime"))
        job = scope.launch {
            val fetch = async(Dispatchers.IO) {
                runCatching { api.enrichDoubanCovers(api.douban("anime", "动漫", 0, 48)) }.getOrNull()
            }
            val freshRaw = withTimeoutOrNull(6_500L) { fetch.await() }
            val items = freshRaw?.takeIf { it.isNotEmpty() }?.let { applyPinnedAnime("anime", it) } ?: cached
            val remain = 2_000L - (android.os.SystemClock.elapsedRealtime() - bootStarted)
            if (remain > 0) delay(remain)
            if (isFinishing || isDestroyed) return@launch
            if (items.isNotEmpty()) {
                mediaType = "anime"
                recommendTag = "动漫"
                recommendItems = items
                recommendLoaded = true
                recommendPage = 0
                noMoreRecommend = false
                isLoadingMore = false
                categoryCache["anime"] = items
                prefs.saveRecommendCache("anime", items)
            } else {
                // 新数据和缓存都没有：直接进首页空态，不再重复转圈
                recommendItems = emptyList()
                recommendLoaded = true
                noMoreRecommend = true
            }
            showRecommend()
            if (recommendItems.isEmpty()) retryEmptyHomeIfNeeded()
        }
    }

    private fun autoConnect() {
        // 本地已有片源：启动图留着别动，后台趁机把推荐和封面刮削跑完再进首页
        if (prefs.sources().isNotEmpty() && prefs.serverUrl.isNotEmpty()) {
            warmStartHome()
            return
        }
        // 启动自动连接失败时不弹错误框卡在启动页：静默降级到本地模式（搜索页），
        // 片源/订阅照常用；想修服务器去设置页。这样网络抖动或填错地址都不会卡死。
        progress("正在连接服务器…")
        job?.cancel()
        job = scope.launch {
            try {
                // 本地已经有片源时不用再问 /api/status（那只是用来首次下发片源的）：
                // 少等一次网络请求，直接进首页加载推荐
                val result = withContext(Dispatchers.IO) {
                    if (prefs.sources().isNotEmpty()) return@withContext null
                    val first = api.status()
                    val st = if (first.passwordRequired && !first.verified) api.login(prefs.password) else first
                    val subSources = if (prefs.sources().isEmpty() && st.defaultSources.isEmpty()) {
                        st.defaultSubscriptions.flatMap { u ->
                            runCatching { api.importSourceList(u) }.getOrDefault(emptyList())
                        }
                    } else emptyList()
                    st to subSources
                }
                dismissProgress()
                if (result != null) seedFromServer(result.first, result.second)
                showRecommend()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dismissProgress()
                toast("服务器连接失败：" + describe(e))
                recommendLoaded = true
                noMoreRecommend = true
                showRecommend()
            }
        }
    }

    /**
     * 用服务端下发的配置填充本地：这就是「NAS 上配好了片源，客户端不用再配」的通道。
     * 只在本地为空时填充，不覆盖用户自己加过的源。
     */
    private fun seedFromServer(st: AppStatus, extraSources: List<SourceConfig> = emptyList()) {
        val serverSources = st.defaultSources + extraSources
        if (prefs.sources().isEmpty() && serverSources.isNotEmpty()) {
            prefs.saveSources(serverSources)
            toast("已从服务器同步 ${serverSources.size} 个片源")
        }
    }

    /* --------------------------------------------------------- 源列表的导入 */

    /**
     * 所有导入入口最终都走这里：一份文本 → 片源（含网页版导出格式）→ 直播源。
     * 导入是「按 URL 去重追加」，重复导入不会产生重复项。
     */
    private fun importText(text: String) {
        val sources = api.parseSourceList(text)
        if (sources.isEmpty()) {
            toast("没解析出片源。支持：网页版导出的 LibreTV-Settings_*.json、SourceList JSON、TVBOX 配置")
            return
        }
        val added = prefs.addSources(sources)
        toast("片源 ${sources.size} 个（新增 $added）")
        showSources()
    }

    /** 用系统文件选择器（SAF）读 JSON：不需要任何存储权限，U 盘/下载目录都能选。 */
    private fun pickJsonFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_PICK_JSON)
        } catch (e: Exception) {
            // 电视/投影仪常把 DocumentsUI 精简掉 —— 退回内置文件浏览器
            toast("系统没有文件选择器，改用内置浏览器")
            showFileBrowser()
        }
    }

    /* ------------------------------------------------- 内置文件浏览器（无 SAF 时） */

    private var browsePath = "/storage"

    /** 请求读存储权限（API 23+）。已授权则直接返回 true。 */
    private fun ensureReadPermission(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33) return true // 33+ 由 SAF 负责，这里不折腾
        val granted = checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
        return granted
    }

    @Deprecated("权限回调仍走 onRequestPermissionsResult")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                showFileBrowser()
            } else {
                toast("没有存储权限，读不到 U 盘文件")
            }
        }
    }

    /**
     * 简易文件浏览器：只列目录与 .json，纯 D-pad 操作。
     * 起点 /storage（U 盘一般挂在 /storage/xxxx-xxxx 或 /mnt/media_rw）。
     */
    /** 判断是不是可导入的文本类文件 */
    private fun isImportableFile(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".json") || n.endsWith(".txt") ||
            n.endsWith(".m3u") || n.endsWith(".m3u8")
    }

    /**
     * Android 11+ 的分区存储下，直接 listFiles() 常常返回空。
     * 这里依次试几个常见位置，返回第一个「存在且能列出内容」的目录，
     * 让内置浏览器至少有个能用的起点（U 盘 / 下载目录 / 内置存储根）。
     */
    private fun findReadableStorageRoot(): String? {
        val candidates = mutableListOf(
            "/sdcard/Download",
            "/storage/emulated/0/Download",
            "/sdcard",
            "/storage/emulated/0",
            "/mnt/media_rw",
            "/storage",
        )
        runCatching {
            java.io.File("/storage").listFiles()?.forEach { f ->
                if (f.isDirectory) candidates.add(f.absolutePath)
            }
        }
        for (p in candidates) {
            val dir = java.io.File(p)
            if (dir.isDirectory && dir.listFiles()?.isNotEmpty() == true) return p
        }
        return null
    }
    private fun showFileBrowser(path: String = browsePath) {
        currentScreen = "files"
        if (!ensureReadPermission()) return
        val dir = java.io.File(path)
        browsePath = dir.absolutePath

        val entries = ArrayList<Pair<String, java.io.File>>()
        dir.parentFile?.let { entries.add("⬆  上级目录" to it) }
        val children = dir.listFiles()?.sortedWith(
            compareBy({ !it.isDirectory }, { it.name.lowercase() }),
        ).orEmpty()
        children.forEach { f ->
            val name = if (f.isDirectory) "📁  " + f.name else "📄  " + f.name
            entries.add(name to f)
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(20), dp(40), dp(16))
        }
        col.addView(topBar("选择文件", back = { showSources() }))
        col.addView(TextView(this).apply {
            text = browsePath
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, 0, 0, dp(6))
        })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("/sdcard") { showFileBrowser("/sdcard") })
        bar.addView(button("/storage") { showFileBrowser("/storage") })
        bar.addView(button("自动查找") {
            val found = findReadableStorageRoot()
            if (found != null) {
                showFileBrowser(found)
            } else {
                toast("系统限制访问存储，请改用「粘贴文本」或「从网址下载」")
            }
        })
        col.addView(hScroll(bar))
        // 顶部栏是横向滚动容器：左右键若找不到可见邻居，就吞掉按键，避免焦点跑到屏幕外
        for (bi in 0 until bar.childCount) {
            val bv = bar.getChildAt(bi)
            bv.setOnKeyListener { view, code, ev ->
                if (ev.action != android.view.KeyEvent.ACTION_DOWN) {
                    false
                } else if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                    code == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    val dir = if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                        View.FOCUS_LEFT
                    } else {
                        View.FOCUS_RIGHT
                    }
                    val next = view.focusSearch(dir)
                    // 没有邻居，或邻居不可见（在滚动区域外）时，消费掉按键
                    // 只允许在按钮栏内部移动：邻居跑到栏外（比如海报格子）就吞掉按键
                    next == null || next.parent !== bar
                } else {
                    false
                }
            }
        }

        if (entries.isEmpty()) {
            col.addView(hintText("这个目录为空或无权访问。试试 /storage 或 /sdcard。"))
        } else {
            val listView = newList()
            bindList(listView, entries.map { it.first }, onItem = { idx ->
                val f = entries[idx].second
                if (f.isDirectory) {
                    showFileBrowser(f.absolutePath)
                } else if (!isImportableFile(f.name)) {
                    toast("只支持 .json / .txt / .m3u 文件")
                } else {
                    runApi("读取文件…", { f.readText() }, { text -> importText(text) })
                }
            })
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setScreen(col)
    }

    @Deprecated("系统文件选择器仍走 startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_JSON || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runApi("读取文件…", {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
        }, { text -> importText(text) })
    }

    /* ------------------------------------------------------------- 设置界面 */

    /* ------------------------------------------------------------- 设置界面 */

    /** 设置页入口：已连接时只保留高频操作，连接设置收进「修改服务器设置」 */
    /**
     * 设置页入口。
     * @param expand 明确要求展开「服务器连接」区块（用户点了「修改服务器设置」）。
     * 其余情况（从菜单、返回键回来）自动收起 —— 之前这个标志一旦置真就永不复位，
     * 导致改过一次服务器之后，再进设置永远是展开态、页脚也被挤掉。
     */
    private fun showSetup() {
        currentScreen = "setup"
        // 改造：设置页始终先进摘要页（服务器可选，不再是强制入口）
        showSetupCompact()
    }

    /** 设置页底部的项目主页：开源后方便别人找到仓库，不抢眼但有存在感 */
    private fun githubFooter(): TextView = TextView(this).apply {
        val latest = prefs.latestTag
        val hasNew = prefs.latestApk.isNotEmpty() ||
            UpdateChecker.isNewer(latest, BuildConfig.VERSION_NAME)
        val devTag = if (BuildConfig.TEST_BUILD) "（测试版）" else ""
        val head = "加一 v" + BuildConfig.VERSION_NAME + devTag +
            if (hasNew) "  •  有新版本 " + latest.ifBlank { "可更新" } else ""
        val tail = "\n基于 DpadTV  ·  github.com/AresCNZJ/DpadTV\n" +
            "免责声明：本应用仅为聚合客户端，不提供、不存储任何音视频内容，所有内容均来自用户自行配置的第三方接口。"
        val span = SpannableString(head + tail)
        if (hasNew) {
            // 版本号后面加红点 + 提示，用警示色强调
            val start = ("加一 v" + BuildConfig.VERSION_NAME).length
            span.setSpan(
                ForegroundColorSpan(Ui.DANGER),
                start,
                head.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        setText(span)
        setTextColor(Ui.TEXT_FAINT)
        setTextSize(13f)
        setLineSpacing(dp(4).toFloat(), 1f)
        setPadding(0, dp(18), 0, 0)
    }
    /**
     * 更新检测：每次启动最多检查一次。
     * 请求只发一次（8 秒超时），失败也不影响使用；成功的话已知的新版本标记会保留，
     * 不因后面一次断网就把提示抹掉。
     */
    private var updateRowValue: TextView? = null

    /** 设置页「应用更新」那行右侧的状态字：检查完就地刷新，不用整页重建 */
    private fun syncUpdateRow() {
        updateRowValue?.text = "v" + BuildConfig.VERSION_NAME +
            if (prefs.latestApk.isNotEmpty()) " · 有新版本可装" else " · 点此检查"
    }

    /** 订阅源里可能混着直播 m3u，那不是更新清单，剔掉 */
    private fun updateSubs(): List<String> =
        prefs.subscriptions().map { it.url }
            .filter { it.startsWith("http") && !it.contains(".m3u", true) }

    private fun maybeCheckUpdate() {
        // 清单里已经带了更新信息：清单就是唯一来源，不再去翻订阅源
        if (manifest?.app != null) return
        val now = System.currentTimeMillis()
        // 拿到结果后 30 分钟内不再请求；请求失败（断网/被墙/限流）只等 10 分钟，
        // 免得一次网络抖动就把更新提示压掉半天。
        val gap = if (prefs.updateCheckFailed) 10 * 60_000L else 30 * 60_000L
        if (now - prefs.lastUpdateCheck < gap) return
        // 没配更新地址也没服务器 → 没地方问，别白发请求
        if (prefs.updateManifest.isEmpty() && prefs.serverUrl.isEmpty() &&
            updateSubs().isEmpty()
        ) return
        AppUpdater.check(
            prefs.updateManifest,
            updateSubs(),
            prefs.serverUrl,
        ) { info ->
            prefs.lastUpdateCheck = now
            prefs.updateCheckFailed = info == null
            applyUpdateInfo(info)
        }
    }

    /** 把查到的更新信息落到本地并刷新提示；清单 app 段和订阅源都走这里 */
    private fun applyUpdateInfo(info: AppUpdater.Info?) {
        if (info == null) return
        if (!info.isNewerThan(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)) {
            prefs.latestTag = ""
            prefs.latestNotes = ""
            prefs.latestUrl = ""
            prefs.latestApk = ""
            prefs.latestCode = 0
            prefs.latestForce = false
        } else {
            val tag = info.versionName.ifBlank { "新版本" }
            val firstSeen = prefs.latestTag != tag
            prefs.latestTag = tag
            prefs.latestNotes = info.notes
            prefs.latestUrl = info.pageUrl
            prefs.latestApk = info.apkUrl
            prefs.latestCode = info.versionCode
            prefs.latestForce = info.isForcedFor(BuildConfig.VERSION_CODE)
            if (prefs.latestForce && info.apkUrl.isNotBlank()) {
                // 强制更新：不弹「稍后」，直接整页拦住
                showForceUpdateGate(tag, info.notes, info.apkUrl)
            } else if (firstSeen) {
                toast("发现新版本 $tag，可在设置里一键更新")
            }
        }
        // 检查是异步的：首页早就画好了，光把 latestTag 写进 prefs 不会自己长出胶囊。
        // 以前只有进一次设置再回来（首页被重建）才看得到提示，现在就地补一次。
        refreshUpdateHints()
        syncUpdateRow()
    }

    /* ------------------------------------------------------- 应用内更新 */

    /**
     * 手动检查更新：设置页「应用更新」和页脚版本号都走这里。
     * 没配更新地址时先让家长填一个（JSON 或 APK 直链），填完立刻重查。
     */
    private fun checkUpdateManually() {
        if (prefs.updateManifest.isEmpty() && prefs.serverUrl.isEmpty() &&
            updateSubs().isEmpty()
        ) {
            toast("还没有可用的更新源：先连上服务器或添加订阅源")
            return
        }
        progress("正在检查更新…")
        AppUpdater.check(
            prefs.updateManifest,
            updateSubs(),
            prefs.serverUrl,
        ) { info ->
            dismissProgress()
            if (info == null) {
                toast("没查到更新：订阅源里还没有 update 信息")
                return@check
            }
            if (!info.isNewerThan(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)) {
                prefs.latestTag = ""
                prefs.latestNotes = ""
                prefs.latestUrl = ""
                prefs.latestApk = ""
                prefs.latestCode = 0
                prefs.latestForce = false
                refreshUpdateHints()
                syncUpdateRow()
                toast("已经是最新版本 v" + BuildConfig.VERSION_NAME)
                return@check
            }
            prefs.latestTag = info.versionName.ifBlank { "新版本" }
            prefs.latestNotes = info.notes
            prefs.latestUrl = info.pageUrl
            prefs.latestApk = info.apkUrl
            prefs.latestCode = info.versionCode
            prefs.latestForce = info.isForcedFor(BuildConfig.VERSION_CODE)
            syncUpdateRow()
            if (prefs.latestForce && info.apkUrl.isNotBlank()) {
                showForceUpdateGate(prefs.latestTag, info.notes, info.apkUrl)
            } else {
                showUpdateDetail()
            }
        }
    }

    /**
     * 更新源说明：更新信息挂在订阅源上，订阅地址固定，家长不用在电视上填地址。
     * 想发版时只在订阅 JSON 顶层加一段 update 就行。
     */
    private fun askUpdateSource() {
        val subs = updateSubs().ifEmpty {
            if (prefs.serverUrl.isNotEmpty()) listOf(prefs.serverUrl.trimEnd('/') + "/yuan")
            else emptyList()
        }
        val body = if (subs.isEmpty()) {
            "还没有订阅源。先把服务器地址配好，App 会自动去「服务器地址 + /yuan」找更新。"
        } else {
            "更新跟随订阅源，地址固定：\n" + subs.joinToString("\n") +
                "\n\n普通更新（用户可稍后）：\n" +
                "{\"versionName\":\"1.4.8-mod\",\"versionCode\":113,\"apkUrl\":\"jia.apk\",\"notes\":\"改了什么\"}\n\n" +
                "强制更新（不装不让用），加 force 或 minVersionCode：\n" +
                "{\"versionName\":\"1.5.0-mod\",\"versionCode\":120,\"apkUrl\":\"jia.apk\"," +
                "\"force\":true,\"minVersionCode\":113,\"notes\":\"必须升级的原因\"}\n\n" +
                "apkUrl 可以只写文件名，和订阅放同一目录即可。"
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("更新源")
            .setMessage(body)
            .setPositiveButton("立即检查") { _, _ -> checkUpdateManually() }
            .setNegativeButton("关闭", null)
        if (prefs.updateManifest.isNotEmpty()) {
            // 老版本留下的手填地址会盖住订阅源，这里给一个一键清掉
            dlg.setNeutralButton("清除手动地址") { _, _ ->
                prefs.updateManifest = ""
                toast("已改回跟随订阅源")
                showSetup()
            }
        }
        dlg.show()
    }

    /** 下载 + 拉起安装器，全程一个进度框，遥控器不用做第二件事 */
    private fun startUpdate(apkUrl: String, tag: String) {
        if (apkUrl.isBlank()) {
            toast("这个版本没给安装包地址，只能手动下载")
            return
        }
        val bar = android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        val pctText = TextView(this).apply {
            text = "0%"
            setTextColor(Ui.TEXT)
            setTextSize(13f)
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(20), dp(28), dp(6))
            addView(TextView(this@MainActivity).apply {
                text = "正在下载 $tag …"
                setTextColor(Ui.TEXT)
                setTextSize(15f)
            })
            addView(bar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(10),
            ).apply { topMargin = dp(16) })
            addView(pctText)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("更新")
            .setView(box)
            .setNegativeButton("取消", null)
            .setCancelable(false)
            .create()
        dialog.show()

        AppUpdater.download(
            this,
            AppUpdater.Info(tag, 0, apkUrl, "", apkUrl),
            onProgress = { pct ->
                bar.progress = pct
                pctText.text = "$pct%"
            },
            onDone = { file ->
                dialog.dismiss()
                val note = AppUpdater.install(this, file)
                if (note != null) toast(note)
            },
            onError = { msg ->
                dialog.dismiss()
                toast("下载失败：$msg")
            },
        )
    }
    /* ------------------------------------------------- 强制更新拦截 */

    private var forceDialog: Dialog? = null
    private var forceBar: android.widget.ProgressBar? = null
    private var forcePct: TextView? = null
    private var forceMsg: TextView? = null
    private var forceBtn: Button? = null
    private var forceDownloading = false

    /**
     * 已经确认是强制更新（订阅里 force=true，或当前版本低于 minVersionCode）时，
     * 启动/回前台都先把整页拦住。安装成功后再进来版本号已经对上，自然放行。
     */
    private fun maybeShowPendingForceGate() {
        if (!prefs.latestForce || prefs.latestApk.isBlank()) return
        val newer = prefs.latestCode > BuildConfig.VERSION_CODE ||
            UpdateChecker.isNewer(prefs.latestTag, BuildConfig.VERSION_NAME)
        if (!newer) return
        showForceUpdateGate(
            prefs.latestTag.ifBlank { "新版本" },
            prefs.latestNotes,
            prefs.latestApk,
        )
    }

    /**
     * 强制更新页：全屏、不可返回、不可点外面关掉。
     * 只有「立即更新」和「退出应用」两个出口 —— 不装就用不了。
     */
    private fun showForceUpdateGate(tag: String, notes: String, apk: String) {
        if (isFinishing || forceDialog?.isShowing == true) return

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(46), dp(32), dp(46), dp(26))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, 30, 0, 3, ACCENT)
        }
        col.addView(TextView(this).apply {
            text = "加一 · 应用更新"
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = "需要更新才能继续使用"
            setTextSize(30f)
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
            setPadding(0, dp(12), 0, dp(4))
        })
        col.addView(TextView(this).apply {
            text = "当前 v" + BuildConfig.VERSION_NAME + "   →   最新 v" + tag
            setTextSize(15f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        })

        val notesView = TextView(this).apply {
            text = notes.ifBlank { "这个版本没有提供更新说明。" }
            setTextSize(14f)
            setTextColor(Color.parseColor("#cbd5e1"))
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        val notesScroll = ScrollView(this).apply {
            addView(notesView)
            isVerticalScrollBarEnabled = true
        }
        col.addView(notesScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(150),
        ))
        // 说明只有两三行时不要把卡片撑出一大块空白：量完文字再收一次高度
        notesScroll.post {
            val h = notesView.height.coerceIn(dp(44), dp(150))
            notesScroll.layoutParams = notesScroll.layoutParams.apply { height = h }
        }

        val bar = android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList =
                android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            minimumHeight = dp(8)
            visibility = View.GONE
        }
        col.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(8),
        ).apply { topMargin = dp(16) })

        val pct = TextView(this).apply {
            text = "0%"
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.END
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        col.addView(pct, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        val msg = TextView(this).apply {
            text = "装好新版后会自动回到首页，观看记录和服务器地址都不会丢。"
            setTextSize(13f)
            setTextColor(Ui.TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(14))
        }
        col.addView(msg)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val updateBtn = button(if (apk.isBlank()) "暂无安装包" else "立即更新", primary = true) {
            beginForcedDownload(apk, tag)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(50)).apply { rightMargin = dp(14) }
        }
        val exitBtn = button("退出应用") {
            forceDialog?.dismiss()
            forceDialog = null
            finish()
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(150), dp(50)) }
        actions.addView(updateBtn)
        actions.addView(exitBtn)
        col.addView(actions)

        val wrap = FrameLayout(this).apply {
            background = Ui.screenBg()
            // 760dp 在 1080p 上正好，720p 电视会顶到边，按屏幕宽度收一下
            val cardW = minOf(dp(760), resources.displayMetrics.widthPixels - dp(64))
            addView(col, FrameLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
            ))
        }

        val dlg = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            setContentView(wrap)
            // 返回键、点外部都关不掉：这是强制更新，不是提示
            setCancelable(false)
            setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }
        }
        dlg.show()
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        )
        forceDialog = dlg
        forceBar = bar
        forcePct = pct
        forceMsg = msg
        forceBtn = updateBtn
        updateBtn.requestFocus()
    }

    /** 强制更新页里的下载：进度就地更新，失败可以再点一次 */
    private fun beginForcedDownload(apk: String, tag: String) {
        if (apk.isBlank()) {
            forceMsg?.text = "这个版本还没上传安装包，请联系管理员。"
            return
        }
        val bar = forceBar ?: return
        if (forceDownloading) return
        forceDownloading = true
        forceBtn?.isEnabled = false
        bar.visibility = View.VISIBLE
        forcePct?.visibility = View.VISIBLE
        forceMsg?.text = "正在下载，请不要断电…"
        AppUpdater.download(
            this,
            AppUpdater.Info(tag, 0, apk, "", apk),
            onProgress = { pct ->
                bar.progress = pct
                forcePct?.text = "$pct%"
            },
            onDone = { file ->
                forceDownloading = false
                forceMsg?.text = "下载完成，正在打开安装器…"
                val note = AppUpdater.install(this, file)
                if (note != null) {
                    forceMsg?.text = note
                    forceBtn?.isEnabled = true
                }
            },
            onError = { e ->
                forceDownloading = false
                forceMsg?.text = "下载失败：$e"
                forceBtn?.isEnabled = true
            },
        )
    }

    /* --------------------------------------------------------- 更新提示 */

    /** 检测结果回来后，就地刷新首页胶囊与设置页页脚（不重建整页，免得焦点和滚动位置被重置） */
    private fun refreshUpdateHints() {
        // 只处理还挂在窗口上的视图：用户可能已经切到别的页面，那些视图已经脱离视图树
        capsuleHost?.takeIf { it.isAttachedToWindow }?.let { host ->
            host.removeAllViews()
            updateCapsule()?.let { host.addView(it) }
        }
        // 设置页页脚是整块文本，直接原位换成一份新的
        footerView?.takeIf { it.isAttachedToWindow }?.let { old ->
            val parent = old.parent as? android.view.ViewGroup ?: return@let
            val index = parent.indexOfChild(old)
            parent.removeView(old)
            val fresh = githubFooter()
            parent.addView(fresh, index)
            footerView = fresh
        }
    }

    /** 首页右上角的更新胶囊：有新版本且开关打开时才出现 */
    private fun updateCapsule(): TextView? {
        if (!prefs.updateBannerEnabled) return null
        val tag = prefs.latestTag
        val hasNew = prefs.latestApk.isNotBlank() ||
            UpdateChecker.isNewer(tag, BuildConfig.VERSION_NAME)
        if (!hasNew) return null
        val label = tag.ifBlank { "新版本" }
        val unseen = prefs.updateBannerSeen != label
        return button(if (unseen) "● 新版本 $label" else "新版本 $label") {
            prefs.updateBannerSeen = label
            showUpdateDetail()
        }.apply {
            if (!unseen) setTextColor(Ui.TEXT_DIM)
        }
    }

    /**
     * 更新详情：左边更新说明、右边扫码兜底、主按钮直接在电视上装。
     * 以前这个弹窗只有「知道了」，等于让用户自己去 GitHub 找安装包 —— 电视上根本做不到。
     */
    private fun showUpdateDetail() {
        // 强制更新不走这个可选弹窗：直接上整页拦截
        if (prefs.latestForce && prefs.latestApk.isNotBlank()) {
            showForceUpdateGate(
                prefs.latestTag.ifBlank { "新版本" },
                prefs.latestNotes,
                prefs.latestApk,
            )
            return
        }
        val notes = prefs.latestNotes.ifEmpty { "（这个版本没有提供更新说明）" }
        val url = prefs.latestUrl.ifEmpty { prefs.latestApk }
        val canInstall = prefs.latestApk.isNotBlank()

        // 左栏：更新说明，内容长时可滚动
        val notesView = TextView(this).apply {
            setText(notes)
            setTextColor(Color.parseColor("#cbd5e1"))
            setTextSize(14f)
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, 0, dp(20), 0)
        }
        val notesScroll = android.widget.ScrollView(this).apply {
            addView(notesView)
            layoutParams = LinearLayout.LayoutParams(0, dp(300), 1f)
        }

        // 右栏：白色圆角卡片包住二维码，下面跟一行提示
        val qrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.WHITE)
                cornerRadius = dp(12).toFloat()
            }
        }
        qrBitmap(url, dp(168))?.let { bmp ->
            qrCard.addView(ImageView(this).apply { setImageBitmap(bmp) })
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(qrCard, LinearLayout.LayoutParams(dp(196), dp(196)))
            addView(TextView(this@MainActivity).apply {
                setText(if (canInstall) "也可以扫码下" else "扫码下载")
                setTextColor(Color.parseColor("#94a3b8"))
                setTextSize(13f)
                setPadding(0, dp(12), 0, 0)
            })
            if (url.isNotBlank()) addView(TextView(this@MainActivity).apply {
                setText(url)
                setTextColor(Ui.ACCENT)
                setTextSize(11f)
                setPadding(0, dp(6), 0, 0)
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
            addView(notesScroll)
            addView(right)
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("新版本 " + prefs.latestTag.ifBlank { "更新" } +
                "（当前 " + BuildConfig.VERSION_NAME + "）")
            .setView(row)
        if (canInstall) {
            builder.setPositiveButton("下载并安装") { _, _ ->
                startUpdate(prefs.latestApk, prefs.latestTag.ifBlank { "新版本" })
            }.setNeutralButton("稍后") { _, _ -> }
        } else {
            builder.setPositiveButton("知道了") { _, _ -> showRecommend() }
        }
        builder.show()
    }

    /** 把任意文本渲染成二维码位图（复用 ZXing） */
    private fun qrBitmap(text: String, sizePx: Int): android.graphics.Bitmap? = runCatching {
        val matrix = com.google.zxing.qrcode.QRCodeWriter()
            .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx)
        android.graphics.Bitmap
            .createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
            .also { b ->
                for (x in 0 until sizePx) {
                    for (y in 0 until sizePx) {
                        b.setPixel(
                            x, y,
                            if (matrix.get(x, y)) 0xFF0B101A.toInt() else 0xFFFFFFFF.toInt(),
                        )
                    }
                }
            }
    }.getOrNull()
    /* --------------------------------------------------------- 首页按钮排序 */

    /** 首页顶部按钮排序：上移 / 下移 / 恢复默认，改完立刻写回并重绘首页 */
    private fun showHomeBarSettings() {
        currentScreen = "homebar"
        val order = HomeBar.merge(prefs.homeBarOrder())
        val hidden = prefs.homeBarHidden().toMutableSet()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("首页按钮排序", back = { showSetup() }))
        col.addView(hintText("选中一条按 OK：上移 / 下移 / 隐藏 / 恢复默认"))

        val listView = newList()
        fun refresh() {
            prefs.saveHomeBarOrder(order)
            prefs.saveHomeBarHidden(hidden)
            bindList(listView, order.mapIndexed { i, id ->
                val mark = if (hidden.contains(id)) "   （已隐藏）" else ""
                "${i + 1}.  ${HomeBar.label(id)}$mark"
            }, onItem = { idx ->
                val id = order[idx]
                val isHidden = hidden.contains(id)
                AlertDialog.Builder(this)
                    .setTitle(HomeBar.label(id) + if (isHidden) "（已隐藏）" else "")
                    .setItems(
                        arrayOf("上移", "下移", if (isHidden) "显示" else "隐藏", "恢复默认顺序"),
                    ) { _, which ->
                        when (which) {
                            0 -> if (idx > 0) {
                                val tmp = order[idx]; order[idx] = order[idx - 1]; order[idx - 1] = tmp
                            } else {
                                toast("已经在最前")
                            }
                            1 -> if (idx < order.size - 1) {
                                val tmp = order[idx]; order[idx] = order[idx + 1]; order[idx + 1] = tmp
                            } else {
                                toast("已经在最后")
                            }
                            2 -> if (isHidden) {
                                hidden.remove(id)
                            } else if (order.size - hidden.size <= 1) {
                                toast("至少要保留一个按钮")
                            } else {
                                hidden.add(id)
                            }
                            else -> {
                                order.clear()
                                order.addAll(HomeBar.DEFAULT)
                                hidden.clear()
                            }
                        }
                        refresh()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }
        refresh()
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
    }
    /** 播放缓存（磁盘）：显示占用并清空 */
    private fun showClearPlaybackCache() {
        val bytes = PlaybackCache.sizeBytes(this)
        val mb = bytes / 1024.0 / 1024.0
        val limit = PlaybackCache.limitLabel(prefs.cacheLimitMb)
        val text = String.format(
            java.util.Locale.US,
            "当前占用 %.1f MB\n上限 %s，超出后自动淘汰最久未看的片段；两天内没再看过的视频缓存会自动清理。",
            mb, limit,
        )
        AlertDialog.Builder(this)
            .setTitle("播放缓存")
            .setMessage(text)
            .setPositiveButton("清空") { _, _ ->
                PlaybackCache.clear(this)
                toast("已清空播放缓存")
                showSetup()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 片源管理是从哪进来的：设置页或首页，返回时回到原处 */
    private var sourcesOrigin = "home"

    /** 首页顶部按钮栏；用来拦截左右键，避免焦点跑到栏外 */
    private var homeBar: LinearLayout? = null

    /** 首页当前选中的分类页签的 tag，按返回时据此还原焦点 */
    private val TAG_ACTIVE_TAB = "navTabActive"

    /** 正在测试中的源（列表右侧显示「测试中…」） */
    private val testingUrls = mutableSetOf<String>()

    /**
     * 片源列表的 adapter / 控件引用。
     *
     * 「全部测试」只靠 notifyDataSetChanged() 刷新行状态，**不再整页重建**：
     * 重建（setScreen）会丢掉 ListView 的选中位置和焦点，把所有按键都弹回顶部「返回」，
     * 而测试是逐源串行跑的 —— 73 个源就是 73 次重建，用户表现为「焦点死活离不开返回键」。
     */
    private var sourcesAdapter: BaseAdapter? = null
    private var sourcesList: ListView? = null

    /** 顶栏「共 / 启用 / 可用」统计文字。全部测试跑完后原地改文本，避免整页重建 */
    private var sourcesTail: TextView? = null

    /** 重建片源页后要落回去的行号。null = 按默认逻辑聚焦第一个控件（返回键） */
    private var pendingSourceFocus: Int? = null

    /* ------------------------------------------------------------- 清理缓存 */

    private fun showClearCache() {
        val imgs = if (::imageLoader.isInitialized) imageLoader.cacheSize() else 0
        val hist = prefs.history().size
        val search = prefs.searchHistory().size
        val progress = prefs.progressCount()
        val diskMb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        val diskText = String.format(java.util.Locale.US, "%.1f MB", diskMb)
        val msg = "图片缓存：$imgs 张\n观看历史：$hist 条\n搜索记录：$search 条\n" +
            "播放进度：$progress 条\n播放缓存（磁盘）：$diskText\n\n片源配置和服务器设置不会被清除。"
        AlertDialog.Builder(this)
            .setTitle("清理缓存")
            .setMessage(msg)
            .setPositiveButton("清理") { _, _ ->
                val n = imageLoader.clearCache()
                prefs.clearHistory()
                prefs.clearSearchHistory()
                prefs.clearAllProgress()
                toast("已清理（图片 $n 张、历史 $hist 条、搜索 $search 条、进度 $progress 条）")
                showSetup()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /* ------------------------------------------------------------- 播放设置 */

    /** 单选弹窗（用全局对话框主题，和片源操作菜单同一套样式） */
    private fun chooseOption(title: String, options: List<String>, current: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                onPick(which)
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 播放设置：每项一行，右侧直接显示当前值，点开即选 */
    private fun showPlaySettings() {
        currentScreen = "playsettings"

        fun decodeLabel(): String = when (prefs.decodeMode) {
            1 -> "强制软解"
            2 -> "强制硬解"
            else -> "自动"
        }

        fun cacheLabel(): String = PlaybackCache.limitLabel(prefs.cacheLimitMb)

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("播放设置", back = { showSetup() }))
        col.addView(hintText("选中一行按 OK 修改，改完立刻生效"))

        val c = card()
        c.addView(settingRow("快进 / 快退步长", "${prefs.seekStepSeconds} 秒") {
            chooseOption(
                "快进 / 快退步长",
                listOf("10 秒", "15 秒", "30 秒"),
                listOf(10, 15, 30).indexOf(prefs.seekStepSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.seekStepSeconds = listOf(10, 15, 30)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("自动连播下一集", if (prefs.autoNext) "开" else "关") {
            chooseOption("自动连播下一集", listOf("开", "关"), if (prefs.autoNext) 0 else 1) { i ->
                prefs.autoNext = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("记住播放进度", if (prefs.resumeEnabled) "开" else "关") {
            chooseOption("记住播放进度", listOf("开", "关"), if (prefs.resumeEnabled) 0 else 1) { i ->
                prefs.resumeEnabled = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        val skipOptions = listOf(0, 5, 10, 15, 30, 60, 90, 120)
        val skipLabels = skipOptions.map { if (it == 0) "关" else "$it 秒" }
        c.addView(settingRow("跳过片头", skipLabels[skipOptions.indexOf(prefs.skipIntroSec).coerceAtLeast(0)]) {
            chooseOption("跳过片头（所有动画片通用）", skipLabels, skipOptions.indexOf(prefs.skipIntroSec).coerceAtLeast(0)) { i ->
                prefs.skipIntroSec = skipOptions[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("跳过片尾", skipLabels[skipOptions.indexOf(prefs.skipOutroSec).coerceAtLeast(0)]) {
            chooseOption("跳过片尾（所有动画片通用）", skipLabels, skipOptions.indexOf(prefs.skipOutroSec).coerceAtLeast(0)) { i ->
                prefs.skipOutroSec = skipOptions[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("续播起始位置", "超过 ${prefs.resumeThresholdSeconds} 秒") {
            chooseOption(
                "续播起始位置",
                listOf("超过 5 秒", "超过 30 秒", "超过 60 秒"),
                listOf(5, 30, 60).indexOf(prefs.resumeThresholdSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.resumeThresholdSeconds = listOf(5, 30, 60)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("解码方式", decodeLabel()) {
            chooseOption(
                "解码方式（下次播放生效）",
                listOf("自动", "强制软解", "强制硬解"),
                prefs.decodeMode.coerceIn(0, 2),
            ) { i ->
                prefs.decodeMode = i
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("播放缓存上限", cacheLabel()) {
            val options = PlaybackCache.LIMIT_OPTIONS_MB
            val labels = options.map { PlaybackCache.limitLabel(it) }
            chooseOption(
                "播放缓存上限",
                labels,
                options.indexOf(prefs.cacheLimitMb).coerceAtLeast(0),
            ) { i ->
                prefs.cacheLimitMb = options[i]
                PlaybackCache.recreate(this)
                toast("已设为 ${labels[i]}，下次播放生效")
                showPlaySettings()
            }
        })
        col.addView(c)

        col.addView(
            button("返回设置") { showSetup() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        setScreen(ScrollView(this).apply { addView(col) })
    }

    private fun showSetupCompact() {
        val sources = prefs.sources()
        val enabledCount = sources.count { it.enabled }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(24), dp(48), dp(24))
        }
        col.addView(brandRow())
        col.addView(TextView(this).apply {
            setText("设置")
            setTextSize(24f)
            setTextColor(TEXT_COLOR)
            setPadding(0, dp(2), 0, 0)
        })
        col.addView(TextView(this).apply {
            setText(if (prefs.serverUrl.isEmpty()) "本地模式 · 未配置服务器" else "已连接 " + prefs.serverUrl)
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, dp(4), 0, dp(2))
        })

        // 设置项按「内容 / 播放 / 界面 / 服务器」分组：
        // 原来 7 个按钮平铺，谁高频谁低频完全看不出来，也没有任何当前值。
        col.addView(sectionLabel("内容"))
        val content = card()
        content.addView(settingRow(
            "片源管理",
            "$enabledCount/${sources.size} 个启用",
        ) { showSources() })
        content.addView(divider())
        content.addView(settingRow(
            "订阅源管理",
            "${prefs.subscriptions().count { it.enabled }}/${prefs.subscriptions().size} 个启用",
        ) { showSubscriptions() })
        col.addView(content)

        col.addView(sectionLabel("播放"))
        col.addView(card().apply {
            addView(settingRow("播放设置", playSettingsSummary()) { showPlaySettings() })
        })

        col.addView(sectionLabel("界面"))
        val interfaceCard = card()
        interfaceCard.addView(settingRow(
            "首页更新提示",
            if (prefs.updateBannerEnabled) "开" else "关",
        ) {
            prefs.updateBannerEnabled = !prefs.updateBannerEnabled
            showSetup()
        })
        interfaceCard.addView(divider())
        interfaceCard.addView(settingRow(
            "按键音",
            if (prefs.soundEffects) "开 · 移动轻响、确认叮声" else "关",
        ) {
            prefs.soundEffects = !prefs.soundEffects
            UiSound.enabled = prefs.soundEffects
            if (prefs.soundEffects) UiSound.ok()
            toast(if (prefs.soundEffects) "按键音已打开" else "按键音已关闭")
            showSetup()
        })
        interfaceCard.addView(divider())
        interfaceCard.addView(settingRow(
            "看动画问答",
            if (prefs.quizEnabled) "开 · 每集 2 分钟后出现" else "关",
        ) {
            prefs.quizEnabled = !prefs.quizEnabled
            toast(if (prefs.quizEnabled) "看动画问答已打开" else "看动画问答已关闭")
            showSetup()
        })
        col.addView(interfaceCard)

        // 观看时长单独一组：这是家长要管的事，跟「界面开关」放一起容易被顺手点掉
        col.addView(sectionLabel("家长"))
        col.addView(card().apply {
            addView(settingRow(
                "观看时长",
                prefs.todayWatchMs().let { ms ->
                    val m = (ms / 60_000L).toInt()
                    val limit = prefs.dailyLimitMinutes
                    "今天 $m 分钟" + if (limit > 0) " · 上限 $limit 分钟" else " · 不限"
                },
            ) { showWatchTime() })
        })

        col.addView(sectionLabel("同步"))
        val syncCard = card()
        syncCard.addView(settingRow(
            "NAS 数据同步",
            if (prefs.nasUrl.isEmpty()) "未配置" else {
                val t = prefs.nasLastSync
                if (t == 0L) "已配置 · 未同步" else "已配置 · " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(t))
            },
        ) { showNasSync() })
        col.addView(syncCard)

        col.addView(sectionLabel("服务器"))
        val server = card()
        server.addView(settingRow(
            "服务器地址",
            if (prefs.serverUrl.isEmpty()) "未配置（可选）" else prefs.serverUrl,
        ) { showServerSettings() })
        server.addView(divider())
        // 电视上装一次太麻烦（U 盘/电视管家/扫码），所以更新必须能在应用里一键完成
        val updateRow = settingRow(
            "应用更新",
            "v" + BuildConfig.VERSION_NAME +
                if (prefs.latestApk.isNotEmpty()) " · 有新版本可装" else " · 点此检查",
        ) { checkUpdateManually() }
        updateRowValue = updateRow.getChildAt(1) as? TextView
        server.addView(updateRow)
        server.addView(divider())
        server.addView(settingRow(
            "更新源",
            prefs.updateManifest.ifEmpty { "跟随订阅源" },
        ) { askUpdateSource() })
        server.addView(divider())
        server.addView(settingRow("清理缓存", cacheSummary()) { showClearCache() })
        col.addView(server)

        col.addView(
            button("返回首页", primary = true) { showRecommend() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        footerView = githubFooter().also { col.addView(it) }
        setScreen(ScrollView(this).apply { addView(col) })
    }

    /** 设置页右侧的「当前值」摘要：一行字说清现在是什么状态，省得点进去才知道 */
    private fun playSettingsSummary(): String {
        val decode = when (prefs.decodeMode) {
            1 -> "软解"
            2 -> "硬解"
            else -> "自动解码"
        }
        return (if (prefs.autoNext) "连播" else "单集") + " · " + decode +
            " · " + prefs.seekStepSeconds + " 秒"
    }

    private fun cacheSummary(): String {
        val mb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        return String.format(java.util.Locale.US, "%.0f MB", mb)
    }

    /** 服务器设置：只负责地址与密码，其他入口都在设置摘要页 */
    private fun showServerSettings() {
        currentScreen = "serversettings"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(22))
        }
        col.addView(topBar("服务器设置", back = { showSetup() }))
        col.addView(hintText("服务器为可选项：留空即本地模式，仍可用订阅源/片源；填了可用豆瓣推荐、更新检测等在线功能"))

        // 输入框的 hint 依赖 BuildConfig.DEFAULT_URL，开源版里它是空的 ——
        // 所以字段名必须显式写在框上方，不能指望占位文字。
        col.addView(sectionLabel("服务器地址"))
        val urlField = field(
            "http://192.168.1.10:8899",
            prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL },
        )
        col.addView(urlField)
        col.addView(sectionLabel("访问密码"))
        val pwdField = field("服务端设置的访问密码", prefs.password, password = true)
        col.addView(pwdField)

        val statusLine = TextView(this).apply {
            setText(if (prefs.serverUrl.isEmpty()) "未连接" else "上次连接：" + prefs.serverUrl)
            setTextColor(Ui.TEXT_FAINT)
            setTextSize(13f)
            setPadding(0, dp(14), 0, dp(6))
        }
        col.addView(statusLine)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // 保存：不要求连通，地址可留空（本地模式）。这是改造后的主操作。
        bar.addView(button("保存", primary = true) {
            val url = Api.normalizeBase(urlField.text.toString())
            val pwd = pwdField.text.toString()
            prefs.serverUrl = url
            prefs.password = pwd
            if (url.isEmpty()) {
                api = Api("")
                imageLoader = ImageLoader(api, coverDiskDir())
                toast("已保存：本地模式（未配置服务器）")
                showSetup()
            } else {
                api = Api(url)
                api.restoreCookie(prefs.cookie)
                imageLoader = ImageLoader(api, coverDiskDir())
                toast("服务器已保存：$url")
                showSetup()
            }
        })
        // 测试连接：可选动作，验证并顺手登录、拉取服务端下发的片源
        bar.addView(button("测试连接") {
            val url = Api.normalizeBase(urlField.text.toString())
            val pwd = pwdField.text.toString()
            if (url.isEmpty()) {
                toast("请先填服务器地址再测试")
                return@button
            }
            prefs.serverUrl = url
            prefs.password = pwd
            val testApi = Api(url)
            testApi.restoreCookie(prefs.cookie)
            runApi("正在连接…", {
                val st = testApi.status()
                val verified = if (st.passwordRequired && !st.verified) {
                    testApi.login(pwd).verified
                } else {
                    st.verified
                }
                Triple(st, verified, testApi)
            }, { (st, verified, a) ->
                api = a
                imageLoader = ImageLoader(api, coverDiskDir())
                a.currentCookie()?.let { prefs.cookie = it }
                seedFromServer(st)
                toast(if (verified) "连接成功 v${st.version}" else "已连通，但登录未生效")
                showSetup()
            })
        })
        bar.addView(button("返回") { showSetup() })
        col.addView(hScroll(bar))

        setScreen(ScrollView(this).apply { addView(col) })
        urlField.requestFocus()
    }

    /* --------------------------------------------------------- 订阅源管理（改造新增） */

    /** 订阅源：可持续管理的订阅地址，刷新即增量合并进片源/直播源，不需要每次重新粘贴。 */
    private fun showSubscriptions() {
        currentScreen = "subscriptions"
        val subs = prefs.subscriptions()
        val col = screen(padH = 40, padV = 20)
        col.addView(topBar("订阅源管理", back = { showSetup() },
            tail = "${subs.count { it.enabled }}/${subs.size} 启用"))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("添加订阅", primary = true) { addSubscriptionDialog() })
        bar.addView(button("刷新全部") { refreshAllSubscriptions() })
        col.addView(hScroll(bar))
        col.addView(hintText("订阅地址返回 sources.json / SourceList / 网页导出 JSON；刷新后按地址增量合并，不会重复"))

        if (subs.isEmpty()) {
            col.addView(card().apply {
                setPadding(dp(24), dp(20), dp(24), dp(20))
                addView(TextView(this@MainActivity).apply {
                    text = "还没有订阅源\n添加后可在电视上一键刷新，自动更新片源"
                    setTextColor(Ui.TEXT_DIM); setTextSize(14f); setLineSpacing(dp(4).toFloat(), 1f)
                })
            })
        } else {
            val listView = newList(dividers = false)
            listView.adapter = object : BaseAdapter() {
                override fun getCount() = subs.size
                override fun getItem(position: Int): Any = subs[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val wrap = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL; setPadding(dp(3), dp(3), dp(3), dp(3))
                    }
                    wrap.removeAllViews()
                    wrap.addView(subscriptionRow(subs[position]))
                    return wrap
                }
            }
            listView.setOnItemClickListener { _, _, position, _ -> subscriptionActions(subs[position]) }
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setScreen(col)
    }

    private fun subscriptionRow(s: Subscription): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
        alpha = if (s.enabled) 1f else 0.5f
        val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this@MainActivity).apply {
            text = s.label + if (s.enabled) "" else "（已停用）"
            setTextColor(TEXT_COLOR); setTextSize(17f)
            isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this@MainActivity).apply {
            text = s.url
            setTextColor(Ui.TEXT_FAINT); setTextSize(12f)
            isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        val detail = when {
            s.lastError.isNotEmpty() -> "上次失败：${s.lastError}"
            s.lastSyncAt > 0 -> "上次刷新 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(s.lastSyncAt)) + " · ${s.lastCount} 条"
            else -> "尚未刷新"
        }
        texts.addView(TextView(this@MainActivity).apply {
            text = detail
            setTextColor(if (s.lastError.isNotEmpty()) Ui.DANGER else Ui.TEXT_DIM)
            setTextSize(12f); setPadding(0, dp(3), 0, 0)
            isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun subscriptionActions(s: Subscription) {
        val actions = arrayOf("立即刷新", "修改名称", if (s.enabled) "停用" else "启用", "删除订阅")
        AlertDialog.Builder(this)
            .setTitle(s.label)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> refreshSubscription(s)
                    1 -> inputPage("修改订阅名称", "给这个订阅起个好记的名字", s.name,
                        backTo = { showSubscriptions() }) { v ->
                        prefs.updateSubscription(s.url) { it.copy(name = v) }
                        toast("已改名"); showSubscriptions()
                    }
                    2 -> {
                        prefs.updateSubscription(s.url) { it.copy(enabled = !it.enabled) }
                        showSubscriptions()
                    }
                    3 -> AlertDialog.Builder(this)
                        .setTitle("删除订阅源？").setMessage("只删除订阅本身，已导入的片源会保留")
                        .setPositiveButton("删除") { _, _ ->
                            prefs.saveSubscriptions(prefs.subscriptions().filterNot { it.url == s.url })
                            toast("已删除"); showSubscriptions()
                        }.setNegativeButton("取消", null).show()
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun addSubscriptionDialog() {
        inputPage("添加订阅源", "https://example.com/sources.json", backTo = { showSubscriptions() }) { url ->
            if (url.isEmpty()) { toast("请填订阅地址"); return@inputPage }
            val added = prefs.addSubscriptions(listOf(Subscription(url)))
            if (added == 0) { toast("这个订阅已存在") } else { toast("已添加，正在刷新…") }
            showSubscriptions()
            prefs.subscriptions().firstOrNull { it.url == url }?.let { refreshSubscription(it) }
        }
    }

    private fun refreshAllSubscriptions() {
        val enabled = prefs.subscriptions().filter { it.enabled }
        if (enabled.isEmpty()) { toast("没有启用的订阅源"); return }
        var done = 0
        enabled.forEach { sub ->
            // 依次刷新，各自更新状态；全部结束后重建列表
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val pair = if (prefs.serverUrl.isNotEmpty()) api.importSubscription(sub.url)
                                   else api.fetchSubscriptionDirect(sub.url)
                        mergeSubscriptionResult(pair.first, pair.second)
                    }
                }
                withContext(Dispatchers.Main) {
                    result.fold(
                        onSuccess = { count ->
                            prefs.updateSubscription(sub.url) {
                                it.copy(lastSyncAt = System.currentTimeMillis(), lastCount = count, lastError = "")
                            }
                        },
                        onFailure = { e ->
                            prefs.updateSubscription(sub.url) {
                                it.copy(lastError = e.message ?: e.javaClass.simpleName)
                            }
                        },
                    )
                    done++
                    if (done == enabled.size) { toast("已刷新 ${enabled.size} 个订阅"); showSubscriptions() }
                }
            }
        }
    }

    private fun refreshSubscription(s: Subscription) {
        runApi("正在刷新订阅…", {
            val pair = if (prefs.serverUrl.isNotEmpty()) api.importSubscription(s.url)
                       else api.fetchSubscriptionDirect(s.url)
            mergeSubscriptionResult(pair.first, pair.second)
        }, { count ->
            prefs.updateSubscription(s.url) {
                it.copy(lastSyncAt = System.currentTimeMillis(), lastCount = count, lastError = "")
            }
            toast("刷新完成：${count} 条，已合并进片源")
            showSubscriptions()
        })
    }

    /** 把订阅解析结果合并进本地片源，返回片源数（直播功能已移除，订阅里附带的直播源直接忽略） */
    private fun mergeSubscriptionResult(sources: List<SourceConfig>, lives: List<LiveSource>): Int {
        prefs.addSources(sources)
        return sources.size
    }

    /**
     * 每次冷启动都跑一遍：把所有启用的订阅重新拉一次，合并进片源。
     *
     * 全程后台、零提示 —— 不弹 toast、不打断启动图和首页；网络失败只把错误记进订阅状态，
     * 下次启动再试。本地一条订阅都没有时，用服务端预置的订阅链接兜底（顺带存成订阅，
     * 以后每次启动都能自动更新）。
     */
    @Volatile private var subsRefreshRunning = false
    @Volatile private var subsRefreshPending = false

    private fun autoRefreshSubscriptions() {
        // 启动时（隧道还没就绪）那一轮与隧道就绪后的补拉不并发跑：并发会互相覆盖订阅状态
        // （先失败的那轮把后成功的那轮写好的 lastError 又盖回失败）。正在跑就记一笔，跑完按新线路再来一轮。
        if (subsRefreshRunning) {
            subsRefreshPending = true
            return
        }
        subsRefreshRunning = true
        scope.launch {
            try {
                do {
                    subsRefreshPending = false
                    withContext(Dispatchers.IO) { refreshSubscriptionsOnce() }
                } while (subsRefreshPending)
            } finally {
                subsRefreshRunning = false
            }
        }
    }

    private fun refreshSubscriptionsOnce() {
        var subs = prefs.subscriptions().filter { it.enabled }
        if (subs.isEmpty() && prefs.serverUrl.isNotEmpty()) {
            val urls = runCatching { api.status().defaultSubscriptions }.getOrDefault(emptyList())
            if (urls.isNotEmpty()) {
                prefs.addSubscriptions(urls.map { Subscription(url = it) })
                subs = prefs.subscriptions().filter { it.enabled }
            }
        }
        subs.forEach { sub ->
            val result = runCatching {
                // 内网地址（NAS）服务端代理拉不到，直接 App 直连；公网地址被拦成 HTML 时退回直连再试一次
                val pair = fetchSubscriptionPair(sub.url)
                // 一条都没解析出来不算成功：订阅状态要如实记成失败，下次启动还会再试
                if (pair.first.isEmpty()) {
                    throw IllegalStateException("订阅地址没有解析出片源")
                }
                val count = mergeSubscriptionSources(pair.first)
                if (pair.first.isNotEmpty() && sub.url in prioritySubUrls()) {
                    prefs.prioritySourceUrls = pair.first.joinToString(",") { it.url }
                }
                count
            }
            result.fold(
                onSuccess = { count ->
                    prefs.updateSubscription(sub.url) {
                        it.copy(lastSyncAt = System.currentTimeMillis(), lastCount = count, lastError = "")
                    }
                },
                onFailure = { e ->
                    prefs.updateSubscription(sub.url) {
                        it.copy(lastError = e.message ?: e.javaClass.simpleName)
                    }
                },
            )
        }
    }

    /**
     * 订阅里的片源并入本地：同地址的更新名称/详情（保留用户自己关掉的启停状态），新地址按订阅顺序追加。
     * 不删本地已有的源 —— 手动加的源不能因为订阅变动而消失。
     */
    private fun mergeSubscriptionSources(sources: List<SourceConfig>): Int {
        if (sources.isEmpty()) return 0
        // NAS 经隧道下发的地址是本地端口，先统一换回 NAS 原始地址再合并，避免同一个源入库两条
        val canonical = sources.map { it.copy(url = canonicalNasUrl(it.url)) }
        val current = prefs.sources()
        val incoming = canonical.associateBy { it.url }
        val merged = current.map { old ->
            val fresh = incoming[old.url] ?: return@map old
            old.copy(
                name = fresh.name.ifBlank { old.name },
                detail = fresh.detail.ifBlank { old.detail },
                isAdult = fresh.isAdult,
            )
        }.toMutableList()
        val known = current.map { it.url }.toHashSet()
        canonical.forEach { s -> if (known.add(s.url)) merged.add(s) }
        prefs.saveSources(merged)
        return sources.size
    }

    /* --------------------------------------------------------- 加一清单（jiayi.json） */

    /**
     * 清单地址候选，按顺序试：随包内置的（逗号分隔，靠前的是第一选择）→ 设置里填的 → 「服务器地址 + /jiayi.json」。
     * 自用版本内置地址就能用，不用在 App 里手输。
     */
    private fun manifestUrls(): List<String> {
        val out = LinkedHashSet<String>()
        BuildConfig.MANIFEST_URL.split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .forEach { out.add(it) }
        prefs.manifestUrl.takeIf { it.isNotBlank() }?.let { out.add(it.trim()) }
        val server = prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL }
        if (server.isNotBlank()) out.add(server.trimEnd('/') + "/jiayi.json")
        return out.toList()
    }

    /** 随包内置的第一选择订阅地址（NAS），它有数据时优先用它的片源 */
    private fun prioritySubUrls(): Set<String> =
        BuildConfig.PRIORITY_SUBS.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()

    /** 内网地址：LibreTV 服务端代理拉不到（防 SSRF），必须 App 直连 */
    private fun isLanUrl(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
        return host.startsWith("192.168.") || host.startsWith("10.") ||
            host.startsWith("172.16.") || host.startsWith("172.17.") ||
            host.startsWith("172.18.") || host.startsWith("172.19.") ||
            host.startsWith("172.2") || host.startsWith("172.3") ||
            host == "localhost" || host.startsWith("127.")
    }

    /**
     * 拉一份订阅：内网地址直接 App 直连；公网地址先走服务端代理，被拦成 HTML / 403 时退回直连。
     */
    private fun fetchSubscriptionPair(url: String): Pair<List<SourceConfig>, List<LiveSource>> {
        val pair = fetchSubscriptionPairRaw(url)
        // NAS 经隧道返回的源地址是隧道本地端口（127.0.0.1:38999）；入库前换回 NAS 原始地址，
        // 这样以后直连局域网 / 隧道未就绪时同一个源还能用（rewriteViaTunnel 会在需要时再改写），
        // 也不会因为端口不同把同一个源入库两条。
        return pair.first.map { it.copy(url = canonicalNasUrl(it.url)) } to pair.second
    }

    /**
     * 隧道本地端口（http://127.0.0.1:<TS_LOCAL_PORT>）开头的地址映射回内置的 NAS 原始地址
     * （PRIORITY_SUBS 的第一条订阅所在的 host:port）。不是 NAS 地址的原样返回。
     */
    private fun canonicalNasUrl(url: String): String {
        if (BuildConfig.TS_LOCAL_PORT <= 0) return url
        val tunnelOrigin = "http://127.0.0.1:${BuildConfig.TS_LOCAL_PORT}"
        if (!url.startsWith(tunnelOrigin)) return url
        val first = BuildConfig.PRIORITY_SUBS.split(',').map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return url
        val u = runCatching { java.net.URI(first) }.getOrNull() ?: return url
        val host = u.host
        if (host.isNullOrEmpty()) return url
        val origin = "${u.scheme}://$host" + if (u.port > 0) ":${u.port}" else ""
        return origin + url.removePrefix(tunnelOrigin)
    }

    private fun fetchSubscriptionPairRaw(url: String): Pair<List<SourceConfig>, List<LiveSource>> {
        if (isLanUrl(url) || prefs.serverUrl.isEmpty()) {
            var pair = runCatching { api.fetchSubscriptionDirect(url, 2_500, 5_000) }
                .getOrElse { emptyList<SourceConfig>() to emptyList<LiveSource>() }
            if (pair.first.isEmpty() && prefs.serverUrl.isNotEmpty()) {
                pair = runCatching { api.importSubscription(url) }.getOrDefault(pair)
            }
            return pair
        }
        var pair = runCatching { api.importSubscription(url) }
            .getOrElse { emptyList<SourceConfig>() to emptyList<LiveSource>() }
        if (pair.first.isEmpty()) {
            pair = runCatching { api.fetchSubscriptionDirect(url) }.getOrDefault(pair)
        }
        return pair
    }

    /** 启动图：清单给了 branding.splash 且已下载成功就用它，否则用内置插画 */
    private fun bootSplashFile(): java.io.File? {
        if (prefs.manifestSplashUrl.isBlank()) return null
        val f = java.io.File(cacheDir, "manifest_splash.jpg")
        return if (f.exists() && f.length() > 1024) f else null
    }

    /** 清单里不依赖网络的部分：置顶、公告、家长默认值、片源合并。启动时同步跑一次 */
    private fun applyManifestLocal(m: Manifest) {
        manifest = m
        prefs.notice = m.notice
        if (m.sources.isNotEmpty()) {
            mergeSubscriptionSources(
                m.sources.map {
                    SourceConfig(
                        name = it.name,
                        url = it.url,
                        detail = it.detail,
                        isAdult = it.isAdult,
                        enabled = it.enabled,
                    )
                },
            )
        }
        // 家长默认值只填「用户没动过」的项：改过一次就永远以用户为准
        m.parental?.let { p ->
            if (!prefs.hasKey("daily_limit_min")) p.dailyLimitMinutes?.let { prefs.dailyLimitMinutes = it }
            if (!prefs.hasKey("cache_limit_mb")) p.cacheLimitMb?.let { prefs.cacheLimitMb = it }
            p.quiz?.let { q ->
                if (!prefs.hasKey("quiz_enabled")) q.enabled?.let { prefs.quizEnabled = it }
                if (!prefs.hasKey("quiz_first_ms")) q.firstMs?.let { prefs.quizFirstMs = it }
                if (!prefs.hasKey("quiz_every_ms")) q.everyMs?.let { prefs.quizEveryMs = it }
                if (!prefs.hasKey("quiz_auto_ms")) q.autoMs?.let { prefs.quizAutoMs = it }
            }
        }
    }

    /** 清单里要联网的部分：订阅片源、启动图 */
    private fun applyManifestRemote(m: Manifest) {
        val subUrl = canonicalNasUrl(m.sourcesUrl)
        // 清单自己就是从 sourcesUrl 拉回来的（比如把清单放在了订阅地址上）：再当成订阅拉一次只会空转
        if (subUrl.isNotBlank() && subUrl !in manifestUrls()) {
            if (prefs.subscriptions().none { it.url == subUrl }) {
                prefs.addSubscriptions(listOf(Subscription(url = subUrl, name = "清单片源")))
            }
            runCatching {
                val pair = fetchSubscriptionPair(subUrl)
                if (pair.first.isNotEmpty()) {
                    mergeSubscriptionSources(pair.first)
                    // 第一选择的订阅（NAS）里的片源记下来：搜索时先查它们
                    if (subUrl in prioritySubUrls()) {
                        prefs.prioritySourceUrls = pair.first.joinToString(",") { it.url }
                    }
                }
            }
        }
        val splash = m.branding?.splash.orEmpty()
        val dest = java.io.File(cacheDir, "manifest_splash.jpg")
        if (splash.isBlank()) {
            if (prefs.manifestSplashUrl.isNotBlank()) {
                prefs.manifestSplashUrl = ""
                dest.delete()
            }
        } else if (splash != prefs.manifestSplashUrl) {
            if (ManifestLoader.download(splash, dest)) prefs.manifestSplashUrl = splash
        }
    }

    /** 清单里的更新信息：比当前版本新才落地，旧的清单不会把已经装好的新版本压回去 */
    private fun applyManifestApp(a: ManifestApp) {
        if (a.versionCode <= BuildConfig.VERSION_CODE) return
        applyUpdateInfo(
            AppUpdater.Info(
                versionName = a.versionName,
                versionCode = a.versionCode,
                apkUrl = a.url,
                notes = a.changelog,
                pageUrl = "",
                force = a.force,
                minVersionCode = a.minVersionCode,
            ),
        )
        // 清单是启动后才到的：首页已经画好且当时还没有胶囊，就地重画一次，新版本提示才长得出来
        if (currentScreen == "recommend" && !homeCapsuleShown && updateCapsule() != null) {
            showRecommend()
        }
    }

    /**
     * 启动时后台拉一次清单：所有候选地址都拉，按顺序合并——靠前的（第一选择）有数据的字段优先，
     * 缺的字段逐项回退到后面的地址（NAS 清单只写片源时，置顶/更新/家长控制仍走线上清单）。
     * 某个地址 304 / 断网 / 解析失败就用它上次存下来的原文，全部失败则保留 last-good 不动本地数据。
     */
    private fun refreshManifest() {
        val urls = manifestUrls()
        scope.launch {
            if (urls.isNotEmpty()) {
                val parsed = withContext(Dispatchers.IO) {
                    val list = ArrayList<Manifest>()
                    for (url in urls) {
                        // 隧道就绪时 NAS 地址会改走本地端口（走 DERP 首包可能要 1~2 秒），不再用局域网的短超时
                        val lan = isLanUrl(url) && TunnelManager.activeLocalPort() <= 0
                        val result = ManifestLoader.fetch(
                            url,
                            prefs.manifestEtagOf(url),
                            if (lan) 2_500 else 8_000,
                            if (lan) 5_000 else 15_000,
                        )
                        val body = when {
                            result == null -> prefs.manifestBodyOf(url)
                            result.notModified -> prefs.manifestBodyOf(url)
                            else -> {
                                prefs.saveManifestFor(url, result.body, result.etag)
                                result.body
                            }
                        }
                        if (body.isBlank()) continue
                        ManifestParser.parse(body)?.let { list.add(it) }
                    }
                    ManifestParser.mergeAll(list)
                }
                if (parsed != null) {
                    val pinnedBefore = manifest?.home?.pinned
                    applyManifestLocal(parsed)
                    withContext(Dispatchers.IO) { applyManifestRemote(parsed) }
                    // 置顶变了才重画首页
                    if (currentScreen == "recommend" && pinnedBefore != parsed.home?.pinned) {
                        refreshRecommendSilently()
                    }
                }
            }
            manifest?.app?.let { applyManifestApp(it) }
        }
    }

    /** 冷启动同步用的合并清单：各地址上次存下来的原文按优先级合并，没有就用旧的单份缓存 */
    private fun cachedManifestMerged(): Manifest? {
        val list = manifestUrls().mapNotNull { url ->
            prefs.manifestBodyOf(url).takeIf { it.isNotBlank() }?.let { ManifestParser.parse(it) }
        }
        return ManifestParser.mergeAll(list) ?: prefs.cachedManifest()
    }

    /* --------------------------------------------------------- NAS 同步（改造新增） */

    private fun nasClient(): NasSync = NasSync(prefs.nasUrl, prefs.nasUser, prefs.nasPassword, prefs.nasRemotePath)

    private fun showNasSync() {
        currentScreen = "nassync"
        val col = screen(padH = 40, padV = 18)
        col.addView(topBar("NAS 数据同步", back = { showSetup() }))
        col.addView(hintText("用 WebDAV 把片源/订阅/收藏/观看历史/进度同步到你自己的 NAS（群晖/威联通/绿联等均支持）"))

        col.addView(sectionLabel("WebDAV 地址（含端口，如 http://192.168.1.10:5000）"))
        val urlField = field("http://192.168.1.10:5000", prefs.nasUrl)
        col.addView(urlField)
        col.addView(sectionLabel("账号"))
        val userField = field("NAS 用户名", prefs.nasUser)
        col.addView(userField)
        col.addView(sectionLabel("密码"))
        val passField = field("NAS 密码", prefs.nasPassword, password = true)
        col.addView(passField)
        col.addView(sectionLabel("远程文件路径"))
        val pathField = field("/dpadtv/sync.json", prefs.nasRemotePath)
        col.addView(pathField)

        val bar1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar1.addView(button("保存配置", primary = true) {
            prefs.nasUrl = urlField.text.toString().trim().trimEnd('/')
            prefs.nasUser = userField.text.toString().trim()
            prefs.nasPassword = passField.text.toString()
            prefs.nasRemotePath = pathField.text.toString().trim()
            toast("NAS 配置已保存")
        })
        bar1.addView(button("测试连接") { testNasConnection() })
        col.addView(hScroll(bar1))

        col.addView(sectionLabel("同步操作"))
        val bar2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar2.addView(button("上传到 NAS", primary = true) { nasUpload() })
        bar2.addView(button("从 NAS 恢复") { nasDownloadDialog() })
        col.addView(hScroll(bar2))
        col.addView(hintText("上传=把本机数据快照写到 NAS；恢复=把 NAS 快照拉回来。合并会保留两边数据，覆盖以 NAS 为准。"))

        setScreen(ScrollView(this).apply { addView(col) })
    }

    private fun nasGuard(): Boolean {
        if (prefs.nasUrl.isEmpty()) { toast("请先填 NAS 地址并保存配置"); return false }
        return true
    }

    private fun testNasConnection() {
        if (!nasGuard()) return
        runApi("正在测试 NAS…", { nasClient().test() }, { msg -> toast(msg) })
    }

    private fun nasUpload() {
        if (!nasGuard()) return
        runApi("正在上传到 NAS…", {
            val snap = prefs.exportSnapshot()
            nasClient().upload(snap)
            prefs.nasLastSync = System.currentTimeMillis()
            "ok"
        }, { toast("已上传快照到 NAS") })
    }

    private fun nasDownloadDialog() {
        if (!nasGuard()) return
        AlertDialog.Builder(this)
            .setTitle("从 NAS 恢复数据")
            .setMessage("合并：保留两边、冲突取较新；覆盖：清空本机，完全以 NAS 快照为准。")
            .setPositiveButton("合并") { _, _ -> nasDownload(false) }
            .setNegativeButton("覆盖") { _, _ -> nasDownload(true) }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun nasDownload(replace: Boolean) {
        runApi("正在从 NAS 读取…", {
            val snap = nasClient().download()
                ?: throw IllegalStateException("NAS 上还没有快照文件，请先上传一次")
            val summary = prefs.importSnapshot(snap, replace)
            summary
        }, { summary ->
            toast("恢复完成：$summary")
            showSetup()
        })
    }

    /* ------------------------------------------------------------- 片源管理 */

    /* ------------------------------------------------------------- 片源管理 */

    /** 片源管理：列表为主，导入走独立页面；每条可编辑/停用/上移下移/测试/删除 */
    private fun showSources() {
        // 记录来源：从设置页进来的，返回时回设置；从首页进来的回首页。
        // 导入流程内部会多次回到这里（输入页 → 片源管理），这些情况要沿用原来的来源，
        // 否则「从设置进片源 → 导入 → 返回」会莫名其妙跳回首页。
        sourcesOrigin = when (currentScreen) {
            "setup" -> "setup"
            "sources", "addsource", "input", "manualadd", "files", "qradd" -> sourcesOrigin
            else -> "home"
        }
        currentScreen = "sources"
        val sources = prefs.sources()
        // 重建前先清掉旧引用，避免「全部测试」把状态刷到已经不在屏幕上的 adapter 上
        sourcesList = null
        sourcesAdapter = null
        sourcesTail = null

        val col = screen(padH = 40, padV = 20)
        // 返回目标取决于从哪进来的：设置页进来回设置，首页进来回首页
        val top = topBar(
            "片源管理",
            back = { if (sourcesOrigin == "setup") showSetup() else showRecommend() },
            tail = sourcesTailText(),
        )
        col.addView(top)
        // 统计文字要在「全部测试」结束后原地更新，所以把 tail 那个 TextView 记下来
        sourcesTail = top.getChildAt(top.childCount - 1) as? TextView

        // 只保留两个高频动作（添加 / 全部测试）；「全部启用 / 停用 / 清空」这类批量操作
        // 平时不用、误按代价大，收进「更多」菜单，避免顶部又变回一排等权按钮
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("添加片源", primary = true) { showAddSource() })
        bar.addView(button("订阅源") { showSubscriptions() })
        bar.addView(button("全部测试") { runAllSourceTests() })
        bar.addView(button("更多") { sourceBulkActions() })
        col.addView(hScroll(bar))
        col.addView(hintText("OK 打开操作菜单 · 长按直接启用 / 停用"))

        if (sources.isEmpty()) {
            col.addView(emptySourcesCard())
            // 占位把下面的「直播源」推到底部，空状态才不会孤零零浮在屏幕中间
            col.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            })
        } else {
            // 每行是带底色描边的卡片，不需要分割线
            val listView = newList(dividers = false)
            listView.adapter = object : BaseAdapter() {
                override fun getCount(): Int = sources.size

                override fun getItem(position: Int): Any = sources[position]

                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    // 外层留 3dp 缝：相邻卡片要能看出边界，焦点框也才有地方画
                    val wrap = (convertView as? LinearLayout)
                        ?: LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(3), dp(3), dp(3), dp(3))
                        }
                    wrap.removeAllViews()
                    wrap.addView(sourceRow(sources[position], position))
                    return wrap
                }
            }
            listView.setOnItemClickListener { _, _, position, _ -> sourceActions(position) }
            listView.setOnItemLongClickListener { _, _, position, _ ->
                val list = prefs.sources()
                if (position in list.indices) {
                    list[position] = list[position].copy(enabled = !list[position].enabled)
                    prefs.saveSources(list)
                    toast(
                        if (list[position].enabled) "已启用「${list[position].name}」"
                        else "已停用「${list[position].name}」",
                    )
                    // 重建后把焦点还回这一行，否则焦点会跳到顶部「返回」，
                    // 想连续启用/停用几个源就得每按一次重新往下摸一遍
                    pendingSourceFocus = position
                    showSources()
                }
                true
            }
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            sourcesList = listView
            sourcesAdapter = listView.adapter as BaseAdapter
        }

        val focusRow = pendingSourceFocus
        pendingSourceFocus = null
        // 有指定行时不要走「聚焦第一个控件」的兜底，否则会先落到「返回」再被我们抢回来
        setScreen(col, focusFirst = focusRow == null)
        val lv = sourcesList
        if (focusRow != null && lv != null) {
            lv.post {
                lv.requestFocus()
                if (focusRow in 0 until lv.count) lv.setSelection(focusRow)
            }
        }
    }

    /**
     * 片源列表的一行：序号 + 名称/地址 + 右侧状态。
     *
     * 序号不是装饰 —— 列表顺序就是搜索时逐个请求的顺序，用户上移/下移时需要看得见结果。
     *
     * 状态只说「可用 / 不可用」，不再带条数。`Api.testSource` 返回的第二个值是测试请求
     * 拿到的条目数，它既不是片库大小、也不等于实际能搜到多少（实测：某源搜「我」有 100 条，
     * 测试却返回 0），挂在状态后面只会让人误判。原文案还一度把它当毫秒显示成「可用 · 320ms」。
     */
    private fun sourceRow(s: SourceConfig, index: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
        }
        row.addView(TextView(this).apply {
            text = "%02d".format(index + 1)
            setTextSize(13f)
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, 0, dp(14), 0)
        })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = s.name.ifEmpty { labelOf(s.url) }
            setTextSize(16f)
            setTextColor(if (s.enabled) TEXT_COLOR else Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = s.url
            setTextSize(12f)
            setTextColor(Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val r = prefs.sourceTest(s.url)
        val label = when {
            testingUrls.contains(s.url) -> "测试中…"
            !s.enabled -> "已停用"
            r == null -> "未测试"
            r.first -> "可用"
            else -> "不可用"
        }
        val color = when {
            testingUrls.contains(s.url) -> ACCENT
            !s.enabled -> Ui.TEXT_FAINT
            r == null -> Ui.TEXT_DIM
            r.first -> Ui.OK
            else -> Ui.DANGER
        }
        row.addView(TextView(this).apply {
            text = label
            setTextSize(13f)
            setTextColor(color)
            setPadding(dp(16), 0, 0, 0)
        })
        // 停用的整行压暗：比只在右侧写「已停用」更快扫出来
        if (!s.enabled) row.alpha = 0.55f
        return row
    }

    /** 空状态：与其给一张空白列表，不如把「下一步点哪」直接摆出来 */
    /**
     * 空状态：只解释「片源是什么」。
     *
     * 不再放「从服务器同步 / 手动添加」两个按钮 —— 服务端不一定配了 DEFAULT_SOURCES，
     * 把人往那条路上引经常扑空；真正的入口是顶栏那个「添加片源」，六种方式都在里面。
     */
    private fun emptySourcesCard(): LinearLayout = card().apply {
        setPadding(dp(24), dp(20), dp(24), dp(20))
        addView(TextView(this@MainActivity).apply {
            text = "还没有片源"
            setTextColor(TEXT_COLOR)
            setTextSize(19f)
        })
        addView(TextView(this@MainActivity).apply {
            text = "片源就是提供影片数据的采集站。"
            setTextColor(Ui.TEXT_DIM)
            setTextSize(14f)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
    }

    /** 批量操作：平时用不到，但不给入口就只能一个个点 */
    private fun sourceBulkActions() {
        val onlyAvail = prefs.searchOnlyAvailable
        val actions = arrayOf(
            if (onlyAvail) "搜索仅用可用源（当前：开）" else "搜索仅用可用源（当前：关）",
            "全部启用",
            "全部停用",
            "从服务器配置同步",
            "删除全部片源",
        )
        AlertDialog.Builder(this)
            .setTitle("片源批量操作")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        prefs.searchOnlyAvailable = !onlyAvail
                        toast(
                            if (onlyAvail) "已关闭：搜索时用全部启用的源"
                            else "已开启：搜索时只用「测试可用且有结果」的源",
                        )
                        // 重建以刷新顶部的 共/启用/可用 统计
                        showSources()
                    }
                    1, 2 -> {
                        val list = prefs.sources()
                        if (list.isEmpty()) {
                            toast("还没有片源")
                            return@setItems
                        }
                        val on = which == 1
                        prefs.saveSources(list.map { it.copy(enabled = on) })
                        toast(if (on) "已启用全部 ${list.size} 个" else "已停用全部 ${list.size} 个")
                        showSources()
                    }
                    3 -> importServerConfig()
                    4 -> confirmDeleteAllSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 「真实可用」的判定：启用中 + 最近一次连通性测试成功。
     *
     * 不再要求测试条数 > 0：那个条数是服务端探一次拿回的样本量，和「这个源能不能出货」
     * 不是一回事（实测某源搜「我」能出 100 条，测试却返回 0）。用条数做闸门会把好源误杀，
     * 也让列表里「可用」的行和顶栏「可用 N」对不上。
     */
    private fun isUsableSource(s: SourceConfig): Boolean {
        if (!s.enabled) return false
        val t = prefs.sourceTest(s.url) ?: return false
        return t.first
    }

    /** 清空全部片源：不可撤销的操作，必须二次确认并说清楚影响范围 */
    private fun confirmDeleteAllSources() {
        val n = prefs.sources().size
        if (n == 0) {
            toast("还没有片源")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除全部 $n 个片源？")
            .setMessage("只清空本机列表，服务器上的配置不受影响，之后可以重新同步。")
            .setPositiveButton("删除") { _, _ ->
                prefs.saveSources(emptyList())
                toast("已清空片源")
                showSources()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 全部测试：逐个探测启用中的源，结果写回 Prefs 供列表展示。
     *
     * 关键约束：**测试过程中绝不能整页重建**。早先每测完一个源就调一次 showSources()，
     * 而 setScreen() 会丢掉ListView 的选中行与焦点、并把焦点落到顶部「返回」，
     * 于是每 1~2 秒焦点就被弹回去一次，用户按方向键等于没按（表现为「焦点死锁在返回键上」）。
     * 现在只 notifyDataSetChanged() 刷行状态，选中行与焦点都留在原地。
     */
    private fun runAllSourceTests() {
        val list = prefs.sources().filter { it.enabled }
        if (list.isEmpty()) {
            toast("没有启用的片源")
            return
        }
        toast("正在测试 ${list.size} 个片源…")
        testingUrls.clear()
        list.forEach { testingUrls.add(it.url) }
        refreshSourceRows()
        scope.launch {
            var failed = 0
            for (s in list) {
                val r = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { api.testSource(s.url) }.getOrNull()
                }
                if (r != null) {
                    prefs.saveSourceTest(s.url, r.first, r.second.toLong())
                    if (!r.first) failed++
                }
                testingUrls.remove(s.url)
                withContext(kotlinx.coroutines.Dispatchers.Main) { refreshSourceRows() }
            }
            testingUrls.clear()
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                refreshSourceRows()
                toast(if (failed > 0) "测试完成：$failed 个不可用" else "测试完成：全部可用")
            }
        }
    }

    /**
     * 只刷新片源行的状态文字，不重建页面。
     * AbsListView 在 notifyDataSetChanged() 后会保留选中位置和焦点，这正是我们要的。
     * 顶部统计也一起原地更新 —— 测试结果落库后「可用」数会变。
     */
    private fun refreshSourceRows() {
        if (currentScreen != "sources") return
        sourcesAdapter?.notifyDataSetChanged()
        sourcesTail?.text = sourcesTailText()
    }

    /** 片源页顶栏统计：总数 / 启用数 / 真实可用数（+ 开关状态） */
    private fun sourcesTailText(): String {
        val sources = prefs.sources()
        if (sources.isEmpty()) return "还没有片源"
        val enabled = sources.count { it.enabled }
        val usable = sources.count { isUsableSource(it) }
        return buildString {
            append("共 ${sources.size} · 启用 $enabled · 可用 $usable")
            if (prefs.searchOnlyAvailable) append(" · 搜索仅用可用")
        }
    }

    private fun sourceActions(index: Int) {
        val s = prefs.sources().getOrNull(index) ?: return
        val actions = arrayOf(
            if (s.enabled) "停用（搜索时跳过）" else "启用",
            "编辑名称",
            "编辑地址",
            "上移",
            "下移",
            "测试连通性",
            "删除",
        )
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(actions) { _, which ->
                val cur = prefs.sources()
                if (index !in cur.indices) return@setItems
                when (which) {
                    0 -> {
                        cur[index] = cur[index].copy(enabled = !cur[index].enabled)
                        prefs.saveSources(cur)
                        pendingSourceFocus = index
                        showSources()
                    }
                    1 -> editSourceField(index, name = true)
                    2 -> editSourceField(index, name = false)
                    3 -> swapSources(index, index - 1)
                    4 -> swapSources(index, index + 1)
                    5 -> testSource(cur[index])
                    6 -> {
                        prefs.saveSources(cur.filterIndexed { i, _ -> i != index })
                        toast("已删除")
                        // 删除后焦点落到原位置（删的是最后一个就落到新的最后一行）
                        pendingSourceFocus = index.coerceAtMost(cur.size - 2).coerceAtLeast(0)
                        showSources()
                    }
                }
            }
            .show()
    }

    private fun swapSources(a: Int, b: Int) {
        val list = prefs.sources()
        if (a !in list.indices || b !in list.indices) {
            toast("已经到边了")
            return
        }
        val tmp = list[a]
        list[a] = list[b]
        list[b] = tmp
        prefs.saveSources(list)
        // 焦点跟着这一条走，才能连按上移/下移把源推到目标位置
        pendingSourceFocus = b
        showSources()
    }

    private fun editSourceField(index: Int, name: Boolean) {
        val item = prefs.sources().getOrNull(index) ?: return
        val input = field(
            if (name) "名称" else "https://…/api.php/provide/vod",
            if (name) item.name else item.url,
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(if (name) "片源名称" else "采集站地址")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    val list = prefs.sources()
                    if (index in list.indices) {
                        list[index] =
                            if (name) list[index].copy(name = v) else list[index].copy(url = v)
                        prefs.saveSources(list)
                    }
                    pendingSourceFocus = index
                    showSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testSource(s: SourceConfig) {
        runApi("正在测试「${s.name}」…", { api.testSource(s.url) }, { r ->
            toast(
                if (r.first) "「${s.name}」可用"
                else "「${s.name}」不可用（HTTP ${r.second}）",
            )
        })
    }
    /* --------------------------------------------------------------- 添加片源 */

    /* --------------------------------------------------------------- 添加片源 */

    /** 统一样式的输入页：替代 AlertDialog，风格与全站一致（白框 + 按钮） */
    private fun inputPage(
        title: String,
        hint: String,
        value: String = "",
        multiline: Boolean = false,
        backTo: () -> Unit = { showAddSource() },
        onOk: (String) -> Unit,
    ) {
        currentScreen = "input"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar(title, back = backTo))
        val input = field(hint, value)
        if (multiline) {
            input.setSingleLine(false)
            input.minLines = 8
            input.maxLines = 14
            input.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        }
        col.addView(input)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("确定", primary = true) { onOk(input.text.toString().trim()) })
        col.addView(hScroll(bar))
        setScreen(col)
        input.requestFocus()
    }

    /** 添加片源列表里的一项：标题 + 一句说明 + 可选角标 */
    private class AddOption(
        val title: String,
        val desc: String,
        val badge: String? = null,
        val key: String? = null,
        val run: () -> Unit,
    )

    /** 服务器是否配了默认片源：null=还没问过 / ready / empty / error */
    private var serverSourceState: String? = null

    /** 「从服务器配置同步」那一行的引用：检测回来后原地更新，不重建页面 */
    private var serverSyncRow: View? = null
    private var serverSyncBadge: TextView? = null

    /**
     * 进页面时问一次服务端有没有配默认片源。
     *
     * 多数人不会去 LibreTV 服务端配 DEFAULT_SOURCES，那一项点进去只会拿到「没有片源」。
     * 检测为空就把它置灰并写明「服务器未配置源」，省得白点一次；
     * 有配置才恢复成可点。结果只更新那一行的角标与透明度，不重建页面（否则焦点会被弹回「返回」）。
     */
    private fun detectServerSources() {
        scope.launch {
            val state = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { api.status() }.fold(
                    { st ->
                        if (st.defaultSources.isNotEmpty() || st.defaultSubscriptions.isNotEmpty()) "ready" else "empty"
                    },
                    { "error" },
                )
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                serverSourceState = state
                applyServerSourceState()
            }
        }
    }

    /** 按 serverSourceState 刷新「从服务器配置同步」这一行 */
    private fun applyServerSourceState() {
        val row = serverSyncRow ?: return
        val badge = serverSyncBadge ?: return
        val usable = serverSourceState == "ready"
        badge.text = when (serverSourceState) {
            "ready" -> "最省事"
            "empty" -> "服务器未配置源"
            "error" -> "检测失败"
            else -> "检测中…"
        }
        // 不可用时角标也跟着走灰底，否则亮蓝色标签贴在暗行上会更刺眼
        if (usable) {
            badge.background = Ui.bg(this, Ui.ACCENT, 6)
            badge.setTextColor(INK)
        } else {
            badge.background = Ui.bg(this, Ui.SURFACE_HI, 6, 0, 1, Ui.STROKE)
            badge.setTextColor(Ui.TEXT_FAINT)
        }
        row.alpha = if (usable) 1f else 0.45f
        row.isEnabled = usable
    }

    /** 添加片源：应用内列表（不是弹窗） */
    private fun showAddSource() {
        currentScreen = "addsource"

        // 按「最省事 → 最麻烦」排序，每项一句用途说明。
        // 「从服务器配置同步」提到第一：多数人服务端早就配好了，这一步不用碰电视遥控器打字
        // 扫码放第一位：这是唯一不用在电视上用遥控器敲字、也不用插 U 盘的方式，
        // 手机扫一下就能把订阅文件传上电视。服务端同步退到第二，它只适用于服务端确实
        // 配过 DEFAULT_SOURCES 的人，大部分人第一次进来这里其实是空的。
        val options = listOf(
            AddOption("扫码添加", "手机扫码后在网页里选文件或粘贴", badge = "推荐") { showQrAdd() },
            AddOption("从服务器配置同步", "读取服务端 DEFAULT_SOURCES / 订阅链接", badge = "最省事", key = "server") {
                importServerConfig()
            },
            AddOption("粘贴文本", "从电脑复制 sources.json 内容，粘到这里") {
                inputPage("粘贴 sources.json", "把 sources.json 全文粘到这里", multiline = true) { v ->
                    if (v.isEmpty()) toast("内容为空") else importText(v)
                }
            },
            AddOption("从设备文件选择", "读取 U 盘 / 下载目录里的 .json / .m3u") { pickJsonFile() },
            AddOption("从网址导入", "sources.json、订阅链接或 M3U") {
                inputPage("从网址导入", "https://example.com/sources.json") { u ->
                    if (u.isEmpty()) {
                        toast("请填地址")
                    } else {
                        // 先让服务端代拉并解析：订阅地址（返回源列表 JSON）走这条路最稳，
                        // 电视自己拉 gist / GitHub 经常连不上。拉不动再退回本地下载原文解析。
                        runApi("下载中…", {
                            val parsed = runCatching { api.importSourceList(u) }.getOrDefault(emptyList())
                            parsed to (if (parsed.isEmpty()) api.fetchText(u) else "")
                        }, { (parsed, raw) ->
                            if (parsed.isNotEmpty()) {
                                val added = prefs.addSources(parsed)
                                toast("导入 ${parsed.size} 个片源（新增 $added）")
                                showSources()
                            } else {
                                importText(raw)
                            }
                        })
                    }
                }
            },
            AddOption("手动添加采集站", "只添加一个 CMS 接口地址") { showManualAdd() },
        )

        serverSyncRow = null
        serverSyncBadge = null

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("添加片源", back = { showSources() }))
        col.addView(hintText("越靠上越省事 · 导入按地址去重追加，重复导入不会产生重复项"))
        // 先问一次服务端有没有配默认片源，结果回来只刷新那一行，不重建页面
        detectServerSources()

        val listView = newList(dividers = false)
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = options.size

            override fun getItem(position: Int): Any = options[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val wrap = (convertView as? LinearLayout)
                    ?: LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                    }
                wrap.removeAllViews()
                val opt = options[position]
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(12), dp(16), dp(12))
                    background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
                }
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(TextView(this@MainActivity).apply {
                    text = opt.title
                    setTextColor(TEXT_COLOR)
                    setTextSize(17f)
                })
                opt.badge?.let { badge ->
                    val badgeView = TextView(this@MainActivity).apply {
                        text = badge
                        setTextColor(INK)
                        setTextSize(11f)
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        background = Ui.bg(this@MainActivity, Ui.ACCENT, 6)
                    }
                    titleRow.addView(badgeView, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(10) })
                    if (opt.key == "server") {
                        serverSyncRow = row
                        serverSyncBadge = badgeView
                        applyServerSourceState()
                    }
                }
                texts.addView(titleRow)
                texts.addView(TextView(this@MainActivity).apply {
                    text = opt.desc
                    setTextColor(Ui.TEXT_FAINT)
                    setTextSize(13f)
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
                row.addView(texts, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(this@MainActivity).apply {
                    text = "›"
                    setTextSize(20f)
                    setTextColor(Ui.TEXT_FAINT)
                    setPadding(dp(12), 0, 0, 0)
                })
                wrap.addView(row)
                return wrap
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val opt = options[position]
            if (opt.key == "server" && serverSourceState != "ready") {
                toast(
                    when (serverSourceState) {
                        null -> "正在检测服务器配置…"
                        "error" -> "连不上服务器，用扫码或手动添加吧"
                        else -> "服务器上没有配置默认片源，用扫码或手动添加吧"
                    },
                )
                return@setOnItemClickListener
            }
            opt.run()
        }
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
    }

    /** 手动添加：两个输入框的应用内页面 */
    private fun showManualAdd() {
        currentScreen = "manualadd"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("手动添加采集站", back = { showAddSource() }))
        col.addView(hintText("地址形如 https://xxx/api.php/provide/vod（只支持 Apple CMS JSON 接口）"))
        col.addView(sectionLabel("名称"))
        val nameField = field("可留空，自动取域名")
        col.addView(nameField)
        col.addView(sectionLabel("采集站地址"))
        val urlField = field("https://xxx/api.php/provide/vod")
        col.addView(urlField)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("保存", primary = true) {
            val url = urlField.text.toString().trim().trimEnd('/')
            when {
                url.isEmpty() -> {
                    toast("地址不能为空")
                    urlField.requestFocus()
                }
                // 少了协议头服务端会直接 400，用户看到的只是「添加成功但搜不到」，
                // 不如在保存前拦住
                !url.startsWith("http://") && !url.startsWith("https://") -> {
                    toast("地址要以 http:// 或 https:// 开头")
                    urlField.requestFocus()
                }
                prefs.sources().any { it.url.trimEnd('/') == url } -> {
                    toast("这个地址已经在列表里了")
                }
                else -> {
                    val name = nameField.text.toString().trim().ifEmpty {
                        url.substringAfter("//").substringBefore('/')
                    }
                    prefs.addSources(listOf(SourceConfig(name = name, url = url)))
                    toast("已添加「$name」")
                    showSources()
                }
            }
        })
        col.addView(hScroll(bar))
        setScreen(col)
        nameField.requestFocus()
    }


    /* --------------------------------------------------------------- 扫码添加 */

    private var qrServer: QrAddServer? = null

    /** 扫码添加：App 起一个局域网小网页，二维码里就是这个地址，手机扫码后粘贴 sources.json */
    private fun showQrAdd() {
        currentScreen = "qradd"
        qrServer?.stop()
        val server = QrAddServer(this, 8765) { text ->
            val list = api.parseSourceList(text)
            if (list.isEmpty()) throw IllegalArgumentException("no sources")
            prefs.addSources(list)
            list.size
        }
        qrServer = if (server.start()) server else null
        val url = server.url

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        // 返回时一定要把局域网服务停掉，否则端口一直被占着，下次进来会启动失败
        col.addView(topBar("扫码添加片源", back = {
            qrServer?.stop()
            qrServer = null
            showSources()
        }))
        col.addView(hintText(
            if (qrServer == null) {
                "无法在 8765 端口启动接收服务（可能被占用）"
            } else {
                "手机连着同一个 WiFi，扫码后把 sources.json 粘贴进网页，点提交即可导入。"
            },
        ))

        if (qrServer != null) {
            val sizePx = dp(240)
            val qr = ImageView(this).apply {
                setBackgroundColor(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                roundClip(this, 10)
            }
            val bmp = runCatching {
                val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                    url, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx,
                )
                android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                    for (x in 0 until sizePx) {
                        for (y in 0 until sizePx) {
                            b.setPixel(x, y, if (matrix.get(x, y)) 0xFF04121B.toInt() else 0xFFFFFFFF.toInt())
                        }
                    }
                }
            }.getOrNull()
            if (bmp != null) qr.setImageBitmap(bmp)
            // 二维码居中：原来贴着左边，看着像没排好版
            val qrBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            qrBox.addView(qr, LinearLayout.LayoutParams(sizePx + dp(20), sizePx + dp(20)))
            qrBox.addView(TextView(this).apply {
                setText(url)
                setTextColor(BRIGHTER_TEXT)
                setTextSize(16f)
                setPadding(0, dp(14), 0, 0)
            })
            col.addView(qrBox)
        }

        setScreen(col)
    }
    private fun importServerConfig() {
        runApi("读取服务器配置…", {
            val st = api.status()
            val subs = st.defaultSubscriptions.flatMap { u ->
                runCatching { api.importSubscription(u).first }.getOrDefault(emptyList())
            }
            Triple(st, subs, st.defaultSubscriptions.size)
        }, { (st, subs, _) ->
            val all = st.defaultSources + subs
            val added = if (all.isEmpty()) 0 else prefs.addSources(all)
            if (all.isEmpty()) {
                toast("服务器没配 DEFAULT_SOURCES / DEFAULT_SUBSCRIPTIONS")
                return@runApi
            }
            toast("片源 ${all.size} 个（新增 $added）")
            showSources()
        })
    }

    /** 直播源删除：列出已添加的 M3U 订阅，选一个确认后删掉 */
    private fun removeLiveSourceDialog() {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            toast("还没有直播源")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除直播源")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                confirmRemoveLiveSource(sources[which].url)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmRemoveLiveSource(url: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("删除这个直播源？")
            .setMessage(url)
            .setPositiveButton("删除") { _, _ ->
                val left = prefs.liveUrls().filter { it != url }
                prefs.saveLiveUrls(left)
                if (prefs.activeLiveUrl == url) prefs.activeLiveUrl = left.firstOrNull().orEmpty()
                resetLiveFilters()
                toast(if (left.isEmpty()) "已删除，没有直播源了" else "已删除")
                if (left.isEmpty()) addLiveDialog() else showLive()
            }
            .setNegativeButton("取消", null)
            .create()
        // 遥控器上 AlertDialog 的按钮默认没有焦点，不主动 requestFocus 的话按 OK 毫无反应，
        // 必须先按一次方向键才能选中 —— 删除这种确认框尤其容易被当成「删不掉」
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }
    /* ------------------------------------------------- 搜索结果（卡片网格） */

    private var resultGroups: List<Pair<String, List<SearchItem>>> = emptyList()

    /**
     * 搜索结果：和首页同一套海报网格。
     * 同一片名收成一张卡片（多来源在详情页「换源」里切）。
     */
    private fun showResults() {
        currentScreen = "results"
        val visible = if (sourceFilter.isEmpty()) {
            lastResults
        } else {
            lastResults.filter { it.sourceName == sourceFilter }
        }
        resultGroups = visible.groupBy { it.name }.map { (title, items) -> title to items }

        val col = screen()
        col.addView(topBar(
            "搜索结果",
            back = { backFromResults() },
            tail = "${resultGroups.size} 部 · ${visible.size} 条",
        ))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(chip(
            if (sourceFilter.isEmpty()) "全部来源" else "来源：$sourceFilter",
            active = sourceFilter.isNotEmpty(),
        ) { pickSourceFilter() })
        bar.addView(button("重新搜索") { showHome() })
        col.addView(hScroll(bar))

        if (resultGroups.isEmpty()) {
            col.addView(hintText("没有匹配的结果，换个片名或增加片源试试"))
            setScreen(col)
            return
        }

        val grid = posterGrid(6).apply { setPadding(0, dp(12), 0, 0) }
        grid.adapter = resultsAdapter()
        var resultSel: View? = null
        grid.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long,
            ) {
                if (resultSel != null && resultSel !== view) highlightPosterCell(resultSel, false)
                resultSel = view
                highlightPosterCell(view, grid.hasFocus())
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                highlightPosterCell(resultSel, false)
                resultSel = null
            }
        })
        grid.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && grid.selectedItemPosition == android.widget.AdapterView.INVALID_POSITION &&
                grid.count > 0
            ) grid.setSelection(0)
            highlightPosterCell(resultSel, hasFocus)
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            resultGroups.getOrNull(pos)?.let { openDetail(it.second.first()) }
        }
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
        grid.requestFocus()
    }

    /** 来源筛选：多源搜同一部片时，先把结果收窄到一个采集站 */
    private fun pickSourceFilter() {
        val names = listOf("全部来源") + lastResults.map { it.sourceName }.distinct().sorted()
        AlertDialog.Builder(this)
            .setTitle("只看某个采集站的结果")
            .setItems(names.toTypedArray()) { _, which ->
                sourceFilter = if (which == 0) "" else names[which]
                showResults()
            }
            .show()
    }

    private fun resultsAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount() = resultGroups.size
        override fun getItem(position: Int): Any = resultGroups[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? PosterHolder) ?: buildPoster()
            val group = resultGroups[position]
            val title = group.first
            val items = group.second
            val first = items.first()
            val srcs = items.map { it.sourceName }.distinct()
            // 角标显示「几个来源找得到」，比把来源名塞进标题更省空间
            bindPoster(
                holder,
                first.pic,
                title,
                meta = if (srcs.size > 1) "${srcs.size} 个来源" else srcs.firstOrNull().orEmpty(),
            )
            holder.cell.setOnClickListener { openDetail(first) }
            return holder.cell
        }
    }

    /* --------------------------------------------------------------- 搜索页 */

    /* --------------------------------------------------------------- 热门搜索 */

    /** 搜索页热门搜索：按类型缓存，取首页排行榜前 10 条 */
    private val hotSearchTitles = mutableMapOf<String, List<String>>()

    private fun ensureHotSearch() {
        if (hotSearchTitles.size >= 3) return
        scope.launch {
            val specs = listOf("movie" to "热门", "tv" to "热门", "show" to "综艺")
            for ((type, tag) in specs) {
                if (hotSearchTitles.containsKey(type)) continue
                val items = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { api.douban(type, tag, 0, 10) }.getOrDefault(emptyList())
                }
                hotSearchTitles[type] = items.map { it.title }.filter { it.isNotBlank() }
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (currentScreen == "home") showHome()
            }
        }
    }
    /**
     * 搜索页：只负责「输入」和「挑一个最近搜过的」。
     *
     * 原先把搜索结果也塞在这一页（一个列表），于是同一个数据有两种长相 ——
     * 搜索页是列表、点进去又是海报网格，用户不知道自己在哪。
     * 现在搜索页只做输入，结果统一交给 showResults()。
     */
    private fun showHome() {
        currentScreen = "home"
        val col = screen()

        // 顶栏：品牌 + 片源状态胶囊（点一下直接进片源管理）。
        // 原先这里是 logo 下面再加一行巨大的「搜索」标题 —— logo 已经说明这是哪，
        // 标题纯占地方；换成片源状态，顺手把「为什么搜不到」的常见原因摆到眼前
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 搜索页是从首页进来的二级页，必须有一个看得见的返回键。
        // 只靠系统返回键时，光标还在输入框里，第一次返回会被输入法吃掉，家长会以为退不出去。
        header.addView(button("返回") { showRecommend() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { rightMargin = dp(14) })
        header.addView(brandRow(false), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enabledSources = prefs.sources().count { it.enabled }
        header.addView(chip(
            if (enabledSources == 0) "片源未配置" else "片源 $enabledSources 个",
        ) { showSources() })
        col.addView(header)

        val keywordField = field("输入影片名称…", searchDraft)
        // 热门搜索是异步加载的，加载完会重建这一页；不保留草稿的话，
        // 用户正好在打字时输入会被清空（真机上很难受，也很难复现）
        keywordField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchDraft = s?.toString().orEmpty()
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        keywordField.imeOptions = EditorInfo.IME_ACTION_SEARCH
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 输入框占满剩余宽度：原先写死 580dp，低分辨率电视上会被搜索按钮挤出去
        searchRow.addView(keywordField, LinearLayout.LayoutParams(0, dp(52), 1f))
        searchRow.addView(
            button("搜索", primary = true) { doSearch(keywordField.text.toString()) },
            // 和输入框同为 52dp：原先按钮 44dp，两个控件顶边错位，看着像没对齐
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(52),
            ).apply { leftMargin = dp(10) },
        )
        col.addView(searchRow)

        // 热门搜索：遥控器打字太累，能直接点的就别让人输入。
        // 但原来「电影/剧集/综艺」各占一行标题 + 一行词（共 30 个），一个人一次只看得到
        // 前四五个，剩下全靠横向滚动，等于占掉半个屏幕还没什么用。
        // 现在合并成一行：三类轮流各取 4 个、去重，够点就行。
        ensureHotSearch()
        val hot = listOf("movie", "tv", "show")
            .flatMap { type -> hotSearchTitles[type].orEmpty().take(4) }
            .distinct()
            .take(12)
        if (hot.isNotEmpty()) {
            col.addView(sectionLabel("热门"))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(6))
            }
            hot.forEach { title -> row.addView(chip(title) { doSearch(title) }) }
            col.addView(hScroll(row))
        }

        col.addView(sectionLabel("最近搜索"))
        val history = prefs.searchHistory()
        if (history.isEmpty()) {
            col.addView(hintText(if (prefs.serverUrl.isEmpty())
                "本地模式：输入片名即可用已导入的片源搜索。想要首页海报墙/在线点播，去「设置 → 服务器地址」填 LibreTV 服务地址。"
            else "还没有搜索记录。输入片名按搜索，或点上面的热门词。"))
        } else {
            // 清空历史是低频且不可撤销的操作，放在列表最后一行，
            // 不跟「搜索」抢主操作位（原先是搜索框旁边的一个按钮）
            val listView = newList()
            bindList(listView, history.map { it } + "清空搜索记录", onItem = { idx ->
                if (idx == history.size) {
                    confirmClearSearchHistory()
                } else {
                    doSearch(history[idx])
                }
            })
            col.addView(listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        keywordField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch(keywordField.text.toString())
                true
            } else {
                false
            }
        }

        setScreen(col)
        keywordField.requestFocus()
    }

    /** 清空搜索记录：误按一下就要重新攒，先问一句 */
    private fun confirmClearSearchHistory() {
        AlertDialog.Builder(this)
            .setTitle("清空搜索记录？")
            .setMessage("只会清掉这一页的「最近搜索」，观看记录不受影响。")
            .setPositiveButton("清空") { _, _ ->
                prefs.clearSearchHistory()
                showHome()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 当前这一批搜索结果是「从哪进来的」，决定返回键回到搜索页还是首页 */
    private var resultsFrom = "home"

    private fun doSearch(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) { toast("请输入片名"); return }
        // 在搜索页发起 = 返回时回搜索页；在首页点海报发起 = 返回时回首页
        resultsFrom = if (currentScreen == "home") "home" else "recommend"
        var sources = prefs.sources().filter { it.enabled }
        if (sources.isEmpty()) { toast("没有启用的片源，去「片源管理」开启或添加"); showSources(); return }
        // 「搜索仅用可用源」开关：只搜测试可用且真出过结果的源。
        // 一个可用源都没有时（比如都还没测试过）不硬卡住，退回全部启用源并提示，
        // 否则新装用户把开关一开就再也搜不出任何东西
        if (prefs.searchOnlyAvailable) {
            val usable = sources.filter { isUsableSource(it) }
            if (usable.isNotEmpty()) {
                sources = usable
            } else {
                toast("暂无「可用且有结果」的源，本次仍搜全部 ${sources.size} 个启用源")
            }
        }
        val localMode = prefs.serverUrl.isEmpty()
        val priorityUrls = prefs.prioritySourceUrlSet()
        runApi("正在搜索「$kw」（${sources.size} 个源，可能需要几秒）…", {
            // 第一选择的源（NAS）先单独查：有结果就直接用，没有再走原来的路径
            if (priorityUrls.isNotEmpty()) {
                val first = api.localSearch(kw, sources, priorityUrls)
                if (first.items.isNotEmpty()) return@runApi first
            }
            if (localMode) {
                // 无服务器：直连采集站搜索，不需要 LibreTV 服务端
                api.localSearch(kw, sources, priorityUrls)
            } else {
                val first = api.search(kw, sources)
                // 兜底：豆瓣条目常带「（2023）」「：副标题」这类噪声，采集站匹配不到时再试一次干净片名
                if (first.items.isNotEmpty()) {
                    first
                } else {
                    val cleaned = cleanKeyword(kw)
                    if (cleaned.isNotEmpty() && cleaned != kw) api.search(cleaned, sources) else first
                }
            }
        }, { result ->
            prefs.addSearchHistory(kw)
            lastResults = result.items
            val failedNote = if (result.failures > 0) "（${result.failures} 个源无响应）" else ""
            if (result.items.isEmpty()) {
                // 没搜到就把关键词留在框里，方便改一个字重搜
                toast("没有找到结果$failedNote，换个片名或别的源试试")
                showHome()
            } else {
                searchDraft = ""
                toast("找到 ${result.items.size} 个结果$failedNote")
                showResults()
            }
        })
    }

    /** 采集站的简介常带 <p>/<br>/&nbsp; 这类标记，直接显示会很脏。 */
    private fun stripHtml(text: String): String =
        text.replace(Regex("<[^>]{0,40}>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** 去掉括号注记、年份与标点，得到更可能被采集站命中的片名。 */
    private fun cleanKeyword(keyword: String): String =
        keyword
            .replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), "")
            .replace(Regex("[·:：!！?？,，.。\\-—_~、|]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /* --------------------------------------------------------------- 详情页 */

    /** 详情页状态：detail 还在路上时先画骨架，拿到数据再原地补全 */
    private var detailState = ""            // "" 已就绪 / "loading" / "error"
    private var detailError = ""
    /** 当前详情页对应的搜索结果，用于「换源 / 重试」原地重绘时比对请求是否已经过期 */
    private var openItem: SearchItem? = null

    /** 详情页当前拿到的分集信息（测速结果回来时只改来源标签，不整页重画，免得焦点跳走） */
    private var lastDetail: Detail? = null
    /** 各来源测速结果：sourceUrl -> 结果。同一片名只测一次 */
    private val sourceSpeeds = HashMap<String, SourceSpeed.Result>()
    /** 已经测过速的片名；自动换过一次源后不再重复换，避免来回横跳 */
    private var speedTestedFor = ""
    private var speedAutoSwitched = false
    /** 当前详情页「来源」那一行的胶囊：sourceUrl -> TextView，测速结果回来时原地改文字 */
    private val sourceChips = LinkedHashMap<String, TextView>()
    /** 详情页自动换源：当前片名已经自动尝试过的来源（「源地址|vodId」），避免来回横跳 */
    private val detailAutoTried = HashSet<String>()

    /** 来源胶囊上的文字：源名 + 测速结果（没测完显示「测速中…」） */
    private fun sourceChipLabel(alt: SearchItem, current: Boolean, testing: Boolean): String {
        val name = alt.sourceName.ifEmpty { "来源" }
        val speed = sourceSpeeds[alt.sourceUrl]
        val suffix = when {
            speed != null -> speed.label
            testing -> "测速中…"
            else -> ""
        }
        return (if (current) "● " else "") + name + if (suffix.isEmpty()) "" else " · $suffix"
    }

    /**
     * 换源测速：并发去每个来源拉第一集的第一个分片，量真实下载速率。
     * 结果回来后原地改胶囊文字；如果最快的来源明显比当前来源快（快 30% 以上），
     * 或者当前来源根本不可用，就自动换过去 —— 不用再手动一个个试。
     * 每个片名只测一次、自动换也只换一次，用户手动点过来源之后不再自动换。
     */
    private fun startSourceSpeedTest(item: SearchItem, alternatives: List<SearchItem>) {
        if (speedTestedFor == item.name) return
        speedTestedFor = item.name
        scope.launch {
            val measured = withContext(Dispatchers.IO) {
                val targets = alternatives.take(6)
                val pool = java.util.concurrent.Executors.newFixedThreadPool(targets.size.coerceAtLeast(1))
                try {
                    val futures = targets.map { alt ->
                        pool.submit(java.util.concurrent.Callable {
                            val src = prefs.sources().firstOrNull { it.url == alt.sourceUrl }
                                ?: SourceConfig(alt.sourceName, alt.sourceUrl)
                            val eps = runCatching {
                                if (prefs.serverUrl.isEmpty()) api.localDetail(alt.vodId, src).episodes
                                else api.detail(alt.vodId, src).episodes
                            }.getOrElse {
                                runCatching { api.localDetail(alt.vodId, src).episodes }
                                    .getOrDefault(emptyList())
                            }
                            val first = eps.firstOrNull()
                            if (first.isNullOrBlank()) {
                                android.util.Log.w("DpadTVSpeed", "${alt.sourceName} 没有分集地址 vodId=${alt.vodId}")
                                SourceSpeed.Result(false, 0L, 0L)
                            } else {
                                // 分享页要先还原成真实流地址，否则量到的只是网页
                                val real = runCatching { api.resolvePlayUrl(first) }.getOrDefault(first)
                                android.util.Log.i("DpadTVSpeed", "${alt.sourceName} 测 ${real.take(120)}")
                                SourceSpeed.measure(real)
                            }
                        })
                    }
                    targets.indices.associate { i ->
                        val r = runCatching { futures[i].get() }
                            .getOrDefault(SourceSpeed.Result(false, 0L, 0L))
                        targets[i].sourceUrl to r
                    }
                } finally {
                    pool.shutdownNow()
                }
            }
            sourceSpeeds.putAll(measured)
            if (currentScreen != "detail" || openItem != item) return@launch
            alternatives.forEach { alt ->
                sourceChips[alt.sourceUrl]?.text =
                    sourceChipLabel(alt, alt.sourceUrl == item.sourceUrl, testing = false)
            }
            val best = alternatives
                .mapNotNull { alt -> sourceSpeeds[alt.sourceUrl]?.takeIf { it.ok }?.let { alt to it } }
                .maxByOrNull { it.second.bytesPerSec }
            val cur = sourceSpeeds[item.sourceUrl]
            val faster = best != null && best.first.sourceUrl != item.sourceUrl &&
                (cur == null || !cur.ok || best.second.bytesPerSec > cur.bytesPerSec * 13 / 10)
            if (!speedAutoSwitched && faster) {
                speedAutoSwitched = true
                // 静默自动切到最快来源，不弹提示、不需要用户任何操作
                android.util.Log.i("DpadTVSpeed", "自动切到最快来源：${best!!.first.sourceName} ${best.first.sourceUrl}")
                openDetail(best.first)
            }
        }
    }

    /** 详情页这条来源没有分集/请求失败时，自动换同片的其它来源；全部试完返回 false */
    private fun tryNextDetailSource(item: SearchItem): Boolean {
        val alternatives = lastResults
            .filter { it.name == item.name }
            .distinctBy { it.sourceUrl }
        val next = alternatives.firstOrNull {
            detailAutoTried.add("${it.sourceUrl}|${it.vodId}")
        } ?: return false
        android.util.Log.i("DpadTVSpeed", "「${item.name}」来源 ${item.sourceName} 不可用，自动换到 ${next.sourceName}")
        scope.launch { openDetail(next) }
        return true
    }

    private fun openDetail(item: SearchItem) {
        if (openItem?.name != item.name) {
            sourceSpeeds.clear()
            speedTestedFor = ""
            speedAutoSwitched = false
            detailAutoTried.clear()
        }
        detailAutoTried.add("${item.sourceUrl}|${item.vodId}")
        openItem = item
        detailError = ""
        detailState = "loading"
        lastDetail = null
        // 先出骨架：点一下立刻有反应。原来是先弹一个「正在获取详情…」的遮罩，
        // 网络慢时要盯着黑屏等一秒多，电视上体感很差。
        showDetail(item, null)

        val source = prefs.sources().firstOrNull { it.url == item.sourceUrl }
            ?: SourceConfig(item.sourceName, item.sourceUrl)
        job?.cancel()
        job = scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) {
                    if (prefs.serverUrl.isEmpty()) api.localDetail(item.vodId, source)
                    else api.detail(item.vodId, source)
                }
                // 用户可能已经按返回或换了来源（data class 的相等性刚好够用）
                if (currentScreen != "detail" || openItem != item) return@launch
                if (detail.episodes.isEmpty()) {
                    if (tryNextDetailSource(item)) return@launch
                    detailState = "error"
                    detailError = "这个来源没有可播放地址"
                    showDetail(item, null)
                } else {
                    detailState = ""
                    lastDetail = detail
                    showDetail(item, detail)
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (e: Exception) {
                if (currentScreen != "detail" || openItem != item) return@launch
                if (tryNextDetailSource(item)) return@launch
                detailState = "error"
                detailError = describe(e)
                showDetail(item, null)
            }
        }
    }

    private fun showDetail(item: SearchItem, detail: Detail?) {
        currentScreen = "detail"
        val episodes = detail?.episodes.orEmpty()
        val title = detail?.info?.title?.takeIf { it.isNotEmpty() } ?: item.name
        val coverUrl = detail?.info?.cover?.takeIf { it.isNotEmpty() } ?: item.pic

        val col = screen(padH = 48, padV = 18)
        col.addView(topBar(
            "详情",
            back = { backFromDetail() },
            tail = when {
                episodes.isNotEmpty() -> "共 ${episodes.size} 集"
                detailState == "loading" -> "加载中…"
                detailState == "error" -> "加载失败"
                else -> ""
            },
        ))

        // 封面 + 文字信息做成头部：电视上纯文字太干，有封面能一眼确认是不是要找的那部片
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        // 很多电视盒子只有 540dp 高，头部每多占一行，选集网格就少一行。
        // 矮屏幕上简介收成 2 行、封面收窄，优先保证集数可见。
        val compact = resources.displayMetrics.heightPixels / resources.displayMetrics.density < 620f
        // 封面从 140×200 收到 108×154：窄一点才能把纵向空间让给选集网格
        val cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Ui.SURFACE_HI)
            roundClip(this)
        }
        header.addView(
            cover,
            LinearLayout.LayoutParams(dp(108), dp(if (compact) 132 else 154)),
        )

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), 0, 0, 0)
        }
        info.addView(TextView(this).apply {
            text = title
            setTextSize(25f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        // 元信息收成一行：年份 · 地区 · 状态 · 来源。集数在右上角，这里不重复
        info.addView(TextView(this).apply {
            text = listOfNotNull(
                (detail?.info?.year ?: item.year).takeIf { it.isNotEmpty() },
                detail?.info?.area?.takeIf { it.isNotEmpty() },
                (detail?.info?.remarks ?: item.remarks).takeIf { it.isNotEmpty() },
                item.sourceName.takeIf { it.isNotEmpty() },
            ).joinToString("  ·  ").ifEmpty { " " }
            setTextSize(14f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(0, dp(8), 0, 0)
        })
        val actor = detail?.info?.actor.orEmpty()
        val desc = stripHtml(detail?.info?.desc.orEmpty())
        if (actor.isNotEmpty()) {
            info.addView(TextView(this).apply {
                text = "主演  $actor"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            })
        }
        if (desc.isNotEmpty()) {
            info.addView(TextView(this).apply {
                setText(desc)
                setTextColor(Ui.TEXT_DIM)
                setTextSize(14f)
                setLineSpacing(dp(5).toFloat(), 1f)
                // 简介固定 2–3 行，全文走「简介」按钮的弹窗 —— 展开会顶掉选集网格
                maxLines = if (compact) 2 else 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0)
            })
        }
        header.addView(info, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(header)

        if (coverUrl.isNotEmpty()) {
            imageLoader.load(coverUrl, dp(240), dp(350)) { bmp -> bmp?.let { cover.setImageBitmap(it) } }
        }

        // 进度：以观看历史的时间戳为准，而不是「集数最大的那一集」——
        // 用户可能回去重看某一集，那一次才是真正的「上次看到哪」。
        // 只认「有进度且没播完」的记录：播完时 progress 会被清零，历史条目还在。
        val lastWatched = prefs.history().firstOrNull {
            episodes.contains(it.playUrl) && prefs.progressOf(it.playUrl) > 0
        }
        val resumeIndex = lastWatched?.let { episodes.indexOf(it.playUrl) } ?: -1
        val watchedCount = episodes.count { prefs.progressOf(it) > 0 }

        /* ---- 操作行：继续观看 / 从头播放 / 简介 / 换源，一行放不下就横向滚动 ---- */
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        var primaryAction: View? = null

        if (episodes.isNotEmpty()) {
            val watchedAt = formatTime(lastWatched?.positionMs ?: 0L)
            val label = when {
                resumeIndex >= 0 && episodes.size > 1 ->
                    "▶   继续观看 · 第 ${resumeIndex + 1} 集 · $watchedAt"
                resumeIndex >= 0 -> "▶   继续观看 · $watchedAt"
                episodes.size == 1 -> "▶   播放"
                else -> "▶   从第 1 集播放"
            }
            val playBtn = button(label, primary = true) {
                playFromList(
                    episodes, resumeIndex.coerceAtLeast(0), title, coverUrl,
                    vodId = item.vodId, sourceUrl = item.sourceUrl, sourceName = item.sourceName,
                )
            }
            primaryAction = playBtn
            actionRow.addView(playBtn)
            // 有进度时给一个「从头开始」的出口，否则用户只能续播，没法重看
            if (resumeIndex >= 0) {
                actionRow.addView(button("从头播放") {
                    playFromList(
                        episodes, 0, title, coverUrl, fromStart = true,
                        vodId = item.vodId, sourceUrl = item.sourceUrl, sourceName = item.sourceName,
                    )
                })
            }
        }

        if (desc.length > 90) {
            actionRow.addView(button("简介") { showDescDialog(title, desc) })
        }
        if (actionRow.childCount > 0) col.addView(hScroll(actionRow))

        // 换源单独一行：这是这个 App 的核心操作（一个源挂了立刻换下一个），
        // 混在操作行里会被挤到屏幕外，用户根本发现不了。
        val alternatives = lastResults
            .filter { it.name == item.name }
            .distinctBy { it.sourceUrl }
        sourceChips.clear()
        if (alternatives.size > 1) {
            val sourceRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            sourceRow.addView(TextView(this).apply {
                text = "来源"
                setTextSize(13f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, 0, dp(12), 0)
            })
            alternatives.take(8).forEach { alt ->
                val current = alt.sourceUrl == item.sourceUrl
                val chipView = chip(sourceChipLabel(alt, current, testing = true), active = current) {
                    if (!current) openDetail(alt)
                }
                sourceChips[alt.sourceUrl] = chipView
                sourceRow.addView(chipView)
            }
            col.addView(hScroll(sourceRow))
        }
        if (detail != null && alternatives.size > 1) {
            startSourceSpeedTest(item, alternatives)
        }

        // 集数还没到（加载中 / 失败）：给状态和重试，不占选集网格的位置
        if (episodes.isEmpty()) {
            col.addView(TextView(this).apply {
                text = when (detailState) {
                    "loading" -> "正在获取选集…"
                    "error" -> "获取失败：$detailError"
                    else -> ""
                }
                setTextSize(15f)
                setTextColor(if (detailState == "error") Ui.DANGER else Ui.TEXT_DIM)
                setPadding(0, dp(18), 0, 0)
            })
            if (detailState == "error") {
                val retry = button("重试", primary = true) { openDetail(item) }
                col.addView(retry, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(10) })
                if (primaryAction == null) primaryAction = retry
            }
            setScreen(col, focusFirst = false)
            col.post {
                // 没有主按钮时退回到第一个可聚焦控件（返回 / 来源），
                // 否则整页没有焦点，遥控器按下去毫无反应
                (primaryAction ?: firstFocusable(col))?.requestFocus()
            }
            return
        }

        col.addView(sectionLabel(buildString {
            append("选集  ·  共 ${episodes.size} 集")
            if (watchedCount > 0) append("  ·  已看 $watchedCount")
        }))

        val epGrid = newGrid().apply {
            numColumns = 8
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
        }
        epGrid.adapter = object : BaseAdapter() {
            override fun getCount() = episodes.size
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                // 外层留 3dp 边距，选中描边才有地方画（描边画在 item 边界，被不透明背景盖住就看不见了）
                val box = (convertView as? FrameLayout) ?: FrameLayout(this@MainActivity).apply {
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    addView(TextView(this@MainActivity).apply {
                        gravity = Gravity.CENTER
                        setTextSize(15f)
                        setPadding(dp(6), dp(11), dp(6), dp(11))
                    }, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                // 只写序号：8 列时「第 12 集」太宽，标题里已经写明这是选集
                val tv = box.getChildAt(0) as TextView
                val watched = prefs.progressOf(episodes[position]) > 0
                tv.text = "${position + 1}"
                tv.setTextColor(if (watched) Ui.TEXT_FAINT else TEXT_COLOR)
                tv.background = Ui.bg(
                    this@MainActivity,
                    if (watched) 0xFF1F165C.toInt() else Ui.SURFACE,
                    Ui.R_BTN,
                )
                return box
            }
        }
        epGrid.setOnItemClickListener { _, _, position, _ ->
            playFromList(
                episodes, position, title, coverUrl,
                vodId = item.vodId, sourceUrl = item.sourceUrl, sourceName = item.sourceName,
            )
        }
        col.addView(epGrid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col, focusFirst = false)
        val target = primaryAction
        col.post {
            // 默认焦点落在「继续观看」上，而不是左上角的返回键 ——
            // 否则一进详情页按 OK 就直接退回去了
            target?.requestFocus()
            if (resumeIndex > 0) epGrid.setSelection(resumeIndex)
        }
    }

    /** 完整简介：详情页只留 3 行，全文放弹窗里，避免挤掉选集网格 */
    private fun showDescDialog(title: String, text: String) {
        val box = ScrollView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(TextView(this@MainActivity).apply {
                setText(text)
                setTextSize(15f)
                setTextColor(Ui.TEXT_DIM)
                setLineSpacing(dp(6).toFloat(), 1f)
            })
        }
        // 只接受 setView(View) / setView(Int) 两个重载；带四个内边距那个重载在新 SDK 里已不可见，
        // 边距统一由上面 ScrollView 自己的 padding 负责
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 详情页的返回目标：有结果就回结果页，直接从首页点进来则回首页 */
    private fun backFromDetail() {
        if (lastResults.isNotEmpty()) showResults() else showRecommend()
    }

    /** 结果页的返回目标：从搜索页搜的回搜索页，从首页海报搜的直接回首页 */
    private fun backFromResults() {
        if (resultsFrom == "home") showHome() else showRecommend()
    }

    /** 从 m3u8 路径里取一个可读标签，例如 .../HD国语版/index.m3u8 → HD国语版 */
    private fun labelOf(url: String): String {
        val parts = url.substringBefore('?').split('/')
        return when {
            parts.size >= 2 -> parts[parts.size - 2]
            else -> ""
        }
    }

    /** 单集播放（直播频道、观看历史都用这个） */
    private fun play(
        url: String,
        title: String,
        isLive: Boolean = false,
        cover: String = "",
    ) = playFromList(listOf(url), 0, title, cover = cover, isLive = isLive)

    /**
     * 直播：把整个频道列表交给播放器，而不是只传当前这一个。
     * 播放器据此提供「上一频道 / 下一频道」，切台时不用退回列表重选。
     */
    private fun playLive(channels: List<Channel>, index: Int) {
        if (channels.isEmpty()) return
        val idx = index.coerceIn(0, channels.lastIndex)
        playFromList(
            urls = channels.map { it.url },
            index = idx,
            title = channels[idx].name,
            isLive = true,
            itemTitles = channels.map { it.name },
        )
    }

    /** 整季播放：把整个集数列表交给播放器，一集放完自动进下一集 */
    private fun playFromList(
        urls: List<String>,
        index: Int,
        title: String,
        cover: String = "",
        fromStart: Boolean = false,
        isLive: Boolean = false,
        itemTitles: List<String> = emptyList(),
        vodId: String = "",
        sourceUrl: String = "",
        sourceName: String = "",
    ) {
        if (urls.isEmpty()) return
        // 直播统一走服务端代理：地方台直连经常被地区限制或断流，网页版就是靠代理播的
        val finalUrls = if (isLive) urls.map { api.proxyUrl(it) } else urls
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(finalUrls))
            if (isLive) putExtra(PlayerActivity.EXTRA_COOKIE, api.sessionCookie)
            // 当前来源标识：播放失败时播放器据此自动换到其它片源，跳过这个已经失效的源
            if (!isLive) {
                putExtra(PlayerActivity.EXTRA_VOD_ID, vodId)
                putExtra(PlayerActivity.EXTRA_SOURCE_URL, sourceUrl)
                putExtra(PlayerActivity.EXTRA_SOURCE_NAME, sourceName)
            }
            // 每一集/每个频道各自的标题：切台后片名要跟着变，不能一直显示进来时的那个
            if (itemTitles.isNotEmpty()) {
                putStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES, ArrayList(itemTitles))
            }
            putExtra(PlayerActivity.EXTRA_INDEX, index.coerceIn(0, urls.size - 1))
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_COVER, cover)
            // 「从头播放」要忽略续播记录，否则点它会接着上次的位置放
            putExtra(PlayerActivity.EXTRA_FROM_START, fromStart)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, isLive)
        })
    }

    /* ------------------------------------------------------------ 简易适配器 */

    /* --------------------------------------------------------------- 直播页 */

    private fun showLive() {
        currentScreen = "live"
        val sources = prefs.liveSources()
        if (sources.isEmpty() && !liveShowFavorites) {
            addLiveDialog()
            return
        }
        val active = prefs.activeLiveUrl.ifEmpty { sources.firstOrNull()?.url.orEmpty() }
        val activeLabel = sources.firstOrNull { it.url == active }?.label ?: "未命名"

        // 收藏夹：不分直播源，直接铺收藏列表
        if (liveShowFavorites) {
            val favs = favoritesAsChannels()
            renderLivePage(
                shown = favs,
                title = "收藏夹",
                tail = if (favs.isEmpty()) "还没有收藏" else "${favs.size} 个频道 · 不分直播源",
                activeLabel = activeLabel,
            )
            return
        }

        if (liveChannelSource != active || liveChannels.isEmpty()) {
            // 源变了（或首次进入）就清掉上一次的分组/可用筛选，否则可能筛出空列表
            liveGroupFilter = ""
            liveOnlyAlive = false
            runApi("正在加载频道…", { api.liveChannels(active) }, { list ->
                liveChannels = list
                liveChannelSource = active
                liveProbeResult.clear()
                if (list.isEmpty()) toast("没解析到频道，换个直播源试试") else showLive()
            })
            return
        }

        // 有的 m3u 没有 group-title（iptv-org 的 streams/cn.m3u 就是），服务端只能全给「其他」，
        // 这种时候按频道名兜底归类，总比 500 行挤在一起强
        val channels = if (hasUsableGroups()) liveChannels else liveChannels.map { c ->
            c.copy(group = inferLiveGroup(c.name))
        }
        var shown = channels
        if (liveGroupFilter.isNotEmpty()) shown = shown.filter { it.group == liveGroupFilter }
        if (liveOnlyAlive) shown = shown.filter { liveProbeResult[it.url] == true }

        val dead = liveProbeResult.count { !it.value }
        val tail = buildString {
            append("${shown.size}/${channels.size} 个频道")
            if (liveProbeResult.isNotEmpty()) append(" · 死链 $dead")
        }
        renderLivePage(shown, "直播", tail, activeLabel)
    }

    /** 直播页统一的渲染：频道列表 + 顶部操作条，两种模式（当前源 / 收藏夹）共用 */
    private fun renderLivePage(shown: List<Channel>, title: String, tail: String, activeLabel: String) {
        liveShown = shown
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(20), dp(40), dp(16))
        }
        col.addView(topBar(title, back = { showRecommend() }, tail = tail))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (liveShowFavorites) {
            bar.addView(button("返回频道") { liveShowFavorites = false; showLive() })
        } else {
            bar.addView(button("源：" + activeLabel.take(12)) { pickLiveSource() })
            bar.addView(button("添加直播源") { addLiveDialog() })
            bar.addView(button("删除") { removeLiveSourceDialog() })
            bar.addView(
                button(if (liveGroupFilter.isEmpty()) "分组" else "分组：" + liveGroupFilter.take(10)) {
                    val groups = listOf("全部分组") + liveShown.map { it.group }.distinct().sorted()
                    AlertDialog.Builder(this)
                        .setTitle("按分组筛选")
                        .setItems(groups.toTypedArray()) { _, which ->
                            liveGroupFilter = if (which == 0) "" else groups[which]
                            showLive()
                        }
                        .show()
                },
            )
        }
        bar.addView(button(if (liveShowFavorites) "收藏夹中" else "收藏夹") {
            if (!liveShowFavorites) liveShowFavorites = true
            showLive()
        })
        bar.addView(button("测活") { probeLiveChannels(liveShown) })
        if (!liveShowFavorites) {
            bar.addView(button(if (liveOnlyAlive) "只看可用 ✓" else "只看可用") {
                if (!liveOnlyAlive && liveProbeResult.isEmpty()) {
                    // 还没测过就开筛选只会得到空列表，先提示去测活
                    toast("还没有测活结果，先点「测活」")
                } else {
                    liveOnlyAlive = !liveOnlyAlive
                    showLive()
                }
            })
        }
        col.addView(hScroll(bar))

        col.addView(hintText("选中频道后：按右键收藏 ★，按左键取消收藏"))

        val sorted = shown.sortedWith(compareBy({ it.group }, { it.name }))
        liveSorted = sorted
        val listView = newList()
        liveListView = listView
        // 单焦点遥控器上「先选中行、再挪到按钮点收藏」根本走不通，
        // 所以收藏/取消收藏直接绑在列表的左右键上，按完原地刷新星标
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = liveSorted.size
            override fun getItem(position: Int): Any = liveSorted[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setTextSize(17f)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                val ch = liveSorted[position]
                tv.text = liveRowLabel(ch)
                tv.setOnClickListener { playLive(liveSorted, position) }
                applyFocusStyle(tv, Color.TRANSPARENT, tv)
                return tv
            }
        }
        listView.adapter = adapter
        listView.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                livePos = position
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        // 原地刷新某一行的文字：既保留焦点，也避免 notifyDataSetChanged 把选中位置打回 0
        fun refreshRow(pos: Int) {
            val child = listView.getChildAt(pos - listView.firstVisiblePosition) as? TextView
            liveSorted.getOrNull(pos)?.let { child?.text = liveRowLabel(it) }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            playLive(liveSorted, position)
        }
        listView.setOnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            // 用自己记的 livePos：selectedItemPosition 在数据刷新后会失效
            val pos = livePos
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            when {
                // 有些遥控器的 OK 不走 onItemClick，这里兜一下
                isOk -> {
                    playLive(liveSorted, pos)
                    true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (!prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast("已收藏：${ch.name}")
                        refreshRow(pos)
                    } else {
                        toast("已经在收藏夹里了")
                    }
                    true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast("已取消收藏：${ch.name}")
                        if (liveShowFavorites) showLive() else refreshRow(pos)
                    } else {
                        toast("这个频道还没收藏")
                    }
                    true
                }
                else -> false
            }
        }
        col.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
        listView.requestFocus()
    }

    /** 行首色点：绿=测活通过，红=连不上，没有点=还没测；收藏的再加一颗星 */
    private fun liveRowLabel(c: Channel): CharSequence {
        val fav = prefs.isFavorite(c.url)
        val color = when (liveProbeResult[c.url]) {
            true -> Ui.OK
            false -> Ui.DANGER
            null -> 0
        }
        val text = "${c.group}  ·  ${c.name}"
        if (color == 0 && !fav) return text
        val prefix = StringBuilder()
        if (fav) prefix.append("★ ")
        val dotIndex = if (color != 0) { prefix.append("● "); prefix.length - 2 } else -1
        val sp = SpannableString(prefix.toString() + text)
        if (dotIndex >= 0) {
            sp.setSpan(ForegroundColorSpan(color), dotIndex, dotIndex + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (fav) {
            sp.setSpan(ForegroundColorSpan(Ui.SUN), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    private fun favoritesAsChannels(): List<Channel> =
        prefs.favorites().map { Channel(it.name, it.url, it.group.ifEmpty { "收藏" }, "") }

    /** 换源时把「分组筛选」和「只看可用」一起清掉，否则新源里可能一个都筛不出来 */
    private fun resetLiveFilters() {
        liveGroupFilter = ""
        liveOnlyAlive = false
        liveProbeResult.clear()
        liveChannels = emptyList()
        liveChannelSource = ""
    }

    /** 当前源的分组信息是否可用：全都空或全是一个「其他」就说明 m3u 里没带分组 */
    private fun hasUsableGroups(): Boolean =
        liveChannels.map { it.group.trim() }.filter { it.isNotEmpty() && it != "其他" }.distinct().size > 1

    /** 没有分组的源，按频道名粗分类 —— 只是让列表能看，不追求精确 */
    private fun inferLiveGroup(name: String): String = when {
        name.contains("CCTV", true) || name.contains("央视", true) -> "央视"
        name.contains("卫视") -> "卫视"
        name.contains("春晚") -> "春晚"
        name.contains("4K", true) || name.contains("8K", true) -> "4K/8K"
        name.contains("电影") || name.contains("影视") || name.contains("剧场") -> "影视"
        name.contains("少儿") || name.contains("动画") || name.contains("卡通") -> "少儿"
        name.contains("纪录") || name.contains("纪实") -> "纪录"
        name.contains("体育") || name.contains("足球") || name.contains("篮球") -> "体育"
        name.contains("新闻") -> "新闻"
        name.contains("音乐") || name.contains("MV", true) -> "音乐"
        name.contains("地方") || name.contains("都市") -> "地方"
        else -> {
            // 关键词都没命中时：中文名归「其他」，英文名按首字母分桶
            // （iptv-org 的 cn.m3u 全是英文台名，不这么做就是 500 多行挤在一个「其他」里）
            val c = name.firstOrNull()
            if (c != null && c.code < 128 && c.isLetter()) c.uppercaseChar().toString() else "其他"
        }
    }

    /**
     * 给当前列表逐个探活（并发 8 路，单个 4 秒超时）。
     * 一次最多测 80 个：500 多个频道全测要等太久，先把当前分组测明白更实用。
     */
    private fun probeLiveChannels(list: List<Channel>) {
        if (list.isEmpty()) {
            toast("没有可测的频道")
            return
        }
        val target = list.take(80)
        scope.launch {
            progress("正在测活 ${target.size} 个频道…")
            val results = withContext(Dispatchers.IO) {
                val out = mutableListOf<Pair<Channel, Boolean>>()
                for (chunk in target.chunked(8)) {
                    out += chunk.map { ch ->
                        async(Dispatchers.IO) { ch to runCatching { api.probe(ch.url) }.getOrDefault(false) }
                    }.awaitAll()
                }
                out
            }
            dismissProgress()
            results.forEach { (ch, ok) -> liveProbeResult[ch.url] = ok }
            val ok = results.count { it.second }
            toast("测活完成：$ok/${results.size} 个能连上")
            showLive()
        }
    }

    private fun pickLiveSource() {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            addLiveDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("选择直播源")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                prefs.activeLiveUrl = sources[which].url
                resetLiveFilters()
                showLive()
            }
            .setPositiveButton("添加新的", { _, _ -> addLiveDialog() })
            .show()
    }

    private fun addLiveDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(hintText("填 M3U 播放列表地址。服务端会去抓这个地址，所以必须是公网可访问的（内网地址会被拒）。"))
        val nameField = field("名称（可留空）")
        box.addView(nameField)
        val urlField = field("https://iptv-org.github.io/iptv/countries/cn.m3u")
        box.addView(urlField)
        AlertDialog.Builder(this)
            .setTitle("添加直播源")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val u = urlField.text.toString().trim()
                if (u.isEmpty()) return@setPositiveButton
                val name = nameField.text.toString().trim()
                val list = prefs.liveSources()
                if (list.none { it.url == u }) list.add(LiveSource(name, u))
                prefs.saveLiveSources(list)
                prefs.activeLiveUrl = u
                resetLiveFilters()
                showLive()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /* ------------------------------------------------------------ 继续观看 */

    /** 继续观看：卡片形式（封面 + 片名 + 进度） */
    private fun showHistoryCards() {
        // 历史里缺封面的记录：用片名反查一次，拿到海报就写回（最多补 5 条）
        prefs.history().filter { it.cover.isEmpty() }.take(5).forEach { h ->
            scope.launch {
                val items = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        api.search(h.title, prefs.sources().filter { it.enabled }).items
                    }.getOrDefault(emptyList())
                }
                val cover = items.firstOrNull { it.name == h.title }?.pic
                    ?: items.firstOrNull()?.pic.orEmpty()
                if (cover.isNotEmpty()) {
                    prefs.updateHistoryCover(h.playUrl, cover)
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (currentScreen == "history") showHistoryCards()
                    }
                }
            }
        }
        currentScreen = "history"
        val items2 = prefs.history()
        val col = screen()
        col.addView(topBar(
            "继续观看",
            back = { showRecommend() },
            tail = "${items2.size} 条",
        ))

        if (items2.isEmpty()) {
            col.addView(hintText("还没有观看记录。播过的片子会出现在这里，方便接着看。"))
            setScreen(col)
            return
        }

        col.addView(sectionLabel("选中即从上次位置继续播放 · 长按删除"))
        val grid = posterGrid(6)
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = items2.size
            override fun getItem(position: Int): Any = items2[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder = (convertView?.tag as? HistoryHolder) ?: buildHistoryCard()
                val h = items2[position]
                bindHistoryCard(holder, h)
                holder.cell.setOnClickListener { play(h.playUrl, h.title) }
                return holder.cell
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            items2.getOrNull(pos)?.let { play(it.playUrl, it.title) }
        }
        var histSel: View? = null
        grid.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long,
            ) {
                if (histSel != null && histSel !== view) highlightPosterCell(histSel, false)
                histSel = view
                highlightPosterCell(view, grid.hasFocus())
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                highlightPosterCell(histSel, false)
                histSel = null
            }
        })
        grid.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && grid.selectedItemPosition == android.widget.AdapterView.INVALID_POSITION &&
                grid.count > 0
            ) grid.setSelection(0)
            highlightPosterCell(histSel, hasFocus)
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            prefs.removeHistory(items2[pos].playUrl)
            toast("已删除该条")
            showHistoryCards()
            true
        }
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        col.addView(
            button("清空观看历史") {
                prefs.clearHistory()
                toast("已清空")
                showHistoryCards()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(10) },
        )

        setScreen(col)
        col.post { col.findFocus() ?: col.requestFocus() }
    }
    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }

    /* ------------------------------------------------------------ 推荐首页 */

    /**
     * 首页的返回层级：卡片 → 顶部按钮栏 → 退出确认。
     *
     * 原来是直接 super.onBackPressed()，焦点停在卡片上时误按返回就把应用杀了；
     * 遥控器的返回键和方向键挨得很近，这个代价太大。所以按 Android TV 的通行做法分两级退。
     */
    private fun backFromRecommend() {
        val bar = homeBar
        val focused = currentFocus
        if (bar != null && (focused == null || !isInBar(focused, bar))) {
            // 焦点还在海报网格（或页面某处）上：先退回顶部按钮，不退出
            val target = bar.findViewWithTag<View>(TAG_ACTIVE_TAB) ?: firstFocusable(bar)
            if (target != null) {
                target.requestFocus()
                return
            }
        }
        confirmExit()
    }

    /** 焦点是否落在顶部按钮栏内。按钮在 HorizontalScrollView 里，只比 parent 不够 */
    private fun isInBar(view: View, bar: ViewGroup): Boolean {
        var p: android.view.ViewParent? = view.parent
        while (p != null) {
            if (p === bar) return true
            p = p.parent
        }
        return false
    }

    /** 退出确认：多一层确认，避免遥控器误触直接结束应用 */
    private fun confirmExit() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("退出加一？")
            .setMessage("播放进度已经保存，下次打开可以接着看。")
            .setPositiveButton("退出") { _, _ -> finish() }
            .setNegativeButton("取消", null)
            .create()
        // 默认焦点给「取消」：这个弹窗存在的意义就是防误触，
        // 默认停在「退出」上，误触者再按一下 OK 就真退了
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

    /* ------------------------------------------------------ 加一专享 · 儿童电视首页 */

    /** 上次没看完的记录：进度 >5s 且离结尾还有 1 分钟以上，按最近观看排序 */
    private fun jiaResumeEntry(): HistoryEntry? {
        return prefs.history().sortedByDescending { it.updatedAt }.firstOrNull { h ->
            h.positionMs > 5_000 && !isHistoryFinished(h)
        }
    }

    /** 只剩不到 1 分钟就算看完，不再占「继续观看」的坑位 */
    private fun isHistoryFinished(h: HistoryEntry): Boolean =
        h.durationMs > 0 && h.positionMs >= h.durationMs - 60_000

    /** 海报选中态：外框柔和放大 1.06 + 暖金 3dp 描边 + 阴影；封面本身不动 */
    private fun highlightPosterCell(cell: View?, active: Boolean, radiusDp: Int = Ui.R_POSTER) {
        if (cell == null) return
        val pl = cell.paddingLeft; val pt = cell.paddingTop
        val pr = cell.paddingRight; val pb = cell.paddingBottom
        cell.background = if (active) {
            Ui.bg(this, Color.TRANSPARENT, radiusDp, 0, 3, Ui.ACCENT)
        } else {
            Ui.bg(this, Color.TRANSPARENT, radiusDp)
        }
        cell.setPadding(pl, pt, pr, pb)
        val s = if (active) 1.06f else 1f
        val z = if (active) dp(12).toFloat() else 0f
        if (cell.isAttachedToWindow) {
            cell.animate().scaleX(s).scaleY(s).translationZ(z)
                .setDuration(if (active) 180L else 120L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                .start()
        } else {
            cell.scaleX = s; cell.scaleY = s; cell.translationZ = z
        }
    }

    /**
     * 首页大图：参考图的 hero —— 右边剧照铺满，左边压一层暗渐变放片名和播放入口。
     * 有「继续看」优先续播，没有就用海报墙第一部的封面当门面。
     *
     * 注意：豆瓣推荐条目只有片名/封面/评分，没有简介和画质标签，
     * 所以这里不编「4K HDR / 更新至第 36 集」这类假信息，只写能确定的状态。
     */
    private fun buildHero(entry: HistoryEntry?, item: DoubanItem?): View {
        val title = entry?.title ?: item?.title.orEmpty()
        // 历史里可能没存封面：按片名去海报墙找同一部，找不到就留空走占位图。
        // 绝不能直接拿「第一部」的封面顶上，否则大图是熊出没、画面却是别的动画。
        val cover = if (entry != null) {
            entry.cover.ifBlank {
                recommendItems.firstOrNull {
                    it.title.contains(entry.title) || entry.title.contains(it.title)
                }?.cover.orEmpty()
            }
        } else {
            // 清单置顶条目给了 16:9 横版大图就用它，否则拿竖版海报裁切
            item?.let { it.hero.ifBlank { it.cover } }.orEmpty()
        }
        val outlineOff = Ui.bg(this@MainActivity, Color.TRANSPARENT, Ui.R_HERO)
        val outlineOn = Ui.bg(this@MainActivity, Color.TRANSPARENT, Ui.R_HERO, 0, 3, Ui.ACCENT)
        val outer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200),
            )
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            foreground = outlineOff
            setOnClickListener {
                if (entry != null) play(entry.playUrl, entry.title)
                else if (title.isNotEmpty()) quickPlay(item?.keyword?.ifBlank { title } ?: title)
            }
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.foreground = if (hasFocus) outlineOn else outlineOff
                val s = if (hasFocus) 1.012f else 1f
                if (v.isAttachedToWindow) {
                    v.animate().scaleX(s).scaleY(s).setDuration(if (hasFocus) 150 else 110).start()
                } else {
                    v.scaleX = s; v.scaleY = s
                }
            }
        }
        val card = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(Ui.R_HERO).toFloat())
                }
            }
        }
        outer.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        val bg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            // 没有封面时不要放「播放三角」占位图 —— 会被当成加载失败。
            // 用一块深蓝渐变当底，再异步刮一张封面回来。
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF4A2E9E.toInt(), 0xFF33207A.toInt(), 0xFF1B1250.toInt()),
            )
        }
        card.addView(bg, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 没图时给一个很淡的播放符号，纯渐变也不至于像「坏了」
        if (cover.isBlank()) {
            card.addView(TextView(this).apply {
                text = "▶"
                setTextSize(96f)
                setTextColor(0x1FFFFFFF)
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ).apply { leftMargin = dp(300) })
        }
        if (cover.startsWith("pin:")) {
            // 置顶条目的内置海报：配了横版剧照就用横版，否则用竖版
            val res = pinnedHeroRes[cover] ?: pinnedCoverRes[cover] ?: 0
            if (res != 0) bg.setImageResource(res)
        } else if (cover.isNotBlank()) {
            imageLoader.load(cover, dp(1200), dp(420)) { bmp ->
                if (bmp != null) bg.setImageBitmap(bmp)
            }
        } else if (title.isNotBlank()) {
            // 大图空着很难看：按片名走一次封面竞速，谁先给就用谁
            Thread {
                val url = api.raceCover(title)
                if (url.isNullOrBlank() || isFinishing) return@Thread
                val pic = url
                runOnUiThread {
                    imageLoader.load(pic, dp(1200), dp(420)) { bmp ->
                        if (bmp != null) bg.setImageBitmap(bmp)
                    }
                }
            }.start()
        }
        // 横向压暗：左半边够黑，字才压得住；右边留亮，剧照还看得见
        card.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xE61B1250.toInt(), 0xB81B1250.toInt(), 0x261B1250.toInt(), 0x001B1250),
            )
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(44), dp(24), dp(24), dp(24))
        }
        // 首页只留应用名 / 片名 / 操作按钮：宣传语和「点一下…」这类说明性副标题全部去掉
        info.addView(TextView(this).apply {
            text = title
            setTextSize(34f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            paint.isFakeBoldText = true
        })
        val pct = if (entry != null && entry.durationMs > 0) {
            ((entry.positionMs * 100) / entry.durationMs).toInt().coerceIn(0, 100)
        } else -1
        info.addView(TextView(this).apply {
            text = if (entry != null) "▶  继续播放" else "▶  开始播放"
            setTextSize(15f)
            setTextColor(INK)
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
            background = Ui.bg(this@MainActivity, ACCENT, Ui.R_BTN)
            isFocusable = false
            isClickable = false
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(42),
        ).apply { topMargin = dp(18) })

        card.addView(info, FrameLayout.LayoutParams(
            dp(600), ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL,
        ))
        // 看了一半的进度条贴着卡片底边，和流媒体首页一个习惯
        if (pct >= 0) {
            card.addView(android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 100
                progress = pct
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.SUN)
                progressBackgroundTintList =
                    android.content.res.ColorStateList.valueOf(0x33FFFFFF)
                minimumHeight = dp(4)
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM,
            ).apply { leftMargin = dp(40); rightMargin = dp(40); bottomMargin = dp(12) })
        }
        return outer
    }

    private fun clockText(ms: Long): String {
        val total = (ms / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%d:%02d", m, s)
    }

    /* ------------------------------------------------ 继续观看 · 首页侧栏 */

    /** 历史里缺封面的记录补一轮：刮削竞速拿到的封面写回 prefs，避免大图/侧栏是黑块 */
    private var coverBackfillRunning = false

    private fun backfillHistoryCovers() {
        if (coverBackfillRunning) return
        val missing = prefs.history().filter { it.cover.isBlank() }.take(6)
        if (missing.isEmpty()) return
        coverBackfillRunning = true
        Thread {
            var changed = false
            for (h in missing) {
                val url = runCatching { api.raceCover(h.title) }.getOrNull()
                if (!url.isNullOrBlank()) {
                    prefs.updateHistoryCover(h.playUrl, url)
                    changed = true
                }
            }
            coverBackfillRunning = false
            // 补到图才重建首页，重建后这些记录已经有封面，不会反复刮
            if (changed) runOnUiThread { if (currentScreen == "recommend") showRecommend() }
        }.start()
    }

    /** 细进度条：珊瑚色已看部分 + 半透明白轨道 */
    private fun progressBar(pct: Int): LinearLayout {
        val p = pct.coerceIn(0, 100).toFloat()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(View(this@MainActivity).apply { setBackgroundColor(Ui.CORAL) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, p.coerceAtLeast(0.4f)))
            addView(View(this@MainActivity).apply { setBackgroundColor(0x66FFFFFF) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (100f - p).coerceAtLeast(0.01f)))
        }
    }

    /** 「已看 42% · 还剩 29 分钟」；时长未知时退化成「看到 12:30」 */
    private fun resumeMeta(h: HistoryEntry): String {
        if (h.durationMs <= 0) return "看到 " + formatTime(h.positionMs)
        val pct = ((h.positionMs * 100) / h.durationMs).toInt().coerceIn(0, 100)
        val left = (h.durationMs - h.positionMs).coerceAtLeast(0)
        return "已看 $pct% · 还剩 " + spanText(left)
    }

    private fun spanText(ms: Long): String {
        val min = (ms / 60_000L).toInt()
        // 历史卡只有 140dp 宽，「1 小时 13 分」会被裁成「1 小时 13」，
        // 统一用分钟，短且不会缺字
        return when {
            min >= 1 -> "$min 分钟"
            else -> "不到 1 分钟"
        }
    }

    /** 侧栏里的一条：封面缩略图（底部带进度条）+ 片名 + 进度说明 */
    private fun resumeRow(h: HistoryEntry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            isFocusable = true
            isFocusableInTouchMode = true
        }
        applyFocusStyle(
            row, Color.TRANSPARENT, null,
            focusScale = 1.01f, inset = 0,
            focusedOutline = ACCENT, radiusDp = 12,
        )
        val thumb = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(94), dp(56))
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
                }
            }
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, 8)
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.poster_placeholder)
        }
        thumb.addView(img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val pct = if (h.durationMs > 0) ((h.positionMs * 100) / h.durationMs).toInt() else 0
        thumb.addView(progressBar(pct), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM))
        row.addView(thumb)
        if (h.cover.isNotBlank()) {
            imageLoader.load(h.cover, dp(280), dp(170)) { bmp ->
                if (bmp != null) img.setImageBitmap(bmp)
            }
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        info.addView(TextView(this).apply {
            text = h.title
            setTextSize(14f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        info.addView(TextView(this).apply {
            text = resumeMeta(h)
            setTextSize(11f)
            setTextColor(Ui.TEXT_FAINT)
            maxLines = 1
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(info, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener { play(h.playUrl, h.title) }
        return row
    }

    /** 首页右侧「继续观看」面板：最近 3 条历史 + 全部入口 */
    private fun buildResumePanel(entries: List<HistoryEntry>, rowOut: MutableList<View>): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.bg(this@MainActivity, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
            clipToOutline = true
            setPadding(dp(14), dp(12), dp(14), dp(8))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "继续观看"
            setTextSize(15f)
            setTextColor(TEXT_COLOR)
            paint.isFakeBoldText = true
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "全部 ›"
            setTextSize(12f)
            setTextColor(Ui.TEXT_DIM)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { showHistoryCards() }
            applyFocusStyle(
                this, Color.TRANSPARENT, this,
                focusScale = 1.04f, inset = 0,
                focusedOutline = ACCENT, radiusDp = 10,
            )
        })
        card.addView(head)
        card.addView(View(this).apply { setBackgroundColor(Ui.STROKE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(8); bottomMargin = dp(6)
            })
        entries.take(2).forEach { h ->
            val row = resumeRow(h)
            rowOut.add(row)
            card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(66),
            ).apply { topMargin = dp(2) })
        }
        // 大图从 310dp 收到 210dp 后，右栏只放得下两条；不足两条时补一句说明
        if (entries.size < 2) {
            card.addView(TextView(this).apply {
                text = "进度自动保存 · 下次开机接着看"
                setTextSize(11f)
                setTextColor(Ui.TEXT_FAINT)
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        card.addView(View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return card
    }

    /**
     * 首页「继续观看」横版条：卡片几何与海报墙完全一致（同一列宽、16:9、同一圆角），
     * 一屏里它就是海报墙上面的第一行，视觉上不分家。
     * 卡片里叠一条底部进度条和「继续看」角标，进度一眼可见。
     */
    private fun buildResumeStrip(entries: List<HistoryEntry>, rowOut: MutableList<View>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            // 焦点放大后的选中框要盖在下面的海报墙上，否则底边会被后添加的 GridView 压住
            elevation = dp(6).toFloat()
        }
        val colW = homePosterColWidthPx()
        val imgH = kidsPosterImageHeightPx()
        entries.take(homePosterColumns()).forEachIndexed { idx, h ->
            // 外层只负责焦点框和放大，内容放在内层：描边单独叠一层 View，
            // 画在内容之上，不会被图片和进度条盖掉（画在 cell 背景里实测会被盖住上下两条边）。
            val outer = FrameLayout(this).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                setBackgroundColor(Color.TRANSPARENT)
                clipChildren = false
                clipToPadding = false
            }
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(10))
                setBackgroundColor(Color.TRANSPARENT)
                clipChildren = false
                clipToPadding = false
            }
            val frame = FrameLayout(this).apply {
                background = Ui.skeletonBg(this@MainActivity, Ui.R_POSTER)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(
                            0, 0, view.width, view.height, dp(Ui.R_POSTER).toFloat(),
                        )
                    }
                }
            }
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(R.drawable.poster_placeholder)
            }
            frame.addView(img, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // 历史里没存封面时，用海报墙里同名条目的封面兜底，避免整块占位图
            val cover = h.cover.ifBlank {
                recommendItems.firstOrNull {
                    it.title.contains(h.title) || h.title.contains(it.title)
                }?.cover.orEmpty()
            }
            if (cover.startsWith("pin:")) {
                pinnedCoverRes[cover]?.let { img.setImageResource(it) }
            } else if (cover.isNotBlank()) {
                imageLoader.load(cover, dp(400), dp(225)) { bmp ->
                    if (bmp != null) img.setImageBitmap(bmp)
                }
            }
            // 底部压一层渐变，进度条压在渐变上，看得清
            frame.addView(View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xD90A0614.toInt(), 0x660A0614, 0x000A0614),
                )
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40), Gravity.BOTTOM))
            val pct = if (h.durationMs > 0) {
                ((h.positionMs * 100) / h.durationMs).toInt().coerceIn(0, 100)
            } else 0
            frame.addView(android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 100
                progress = pct
                progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                progressBackgroundTintList =
                    android.content.res.ColorStateList.valueOf(0x55FFFFFF)
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(5), Gravity.BOTTOM))
            frame.addView(TextView(this).apply {
                text = if (pct > 0) "已看 $pct%" else "继续看"
                setTextSize(11f)
                setTextColor(0xFFFFFFFF.toInt())
                paint.isFakeBoldText = true
                setPadding(dp(10), dp(3), dp(10), dp(3))
                background = Ui.bg(this@MainActivity, 0x990A0614.toInt(), 8)
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(8); topMargin = dp(8)
            })
            cell.addView(frame, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, imgH))
            cell.addView(TextView(this).apply {
                text = h.title
                setTextSize(15f)
                setTextColor(Ui.TEXT)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(4), dp(10), dp(4), 0)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            outer.addView(cell, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val ring = View(this).apply {
                background = Ui.bg(this@MainActivity, Color.TRANSPARENT, posterRadius, 0, 3, Ui.ACCENT)
                visibility = View.GONE
            }
            outer.addView(ring, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(5), dp(5), dp(5), dp(7))
            })
            outer.setOnFocusChangeListener { _, hasFocus ->
                ring.visibility = if (hasFocus) View.VISIBLE else View.GONE
                val s = if (hasFocus) 1.06f else 1f
                val z = if (hasFocus) dp(12).toFloat() else 0f
                if (outer.isAttachedToWindow) {
                    outer.animate().scaleX(s).scaleY(s).translationZ(z)
                        .setDuration(if (hasFocus) 180L else 120L).start()
                } else {
                    outer.scaleX = s; outer.scaleY = s; outer.translationZ = z
                }
            }
            outer.setOnClickListener { play(h.playUrl, h.title) }
            row.addView(outer, LinearLayout.LayoutParams(colW, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { if (idx > 0) leftMargin = dp(posterGap) })
            rowOut.add(outer)
        }
        return row
    }

    /**
     * 首页顶部「继续看」大卡（UI 重构交付文档里的干净 Hero 卡片）：
     * 左边「★ 继续看」角标 + 片名 + 「第 6 集 / 共 26 集」+ 进度条与时间 + 「▶ 继续播放」按钮，
     * 右边一张圆角剧照。整卡可聚焦、按 OK 直接续播；没有历史时用海报墙第一部当门面。
     *
     * 只写能确定的信息：集数来自历史标题，总集数来自播放页缓存（prefs.episodeTotalOf），
     * 两者都没有就留空，不编「4K HDR」这类假标签。
     */
    private fun buildCleanHero(entry: HistoryEntry?, item: DoubanItem?): View {
        val hasResume = entry != null
        val rawTitle = entry?.title ?: item?.title.orEmpty()
        val seriesTitle = rawTitle.substringBefore(" · 第").trim()
        val episodeNo = Regex("第\\s*(\\d+)\\s*集").find(rawTitle)?.groupValues?.getOrNull(1)
        val total = prefs.episodeTotalOf(seriesTitle).takeIf { it > 0 }
            ?: PinnedData.episodesOf(this, seriesTitle)
        val episodeLine = when {
            episodeNo != null && total > 0 -> "第 $episodeNo 集 / 共 $total 集"
            episodeNo != null -> "第 $episodeNo 集"
            total > 0 -> "共 $total 集"
            else -> ""
        }
        val cover = if (entry != null) {
            entry.cover.ifBlank {
                recommendItems.firstOrNull {
                    it.title.contains(seriesTitle) || seriesTitle.contains(it.title)
                }?.cover.orEmpty()
            }
        } else {
            item?.let { it.hero.ifBlank { it.cover } }.orEmpty()
        }

        val outer = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(Color.TRANSPARENT)
        }
        val card = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, dp(Ui.R_HERO).toFloat(),
                    )
                }
            }
        }
        // 焦点框直接画在这张卡自己的背景上（和海报卡同一套做法）：
        // 以前叠在 outer 上用 InsetDrawable 描边，缩放时上下一亮、左右两侧被父容器裁掉，
        // 看起来就像「框被砍了一刀」。改成画在卡片本体上，四边永远闭合、也不会跑偏。
        fun paintHeroCard(focused: Boolean) {
            card.background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFF2B2270.toInt(), 0xFF231B5A.toInt(), 0xFF1B1446.toInt()),
            ).apply {
                cornerRadius = dp(Ui.R_HERO).toFloat()
                setStroke(dp(if (focused) 2 else 1), if (focused) Ui.ACCENT else Ui.STROKE)
            }
        }
        paintHeroCard(false)
        outer.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        outer.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            paintHeroCard(hasFocus)
            val z = if (hasFocus) dp(10).toFloat() else 0f
            if (outer.isAttachedToWindow) {
                outer.animate().translationZ(z)
                    .setDuration(if (hasFocus) 150 else 110).start()
            } else {
                outer.translationZ = z
            }
        }

        // 右侧剧照：16:9 圆角缩略图
        val thumbW = dp(250)
        val thumbH = (thumbW * 9f / 16f).toInt()
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.poster_placeholder)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, dp(Ui.R_CARD).toFloat(),
                    )
                }
            }
        }
        if (cover.startsWith("pin:")) {
            val res = pinnedHeroRes[cover] ?: pinnedCoverRes[cover] ?: 0
            if (res != 0) thumb.setImageResource(res)
        } else if (cover.isNotBlank()) {
            imageLoader.load(cover, dp(500), dp(282)) { bmp ->
                if (bmp != null) thumb.setImageBitmap(bmp)
            }
        }
        card.addView(thumb, FrameLayout.LayoutParams(thumbW, thumbH, Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { rightMargin = dp(30) })

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(30), dp(18), dp(30), dp(18))
        }
        // 右侧给剧照留出位置，否则进度行右端的时间会压到图上
        card.addView(info, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            rightMargin = thumbW + dp(52)
        })

        info.addView(TextView(this).apply {
            text = if (hasResume) "★  继续看" else "★  为你推荐"
            setTextSize(12f)
            setTextColor(Ui.ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            background = Ui.bg(this@MainActivity, 0x33FFC93C, 12)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        info.addView(TextView(this).apply {
            text = seriesTitle
            setTextSize(26f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, 0)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (episodeLine.isNotBlank()) {
            info.addView(TextView(this).apply {
                text = episodeLine
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 没有观看记录时：直接用包内预置的年份 / 地区 / 集数 / 简介，不等联网刮削
        if (!hasResume) {
            val preset = PinnedData.find(this, seriesTitle)
            if (preset != null) {
                val metaLine = listOf(
                    preset.year,
                    preset.area,
                    // 上面已经有一行「共 N 集」就不再重复
                    if (episodeLine.isBlank() && preset.episodes > 0) "共 ${preset.episodes} 集" else "",
                ).filter { it.isNotBlank() }.joinToString("  ·  ")
                if (metaLine.isNotBlank()) {
                    info.addView(TextView(this).apply {
                        text = metaLine
                        setTextSize(13f)
                        setTextColor(Ui.TEXT_DIM)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, dp(6), 0, 0)
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                // 采集站没给简介时会塞一句「简介暂缺」，这种占位文案不显示
                if (preset.desc.isNotBlank() && !preset.desc.contains("暂缺")) {
                    info.addView(TextView(this).apply {
                        text = preset.desc
                        setTextSize(12f)
                        setTextColor(Ui.TEXT_FAINT)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, dp(4), 0, 0)
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
            }
        }

        val pct = if (hasResume && entry!!.durationMs > 0) {
            ((entry.positionMs * 100) / entry.durationMs).toInt().coerceIn(0, 100)
        } else 0
        if (hasResume) {
            val meta = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            meta.addView(TextView(this).apply {
                // 上面那行已经写了「第 N 集 / 共 M 集」，这里只留「上次看到」，不再重复集号
                text = "上次看到"
                setTextSize(12f)
                setTextColor(Ui.TEXT_DIM)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            meta.addView(TextView(this).apply {
                text = "${formatClock(entry!!.positionMs)} / ${formatClock(entry.durationMs)}"
                setTextSize(12f)
                setTextColor(Ui.TEXT_DIM)
            })
            info.addView(meta, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            info.addView(android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 100
                progress = pct
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
                progressBackgroundTintList =
                    android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(7),
            ).apply { topMargin = dp(6) })
        }

        info.addView(TextView(this).apply {
            text = if (hasResume) "▶  继续播放" else "▶  播放"
            setTextSize(14f)
            setTextColor(Ui.ON_ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = Ui.bg(this@MainActivity, Ui.ACCENT, 14)
            setPadding(dp(22), dp(9), dp(22), dp(9))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) })

        outer.setOnClickListener {
            UiSound.ok()
            if (entry != null) play(entry.playUrl, entry.title)
            else item?.let { quickPlay(it.keyword.ifBlank { it.title }) }
        }
        outer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(216),
        )
        return outer
    }

    private fun formatClock(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val m = total / 60
        val s = total % 60
        return "%02d:%02d".format(m, s)
    }

    private fun buildResumeCard(entry: HistoryEntry): View {
        val outer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(172),
            ).apply { bottomMargin = dp(12) }
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            setOnClickListener { play(entry.playUrl, entry.title) }
        }
        applyFocusStyle(
            outer, Color.TRANSPARENT,
            focusScale = 1.02f, inset = 0,
            focusedOutline = ACCENT, radiusDp = Ui.R_CARD,
        )
        val card = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(Ui.R_CARD).toFloat())
                }
            }
        }
        outer.addView(card, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })

        val bg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.poster_placeholder)
        }
        card.addView(bg, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 历史里没存封面时，用当前海报墙里同名条目的封面兜底，避免大卡是一块占位图
        val heroCover = entry.cover.ifBlank {
            recommendItems.firstOrNull {
                it.title.contains(entry.title) || entry.title.contains(it.title)
            }?.cover.orEmpty()
        }
        if (heroCover.startsWith("pin:")) {
            val res = pinnedCoverRes[heroCover] ?: 0
            if (res != 0) bg.setImageResource(res)
        } else if (heroCover.isNotBlank()) {
            imageLoader.load(heroCover, dp(900), dp(340)) { bmp ->
                if (bmp != null) bg.setImageBitmap(bmp)
            }
        }
        val shade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xF21B1250.toInt(), 0xB31B1250.toInt(), 0x801B1250.toInt()),
            )
        }
        card.addView(shade, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(36), dp(18), dp(36), dp(18))
        }
        info.addView(TextView(this).apply {
            text = "继续看"
            setTextSize(14f)
            setTextColor(ACCENT)
            paint.isFakeBoldText = true
        })
        info.addView(TextView(this).apply {
            text = entry.title
            setTextSize(22f)
            setTextColor(TEXT_COLOR)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
            paint.isFakeBoldText = true
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(this).apply {
            text = "▶"
            setTextSize(17f)
            setTextColor(INK)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            background = Ui.bg(this@MainActivity, ACCENT, 22)
        })
        val pct = if (entry.durationMs > 0) {
            ((entry.positionMs * 100) / entry.durationMs).toInt().coerceIn(0, 100)
        } else 0
        val pb = android.widget.ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 100
            progress = pct
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            minimumHeight = dp(8)
            layoutParams = LinearLayout.LayoutParams(0, dp(8), 1f).apply { leftMargin = dp(14) }
        }
        row.addView(pb)
        info.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
        card.addView(info, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return outer
    }

    /**
     * 点海报直接播：立刻进播放器页面，由播放器显示「正在加载片源… / 缓冲中…」并在后台
     * 完成搜索、详情和播放地址解析。原来在首页先同步等搜索 + 解析整季地址（十几秒），
     * 首页只挂一个「正在播放」小角标，看着像卡死。
     */
    private fun quickPlay(title: String) {
        val sources = prefs.sources().filter { it.enabled }
        if (sources.isEmpty()) {
            toast("请让家长在设置里配置片源")
            showSetup()
            return
        }
        // 停掉首页还没跑完的推荐/加载任务，避免回到首页时还挂着旧的加载角标
        job?.cancel()
        dismissProgress()
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_PENDING_TITLE, title)
        })
    }

    /**
     * 把一季的播放地址批量解析成可播直链。
     * 直链（.m3u8/.mp4）不联网；只有采集站给的 HTML 分享页才需要抓一次真实地址。
     * 6 个线程 + 整体 8 秒上限：电视盒子的 CPU 和采集站都扛不住几十个并发，
     * 超过上限的集数原样交给播放器，切到那一集时再试一次。
     */
    private fun resolveEpisodeUrls(eps: List<String>): List<String> {
        if (eps.size <= 1) return eps.map { api.resolvePlayUrl(it) }
        val out = arrayOfNulls<String>(eps.size)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        return try {
            val deadline = System.currentTimeMillis() + 8_000
            val futures = eps.map { u ->
                pool.submit(java.util.concurrent.Callable { runCatching { api.resolvePlayUrl(u) }.getOrDefault(u) })
            }
            futures.forEachIndexed { i, f ->
                val left = deadline - System.currentTimeMillis()
                out[i] = if (left > 0) {
                    runCatching { f.get(left, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        .getOrDefault(eps[i])
                } else {
                    eps[i]
                }
            }
            out.map { it ?: "" }
        } finally {
            pool.shutdownNow()
        }
    }

    /* --------------------------------------------------------- 观看时长（改造新增） */

    /**
     * 胶囊的文案、进度、配色都从这里算一次。
     * 首页胶囊和设置页共用同一套口径，免得两处各算一遍、数字对不上。
     */
    private class WatchStat(
        val minutes: Int,
        val limit: Int,
        val progress: Float,
        val title: String,
        val subtitle: String,
        val tint: Int,
    )

    private fun watchStat(): WatchStat {
        val ms = prefs.todayWatchMs()
        val minutes = (ms / 60_000L).toInt()
        val limit = prefs.dailyLimitMinutes
        val progress = if (limit > 0) (ms.toFloat() / (limit * 60_000f)).coerceIn(0f, 1f) else 0f
        val title = if (limit > 0) "今天 $minutes / $limit 分钟" else "今天 $minutes 分钟"
        val subtitle: String
        val tint: Int
        when {
            limit <= 0 -> {
                subtitle = "今日观看"
                tint = ACCENT
            }
            ms >= limit * 60_000L -> {
                subtitle = "已达今日上限"
                tint = Ui.DANGER
            }
            // 75% 就开始提醒，不等到「正好满」才变脸：孩子看到颜色变了还有缓冲
            progress >= 0.75f -> {
                subtitle = "快到上限"
                tint = Ui.SUN
            }
            else -> {
                subtitle = "今日观看"
                tint = ACCENT
            }
        }
        return WatchStat(minutes, limit, progress, title, subtitle, tint)
    }

    /**
     * 首页右上角的观看时长胶囊：小环 + 「今天看动画 18 分钟 / 离休息还有一会儿」。
     *
     * 放右上角而不是弹窗：看电视的是孩子，弹窗挡画面又要点一下才消失；
     * 一枚常驻小胶囊既能随时看，也不抢动画片的位置。点进去是给家长的设置。
     */
    private fun watchCapsule(): LinearLayout {
        val st = watchStat()
        val pillColor = Ui.SURFACE_HI
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(7), dp(18), dp(7))
            isFocusable = true
            isFocusableInTouchMode = true
            contentDescription = "${st.title}，${st.subtitle}"
            setOnClickListener { showWatchTime() }
        }

        pill.addView(WatchRing(this).apply {
            progress = st.progress
            label = st.minutes.toString()
            tint = st.tint
        }, LinearLayout.LayoutParams(dp(46), dp(46)))

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, 0, 0)
        }
        texts.addView(TextView(this).apply {
            text = st.title
            setTextSize(14f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
        })
        texts.addView(TextView(this).apply {
            text = st.subtitle
            setTextSize(11f)
            setTextColor(if (st.limit > 0 && st.minutes >= st.limit) Ui.DANGER else Ui.TEXT_DIM)
            isSingleLine = true
            setPadding(0, dp(2), 0, 0)
        })
        pill.addView(texts)

        // 底色常驻 1dp 描边（像截图里那种淡淡的框），焦点时换成 2dp 亮边
        pill.foreground = Ui.bg(this, Color.TRANSPARENT, 30, 0, 1, Ui.STROKE)
        applyFocusStyle(
            pill, pillColor, null,
            focusScale = 1.04f, inset = 0, focusedOutline = ACCENT, radiusDp = 30,
        )
        return pill
    }

    /** 「还差 N 分钟到上限」这类话只在这一页说清楚，首页胶囊用来提示 */
    private fun showWatchTime() {
        currentScreen = "watchtime"
        val col = screen()
        col.addView(topBar("观看时长", back = { showRecommend() }))

        val st = watchStat()
        val summary = card().apply { setPadding(dp(22), dp(18), dp(22), dp(18)) }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(WatchRing(this).apply {
            progress = st.progress
            label = st.minutes.toString()
            tint = st.tint
        }, LinearLayout.LayoutParams(dp(72), dp(72)))

        val words = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, 0, 0)
        }
        words.addView(TextView(this).apply {
            text = st.title
            setTextSize(20f)
            setTextColor(TEXT_COLOR)
            paint.isFakeBoldText = true
        })
        val (leftNote, leftColor) = when {
            st.limit <= 0 -> "没有设上限" to Ui.TEXT_DIM
            st.minutes >= st.limit -> "已经到今天的上限，休息一下再看" to Ui.DANGER
            st.minutes == 0 -> "今天还没开始，上限 ${st.limit} 分钟" to Ui.TEXT_DIM
            else -> "离上限还有 ${st.limit - st.minutes} 分钟" to Ui.TEXT_DIM
        }
        words.addView(TextView(this).apply {
            text = leftNote
            setTextSize(13f)
            setTextColor(leftColor)
            setPadding(0, dp(4), 0, 0)
        })
        val prev = prefs.yesterdayWatchMs()
        if (prev > 0L) {
            val prevMin = (prev / 60_000L).toInt()
            val diff = prevMin - st.minutes
            words.addView(TextView(this).apply {
                text = when {
                    diff > 0 -> "昨天看了 $prevMin 分钟，今天少看 $diff 分钟"
                    diff < 0 -> "昨天看了 $prevMin 分钟，今天多了 ${-diff} 分钟"
                    else -> "昨天也看了 $prevMin 分钟"
                }
                setTextSize(12f)
                setTextColor(Ui.TEXT_FAINT)
                setPadding(0, dp(3), 0, 0)
            })
        }
        row.addView(words)
        summary.addView(row)
        col.addView(summary)

        // 上限用一排小胶囊：家长点两下就改完，不用进二级菜单再选一次
        col.addView(sectionLabel("每天最多看"))
        val presets = listOf(30, 45, 60, 90)
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presets.forEach { m ->
            chipRow.addView(chip("$m 分钟", active = st.limit == m) {
                prefs.dailyLimitMinutes = m
                toast("每天最多看 $m 分钟")
                showWatchTime()
            })
        }
        chipRow.addView(chip("不限", active = st.limit <= 0) {
            prefs.dailyLimitMinutes = 0
            toast("已取消时长上限")
            showWatchTime()
        })
        col.addView(hScroll(chipRow))

        col.addView(sectionLabel("家长"))
        val parentCard = card()
        parentCard.addView(settingRow(
            "首页显示今日时长",
            if (prefs.watchCapsuleVisible) "显示" else "隐藏",
        ) {
            prefs.watchCapsuleVisible = !prefs.watchCapsuleVisible
            toast(if (prefs.watchCapsuleVisible) "首页已显示今日时长" else "首页已隐藏今日时长，计时照常")
            showWatchTime()
        })
        parentCard.addView(divider())
        parentCard.addView(settingRow("清零今天的计时", "从 0 分钟重新开始") {
            AlertDialog.Builder(this)
                .setTitle("清零今天的计时？")
                .setMessage("只清今天的分钟数，观看记录和播放进度不受影响。")
                .setPositiveButton("清零") { _, _ ->
                    prefs.resetTodayWatch()
                    toast("今天的计时已清零")
                    showWatchTime()
                }
                .setNegativeButton("取消", null)
                .show()
        })
        col.addView(parentCard)

        col.addView(hintText("只统计真正在播的时间：暂停、缓冲、退出播放页都不算。每天零点自动重新计数。"))

        col.addView(
            button("返回首页", primary = true) { showRecommend() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(18) },
        )
        setScreen(ScrollView(this).apply { addView(col) })
    }

    private fun showRecommend() {
        // 只有从别的页面「回首页」才重置成动画片。首页内切分类（switchCategory → showRecommend）
        // 不能重置，否则点「电影」会立刻弹回动画片。
        if (currentScreen != "recommend") {
            mediaType = "anime"
            recommendTag = "动漫"
        }
        currentScreen = "recommend"
        if (!recommendLoaded) {
            loadRecommend()
            return
        }
        val col = screen(padH = Ui.PAD_H, padV = 18)

        /* ---------------- 顶栏：头像 + 加一 + 儿童电视 + 更新/观看时长胶囊 ---------------- */
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatarBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
            background = Ui.bg(this@MainActivity, Ui.SURFACE_HI, 18)
        }
        avatarBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.jia_avatar)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        avatarBox.addView(TextView(this).apply {
            text = "▶"
            setTextSize(9f)
            setTextColor(INK)
            gravity = Gravity.CENTER
            background = Ui.bg(this@MainActivity, ACCENT, 11)
        }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(2); bottomMargin = dp(2)
        })
        brand.addView(avatarBox)

        val wordCol = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        wordCol.addView(TextView(this).apply {
            val s = SpannableString("加一")
            s.setSpan(ForegroundColorSpan(TEXT_COLOR), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(StyleSpan(Typeface.BOLD), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text = s
            setTextSize(26f)
        })
        brand.addView(wordCol)
        header.addView(brand, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // 更新胶囊放在观看时长左侧，观看时长永远贴齐内容右边缘（与继续观看卡片右缘对齐）
        val capsuleView = updateCapsule()
        homeCapsuleShown = capsuleView != null
        capsuleView?.let {
            header.addView(it, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(12) })
        }
        val watchView: View? = if (prefs.watchCapsuleVisible) {
            watchCapsule().also {
                header.addView(it, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
            }
        } else null
        col.addView(header)

        // 清单下发的公告（notice）：一行小字，不抢遥控器焦点；空串表示没有公告
        if (prefs.notice.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = prefs.notice
                setTextSize(14f)
                setTextColor(Ui.TEXT_DIM)
                maxLines = 2
                setPadding(dp(4), 0, dp(4), dp(10))
            })
        }

        /* ---------------- 顶部「继续看」大卡（干净 Hero 卡片） ---------------- */
        // 历史里没封面的记录先补一轮，否则大卡右侧剧照会是黑块
        backfillHistoryCovers()
        // 片名 → 看过第几集：海报卡左上角的集数角标只写真实数据
        homeEpisodeBadges = prefs.history()
            .sortedByDescending { it.updatedAt }
            .mapNotNull { h ->
                val name = h.title.substringBefore(" · 第").trim()
                val no = Regex("第\\s*(\\d+)\\s*集").find(h.title)?.groupValues?.getOrNull(1)
                if (name.isBlank() || no == null) null else name to "第 $no 集"
            }.toMap()
        val heroView: View = buildCleanHero(jiaResumeEntry(), recommendItems.getOrNull(0))
        col.addView(heroView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(216),
        ).apply { bottomMargin = dp(10) })

        // 胶囊的「下」要落到海报墙，但 GridView 还没创建，先用引用占位
        var gridRef: android.widget.GridView? = null

        /* ---------------- 分类行：只保留「动画片」，右侧放设置 / 搜索（贴齐海报墙右缘） ---------------- */
        fun homeActionButton(
            label: String,
            primary: Boolean,
            onClick: () -> Unit,
        ): TextView = TextView(this).apply {
            text = label
            setTextSize(14f)
            setTypeface(typeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (primary) Ui.ON_ACCENT else Ui.TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
            applyFocusStyle(
                this,
                if (primary) ACCENT else Ui.SURFACE,
                this,
                normalText = if (primary) Ui.ON_ACCENT else Ui.TEXT,
                focusedBg = if (primary) Ui.BRIGHT else Ui.SURFACE_HI,
                focusScale = 1.05f, inset = 0,
                focusedOutline = if (primary) Color.WHITE else ACCENT,
                radiusDp = 21,
            )
        }

        val settingsBtn = homeActionButton("设置", false) { showSetup() }
        val searchBtn = homeActionButton("搜索", true) { showHome() }

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        // 左侧是分区标题「动画片」，右侧留家长用的设置 / 搜索，右边缘贴齐海报墙
        tabs.addView(TextView(this).apply {
            text = "动画片"
            setTextSize(18f)
            setTextColor(Ui.TEXT)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(settingsBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(42),
        ).apply { rightMargin = dp(10) })
        tabs.addView(searchBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(42),
        ))

        col.addView(tabs)

        if (recommendItems.isEmpty()) {
            val tip = card().apply {
                setPadding(dp(24), dp(20), dp(24), dp(20))
                addView(TextView(this@MainActivity).apply {
                    text = if (prefs.serverUrl.isEmpty())
                        "还没有内容\n请让家长点下方「设置」，配置服务器和片源"
                    else "还没有内容\n请让家长检查设置里的服务器和片源"
                    setTextColor(Ui.TEXT_DIM)
                    setTextSize(16f)
                    setLineSpacing(dp(6).toFloat(), 1f)
                })
            }
            col.addView(tip)
            setScreen(col, focusFirst = false)
            root.post { settingsBtn.requestFocus() }
            return
        }

        selectedPosterCell = null
        var pageScrollRef: android.widget.ScrollView? = null
        // 首页海报墙：220dp 大卡自适应列数（1080p 上 4 列），16:9 静态封面
        val grid = posterGrid(homePosterColumns()).apply {
            horizontalSpacing = dp(posterGap)
            verticalSpacing = dp(posterGap)
            setSelector(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            adapter = recommendAdapter()
            setOnItemClickListener { _, _, pos, _ ->
                recommendItems.getOrNull(pos)?.let { quickPlay(it.keyword.ifBlank { it.title }) }
            }
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long,
                ) {
                    val old = selectedPosterCell
                    if (old != null && old !== view) highlightPosterCell(old, false, posterRadius)
                    selectedPosterCell = view
                    if (view != null) highlightPosterCell(view, hasFocus(), posterRadius)
                    val g = parent as? android.widget.GridView
                    val sc = pageScrollRef
                    if (g != null && sc != null && view != null && hasFocus()) {
                        lastVisibleIndex = position
                        // 第一排回到顶部（大图和顶栏重新出现）；其余行把选中卡片滚进可视区
                        if (position < g.numColumns) {
                            sc.smoothScrollTo(0, 0)
                        } else {
                            scrollHomeCellIntoView(sc, g, view)
                        }
                    }
                    if (!isLoadingMore && !noMoreRecommend &&
                        position >= recommendItems.size - 12
                    ) {
                        loadRecommend(true)
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                    highlightPosterCell(selectedPosterCell, false, Ui.R_CARD)
                    selectedPosterCell = null
                }
            })
            setOnFocusChangeListener { _, hasFocus ->
                // 焦点从操作行落到网格时，GridView 未必自动选中第一张；
                // 没有 selectedItem 的话 OK 键不会触发 onItemClick（表现为按了没反应）。
                if (hasFocus && selectedItemPosition == android.widget.AdapterView.INVALID_POSITION) {
                    setSelection(0)
                }
                highlightPosterCell(selectedPosterCell, hasFocus, Ui.R_CARD)
            }
            setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_UP && ev.action == KeyEvent.ACTION_DOWN &&
                    selectedItemPosition < numColumns
                ) {
                    // 第一排往上：最右两列回操作行按钮，其余列回顶部大卡，焦点不会乱跳
                    val col = selectedItemPosition.coerceAtLeast(0) % numColumns
                    when {
                        col >= numColumns - 1 -> searchBtn.requestFocus()
                        col >= numColumns - 2 -> settingsBtn.requestFocus()
                        else -> heroView.requestFocus()
                    }
                    true
                } else {
                    false
                }
            }
        }
        gridRef = grid
        recommendGrid = grid
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, homeGridHeight(grid, recommendItems.size)))
        updateHomeGridHeight(grid, recommendItems.size)

        heroView.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { settingsBtn.requestFocus(); true }
                else -> false
            }
        }
        watchView?.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { heroView.requestFocus(); true }
                else -> false
            }
        }
        settingsBtn.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> false
                KeyEvent.KEYCODE_DPAD_RIGHT -> { searchBtn.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { heroView.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    pageScrollRef?.smoothScrollTo(0, 0)
                    grid.setSelection(0); grid.requestFocus(); true
                }
                else -> false
            }
        }
        searchBtn.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { settingsBtn.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { heroView.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    pageScrollRef?.smoothScrollTo(0, 0)
                    grid.setSelection(0); grid.requestFocus(); true
                }
                else -> false
            }
        }

        val pageScroll = object : android.widget.ScrollView(this) {
            override fun requestChildFocus(child: View?, focused: View?) {
                val before = scrollY
                super.requestChildFocus(child, focused)
                // 焦点进海报墙时，ScrollView 默认会把网格顶到视口顶部，
                // 顶栏和「继续观看」就被顶出屏幕了。滚动统一交给 onItemSelected 处理。
                if (focused is android.widget.GridView && scrollY != before) scrollTo(0, before)
            }
        }.apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(col, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        pageScrollRef = pageScroll
        setScreen(pageScroll, focusFirst = false)
        // 初始焦点：顶部「继续看」大卡，遥控器一按 OK 就是接着看
        root.postDelayed({
            heroView.requestFocus()
            pageScroll.scrollTo(0, 0)
            pageScroll.post { pageScroll.scrollTo(0, 0) }
        }, 260)
    }

    private fun showLegacyRecommend() {
        currentScreen = "recommend"
        if (recommendItems.isEmpty()) {
            loadRecommend()
            return
        }
        val col = screen()
        val brandBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandBar.addView(
            brandRow(),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        capsuleHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateCapsule()?.let { capsuleHost?.addView(it) }
        brandBar.addView(capsuleHost)
        col.addView(brandBar)

        // 顶部按「分类」和「工具」分两组：
        // 分类用实心页签表示当前是哪一类，工具用按钮。原来 8 个按钮长得一模一样，
        // 既看不出选中了哪个分类，也分不清主次。
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hiddenIds = prefs.homeBarHidden()
        // 老用户存的排序里没有后来新增的页签（比如动漫）：按默认顺序插回它该在的位置，
        // 不能直接补到末尾（那会变成「设置 动漫」这种怪顺序）
        val order = HomeBar.merge(prefs.homeBarOrder())
        var toolsDividerAdded = false
        for (id in order) {
            if (hiddenIds.contains(id)) continue
            val isCategory = id == "movie" || id == "tv" || id == "anime" || id == "show"
            // 分类组和工具组之间加一根竖线，视觉上分成两段
            if (!isCategory && !toolsDividerAdded && bar.childCount > 0) {
                bar.addView(View(this).apply {
                    setBackgroundColor(Ui.STROKE)
                    layoutParams = LinearLayout.LayoutParams(
                        dp(1), dp(20),
                    ).apply {
                        leftMargin = dp(6)
                        rightMargin = dp(14)
                    }
                })
                toolsDividerAdded = true
            }
            when (id) {
                "movie" -> bar.addView(navTab("电影", mediaType == "movie") {
                    switchCategory("movie", "热门")
                })
                "tv" -> bar.addView(navTab("剧集", mediaType == "tv") {
                    switchCategory("tv", "热门")
                })
                "anime" -> bar.addView(navTab("动漫", mediaType == "anime") {
                    switchCategory("anime", "动漫")
                })
                "show" -> bar.addView(navTab("综艺", mediaType == "show") {
                    switchCategory("show", "综艺")
                })
                "search" -> bar.addView(button("搜索") { showHome() })
                "history" -> bar.addView(button("继续") { showHistoryCards() })
                "sources" -> bar.addView(button("片源") { showSources() })
                "setup" -> bar.addView(button("设置") { showSetup() })
            }
        }
        col.addView(hScroll(bar))
        homeBar = bar

        // 只保留「这一屏是什么」，去掉原来的「第 N 批 / 共 M 条」——那是调试信息
        val sectionName = if (prefs.serverUrl.isEmpty()) {
            "本地片源 · 最新（配服务器可看豆瓣推荐）"
        } else when {
            mediaType == "show" -> "豆瓣 · 综艺"
            mediaType == "anime" -> "豆瓣 · 动漫"
            mediaType == "tv" -> "豆瓣 · $recommendTag · 剧集"
            else -> "豆瓣 · $recommendTag · 电影"
        }
        col.addView(sectionLabel("$sectionName  ·  ${recommendItems.size} 部"))

        val grid = posterGrid(6).apply { setPadding(0, dp(8), 0, 0) }
        grid.adapter = recommendAdapter()
        if (pendingGridSelection >= 0) {
            grid.setSelection(pendingGridSelection)
            pendingGridSelection = -1
            suppressAutoLoad = true
        }
        grid.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView, state: Int) = Unit
            override fun onScroll(
                view: android.widget.AbsListView,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int,
            ) {
                lastVisibleIndex = firstVisibleItem
                if (suppressAutoLoad) {
                    suppressAutoLoad = false
                    return
                }
                // 滚到末尾前两行时自动加载下一批
                if (!isLoadingMore && !noMoreRecommend &&
                    firstVisibleItem + visibleItemCount >= totalItemCount - 2
                ) {
                    loadRecommend(true)
                }
            }
        })
        // 顶部栏在 HorizontalScrollView 内，焦点搜索找不到下方网格，这里直接接管
        for (bi in 0 until bar.childCount) {
            bar.getChildAt(bi).setOnKeyListener { _, code, ev ->
                if (code == android.view.KeyEvent.KEYCODE_DPAD_DOWN &&
                    ev.action == android.view.KeyEvent.ACTION_DOWN
                ) {
                    grid.requestFocus()
                    true
                } else {
                    false
                }
            }
        }
        // 网格已在第一行时，上方向键回到顶部按钮
        grid.setOnKeyListener { _, code, ev ->
            if (code == android.view.KeyEvent.KEYCODE_DPAD_UP &&
                ev.action == android.view.KeyEvent.ACTION_DOWN &&
                grid.selectedItemPosition < grid.numColumns
            ) {
                // 用 firstFocusable 而不是 childAt(0)：第一个子项可能是那根分隔线
                firstFocusable(bar)?.requestFocus()
                true
            } else {
                false
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            recommendItems.getOrNull(pos)?.let { doSearch(it.title) }
        }
        col.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setScreen(col)
        grid.requestFocus()
    }

    /** 切换首页分类：抽出来是因为三个页签的点击逻辑原本各写了一遍 */
    private fun switchCategory(type: String, tag: String) {
        if (mediaType == type && recommendTag == tag && recommendLoaded) return
        val cached = applyPinnedAnime(type, categoryCache[type] ?: prefs.cachedRecommend(type))
        if (cached.isNotEmpty()) {
            // 这个分类本次已经拉到过：先秒切过去，再后台静默刷新，别让孩子对着加载提示等 6 秒
            mediaType = type
            recommendTag = tag
            recommendItems = cached
            recommendPage = 0
            noMoreRecommend = false
            isLoadingMore = false
            recommendLoaded = true
            showRecommend()
            refreshRecommendSilently()
            return
        }
        // 先留着旧海报：请求回来再整屏换掉，比清空后闪一下「暂无内容」体面
        mediaType = type
        recommendTag = tag
        recommendPage = 0
        noMoreRecommend = false
        isLoadingMore = false
        recommendLoaded = false
        loadRecommend()
    }

    /**
     * 后台静默刷新首页推荐：不弹进度、不重建整页。
     * 拿到了就写缓存 + notifyDataSetChanged 就地换数据，焦点和滚动位置都不会丢。
     */
    private fun refreshRecommendSilently() {
        val type = mediaType
        val tag = recommendTag
        scope.launch {
            val fetched = withContext(Dispatchers.IO) {
                runCatching { api.enrichDoubanCovers(api.douban(type, tag, 0, 48)) }.getOrNull()
            } ?: return@launch
            if (fetched.isEmpty()) return@launch
            val items = applyPinnedAnime(type, fetched)
            categoryCache[type] = items
            prefs.saveRecommendCache(type, items)
            // 用户已经切走（别的分类 / 别的页面）就不动当前界面，缓存留到下次
            if (currentScreen != "recommend" || mediaType != type || recommendTag != tag) return@launch
            if (isLoadingMore) return@launch
            recommendItems = items
            recommendPage = 0
            noMoreRecommend = false
            recommendLoaded = true
            (recommendGrid?.adapter as? BaseAdapter)?.notifyDataSetChanged()
        }
    }

    private fun loadRecommend(more: Boolean = false) {
        // 无服务器 = 本地模式：豆瓣推荐接口走服务端，没有服务端就没有海报墙。
        // 首页显示空状态引导（家长去设置配服务器），不跳搜索页、不弹框。
        if (prefs.serverUrl.isEmpty()) {
            recommendLoaded = true
            recommendItems = emptyList()
            showRecommend()
            return
        }
        if (more && (isLoadingMore || noMoreRecommend)) return
        isLoadingMore = true
        val page = if (more) recommendPage + 1 else 0
        runApi(if (more) "加载更多…" else "正在加载推荐…", {
            // 服务端豆瓣接口只回了片名时（常见于豆瓣限流），用代理查豆瓣 suggest 补封面
            api.enrichDoubanCovers(api.douban(mediaType, recommendTag, page * 48, 48))
        }, { rawItems ->
            isLoadingMore = false
            recommendLoaded = true
            val items = if (more) rawItems else applyPinnedAnime(mediaType, rawItems)
            if (items.isEmpty()) {
                if (more) {
                    noMoreRecommend = true
                } else {
                    recommendItems = emptyList()
                    showRecommend()
                    retryEmptyHomeIfNeeded()
                }
            } else {
                if (more) {
                    val g = recommendGrid
                    recommendItems = recommendItems + items
                    recommendPage = page
                    if (currentScreen == "recommend" && g != null) {
                        val sel = g.selectedItemPosition
                        val hadFocus = g.hasFocus()
                        (g.adapter as? BaseAdapter)?.notifyDataSetChanged()
                        updateHomeGridHeight(g, recommendItems.size)
                        g.post {
                            if (hadFocus) {
                                g.setSelection(sel)
                                g.requestFocus()
                                val v = g.selectedView
                                    ?: g.getChildAt(sel - g.firstVisiblePosition)
                                if (v != null) {
                                    selectedPosterCell = v
                                    highlightPosterCell(v, true, Ui.R_CARD)
                                }
                            }
                        }
                    }
                } else {
                    recommendItems = items
                    recommendPage = page
                    categoryCache[mediaType] = items
                    prefs.saveRecommendCache(mediaType, items)
                    showRecommend()
                }
            }
        }, onError = {
            isLoadingMore = false
            recommendLoaded = true
            noMoreRecommend = true
            showRecommend()
            if (recommendItems.isEmpty()) retryEmptyHomeIfNeeded()
        })
    }

    /** 首页海报：与搜索结果、继续观看共用 buildPoster，三处观感一致 */
    private fun recommendAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount() = recommendItems.size
        override fun getItem(position: Int): Any = recommendItems[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? PosterHolder) ?: buildKidsPoster()
            val item = recommendItems[position]
            // 只显示海报 + 片名 + 角标：看过的显示「第 N 集」，没看过但包内有预置的显示总集数
            val badgeText = homeEpisodeBadges[item.title]
                ?: PinnedData.episodesOf(this@MainActivity, item.title).takeIf { it > 0 }?.let { "共 $it 集" }
                ?: ""
            bindKidsPoster(holder, item.cover, item.title, badgeText)
            holder.cell.setOnClickListener { quickPlay(item.keyword.ifBlank { item.title }) }
            return holder.cell
        }
    }

    private fun simpleAdapter(items: List<CharSequence>, onItem: (Int) -> Unit): BaseAdapter =
        object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setTextSize(17f)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                tv.text = items[position]
                tv.setOnClickListener { onItem(position) }
                applyFocusStyle(tv, Color.TRANSPARENT, tv)
                return tv
            }
        }
}
