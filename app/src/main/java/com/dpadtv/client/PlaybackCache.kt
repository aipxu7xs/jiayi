package com.dpadtv.client

import android.content.Context
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File

/**
 * 播放磁盘缓存（HLS 分片级）。
 *
 * 为什么需要它：ExoPlayer 的内存缓冲上限只有几十秒，看剧时每次往回拖、或者退出再进，
 * 都要重新下载分片。这里把分片落到磁盘，看过的部分再次播放直接命中缓存。
 *
 * 约束：SimpleCache 在一个进程里只能有一个实例（内部有文件锁），所以做成单例。
 */
object PlaybackCache {

    /** 默认上限 512MB（别开太大）；实际值可在设置里改（Prefs.cacheLimitMb） */
    const val DEFAULT_MAX_MB = 512

    /** 可选上限（MB），设置页和 Prefs 共用 */
    val LIMIT_OPTIONS_MB = listOf(256, 512, 1024)

    /** 看过的视频超过 48 小时没再看过，缓存自动清掉 */
    const val RETENTION_MS = 48L * 60 * 60 * 1000

    /** 自动清理的最小触发间隔，避免每次进播放器都扫一遍 */
    private const val PURGE_THROTTLE_MS = 30L * 60 * 1000

    @Volatile
    private var instance: SimpleCache? = null

    @Volatile
    private var lastPurgeAt = 0L

    fun limitLabel(mb: Int): String = when (mb) {
        1024 -> "1 GB"
        else -> "$mb MB"
    }

    fun get(context: Context): SimpleCache {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val dir = File(context.cacheDir, "media_cache")
            if (!dir.exists()) dir.mkdirs()
            val limitMb = runCatching { Prefs(context).cacheLimitMb }.getOrDefault(DEFAULT_MAX_MB)
            val cache = SimpleCache(
                dir,
                LeastRecentlyUsedCacheEvictor(limitMb * 1024L * 1024L),
                StandaloneDatabaseProvider(context.applicationContext),
            )
            instance = cache
            return cache
        }
    }

    /** 上限变更后重建缓存实例（淘汰策略只在创建时生效） */
    fun recreate(context: Context) {
        synchronized(this) {
            runCatching { instance?.release() }
            instance = null
        }
        get(context)
        val app = context.applicationContext
        Thread({ runCatching { trimToLimit(app) } }, "cache-trim").start()
    }

    /**
     * 后台清理两天内没再看过的视频缓存。
     * 访问时间用 SimpleCache 每个分片自带的 lastTouchTimestamp：
     * 命中缓存播放时它会刷新，所以一直有在看的视频不会被误删。
     */
    fun purgeExpiredAsync(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (now - lastPurgeAt < PURGE_THROTTLE_MS) return
        lastPurgeAt = now
        Thread({
            runCatching {
                purgeExpired(app)
                trimToLimit(app)
            }
        }, "cache-purge").start()
    }

    /**
     * 把当前占用压到上限以内：按最久未访问排序删分片。
     * LRU 淘汰器只在下一次写入时才触发；之前上限调小或版本升级改小默认上限后，
     * 这里主动缩一次，不用等下次播放。
     */
    fun trimToLimit(context: Context): Long {
        val cache = get(context)
        val limitBytes = Prefs(context).cacheLimitMb * 1024L * 1024L
        if (cache.cacheSpace <= limitBytes) return 0L
        var freed = 0L
        val entries = ArrayList<Pair<String, androidx.media3.datasource.cache.CacheSpan>>()
        val keys = runCatching { cache.keys.toList() }.getOrDefault(emptyList())
        for (key in keys) {
            val spans = runCatching { cache.getCachedSpans(key)?.toList() }
                .getOrNull().orEmpty()
            for (span in spans) entries.add(key to span)
        }
        entries.sortBy { it.second.lastTouchTimestamp }
        for ((key, span) in entries) {
            if (cache.cacheSpace <= limitBytes) break
            runCatching {
                val len = span.length.coerceAtLeast(0L)
                cache.removeSpan(span)
                freed += len
            }
            val remain = runCatching { cache.getCachedSpans(key) }.getOrNull()
            if (remain != null && remain.isEmpty()) {
                runCatching { cache.removeResource(key) }
            }
        }
        return freed
    }

    /** 立即执行一次过期清理，返回清理掉的字节数 */
    fun purgeExpired(context: Context): Long {
        val cache = get(context)
        val now = System.currentTimeMillis()
        var freed = 0L
        val keys = runCatching { cache.keys.toList() }.getOrDefault(emptyList())
        for (key in keys) {
            val spans = runCatching { cache.getCachedSpans(key)?.toList() }
                .getOrNull().orEmpty()
            for (span in spans) {
                val touched = if (span.lastTouchTimestamp > 0) {
                    span.lastTouchTimestamp
                } else {
                    span.file?.lastModified() ?: 0L
                }
                if (touched > 0 && now - touched > RETENTION_MS) {
                    runCatching {
                        val len = span.length.coerceAtLeast(0L)
                        cache.removeSpan(span)
                        freed += len
                    }
                }
            }
            val remain = runCatching { cache.getCachedSpans(key) }.getOrNull()
            if (remain != null && remain.isEmpty()) {
                runCatching { cache.removeResource(key) }
            }
        }
        return freed
    }

    /** 当前缓存占用（字节） */
    fun sizeBytes(context: Context): Long {
        val dir = File(context.cacheDir, "media_cache")
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** 清空缓存：先关掉实例（否则目录被占用），再删目录 */
    fun clear(context: Context) {
        synchronized(this) {
            runCatching {
                instance?.release()
            }
            instance = null
            val dir = File(context.cacheDir, "media_cache")
            runCatching { dir.deleteRecursively() }
        }
    }
}