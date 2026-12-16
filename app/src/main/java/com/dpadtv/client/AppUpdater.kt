package com.dpadtv.client

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内更新：检查 → 下载 → 拉起系统安装器。
 *
 * 电视上装一次 APK 很折腾（U 盘 / 电视管家 / 扫码），所以升级必须能在遥控器里点完。
 * 更新源支持三种形态，按顺序尝试：
 *
 *   1. 设置里填的「更新地址」——
 *      a) JSON：{"versionName":"1.4.2","versionCode":107,"apkUrl":"...","notes":"..."}
 *      b) APK 直链：http(s)://.../jia-tv.apk
 *      c) GitHub release API/页面（自动取 assets[0].browser_download_url）
 *   2. 服务器地址 + /api/app/update（同一个 JSON 格式，服务端没实现就跳过）
 *
 * 拿到的版本比当前新（优先比 versionCode，没有就比版本号）才提示，避免误报。
 */
object AppUpdater {

    data class Info(
        val versionName: String,
        val versionCode: Int,
        val apkUrl: String,
        val notes: String,
        val pageUrl: String,
        /** 强制更新：不给「稍后」，不装就不让用 */
        val force: Boolean = false,
        /** 低于这个 versionCode 的客户端一律强制更新（服务端可以只改这一项） */
        val minVersionCode: Int = 0,
    ) {
        /** 没给版本号（纯 APK 直链）时按「有更新」处理，用户点了才知道能不能装 */
        fun isNewerThan(currentName: String, currentCode: Int): Boolean {
            if (versionCode > 0) return versionCode > currentCode
            if (versionName.isNotBlank()) return UpdateChecker.isNewer(versionName, currentName)
            return apkUrl.isNotBlank()
        }

        /** 这次更新是不是必须装：显式 force，或者当前版本低于服务端要求的最低版本 */
        fun isForcedFor(currentCode: Int): Boolean =
            force || (minVersionCode > 0 && currentCode < minVersionCode)
    }

    private val main = Handler(Looper.getMainLooper())

    fun check(source: String, subscriptions: List<String>, serverUrl: String, cb: (Info?) -> Unit) {
        Thread {
            var result: Info? = null
            for (u in candidates(source, subscriptions, serverUrl)) {
                result = runCatching { fetchOne(u) }.getOrNull()
                if (result != null) break
            }
            val info = result
            main.post { cb(info) }
        }.start()
    }

    /**
     * 更新信息挂在「订阅源」上：订阅 JSON 里加一段 update 就能发版，不用在电视上填地址。
     * 顺序：手动地址（老用户）→ 每条订阅 → 服务器默认订阅 /yuan → 老接口 /api/app/update。
     */
    private fun candidates(source: String, subscriptions: List<String>, serverUrl: String): List<String> {
        val out = ArrayList<String>()
        if (source.isNotBlank()) out.add(source.trim())
        subscriptions.filter { it.startsWith("http") && !it.contains(".m3u", true) }
            .forEach { out.add(it.trim()) }
        if (serverUrl.isNotBlank()) {
            val base = serverUrl.trim().trimEnd('/')
            out.add("$base/yuan")
            out.add("$base/api/app/update")
        }
        return out.distinct()
    }

