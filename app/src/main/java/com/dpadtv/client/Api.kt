package com.dpadtv.client

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * LibreTV 的 HTTP 契约（均由本机实测确认，不是照文档猜的）：
 *
 *   GET  /api/status                                  -> {passwordRequired, verified, version, ...}
 *   POST /api/auth   {"password"}                     -> {"success":true} + Set-Cookie ltv_session（90 天）
 *   POST /api/search {"wd","sources":[...],"filterAdult"}
 *                                                     -> {list:[{sourceName,vodId,name,pic,typeName,
 *                                                          year,area,remarks,sourceUrl,isAdult}], failures:[]}
 *   GET  /api/detail?id=<vodId>&source=<JSON 编码>     -> {episodes:[m3u8 字符串...], videoInfo:{...}}
 *        ↑ 注意 episodes 是**纯 URL 字符串数组**，不是集对象
 *   GET  /api/douban?type&tag&pageStart&pageSize       -> 豆瓣条目（首页推荐）
 *   GET  /api/source-list?url=<订阅地址>               -> {sources:[{name,url,detail,isAdult}], liveSources:[...]}
 */
/**
 * /api/status 的返回。重点：defaultSources / defaultLiveSources 是 LibreTV 为
 * 「第三方客户端」下发的服务端配置 —— 网页版自己用 localStorage，原生端读不到那玩意，
 * 必须走这两个字段，否则就会出现「服务器明明配了片源，客户端还让你再配一遍」。
 */
data class AppStatus(
    val passwordRequired: Boolean,
    val verified: Boolean,
    val version: String,
    val defaultSources: List<SourceConfig> = emptyList(),
    val defaultLiveSources: List<String> = emptyList(),
    /** DEFAULT_SUBSCRIPTIONS：服务端预置的 SourceList 订阅链接（需再用 /api/source-list 解析） */
    val defaultSubscriptions: List<String> = emptyList(),
)

data class SourceConfig(
    val name: String,
    val url: String,
    val detail: String = "",
    val isAdult: Boolean = false,
    /** 停用的源不参与搜索 */
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("url", url)
        if (detail.isNotEmpty()) put("detail", detail)
        put("isAdult", isAdult)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject): SourceConfig? {
            val url = o.optString("url", "")
            if (url.isEmpty()) return null
            return SourceConfig(
                name = o.optString("name", url.substringAfter("//").substringBefore('/')),
                url = url,
                detail = o.optString("detail", ""),
                isAdult = o.optBoolean("isAdult", false),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }
}

data class SearchItem(
    val sourceName: String,
    val vodId: String,
    val name: String,
    val pic: String,
    val typeName: String,
    val year: String,
    val remarks: String,
    val sourceUrl: String,
)

data class VideoInfo(
    val title: String,
    val cover: String,
    val desc: String,
    val remarks: String,
    val year: String,
    val area: String,
    val actor: String,
)

data class Detail(val episodes: List<String>, val info: VideoInfo)

data class DoubanItem(
    val title: String,
    val cover: String,
    val rating: String,
    /** 清单置顶条目可指定搜索关键词，缺省用 title */
    val keyword: String = "",
    /** 清单置顶条目可指定 16:9 横版大图，缺省用 cover 裁切 */
    val hero: String = "",
)

data class SearchResult(val items: List<SearchItem>, val failures: Int)

data class Channel(val name: String, val url: String, val group: String, val logo: String)

class HttpError(val status: Int, val body: String) : Exception("HTTP $status")

class Api(baseUrl: String) {

    /** 服务器地址（公网/LibreTV 基座）。NAS 的地址由 TunnelManager.rewriteViaTunnel 在底层按需走隧道。 */
    val baseUrl: String = normalizeBase(baseUrl)

