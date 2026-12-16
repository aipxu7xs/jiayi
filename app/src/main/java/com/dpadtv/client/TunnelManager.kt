package com.dpadtv.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.dpadtv.tailnet.tailnet.Tailnet
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 内置 Tailscale 隧道管理器（路线 B：tsnet userspace WireGuard，无需 VpnService/root/系统授权框）。
 *
 * 原理：AAR 内的 tsnet 节点用 auth key 自动登录 tailnet，然后在 127.0.0.1:<localPort>
 * 起一个裸 TCP 转发端口；App 把原本发往 NAS 的请求改到这个本地端口，流量就经隧道到 tailnet
 * 内的 LibreTV（<remoteHost>:<remotePort>）。电视上不需要装 Tailscale 客户端。
 *
 * 生命周期跟随 Application/Activity：start() 后后台轮询状态，running 时 isReady=true。
 * 任何阶段失败都只降级（走原来的公网/内网地址），绝不阻塞搜索或崩溃。
 */
class TunnelManager(private val ctx: Context) {

    companion object {
        private const val TAG = "Tunnel"
        const val STATE_IDLE = "idle"
        const val STATE_STARTING = "starting"
        const val STATE_NEEDS_LOGIN = "needs_login"
        const val STATE_RUNNING = "running"
        const val STATE_ERROR = "error"

        @Volatile private var current: TunnelManager? = null

        /** 隧道就绪时的本地端口，未就绪返回 0 */
        fun activeLocalPort(): Int = current?.let { if (it.isReady()) it.localPort else 0 } ?: 0

        /**
         * 把指向 NAS 的地址改写到隧道本地端口：只要端口等于 TS_REMOTE_PORT
         * （例如局域网 http://192.168.1.36:18096/...），隧道就绪时改走 http://127.0.0.1:<localPort>。
         * 这样局域网清单/订阅/采集源地址在异地也能原样使用，不用改库里的 URL。
         * 隧道未就绪、非 NAS 地址、已经指向本机端口的地址原样返回。
         */
        fun rewriteViaTunnel(url: String): String {
            val port = activeLocalPort()
            if (port <= 0) return url
            return runCatching {
                val u = java.net.URI(url)
                val host = u.host
                if (host.isNullOrEmpty() || host == "127.0.0.1" || host == "localhost") return url
                val p = if (u.port > 0) u.port else if (u.scheme == "https") 443 else 80
                if (p.toLong() != BuildConfig.TS_REMOTE_PORT) return url
                val tail = (u.rawPath ?: "").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
                "http://127.0.0.1:$port$tail"
            }.getOrDefault(url)
        }
    }

    init {
        current = this
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tunnel-poll").apply { isDaemon = true } }
    @Volatile private var running = false
    private var lastState = STATE_IDLE
    private var lastError = ""
    private var localPort = 0
    @Volatile private var started = false

    /** 隧道是否就绪（可转发） */
    fun isReady(): Boolean = running && localPort > 0

    /** 隧道就绪时返回本地代理 baseUrl，否则返回空字符串（调用方回退原地址） */
    fun localBaseUrl(): String = if (isReady()) "http://127.0.0.1:$localPort" else ""

    /** 当前状态描述，供设置页显示 */
    fun stateLabel(): String = when (lastState) {
        STATE_RUNNING -> "已连接"
        STATE_STARTING -> "连接中…"
        STATE_NEEDS_LOGIN -> "待授权（auth key 失效）"
        STATE_ERROR -> "失败：$lastError"
        else -> "未启用"
    }

    /** 启动隧道（幂等）。auth key 为空则不启动，静默降级。 */
    fun start() {
        if (started) return
        // 隧道 AAR 要求 Android 7.0+；API 23 老盒子不启用，走原来的公网线路，照常能用
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) {
            Log.i(TAG, "系统低于 Android 7.0，不启用内置隧道")
            return
        }
        val key = BuildConfig.TS_AUTH_KEY.trim()
        val host = BuildConfig.TS_REMOTE_HOST.trim()
        if (key.isEmpty() || host.isEmpty()) {
            Log.i(TAG, "未配置 auth key / 目标地址，隧道不启用")
            return
        }
        started = true
        pushInterfaceInfo()
        registerNetworkCallback()
        executor.execute {
            try {
                // 必须调用，加载 JNI 库
                Tailnet.touch()
                val stateDir = File(ctx.filesDir, "tailnet").absolutePath
                File(stateDir).mkdirs()
                val json = Tailnet.start(
                    stateDir,
                    BuildConfig.TS_HOSTNAME,
                    key,
                    host,
                    BuildConfig.TS_REMOTE_PORT,
                    BuildConfig.TS_LOCAL_PORT,
                )
                Log.i(TAG, "start 返回: $json")
                pollLoop()
            } catch (e: Throwable) {
                Log.w(TAG, "启动异常: ${e.message}")
                update(STATE_ERROR, e.message ?: "启动失败")
            }
        }
    }

