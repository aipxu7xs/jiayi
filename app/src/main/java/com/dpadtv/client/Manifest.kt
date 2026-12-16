package com.dpadtv.client

import org.json.JSONObject

/**
 * 加一清单（jiayi.json，schema 1）：一个链接下发片源、首页置顶、品牌图、家长默认值和应用更新。
 *
 * 解析全程字段级容错：任何一段或任何一个字段坏了只丢那一段/那一条，
 * 绝不能让整份清单作废；未知字段一律忽略，所以服务端可以随时加字段而不影响老版本。
 * 规范见 docs/manifest-spec.md。
 */

data class ManifestApp(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val sha256: String,
    val force: Boolean,
    val minVersionCode: Int,
    val changelog: String,
)

data class ManifestSource(
    val name: String,
    val url: String,
    val detail: String,
    val isAdult: Boolean,
    val enabled: Boolean,
)

data class ManifestPinned(
    val title: String,
    val cover: String,
    /** 搜索关键词，缺省用 title */
    val keyword: String,
    /** 16:9 横版大图，缺省用 cover 裁切 */
    val hero: String,
)

data class ManifestRecommend(
    val type: String,
    val tag: String,
    val pageSize: Int,
)

data class ManifestHome(
    val recommend: ManifestRecommend?,
    val pinned: List<ManifestPinned>,
)

data class ManifestBranding(
    val splash: String,
    val avatar: String,
)

/** null = 清单没给这一项，客户端保留本地值 */
data class ManifestQuiz(
    val enabled: Boolean?,
    val firstMs: Int?,
    val everyMs: Int?,
    val autoMs: Int?,
)

data class ManifestParental(
    val dailyLimitMinutes: Int?,
    val cacheLimitMb: Int?,
    val quiz: ManifestQuiz?,
)

data class Manifest(
    val schema: Int,
    val updatedAt: String,
    val app: ManifestApp?,
    val sources: List<ManifestSource>,
    val sourcesUrl: String,
    val home: ManifestHome?,
    val branding: ManifestBranding?,
    val parental: ManifestParental?,
    val notice: String,
)

object ManifestParser {

    /** 本版本支持的清单格式；高于它的清单仍然按已知字段解析 */
    const val SUPPORTED_SCHEMA = 1