    private fun fetchOne(url: String): Info? {
        if (url.endsWith(".apk", true)) return Info("", 0, url, "", url)
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "JiaTV-Android")
            conn.setRequestProperty("Accept", "application/json, */*")
            if (conn.responseCode !in 200..299) return null
            val type = conn.contentType.orEmpty().lowercase()
            if (type.contains("android.package") || type.contains("octet-stream")) {
                return Info("", 0, url, "", url)
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            if (!body.trimStart().startsWith("{")) return null
            val root = JSONObject(body)
            // 订阅源是 {name, version, sources, liveSources, update:{...}} 这种结构，
            // 更新信息埋在 update 里；老接口 / GitHub 则直接在顶层
            val data = root.optJSONObject("data")
            val o = root.optJSONObject("update")
                ?: root.optJSONObject("app")
                ?: data?.optJSONObject("update")
                ?: data
                ?: root
            // GitHub release API：tag_name + assets[0].browser_download_url
            val tag = o.optString("tag_name", "")
            val assets = o.optJSONArray("assets")
            val assetUrl = if (assets != null && assets.length() > 0) {
                assets.optJSONObject(0)?.optString("browser_download_url", "").orEmpty()
            } else ""
            val apk = firstNonBlank(
                o.optString("apkUrl"), o.optString("apk"), o.optString("download"),
                o.optString("apk_url"), assetUrl,
                if (tag.isEmpty()) "" else o.optString("url"),
            )
            if (apk.isBlank()) return null
            val abs = if (apk.startsWith("http")) apk else URL(URL(url), apk).toString()
            // 「force」服务端有时会写成 1 / "1"，bool 和数字都认
            val forceRaw = o.opt("force") ?: o.opt("mandatory")
            val force = forceRaw == true || forceRaw?.toString() == "1" ||
                forceRaw?.toString().equals("true", true)
            return Info(
                versionName = firstNonBlank(
                    o.optString("versionName"), o.optString("version_name"),
                    o.optString("version"), tag,
                ),
                versionCode = o.optInt("versionCode", o.optInt("version_code", 0)),
                apkUrl = abs,
                notes = firstNonBlank(
                    o.optString("notes"), o.optString("changelog"),
                    o.optString("body"), o.optString("desc"),
                ),
                pageUrl = firstNonBlank(o.optString("pageUrl"), o.optString("html_url"), url),
                force = force,
                minVersionCode = o.optInt(
                    "minVersionCode", o.optInt("min_version_code", 0),
                ),
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() && it != "null" }?.trim().orEmpty()

    /**
     * 下载 APK 到 cache/update/。进度按 content-length 归一化（服务器不给长度就只报 -1）。
     * 下完先校验是不是真 APK（ZIP 头 PK），避免把错误页当安装包。
     */
    fun download(
        ctx: Context,
        info: Info,
        onProgress: (Int) -> Unit,
        onDone: (File) -> Unit,
        onError: (String) -> Unit,
    ) {
        Thread {
            val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
            // 清掉上次的残留，免得磁盘越攒越大
            dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "jia-tv-${info.versionName.ifBlank { "new" }}.apk")
            try {
                val conn = URL(info.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JiaTV-Android")
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("HTTP " + conn.responseCode)
                }
                val total = conn.contentLengthLong
                var read = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    main.post { onProgress(pct) }
                                }
                            }
                        }
                    }
                }
                val ok = out.length() > 1024 * 1024 && isZip(out)
                if (!ok) {
                    out.delete()
                    main.post { onError("下载到的不是安装包（可能被重定向到网页）") }
                    return@Thread
                }
                main.post { onDone(out) }
            } catch (e: Exception) {
                out.delete()
                main.post { onError(e.message ?: "下载失败") }
            }
        }.start()
    }

    private fun isZip(f: File): Boolean = runCatching {
        f.inputStream().use { s ->
            val head = ByteArray(2)
            s.read(head) == 2 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
        }
    }.getOrDefault(false)

    /**
     * 拉起系统安装器。返回 null 表示已经交给系统；返回字符串表示还没装成、需要用户先去做一件事。
     * Android 8+ 必须先允许「安装未知应用」，否则会静默失败，这里直接跳到对应设置页。
     */
    fun install(activity: Activity, file: File): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.packageName),
                    ),
                )
            }
            return "请先在系统里允许「加一」安装应用，返回后再点一次更新"
        }
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            activity.startActivity(intent)
            null
        } catch (e: Exception) {
            "这台电视没有安装器，请用 U 盘安装：" + file.absolutePath
        }
    }
}