    /** 轮询状态直到 running 或失败；running 后持续低频监测，掉线可感知 */
    private fun pollLoop() {
        var firstRun = true
        while (!Thread.currentThread().isInterrupted) {
            try {
                val o = JSONObject(Tailnet.status())
                val state = o.optString("state", STATE_IDLE)
                val err = o.optString("lastError", "")
                val port = o.optInt("localPort", 0)
                update(state, err, port)
                when (state) {
                    STATE_RUNNING -> {
                        if (firstRun) {
                            firstRun = false
                            Log.i(TAG, "隧道已就绪，本地端口 $port")
                        }
                    }
                    STATE_NEEDS_LOGIN -> {
                        // auth key 一次性/过期：不再重试，等用户换 key
                        Log.w(TAG, "隧道需要授权（auth key 失效或已用尽）")
                        return
                    }
                    STATE_ERROR -> {
                        Log.w(TAG, "隧道错误: $err")
                        return
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "状态轮询异常: ${e.message}")
                return
            }
            Thread.sleep(if (lastState == STATE_RUNNING) 3000L else 600L)
        }
    }

    private fun update(state: String, err: String = "", port: Int = localPort) {
        lastState = state
        lastError = err
        if (port > 0) localPort = port
        val wasRunning = running
        running = state == STATE_RUNNING && localPort > 0
        if (running != wasRunning) {
            main.post { onStateChanged?.invoke(running, stateLabel()) }
        }
    }

    var onStateChanged: ((Boolean, String) -> Unit)? = null

    /** 把 Android 侧枚举到的网卡信息灌给 Go（Android 10+ 禁止 app 用 netlink） */
    private fun pushInterfaceInfo() {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val arr = org.json.JSONArray()
            val nets = cm.allNetworks ?: emptyArray()
            for (n in nets) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                val link = cm.getLinkProperties(n) ?: continue
                val o = JSONObject()
                val name = link.interfaceName ?: continue
                o.put("name", name)
                o.put("index", 0)
                o.put("mtu", link.mtu)
                o.put("up", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                o.put("running", true)
                val addrs = org.json.JSONArray()
                link.linkAddresses.forEach { la ->
                    val p = la.address.hostAddress ?: return@forEach
                    addrs.put("$p/${la.prefixLength}")
                }
                o.put("addrs", addrs)
                arr.put(o)
            }
            Tailnet.setInterfaceInfo(arr.toString())
        } catch (e: Throwable) {
            Log.w(TAG, "注入网卡信息失败: ${e.message}")
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun registerNetworkCallback() {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = pushInterfaceInfo()
                override fun onLost(network: Network) = pushInterfaceInfo()
                override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) = pushInterfaceInfo()
            }
            networkCallback?.let { cm.registerDefaultNetworkCallback(it) }
        } catch (e: Throwable) {
            Log.w(TAG, "注册网络监听失败: ${e.message}")
        }
    }

    fun stop() {
        try { Tailnet.stop() } catch (_: Throwable) {}
        running = false
        localPort = 0
        lastState = STATE_IDLE
        networkCallback?.let {
            try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            } catch (_: Throwable) {}
        }
        networkCallback = null
        executor.shutdownNow()
        if (current === this) current = null
    }
}
