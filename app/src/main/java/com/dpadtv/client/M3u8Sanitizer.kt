package com.dpadtv.client

import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.security.MessageDigest

/**
 * 剔除采集站注入的赌博广告分片。
 *
 * 实测（量子源 m3u8）：采集站把广告拼进播放列表，形如
 *
 *   #EXTINF:3.28,
 *   111decc346a000074.ts            <- 正片（相对路径）
 *   # ppvod-ad-injected v1           <- 注入标记
 *   #EXT-X-DISCONTINUITY
 *   #EXTINF:4,
 *   /20261003/84_xxx/751808405d7000000.ts   <- 广告（绝对路径，另一个目录）
 *   ...
 *   #EXT-X-ENDLIST
 *
 * 广告分片画面就是赌博网站整页广告。这里在解析阶段把广告段删掉，
 * 生成一个只含正片的本地 m3u8 给 ExoPlayer，从源头杜绝孩子看到广告。
 *
 * 设计要点：
 *  - 只处理 http(s) 的 m3u8；file:// / 直播地址原样返回，不破坏其它播放路径
 *  - 没有广告标记时原样返回，零开销、零风险
 *  - master playlist（多码率）递归净化每个子 playlist
 *  - 分片相对路径统一转成绝对 URL，避免改成 file:// 后相对路径失效
 *  - 任何异常都回退原 URL，宁可播放原流也不让广告拦截把正片搞坏
 */
object M3u8Sanitizer {

    private const val AD_MARKER = "ppvod-ad-injected"
    private const val TAG = "M3u8Sanitizer"

    /**
     * @param url        原始 m3u8 地址
     * @param fetch      拉取文本的函数（注入 Api::fetchText 以便复用 cookie/UA）
     * @param cacheDir   用于存放净化后 m3u8 的目录
     * @return 净化后的本地文件绝对路径（供 ExoPlayer 读取），失败或无广告时返回原 url
     */
    fun sanitize(url: String, fetch: (String, Int, Int) -> String, cacheDir: File?): String {
        if (!isHttpM3u8(url)) return url
        return try {
            val text = fetch(url, 4000, 8000)
            if (text.isBlank()) return url
            val hasAd = text.lines().any { it.contains(AD_MARKER, ignoreCase = true) }
            val isMaster = text.lines().any { it.startsWith("#EXT-X-STREAM-INF") }
            when {
                hasAd -> {
                    val clean = cleanMedia(text, url)
                    writeCache(url, clean, cacheDir) ?: url
                }
                isMaster -> {
                    val clean = cleanMaster(text, url, fetch, cacheDir, depth = 0)
                    writeCache(url, clean, cacheDir) ?: url
                }
                else -> url
            }
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "净化失败，回退原地址: ${e.message}")
            url
        }
    }

    private fun isHttpM3u8(url: String): Boolean {
        val l = url.lowercase()
        if (!l.startsWith("http://") && !l.startsWith("https://")) return false
        return l.contains(".m3u8") || l.contains("/m3u8?")
    }

    /** 处理 media playlist：删掉注入的广告段，正片相对路径转绝对 */
    private fun cleanMedia(text: String, sourceUrl: String): String {
        val out = ArrayList<String>()
        var skipping = false
        var removed = 0
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()

            if (trimmed.contains(AD_MARKER, ignoreCase = true)) {
                skipping = true
                removed++
                continue
            }

            if (skipping) {
                // END LIST 是全局标签，广告段结束，保留它
                if (trimmed.startsWith("#EXT-X-ENDLIST")) {
                    skipping = false
                    out.add(line)
                    continue
                }
                // 其它 EXT 标签、注入注释：丢弃
                if (trimmed.startsWith("#")) continue
                // 分片行：绝对路径（广告特征）继续丢；相对路径认为回到正片，保留
                if (trimmed.startsWith("/")) {
                    removed++
                    continue
                }
                skipping = false
                out.add(absolute(sourceUrl, trimmed))
                continue
            }

            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.add(line)
            } else {
                out.add(absolute(sourceUrl, trimmed))
            }
        }
        android.util.Log.i(TAG, "已剔除 $removed 行广告内容（${sourceUrl.take(90)}）")
        return out.joinToString("\n")
    }

    /** 处理 master playlist：每个子码率 m3u8 单独净化，URL 换成本地净化文件 */
    private fun cleanMaster(
        text: String,
        sourceUrl: String,
        fetch: (String, Int, Int) -> String,
        cacheDir: File?,
        depth: Int,
    ): String {
        if (depth > 1) return text // 防止极端嵌套
        val out = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-STREAM-INF") -> out.add(line) // 下一行是子 m3u8
                trimmed.isEmpty() || trimmed.startsWith("#") -> out.add(line)
                else -> {
                    val child = absolute(sourceUrl, trimmed)
                    val childClean = sanitize(child, fetch, cacheDir)
                    out.add(childClean)
                }
            }
        }
        return out.joinToString("\n")
    }

    private fun absolute(base: String, ref: String): String = try {
        if (ref.startsWith("http://") || ref.startsWith("https://")) ref
        else URL(URL(base), ref).toString()
    } catch (e: Throwable) {
        ref
    }

    private fun writeCache(sourceUrl: String, content: String, cacheDir: File?): String? {
        val dir = cacheDir ?: return null
        // 关键：按「去掉签名等 query 的稳定路径」命名。采集站 m3u8 的 ?sign=xxx 每次都变，
        // 若把 query 算进 hash：① 缓存文件无限堆积 ② file:// 路径每次不同 ③ 续播进度对不上。
        // 去掉 query 后，同一部片子的净化缓存路径恒定，订阅刷新/签名轮换都不影响。
        val stable = sourceUrl.substringBefore('?')
        val name = MessageDigest.getInstance("MD5")
            .digest(stable.toByteArray())
            .joinToString("") { "%02x".format(it) } + ".m3u8"
        val file = File(dir, name)
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        // 每次都覆盖写：即使广告注入方式变化，下次播放也是最新净化结果，不会读到陈旧缓存。
        FileOutputStream(file).use { it.write(content.toByteArray(Charsets.UTF_8)) }
        return "file://" + file.absolutePath
    }
}
