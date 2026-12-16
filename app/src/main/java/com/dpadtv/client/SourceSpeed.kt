package com.dpadtv.client

import android.os.SystemClock
import android.util.Log
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * 片源测速：拿这个源的第一集地址，量「首包时间 + 真实下载速率」。
 *
 * 只量接口响应时间没意义（采集站 API 快不代表它的视频 CDN 快），
 * 所以必须真的去拉数据：谁下载得快，起播和拖动就快，就选谁。
 * 每条源都设了硬超时，超时的直接判「不可用」，不让一条死源拖住整个测速。
 *
 * 采集站给的集地址有三种形态，这里都要能测：
 *  1. 直接的 m3u8（media 清单 / master 清单）
 *  2. mp4 直链
 *  3. HTML 分享页（真实流地址藏在页面脚本里）——调用方先用 Api.resolvePlayUrl 还原
 */
object SourceSpeed {

    private const val TAG = "DpadTVSpeed"

    data class Result(val ok: Boolean, val ttfbMs: Long, val bytesPerSec: Long) {
        val label: String
            get() = when {
                !ok -> "不可用"
                bytesPerSec <= 0L -> "${ttfbMs}ms"
                bytesPerSec >= 1024L * 1024L ->
                    String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / 1048576.0)
                else -> "${bytesPerSec / 1024L} KB/s"
            }
    }

    /** 只读清单的头这么多字节就够判断类型、拿到第一个分片地址了 */
    private const val HEAD_BYTES = 64 * 1024
    private const val SEGMENT_BUDGET_BYTES = 1_536 * 1024L
    private const val SEGMENT_BUDGET_MS = 3_000L

    /** 失败/超时返回 ok=false，调用方把它排除在候选之外 */
    fun measure(episodeUrl: String, connectTimeoutMs: Int = 6_000, readTimeoutMs: Int = 8_000): Result {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            if (episodeUrl.isBlank()) {
                Log.w(TAG, "空地址")
                return Result(false, 0L, 0L)
            }
            var base = episodeUrl
            val head = fetchHead(base, connectTimeoutMs, readTimeoutMs)
            if (!head.ok) return Result(false, 0L, 0L)
            val ttfb = SystemClock.elapsedRealtime() - t0
            val text = head.text
            if (!text.trimStart().startsWith("#EXTM3U")) {
                // 不是 HLS 清单：当成直链（mp4 / 其他容器），直接量这个地址本身的下载速率
                Log.i(TAG, "直链 ${shorten(base)} ttfb=${ttfb}ms")
                val direct = downloadRate(base, connectTimeoutMs, readTimeoutMs)
                return Result(true, ttfb, direct)
            }
            // master 清单（多码率）再取一层清晰度清单
            if (text.contains("#EXT-X-STREAM-INF")) {
                val variant = firstUriLine(text, onlyAfterStreamInf = true)?.let { resolve(base, it) }
                if (variant == null) {
                    Log.w(TAG, "master 清单里没有清晰度地址 ${shorten(base)}")
                    return Result(true, ttfb, 0L)
                }
                base = variant
                val vHead = fetchHead(variant, connectTimeoutMs, readTimeoutMs)
                if (!vHead.ok) return Result(false, ttfb, 0L)
                if (!vHead.text.trimStart().startsWith("#EXTM3U")) {
                    Log.w(TAG, "清晰度清单不是 m3u8 ${shorten(variant)}")
                    return Result(true, ttfb, 0L)
                }
                val seg = firstUriLine(vHead.text, onlyAfterStreamInf = false)?.let { resolve(base, it) }
                if (seg == null) {
                    Log.w(TAG, "清晰度清单里没有分片 ${shorten(variant)}")
                    return Result(true, ttfb, 0L)
                }
                val bps = downloadRate(seg, connectTimeoutMs, readTimeoutMs)
                Log.i(TAG, "HLS ${shorten(seg)} ttfb=${ttfb}ms bps=$bps")
                return Result(true, ttfb, bps)
            }
            val segment = firstUriLine(text, onlyAfterStreamInf = false)?.let { resolve(base, it) }
            if (segment == null) {
                Log.w(TAG, "清单里没有分片 ${shorten(base)}")
                return Result(true, ttfb, 0L)
            }
            val bps = downloadRate(segment, connectTimeoutMs, readTimeoutMs)
            Log.i(TAG, "HLS ${shorten(segment)} ttfb=${ttfb}ms bps=$bps")
            Result(true, ttfb, bps)
        } catch (e: Exception) {
            Log.w(TAG, "测速异常 ${shorten(episodeUrl)}: ${e.javaClass.simpleName} ${e.message}")
            Result(false, 0L, 0L)
        }
    }

    private fun shorten(url: String): String =
        if (url.length <= 90) url else url.take(60) + "…" + url.takeLast(20)

    /** 清单里的第一个地址行（分片或清晰度地址） */
    private fun firstUriLine(playlist: String, onlyAfterStreamInf: Boolean): String? {
        var afterStreamInf = false
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) afterStreamInf = true
                continue
            }
            if (onlyAfterStreamInf && !afterStreamInf) continue
            return line
        }
        return null
    }

    private fun resolve(base: String, ref: String): String = runCatching {
        URI(base).resolve(ref).toString()
    }.getOrDefault(ref)

    private data class Head(val ok: Boolean, val text: String)

    /** 只读头部一小段文本：既够判断是不是 m3u8，也避免把几百 MB 的 mp4 当文本读进内存 */
    private fun fetchHead(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Head {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DpadTV-Android")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code ${shorten(url)}")
                return Head(false, "")
            }
            val buf = ByteArray(HEAD_BYTES)
            val n = conn.inputStream.use { it.read(buf) }
            if (n <= 0) {
                Log.w(TAG, "空响应 ${shorten(url)}")
                return Head(false, "")
            }
            Head(true, String(buf, 0, n, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "清单读取失败 ${shorten(url)}: ${e.javaClass.simpleName} ${e.message}")
            Head(false, "")
        } finally {
            conn.disconnect()
        }
    }

    /** 拉头 1.5MB，量真实吞吐（字节/秒） */
    private fun downloadRate(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Long {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DpadTV-Android")
            setRequestProperty("Range", "bytes=0-${SEGMENT_BUDGET_BYTES - 1}")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "分片 HTTP $code ${shorten(url)}")
                return 0L
            }
            val start = SystemClock.elapsedRealtime()
            var total = 0L
            val buf = ByteArray(32 * 1024)
            conn.inputStream.use { input ->
                while (total < SEGMENT_BUDGET_BYTES) {
                    if (SystemClock.elapsedRealtime() - start > SEGMENT_BUDGET_MS) break
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                }
            }
            val cost = SystemClock.elapsedRealtime() - start
            if (cost <= 0L || total <= 0L) 0L else total * 1000L / cost
        } catch (e: Exception) {
            Log.w(TAG, "分片下载失败 ${shorten(url)}: ${e.javaClass.simpleName} ${e.message}")
            0L
        } finally {
            conn.disconnect()
        }
    }
}
