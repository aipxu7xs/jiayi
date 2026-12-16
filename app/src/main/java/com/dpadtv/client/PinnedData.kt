package com.dpadtv.client

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 首页置顶动画的「包内预置数据」。
 *
 * 置顶那几部以前是：封面内置，但片源、集数、简介全靠点开时现场去各个采集站搜一遍，
 * 电视上要等好几秒。这里把抓好的片源 + vodId + 集数 + 简介直接打进包里：
 *  - 首页角标、详情文案不用联网就能显示
 *  - 点海报直接按预置的 vodId 取分集，不再全网搜索
 *  - 预置的源全挂了（换源、采集站跑路）就自动回退到原来的搜索流程
 *
 * 数据文件：assets/pins.json，由脚本从当前片源抓取生成；片源变动后重新生成即可。
 */
data class PinnedSource(
    val name: String,
    val url: String,
    val vodId: String,
    val episodes: Int,
)

data class PinnedEntry(
    val title: String,
    val desc: String,
    val year: String,
    val area: String,
    val typeName: String,
    val remarks: String,
    val sources: List<PinnedSource>,
) {
    /** 预置里最大的集数：不同源收录的集数不一样，角标取最全的那个 */
    val episodes: Int get() = sources.maxOfOrNull { it.episodes } ?: 0
}

object PinnedData {

    private const val TAG = "DpadTVPins"
    private const val ASSET = "pins.json"

    @Volatile
    private var cache: Map<String, PinnedEntry>? = null

    /** 与首页置顶同一套归一化口径：大小写、空格、标点都不算差异 */
    fun normTitle(s: String): String =
        s.lowercase().replace(Regex("""[\s:：·・,，.。!！?？\-—_()（）\[\]【】]"""), "")

    fun load(context: Context) {
        if (cache != null) return
        synchronized(this) {
            if (cache != null) return
            val map = HashMap<String, PinnedEntry>()
            runCatching {
                val text = context.assets.open(ASSET).bufferedReader().use { it.readText() }
                val arr = JSONObject(text).optJSONArray("pins") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "")
                    if (title.isEmpty()) continue
                    val srcArr = o.optJSONArray("sources") ?: JSONArray()
                    val srcs = ArrayList<PinnedSource>(srcArr.length())
                    for (j in 0 until srcArr.length()) {
                        val so = srcArr.optJSONObject(j) ?: continue
                        val vodId = so.optString("vodId", "")
                        val url = so.optString("url", "")
                        if (vodId.isEmpty() || url.isEmpty()) continue
                        srcs.add(
                            PinnedSource(
                                name = so.optString("name", ""),
                                url = url,
                                vodId = vodId,
                                episodes = so.optInt("episodes", 0),
                            )
                        )
                    }
                    if (srcs.isEmpty()) continue
                    map[normTitle(title)] = PinnedEntry(
                        title = title,
                        desc = o.optString("desc", ""),
                        year = o.optString("year", ""),
                        area = o.optString("area", ""),
                        typeName = o.optString("typeName", ""),
                        remarks = o.optString("remarks", ""),
                        sources = srcs,
                    )
                }
            }.onFailure { Log.w(TAG, "读取内置置顶数据失败: ${it.message}") }
            cache = map
        }
    }

    fun find(context: Context, title: String): PinnedEntry? {
        load(context)
        return cache?.get(normTitle(title))
    }

    /** 预置集数；没有预置返回 0 */
    fun episodesOf(context: Context, title: String): Int =
        find(context, title)?.episodes ?: 0
}
