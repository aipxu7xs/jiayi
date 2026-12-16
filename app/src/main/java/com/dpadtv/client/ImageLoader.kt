package com.dpadtv.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 极简海报图加载器（不引 Coil/Glide）。
 *
 * 四件事必须做对，否则电视盒子上会立刻出问题：
 *   1. 走站点的 /api/proxy —— 豆瓣封面有防盗链，直连 403
 *   2. inSampleSize 降采样到目标尺寸附近 —— 不降采样的话几十张原图能把老设备的内存打爆
 *   3. 在 IO 线程下载、主线程交付；ImageView 复用时要校验 URL，避免GridView 滚动串图
 *   4. 内存 + 磁盘两级缓存 —— 第二次开机海报直接读本地，不再一张等 1~2 秒代理下载
 */
class ImageLoader(private val api: Api, private val diskDir: File? = null) {

    private val cache = LruCache<String, Bitmap>(160)
    // 6 路并发：首屏约 12 张海报，3 路时要排 4 轮（每张 1~2 秒），6 路两轮铺满
    private val pool = Executors.newFixedThreadPool(6)
    private val main = Handler(Looper.getMainLooper())

    fun load(url: String, reqWidth: Int, reqHeight: Int, onReady: (Bitmap?) -> Unit) {
        if (url.isEmpty()) {
            onReady(null)
            return
        }
        val key = "$url@${reqWidth}x$reqHeight"
        cache.get(key)?.let {
            onReady(it)
            return
        }
        pool.execute {
            // 先看磁盘缓存（上次已经下载并缩好图），没有再走网络
            val bmp = readDisk(key) ?: download(url, reqWidth, reqHeight)?.also { writeDisk(key, it) }
            if (bmp != null) cache.put(key, bmp)
            main.post { onReady(bmp) }
        }
    }

    private fun download(url: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        // 有服务器时所有封面都走服务端 /api/proxy（豆瓣封面有防盗链，电视/模拟器直连也常被墙）；
        // 无服务器本地模式下才直连采集站给的图片 URL。
        val rawBytes: ByteArray? = if (api.baseUrl.isNotEmpty()) {
            api.imageBytes(url)
        } else if (url.startsWith("http://") || url.startsWith("https://")) {
            downloadDirect(url)
        } else {
            null
        }
        val bytes = rawBytes ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqWidth && bounds.outHeight / (sample * 2) >= reqHeight) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /* ------------------------------------------------------------ 磁盘缓存 */

    private fun diskFile(key: String): File? {
        val dir = diskDir ?: return null
        val md = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        val name = md.joinToString("") { "%02x".format(it) } + ".jpg"
        return File(dir, name)
    }

    private fun readDisk(key: String): Bitmap? = runCatching {
        val f = diskFile(key) ?: return null
        if (!f.exists() || f.length() == 0L) return null
        val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return null
        // 更新访问时间，清理时按最久未用淘汰
        f.setLastModified(System.currentTimeMillis())
        bmp
    }.getOrNull()

    private fun writeDisk(key: String, bmp: Bitmap) {
        runCatching {
            val f = diskFile(key) ?: return
            val dir = f.parentFile ?: return
            if (!dir.exists()) dir.mkdirs()
            FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 86, out) }
            trimDisk(dir)
        }
    }

    /** 磁盘上限：最多 500 张 / 80MB，超了按最久未访问淘汰，别把电视盒子的存储塞满 */
    private fun trimDisk(dir: File) {
        val files = dir.listFiles() ?: return
        var total = 0L
        files.forEach { total += it.length() }
        var count = files.size
        if (count <= 500 && total <= 80L * 1024 * 1024) return
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (count <= 500 && total <= 80L * 1024 * 1024) return
            total -= f.length()
            count--
            f.delete()
        }
    }

    /** 直连下载一张图片（本地模式封面用），带降采样在 decode 阶段处理 */
    private fun downloadDirect(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 清空内存与磁盘中的海报缓存，返回清掉的张数（内存） */
    fun clearCache(): Int {
        val n = cache.size()
        cache.evictAll()
        runCatching { diskDir?.listFiles()?.forEach { it.delete() } }
        return n
    }

    fun cacheSize(): Int = cache.size()
}