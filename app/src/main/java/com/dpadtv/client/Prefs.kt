package com.dpadtv.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 一个可持续管理的订阅源：URL + 显示名 + 上次刷新结果。导入后按地址增量合并进片源/直播源。 */
data class Subscription(
    val url: String,
    val name: String = "",
    val enabled: Boolean = true,
    val lastSyncAt: Long = 0L,
    val lastCount: Int = 0,
    val lastError: String = "",
) {
    val label: String get() = name.ifEmpty { url.substringAfter("//").substringBefore('/') }

    fun toJson(): JSONObject = JSONObject().apply {
        put("url", url); put("name", name); put("enabled", enabled)
        put("lastSyncAt", lastSyncAt); put("lastCount", lastCount); put("lastError", lastError)
    }

    companion object {
        fun fromJson(o: JSONObject): Subscription? {
            val u = o.optString("url", "")
            if (u.isEmpty()) return null
            return Subscription(
                url = u,
                name = o.optString("name", ""),
                enabled = o.optBoolean("enabled", true),
                lastSyncAt = o.optLong("lastSyncAt", 0L),
                lastCount = o.optInt("lastCount", 0),
                lastError = o.optString("lastError", ""),
            )
        }
    }
}

/** App 本地观看历史条目。完全本地，不与网页版/其它设备同步。 */
data class HistoryEntry(
    val title: String,
    val playUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val cover: String = "",
)