    /** 解析失败返回 null（调用方保留 last-good 缓存，不清空本地数据） */
    fun parse(text: String): Manifest? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return Manifest(
            schema = root.optInt("schema", 0),
            updatedAt = root.optString("updatedAt", ""),
            app = parseApp(root.optJSONObject("app")),
            sources = parseSources(root.optJSONArray("sources")),
            sourcesUrl = root.optString("sourcesUrl", ""),
            home = parseHome(root.optJSONObject("home")),
            branding = root.optJSONObject("branding")?.let { o ->
                ManifestBranding(
                    splash = o.optString("splash", ""),
                    avatar = o.optString("avatar", ""),
                )
            },
            parental = parseParental(root.optJSONObject("parental")),
            notice = root.optString("notice", ""),
        )
    }

    /**
     * 多地址合并：靠前的（第一选择）有数据的字段优先，缺的字段逐项回退到后面的。
     * 比如 NAS 清单只写了 sources，其余置顶/更新/家长控制仍然沿用线上清单。
     */
    fun merge(primary: Manifest, fallback: Manifest): Manifest = Manifest(
        schema = maxOf(primary.schema, fallback.schema),
        updatedAt = primary.updatedAt.ifBlank { fallback.updatedAt },
        app = primary.app ?: fallback.app,
        sources = primary.sources.ifEmpty { fallback.sources },
        sourcesUrl = primary.sourcesUrl.ifBlank { fallback.sourcesUrl },
        home = mergeHome(primary.home, fallback.home),
        branding = mergeBranding(primary.branding, fallback.branding),
        parental = mergeParental(primary.parental, fallback.parental),
        notice = primary.notice.ifBlank { fallback.notice },
    )

    /** 按地址顺序依次合并；空表返回 null */
    fun mergeAll(list: List<Manifest>): Manifest? = list.reduceOrNull { acc, m -> merge(acc, m) }

    private fun mergeHome(a: ManifestHome?, b: ManifestHome?): ManifestHome? {
        if (a == null) return b
        if (b == null) return a
        return ManifestHome(
            recommend = a.recommend ?: b.recommend,
            pinned = a.pinned.ifEmpty { b.pinned },
        )
    }

    private fun mergeBranding(a: ManifestBranding?, b: ManifestBranding?): ManifestBranding? {
        if (a == null) return b
        if (b == null) return a
        return ManifestBranding(
            splash = a.splash.ifBlank { b.splash },
            avatar = a.avatar.ifBlank { b.avatar },
        )
    }

    private fun mergeParental(a: ManifestParental?, b: ManifestParental?): ManifestParental? {
        if (a == null) return b
        if (b == null) return a
        return ManifestParental(
            dailyLimitMinutes = a.dailyLimitMinutes ?: b.dailyLimitMinutes,
            cacheLimitMb = a.cacheLimitMb ?: b.cacheLimitMb,
            quiz = mergeQuiz(a.quiz, b.quiz),
        )
    }

    private fun mergeQuiz(a: ManifestQuiz?, b: ManifestQuiz?): ManifestQuiz? {
        if (a == null) return b
        if (b == null) return a
        return ManifestQuiz(
            enabled = a.enabled ?: b.enabled,
            firstMs = a.firstMs ?: b.firstMs,
            everyMs = a.everyMs ?: b.everyMs,
            autoMs = a.autoMs ?: b.autoMs,
        )
    }

    private fun parseApp(o: JSONObject?): ManifestApp? {
        if (o == null) return null
        val url = o.optString("url", "")
        val code = o.optInt("versionCode", 0)
        // 没有下载地址或版本号的更新段等于没写
        if (url.isBlank() || code <= 0) return null
        return ManifestApp(
            versionCode = code,
            versionName = o.optString("versionName", ""),
            url = url,
            sha256 = o.optString("sha256", ""),
            force = o.optBoolean("force", false),
            minVersionCode = o.optInt("minVersionCode", 0),
            changelog = o.optString("changelog", ""),
        )
    }

    private fun parseSources(arr: org.json.JSONArray?): List<ManifestSource> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, ManifestSource>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url", "")
            if (url.isBlank()) continue
            out[url] = ManifestSource(
                name = o.optString("name", url.substringAfter("//").substringBefore('/')),
                url = url,
                detail = o.optString("detail", ""),
                isAdult = o.optBoolean("isAdult", false),
                enabled = o.optBoolean("enabled", true),
            )
        }
        return out.values.toList()
    }

    private fun parseHome(o: JSONObject?): ManifestHome? {
        if (o == null) return null
        val rec = o.optJSONObject("recommend")?.let { r ->
            ManifestRecommend(
                type = r.optString("type", "anime"),
                tag = r.optString("tag", "动漫"),
                pageSize = r.optInt("pageSize", 48).coerceIn(12, 100),
            )
        }
        val pinnedArr = o.optJSONArray("pinned")
        val pinned = ArrayList<ManifestPinned>()
        if (pinnedArr != null) {
            for (i in 0 until pinnedArr.length()) {
                val p = pinnedArr.optJSONObject(i) ?: continue
                val title = p.optString("title", "")
                val cover = p.optString("cover", "")
                // 缺 title 或 cover 的条目直接丢弃，不影响其它条目
                if (title.isBlank() || cover.isBlank()) continue
                pinned.add(
                    ManifestPinned(
                        title = title,
                        cover = cover,
                        keyword = p.optString("keyword", "").ifBlank { title },
                        hero = p.optString("hero", ""),
                    ),
                )
            }
        }
        return ManifestHome(recommend = rec, pinned = pinned)
    }

    private fun parseParental(o: JSONObject?): ManifestParental? {
        if (o == null) return null
        val quiz = o.optJSONObject("quiz")?.let { q ->
            ManifestQuiz(
                enabled = if (q.has("enabled")) q.optBoolean("enabled", true) else null,
                firstMs = optIntOrNull(q, "firstMs", 30_000, 600_000),
                everyMs = optIntOrNull(q, "everyMs", 120_000, 3_600_000),
                autoMs = optIntOrNull(q, "autoMs", 3_000, 15_000),
            )
        }
        return ManifestParental(
            dailyLimitMinutes = optIntOrNull(o, "dailyLimitMinutes", 0, 600),
            cacheLimitMb = optIntOrNull(o, "cacheLimitMb", 1, 4096)
                ?.takeIf { it in PlaybackCache.LIMIT_OPTIONS_MB },
            quiz = quiz,
        )
    }

    private fun optIntOrNull(o: JSONObject, key: String, min: Int, max: Int): Int? {
        if (!o.has(key)) return null
        val v = o.optInt(key, Int.MIN_VALUE)
        if (v == Int.MIN_VALUE) return null
        return v.coerceIn(min, max)
    }
}

/** 清单拉取：带 ETag 的条件请求，304 直接当成功（不消耗流量） */
object ManifestLoader {

    data class Result(val notModified: Boolean, val body: String, val etag: String)

    /** 失败返回 null，调用方保留 last-good 缓存。局域网地址用短超时，不在家时不用白等 */
    fun fetch(url: String, etag: String, connectTimeoutMs: Int = 8_000, readTimeoutMs: Int = 15_000): Result? {
        // 指向 NAS 端口的地址在隧道就绪时改走本地端口（ETag 缓存键仍按原始 url 记）
        val conn = (java.net.URL(TunnelManager.rewriteViaTunnel(url)).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "jiayi-tv")
            if (etag.isNotBlank()) setRequestProperty("If-None-Match", etag)
        }
        return try {
            when (val code = conn.responseCode) {
                304 -> Result(true, "", etag)
                in 200..299 -> Result(
                    false,
                    conn.inputStream.bufferedReader().readText(),
                    conn.getHeaderField("ETag") ?: "",
                )
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** 下载图片到本地文件（先写临时文件再改名，避免半张图被当成有效文件） */
    fun download(url: String, dest: java.io.File): Boolean {
        val tmp = java.io.File(dest.parentFile, dest.name + ".part")
        return try {
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 20_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "jiayi-tv")
            }
            conn.inputStream.use { input ->
                java.io.FileOutputStream(tmp).use { out -> input.copyTo(out) }
            }
            conn.disconnect()
            if (tmp.length() < 1024) { tmp.delete(); return false }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }
}