    companion object {
        /** 用户常漏写协议（如填 xiaonian.xin），自动补 https://，避免 "no protocol" */
        fun normalizeBase(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.contains("://")) s = "https://$s"
            return s.trimEnd('/')
        }
    }
    private var cookie: String? = null

    fun restoreCookie(value: String?) {
        cookie = value?.takeIf { it.isNotEmpty() }
    }

    fun currentCookie(): String? = cookie

    private fun open(path: String): HttpURLConnection {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "application/json")
        cookie?.let { conn.setRequestProperty("Cookie", it) }
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String {
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = try {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: Exception) {
                ""
            }
            throw HttpError(code, err)
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        // 抓 Set-Cookie（LibreTV 只发一条 ltv_session）
        conn.headerFields.entries
            .firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?.let { raw -> cookie = raw.substringBefore(';') }
        return text
    }

    fun status(): AppStatus {
        val o = JSONObject(readBody(open("/api/status")))
        val srcArr = o.optJSONArray("defaultSources") ?: JSONArray()
        val defaultSources = (0 until srcArr.length()).mapNotNull { i ->
            srcArr.optJSONObject(i)?.let { SourceConfig.fromJson(it) }
        }
        val liveArr = o.optJSONArray("defaultLiveSources") ?: JSONArray()
        val defaultLive = (0 until liveArr.length()).mapNotNull { i ->
            when (val v = liveArr.opt(i)) {
                is String -> v.ifEmpty { null }
                is JSONObject -> v.optString("url", "").ifEmpty { null }
                else -> null
            }
        }
        // 订阅地址有两种下发形状：["https://..."] 和 [{"url":"https://..."}]，
        // 只认字符串会把后者整段吞掉（服务端配了订阅、客户端却当没配）
        val subsArr = o.optJSONArray("defaultSubscriptions") ?: JSONArray()
        val defaultSubs = (0 until subsArr.length()).mapNotNull { i ->
            when (val v = subsArr.opt(i)) {
                is String -> v.ifEmpty { null }
                is JSONObject -> v.optString("url", "").ifEmpty { null }
                else -> null
            }
        }
        return AppStatus(
            passwordRequired = o.optBoolean("passwordRequired", false),
            verified = o.optBoolean("verified", false),
            version = o.optString("version", "?"),
            defaultSources = defaultSources,
            defaultLiveSources = defaultLive,
            defaultSubscriptions = defaultSubs,
        )
    }

    /** 登录成功后不仅看 success，还要复查 status.verified —— 会话没生效要明确报出来。 */
    fun login(password: String): AppStatus {
        val conn = open("/api/auth").apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        val body = JSONObject().put("password", password).toString()
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val text = readBody(conn)
        val ok = JSONObject(text).optBoolean("success", false)
        if (!ok) throw HttpError(401, text)
        return status()
    }

    fun search(keyword: String, sources: List<SourceConfig>): SearchResult {
        val payload = JSONObject().apply {
            put("wd", keyword)
            put("sources", JSONArray().apply { sources.forEach { put(it.toJson()) } })
            put("filterAdult", true)
        }
        val conn = open("/api/search").apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val root = JSONObject(readBody(conn))
        val list = root.optJSONArray("list") ?: JSONArray()
        val items = (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            SearchItem(
                sourceName = o.optString("sourceName", ""),
                vodId = o.optString("vodId", ""),
                name = o.optString("name", ""),
                pic = o.optString("pic", ""),
                typeName = o.optString("typeName", ""),
                year = o.optString("year", ""),
                remarks = o.optString("remarks", ""),
                sourceUrl = o.optString("sourceUrl", ""),
            )
        }
        // 公共采集站经常挂，把「几个源无响应」透出来，否则用户只会觉得「结果怎么这么少」
        val failures = root.optJSONArray("failures")?.length() ?: 0
        return SearchResult(items, failures)
    }

    fun detail(vodId: String, source: SourceConfig): Detail {
        val sourceJson = source.toJson().toString()
        val path = "/api/detail?id=" + enc(vodId) + "&source=" + enc(sourceJson)
        val root = JSONObject(readBody(open(path)))
        if (root.has("error")) throw IllegalStateException(root.optString("error"))
        val eps = root.optJSONArray("episodes") ?: JSONArray()
        val urls = ArrayList<String>(eps.length())
        for (i in 0 until eps.length()) {
            val v = eps.optString(i, "")
            if (v.isNotEmpty()) urls.add(v)
        }
        val vi = root.optJSONObject("videoInfo") ?: JSONObject()
        val info = VideoInfo(
            title = vi.optString("title", ""),
            cover = vi.optString("cover", ""),
            desc = vi.optString("desc", ""),
            remarks = vi.optString("remarks", ""),
            year = vi.optString("year", ""),
            area = vi.optString("area", ""),
            actor = vi.optString("actor", ""),
        )
        return Detail(urls, info)
    }

    /* ------------------------------------------------------------ 封面刮削 */

    /**
     * 刮削源：用户给了 6 个采集站，这里只用「认片名参数」的那 4 个。
     *
     * api.wujinapi.com / api.zuidapi.com 实测忽略 wd 参数（传什么都回全库最新 20 条，
     * total 十万+），塞进竞速只会白发请求、还可能贴错封面，所以不参与刮削，只当普通片源用。
     */
    private val coverSources = listOf(
        "https://caiji.dyttzyapi.com",
        "https://cj.rycjapi.com",
        "https://api.ukuapi88.com",
        "https://cj.lziapi.com",
    )

    /** 上次跑赢的源：下次先问它，命中率高的源往往也稳定地快 */
    @Volatile
    private var fastCoverHost: String = ""

    /** 片名 → 封面，进程内缓存，翻页/重建首页不必再刮一遍 */
    private val coverHits = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 封面竞速：同时问豆瓣（走服务端代理）和几个采集站，**谁先给出对得上片名的封面就用谁**。
     * 总预算 3.5 秒，全部失败返回 null（调用方渲染占位图），绝不串行等一圈。
     */
    fun raceCover(title: String, timeoutMs: Long = 3500): String? {
        val wanted = title.trim()
        if (wanted.isEmpty()) return null
        val key = normTitle(wanted)
        coverHits[key]?.let { return it }

        val ordered = coverSources.sortedByDescending { it == fastCoverHost }
        val viaServer = baseUrl.isNotEmpty()
        val total = ordered.size + if (viaServer) 1 else 0
        val pool = java.util.concurrent.Executors.newFixedThreadPool(total)
        val done = java.util.concurrent.ExecutorCompletionService<Pair<String, String>>(pool)
        for (base in ordered) {
            done.submit(java.util.concurrent.Callable {
                base to cmsCover(base, wanted)
            })
        }
        // 豆瓣直连在电视/盒子上常被墙，必须绕服务端代理；没配服务器就少一路
        if (viaServer) {
            done.submit(java.util.concurrent.Callable { "" to doubanCover(wanted) })
        }
        return try {
            val deadline = System.currentTimeMillis() + timeoutMs
            repeat(total) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                val f = done.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return null
                val pair = runCatching { f.get() }.getOrNull() ?: return@repeat
                val cover = pair.second
                if (cover.isNotBlank()) {
                    if (pair.first.isNotEmpty()) fastCoverHost = pair.first
                    coverHits[key] = cover
                    return cover
                }
            }
            null
        } catch (e: Exception) {
            null
        } finally {
            pool.shutdownNow()
        }
    }

    /** 单源刮削：Apple CMS 的按片名搜索，只认片名对得上的那条（防止贴到隔壁剧的封面） */
    private fun cmsCover(base: String, title: String): String {
        val text = fetchTextFast(
            base.trimEnd('/') + "/api.php/provide/vod/?ac=detail&wd=" + enc(title),
        )
        val arr = JSONObject(text).optJSONArray("list") ?: return ""
        for (i in 0 until minOf(arr.length(), 8)) {
            val o = arr.optJSONObject(i) ?: continue
            val pic = o.optString("vod_pic", "").ifEmpty { o.optString("pic", "") }
            if (!pic.startsWith("http")) continue
            if (titleMatch(o.optString("vod_name", ""), title)) return pic
        }
        return ""
    }

    /** 豆瓣 suggest（服务端代理代取），优先同名片名 */
    private fun doubanCover(title: String): String {
        if (baseUrl.isEmpty()) return ""
        return runCatching {
            val suggest = "https://movie.douban.com/j/subject_suggest?q=" + enc(title.trim())
            val arr = JSONArray(fetchText(proxyUrl(suggest)))
            var best = ""
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val img = o.optString("img", "")
                if (img.isEmpty()) continue
                if (titleMatch(o.optString("title", ""), title)) return@runCatching img
                if (best.isEmpty()) best = img
            }
            best
        }.getOrDefault("")
    }

    /** 片名比对：去空格标点后相同，或一方是另一方的前缀（「熊出没」↔「熊出没之神奇宝物2」） */
    private fun titleMatch(a: String, b: String): Boolean {
        val x = normTitle(a)
        val y = normTitle(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x == y || x.startsWith(y) || y.startsWith(x)
    }

    private fun normTitle(s: String): String =
        s.lowercase().replace(Regex("""[\s:：·・,，.。!！?？\-—_()（）\[\]【】]"""), "")

    /**
     * 批量补封面：只补空封面的条目，6 路并行、每条自己再并发竞速。
     * 原来是一路串行查豆瓣 suggest，48 条海报要等十几秒，这就是「刮削慢」的根。
     */
    fun enrichDoubanCovers(items: List<DoubanItem>): List<DoubanItem> {
        if (items.isEmpty() || items.none { it.cover.isBlank() }) return items
        // 缺封面的多（服务器整体没图）时把单条预算压到 1.5 秒：
        // 48 条 × 6 路并行，3.5 秒会拖成半分钟，首屏等不起。
        val blanks = items.count { it.cover.isBlank() }
        val budget = if (blanks > 12) 1500L else 3500L
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        return try {
            val tasks = items.map { item ->
                java.util.concurrent.Callable {
                    if (item.cover.isNotBlank()) item
                    else item.copy(cover = raceCover(item.title, budget).orEmpty())
                }
            }
            pool.invokeAll(tasks).map { it.get() }
        } catch (e: Exception) {
            items
        } finally {
            pool.shutdownNow()
        }
    }

    /** 兼容旧调用点：单条封面也走竞速 */
    fun suggestCover(title: String): String? = raceCover(title)

    /**
     * 把采集站给的「播放页地址」还原成真正的 m3u8。
     * 很多源（如 ffzy）的 episodes 是 HTML 分享页，页内才有真实流地址：
     *   <script> const url = "/20250420/49523_xxx/index.m3u8?sign=..."; </script>
     * 已经是 m3u8 的直接返回。
     */
    fun resolvePlayUrl(url: String): String {
        if (url.isEmpty()) return url
        val lower = url.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) return url
        return runCatching {
            val html = fetchTextShort(url)
            // 优先取页面脚本里声明的 url，其次任意 m3u8 链接
            val m = Regex("""const\s+url\s*=\s*["']([^"']+)["']""").find(html)
                ?: Regex("""["']([^"']*\.m3u8[^"']*)["']""").find(html)
            val raw = m?.groupValues?.get(1)?.trim().orEmpty()
            if (raw.isEmpty()) return url
            if (raw.startsWith("http")) raw else {
                // 相对路径 → 补上分享页的协议和域名
                val base = java.net.URL(url)
                val port = if (base.port > 0) ":${base.port}" else ""
                "${base.protocol}://${base.host}$port" + if (raw.startsWith("/")) raw else "/$raw"
            }
        }.getOrDefault(url)
    }

    /**
     * 无服务器时的本地详情：直连采集站 ac=detail，解析 vod_play_url。
     * Apple CMS 的集地址形如「第1集$http://...m3u8#第2集$http://...m3u8」，
     * 多播放源用 $$$ 分隔，这里取第一个源的集列表。
     */
    fun localDetail(vodId: String, source: SourceConfig): Detail {
        val base = source.url.substringBefore('?')
        val idEnc = java.net.URLEncoder.encode(vodId, "UTF-8")
        // 苹果CMS 系多数认 ids=，但 NAS 上的爱奇艺网关只认单数 id=，两种都试，取第一个有结果的
        var arr = JSONArray()
        for (key in listOf("ids", "id")) {
            val root = runCatching { JSONObject(fetchText("$base?ac=detail&$key=$idEnc")) }.getOrNull() ?: continue
            val list = root.optJSONArray("list")
            if (list != null && list.length() > 0) {
                arr = list
                break
            }
        }
        val o = arr.optJSONObject(0) ?: JSONObject()
        val playUrl = o.optString("vod_play_url", "")
        val episodes = playUrl.split("\$\$\$").firstOrNull().orEmpty()
            .split('#').map { it.substringAfterLast('$') }.filter { it.startsWith("http") }
        val vi = VideoInfo(
            title = o.optString("vod_name", ""),
            cover = o.optString("vod_pic", ""),
            desc = o.optString("vod_content", ""),
            remarks = o.optString("vod_remarks", ""),
            year = o.optString("vod_year", ""),
            area = o.optString("vod_area", ""),
            actor = o.optString("vod_actor", ""),
        )
        return Detail(episodes, vi)
    }

    /**
     * 无服务器时的本地搜索：逐片源直连 Apple CMS 的 search 接口。
     * 返回 SearchItem 列表，供结果页复用。sourceUrl 记下片源 api 地址，供详情用。
     */
    fun localSearch(
        keyword: String,
        sources: List<SourceConfig>,
        priorityUrls: Set<String> = emptySet(),
    ): SearchResult {
        val enabled = sources.filter { it.enabled }
        // 第一选择的源（比如 NAS 上的爱奇艺）先单独查：有结果就直接用，没有再查其余源
        val primary = enabled.filter { it.url in priorityUrls }
        if (primary.isNotEmpty()) {
            val r = searchGroup(keyword, primary)
            if (r.items.isNotEmpty()) return r
        }
        return searchGroup(keyword, enabled.filterNot { it.url in priorityUrls }.take(4))
    }

    /**
     * 自动换源用：并发查全部启用源，不因为某个源先出结果就提前返回，限时收集尽可能多的候选。
     * 和 localSearch 的区别：这里要的是「同片在所有源上的条目」，用来按顺序自动切换，
     * 所以宁可多等一小会儿也要把其它源收进来；总耗时严格卡在 timeoutMs 内。
     */
    fun searchAll(
        keyword: String,
        sources: List<SourceConfig>,
        timeoutMs: Long = 3_500,
    ): SearchResult {
        val enabled = sources.filter { it.enabled }
        if (enabled.isEmpty()) return SearchResult(emptyList(), 0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(enabled.size.coerceAtMost(16))
        return try {
            val futures = enabled.map { src ->
                pool.submit(java.util.concurrent.Callable { searchOne(keyword, src) })
            }
            val consumed = BooleanArray(futures.size)
            val deadline = System.currentTimeMillis() + timeoutMs
            var failures = 0
            val collected = ArrayList<SearchItem>()
            while (System.currentTimeMillis() < deadline) {
                var pending = 0
                for (i in futures.indices) {
                    val f = futures[i]
                    if (f.isDone && !f.isCancelled) {
                        if (!consumed[i]) {
                            consumed[i] = true
                            val r = runCatching { f.get() }.getOrNull()
                            if (r == null) {
                                failures++
                            } else {
                                r.filter { it.name.contains(keyword) || keyword.contains(it.name) }
                                    .forEach { item ->
                                        if (collected.none { e -> e.vodId == item.vodId && e.sourceUrl == item.sourceUrl }) {
                                            collected.add(item)
                                        }
                                    }
                            }
                        }
                    } else {
                        pending++
                    }
                }
                if (pending == 0) break
                Thread.sleep(50)
            }
            failures += futures.indices.count { !consumed[it] }
            SearchResult(collected, failures)
        } catch (e: Exception) {
            SearchResult(emptyList(), enabled.size)
        } finally {
            pool.shutdownNow()
        }
    }

    /** 并发查一组源，谁先出结果用谁 */
    private fun searchGroup(keyword: String, candidates: List<SourceConfig>): SearchResult {
        if (candidates.isEmpty()) return SearchResult(emptyList(), 0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(candidates.size)
        return try {
            val futures = candidates.map { src ->
                pool.submit(java.util.concurrent.Callable { searchOne(keyword, src) })
            }
            val deadline = System.currentTimeMillis() + 6_000
            var failures = 0
            val collected = ArrayList<SearchItem>()
            while (System.currentTimeMillis() < deadline) {
                var pending = 0
                for (f in futures) {
                    if (f.isDone && !f.isCancelled) {
                        val r = runCatching { f.get() }.getOrNull()
                        if (r == null) {
                            failures++
                        } else {
                            r.filter { it.name.contains(keyword) || keyword.contains(it.name) }
                                .forEach { if (collected.none { e -> e.vodId == it.vodId && e.sourceUrl == it.sourceUrl }) collected.add(it) }
                        }
                    } else {
                        pending++
                    }
                }
                // 已经拿到「剧集动画」或「完全同名」就不必再等剩下的源
                if (collected.any { it.name.trim() == keyword.trim() } ||
                    collected.any {
                        Regex("集|完结|连载").containsMatchIn(it.remarks) ||
                            Regex("第.{1,3}季|全\\d+集|TV版|动画").containsMatchIn(it.name)
                    }
                ) {
                    return SearchResult(collected, failures)
                }
                if (pending == 0) break
                Thread.sleep(60)
            }
            SearchResult(collected, failures)
        } catch (e: Exception) {
            SearchResult(emptyList(), candidates.size)
        } finally {
            pool.shutdownNow()
        }
    }

    /** 搜单个源，返回命中的条目（失败返回空表） */
    private fun searchOne(keyword: String, src: SourceConfig): List<SearchItem> {
        val base = src.url.substringBefore('?')
        val text = fetchTextFast(
            "$base?ac=vod-search&wd=" + java.net.URLEncoder.encode(keyword, "UTF-8"),
        )
        val root = JSONObject(text)
        val arr = root.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<SearchItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("vod_name", "").ifEmpty { o.optString("name", "") }
            if (name.isEmpty()) continue
            out.add(SearchItem(
                sourceName = src.name,
                vodId = o.optString("vod_id", o.optString("id", "")),
                name = name,
                pic = o.optString("vod_pic", "").ifEmpty { o.optString("pic", "") },
                typeName = o.optString("vod_class", o.optString("type_name", "")),
                year = o.optString("vod_year", o.optString("year", "")),
                remarks = o.optString("vod_remarks", o.optString("remarks", "")),
                sourceUrl = src.url,
            ))
        }
        return out
    }

    /** 极短超时（3s）：只用于「点了就要播」这条快路径 */
    private fun fetchTextFast(url: String): String {
        val conn = URL(TunnelManager.rewriteViaTunnel(url)).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode !in 200..299) throw HttpError(conn.responseCode, "")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 无服务器时的本地推荐：直接从采集站 API 拉最新影片当海报墙。
     * Apple CMS 的 /api.php/provide/vod?ac=list 返回 {list:[{vod_name,vod_pic,...}]}。
     * 逐个片源尝试，凑够一页就返回；封面缺失时用片名占位（海报渲染有兜底）。
     */
    fun localRecommend(sources: List<SourceConfig>, page: Int, pageSize: Int): List<DoubanItem> {
        val out = LinkedHashMap<String, DoubanItem>()
        // 只试前几个可用源：31 个源逐个请求（每个 8s 超时）会让首页转圈好几分钟。
        // 这些采集站的 ac=list 大多返回同一批热门片，取前 4 个源足够凑满一屏。
        val candidates = sources.filter { it.enabled }.take(4)
        for (src in candidates) {
            if (out.size >= pageSize) break
            val base = src.url.substringBefore('?')
            runCatching {
                val text = fetchTextShort("$base?ac=list&pg=$page&limit=$pageSize")
                val root = JSONObject(text)
                val arr = root.optJSONArray("list") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("vod_name", "").ifEmpty { o.optString("name", "") }
                    if (name.isEmpty() || name == "正在加载中...") continue
                    val pic = o.optString("vod_pic", "").ifEmpty { o.optString("pic", "") }
                    out.putIfAbsent(name, DoubanItem(name, pic, ""))
                    if (out.size >= pageSize) break
                }
            }
        }
        return out.values.toList()
    }

    /** 本地推荐专用：更短的超时，避免首页久等 */
    private fun fetchTextShort(url: String): String {
        val conn = URL(TunnelManager.rewriteViaTunnel(url)).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode !in 200..299) throw HttpError(conn.responseCode, "")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** 首页推荐。字段名在服务端可能是 list/subjects、cover/pic/img，这里做容错。 */
    fun douban(type: String, tag: String, pageStart: Int, pageSize: Int): List<DoubanItem> {
        val path = "/api/douban?type=" + enc(type) + "&tag=" + enc(tag) +
            "&pageStart=" + pageStart + "&pageSize=" + pageSize
        val root = JSONObject(readBody(open(path)))
        // 实测返回 {"items":[{id,title,cover,rating,isTv}]}；list/subjects 仅作兼容
        val arr = root.optJSONArray("items")
            ?: root.optJSONArray("list")
            ?: root.optJSONArray("subjects")
            ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DoubanItem(
                title = o.optString("title", o.optString("name", "")),
                cover = o.optString("cover", o.optString("pic", o.optString("img", ""))),
                rating = o.optString("rating", o.optString("rate", "")),
            )
        }
    }

    /**
     * 无服务器时直接用 App 自身解析订阅地址：拉原文 → 本地解析出片源 + 直播源。
     * 这样「服务器可选」之后，添加订阅源仍然完全可用（不依赖 LibreTV 的 /api/source-list）。
     * 解析失败会抛异常，交给调用方提示。
     */
    fun fetchSubscriptionDirect(
        url: String,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 15000,
    ): Pair<List<SourceConfig>, List<LiveSource>> {
        val text = fetchText(url, connectTimeoutMs, readTimeoutMs)
        if (text.isBlank()) throw IllegalStateException("订阅地址返回空内容")
        return parseSourceList(text) to parseLiveSources(text)
    }

    /**
     * App 直连拉取文本。**不经过服务器**，所以不受服务端防 SSRF 校验限制，
     * 可以用内网地址（例如把 sources.json 放在 NAS 的共享目录/静态服务上）。
     * 用它来导入自己维护的源列表，就不必把源写死进 docker 环境变量。
     */
    fun fetchText(url: String, connectTimeoutMs: Int = 8000, readTimeoutMs: Int = 15000): String {
        val conn = URL(TunnelManager.rewriteViaTunnel(url)).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = true
            if (conn.responseCode !in 200..299) throw HttpError(conn.responseCode, "")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** 图片走站点代理：豆瓣封面有防盗链，直连 403；顺带复用会话 Cookie。 */
    fun imageUrl(picUrl: String): String = baseUrl + "/api/proxy?url=" + enc(picUrl)

    fun imageBytes(picUrl: String): ByteArray? {
        val conn = URL(imageUrl(picUrl)).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            cookie?.let { conn.setRequestProperty("Cookie", it) }
            if (conn.responseCode !in 200..299) null else conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 从订阅地址导入。注意：LibreTV 有防 SSRF 校验，**内网地址会被 403 拒绝**
     * （"目标地址不在允许范围内（仅支持公网 http/https）"），所以放在自己 NAS/电脑上的
     * sources.json 不能用这条路径。局域网文件请走 [parseSourceList] 本地解析。
     */
    /** 测试单个采集站（服务端代发请求，避免跨域/UA 问题）。返回 (是否可用, 结果数或状态码) */
    fun testSource(url: String): Pair<Boolean, Int> {
        val payload = JSONObject().put("url", url)
        val conn = open("/api/source/test").apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val o = JSONObject(readBody(conn))
        return o.optBoolean("ok", false) to o.optInt("count", o.optInt("status", 0))
    }

    fun importSourceList(subscriptionUrl: String): List<SourceConfig> =
        parseSourceList(readBody(open("/api/source-list?url=" + enc(subscriptionUrl))))

    /**
     * 订阅里可能同时带片源和直播源：LibreTV 订阅 JSON 的 liveSources、网页版导出的
     * liveSubscriptions / liveSelectedUrls 都是这个意思。一次请求把两者都取回来，
     * 免得「同步完片源有了、直播页还是空的」。
     */
    fun importSubscription(url: String): Pair<List<SourceConfig>, List<LiveSource>> {
        val text = readBody(open("/api/source-list?url=" + enc(url)))
        return parseSourceList(text) to parseLiveSources(text)
    }

    /**
     * 从一份订阅/导出 JSON 里抠出直播源（名字 + 地址）。
     * 订阅里的 liveSources 每条都带 name，丢掉名字界面上就只剩一长串链接。
     */
    fun parseLiveSources(text: String): List<LiveSource> {
        val out = LinkedHashMap<String, LiveSource>()
        runCatching {
            val root = JSONObject(text)
            for (key in listOf("liveSources", "liveSubscriptions", "lives")) {
                val arr = root.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    when (val v = arr.opt(i)) {
                        is String -> if (v.isNotEmpty()) out.putIfAbsent(v, LiveSource("", v))
                        is JSONObject -> {
                            val u = v.optString("url", "")
                            if (u.isNotEmpty()) out.putIfAbsent(u, LiveSource(v.optString("name", ""), u))
                        }
                    }
                }
            }
        }
        // 网页版导出的 liveSelectedUrls 只有地址
        parseLiveFromExport(text).forEach { out.putIfAbsent(it, LiveSource("", it)) }
        return out.values.toList()
    }

    /** 只要地址的旧接口 */
    fun parseLiveUrls(text: String): List<String> = parseLiveSources(text).map { it.url }

    /** 探测一个流是否还能播：能拿到响应头就算活（HLS 的 .m3u8 一般 200/206） */
    fun probe(url: String, timeoutMs: Int = 4000): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Range", "bytes=0-2047")
            conn.setRequestProperty("User-Agent", "DpadTV-Android")
            conn.responseCode in 200..399
        } catch (e: Exception) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 本地解析。兼容三种格式：网页版导出（LibreTV-Settings）、LibreTV-SourceList、TVBOX 配置。 */
    fun parseSourceList(text: String): List<SourceConfig> {
        exportSources(text)?.let { return it }
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            try {
                JSONObject().put("sources", JSONArray(text))
            } catch (e2: Exception) {
                return emptyList()
            }
        }
        val arr = root.optJSONArray("sources") ?: root.optJSONArray("sites") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            // TVBOX 的 sites 用 api 字段，且可能是 Spider（跳过）
            if (o.has("api") && o.optString("type", "") !in listOf("1", "0", "")) return@mapNotNull null
            if (o.has("api")) {
                SourceConfig.fromJson(
                    JSONObject().put("name", o.optString("name", o.optString("key", "")))
                        .put("url", o.optString("api", ""))
                        .put("isAdult", false),
                )
            } else {
                SourceConfig.fromJson(o)
            }
        }
    }

    /**
     * 网页版「设置 → 导出」生成的文件（LibreTV-Settings_*.json）：
     *   { data: { "libretv-settings": "<JSON 字符串>", viewingHistory: "<JSON 字符串>" } }
     * 内层是 zustand 的持久化结构，真正的片源在 state.customAPIs，
     * 启用与顺序在 state.selectedKeys（值对应 customAPIs 的 key，如 custom_1）。
     */
    private fun exportState(text: String): JSONObject? {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            return null
        }
        val data = root.optJSONObject("data") ?: return null
        val inner = data.optString("libretv-settings", "")
        if (inner.isEmpty()) return null
        return try {
            JSONObject(inner).optJSONObject("state") ?: return null
        } catch (e: Exception) {
            null
        }
    }

    private fun exportSources(text: String): List<SourceConfig>? {
        val state = exportState(text) ?: return null
        val apis = state.optJSONArray("customAPIs") ?: return emptyList()
        val byKey = LinkedHashMap<String, SourceConfig>()
        for (i in 0 until apis.length()) {
            val o = apis.optJSONObject(i) ?: continue
            val sc = SourceConfig.fromJson(o) ?: continue
            byKey[o.optString("key", sc.url)] = sc
        }
        val selected = state.optJSONArray("selectedKeys")
        if (selected == null || selected.length() == 0) return byKey.values.toList()
        val ordered = (0 until selected.length()).mapNotNull { byKey[selected.optString(it, "")] }
        // selectedKeys 里一个都对不上时，退回全部（宁多勿少，用户可在 App 里删）
        return if (ordered.isEmpty()) byKey.values.toList() else ordered
    }

    /** 同一份导出文件里的直播源（M3U 订阅地址）。 */
    fun parseLiveFromExport(text: String): List<String> {
        val state = exportState(text) ?: return emptyList()
        val out = LinkedHashSet<String>()
        val subs = state.optJSONArray("liveSubscriptions")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val o = subs.optJSONObject(i)
                val u = if (o != null) o.optString("url", "") else subs.optString(i, "")
                if (u.isNotEmpty()) out.add(u)
            }
        }
        val sel = state.optJSONArray("liveSelectedUrls")
        if (sel != null) {
            for (i in 0 until sel.length()) {
                val u = sel.optString(i, "")
                if (u.isNotEmpty()) out.add(u)
            }
        }
        return out.toList()
    }

    /** 直播频道。实测返回 {"channels":[{id,name,url,logo,group,tvgId}], "groups":[…]}[。 */
    fun liveChannels(m3uUrl: String): List<Channel> {
        val root = JSONObject(readBody(open("/api/live/playlist?url=" + enc(m3uUrl))))
        val arr = root.optJSONArray("channels") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url", "")
            if (url.isEmpty()) {
                null
            } else {
                Channel(
                    name = o.optString("name", ""),
                    url = url,
                    group = o.optString("group", "其他"),
                    logo = o.optString("logo", ""),
                )
            }
        }
    }

    /** 当前会话 cookie，直播走代理时播放器要带上 */
    val sessionCookie: String get() = cookie.orEmpty()

    /**
     * 把任意地址包成服务端代理地址。直播必须走这条：
     * 网页版之所以能看地方台，就是所有分片都由服务端代取（返回的播放列表里分片地址
     * 已经被改写成 /api/proxy?url=...），App 直连这些台会被地区限制或直接断开。
     */
    fun proxyUrl(url: String): String = "$baseUrl/api/proxy?url=" + enc(url)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