/** 本地配置：服务器、会话 Cookie、片源列表。全部存在应用私有 SharedPreferences。 */
class Prefs(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences("dpadtv_native", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(v) = sp.edit().putString("server_url", v.trim().trimEnd('/')).apply()

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = sp.edit().putString("password", v).apply()

    var cookie: String
        get() = sp.getString("cookie", "") ?: ""
        set(v) = sp.edit().putString("cookie", v).apply()

    fun sources(): MutableList<SourceConfig> {
        val text = sp.getString("sources", "[]") ?: "[]"
        val out = ArrayList<SourceConfig>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o -> SourceConfig.fromJson(o)?.let { out.add(it) } }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveSources(list: List<SourceConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("sources", arr.toString()).apply()
    }

    fun addSources(newOnes: List<SourceConfig>): Int {
        val current = sources()
        val urlSet = current.map { it.url }.toHashSet()
        var added = 0
        for (s in newOnes) {
            if (urlSet.add(s.url)) {
                current.add(s)
                added++
            }
        }
        saveSources(current)
        return added
    }

    /** 续播进度：按 m3u8 地址记（换线路就是另一条记录，符合预期）。 */
    fun progressOf(playUrl: String): Long = sp.getLong("pos:" + playUrl.hashCode(), 0L)

    fun saveProgress(playUrl: String, positionMs: Long) {
        if (positionMs <= 5_000L) return // 开头几秒不值得记
        sp.edit().putLong("pos:" + playUrl.hashCode(), positionMs).apply()
    }

    fun clearProgress(playUrl: String) {
        sp.edit().remove("pos:" + playUrl.hashCode()).apply()
    }

    /**
     * 一部动画的总集数：播放页拿到分集列表后顺手记下来，
     * 首页「继续看」大卡才能写「第 6 集 / 共 26 集」，不用每次回首页再联网查一次。
     */
    fun saveEpisodeTotal(title: String, total: Int) {
        if (title.isBlank() || total <= 0) return
        sp.edit().putInt("eptotal:" + title.trim(), total).apply()
    }

    fun episodeTotalOf(title: String): Int =
        if (title.isBlank()) 0 else sp.getInt("eptotal:" + title.trim(), 0)

    /* --------------------------------------------------------------- 直播源 */

    /**
     * 直播源：既存地址也存名字。订阅里每条 liveSources 都带 name（★4K专区、zbds IPTV4…），
     * 只存 url 的话界面上只能看到一长串链接，根本分不清哪个是哪个。
     * 存储沿用 live_urls 这个键，每行「名字\t地址」；老数据只有地址也照常能读。
     */
    fun liveSources(): MutableList<LiveSource> {
        val text = sp.getString("live_urls", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return text.split("\n").filter { it.isNotBlank() }.map { line ->
            val i = line.indexOf('\t')
            if (i > 0) LiveSource(line.substring(0, i), line.substring(i + 1)) else LiveSource("", line)
        }.toMutableList()
    }

    fun saveLiveSources(list: List<LiveSource>) {
        val text = list.joinToString("\n") { s ->
            if (s.name.isEmpty()) s.url else s.name + "\t" + s.url
        }
        sp.edit().putString("live_urls", text).apply()
    }

    fun liveUrls(): MutableList<String> = liveSources().map { it.url }.toMutableList()

    fun saveLiveUrls(list: List<String>) {
        saveLiveSources(list.map { LiveSource("", it) })
    }

    /** 收藏的频道（JSON 数组） */
    fun favorites(): MutableList<FavLive> {
        val text = sp.getString("live_favorites", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { FavLive.fromJson(it) } }
                .toMutableList()
        } catch (e: Exception) {
            ArrayList()
        }
    }

    fun saveFavorites(list: List<FavLive>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("live_favorites", arr.toString()).apply()
    }

    fun isFavorite(url: String): Boolean = favorites().any { it.url == url }

    /** 收藏/取消收藏，返回操作后是否处于收藏状态 */
    fun toggleFavorite(ch: FavLive): Boolean {
        val list = favorites()
        val idx = list.indexOfFirst { it.url == ch.url }
        if (idx >= 0) {
            list.removeAt(idx)
            saveFavorites(list)
            return false
        }
        list.add(ch)
        saveFavorites(list)
        return true
    }

    var activeLiveUrl: String
        get() = sp.getString("active_live", "") ?: ""
        set(v) = sp.edit().putString("active_live", v).apply()

    /* ------------------------------------------------------------- 搜索历史 */

    fun searchHistory(): MutableList<String> {
        val text = sp.getString("search_history", "") ?: ""
        return if (text.isEmpty()) ArrayList() else text.split("\n").toMutableList()
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = searchHistory()
        list.remove(kw)
        list.add(0, kw)
        while (list.size > 12) list.removeAt(list.size - 1)
        sp.edit().putString("search_history", list.joinToString("\n")).apply()
    }

    fun clearSearchHistory() {
        sp.edit().remove("search_history").apply()
    }

    /* ------------------------------------------------------------- 观看历史 */

    fun history(): MutableList<HistoryEntry> {
        val text = sp.getString("history", "[]") ?: "[]"
        val out = ArrayList<HistoryEntry>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("playUrl", "")
                if (url.isEmpty()) continue
                out.add(
                    HistoryEntry(
                        title = o.optString("title", ""),
                        playUrl = url,
                        positionMs = o.optLong("positionMs", 0),
                        durationMs = o.optLong("durationMs", 0),
                        updatedAt = o.optLong("updatedAt", 0),
                        cover = o.optString("cover", ""),
                    ),
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 写入/更新一条历史（按播放地址去重，最近观看排最前，最多 40 条）。 */
    fun upsertHistory(entry: HistoryEntry) {
        // 从历史页进入播放时拿不到封面（传的是旧记录里的空值），
        // 这里保留已有封面，避免"点一次历史，海报就没了"
        val existing = history().firstOrNull { it.playUrl == entry.playUrl }
        val merged = if (entry.cover.isEmpty() && existing != null) {
            entry.copy(cover = existing.cover, title = entry.title.ifEmpty { existing.title })
        } else {
            entry
        }
        val list = history().filterNot { it.playUrl == merged.playUrl }.toMutableList()
        list.add(0, merged)
        while (list.size > 40) list.removeAt(list.size - 1)
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject().put("title", e.title)
                    .put("playUrl", e.playUrl)
                    .put("positionMs", e.positionMs)
                    .put("durationMs", e.durationMs)
                    .put("updatedAt", e.updatedAt)
                    .put("cover", e.cover),
            )
        }
        sp.edit().putString("history", arr.toString()).apply()
    }

    fun removeHistory(playUrl: String) {
        val arr = JSONArray()
        history().filterNot { it.playUrl == playUrl }.forEach { e ->
            arr.put(
                JSONObject().put("title", e.title)
                    .put("playUrl", e.playUrl)
                    .put("positionMs", e.positionMs)
                    .put("durationMs", e.durationMs)
                    .put("updatedAt", e.updatedAt)
                    .put("cover", e.cover),
            )
        }
        sp.edit().putString("history", arr.toString()).apply()
    }

    fun clearHistory() {
        sp.edit().remove("history").apply()
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 快进/快退步长（秒） */
    var seekStepSeconds: Int
        get() = sp.getInt("seek_step", 10)
        set(v) = sp.edit().putInt("seek_step", v).apply()

    /** 一集放完是否自动播下一集 */
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) = sp.edit().putBoolean("auto_next", v).apply()

    /** 是否记住播放进度并在下次续播 */
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume_enabled", true)
        set(v) = sp.edit().putBoolean("resume_enabled", v).apply()

    /** 全局跳过片头 / 片尾的秒数（0 = 不跳），所有动画片通用 */
    var skipIntroSec: Int
        get() = sp.getInt("skip_intro_sec", 0)
        set(v) = sp.edit().putInt("skip_intro_sec", v.coerceIn(0, 600)).apply()

    var skipOutroSec: Int
        get() = sp.getInt("skip_outro_sec", 0)
        set(v) = sp.edit().putInt("skip_outro_sec", v.coerceIn(0, 600)).apply()

    /** 单片标记：播放时按一次「记片头 / 记片尾」记住位置，-1 表示这部片没单独标记 */
    fun introSecOf(title: String): Int = sp.getInt("intro_sec:$title", -1)
    fun outroSecOf(title: String): Int = sp.getInt("outro_sec:$title", -1)
    fun saveIntroSec(title: String, sec: Int) {
        sp.edit().putInt("intro_sec:$title", sec.coerceIn(0, 600)).apply()
    }
    fun saveOutroSec(title: String, sec: Int) {
        sp.edit().putInt("outro_sec:$title", sec.coerceIn(0, 600)).apply()
    }
    fun clearSkipMarks(title: String) {
        sp.edit().remove("intro_sec:$title").remove("outro_sec:$title").apply()
    }

    /** 实际生效的跳过秒数：单片标记优先，没有就用全局值 */
    fun effectiveIntroSec(title: String): Int = introSecOf(title).let { if (it >= 0) it else skipIntroSec }
    fun effectiveOutroSec(title: String): Int = outroSecOf(title).let { if (it >= 0) it else skipOutroSec }

    /** 进度超过这个秒数才续播（避免片头就被"续"到几秒处） */
    var resumeThresholdSeconds: Int
        get() = sp.getInt("resume_threshold", 5)
        set(v) = sp.edit().putInt("resume_threshold", v).apply()

    /** 播放倍速（1.0 = 原速） */
    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1f)
        set(v) = sp.edit().putFloat("playback_speed", v).apply()

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解（下次打开播放器生效） */
    var decodeMode: Int
        get() = sp.getInt("decode_mode", 0)
        set(v) = sp.edit().putInt("decode_mode", v).apply()

    /** 播放磁盘缓存上限（MB），默认 512；只允许 PlaybackCache.LIMIT_OPTIONS_MB 里的档位 */
    var cacheLimitMb: Int
        get() = sp.getInt("cache_limit_mb", PlaybackCache.DEFAULT_MAX_MB)
            .let { if (it in PlaybackCache.LIMIT_OPTIONS_MB) it else PlaybackCache.DEFAULT_MAX_MB }
        set(v) = sp.edit().putInt("cache_limit_mb", v).apply()

    /** 首页右上角更新提示开关（关闭后只在设置页页脚显示红点） */
    var updateBannerEnabled: Boolean
        get() = sp.getBoolean("update_banner", true)
        set(v) = sp.edit().putBoolean("update_banner", v).apply()

    /** 遥控器按键音（焦点移动 / 确认）；晚上怕吵到孩子可以关 */
    var soundEffects: Boolean
        get() = sp.getBoolean("sound_effects", true)
        set(v) = sp.edit().putBoolean("sound_effects", v).apply()

    /** 看动画时的互动问答（每集看满 2 分钟后出现一次，之后每 10 分钟一次） */
    var quizEnabled: Boolean
        get() = sp.getBoolean("quiz_enabled", true)
        set(v) = sp.edit().putBoolean("quiz_enabled", v).apply()

    /** 互动问答节奏：清单 parental.quiz 给默认值，用户在设置里改过就不再覆盖 */
    var quizFirstMs: Int
        get() = sp.getInt("quiz_first_ms", 120_000).coerceIn(30_000, 600_000)
        set(v) = sp.edit().putInt("quiz_first_ms", v).apply()

    var quizEveryMs: Int
        get() = sp.getInt("quiz_every_ms", 600_000).coerceIn(120_000, 3_600_000)
        set(v) = sp.edit().putInt("quiz_every_ms", v).apply()

    /** 问答卡片出现后多久自动继续（毫秒） */
    var quizAutoMs: Int
        get() = sp.getInt("quiz_auto_ms", 7_000).coerceIn(3_000, 15_000)
        set(v) = sp.edit().putInt("quiz_auto_ms", v).apply()

    /** 某个键是否被用户写过：清单只给「没被用户改过」的项填默认值 */
    fun hasKey(key: String): Boolean = sp.contains(key)

    /* --------------------------------------------------------- 加一清单（jiayi.json） */

    /** 清单地址；留空时用「服务器地址 + /jiayi.json」 */
    var manifestUrl: String
        get() = sp.getString("manifest_url", "") ?: ""
        set(v) = sp.edit().putString("manifest_url", v.trim()).apply()

    /** 上次成功拉到的清单原文（last-good），解析失败或断网时继续用它 */
    var manifestJson: String
        get() = sp.getString("manifest_json", "") ?: ""
        set(v) = sp.edit().putString("manifest_json", v).apply()

    /** 上次响应的 ETag，用于 If-None-Match */
    var manifestEtag: String
        get() = sp.getString("manifest_etag", "") ?: ""
        set(v) = sp.edit().putString("manifest_etag", v).apply()

    /** 多地址清单：每个地址各存一份原文 + ETag（第一选择和兜底地址互不覆盖） */
    fun manifestBodyOf(url: String): String = sp.getString("mf_body:" + url, "") ?: ""
    fun manifestEtagOf(url: String): String = sp.getString("mf_etag:" + url, "") ?: ""
    fun saveManifestFor(url: String, text: String, etag: String) {
        sp.edit()
            .putString("mf_body:" + url, text)
            .putString("mf_etag:" + url, etag)
            .apply()
    }

    /** 优先片源（第一选择）的地址：搜索时先查它们，有结果就不再查其它源 */
    var prioritySourceUrls: String
        get() = sp.getString("priority_source_urls", "") ?: ""
        set(v) = sp.edit().putString("priority_source_urls", v).apply()

    fun prioritySourceUrlSet(): Set<String> =
        prioritySourceUrls.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** 已经下载到本地的启动图地址（换了地址才重新下） */
    var manifestSplashUrl: String
        get() = sp.getString("manifest_splash_url", "") ?: ""
        set(v) = sp.edit().putString("manifest_splash_url", v).apply()

    /** 首页公告；空串表示没有公告 */
    var notice: String
        get() = sp.getString("home_notice", "") ?: ""
        set(v) = sp.edit().putString("home_notice", v).apply()

    fun cachedManifest(): Manifest? {
        val text = manifestJson
        if (text.isBlank()) return null
        return ManifestParser.parse(text)
    }

    fun saveManifest(text: String, etag: String) {
        sp.edit().putString("manifest_json", text).putString("manifest_etag", etag).apply()
    }

    /** 已经看过详情的版本 tag，用于把胶囊从"未读"变成普通状态 */
    var updateBannerSeen: String
        get() = sp.getString("update_banner_seen", "") ?: ""
        set(v) = sp.edit().putString("update_banner_seen", v).apply()

    /** 最新版本的更新说明与页面地址（首页胶囊点开时展示） */
    var latestNotes: String
        get() = sp.getString("latest_notes", "") ?: ""
        set(v) = sp.edit().putString("latest_notes", v).apply()

    var latestUrl: String
        get() = sp.getString("latest_url", "") ?: ""
        set(v) = sp.edit().putString("latest_url", v).apply()

    /** 新版本 APK 的直链：有它就能在应用内下载安装，不用再扫码/拷 U 盘 */
    var latestApk: String
        get() = sp.getString("latest_apk", "") ?: ""
        set(v) = sp.edit().putString("latest_apk", v).apply()

    /**
     * 更新地址（可留空）。三种都认：更新描述 JSON、APK 直链、GitHub release 页面。
     * 留空时默认走「服务器地址 + /api/app/update」。
     */
    var updateManifest: String
        get() = sp.getString("update_manifest", "") ?: ""
        set(v) = sp.edit().putString("update_manifest", v.trim()).apply()
    /** 远端最新 tag（空表示已是最新或还没检查过） */
    var latestTag: String
        get() = sp.getString("latest_tag", "") ?: ""
        set(v) = sp.edit().putString("latest_tag", v).apply()

    /** 远端最新版本的 versionCode（0 = 服务端没给） */
    var latestCode: Int
        get() = sp.getInt("latest_code", 0)
        set(v) = sp.edit().putInt("latest_code", v).apply()

    /** 这次更新是不是强制：true 时启动就拦在更新页，不装不让用 */
    var latestForce: Boolean
        get() = sp.getBoolean("latest_force", false)
        set(v) = sp.edit().putBoolean("latest_force", v).apply()

    /** 上次检查更新的时间戳，避免每次启动都请求 */
    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()

    /** 上一次更新检测是不是失败了（断网/被墙/限流），失败时下次只等 10 分钟就重试 */
    var updateCheckFailed: Boolean
        get() = sp.getBoolean("update_check_failed", false)
        set(v) = sp.edit().putBoolean("update_check_failed", v).apply()
    /** 播放进度存在 pos:<hash> 键里，这里统计并整体清掉 */
    fun progressCount(): Int = sp.all.keys.count { it.startsWith("pos:") }

    fun clearAllProgress() {
        val editor = sp.edit()
        sp.all.keys.filter { it.startsWith("pos:") }.forEach { editor.remove(it) }
        editor.apply()
    }
    /** 首页顶部按钮顺序（id 列表） */
    fun homeBarOrder(): MutableList<String> {
        val text = sp.getString("home_bar_order", "") ?: ""
        if (text.isEmpty()) return HomeBar.DEFAULT.toMutableList()
        return text.split(',').filter { it.isNotEmpty() }.toMutableList()
    }

    fun saveHomeBarOrder(list: List<String>) {
        sp.edit().putString("home_bar_order", list.joinToString(",")).apply()
    }

    /** 记录某个源最近一次连通性测试结果（列表直接展示，不用每次重测） */
    fun saveSourceTest(url: String, ok: Boolean, ms: Long) {
        val k = "st_ok:" + url.hashCode()
        sp.edit()
            .putBoolean(k, ok)
            .putLong("st_ms:" + url.hashCode(), ms)
            .putLong("st_at:" + url.hashCode(), System.currentTimeMillis())
            .apply()
    }

    /** 搜索时只用「测试可用且有结果条目」的源（片源管理 → 更多 里切换） */
    var searchOnlyAvailable: Boolean
        get() = sp.getBoolean("search_only_available", false)
        set(v) = sp.edit().putBoolean("search_only_available", v).apply()

    /** 最近一次测试结果：null 表示没测过 */
    fun sourceTest(url: String): Pair<Boolean, Long>? {
        val k = "st_ok:" + url.hashCode()
        if (!sp.contains(k)) return null
        return sp.getBoolean(k, false) to sp.getLong("st_ms:" + url.hashCode(), 0L)
    }
    /** 首页顶部被隐藏的按钮 id */
    fun homeBarHidden(): Set<String> {
        val text = sp.getString("home_bar_hidden", "") ?: ""
        return if (text.isEmpty()) emptySet() else text.split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun saveHomeBarHidden(ids: Set<String>) {
        sp.edit().putString("home_bar_hidden", ids.joinToString(",")).apply()
    }

    /* --------------------------------------------------------- 订阅源（改造新增） */

    fun subscriptions(): MutableList<Subscription> {
        val text = sp.getString("subscriptions", "[]") ?: "[]"
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { Subscription.fromJson(it) } }
                .toMutableList()
        } catch (_: Exception) {
            ArrayList()
        }
    }

    fun saveSubscriptions(list: List<Subscription>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("subscriptions", arr.toString()).apply()
    }

    /** 按 URL 去重添加订阅源，返回真正新增的条数 */
    fun addSubscriptions(newOnes: List<Subscription>): Int {
        val list = subscriptions()
        val existing = list.map { it.url }.toHashSet()
        var added = 0
        for (s in newOnes) {
            if (existing.add(s.url)) {
                list.add(s)
                added++
            }
        }
        saveSubscriptions(list)
        return added
    }

    /** 更新某条订阅的刷新结果（按 url 定位） */
    fun updateSubscription(url: String, transform: (Subscription) -> Subscription) {
        val list = subscriptions()
        val idx = list.indexOfFirst { it.url == url }
        if (idx >= 0) {
            list[idx] = transform(list[idx])
            saveSubscriptions(list)
        }
    }

    /* --------------------------------------------------------- NAS 同步（改造新增） */

    var nasUrl: String
        get() = sp.getString("nas_url", "") ?: ""
        set(v) = sp.edit().putString("nas_url", v.trim().trimEnd('/')).apply()

    var nasUser: String
        get() = sp.getString("nas_user", "") ?: ""
        set(v) = sp.edit().putString("nas_user", v).apply()

    var nasPassword: String
        get() = sp.getString("nas_password", "") ?: ""
        set(v) = sp.edit().putString("nas_password", v).apply()

    var nasRemotePath: String
        get() = sp.getString("nas_path", "/dpadtv/sync.json") ?: "/dpadtv/sync.json"
        set(v) = sp.edit().putString("nas_path", if (v.startsWith("/")) v else "/$v").apply()

    var nasLastSync: Long
        get() = sp.getLong("nas_last_sync", 0L)
        set(v) = sp.edit().putLong("nas_last_sync", v).apply()

    /** 首页直播入口是否显示（用户当前不看直播，可隐藏但数据保留） */
    var liveVisible: Boolean
        get() = sp.getBoolean("live_visible", true)
        set(v) = sp.edit().putBoolean("live_visible", v).apply()

    /* --------------------------------------------------------- 观看时长（改造新增） */

    /**
     * 今日已看时长（毫秒）。只记「真正在播」的时间，暂停、缓冲、退出都不算。
     *
     * 存两个 key：watch_day 记日期、watch_ms 记毫秒。读的时候先比日期 ——
     * 跨天不用闹钟/后台服务去清零，第二天一读自然就是 0，杀进程也挡不住归零。
     * 日期用本地时区，跟家长眼里的「今天」一致。
     */
    fun todayWatchMs(): Long =
        if (sp.getString("watch_day", "") == todayKey()) sp.getLong("watch_ms", 0L) else 0L

    /** 累加观看时长；跨天时先归零再加，避免昨天的量算到今天头上 */
    fun addWatchMs(delta: Long) {
        if (delta <= 0L) return
        val day = todayKey()
        val last = sp.getString("watch_day", "") ?: ""
        val base = if (last == day) {
            sp.getLong("watch_ms", 0L)
        } else {
            // 跨天：把昨天的量留一份给「比昨天」对比，今天的计数从 0 起
            if (last.isNotEmpty()) sp.edit().putLong("watch_ms_prev", sp.getLong("watch_ms", 0L)).apply()
            0L
        }
        sp.edit().putString("watch_day", day).putLong("watch_ms", base + delta).apply()
    }

    fun resetTodayWatch() {
        sp.edit().putString("watch_day", todayKey()).putLong("watch_ms", 0L).apply()
    }

    /** 每日观看上限（分钟）；0 = 不限制，胶囊只报数、不催休息 */
    var dailyLimitMinutes: Int
        get() = sp.getInt("daily_limit_min", 60)
        set(v) = sp.edit().putInt("daily_limit_min", v.coerceIn(0, 600)).apply()

    /** 首页是否显示「今天看动画 N 分钟」胶囊（家长嫌碍眼可关） */
    var watchCapsuleVisible: Boolean
        get() = sp.getBoolean("watch_capsule", true)
        set(v) = sp.edit().putBoolean("watch_capsule", v).apply()

    /** 昨天的观看时长，给「比昨天少看 5 分钟」这类对比用 */
    fun yesterdayWatchMs(): Long = sp.getLong("watch_ms_prev", 0L)

    private fun todayKey(): String {
        val c = java.util.Calendar.getInstance()
        return String.format(
            java.util.Locale.US, "%04d-%02d-%02d",
            c.get(java.util.Calendar.YEAR),
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH),
        )
    }

    /** 把需要跨设备同步的数据打成一份快照 JSON。playUrl 是明文 key，不哈希，跨设备才能对上。 */
    fun exportSnapshot(): JSONObject {
        val progress = JSONObject()
        sp.all.keys.filter { it.startsWith("pos:") }.forEach { k ->
            progress.put(k.removePrefix("pos:"), sp.getLong(k, 0L))
        }
        val history = JSONArray()
        history().forEach { e ->
            history.put(JSONObject().put("title", e.title).put("playUrl", e.playUrl)
                .put("positionMs", e.positionMs).put("durationMs", e.durationMs)
                .put("updatedAt", e.updatedAt).put("cover", e.cover))
        }
        val src = JSONArray()
        sources().forEach { src.put(it.toJson()) }
        val live = JSONArray()
        liveSources().forEach { live.put(JSONObject().put("name", it.name).put("url", it.url)) }
        val subs = JSONArray()
        subscriptions().forEach { subs.put(it.toJson()) }
        val fav = JSONArray()
        favorites().forEach { fav.put(it.toJson()) }
        val search = JSONArray()
        searchHistory().forEach { search.put(it) }
        return JSONObject()
            .put("format", "dpadtv-sync-v1")
            .put("exportedAt", System.currentTimeMillis())
            .put("sources", src)
            .put("liveSources", live)
            .put("subscriptions", subs)
            .put("favorites", fav)
            .put("history", history)
            .put("progress", progress)
            .put("searchHistory", search)
            .put("homeBarOrder", homeBarOrder().joinToString(","))
            .put("homeBarHidden", homeBarHidden().joinToString(","))
    }

    /**
     * 从快照恢复。strategy=merge 时片源/订阅/直播按 URL 合并、历史按播放地址合并取新；
     * strategy=replace 时先清本地再整体写入。返回导入条数摘要。
     */
    fun importSnapshot(json: JSONObject, replace: Boolean): String {
        if ("dpadtv-sync-v1" != json.optString("format", "")) {
            throw IllegalArgumentException("不是 DpadTV 同步快照（format 不匹配）")
        }
        val srcArr = json.optJSONArray("sources") ?: JSONArray()
        val srcList = (0 until srcArr.length()).mapNotNull { i -> srcArr.optJSONObject(i)?.let { SourceConfig.fromJson(it) } }
        val subArr = json.optJSONArray("subscriptions") ?: JSONArray()
        val subList = (0 until subArr.length()).mapNotNull { i -> subArr.optJSONObject(i)?.let { Subscription.fromJson(it) } }
        val liveArr = json.optJSONArray("liveSources") ?: JSONArray()
        val liveList = (0 until liveArr.length()).mapNotNull { i ->
            val o = liveArr.optJSONObject(i) ?: return@mapNotNull null
            val u = o.optString("url", "")
            if (u.isEmpty()) null else LiveSource(o.optString("name", ""), u)
        }
        val favArr = json.optJSONArray("favorites") ?: JSONArray()
        val favList = (0 until favArr.length()).mapNotNull { i -> favArr.optJSONObject(i)?.let { FavLive.fromJson(it) } }
        val histArr = json.optJSONArray("history") ?: JSONArray()
        val histList = (0 until histArr.length()).mapNotNull { i ->
            val o = histArr.optJSONObject(i) ?: return@mapNotNull null
            val u = o.optString("playUrl", "")
            if (u.isEmpty()) null else HistoryEntry(
                o.optString("title", ""), u, o.optLong("positionMs", 0),
                o.optLong("durationMs", 0), o.optLong("updatedAt", 0), o.optString("cover", ""),
            )
        }

        if (replace) {
            saveSources(srcList)
            saveSubscriptions(subList)
            saveLiveSources(liveList)
            saveFavorites(favList)
            clearHistory()
            histList.forEach { upsertHistory(it) }
            val progress = json.optJSONObject("progress") ?: JSONObject()
            clearAllProgress()
            val e = sp.edit()
            progress.keys().forEach { k -> e.putLong("pos:$k", progress.optLong(k, 0L)) }
            e.apply()
            val searchArr = json.optJSONArray("searchHistory") ?: JSONArray()
            clearSearchHistory()
            val sList = (0 until searchArr.length()).map { searchArr.optString(it, "") }.filter { it.isNotEmpty() }
            if (sList.isNotEmpty()) sp.edit().putString("search_history", sList.joinToString("\n")).apply()
            json.optString("homeBarOrder", "").takeIf { it.isNotEmpty() }?.let { saveHomeBarOrder(it.split(",")) }
            json.optString("homeBarHidden", "").takeIf { it.isNotEmpty() }?.let { saveHomeBarHidden(it.split(",").toSet()) }
        } else {
            addSources(srcList)
            addSubscriptions(subList)
            val curLive = liveSources().associateBy { it.url }.toMutableMap()
            liveList.forEach { curLive.putIfAbsent(it.url, it) }
            saveLiveSources(curLive.values.toList())
            val curFav = favorites().associateBy { it.url }.toMutableMap()
            favList.forEach { curFav.putIfAbsent(it.url, it) }
            saveFavorites(curFav.values.toList())
            histList.forEach { incoming ->
                val local = history().firstOrNull { it.playUrl == incoming.playUrl }
                if (local == null || incoming.updatedAt > local.updatedAt) upsertHistory(incoming)
            }
            val progress = json.optJSONObject("progress") ?: JSONObject()
            val e = sp.edit()
            progress.keys().forEach { k ->
                val key = "pos:$k"
                val local = sp.getLong(key, 0L)
                val remote = progress.optLong(k, 0L)
                if (remote > local) e.putLong(key, remote)
            }
            e.apply()
            val searchArr = json.optJSONArray("searchHistory") ?: JSONArray()
            val merged = searchHistory().toMutableList()
            (0 until searchArr.length()).map { searchArr.optString(it, "") }.filter { it.isNotEmpty() }
                .forEach { if (!merged.contains(it)) merged.add(it) }
            while (merged.size > 12) merged.removeAt(merged.size - 1)
            sp.edit().putString("search_history", merged.joinToString("\n")).apply()
        }
        nasLastSync = System.currentTimeMillis()
        return "片源 ${srcList.size} · 订阅 ${subList.size} · 直播源 ${liveList.size} · 历史 ${histList.size}"
    }

    /** 给某条历史补封面（历史页自动补图用） */
    fun updateHistoryCover(playUrl: String, cover: String) {
        val list = history()
        val idx = list.indexOfFirst { it.playUrl == playUrl }
        if (idx < 0) return
        list[idx] = list[idx].copy(cover = cover)
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject().put("title", e.title)
                    .put("playUrl", e.playUrl)
                    .put("positionMs", e.positionMs)
                    .put("durationMs", e.durationMs)
                    .put("updatedAt", e.updatedAt)
                    .put("cover", e.cover),
            )
        }
        sp.edit().putString("history", arr.toString()).apply()
    }

    /* --------------------------------------------------- 首页推荐缓存（秒开用） */

    /**
     * 上次成功拉到的首页推荐列表（按分类存）。
     * 启动时先拿它把首页画出来，再去后台静默刷新；网络慢/接口抖动都不影响孩子先看到海报。
     */
    fun cachedRecommend(type: String): List<DoubanItem> {
        val text = sp.getString("recommend_cache_$type", "") ?: ""
        if (text.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val title = o.optString("title", "")
                if (title.isEmpty()) null
                else DoubanItem(
                    title,
                    o.optString("cover", ""),
                    o.optString("rating", ""),
                    o.optString("keyword", ""),
                    o.optString("hero", ""),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveRecommendCache(type: String, items: List<DoubanItem>) {
        if (items.isEmpty()) return
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("title", it.title)
                    .put("cover", it.cover)
                    .put("rating", it.rating)
                    .put("keyword", it.keyword)
                    .put("hero", it.hero),
            )
        }
        sp.edit().putString("recommend_cache_$type", arr.toString()).apply()
    }
}

