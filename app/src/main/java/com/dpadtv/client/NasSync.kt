package com.dpadtv.client

import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.json.JSONObject

/**
 * NAS 同步：用 WebDAV 把 DpadTV 的数据快照存到用户自己的 NAS 上。
 *
 * 只依赖 HttpURLConnection（与项目其它网络代码一致，不引第三方库）。
 * WebDAV 是 NAS 通用协议：群晖 / 威联通 / 绿联 / 极空间 / 铁威马都原生支持，
 * 也可以直接指向任何支持 PUT/GET 的静态文件服务。
 *
 * 远程路径与账号密码全部由用户在设置页填写，代码里不写死任何地址或凭据。
 */
class NasSync(
    private val baseUrl: String,
    private val user: String,
    private val password: String,
    private val remotePath: String,
) {
    private val endpoint: String
        get() {
            val b = baseUrl.trim().trimEnd('/')
            val p = if (remotePath.startsWith("/")) remotePath else "/$remotePath"
            return b + p
        }

    private fun auth(conn: HttpURLConnection) {
        if (user.isNotEmpty()) {
            val token = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
            conn.setRequestProperty("Authorization", "Basic $token")
        }
    }

    /** 上传快照。用 PUT 直接覆盖同名文件（WebDAV 语义）。 */
    fun upload(json: JSONObject) {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            auth(conn)
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("上传失败 HTTP $code（检查 NAS 地址/账号/目录权限）")
        } finally {
            conn.disconnect()
        }
    }

    /** 下载快照。404 表示远端还没有文件，返回 null。 */
    fun download(): JSONObject? {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Accept", "application/json")
            auth(conn)
            when (conn.responseCode) {
                in 200..299 -> {
                    val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    JSONObject(text)
                }
                404 -> null
                else -> throw IllegalStateException("下载失败 HTTP ${conn.responseCode}（检查 NAS 地址/账号/路径）")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 探测连通性：WebDAV 目录通常支持 PROPFIND，静态服务可用 GET 兜底。 */
    fun test(): String {
        val parent = endpoint.substringBeforeLast('/')
        val conn = URL(parent).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "PROPFIND"
            conn.connectTimeout = 8_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Depth", "0")
            auth(conn)
            val code = conn.responseCode
            if (code in 200..299 || code == 405) {
                "连接成功（HTTP $code）"
            } else {
                "PROPFIND 返回 HTTP $code，仍可尝试直接同步"
            }
        } catch (e: Exception) {
            "连接失败：${e.message ?: e.javaClass.simpleName}"
        } finally {
            conn.disconnect()
        }
    }
}