object HomeBar {
    val DEFAULT = listOf("movie", "tv", "anime", "show", "search", "history", "sources", "setup")

    /**
     * 把存下来的顺序和默认顺序合并。
     *
     * 老版本存过的顺序里没有后来新增的页签（1.3.0 加的「动漫」就是这种情况），
     * 如果直接补到末尾，升级上来的用户会看到「动漫」跑到「设置」后面去。
     * 这里按默认顺序找它前面最近的一个仍在列表里的按钮，插到那个按钮后面。
     */
    fun merge(saved: List<String>): MutableList<String> {
        val out = saved.filter { DEFAULT.contains(it) }.toMutableList()
        DEFAULT.forEachIndexed { idx, id ->
            if (out.contains(id)) return@forEachIndexed
            val anchor = DEFAULT.take(idx).lastOrNull { out.contains(it) }
            out.add(if (anchor == null) 0 else out.indexOf(anchor) + 1, id)
        }
        return out
    }

    fun label(id: String): String = when (id) {
        "movie" -> "电影"
        "tv" -> "剧集"
        "anime" -> "动漫"
        "show" -> "综艺"
        "search" -> "搜索"
        "history" -> "继续"
        "sources" -> "片源"
        "setup" -> "设置"
        else -> id
    }
}

/** 一个直播源：显示名 + M3U 地址。name 可能为空（老数据或手动填写时没给）。 */
data class LiveSource(val name: String, val url: String) {
    val label: String get() = name.ifEmpty { url.substringAfter("//").substringBefore('/') }
}

/** 收藏的直播频道：跨直播源保存，只记名字/地址/分组，不依赖当前源是否还活着。 */
data class FavLive(val name: String, val url: String, val group: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name); put("url", url); put("group", group)
    }

    companion object {
        fun fromJson(o: JSONObject): FavLive? {
            val u = o.optString("url", "")
            if (u.isEmpty()) return null
            return FavLive(o.optString("name", ""), u, o.optString("group", ""))
        }
    }
}
